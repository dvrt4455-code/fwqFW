package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.settings.KeyBinding
import net.minecraft.util.MathHelper
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import net.minecraftforge.fml.common.gameevent.TickEvent
import kotlin.math.abs

object Mouse {

    private var leftAC = false
    var rClickDown = false

    private var tracking = false

    private var _usingProjectile = false
    private var _usingPotion = false
    private var _runningAway = false

    private var leftClickDur = 0

    private var lastLeftClick = 0L

    private var runningRotations: FloatArray? = null

    private var splashAim = 0.0

    // how far (degrees) the camera still is from where it wants to look, updated every tick
    @Volatile var aimError = 0f

    // ---- rod: same aim point, same speed and same timing as the original, but not snappy. the original jumps the
    // camera a fixed amount twice per tick (constant speed, then a flick back down after the cast). with the rod out
    // (and for a moment after the cast) it now works out one step per game tick, eased (big while far, smaller as it
    // arrives, no sudden full-speed start), and that step is spread smoothly over the rendered frames of the tick
    @Volatile var rodAiming = false
    @Volatile var rodSettleUntil = 0L
    private var rodLastTick = -1
    private var lastStepYaw = 0f
    private var lastStepPitch = 0f
    @Volatile private var pendingYaw = 0f
    @Volatile private var pendingPitch = 0f
    private var lastFrameNs = 0L

    private fun flushPending() {
        val p = DuckDueller.mc.thePlayer ?: return
        if (pendingYaw != 0f || pendingPitch != 0f) {
            p.rotationYaw += pendingYaw
            p.rotationPitch = (p.rotationPitch + pendingPitch).coerceIn(-90f, 90f)
            pendingYaw = 0f
            pendingPitch = 0f
        }
    }

    /** spreads the tick's rod step over the frames (about 50ms), so it glides instead of jumping */
    @SubscribeEvent
    fun onRender(ev: TickEvent.RenderTickEvent) {
        if (ev.phase != TickEvent.Phase.START) return
        val now = System.nanoTime()
        val dt = (now - lastFrameNs) / 1_000_000_000.0f
        lastFrameNs = now
        val p = DuckDueller.mc.thePlayer ?: return
        if (pendingYaw == 0f && pendingPitch == 0f) return
        if (dt <= 0f || dt > 0.1f) return
        val f = (dt / 0.045f).coerceIn(0f, 1f)
        val sy = pendingYaw * f
        val sp = pendingPitch * f
        // setAngles is what real mouse movement uses (units of 0.15 degrees)
        p.setAngles(sy / 0.15f, -sp / 0.15f)
        pendingYaw -= sy
        pendingPitch -= sp
        if (abs(pendingYaw) < 0.01f) pendingYaw = 0f
        if (abs(pendingPitch) < 0.01f) pendingPitch = 0f
    }

    /** one eased rod step per game tick; total speed matches the original (which stepped twice per tick) */
    private fun rodStep(rotations: FloatArray, maxRotH: Float, maxRotV: Float) {
        val player = DuckDueller.mc.thePlayer
        if (player.ticksExisted == rodLastTick) return
        rodLastTick = player.ticksExisted
        flushPending()
        val noise = ((DuckDueller.config?.lookRand ?: 0).toDouble() * 0.3)
        val ey = MathHelper.wrapAngleTo180_float(rotations[0] - player.rotationYaw)
        val ep = rotations[1] - player.rotationPitch
        aimError = kotlin.math.sqrt((ey * ey + ep * ep).toDouble()).toFloat()
        val capH = maxRotH * 2f
        val capV = maxRotV * 2f
        // ease out: a random 60-80% of what's left, ease in: at most +60% of the cap faster than last tick
        val ease = RandomUtils.randomDoubleInRange(0.6, 0.8).toFloat()
        var sy = (ey * ease + RandomUtils.randomDoubleInRange(-noise, noise).toFloat()).coerceIn(-capH, capH)
        var sp = (ep * ease * RandomUtils.randomDoubleInRange(0.85, 1.0).toFloat() + RandomUtils.randomDoubleInRange(-noise, noise).toFloat()).coerceIn(-capV, capV)
        if (abs(sy) > abs(lastStepYaw) + capH * 0.6f) sy = kotlin.math.sign(sy) * (abs(lastStepYaw) + capH * 0.6f)
        if (abs(sp) > abs(lastStepPitch) + capV * 0.6f) sp = kotlin.math.sign(sp) * (abs(lastStepPitch) + capV * 0.6f)
        lastStepYaw = sy
        lastStepPitch = sp
        pendingYaw = sy
        pendingPitch = sp
    }

