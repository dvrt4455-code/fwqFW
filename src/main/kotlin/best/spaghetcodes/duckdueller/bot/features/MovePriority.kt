package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.RandomUtils

interface MovePriority {

    fun handle(clear: Boolean, randomStrafe: Boolean, movePriority: ArrayList<Int>) {
        if (clear) {
            Combat.stopRandomStrafe()
            Movement.clearLeftRight()
        } else {
            if (randomStrafe) {
                Combat.startRandomStrafe(1000, 2000) // (timings now come from Combat's humane strafing)
            } else {
                if (movePriority[0] > movePriority[1]) {
                    Combat.stopRandomStrafe()
                    Movement.stopRight()
                    Movement.startLeft()
                } else if (movePriority[1] > movePriority[0]) {
                    Combat.stopRandomStrafe()
                    Movement.stopLeft()
                    Movement.startRight()
                } else {
                    // no side preferred: humane side-steps (the original pressed a fresh random key every tick)
                    Combat.startRandomStrafe(150, 450)
                }
            }
        }
    }

}