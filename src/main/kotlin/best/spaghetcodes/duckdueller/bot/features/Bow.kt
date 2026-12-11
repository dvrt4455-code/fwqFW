package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils

interface Bow {

    fun useBow(distance: Float, cb: () -> Unit) {
        // already drawing (or a rod/potion is going): never start a second draw on top of it
        if (Mouse.isUsingProjectile() || Mouse.rClickDown) return
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        TimeUtils.setTimeout(fun () {
            Inventory.setInvItem("bow")
            TimeUtils.setTimeout(fun () {
                // a full draw (20 ticks) shoots 3 blocks/tick, half a draw only about 1.5: slower arrows drop more and
                // fly longer, so the lead has to guess further ahead. past close range always draw fully
                val r = when (distance) {
                    in 0f..7f -> RandomUtils.randomIntInRange(600, 750)
                    else -> RandomUtils.randomIntInRange(1030, 1110)
                }
                // holds at least r, then releases as soon as the aim has settled on the solved arrow aim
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