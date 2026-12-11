package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.HumanCheck
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.Minecraft

interface Rod {

    private val mc_: Minecraft
        get() = Minecraft.getMinecraft()

    fun useRod() {
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        Mouse.rodAiming = true
        HumanCheck.rodStart(mc_.thePlayer)
        TimeUtils.setTimeout(fun () {
            Inventory.setInvItem("rod")
            HumanCheck.rodSwitched()
            // cast once the (eased) aim has arrived, instead of after a fixed delay: at most ~0.25s
            val t0 = System.currentTimeMillis()
            waitForRodAim(t0 + 60, t0 + RandomUtils.randomIntInRange(200, 260)) { timedOut ->
                HumanCheck.rodCast(mc_.thePlayer, Mouse.aimError, timedOut)
                val r = RandomUtils.randomIntInRange(100, 200)
                Mouse.rClick(r)
                TimeUtils.setTimeout(fun () {
                    Mouse.setUsingProjectile(false)
                    Mouse.rodAiming = false
                    // ease back down to the body over the next moment too, no flick
                    Mouse.rodSettleUntil = System.currentTimeMillis() + RandomUtils.randomIntInRange(250, 350)
                }, RandomUtils.randomIntInRange(30, 70))
                TimeUtils.setTimeout(fun () {
                    if (mc_.thePlayer.heldItem != null && !mc_.thePlayer.heldItem.unlocalizedName.lowercase().contains("bow")) {
                        Inventory.setInvItem("sword")
                        HumanCheck.rodBack()
                    }
                    TimeUtils.setTimeout(fun () {
                        if (StateManager.state == StateManager.States.PLAYING) {
                            Mouse.startLeftAC()
                        }
                    }, RandomUtils.randomIntInRange(100, 150))
                }, r + RandomUtils.randomIntInRange(250, 400))
            }
        }, RandomUtils.randomIntInRange(10, 30))
    }

    /** waits (checking every 10ms, after a short minimum) until the aim is within a few degrees, or the deadline */
    private fun waitForRodAim(earliest: Long, deadline: Long, cast: (Boolean) -> Unit) {
        TimeUtils.setTimeout(fun () {
            val now = System.currentTimeMillis()
            // (the first 2 ticks the aim error can still be toward the old target, so not before then)
            val arrived = now >= earliest && Mouse.aimError < RandomUtils.randomDoubleInRange(2.0, 3.5).toFloat()
            if (arrived || now >= deadline) {
                cast(!arrived)
            } else {
                waitForRodAim(earliest, deadline, cast)
            }
        }, 10)
    }

}