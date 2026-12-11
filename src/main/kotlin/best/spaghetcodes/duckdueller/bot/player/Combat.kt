package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils

object Combat {

    private var randomStrafe = false
    private var randomStrafeMin = 0
    private var randomStrafeMax = 0

    fun wTap(duration: Int) {
        Movement.stopForward()
        TimeUtils.setTimeout(Movement::startForward, duration)
    }

    fun sTap(duration: Int) {
        Movement.startBackward()
        TimeUtils.setTimeout(Movement::stopBackward, duration)
    }

    fun aTap(duration: Int) {
        Movement.startLeft()
        TimeUtils.setTimeout(Movement::stopLeft, duration)
    }

    fun dTap(duration: Int) {
        Movement.startRight()
        TimeUtils.setTimeout(Movement::stopRight, duration)
    }

    fun shiftTap(duration: Int) {
        Movement.startSneaking()
        TimeUtils.setTimeout(Movement::stopSneaking, duration)
    }

    fun spamA(hold: Int, duration: Int) {
        val spamTimer = TimeUtils.setInterval(fun () { aTap(hold) }, 0, hold * 2 + RandomUtils.randomIntInRange(0, hold/5))
        TimeUtils.setTimeout(fun () { spamTimer?.cancel() }, duration)
    }

    fun spamD(hold: Int, duration: Int) {
        val spamTimer = TimeUtils.setInterval(fun () { dTap(hold) }, 0, hold * 2 + RandomUtils.randomIntInRange(0, hold/5))
        TimeUtils.setTimeout(fun () { spamTimer?.cancel() }, duration)
    }

    // ---------- humane strafing ----------
    // the original swapped A/D on a 1-2s timer (circling around them) and picked a fresh random key every tick at
    // range. now it's driven once per game tick (strafeTick), the way a player strafes:
    //  - out of melee: short side-steps that alternate, with small pauses now and then
    //  - in melee: strafe away from where their crosshair is, flip when their aim catches up (never faster than
    //    every 250ms), so their hits miss instead of circling at a steady speed
    //  - their rod out or a hook of theirs flying: quicker flips, no pauses (a rod aimer leads where we go)
    //  - never into a wall or off an edge beside us
    private var strafeDir = 0
    private var holdUntil = 0L
    private var pauseUntil = 0L
    private var lastFlipAt = 0L
    private var lastTickNo = -1

    fun startRandomStrafe(min: Int, max: Int) {
        randomStrafeMin = min
        randomStrafeMax = max
        randomStrafe = true
    }

    fun stopRandomStrafe() {
        if (randomStrafe) {
            randomStrafe = false
            strafeDir = 0
            Movement.clearLeftRight()
        }
    }

    fun strafing(): Boolean = randomStrafe

    private fun press(dir: Int) {
        if (dir > 0) { Movement.stopLeft(); Movement.startRight() } else if (dir < 0) { Movement.stopRight(); Movement.startLeft() } else Movement.clearLeftRight()
        if (dir != 0 && dir != strafeDir) lastFlipAt = System.currentTimeMillis()
        strafeDir = dir
    }

    /** free room (up to 1.5 blocks) to the side: no wall at body height, ground within ~1.5 below */
    private fun sideFree(dir: Int): Boolean {
        val p = DuckDueller.mc.thePlayer ?: return true
        val w = DuckDueller.mc.theWorld ?: return true
        val yaw = Math.toRadians(p.rotationYaw.toDouble())
        val rx = -kotlin.math.cos(yaw) * dir
        val rz = -kotlin.math.sin(yaw) * dir
        return try {
            var d = 0.5
            while (d <= 1.5) {
                if (w.getCollidingBoundingBoxes(p, p.entityBoundingBox.offset(rx * d, 0.05, rz * d)).isNotEmpty()) return false
                if (w.getCollidingBoundingBoxes(p, p.entityBoundingBox.offset(rx * d, -1.6, rz * d)).isEmpty()) return false
                d += 0.5
            }
            true
        } catch (e: Exception) { true }
    }

    /** how far (degrees, signed) their crosshair is off us: + means it points to our right */
    private fun theirAimOffset(): Float? {
        val p = DuckDueller.mc.thePlayer ?: return null
        val o = DuckDueller.bot?.opponent() ?: return null
        val toUs = (Math.toDegrees(kotlin.math.atan2(p.posZ - o.posZ, p.posX - o.posX)) - 90.0).toFloat()
        return net.minecraft.util.MathHelper.wrapAngleTo180_float(o.rotationYawHead - toUs)
    }

    /** once per game tick */
    fun strafeTick() {
        val p = DuckDueller.mc.thePlayer ?: return
        if (p.ticksExisted == lastTickNo) return
        lastTickNo = p.ticksExisted
        if (!randomStrafe) return
        val o = DuckDueller.bot?.opponent() ?: return
        val now = System.currentTimeMillis()
        val dist = EntityUtils.getDistanceNoY(p, o)

        // keep the current step if the side ahead is blocked: go the other way
        if (strafeDir != 0 && !sideFree(strafeDir) && sideFree(-strafeDir)) {
            press(-strafeDir)
            holdUntil = now + RandomUtils.randomIntInRange(250, 450)
            return
        }

        val held = o.heldItem?.unlocalizedName?.lowercase() ?: ""
        val rodder = (held.contains("rod") || o.fishEntity != null) && dist in 3.0f..11f
        if (rodder) {
            if (now >= holdUntil || strafeDir == 0) {
                press(if (strafeDir != 0) -strafeDir else if (RandomUtils.randomBool()) 1 else -1)
                holdUntil = now + RandomUtils.randomIntInRange(160, 320)
            }
            return
        }

        if (dist <= 4.5f) {
            // melee: away from their crosshair
            val off = theirAimOffset()
            val canFlip = now - lastFlipAt >= 250
            if (strafeDir == 0) {
                press(if (off != null && off > 0f) -1 else if (off != null) 1 else if (RandomUtils.randomBool()) 1 else -1)
                holdUntil = now + RandomUtils.randomIntInRange(180, 450)
            } else if (canFlip && (now >= holdUntil || (off != null && kotlin.math.abs(off) < 6f))) {
                // their aim has caught up with us (or we held long enough): switch side
                press(-strafeDir)
                holdUntil = now + RandomUtils.randomIntInRange(180, 450)
            }
            return
        }

        // out of melee: short alternating side-steps, sometimes a short pause
        if (now < pauseUntil) {
            if (strafeDir != 0) { Movement.clearLeftRight(); strafeDir = 0 }
            return
        }
        if (now >= holdUntil || strafeDir == 0) {
            if (strafeDir != 0 && RandomUtils.randomIntInRange(1, 100) <= 35) {
                Movement.clearLeftRight()
                strafeDir = 0
                pauseUntil = now + RandomUtils.randomIntInRange(80, 220)
                holdUntil = pauseUntil
                return
            }
            val next = if (strafeDir != 0) -strafeDir else if (RandomUtils.randomBool()) 1 else -1
            press(if (sideFree(next) || !sideFree(-next)) next else -next)
            holdUntil = now + RandomUtils.randomIntInRange(150, 450)
        }
    }

}