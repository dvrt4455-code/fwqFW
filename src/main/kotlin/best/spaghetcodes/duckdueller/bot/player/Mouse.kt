package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.settings.KeyBinding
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

    // rod aim, humanized: while a rod cast is being aimed (and for a moment after it, on the way back down) the camera
    // eases toward the target a fraction of the remaining distance each tick, with a lower vertical speed cap,
    // instead of stepping the full max speed: no snap up to the projectile aim and no flick back down
    @Volatile var rodAiming = false
    @Volatile var rodSettleUntil = 0L
    // how far (degrees) the camera still is from where it wants to look, updated every tick
    @Volatile var aimError = 0f

    // ---- rod aim (from the newer version): the goal is worked out every tick from the hook physics, smoothed, and
    // followed every rendered frame with limited speed and acceleration, at a hand speed that changes every few
    // hundred ms. no snap up, no flick down, no robotic constant speed
    @Volatile private var hasRodTarget = false
    @Volatile private var rodGoalYaw = 0f
    @Volatile private var rodGoalPitch = 0f
    private var rodSmYaw = 0f
    private var rodSmPitch = 0f
    private var rodSmValid = false
    private var rodHandMul = 1f
    private var rodHandRollAt = 0L
    private var rodLastTick = -1
    private var maxSpeedH = 400f // degrees per second
    private var maxSpeedV = 260f
    private var yawVel = 0f
    private var pitchVel = 0f
    private var lastFrameNs = 0L
    private var smYaw = 0f
    private var smPitch = 0f
    private var smValid = false
    private val stiffness = 20.0f
    private val accelTime = 12.0f
    private val rodSpeedBoost = 2.2f
    private var oppVx = 0.0
    private var oppVz = 0.0

    private fun rodTick(player: net.minecraft.entity.player.EntityPlayer, opponent: net.minecraft.entity.player.EntityPlayer, bodyRotations: FloatArray) {
        // (onTick runs at the start and the end of every tick: do this once per tick)
        if (player.ticksExisted == rodLastTick && hasRodTarget) return
        rodLastTick = player.ticksExisted
        oppVx += ((opponent.posX - opponent.prevPosX).coerceIn(-0.45, 0.45) - oppVx) * 0.5
        oppVz += ((opponent.posZ - opponent.prevPosZ).coerceIn(-0.45, 0.45) - oppVz) * 0.5

        val goal = (if (rodAiming) solveRodAim(player, opponent) else null) ?: bodyRotations
        if (!rodSmValid) {
            rodSmYaw = player.rotationYaw
            rodSmPitch = player.rotationPitch
            rodSmValid = true
        }
        rodSmYaw += net.minecraft.util.MathHelper.wrapAngleTo180_float(goal[0] - rodSmYaw) * 0.45f
        rodSmPitch += (goal[1] - rodSmPitch) * 0.4f
        rodGoalYaw = player.rotationYaw + net.minecraft.util.MathHelper.wrapAngleTo180_float(rodSmYaw - player.rotationYaw)
        rodGoalPitch = rodSmPitch.coerceIn(-90f, 90f)

        val now = System.currentTimeMillis()
        if (now >= rodHandRollAt) {
            rodHandMul = RandomUtils.randomDoubleInRange(0.8, 1.15).toFloat()
            rodHandRollAt = now + RandomUtils.randomIntInRange(250, 600)
        }
        maxSpeedH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * 20f * rodSpeedBoost * rodHandMul
        maxSpeedV = maxOf((DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * 20f * rodSpeedBoost * rodHandMul, 260f * rodHandMul)
        val ey = net.minecraft.util.MathHelper.wrapAngleTo180_float(goal[0] - player.rotationYaw)
        val ep: Float = goal[1] - player.rotationPitch
        aimError = kotlin.math.sqrt((ey * ey + ep * ep).toDouble()).toFloat()
        frameStiff = stiffness; frameAccel = accelTime; frameTau = 0.024f
        hasRodTarget = true
    }

    // ---- sword aim: the same frame-by-frame follower, tuned strong (fast, stiff) but with a hand speed that changes
    // every few hundred ms and a small smooth drift of the aim point inside their body (never off it). replaces the
    // original once-per-tick steps at a fixed speed with fresh random noise every tick
    private var frameStiff = 20f
    private var frameAccel = 12f
    private var frameTau = 0.024f
    private var meleeNoiseYaw = 0f
    private var meleeNoisePitch = 0f
    private var meleeHandMul = 1f
    private var meleeHandRollAt = 0L
    private var meleeLastTick = -1

    private fun meleeTick(player: net.minecraft.entity.player.EntityPlayer, bodyRotations: FloatArray) {
        if (player.ticksExisted == meleeLastTick && hasRodTarget) return
        meleeLastTick = player.ticksExisted
        val now = System.currentTimeMillis()
        if (now >= meleeHandRollAt) {
            meleeHandMul = RandomUtils.randomDoubleInRange(0.85, 1.15).toFloat()
            meleeHandRollAt = now + RandomUtils.randomIntInRange(250, 600)
        }
        // smooth wander, about a degree: stays on their body at melee range
        val lookRand = ((DuckDueller.config?.lookRand ?: 0).toDouble() * 0.3).coerceIn(0.4, 1.2)
        meleeNoiseYaw += (RandomUtils.randomDoubleInRange(-lookRand, lookRand).toFloat() - meleeNoiseYaw) * 0.2f
        meleeNoisePitch += (RandomUtils.randomDoubleInRange(-lookRand * 0.6, lookRand * 0.6).toFloat() - meleeNoisePitch) * 0.2f
        rodGoalYaw = bodyRotations[0] + meleeNoiseYaw
        rodGoalPitch = (bodyRotations[1] + meleeNoisePitch).coerceIn(-90f, 90f)
        maxSpeedH = maxOf((DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * 20f * 2.6f, 320f) * meleeHandMul
        maxSpeedV = maxOf((DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * 20f * 2.6f, 220f) * meleeHandMul
        frameStiff = 30f; frameAccel = 18f; frameTau = 0.02f
        val ey = net.minecraft.util.MathHelper.wrapAngleTo180_float(bodyRotations[0] - player.rotationYaw)
        val ep: Float = bodyRotations[1] - player.rotationPitch
        aimError = kotlin.math.sqrt((ey * ey + ep * ep).toDouble()).toFloat()
        hasRodTarget = true
    }

    /** every rendered frame: move toward the rod goal like a hand does (speeds up, slows as it arrives) */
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
        val a = 1f - kotlin.math.exp(-dt / frameTau)
        smYaw += net.minecraft.util.MathHelper.wrapAngleTo180_float(rodGoalYaw - smYaw) * a
        smPitch += (rodGoalPitch - smPitch) * a
        smYaw = player.rotationYaw + net.minecraft.util.MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)
        val errYaw = net.minecraft.util.MathHelper.wrapAngleTo180_float(smYaw - player.rotationYaw)
        val errPitch = smPitch - player.rotationPitch
        val wantYawVel = (errYaw * frameStiff).coerceIn(-maxSpeedH, maxSpeedH)
        val wantPitchVel = (errPitch * frameStiff).coerceIn(-maxSpeedV, maxSpeedV)
        yawVel = approach(yawVel, wantYawVel, maxSpeedH * frameAccel * dt)
        pitchVel = approach(pitchVel, wantPitchVel, maxSpeedV * frameAccel * dt)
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

    /**
     * Rod aim point from the hook physics: launched at 1.5 blocks/tick along the look, each tick it loses 0.04 to
     * gravity and keeps 92% of its speed. Finds the flattest pitch that puts the hook at their body height at their
     * distance, and leads them by the hook's flight time plus the ping.
     */
    private fun solveRodAim(player: net.minecraft.entity.player.EntityPlayer, target: net.minecraft.entity.player.EntityPlayer): FloatArray? {
        val yawRad = Math.toRadians(player.rotationYaw.toDouble())
        val sx = player.posX - kotlin.math.cos(yawRad) * 0.16
        val sy = player.posY + player.eyeHeight - 0.1
        val sz = player.posZ - kotlin.math.sin(yawRad) * 0.16
        val rtt = try { DuckDueller.mc.netHandler?.getPlayerInfo(player.uniqueID)?.responseTime ?: 60 } catch (e: Exception) { 60 }
        val netTicks = rtt.coerceIn(0, 300) / 50.0 + 1.0
        var flight = 5.0
        var pitch = 0.0
        var yaw = 0.0
        var solved = false
        for (i in 0 until 4) {
            val leadT = flight + 2.0 + netTicks
            val px = target.posX + oppVx * leadT
            val pz = target.posZ + oppVz * leadT
            val aimY = target.posY + target.height * 0.5
            val dx = px - sx
            val dz = pz - sz
            val horiz = kotlin.math.sqrt(dx * dx + dz * dz)
            if (horiz < 0.5) return null
            val sol = solveRodPitch(horiz, aimY - sy) ?: break
            pitch = sol[0]
            flight = sol[1]
            yaw = Math.toDegrees(kotlin.math.atan2(dz, dx)) - 90.0
            solved = true
        }
        if (!solved) return null
        return floatArrayOf(player.rotationYaw + net.minecraft.util.MathHelper.wrapAngleTo180_float(yaw.toFloat() - player.rotationYaw), pitch.toFloat())
    }

    /** {pitch, flight ticks} for the flattest arc reaching [horiz] at height offset [dy], or null */
    private fun solveRodPitch(horiz: Double, dy: Double): DoubleArray? {
        var bestPitch = 0.0
        var bestErr = Double.MAX_VALUE
        var bestTicks = 0.0
        var p = 45.0
        while (p >= -30.0) {
            val rad = Math.toRadians(p)
            var hs = 1.5 * kotlin.math.cos(rad)
            var vy = -1.5 * kotlin.math.sin(rad)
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
                            bestPitch = p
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
            p -= 0.25
        }
        return if (bestErr < 0.5) doubleArrayOf(bestPitch, bestTicks) else null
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
                // rod: the aim point comes from the hook's physics, and the camera follows it every rendered frame
                // (onRender) instead of stepping once per tick
                rodTick(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!, rotations)
            } else {
                rodSmValid = false
            }
            val meleeMode = !rodMode && rotations != null && !_usingProjectile && !_runningAway && !_usingPotion &&
                    EntityUtils.getDistanceNoY(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!) < 6f
            if (meleeMode) meleeTick(DuckDueller.mc.thePlayer, rotations!!)
            if (!rodMode && !meleeMode) hasRodTarget = false
            if (!rodMode && !meleeMode && rotations != null) {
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

                var maxRotH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor
                var maxRotV = (DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor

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