    fun leftClick() {
        if (DuckDueller.config?.autoClicker == false) return
        if (DuckDueller.bot?.toggled() == true && DuckDueller.mc.thePlayer != null && !DuckDueller.mc.thePlayer.isUsingItem) {
            DuckDueller.mc.thePlayer.swingItem()
            best.spaghetcodes.duckdueller.bot.HumanCheck.click()
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, true)
            if (DuckDueller.mc.objectMouseOver != null && DuckDueller.mc.objectMouseOver.entityHit != null) {
                DuckDueller.mc.playerController.attackEntity(DuckDueller.mc.thePlayer, DuckDueller.mc.objectMouseOver.entityHit)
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

    fun startLeftAC() {
        if (DuckDueller.bot?.toggled() == true) {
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
            if (!DuckDueller.mc.thePlayer.isUsingItem) {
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
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, true)
        }
    }

    fun rClickUp() {
        if (DuckDueller.bot?.toggled() == true) {
            rClickDown = false
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, false)
        }
    }

    @SubscribeEvent
    fun onTick(ev: TickEvent.ClientTickEvent) {
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true) {
            if (leftAC) {
                leftACFunc()
            }

            if (leftClickDur > 0) {
                leftClickDur--
            } else if (DuckDueller.config?.autoClicker != false) {
                // (with the auto clicker off, leave the attack key alone so your own clicks aren't cut off)
                KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, false)
            }
        }
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true && tracking && DuckDueller.bot?.opponent() != null) {
            if (_runningAway) {
                _usingProjectile = false
            }
            var rotations = EntityUtils.getRotations(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent(), false)

            if (rotations != null) {
                if (_runningAway) {
                    if (runningRotations == null) {
                        runningRotations = rotations
                        runningRotations!![0] += 180 + RandomUtils.randomDoubleInRange(-5.0, 5.0).toFloat()
                    }
                    rotations = runningRotations!!
                }

                if (_usingPotion) {
                    if (splashAim == 0.0) {
                        splashAim = RandomUtils.randomDoubleInRange(80.0, 90.0)
                    }
                    rotations[1] = splashAim.toFloat()
                }

                val lookRand = (DuckDueller.config?.lookRand ?: 0).toDouble()
                var dyaw = ((rotations[0] - DuckDueller.mc.thePlayer.rotationYaw) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()
                var dpitch = ((rotations[1] - DuckDueller.mc.thePlayer.rotationPitch) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()

                val factor = when (EntityUtils.getDistanceNoY(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!)) {
                    in 0f..10f -> 1.0f
                    in 10f..20f -> 0.6f
                    in 20f..30f -> 0.4f
                    else -> 0.2f
                }

                val maxRotH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor
                val maxRotV = (DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor

                if ((rodAiming || System.currentTimeMillis() < rodSettleUntil) && !_runningAway && !_usingPotion) {
                    rodStep(rotations, maxRotH, maxRotV)
                    return
                }
                flushPending()
                lastStepYaw = 0f
                lastStepPitch = 0f
                aimError = kotlin.math.sqrt((dyaw * dyaw + dpitch * dpitch).toDouble()).toFloat()

                if (abs(dyaw) > maxRotH) {
                    dyaw = if (dyaw > 0) {
                        maxRotH
                    } else {
                        -maxRotH
                    }
                }

                if (abs(dpitch) > maxRotV) {
                    dpitch = if (dpitch > 0) {
                        maxRotV
                    } else {
                        -maxRotV
                    }
                }

                DuckDueller.mc.thePlayer.rotationYaw += dyaw
                DuckDueller.mc.thePlayer.rotationPitch += dpitch
            }
        }
    }

}