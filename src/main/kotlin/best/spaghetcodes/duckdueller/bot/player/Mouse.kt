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

    // ---- rod aim. the original stepped the camera at a fixed speed once (really twice) per tick toward a lead
    // point that jumps around with the opponent's velocity, and cast after a fixed delay, so against a running or
    // far opponent the camera flicked up, cast, and flicked down. now: the aim point is smoothed, and the camera
    // follows it every rendered frame like a hand (speeds up, slows as it arrives, slower up/down than sideways,
    // hand speed changing every few hundred ms). Rod waits for it to arrive before casting.
    @Volatile var rodAiming = false
    @Volatile var rodSettleUntil = 0L
    @Volatile private var hasRodTarget = false
    @Volatile private var rodGoalYaw = 0f
    @Volatile private var rodGoalPitch = 0f
    private var rodSmYaw = 0f
    private var rodSmPitch = 0f
    private var rodSmValid = false
    private var rodLastTick = -1
    private var handMul = 1f
    private var handRollAt = 0L
    @Volatile private var maxSpeedH = 300f // degrees per second
    @Volatile private var maxSpeedV = 150f
    private var yawVel = 0f
    private var pitchVel = 0f
    private var lastFrameNs = 0L
    private var smYaw = 0f
    private var smPitch = 0f
    private var smValid = false

    private fun rodTick(rotations: FloatArray) {
        val player = DuckDueller.mc.thePlayer
        // (onTick runs at the start and the end of every tick: once per tick here)
        if (player.ticksExisted == rodLastTick && hasRodTarget) return
        rodLastTick = player.ticksExisted
        if (!rodSmValid) {
            rodSmYaw = player.rotationYaw
            rodSmPitch = player.rotationPitch
            rodSmValid = true
        }
        // smooth the lead point: it jumps with every change in their speed / direction
        rodSmYaw += MathHelper.wrapAngleTo180_float(rotations[0] - rodSmYaw) * 0.45f
        rodSmPitch += (rotations[1] - rodSmPitch) * 0.35f
        rodGoalYaw = player.rotationYaw + MathHelper.wrapAngleTo180_float(rodSmYaw - player.rotationYaw)
        rodGoalPitch = rodSmPitch.coerceIn(-90f, 90f)

        val now = System.currentTimeMillis()
        if (now >= handRollAt) {
            handMul = RandomUtils.randomDoubleInRange(0.8, 1.15).toFloat()
            handRollAt = now + RandomUtils.randomIntInRange(250, 600)
        }
        maxSpeedH = maxOf((DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * 20f * 1.8f, 220f) * handMul
        maxSpeedV = maxOf((DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * 20f * 1.2f, 140f) * handMul
        val ey = MathHelper.wrapAngleTo180_float(rotations[0] - player.rotationYaw)
        val ep: Float = rotations[1] - player.rotationPitch
        aimError = kotlin.math.sqrt((ey * ey + ep * ep).toDouble()).toFloat()
        hasRodTarget = true
    }

    /** every rendered frame (rod only): move toward the rod goal like a hand does */
    @SubscribeEvent
    fun onRender(ev: TickEvent.RenderTickEvent) {
        if (ev.phase != TickEvent.Phase.START) return
        val now = System.nanoTime()
        val dt = (now - lastFrameNs) / 1_000_000_000.0f
        lastFrameNs = now
        val player = DuckDueller.mc.thePlayer
        if (player == null || DuckDueller.bot?.toggled() != true || !tracking || !hasRodTarget) {
            yawVel = 0f
            pitchVel = 0f
            smValid = false
            return
        }
        if (dt <= 0f || dt > 0.1f) return
        if (!smValid) {
            smYaw = player.rotationYaw
            smPitch = player.rotationPitch
            smValid = true
        }
        val a = 1f - kotlin.math.exp(-dt / 0.03f)
        smYaw += MathHelper.wrapAngleTo180_float(rodGoalYaw - smYaw) * a
        smPitch += (rodGoalPitch - smPitch) * a
        smYaw = player.rotationYaw + MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)
        val errYaw = MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)
        val errPitch = smPitch - player.rotationPitch
        val wantYawVel = (errYaw * 16f).coerceIn(-maxSpeedH, maxSpeedH)
        val wantPitchVel = (errPitch * 14f).coerceIn(-maxSpeedV, maxSpeedV)
        yawVel = approach(yawVel, wantYawVel, maxSpeedH * 9f * dt)
        pitchVel = approach(pitchVel, wantPitchVel, maxSpeedV * 8f * dt)
        var sy = yawVel * dt
        var sp = pitchVel * dt
        if (sy * errYaw > 0f && abs(sy) > abs(errYaw)) sy = errYaw
        if (sp * errPitch > 0f && abs(sp) > abs(errPitch)) sp = errPitch
        // setAngles is what real mouse movement uses (units of 0.15 degrees)
        player.setAngles(sy / 0.15f, -sp / 0.15f)
    }

    private fun approach(current: Float, target: Float, maxDelta: Float): Float {
        return if (current < target) minOf(current + maxDelta, target) else maxOf(current - maxDelta, target)
    }

    fun leftClick() {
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
            } else {
                KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, false)
            }
        }
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true && tracking && DuckDueller.bot?.opponent() != null) {
            if (_runningAway) {
                _usingProjectile = false
            }
            var rotations = EntityUtils.getRotations(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent(), false)

            val rodMode = (rodAiming || System.currentTimeMillis() < rodSettleUntil) && !_runningAway && !_usingPotion
            if (rodMode && rotations != null) {
                rodTick(rotations)
            } else {
                hasRodTarget = false
                rodSmValid = false
            }
            // sword aim switch: with it off, the camera is left alone in sword fights (rod / bow / running / pots still aim)
            val swordFight = !_usingProjectile && !_usingPotion && !_runningAway && !rodMode
            if (swordFight && DuckDueller.config?.swordTracking == false) {
                aimError = 0f
            } else if (!rodMode && rotations != null) {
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
                aimError = kotlin.math.sqrt((dyaw * dyaw + dpitch * dpitch).toDouble()).toFloat()

                val factor = when (EntityUtils.getDistanceNoY(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!)) {
                    in 0f..10f -> 1.0f
                    in 10f..20f -> 0.6f
                    in 20f..30f -> 0.4f
                    else -> 0.2f
                }

                val maxRotH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor
                val maxRotV = (DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor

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