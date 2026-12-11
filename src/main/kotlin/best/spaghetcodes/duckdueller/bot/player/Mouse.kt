package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.features.Adaptive
import best.spaghetcodes.duckdueller.bot.features.OpponentModel
import best.spaghetcodes.duckdueller.bot.features.Tactics
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.settings.KeyBinding
import net.minecraft.entity.Entity
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.util.MathHelper
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import net.minecraftforge.fml.common.gameevent.TickEvent
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object Mouse {

    private var leftAC = false
    var rClickDown = false

    // when the right mouse button was last pressed. the game ignores a new use click for 4 ticks (200 ms) after one
    @Volatile
    var lastRClickAt = 0L

    private var tracking = false

    private var _usingProjectile = false
    private var _usingPotion = false
    private var _runningAway = false

    private var leftClickDur = 0

    // since when a projectile / rod aim flag has been set, for the failsafe in onTick
    private var busySince = 0L

    private var lastLeftClick = 0L

    private var runningRotations: FloatArray? = null

    private var splashAim = 0.0

    // per-session phase so the aim drift isn't identical every run
    private val aimPhase = RandomUtils.randomDoubleInRange(0.0, 6.28)

    // set by Rod.useRod while a cast is being aimed, switches to the rod-specific aim solver
    @Volatile
    var rodAiming = false

    // flight time in ticks of the most recent rod aim solution, or -1 if there wasn't one
    @Volatile
    var rodFlightTicks = -1.0

    // aim target is computed every game tick, then followed smoothly every rendered frame
    @Volatile private var hasTarget = false
    @Volatile private var targetYaw = 0f
    @Volatile private var targetPitch = 0f
    private var maxSpeedH = 200f // degrees per second
    private var maxSpeedV = 100f
    private var yawVel = 0f
    private var pitchVel = 0f
    private var noiseYaw = 0f
    private var noisePitch = 0f
    private var lastFrameNs = 0L

    private var smYaw = 0f
    private var smPitch = 0f
    private var smValid = false

    private val stiffness = 20.0f // how hard the aim pulls toward the target (per second)
    private val accelTime = 12.0f // max acceleration as a multiple of max speed (per second)
    private val speedBoost = 2.4f // multiplier on the configured look speeds
    private val rodSpeedBoost = 4.0f // rod aiming has to be quick

    // ---- humanization (Combat > Humanized Aim) ----
    // variable acceleration: stiffness, acceleration and top speed drift between random values every few hundred ms
    private var stiffMul = 1f
    private var accelMul = 1f
    private var speedMul = 1f
    private var stiffMulTarget = 1f
    private var accelMulTarget = 1f
    private var speedMulTarget = 1f
    private var nextRerollNs = 0L

    // overshoot: on a big flick the aim goes slightly past the target, then settles back
    private var flickActive = false
    private var flickStartNs = 0L
    private var overshootReached = false
    private var overshootYaw = 0f
    private var overshootPitch = 0f
    private val flickStartDeg = 6f // an aim error bigger than this counts as a flick

    // micro-jitter: tiny hand tremor (two mixed sines in the 7-13 Hz range, like physiological tremor)
    private val tremorFreqA = RandomUtils.randomDoubleInRange(7.5, 10.5)
    private val tremorFreqB = RandomUtils.randomDoubleInRange(10.5, 13.0)
    private val tremorPhaseA = RandomUtils.randomDoubleInRange(0.0, 6.28)
    private val tremorPhaseB = RandomUtils.randomDoubleInRange(0.0, 6.28)
    private val tremorAmp = RandomUtils.randomDoubleInRange(0.03, 0.07) // degrees
    private var lastTremorYaw = 0f
    private var lastTremorPitch = 0f

    // bow: when the arrow is due to be released (ms), 0 when not drawing. humanization fades out as this gets close,
    // so the hand is steady and dead on target at the moment of release
    @Volatile private var bowReleaseAtMs = 0L
    private val bowSteadyWindowMs = 350f

    // how fast the aim target itself is moving (degrees per second), used to lead it between game ticks
    private var targetYawRate = 0f
    private var targetPitchRate = 0f
    private var lastTargetNs = 0L

    /**
     * Angular distance in degrees between where we're looking and where the aim wants to be.
     */
    fun aimError(): Float {
        val p = DuckDueller.mc.thePlayer ?: return 999f
        if (!hasTarget) return 999f
        val ey = MathHelper.wrapAngleTo180_float(targetYaw - p.rotationYaw)
        val ep = targetPitch - p.rotationPitch
        return MathHelper.sqrt_float(ey * ey + ep * ep)
    }

    /**
     * True while swinging would be wrong: aiming or throwing something, holding something that isn't a weapon, or
     * backing off to heal with the opponent out of reach. This is what stops the bot waving its sword around while
     * it is rod spamming.
     */
    fun attackBlocked(): Boolean {
        val player = DuckDueller.mc.thePlayer ?: return true
        if (rodAiming || _usingProjectile || _usingPotion) return true
        val held = player.heldItem
        if (held != null) {
            val n = held.unlocalizedName.lowercase()
            if (n.contains("rod") || n.contains("bow") || n.contains("pearl") || n.contains("potion") || n.contains("apple")) {
                return true
            }
        }
        // still getting the rod hit in, or playing passive: only swing when they are actually in reach
        if (Adaptive.isRetreating() || Tactics.gateSince != 0L) {
            val opp = DuckDueller.bot?.opponent()
            if (opp == null || EntityUtils.getDistanceNoY(player, opp) > Tactics.SWING_RANGE) return true
        }
        return false
    }

    /**
     * One line for the screen about why the bot is or isn't swinging right now, so a "not swinging" report can say
     * exactly what was blocking it.
     */
    fun swingDebug(): String {
        val p = DuckDueller.mc.thePlayer ?: return ""
        val held = (p.heldItem?.unlocalizedName ?: "nothing").removePrefix("item.")
        val opp = DuckDueller.bot?.opponent()
        val d = if (opp != null) EntityUtils.getDistanceNoY(p, opp) else 0f
        val n = held.lowercase()
        val why = when {
            rodAiming -> "rod aiming"
            _usingProjectile -> "projectile flag"
            _usingPotion -> "potion flag"
            n.contains("rod") || n.contains("bow") || n.contains("pearl") || n.contains("potion") || n.contains("apple") -> "holding $held"
            (Adaptive.isRetreating() || Tactics.gateSince != 0L) && d > Tactics.SWING_RANGE -> "out of reach (gate)"
            !leftAC -> "auto clicker off"
            else -> "swinging"
        }
        return "swing: $why | held=$held | dist=${"%.1f".format(d)}"
    }

    fun leftClick() {
        if (DuckDueller.bot?.toggled() == true && DuckDueller.mc.thePlayer != null && (!DuckDueller.mc.thePlayer.isUsingItem || swordHeld()) && !attackBlocked()) {
            DuckDueller.mc.thePlayer.swingItem()
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, true)
            if (DuckDueller.mc.objectMouseOver != null && DuckDueller.mc.objectMouseOver.entityHit != null) {
                DuckDueller.mc.playerController.attackEntity(DuckDueller.mc.thePlayer, DuckDueller.mc.objectMouseOver.entityHit)
            }
        }
    }

    /**
     * One single use click with the held item, sent straight to the game instead of holding the right click key.
     * A held key is repeated by the game after a few ticks, and a repeat while the hook is out reels it in (which is
     * what costs rod durability). This can't repeat.
     */
    fun useItemOnce() {
        if (DuckDueller.bot?.toggled() != true) return
        lastRClickAt = System.currentTimeMillis()
        DuckDueller.mc.addScheduledTask {
            val p = DuckDueller.mc.thePlayer
            val w = DuckDueller.mc.theWorld
            val stack = p?.heldItem
            if (p != null && w != null && stack != null) {
                DuckDueller.mc.playerController.sendUseItem(p, w, stack)
                p.swingItem()
            }
        }
    }

    fun rClick(duration: Int) {
        if (DuckDueller.bot?.toggled() == true) {
            if (!rClickDown) {
                rClickDown()
                TimeUtils.setTimeout(this::rClickUp, duration)
            }
        }
    }

    /**
     * Draw and release the bow. Holds for [minHoldMs], then keeps holding (up to [maxExtraMs] more) until the aim is
     * within [projectileTolerance] of the target, so the arrow only leaves on a settled, accurate aim. Holding a fully
     * drawn bow a little longer costs nothing. [onRelease] runs right after the arrow is released.
     */
    fun bowShot(minHoldMs: Int, maxExtraMs: Int = 200, onRelease: () -> Unit) {
        if (DuckDueller.bot?.toggled() != true) return
        if (rClickDown) { // already holding right click: skip the shot but still finish, so the bot isn't stuck
            TimeUtils.setTimeout(onRelease, minHoldMs)
            return
        }
        rClickDown()
        val start = System.currentTimeMillis()
        bowReleaseAtMs = start + minHoldMs
        var deadline = start + minHoldMs + maxExtraMs
        // never hold past the projectile failsafe in onTick (1400ms after the flag was set)
        if (busySince > 0L) deadline = minOf(deadline, busySince + 1350)
        deadline = maxOf(deadline, start + minHoldMs)
        TimeUtils.setTimeout(fun () {
            waitForBowAim(deadline, onRelease)
        }, minHoldMs)
    }

    private fun waitForBowAim(deadline: Long, onRelease: () -> Unit) {
        if (aimError() <= projectileTolerance() || System.currentTimeMillis() >= deadline) {
            rClickUp()
            bowReleaseAtMs = 0L
            onRelease()
        } else {
            TimeUtils.setTimeout(fun () { waitForBowAim(deadline, onRelease) }, 10)
        }
    }

    /**
     * How close (degrees) the aim must be before an arrow is released: half the opponent's angular half-width,
     * so the shot lands well inside the hitbox. Tighter the further away they are.
     */
    fun projectileTolerance(): Float {
        val p = DuckDueller.mc.thePlayer ?: return 1f
        val o = DuckDueller.bot?.opponent() ?: return 1f
        val d = EntityUtils.getDistanceNoY(p, o).coerceAtLeast(1f)
        val halfWidthDeg = Math.toDegrees(atan2(0.3, d.toDouble())).toFloat()
        return (halfWidthDeg * 0.5f).coerceIn(0.2f, 1.5f)
    }

    /**
     * 1 while drawing the bow normally, falling to 0.05 over the last [bowSteadyWindowMs] before release.
     * 1 when not drawing.
     */
    private fun bowSteadiness(): Float {
        val release = bowReleaseAtMs
        if (release == 0L) return 1f
        val left = (release - System.currentTimeMillis()).toFloat()
        return (left / bowSteadyWindowMs).coerceIn(0.05f, 1f)
    }

    fun startLeftAC() {
        if (DuckDueller.bot?.toggled() == true && !attackBlocked()) {
            leftAC = true
        }
    }

    fun stopLeftAC() {
        // no need to check for toggled state here
        leftAC = false
    }

    fun startTracking() {
        tracking = true
    }

    fun stopTracking() {
        tracking = false
    }

    fun setUsingProjectile(proj: Boolean) {
        if (!proj) bowReleaseAtMs = 0L
        _usingProjectile = proj
    }

    fun isUsingProjectile(): Boolean {
        return _usingProjectile
    }

    fun setUsingPotion(potion: Boolean) {
        _usingPotion = potion
        if (!_usingPotion) {
            splashAim = 0.0
        }
    }

    fun isUsingPotion(): Boolean {
        return _usingPotion
    }

    fun setRunningAway(runningAway: Boolean) {
        _runningAway = runningAway
        runningRotations = null // make sure to clear this, otherwise running away gets buggy asf
    }

    fun isRunningAway(): Boolean {
        return _runningAway
    }

    private fun leftACFunc() {
        if (DuckDueller.bot?.toggled() == true && leftAC) {
            // blocking with the sword (block hitting) must not stop the swings
            if (!DuckDueller.mc.thePlayer.isUsingItem || swordHeld()) {
                val minCPS = DuckDueller.config?.minCPS ?: 10
                val maxCPS = DuckDueller.config?.maxCPS ?: 14

                if (System.currentTimeMillis() >= lastLeftClick + (1000 / RandomUtils.randomIntInRange(minCPS, maxCPS))) {
                    leftClick()
                    lastLeftClick = System.currentTimeMillis()
                }
            }
        }
    }

    private fun rClickDown() {
        if (DuckDueller.bot?.toggled() == true) {
            rClickDown = true
            lastRClickAt = System.currentTimeMillis()
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, true)
        }
    }

    // sword blocking for block hitting, kept apart from the rod/gap right clicks
    private var blockKey = false

    fun setBlocking(on: Boolean) {
        if (on == blockKey) return
        if (on && DuckDueller.bot?.toggled() != true) return
        blockKey = on
        KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, on)
    }

    fun isBlocking(): Boolean = blockKey

    fun leftACOn(): Boolean = leftAC

    // a sword in hand that is being "used" is just blocking, which never stops a swing in 1.8
    private fun swordHeld(): Boolean =
        DuckDueller.mc.thePlayer?.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true

    fun rClickUp() {
        if (DuckDueller.bot?.toggled() == true) {
            rClickDown = false
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, false)
        }
    }

    @SubscribeEvent
    fun onTick(ev: TickEvent.ClientTickEvent) {
        // failsafe: a projectile flag that never got cleared would stop the bot from swinging for the rest of the fight
        if (rodAiming || _usingProjectile) {
            val t = System.currentTimeMillis()
            if (busySince == 0L) {
                busySince = t
            } else if (t - busySince > 1400) {
                rodAiming = false
                _usingProjectile = false
                busySince = 0L
            }
        } else {
            busySince = 0L
        }

        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true) {
            if (leftAC) {
                leftACFunc()
            }

            if (leftClickDur > 0) {
                leftClickDur--
            } else {
                KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, false)
            }
        }
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true && tracking && DuckDueller.bot?.opponent() != null) {
            if (_runningAway) {
                _usingProjectile = false
            }
            val player = DuckDueller.mc.thePlayer
            val opponent = DuckDueller.bot?.opponent()!!
            var rotations = EntityUtils.getRotations(player, opponent, false)

            if (rodAiming && !_runningAway) {
                val rodRotations = solveRodAim(player, opponent)
                if (rodRotations != null) {
                    rotations = rodRotations
                }
            }

            if (rotations != null) {
                if (_runningAway) {
                    if (runningRotations == null) {
                        runningRotations = rotations
                        runningRotations!![0] += 180 + RandomUtils.randomDoubleInRange(-5.0, 5.0).toFloat()
                        runningRotations!![1] = 8f // look ahead while running, not down at the floor
                    }
                    rotations = runningRotations!!
                }

                if (_usingPotion) {
                    if (splashAim == 0.0) {
                        splashAim = RandomUtils.randomDoubleInRange(80.0, 90.0)
                    }
                    rotations[1] = splashAim.toFloat()
                }

                // smoothed (low-pass filtered) noise instead of a fresh random value every tick
                val lookRand = (DuckDueller.config?.lookRand ?: 0).toDouble()
                noiseYaw += (RandomUtils.randomDoubleInRange(-lookRand, lookRand).toFloat() - noiseYaw) * 0.25f
                noisePitch += (RandomUtils.randomDoubleInRange(-lookRand, lookRand).toFloat() - noisePitch) * 0.25f

                // slow, low-amplitude drift in the aim point so tracking wanders around the target
                // instead of locking on perfectly. kept tiny while aiming a projectile.
                val driftScale = if (rodAiming || _usingProjectile) 0.08f else 0.7f
                val t = System.currentTimeMillis() / 1000.0
                val driftYaw = (sin(t * 1.7 + aimPhase) * 0.8 + sin(t * 3.1 + aimPhase * 2) * 0.25).toFloat() * driftScale
                val driftPitch = (cos(t * 1.3 + aimPhase) * 0.45).toFloat() * driftScale

                // bow: the random aim noise fades out as the release gets close, so the arrow leaves dead on target
                val noiseScale = if (_usingProjectile && !rodAiming) bowSteadiness() else 1f
                val newYaw = rotations[0] + noiseYaw * noiseScale + driftYaw
                val newPitch = (rotations[1] + noisePitch * noiseScale + driftPitch).coerceIn(-90f, 90f)

                // how fast is the target moving? lets the render-frame follower lead it instead of lagging behind
                val nowNs = System.nanoTime()
                val dtT = (nowNs - lastTargetNs) / 1_000_000_000.0f
                if (hasTarget && dtT in 0.02f..0.15f) {
                    val dY = MathHelper.wrapAngleTo180_float(newYaw - targetYaw)
                    val dP = newPitch - targetPitch
                    if (abs(dY) < 40f && abs(dP) < 40f) {
                        targetYawRate += ((dY / dtT).coerceIn(-1200f, 1200f) - targetYawRate) * 0.6f
                        targetPitchRate += ((dP / dtT).coerceIn(-800f, 800f) - targetPitchRate) * 0.6f
                    } else {
                        targetYawRate = 0f
                        targetPitchRate = 0f
                    }
                } else {
                    targetYawRate = 0f
                    targetPitchRate = 0f
                }
                lastTargetNs = nowNs

                targetYaw = newYaw
                targetPitch = newPitch

                val fast = rodAiming || _usingProjectile
                val factor = if (fast) 1.0f else when (EntityUtils.getDistanceNoY(player, opponent)) {
                    in 0f..10f -> 1.0f
                    in 10f..20f -> 0.85f
                    in 20f..30f -> 0.65f
                    else -> 0.45f
                }
                val boost = if (rodAiming) rodSpeedBoost else speedBoost

                // config values are degrees per tick, convert to degrees per second
                maxSpeedH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor * 20f * boost
                maxSpeedV = maxOf((DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor * 20f * boost, if (rodAiming) 600f else 250f)
                hasTarget = true
            }
        } else {
            hasTarget = false
        }
    }

    /**
     * Runs every rendered frame. Moves the camera toward the aim target with limited acceleration, like a real
     * mouse hand would: it speeds up, then slows down as it gets close, instead of jumping once per tick.
     */
    @SubscribeEvent
    fun onRender(ev: TickEvent.RenderTickEvent) {
        if (ev.phase != TickEvent.Phase.START) return

        val now = System.nanoTime()
        val dt = (now - lastFrameNs) / 1_000_000_000.0f
        lastFrameNs = now

        val player = DuckDueller.mc.thePlayer
        if (player == null || DuckDueller.bot?.toggled() != true || !tracking || !hasTarget) {
            yawVel = 0f
            pitchVel = 0f
            smValid = false
            resetOvershoot()
            return
        }
        if (dt <= 0f || dt > 0.1f) return // first frame after a pause or a lag spike

        // the target was last updated up to a tick ago, move it forward by how far it has probably travelled since
        val sinceTick = ((now - lastTargetNs) / 1_000_000_000.0f).coerceIn(0f, 0.08f)
        val goalYaw = targetYaw + targetYawRate * sinceTick
        val goalPitch = targetPitch + targetPitchRate * sinceTick

        // the aim point itself is eased toward the goal every frame, so a sudden change in where the target is
        // (a new rod solution, a direction change) becomes a smooth glide instead of a snap
        if (!smValid) {
            smYaw = player.rotationYaw
            smPitch = player.rotationPitch
            smValid = true
        }
        val tau = if (rodAiming) 0.012f else 0.028f
        val a = 1f - exp(-dt / tau)
        smYaw += MathHelper.wrapAngleTo180_float(goalYaw - smYaw) * a
        smPitch += (goalPitch - smPitch) * a
        smYaw = player.rotationYaw + MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)

        var errYaw = MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)
        var errPitch = smPitch - player.rotationPitch

        val humanize = DuckDueller.config?.humanizedAim != false
        val bow = _usingProjectile && !rodAiming && !_usingPotion
        val steady = if (bow) bowSteadiness() else 1f
        // overshoot: full on melee flicks, small on the bow while drawing (gone before release), never on rod/pots
        val allowOvershoot = !rodAiming && !_usingPotion && (!bow || steady > 0.6f)
        val tremorScale = when {
            rodAiming -> 0.25
            bow -> 0.4 * steady
            _usingPotion -> 0.4
            else -> 1.0
        }

        // the rod has a tight timing window, so it keeps the exact tuned speed profile
        if (humanize && !rodAiming) {
            updateMultipliers(now, dt)
        } else {
            stiffMul = 1f; accelMul = 1f; speedMul = 1f
        }

        if (humanize && (allowOvershoot || (bow && flickActive))) {
            if (bow) {
                updateOvershoot(now, dt, errYaw, errPitch, 0.5, 1.5f, 0.6f)
                if (!allowOvershoot) overshootReached = true // release is close: settle back now
            } else {
                updateOvershoot(now, dt, errYaw, errPitch, 0.65, 3.5f, 1.5f)
            }
            errYaw += overshootYaw
            errPitch += overshootPitch
            if (flickActive && !overshootReached && sqrt(errYaw * errYaw + errPitch * errPitch) < 0.5f) {
                overshootReached = true // got to the overshot point, now start settling back
            }
        } else {
            resetOvershoot()
        }

        val speedH = maxSpeedH * speedMul
        val speedV = maxSpeedV * speedMul

        val wantYawVel = (errYaw * stiffness * stiffMul + targetYawRate).coerceIn(-speedH, speedH)
        val wantPitchVel = (errPitch * stiffness * stiffMul + targetPitchRate).coerceIn(-speedV, speedV)

        yawVel = approach(yawVel, wantYawVel, speedH * accelTime * accelMul * dt)
        pitchVel = approach(pitchVel, wantPitchVel, speedV * accelTime * accelMul * dt)

        var stepYaw = yawVel * dt
        var stepPitch = pitchVel * dt

        // never step past the target
        if (stepYaw * errYaw > 0f && abs(stepYaw) > abs(errYaw)) stepYaw = errYaw
        if (stepPitch * errPitch > 0f && abs(stepPitch) > abs(errPitch)) stepPitch = errPitch

        if (humanize) {
            // tremor is a position, so apply only how much it changed since last frame (frame-rate independent)
            val t = now / 1_000_000_000.0
            val ty = ((sin(t * 2 * PI * tremorFreqA + tremorPhaseA) * 0.6 +
                    sin(t * 2 * PI * tremorFreqB + tremorPhaseB) * 0.4) * tremorAmp * tremorScale).toFloat()
            val tp = ((cos(t * 2 * PI * tremorFreqB * 0.93 + tremorPhaseA) * 0.6 +
                    sin(t * 2 * PI * tremorFreqA * 1.07 + tremorPhaseB) * 0.4) * tremorAmp * 0.8 * tremorScale).toFloat()
            stepYaw += ty - lastTremorYaw
            stepPitch += tp - lastTremorPitch
            lastTremorYaw = ty
            lastTremorPitch = tp
        }

        // setAngles is what real mouse movement uses, it keeps the previous rotation in sync so the camera
        // interpolates correctly between ticks. units are mouse counts (0.15 degrees each)
        player.setAngles(stepYaw / 0.15f, -stepPitch / 0.15f)
    }

    /**
     * Every 150-650ms pick new random stiffness / acceleration / top-speed multipliers, and ease toward them so the
     * hand speeds up and slows down unevenly instead of moving with one fixed profile.
     */
    private fun updateMultipliers(now: Long, dt: Float) {
        if (now >= nextRerollNs) {
            stiffMulTarget = RandomUtils.randomDoubleInRange(0.8, 1.25).toFloat()
            accelMulTarget = RandomUtils.randomDoubleInRange(0.6, 1.4).toFloat()
            speedMulTarget = RandomUtils.randomDoubleInRange(0.88, 1.12).toFloat()
            nextRerollNs = now + RandomUtils.randomIntInRange(150, 650) * 1_000_000L
        }
        val k = (dt * 4f).coerceAtMost(1f)
        stiffMul += (stiffMulTarget - stiffMul) * k
        accelMul += (accelMulTarget - accelMul) * k
        speedMul += (speedMulTarget - speedMul) * k
    }

    /**
     * When the aim error suddenly gets big (a flick), sometimes aim a little past the target, proportional to how
     * far the flick is. Once that point is reached (or after 800ms), the overshoot decays back to zero, which reads as
     * a small correction back onto the target.
     */
    private fun updateOvershoot(
        now: Long, dt: Float, errYaw: Float, errPitch: Float,
        chance: Double, capYaw: Float, capPitch: Float
    ) {
        val errMag = sqrt(errYaw * errYaw + errPitch * errPitch)

        if (!flickActive && errMag > flickStartDeg) {
            flickActive = true
            flickStartNs = now
            overshootReached = false
            if (RandomUtils.randomDoubleInRange(0.0, 1.0) < chance) {
                val f = RandomUtils.randomDoubleInRange(0.04, 0.12).toFloat()
                overshootYaw = (errYaw * f).coerceIn(-capYaw, capYaw)
                overshootPitch = (errPitch * f * 0.6f).coerceIn(-capPitch, capPitch)
            } else {
                overshootYaw = 0f
                overshootPitch = 0f
            }
        }

        if (flickActive) {
            if (now - flickStartNs > 800_000_000L) overshootReached = true
            if (overshootReached) {
                // settle back faster on the bow so it's done before release
                val decay = exp(-dt * if (_usingProjectile) 14f else 7f)
                overshootYaw *= decay
                overshootPitch *= decay
                if (abs(overshootYaw) < 0.05f && abs(overshootPitch) < 0.05f && errMag < 2f) {
                    resetOvershoot()
                }
            }
        }
    }

    private fun resetOvershoot() {
        flickActive = false
        overshootReached = false
        overshootYaw = 0f
        overshootPitch = 0f
    }

    private fun approach(current: Float, target: Float, maxDelta: Float): Float {
        return if (current < target) minOf(current + maxDelta, target) else maxOf(current - maxDelta, target)
    }

    /**
     * Aim for a fishing rod cast. The hook is launched at 1.5 blocks/tick along the look direction, then each tick
     * it moves, loses 0.04 vertical speed to gravity and keeps 92% of its speed to drag. This simulates that to find
     * the pitch that puts the hook at the target's body height at the target's distance, and leads a moving target
     * by the hook's flight time.
     */
    private var selfVelX = 0.0
    private var selfVelZ = 0.0
    private var selfVelAt = 0L

    private fun solveRodAim(player: EntityPlayer, target: Entity): FloatArray? {
        val yawRad = Math.toRadians(player.rotationYaw.toDouble())
        // the hook leaves from where we will be when the click lands (a couple of ticks from now), not from where
        // we are standing while we aim
        // our own motion is smoothed: a strafe flip changes the raw per-tick velocity from one tick to the next, which
        // used to make the aim point jump sideways right when the cast went out
        val nowMs = System.currentTimeMillis()
        if (nowMs - selfVelAt > 250) { selfVelX = player.posX - player.prevPosX; selfVelZ = player.posZ - player.prevPosZ }
        else if (nowMs - selfVelAt > 15) {
            selfVelX += ((player.posX - player.prevPosX) - selfVelX) * 0.3
            selfVelZ += ((player.posZ - player.prevPosZ) - selfVelZ) * 0.3
        }
        selfVelAt = nowMs
        val selfAhead = 1.6
        val sx = player.posX + selfVelX.coerceIn(-0.3, 0.3) * selfAhead - cos(yawRad) * 0.16
        val sy = player.posY + player.eyeHeight - 0.1
        val sz = player.posZ + selfVelZ.coerceIn(-0.3, 0.3) * selfAhead - sin(yawRad) * 0.16

        // target velocity per tick, clamped so a single odd frame can't throw the aim off
        val horizon = (if (rodFlightTicks > 0.0) rodFlightTicks else 5.0) * Adaptive.rodLeadScale() + 2.0 * Adaptive.rodLeadScale()
        val model = OpponentModel.leadVelocity(horizon)
        val vx = model?.get(0) ?: (target.posX - target.prevPosX).coerceIn(-0.4, 0.4)
        val vz = model?.get(1) ?: (target.posZ - target.prevPosZ).coerceIn(-0.4, 0.4)
        val aimY = target.posY + target.height * 0.5

        rodFlightTicks = -1.0
        var flight = 0.0
        var pitch = 0.0
        var yaw = 0.0
        var solved = false

        for (i in 0 until 3) {
            val lead = flight * Adaptive.rodLeadScale() + 2.0 * Adaptive.rodLeadScale() // usually less than the full lead, players change direction a lot
            val dx = (target.posX + vx * lead) - sx
            val dz = (target.posZ + vz * lead) - sz
            val horiz = sqrt(dx * dx + dz * dz)
            if (horiz < 0.5) return null

            val sol = solveRodPitch(horiz, aimY - sy) ?: return if (solved) buildRotations(player, yaw, pitch) else null
            pitch = sol[0]
            flight = sol[1]
            yaw = atan2(dz, dx) * 180.0 / Math.PI - 90.0
            solved = true
        }

        rodFlightTicks = flight
        return buildRotations(player, yaw, pitch)
    }

    private fun buildRotations(player: EntityPlayer, yaw: Double, pitch: Double): FloatArray {
        return floatArrayOf(
            player.rotationYaw + MathHelper.wrapAngleTo180_float(yaw.toFloat() - player.rotationYaw),
            pitch.toFloat()
        )
    }

    /**
     * @return {pitch, flight time in ticks} for the flattest arc that reaches the given horizontal distance at the
     * given height offset, or null if the hook can't get there
     */
    private fun solveRodPitch(horiz: Double, dy: Double): DoubleArray? {
        var bestPitch = 0.0
        var bestErr = Double.MAX_VALUE
        var bestTicks = 0.0

        var pitch = 45.0
        while (pitch >= -30.0) { // flattest arcs first
            val rad = Math.toRadians(pitch)
            var hs = 1.5 * cos(rad)
            var vy = -1.5 * sin(rad)
            var h = 0.0
            var y = 0.0

            var n = 0
            while (n < 60) {
                val nh = h + hs
                val ny = y + vy
                n++
                if (nh >= horiz) {
                    if (nh > h) {
                        val frac = (horiz - h) / (nh - h)
                        val yAt = y + (ny - y) * frac
                        val err = abs(yAt - dy)
                        if (err < bestErr - 0.02) {
                            bestErr = err
                            bestPitch = pitch
                            bestTicks = (n - 1) + frac
                        }
                    }
                    break
                }
                h = nh
                y = ny
                vy = (vy - 0.04) * 0.92
                hs *= 0.92
            }
            pitch -= 0.25
        }

        return if (bestErr < 0.5) doubleArrayOf(bestPitch, bestTicks) else null
    }

}
