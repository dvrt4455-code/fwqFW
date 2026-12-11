package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.RandomUtils

/**
 * The walk out of spawn: mostly straight, with an A or D tapped now and then at random, so the opening isn't the
 * same line every game. Runs for the first few seconds only and stops well before any fighting (once the opponent is
 * within 22 blocks), so it never interferes with combat.
 */
object OpeningPath {
    private var active = false
    private var endAt = 0L
    private var tapDir = 0
    private var tapUntil = 0L
    private var nextTapAt = 0L

    fun start() {
        if (DuckDueller.config?.randomOpeningPath == false) return
        val now = System.currentTimeMillis()
        active = true
        endAt = now + RandomUtils.randomIntInRange(2500, 4500)
        tapDir = 0
        nextTapAt = now + RandomUtils.randomIntInRange(200, 700)
    }

    fun stop() {
        if (active && tapDir != 0) Movement.clearLeftRight()
        active = false
        tapDir = 0
    }

    /** called every tick after the bot's own logic, so the tap wins for that tick */
    fun tick(distance: Float) {
        if (!active) return
        val now = System.currentTimeMillis()
        if (now > endAt || distance < 22f) {
            stop()
            return
        }
        if (tapDir != 0 && now >= tapUntil) {
            tapDir = 0
            nextTapAt = now + RandomUtils.randomIntInRange(300, 900)
        }
        if (tapDir == 0 && now >= nextTapAt) {
            if (RandomUtils.randomIntInRange(1, 100) <= 60) {
                tapDir = if (RandomUtils.randomBool()) 1 else -1
                tapUntil = now + RandomUtils.randomIntInRange(80, 260)
            } else {
                nextTapAt = now + RandomUtils.randomIntInRange(200, 600)
            }
        }
        when {
            tapDir > 0 -> { Movement.stopLeft(); Movement.startRight() }
            tapDir < 0 -> { Movement.stopRight(); Movement.startLeft() }
            else -> Movement.clearLeftRight() // straight between taps
        }
    }
}
