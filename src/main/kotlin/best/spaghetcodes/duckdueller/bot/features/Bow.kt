package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils

interface Bow {

    fun useBow(distance: Float, cb: () -> Unit) {
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        TimeUtils.setTimeout(fun () {
            Inventory.setInvItem("bow")
            TimeUtils.setTimeout(fun () {
                val r = when (distance) {
                    in 0f..7f -> RandomUtils.randomIntInRange(600, 750)
                    in 7f..15f -> RandomUtils.randomIntInRange(850, 1000)
                    else -> RandomUtils.randomIntInRange(1000, 1200)
                }
                // holds at least r, then releases only once the aim has settled on target (up to 200ms extra)
                Mouse.bowShot(r) {
                    TimeUtils.setTimeout(fun () {
                        Mouse.setUsingProjectile(false)
                        Inventory.setInvItem("sword")
                        TimeUtils.setTimeout(fun () {
                            if (StateManager.state == StateManager.States.PLAYING) {
                                Mouse.startLeftAC()
                                cb()
                            }
                        }, RandomUtils.randomIntInRange(40, 80))
                    }, RandomUtils.randomIntInRange(40, 80))
                }
            }, RandomUtils.randomIntInRange(40, 80))
        }, RandomUtils.randomIntInRange(10, 30))
    }

}