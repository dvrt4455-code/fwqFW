package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.ChatUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils

interface Gap {

    var lastGap: Long

    fun useGap(distance: Float, run: Boolean, facingAway: Boolean) {
        lastGap = System.currentTimeMillis()
        fun gap() {
            Mouse.stopLeftAC()
            if (Inventory.setInvItem("gold")) {
                ChatUtils.info("About to gap")
                val r = RandomUtils.randomIntInRange(1750, 1850) // eating takes 1.6s
                Mouse.rClick(r)

                TimeUtils.setTimeout(fun () {
                    Inventory.setInvItem("sword")

                    TimeUtils.setTimeout(fun () {
                        Mouse.setRunningAway(false)
                    }, RandomUtils.randomIntInRange(100, 200))
                }, r + RandomUtils.randomIntInRange(80, 140))
            }
        }

        val time = when (distance) {
            in 0f..7f -> RandomUtils.randomIntInRange(1200, 1500)
            in 7f..15f -> RandomUtils.randomIntInRange(900, 1300)
            else -> RandomUtils.randomIntInRange(600, 900)
        }
        if (run && !facingAway) {
            Mouse.setUsingProjectile(false)
            Mouse.setRunningAway(true)
            Movement.startJumping()

            TimeUtils.setTimeout(fun () { gap() }, time)
        } else {
            gap()
        }
    }

}