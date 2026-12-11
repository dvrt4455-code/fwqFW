package best.spaghetcodes.duckdueller.bot.player

import best.spaghetcodes.duckdueller.bot.features.Adaptive
import best.spaghetcodes.duckdueller.bot.features.LossReview
import best.spaghetcodes.duckdueller.bot.features.OpponentModel
import best.spaghetcodes.duckdueller.bot.features.Tactics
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
            randomStrafeFunc()
        }
    }

    fun stopRandomStrafe() {
        if (randomStrafe) {
            randomStrafe = false
            Movement.clearLeftRight()
        }
    }

    private fun randomStrafeFunc() {
        if (randomStrafe) {
            // never flip direction while a cast is being aimed or thrown: our own sideways motion changes under the
            // aim and the hook goes where the aim was a moment ago. check again right after the cast window instead
            if (Mouse.rodAiming || Mouse.isUsingProjectile()) {
                TimeUtils.setTimeout(this::randomStrafeFunc, 70)
                return
            }
            var delay = nextStrafeDelay()
            val bias = Tactics.edgeBias()
            val aimed = Tactics.opponentAimedAtUs()

            if (bias != 0) {
                // close to an edge: strafe away from it
                if (bias > 0) {
                    Movement.stopLeft()
                    Movement.startRight()
                } else {
                    Movement.stopRight()
                    Movement.startLeft()
                }
                delay = minOf(delay, 450)
            } else {
                // when they are aiming at us, change direction faster and never stand still
                if (aimed) delay = (delay * 0.65).toInt().coerceAtLeast(120)

                if (!aimed && RandomUtils.randomIntInRange(1, 100) <= 15) {
                    // occasional hesitation: stop strafing for a moment, then pick a fresh direction
                    Movement.clearLeftRight()
                    delay = RandomUtils.randomIntInRange(150, 400)
                } else if (!(Movement.left() || Movement.right())) {
                    if (RandomUtils.randomBool()) {
                        Movement.startLeft()
                    } else {
                        Movement.startRight()
                    }
                } else {
                    Movement.swapLeftRight()
                }
            }
            TimeUtils.setTimeout(this::randomStrafeFunc, delay)
        }
    }

    // average of two rolls clusters durations toward the middle of the range, with the occasional
    // long or short stretch, instead of a flat uniform spread
    private fun nextStrafeDelay(): Int {
        // the adaptive engine scales the hold times based on what has been working against this opponent
        val m = Adaptive.strafeMultiplier() * OpponentModel.strafeScale() * LossReview.strafeTempoMul
        val lo = (randomStrafeMin * m).toInt().coerceAtLeast(120)
        val hi = (randomStrafeMax * m).toInt().coerceAtLeast(lo + 50)
        val a = RandomUtils.randomIntInRange(lo, hi)
        val b = RandomUtils.randomIntInRange(lo, hi)
        return (a + b) / 2
    }

}
