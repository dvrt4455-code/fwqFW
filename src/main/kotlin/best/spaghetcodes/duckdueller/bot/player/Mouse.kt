package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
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
    // melee: lock straight onto their hitbox every frame, fast and tight (set every tick, read every frame)
    @Volatile private var meleeLock = false
    private val meleeMaxH = 1100f   // degrees per second
    private val meleeMaxV = 700f
    private val meleeStiffness = 45f
    private val meleeAccel = 30f
    private val rodSpeedBoost = 2.2f // rod aim: quick, but at a speed a hand moves at (4x used to snap)

    // set every tick by the rod gate while the bot is rodding: aim at the hook's solution all the time (pitched up
    // for the arc, leading where they run) instead of at their body, so a cast never has to snap the camera up
    @Volatile var rodPreAim = false
    private var wrongItemSince = 0L
    // the rod aim point is smoothed: a strafe flip or a jump in the lead moves it over a few ticks, not at once
    private var rodSmYaw = 0f
    private var rodSmPitch = 0f
    private var rodSmValid = false
    // how quick the hand is on the rod this moment, re-rolled every few hundred ms
    private var rodHandMul = 1f
    private var rodHandRollAt = 0L

    // ---- bow ----
    // when the current draw started and when the arrow is planned to leave (ms), 0 when not drawing
    @Volatile private var bowDrawStartMs = 0L
    @Volatile private var bowReleaseAtMs = 0L
    // humanization fades out over this long before the release, so the hand is steady when the arrow leaves
    private val bowSteadyWindowMs = 300f
    // small hand tremor while drawing (only on the bow), two mixed sines in the 7-13 Hz range
    private val tremorFreqA = RandomUtils.randomDoubleInRange(7.5, 10.5)
    private val tremorFreqB = RandomUtils.randomDoubleInRange(10.5, 13.0)
    private val tremorPhaseA = RandomUtils.randomDoubleInRange(0.0, 6.28)
    private val tremorPhaseB = RandomUtils.randomDoubleInRange(0.0, 6.28)
    private var lastTremorYaw = 0f
    private var lastTremorPitch = 0f
    // flight time in ticks of the most recent arrow solution, or -1
    @Volatile var bowFlightTicks = -1.0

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
        if (best.spaghetcodes.duckdueller.bot.features.Brain.rodding()) {
            val opp = DuckDueller.bot?.opponent()
            if (opp == null || EntityUtils.getDistanceNoY(player, opp) > maxOf(Tactics.SWING_RANGE, Tactics.theirReach() + 0.3f)) return true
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
            best.spaghetcodes.duckdueller.bot.features.Brain.rodding() && d > Tactics.SWING_RANGE -> "out of reach (rodding)"
            !leftAC -> "auto clicker off"
            else -> "swinging"
        }
        return "swing: $why | held=$held | dist=${"%.1f".format(d)}"
    }

    fun leftClick() {
        if (DuckDueller.bot?.toggled() == true && DuckDueller.mc.thePlayer != null && DuckDueller.config?.autoClick != false &&
            (!DuckDueller.mc.thePlayer.isUsingItem || swordHeld()) && !attackBlocked() && Tactics.attackAllowed() &&
            // no swing in the first 3 ticks of a knockback: the attack slows our own movement, and doing that on the
            // knockback tick is what the server lagged us back for (5 of 7 lag backs, all right after being hit)
            DuckDueller.mc.thePlayer.hurtTime < 8) {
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
     * Draw and release the bow. Holds for [minHoldMs], then keeps holding (up to [maxExtraMs] more) until the aim
     * is within [projectileTolerance] of the solved arrow aim, so the arrow only leaves on a settled aim. A fully
     * drawn bow loses nothing by being held a moment longer. [onRelease] runs right after the release.
     */
    fun bowShot(minHoldMs: Int, maxExtraMs: Int = 200, onRelease: () -> Unit) {
        if (DuckDueller.bot?.toggled() != true) return
        if (rClickDown) { // already holding right click: skip the shot but still finish, so the bot isn't stuck
            TimeUtils.setTimeout(onRelease, minHoldMs)
            return
        }
        rClickDown()
        val start = System.currentTimeMillis()
        bowDrawStartMs = start
        bowReleaseAtMs = start + minHoldMs
        var deadline = start + minHoldMs + maxExtraMs
        // never hold past the projectile failsafe in onTick (1400 ms after the flag was set)
        if (busySince > 0L) deadline = minOf(deadline, busySince + 1350)
        deadline = maxOf(deadline, start + minHoldMs)
        TimeUtils.setTimeout(fun () {
            waitForBowAim(deadline, onRelease)
        }, minHoldMs)
    }

    private fun waitForBowAim(deadline: Long, onRelease: () -> Unit) {
        if (aimError() <= projectileTolerance() || System.currentTimeMillis() >= deadline) {
            DebugLog.event("ARROW released aimErr=${"%.2f".format(aimError())} tol=${"%.2f".format(projectileTolerance())} flight=${"%.1f".format(bowFlightTicks)}")
            rClickUp()
            bowDrawStartMs = 0L
            bowReleaseAtMs = 0L
            onRelease()
        } else {
            TimeUtils.setTimeout(fun () { waitForBowAim(deadline, onRelease) }, 10)
        }
    }

    /**
     * How close (degrees) the aim must be before an arrow is released. Arrows hit anything whose box, grown by 0.3
     * on every side, they pass through, so a player is a 1.2 wide target. The release waits for 40% of that half
     * angle (the arrow has its own random spread of about 0.4 degrees on top).
     */
    fun projectileTolerance(): Float {
        val p = DuckDueller.mc.thePlayer ?: return 1f
        val o = DuckDueller.bot?.opponent() ?: return 1f
        val d = EntityUtils.getDistanceNoY(p, o).coerceAtLeast(1f)
        val halfDeg = Math.toDegrees(atan2(0.6, d.toDouble())).toFloat()
        return (halfDeg * 0.4f).coerceIn(0.25f, 2.0f)
    }

    /** 1 while drawing normally, falling to 0 over the last [bowSteadyWindowMs] before the planned release */
    private fun bowSteadiness(): Float {
        val release = bowReleaseAtMs
        if (release == 0L) return 1f
        return ((release - System.currentTimeMillis()) / bowSteadyWindowMs).coerceIn(0f, 1f)
    }

    /**
     * Arrow speed (blocks per tick) for a draw released at [releaseMs]. 1.8.9 ItemBow: t = draw ticks / 20,
     * f = (t^2 + 2t) / 3 capped at 1, arrow speed = 3f. Full power after 20 ticks (one second).
     */
    private fun arrowSpeedAt(releaseMs: Long): Double {
        val start = bowDrawStartMs
        if (start == 0L) return 3.0
        val ticks = ((releaseMs - start) / 50.0 - 1.0).coerceAtLeast(0.0) // the use packet goes out on the next tick
        val t = ticks / 20.0
        return ((t * t + 2.0 * t) / 3.0).coerceIn(0.1, 1.0) * 3.0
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
        if (!proj) {
            bowDrawStartMs = 0L
            bowReleaseAtMs = 0L
        }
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
        // durability guard, before the game reads the keys this tick: the use key held down with the rod in hand and
        // a hook out would reel it in, which costs durability. the hook is always dropped by switching hotbar slots
        // instead, so the use key never stays down on a rod with a hook out
        if (ev.phase == TickEvent.Phase.START) {
            val p = DuckDueller.mc.thePlayer
            // (also for a couple of seconds after a cast: with high ping our client may not have seen the hook yet)
            val hookMaybeOut = p != null && (p.fishEntity != null || System.currentTimeMillis() - best.spaghetcodes.duckdueller.bot.features.Adaptive.lastRodCast < 2000)
            if (p != null && hookMaybeOut && DuckDueller.bot?.toggled() == true &&
                p.heldItem?.unlocalizedName?.lowercase()?.contains("rod") == true &&
                DuckDueller.mc.gameSettings.keyBindUseItem.isKeyDown) {
                rClickDown = false
                blockKey = false
                KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, false)
            }
        }
        // the rod / bow flags with neither in hand for more than 3 ticks: they are stale, clear them (a cast selects the
        // rod within ~30ms of setting them, so this never cuts a real one short)
        val heldNow = DuckDueller.mc.thePlayer?.heldItem?.unlocalizedName?.lowercase() ?: ""
        if ((rodAiming || _usingProjectile) && heldNow.contains("sword") && !_usingPotion) {
            if (wrongItemSince == 0L) wrongItemSince = System.currentTimeMillis()
            else if (System.currentTimeMillis() - wrongItemSince > 150) {
                rodAiming = false
                _usingProjectile = false
                rodPreAim = false
                wrongItemSince = 0L
            }
        } else {
            wrongItemSince = 0L
        }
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

            meleeLock = !rodAiming && !rodPreAim && !_usingProjectile && !_runningAway && !_usingPotion &&
                    EntityUtils.getDistanceNoY(player, opponent) < 7f
            val bowing = _usingProjectile && !rodAiming && !_usingPotion && !_runningAway &&
                    player.heldItem?.unlocalizedName?.lowercase()?.contains("bow") == true
            if (bowing) {
                // bow: aim from the real arrow physics instead of the distance guesses in getRotations
                rodSmValid = false
                val bowRotations = solveBowAim(player, opponent)
                if (bowRotations != null) {
                    rotations = bowRotations
                }
            } else if ((rodAiming || rodPreAim) && !_runningAway && !_usingPotion) {
                val rodRotations = solveRodAim(player, opponent)
                if (rodRotations != null) {
                    if (!rodSmValid) {
                        // start from where we are looking, then ease toward the solution
                        rodSmYaw = player.rotationYaw
                        rodSmPitch = player.rotationPitch
                        rodSmValid = true
                    }
                    // the faster we move sideways, the faster the solution itself moves: smooth it less, or the aim
                    // trails our own strafe by a tick or so (2-3 degrees at rod range, enough to miss)
                    val ourSide = kotlin.math.abs(selfVelX * kotlin.math.cos(Math.toRadians(player.rotationYaw.toDouble())) +
                            selfVelZ * kotlin.math.sin(Math.toRadians(player.rotationYaw.toDouble())))
                    val follow = (0.45 + (ourSide / 0.22).coerceIn(0.0, 1.0) * 0.45).toFloat()
                    rodSmYaw += MathHelper.wrapAngleTo180_float(rodRotations[0] - rodSmYaw) * follow
                    rodSmPitch += (rodRotations[1] - rodSmPitch) * 0.4f
                    rotations = floatArrayOf(player.rotationYaw + MathHelper.wrapAngleTo180_float(rodSmYaw - player.rotationYaw), rodSmPitch)
                } else {
                    rodSmValid = false
                }
            } else {
                rodSmValid = false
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
                val driftScale = if (rodAiming || _usingProjectile) 0.08f else if (meleeLock) 0f else 0.7f
                val t = System.currentTimeMillis() / 1000.0
                val driftYaw = (sin(t * 1.7 + aimPhase) * 0.8 + sin(t * 3.1 + aimPhase * 2) * 0.25).toFloat() * driftScale
                val driftPitch = (cos(t * 1.3 + aimPhase) * 0.45).toFloat() * driftScale

                // bow: the random aim noise is still there while drawing, but fades out before the release
                val bowing = _usingProjectile && !rodAiming && !_usingPotion
                val noiseScale = if (bowing) bowSteadiness() else if (meleeLock) 0f else 1f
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
                val nowR = System.currentTimeMillis()
                if (nowR >= rodHandRollAt) {
                    rodHandMul = RandomUtils.randomDoubleInRange(0.8, 1.15).toFloat()
                    rodHandRollAt = nowR + RandomUtils.randomIntInRange(250, 600)
                }
                val boost = if (rodAiming) rodSpeedBoost * rodHandMul else speedBoost

                // config values are degrees per tick, convert to degrees per second
                maxSpeedH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor * 20f * boost
                maxSpeedV = maxOf((DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor * 20f * boost, if (rodAiming) 260f * rodHandMul else 250f)
                hasTarget = true
            }
        } else {
            hasTarget = false
            meleeLock = false
        }
    }

    /**
     * Melee aim point, worked out fresh every frame: from our eyes (where the game casts the attack ray from this
     * frame) to the middle of their hitbox as it is this tick (the box the ray is tested against), at our eye height
     * clamped into their body. The middle leaves the most room either side when they strafe.
     */
    private fun meleeGoal(player: EntityPlayer, opp: Entity, partial: Float): FloatArray {
        val eye = player.getPositionEyes(partial)
        val box = opp.entityBoundingBox
        val cx = (box.minX + box.maxX) / 2.0
        val cz = (box.minZ + box.maxZ) / 2.0
        val cy = eye.yCoord.coerceIn(box.minY + 0.25, box.maxY - 0.2)
        val dx = cx - eye.xCoord
        val dy = cy - eye.yCoord
        val dz = cz - eye.zCoord
        val h = sqrt(dx * dx + dz * dz).coerceAtLeast(0.05)
        val yaw = (atan2(dz, dx) * 180.0 / Math.PI - 90.0).toFloat()
        val pitch = (-(atan2(dy, h) * 180.0 / Math.PI)).toFloat()
        return floatArrayOf(player.rotationYaw + MathHelper.wrapAngleTo180_float(yaw - player.rotationYaw), pitch.coerceIn(-90f, 90f))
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
            return
        }
        if (dt <= 0f || dt > 0.1f) return // first frame after a pause or a lag spike

        val opp = DuckDueller.bot?.opponent()
        if (meleeLock && opp != null) {
            // melee: no easing, no noise. pull hard onto the hitbox every frame, as fast as it moves
            val g = meleeGoal(player, opp, ev.renderTickTime)
            targetYaw = g[0]
            targetPitch = g[1]
            val errYaw = MathHelper.wrapAngleTo180_float(g[0] - player.rotationYaw)
            val errPitch = g[1] - player.rotationPitch
            val wantYawVel = (errYaw * meleeStiffness).coerceIn(-meleeMaxH, meleeMaxH)
            val wantPitchVel = (errPitch * meleeStiffness).coerceIn(-meleeMaxV, meleeMaxV)
            yawVel = approach(yawVel, wantYawVel, meleeMaxH * meleeAccel * dt)
            pitchVel = approach(pitchVel, wantPitchVel, meleeMaxV * meleeAccel * dt)
            var sy = yawVel * dt
            var sp = pitchVel * dt
            if (sy * errYaw > 0f && abs(sy) > abs(errYaw)) sy = errYaw
            if (sp * errPitch > 0f && abs(sp) > abs(errPitch)) sp = errPitch
            smValid = false
            player.setAngles(sy / 0.15f, -sp / 0.15f)
            return
        }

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
        val tau = if (rodAiming) 0.024f else 0.028f
        val a = 1f - exp(-dt / tau)
        smYaw += MathHelper.wrapAngleTo180_float(goalYaw - smYaw) * a
        smPitch += (goalPitch - smPitch) * a
        smYaw = player.rotationYaw + MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)

        val errYaw = MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)
        val errPitch = smPitch - player.rotationPitch

        val wantYawVel = (errYaw * stiffness + targetYawRate).coerceIn(-maxSpeedH, maxSpeedH)
        val wantPitchVel = (errPitch * stiffness + targetPitchRate).coerceIn(-maxSpeedV, maxSpeedV)

        yawVel = approach(yawVel, wantYawVel, maxSpeedH * accelTime * dt)
        pitchVel = approach(pitchVel, wantPitchVel, maxSpeedV * accelTime * dt)

        var stepYaw = yawVel * dt
        var stepPitch = pitchVel * dt

        // never step past the target
        if (stepYaw * errYaw > 0f && abs(stepYaw) > abs(errYaw)) stepYaw = errYaw
        if (stepPitch * errPitch > 0f && abs(stepPitch) > abs(errPitch)) stepPitch = errPitch

        // bow only: a tiny hand tremor while drawing, gone by the time the arrow is released. applied as the change
        // since last frame, so it doesn't depend on frame rate
        val bowing = _usingProjectile && !rodAiming && !_usingPotion && bowDrawStartMs > 0L &&
                DuckDueller.config?.humanizedBow != false
        val tremorScale = if (bowing) 0.05 * bowSteadiness() else 0.0
        val tsec = now / 1_000_000_000.0
        val ty = ((sin(tsec * 2 * PI * tremorFreqA + tremorPhaseA) * 0.6 + sin(tsec * 2 * PI * tremorFreqB + tremorPhaseB) * 0.4) * tremorScale).toFloat()
        val tp = ((cos(tsec * 2 * PI * tremorFreqB * 0.93 + tremorPhaseA) * 0.6 + sin(tsec * 2 * PI * tremorFreqA * 1.07 + tremorPhaseB) * 0.4) * tremorScale * 0.8).toFloat()
        stepYaw += ty - lastTremorYaw
        stepPitch += tp - lastTremorPitch
        lastTremorYaw = ty
        lastTremorPitch = tp

        // setAngles is what real mouse movement uses, it keeps the previous rotation in sync so the camera
        // interpolates correctly between ticks. units are mouse counts (0.15 degrees each)
        player.setAngles(stepYaw / 0.15f, -stepPitch / 0.15f)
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

        // OUR movement. In 1.8.9 the hook does not take on the thrower's speed, but it is spawned where we are on the
        // server when the cast arrives: the click goes out on the next tick (plus the aim settling), and by then a
        // strafing / sprinting bot has moved up to half a block. Aim from that point, not from where we stand now.
        // Light smoothing only, so a strafe flip shows up within a tick or two.
        val nowMs = System.currentTimeMillis()
        val rawVX = (player.posX - player.prevPosX).coerceIn(-0.45, 0.45)
        val rawVZ = (player.posZ - player.prevPosZ).coerceIn(-0.45, 0.45)
        if (nowMs - selfVelAt > 250) { selfVelX = rawVX; selfVelZ = rawVZ }
        else if (nowMs - selfVelAt > 15) {
            selfVelX += (rawVX - selfVelX) * 0.6
            selfVelZ += (rawVZ - selfVelZ) * 0.6
        }
        selfVelAt = nowMs
        // ticks until the hook exists: one for the click to reach the server, more while the aim is still swinging in
        val launchTicks = 1.0 + (aimError() / 15.0).coerceIn(0.0, 1.5)
        val sx = player.posX + selfVelX * launchTicks - cos(yawRad) * 0.16
        val sy = player.posY + player.eyeHeight - 0.1
        val sz = player.posZ + selfVelZ * launchTicks - sin(yawRad) * 0.16

        // THEIR movement, split into toward/away from us and sideways (strafing)
        // the opponent's real position (not the one drawn smoothed on screen): the strafe model works from it too
        val useTrue = target === DuckDueller.bot?.opponent() && OpponentModel.trueX != 0.0
        val tX = if (useTrue) OpponentModel.trueX else target.posX
        val tZ = if (useTrue) OpponentModel.trueZ else target.posZ
        val netTicks = networkLeadTicks(player) - (if (useTrue) 0.5 else 0.0)
        // the whole time until the hook gets there, ping included (it is most of it at 150-200ms)
        val horizon = (if (rodFlightTicks > 0.0) rodFlightTicks else 5.0) + launchTicks + 1.0 + netTicks
        val model = OpponentModel.leadVelocity(horizon)
        val vx = model?.get(0) ?: (target.posX - target.prevPosX).coerceIn(-0.4, 0.4)
        val vz = model?.get(1) ?: (target.posZ - target.prevPosZ).coerceIn(-0.4, 0.4)

        // the toward/away part keeps the learned scale. the sideways part is what makes a strafer dodge a rod aimed
        // at where he is: lead it by the full time the hook needs (never less than 85% of it, whatever was learned),
        // and go a little past that in the direction he is strafing (the hook is about 1.2 wide against a player
        // box, so a small overshoot still hits if he keeps going and catches him if he speeds up)
        // someone in the air can't change direction until they land: lead them fully, no learned damping
        val inAir = target is EntityPlayer && !target.onGround
        val radScale = if (inAir) 1.0 else Adaptive.rodLeadScale()
        val latScale = if (inAir) 1.0 else maxOf(Adaptive.rodLeadScale(), 0.85) * 1.1
        val strafeOvershoot = if (inAir) 0.0 else 0.2

        rodFlightTicks = -1.0
        var flight = 5.0
        var pitch = 0.0
        var yaw = 0.0
        var solved = false

        for (i in 0 until 4) {
            val leadT = flight + launchTicks + 1.0 + netTicks // + the hook moves first on the server tick after it spawns
            // their body centre where they will be: follows a jump up and back down to the ground
            val aimY = (if (target is EntityPlayer) OpponentModel.predictY(target, leadT) else target.posY) + target.height * 0.5
            val bx = tX - sx
            val bz = tZ - sz
            val bd = sqrt(bx * bx + bz * bz).coerceAtLeast(0.5)
            val ux = bx / bd
            val uz = bz / bd
            val vr = vx * ux + vz * uz
            val vlx = vx - vr * ux
            val vlz = vz - vr * uz
            val lat = sqrt(vlx * vlx + vlz * vlz)

            var px = tX + vr * ux * leadT * radScale
            var pz = tZ + vr * uz * leadT * radScale
            // a back-and-forth strafer: aim where his A/D pattern puts him when the hook arrives (or the middle of
            // his strafe when that is too uncertain). in the air he can't turn, so lead him straight
            val strafe = if (inAir || target !is EntityPlayer) null else OpponentModel.strafeOffset(leadT)
            if (strafe != null) {
                px += strafe[0]
                pz += strafe[1]
            } else {
                // someone running one way (or not strafing at all): straight lead, a little past it if he is moving
                px += vlx * leadT * latScale
                pz += vlz * leadT * latScale
                if (lat > 0.06) {
                    px += vlx / lat * strafeOvershoot
                    pz += vlz / lat * strafeOvershoot
                }
            }

            // corrections learned from this game's misses: lead (along their strafe), side (our right), length

            val dx = px - sx
            val dz = pz - sz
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

    /**
     * Arrow aim from the 1.8.9 physics. The arrow leaves from eye height - 0.1, 0.16 to the side, at the speed the
     * draw will have at release, and each tick it moves, then keeps 99% of its speed and loses 0.05 vertical speed.
     * Finds the flattest pitch that puts it through the middle of the target's body at the target's distance, and
     * leads a moving target by the flight time (plus a tick for the release to reach the server).
     */
    private fun solveBowAim(player: EntityPlayer, target: Entity): FloatArray? {
        val yawRad = Math.toRadians(player.rotationYaw.toDouble())
        val releaseAt = maxOf(bowReleaseAtMs, System.currentTimeMillis())
        val speed = arrowSpeedAt(releaseAt)
        val ticksToRelease = ((releaseAt - System.currentTimeMillis()) / 50.0).coerceIn(0.0, 25.0)

        // we move slowly while drawing (using an item), so only a little of our own motion matters
        val mvx = (player.posX - player.prevPosX).coerceIn(-0.3, 0.3)
        val mvz = (player.posZ - player.prevPosZ).coerceIn(-0.3, 0.3)
        val sx = player.posX + mvx * (ticksToRelease + 1.0) - cos(yawRad) * 0.16
        val sy = player.posY + player.eyeHeight - 0.1
        val sz = player.posZ + mvz * (ticksToRelease + 1.0) - sin(yawRad) * 0.16

        val model = OpponentModel.leadVelocity(maxOf(bowFlightTicks, 6.0) + ticksToRelease + 1.0)
        val vx = model?.get(0) ?: (target.posX - target.prevPosX).coerceIn(-0.4, 0.4)
        val vz = model?.get(1) ?: (target.posZ - target.prevPosZ).coerceIn(-0.4, 0.4)
        val netTicks = networkLeadTicks(player)

        var flight = if (bowFlightTicks > 0.0) bowFlightTicks else 8.0
        var yaw = 0.0
        var pitch = 0.0
        var solved = false
        for (i in 0 until 4) {
            val lead = flight + ticksToRelease + netTicks
            val aimY = (if (target is EntityPlayer) OpponentModel.predictY(target, lead) else target.posY) + target.height * 0.5
            val dx = (target.posX + vx * lead) - sx
            val dz = (target.posZ + vz * lead) - sz
            val horiz = sqrt(dx * dx + dz * dz)
            if (horiz < 0.5) return null
            val sol = solveArrowPitch(speed, horiz, aimY - sy) ?: break
            pitch = sol[0]
            flight = sol[1]
            yaw = atan2(dz, dx) * 180.0 / Math.PI - 90.0
            solved = true
        }
        if (!solved) {
            bowFlightTicks = -1.0
            return null
        }
        bowFlightTicks = flight
        return buildRotations(player, yaw, pitch)
    }

    /** where (relative height) an arrow fired at [pitchUp] degrees above level crosses [horiz], and when (ticks) */
    private fun arrowHeightAt(speed: Double, pitchUp: Double, horiz: Double): DoubleArray? {
        val rad = Math.toRadians(pitchUp)
        var hs = speed * cos(rad)
        var vy = speed * sin(rad)
        var h = 0.0
        var y = 0.0
        for (n in 0 until 120) {
            val nh = h + hs
            val ny = y + vy
            if (nh >= horiz) {
                val f = if (nh > h) (horiz - h) / (nh - h) else 0.0
                return doubleArrayOf(y + (ny - y) * f, n + f)
            }
            h = nh
            y = ny
            hs *= 0.99
            vy = vy * 0.99 - 0.05
        }
        return null
    }

    /**
     * @return {minecraft pitch, flight ticks} for the flat (low) arc that reaches [horiz] at height [dy], or null if
     * the arrow can't get there. Up to the max-range angle the height reached rises with the angle, so the low arc is
     * found exactly by bisection.
     */
    private fun solveArrowPitch(speed: Double, horiz: Double, dy: Double): DoubleArray? {
        var peakY = Double.NEGATIVE_INFINITY
        var peakPitch = 0.0
        var p = -60.0
        while (p <= 60.0) {
            val r = arrowHeightAt(speed, p, horiz)
            if (r != null && r[0] > peakY) {
                peakY = r[0]
                peakPitch = p
            }
            p += 1.0
        }
        if (peakY < dy) return null
        var lo = -60.0
        var hi = peakPitch
        for (i in 0 until 30) {
            val mid = (lo + hi) / 2.0
            val r = arrowHeightAt(speed, mid, horiz)
            if (r == null || r[0] < dy) lo = mid else hi = mid
        }
        val r = arrowHeightAt(speed, hi, horiz) ?: return null
        return doubleArrayOf(-hi, r[1]) // minecraft pitch: negative is up
    }

    /**
     * Ticks between what we see of them and where they really are when our throw arrives: the click travels to the
     * server (half the ping), what we see of them is half a ping old as well, and other players are drawn smoothed
     * over a few ticks (about one tick behind). Without this a strafing or running player is always led too little.
     */
    private fun networkLeadTicks(player: EntityPlayer): Double {
        val rtt = try {
            DuckDueller.mc.netHandler?.getPlayerInfo(player.uniqueID)?.responseTime ?: 60
        } catch (e: Exception) { 60 }
        return rtt.coerceIn(0, 300) / 50.0 + 1.0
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
