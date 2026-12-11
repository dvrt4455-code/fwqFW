package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import net.minecraft.entity.player.EntityPlayer

/**
 * Low health behaviour: play passive. The bot never runs away, it works in a cycle instead:
 *  1. ROD:    hold a close rod range, strafe and rod until a rod hit lands
 *  2. STRIKE: step in and land one sword hit while they are knocked back
 *  3. BACK:   back away while still facing them, then go back to 1
 */
interface Retreat : Rod, Gap {

    /**
     * Call every tick. Returns true while passive mode is in control, the caller should skip its normal logic then.
     */
    fun retreatTick(player: EntityPlayer, opponent: EntityPlayer, distance: Float): Boolean {
        if (!Adaptive.shouldRetreat(player, opponent)) {
            if (Adaptive.consumeRetreatEnded()) {
                Tactics.passiveOn = false
                Movement.stopBackward()
                Combat.stopRandomStrafe()
                Movement.clearLeftRight()
            }
            return false
        }

        val hasRod = Inventory.countHotbar("rod") > 0
        if (!hasRod) {
            return false // nothing to play passive with, just keep fighting
        }

        val now = System.currentTimeMillis()

        // right on top of us: passive play doesn't mean letting them hit us for free. fight back with the sword
        // (swing, strafe, no backing off, no rod) until they are out of reach again
        if (distance < 3.6f || (Tactics.underAttack(distance) && distance < 5.0f)) {
            Mouse.startTracking()
            Movement.startSprinting()
            Movement.stopBackward()
            // low on health: hold our ground and swing, don't press into them. but under a combo standing still keeps
            // us in it: then keep moving into them so our hit back lands, and strafe out of their aim
            if (Tactics.underAttack(distance)) Movement.startForward() else Movement.stopForward()
            Combat.startRandomStrafe(150, 380)
            val held = player.heldItem?.unlocalizedName?.lowercase() ?: ""
            if (!held.contains("sword")) {
                if (!Mouse.isUsingProjectile() && !Mouse.rClickDown) Inventory.setInvItem("sword")
            } else {
                Mouse.startLeftAC()
            }
            return true
        }

        if (!Tactics.passiveOn) {
            Tactics.passiveOn = true
            Tactics.setPhase(Tactics.PHASE_ROD)
        }

        Mouse.startTracking()
        Movement.startSprinting()
        Movement.stopJumping()

        when (Tactics.passivePhase) {
            Tactics.PHASE_ROD -> {
                if (Tactics.lastRodHit > Tactics.phaseStart && Tactics.rodAdvantageLive(distance)) {
                    Tactics.setPhase(Tactics.PHASE_STRIKE) // a rod hit we can still use: now the sword hit
                } else {
                    // low on health the rod keeps going until it lands: no going in without it
                    Mouse.stopLeftAC()
                    holdRodRange(distance)
                    Combat.startRandomStrafe(250, 650)

                    // heal if there is plenty of room
                    val eating = now - lastGap < 2300
                    if (!eating && Inventory.countHotbar("gold") > 0 && distance > 8f && now - lastGap > 3500) {
                        useGap(distance, false, true)
                    } else if (!eating && distance in 1.5f..11f && now - Adaptive.lastRodCast > 100 &&
                        !Mouse.isUsingProjectile() && !Mouse.rClickDown && now >= Tactics.meleeLockUntil) {
                        useRod()
                    }
                }
            }
            Tactics.PHASE_STRIKE -> {
                if (distance > 7f) {
                    Tactics.setPhase(Tactics.PHASE_ROD) // they got away, don't chase with the sword, rod them
                } else if (Tactics.lastSwordHit > Tactics.phaseStart || now - Tactics.phaseStart > 1500) {
                    Tactics.setPhase(Tactics.PHASE_BACK)
                } else {
                    Combat.stopRandomStrafe()
                    Movement.stopBackward()
                    Movement.startForward()
                    if (!Mouse.isUsingProjectile() && !Mouse.rClickDown) {
                        val held = player.heldItem
                        if (held == null || !held.unlocalizedName.lowercase().contains("sword")) {
                            Inventory.setInvItem("sword")
                        }
                        if (distance < 4.5f) Mouse.startLeftAC()
                    }
                }
            }
            else -> { // PHASE_BACK
                Mouse.stopLeftAC()
                if (distance >= 4.2f || now - Tactics.phaseStart > 600) {
                    Tactics.setPhase(Tactics.PHASE_ROD)
                } else {
                    Movement.stopForward()
                    // S is slower than their sprint: against a chaser only strafe, the next rod is what stops them
                    if (OpponentModel.outpacesBackpedal()) Movement.stopBackward() else Movement.startBackward()
                    Combat.startRandomStrafe(250, 600)
                }
            }
        }
        return true
    }

    private fun holdRodRange(distance: Float) {
        val range = Adaptive.rodRange().coerceAtMost(4.5f)
        if (distance > range + 1.0f) {
            Movement.stopBackward()
            Movement.startForward()
        } else if (distance < range - 1.0f) {
            Movement.stopForward()
            if (OpponentModel.outpacesBackpedal()) Movement.stopBackward() else Movement.startBackward()
        } else {
            Movement.stopForward()
            Movement.stopBackward()
        }
    }

}
