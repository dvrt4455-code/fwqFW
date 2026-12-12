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
            TimeUtils.setTimeout(fun () {
                // only cast if the rod is still in hand (if the bot already went back to the sword, a right click
                // would just block)
                val held = mc_.thePlayer?.heldItem
                if (held == null || !held.unlocalizedName.lowercase().contains("rod")) {
                    Mouse.setUsingProjectile(false)
                    Mouse.rodAiming = false
                    return
                }
                HumanCheck.rodCast(mc_.thePlayer, Mouse.aimError, false)
                val r = RandomUtils.randomIntInRange(100, 200)
                Mouse.rClick(r)
                TimeUtils.setTimeout(fun () {
                    Mouse.setUsingProjectile(false)
                    Mouse.rodAiming = false
                    // come back down to their body smoothly (no flick down)
                    Mouse.rodSettleUntil = System.currentTimeMillis() + RandomUtils.randomIntInRange(200, 300)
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
            }, RandomUtils.randomIntInRange(50, 90))
        }, RandomUtils.randomIntInRange(10, 30))
    }

}
