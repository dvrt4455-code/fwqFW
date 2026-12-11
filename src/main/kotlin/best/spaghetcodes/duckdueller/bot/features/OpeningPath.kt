package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.RandomUtils

/**
 * Randomizes the route the bot takes when it first leaves spawn.
 *
 * There are no preset paths. While the bot runs at the opponent, its heading wanders: every so often (random
 * interval) it picks a new random angle to either side of the opponent and turns toward it at a random speed. Every
 * value is re-rolled each time, so no two games take the same route. Mouse adds the result on top of its normal aim.
 *
 * The wander eases in out of spawn and fades to zero as the opponent gets close (or after a random time limit), so
 * the bot is always looking straight at the opponent before the fight starts and combat aim is never affected.
 */
object OpeningPath {

    @Volatile private var active = false
    private var startMs = 0L
    private var durationMs = 0L
    private var lastUpdateMs = 0L

    private var maxAngle = 0f      // widest the wander can go this game, degrees
    private var current = 0f       // current offset, degrees
    private var target = 0f        // offset currently being turned toward
    private var turnSpeed = 0f     // degrees per second toward target
    private var nextRetargetMs = 0L

    // offset is full strength beyond fadeFar blocks and zero inside fadeNear blocks
    private var fadeNear = 9f
    private var fadeFar = 20f

    fun start() {
        if (DuckDueller.config?.randomOpeningPath == false) {
            stop()
            return
        }
        startMs = System.currentTimeMillis()
        lastUpdateMs = startMs
        durationMs = RandomUtils.randomIntInRange(2500, 6000).toLong()
        maxAngle = RandomUtils.randomDoubleInRange(8.0, 32.0).toFloat()
        fadeNear = RandomUtils.randomDoubleInRange(7.0, 11.0).toFloat()
        fadeFar = fadeNear + RandomUtils.randomDoubleInRange(8.0, 14.0).toFloat()
        current = 0f
        retarget(startMs)
        active = true
    }

    fun stop() {
        active = false
        current = 0f
        target = 0f
    }

    private fun retarget(now: Long) {
        target = RandomUtils.randomDoubleInRange(-maxAngle.toDouble(), maxAngle.toDouble()).toFloat()
        turnSpeed = RandomUtils.randomDoubleInRange(10.0, 45.0).toFloat()
        nextRetargetMs = now + RandomUtils.randomIntInRange(300, 1600)
    }

    /**
     * Extra yaw (degrees) to add to the aim at the opponent this tick. Zero when inactive.
     * @param distance horizontal distance to the opponent
     */
    fun yawOffset(distance: Float): Float {
        if (!active) return 0f

        val now = System.currentTimeMillis()
        val elapsed = now - startMs
        if (elapsed > durationMs + 1500) { // fully faded out by time, done for this game
            stop()
            return 0f
        }

        // move the wander toward its current random target, and pick a new one when due
        val dt = ((now - lastUpdateMs) / 1000f).coerceAtMost(0.2f)
        lastUpdateMs = now
        val step = turnSpeed * dt
        current = if (current < target) minOf(current + step, target) else maxOf(current - step, target)
        if (now >= nextRetargetMs) retarget(now)

        // ease in out of spawn, fade with distance, and fade over the last 1.5s of the time limit
        val easeIn = (elapsed / 400f).coerceIn(0f, 1f)
        val distFade = ((distance - fadeNear) / (fadeFar - fadeNear)).coerceIn(0f, 1f)
        val timeFade = if (elapsed <= durationMs) 1f else 1f - (elapsed - durationMs) / 1500f

        return current * easeIn * distFade * timeFade
    }
}
