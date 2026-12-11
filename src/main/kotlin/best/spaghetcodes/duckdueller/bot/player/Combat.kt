package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.features.Adaptive
import best.spaghetcodes.duckdueller.bot.features.LossReview
import best.spaghetcodes.duckdueller.bot.features.OpponentModel
import best.spaghetcodes.duckdueller.bot.features.Tactics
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

    fun startRandomStrafe(min: Int, max: Int) {
        randomStrafeMin = min
        randomStrafeMax = max
        if (!randomStrafe) {
            randomStrafe = true
            strafeDir = 0
            randomStrafeFunc()
        }
    }

    fun stopRandomStrafe() {
        if (randomStrafe) {
            randomStrafe = false
            strafeDir = 0
            Movement.clearLeftRight()
        }
    }

    // strafe state: which way we are going (-1 = A, 1 = D, 0 = none), until when the current run is held at most,
    // when we last changed direction, and the distance last tick (to spot them stepping into reach)
    private var strafeDir = 0

    /** the way we are strafing: 1 right, -1 left, 0 not */
    fun currentDir(): Int = if (Movement.left() || Movement.right()) strafeDir else 0
    private var holdUntil = 0L
    private var lastFlip = 0L
    private var prevDist = 99f
    private var lastJiggleDir = 0

    private fun press(dir: Int) {
        if (dir == strafeDir && (Movement.left() || Movement.right())) return
        val now = System.currentTimeMillis()
        if (dir != strafeDir && strafeDir != 0) lastFlip = now
        strafeDir = dir
        when (dir) {
            -1 -> { Movement.stopRight(); Movement.startLeft() }
            1 -> { Movement.stopLeft(); Movement.startRight() }
            else -> Movement.clearLeftRight()
        }
        holdUntil = now + nextStrafeDelay()
    }

    /**
     * Strafing that plays against their aim instead of a timer. Checked every tick:
     *  - away from their crosshair: we keep going the way their aim is lagging behind, so they have to keep chasing
     *    us with the mouse (pressing A moves us to THEIR right, since we face them)
     *  - when their crosshair catches up with us, change direction: they have to turn the other way and re-track
     *  - counter strafe: change direction the moment they step into sword reach, right before they can swing
     *  - otherwise a run lasts a random time (learned scale) and then flips; now and then a short pause
     *  - an edge close by always wins: strafe away from it
     *  - never while a rod cast or bow shot is being aimed (our sideways motion would move the throw)
     */
    /**
     * Strafe this way now and keep it for [holdMs] (a dodge): goes through the strafe controller so it doesn't flip
     * it straight back. -1 = A, 1 = D.
     */
    fun dodgeTo(dir: Int, holdMs: Int) {
        // never dodge into a wall / off an edge: the other way if that side is blocked
        val blocked = if (dir > 0) Tactics.spaceRight < 1.2 else Tactics.spaceLeft < 1.2
        val other = if (dir > 0) Tactics.spaceLeft else Tactics.spaceRight
        press(if (blocked && other >= 1.2) -dir else dir)
        holdUntil = System.currentTimeMillis() + holdMs
        lastFlip = System.currentTimeMillis() // counts as a fresh change: no instant re-flip
    }

    private var lastStrafeTick = -1

    /** called by the bot every client tick; acts at most once per game tick (the tick event fires twice per tick) */
    fun strafeTick() {
        val p = DuckDueller.mc.thePlayer ?: return
        if (p.ticksExisted == lastStrafeTick) return
        lastStrafeTick = p.ticksExisted
        if (randomStrafe && DuckDueller.bot?.toggled() == true) randomStrafeFunc()
    }

    // never change strafe direction faster than this: a person can't reverse A/D every couple of ticks for long, and
    // rapid reversals are what makes movement look erratic
    private const val MIN_FLIP_MS = 250L

    private fun randomStrafeFunc() {
        if (!randomStrafe) return
        if (Mouse.rodAiming) {
            // aiming the rod: never stand still (a still target is the easiest hit there is, and 1 in 5 aiming ticks
            // used to be spent standing). keep going the way we were, no flips mid-aim (the aim allows for our own
            // movement, a sudden reversal would throw it off)
            if (strafeDir == 0 || !(Movement.left() || Movement.right())) {
                press(if (lastJiggleDir != 0) -lastJiggleDir else if (RandomUtils.randomBool()) -1 else 1)
                holdUntil = maxOf(holdUntil, System.currentTimeMillis() + 250)
            }
            return
        }
        if (Mouse.isUsingProjectile()) return

        val now = System.currentTimeMillis()
        val p = DuckDueller.mc.thePlayer
        val o = DuckDueller.bot?.opponent()
        val dist = if (p != null && o != null) EntityUtils.getDistanceNoY(p, o) else 99f
        val wasDist = prevDist
        prevDist = dist

        val bias = Tactics.edgeBias()
        if (bias != 0) {
            press(if (bias > 0) 1 else -1)
            return
        }

        val sinceFlip = now - lastFlip

        // pushing in with W while rodding: strafe hard. no pauses, short runs that keep flipping (a player walking
        // straight at someone is the easiest target there is). flips only happen between casts, never mid-aim (above)
        // their rod out (or a hook of theirs flying) at rod range: they are aiming at where we are going. keep
        // changing direction, no pauses (combos were mostly their rod landing again and again on a steady strafe)
        val rodder = (OpponentModel.rodOut || OpponentModel.theirHookOut) && dist in 3.0f..11f
        val pushing = (Movement.forward() && (Tactics.pressingForRod() || best.spaghetcodes.duckdueller.bot.features.Brain.rodding()) && dist > 2.5f) || rodder
        if (pushing) {
            if (now >= holdUntil || strafeDir == 0 || !(Movement.left() || Movement.right())) {
                val next = if (strafeDir != 0) -strafeDir else if (lastJiggleDir != 0) -lastJiggleDir else if (RandomUtils.randomBool()) -1 else 1
                press(next)
                // a rod in their hand: change direction quicker, a rod aimer leads where we are going
                holdUntil = now + if (OpponentModel.rodOut) RandomUtils.randomIntInRange(160, 320) else RandomUtils.randomIntInRange(220, 420)
            }
            return
        }

        // out of their reach: short side steps that alternate (with small pauses), so the bot doesn't drift around
        // them. long runs one way at a fixed distance are just a circle, they dodge nothing out here
        if (dist > 4.5f) {
            if (now >= holdUntil) {
                if (strafeDir != 0 && RandomUtils.randomIntInRange(1, 100) <= 35) {
                    lastJiggleDir = strafeDir
                    Movement.clearLeftRight()
                    strafeDir = 0
                    holdUntil = now + RandomUtils.randomIntInRange(80, 220)
                } else {
                    var next = if (strafeDir != 0) -strafeDir else if (lastJiggleDir != 0) -lastJiggleDir else if (RandomUtils.randomBool()) -1 else 1
                    // much more room on one side: go that way (works the bot toward the middle of the arena instead of
                    // drifting into a wall)
                    if (Tactics.spaceRight - Tactics.spaceLeft > 2.0) next = 1 else if (Tactics.spaceLeft - Tactics.spaceRight > 2.0) next = -1
                    press(next)
                    holdUntil = now + (nextStrafeDelay() * 0.5).toLong().coerceIn(150L, 450L)
                }
            }
            return
        }

        val off = Tactics.opponentAimOffset()
        // the direction that takes us further away from their crosshair
        val awayDir = if (off == null) 0 else if (off > 0) -1 else 1

        // counter strafe as they step into reach
        if (wasDist > 3.6f && dist <= 3.6f && dist > 2.0f && strafeDir != 0 && sinceFlip > MIN_FLIP_MS) {
            press(-strafeDir)
            return
        }
        // their aim has caught up with us: flip, make them turn the other way
        if (off != null && kotlin.math.abs(off) < 3.0 && strafeDir != 0 && sinceFlip > MIN_FLIP_MS + 100) {
            press(-strafeDir)
            return
        }
        // not strafing yet: start away from their crosshair (or either way if we can't tell)
        if (strafeDir == 0 || !(Movement.left() || Movement.right())) {
            press(if (awayDir != 0) awayDir else if (RandomUtils.randomBool()) -1 else 1)
            return
        }
        // the run has lasted long enough
        if (now >= holdUntil) {
            // now and then a short pause, but never while they are in reach and looking at us
            if (dist > 4.0f && !Tactics.opponentAimedAtUs() && RandomUtils.randomIntInRange(1, 100) <= 8) {
                Movement.clearLeftRight()
                strafeDir = 0
                holdUntil = now + RandomUtils.randomIntInRange(120, 300)
                return
            }
            // flip, unless going on still takes us away from their aim and they are far off it
            if (awayDir == strafeDir && off != null && kotlin.math.abs(off) > 12.0) {
                holdUntil = now + nextStrafeDelay() / 2
            } else if (sinceFlip > MIN_FLIP_MS) {
                press(-strafeDir)
            }
        }
    }

    // average of two rolls clusters durations toward the middle of the range, with the occasional
    // long or short stretch, instead of a flat uniform spread
    private fun nextStrafeDelay(): Int {
        // the adaptive engine scales the hold times based on what has been working against this opponent
        val m = Adaptive.strafeMultiplier() * OpponentModel.strafeScale() * LossReview.strafeTempoMul *
                (if (Tactics.inDisadvantage()) 0.7 else 1.0) // on the back foot: change direction more often
        val lo = (randomStrafeMin * m).toInt().coerceAtLeast(120)
        val hi = (randomStrafeMax * m).toInt().coerceAtLeast(lo + 50)
        val a = RandomUtils.randomIntInRange(lo, hi)
        val b = RandomUtils.randomIntInRange(lo, hi)
        return (a + b) / 2
    }

}
