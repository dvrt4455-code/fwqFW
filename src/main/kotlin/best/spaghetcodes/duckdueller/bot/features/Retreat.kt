package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.WorldUtils
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.init.Blocks

/**
 * Low health behaviour. When health is far below the opponent's the bot gets away from them:
 *  - opponent close: face them, back off, strafe and spam the rod to knock them away
 *  - enough distance: turn around and sprint (jumping) away, then eat a golden apple once there is room
 */
interface Retreat : Rod, Gap {

    /**
     * Call every tick. Returns true while retreat mode is in control, the caller should skip its normal logic then.
     */
    fun retreatTick(player: EntityPlayer, opponent: EntityPlayer, distance: Float): Boolean {
        if (!Adaptive.shouldRetreat(player, opponent)) {
            if (Adaptive.consumeRetreatEnded()) {
                Tactics.fleeing = false
                Mouse.setRunningAway(false)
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
        Mouse.startTracking()

        val eating = now - lastGap < 2300

        // a wall or an edge ahead means running is a bad idea for a moment
        if (Tactics.fleeing && !eating) {
            if (WorldUtils.blockInFront(player, 3f, 1.5f) != Blocks.air || WorldUtils.airInFront(player, 5f)) {
                Tactics.corneredUntil = now + 1200
            }
        }
        val cornered = now < Tactics.corneredUntil

        // hysteresis: start running once there is some distance, go back to rod spamming when they catch up
        if (cornered) {
            Tactics.fleeing = false
        } else if (!Tactics.fleeing && distance >= 6.5f) {
            Tactics.fleeing = true
        } else if (Tactics.fleeing && distance <= 3.5f && !eating) {
            Tactics.fleeing = false
        }

        if (Tactics.fleeing) {
            // turn around and run away, sprinting
            Mouse.setUsingProjectile(false)
            if (!Mouse.isRunningAway()) Mouse.setRunningAway(true) // setting it resets the locked run direction
            Mouse.stopLeftAC()
            Combat.stopRandomStrafe()
            Movement.clearLeftRight()
            Movement.stopBackward()
            Movement.startForward()
            Movement.startSprinting()

            if (eating || Mouse.rClickDown) {
                Movement.stopJumping()
                return true
            }
            Movement.startJumping()

            // eat once there is enough room
            if (gaps > 0 && distance > 8f && now - lastGap > 3500) {
                useGap(distance, false, true)
            }
            return true
        }

        // too close to run: face them, back off, strafe and keep them away with the rod
        if (Mouse.isRunningAway() && !eating) Mouse.setRunningAway(false)
        Movement.stopForward()
        Movement.stopJumping()
        Movement.startBackward()
        Combat.startRandomStrafe(300, 900)

        // busy eating or casting, keep backing away
        if (eating || Mouse.isUsingProjectile() || Mouse.rClickDown) {
            return true
        }

        // heal when there is some space and nothing better to do
        if (gaps > 0 && distance > 5.5f && now - lastGap > 3500 && !hasRod) {
            useGap(distance, false, false)
            return true
        }

        if (hasRod && distance in 1.2f..14f && now - Adaptive.lastRodCast > 120) {
            useRod()
        }
        return true
    }

}
