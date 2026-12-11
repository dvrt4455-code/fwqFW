package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import net.minecraft.entity.player.EntityPlayer

/**
 * Low health behaviour. When health is far below the opponent's the bot backs away while still facing them,
 * spams the rod to keep them off, and eats a golden apple whenever there is enough space.
 */
interface Retreat : Rod, Gap {

    /**
     * Call every tick. Returns true while retreat mode is in control, the caller should skip its normal logic then.
     */
    fun retreatTick(player: EntityPlayer, opponent: EntityPlayer, distance: Float): Boolean {
        if (!Adaptive.shouldRetreat(player, opponent)) {
            if (Adaptive.consumeRetreatEnded()) {
                Movement.stopBackward()
                Combat.stopRandomStrafe()
                Movement.clearLeftRight()
            }
            return false
        }

        val hasRod = Inventory.countHotbar("rod") > 0
        val gaps = Inventory.countHotbar("gold")
        if (!hasRod && gaps == 0) {
            return false // nothing to retreat with, just keep fighting
        }

        val now = System.currentTimeMillis()

        // face them, back away and keep sidestepping
        Mouse.startTracking()
        Movement.stopForward()
        Movement.stopJumping()
        Movement.startBackward()
        Combat.startRandomStrafe(300, 900)

        // busy eating or casting, keep backing away
        if (now - lastGap < 2600 || Mouse.isUsingProjectile() || Mouse.rClickDown) {
            return true
        }

        // heal when there is some space
        if (gaps > 0 && distance > 5.5f && now - lastGap > 3500) {
            useGap(distance, false, false)
            return true
        }

        // otherwise keep them off with the rod
        if (hasRod && distance in 1.2f..14f && now - Adaptive.lastRodCast > 250) {
            useRod()
        }
        return true
    }

}
