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
            // cast once the camera has (smoothly) arrived, instead of after a fixed 50-90ms, mid flick.
            // never before the original's 50ms, never later than ~0.35s
            val t0 = System.currentTimeMillis()
            waitForRodAim(t0 + RandomUtils.randomIntInRange(50, 90), t0 + RandomUtils.randomIntInRange(300, 360)) { timedOut ->
                HumanCheck.rodCast(mc_.thePlayer, Mouse.aimError, timedOut)
                val r = RandomUtils.randomIntInRange(100, 200)
                Mouse.rClick(r)
                TimeUtils.setTimeout(fun () {
                    Mouse.setUsingProjectile(false)
                    Mouse.rodAiming = false
                    // come back down to their body smoothly too (no flick down)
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

    /** checks every 10ms (after [earliest]) until the aim is within a few degrees, or [deadline] */
    private fun waitForRodAim(earliest: Long, deadline: Long, cast: (Boolean) -> Unit) {
        TimeUtils.setTimeout(fun () {
            val now = System.currentTimeMillis()
            val arrived = now >= earliest && Mouse.aimError < RandomUtils.randomDoubleInRange(2.0, 3.5).toFloat()
            if (arrived || now >= deadline) {
                cast(!arrived)
            } else {
                waitForRodAim(earliest, deadline, cast)
            }
        }, 10)
    }

}
