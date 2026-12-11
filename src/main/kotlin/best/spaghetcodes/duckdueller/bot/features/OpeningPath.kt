package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.player.Mouse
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
 * the gap until the next tap are all random. It ends for good (for the rest of the game) as soon as the opponent is a
 * few blocks outside attack range, either player takes a hit, the bot attacks or uses a bow, rod or potion, or a
 * random time limit passes, so it never runs during combat.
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
        // always finish well before attack range, so it's over before any combat starts
        val attackRange = (DuckDueller.config?.maxDistanceAttack ?: 10).toFloat()
        stopDistance = attackRange + RandomUtils.randomDoubleInRange(4.0, 8.0).toFloat()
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
        // opening is over: time limit, opponent getting close, anyone took a hit, or the bot is using bow/rod/pots
        if (now - startMs > durationMs || distance < stopDistance || player.hurtTime > 0 ||
            (opponent is EntityPlayer && opponent.hurtTime > 0) ||
            Mouse.isUsingProjectile() || Mouse.rodAiming || Mouse.isUsingPotion() || Mouse.isRunningAway()) {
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
