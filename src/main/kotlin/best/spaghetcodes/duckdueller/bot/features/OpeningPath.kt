package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import net.minecraft.entity.Entity
import net.minecraft.entity.player.EntityPlayer

/**
 * Adds small random sidesteps to the run out of spawn.
 *
 * The bot still runs mostly straight at the opponent (aim is untouched). Every now and then, at random times, it taps
 * A or D for a short random moment, so no two games take exactly the same line. Which key, how long it's held, and
 * the gap until the next tap are all random. It stops once the opponent gets close or after a random time limit, so
 * it never interferes with the combat strafing.
 */
object OpeningPath {

    private enum class Key { NONE, LEFT, RIGHT }

    @Volatile private var active = false
    private var startMs = 0L
    private var durationMs = 0L
    private var stopDistance = 12f

    private var holding = Key.NONE
    private var releaseAtMs = 0L
    private var nextTapMs = 0L

    fun start() {
        release()
        if (DuckDueller.config?.randomOpeningPath == false) {
            active = false
            return
        }
        startMs = System.currentTimeMillis()
        durationMs = RandomUtils.randomIntInRange(3000, 7000).toLong()
        stopDistance = RandomUtils.randomDoubleInRange(10.0, 15.0).toFloat()
        nextTapMs = startMs + RandomUtils.randomIntInRange(300, 1500)
        active = true
    }

    fun stop() {
        active = false
        release()
    }

    /**
     * Call every client tick while the bot is toggled on.
     */
    fun tick(player: EntityPlayer?, opponent: Entity?) {
        if (!active || player == null) return

        val now = System.currentTimeMillis()
        val distance = if (opponent != null) EntityUtils.getDistanceNoY(player, opponent) else Float.MAX_VALUE
        if (now - startMs > durationMs || distance < stopDistance) {
            stop()
            return
        }

        if (holding != Key.NONE) {
            if (now >= releaseAtMs) {
                release()
                nextTapMs = now + RandomUtils.randomIntInRange(400, 2200)
            }
            return
        }

        // don't fight anything else that is already strafing
        if (now >= nextTapMs && !Movement.left() && !Movement.right()) {
            if (RandomUtils.randomBool()) {
                Movement.startLeft()
                holding = Key.LEFT
            } else {
                Movement.startRight()
                holding = Key.RIGHT
            }
            releaseAtMs = now + RandomUtils.randomIntInRange(80, 350)
        }
    }

    // only let go of the key this class pressed, and only if it's still held
    private fun release() {
        when (holding) {
            Key.LEFT -> if (Movement.left()) Movement.stopLeft()
            Key.RIGHT -> if (Movement.right()) Movement.stopRight()
            Key.NONE -> {}
        }
        holding = Key.NONE
    }
}
