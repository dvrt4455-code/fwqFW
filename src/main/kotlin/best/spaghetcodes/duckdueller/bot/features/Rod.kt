package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.Minecraft

interface Rod {

    private val mc_: Minecraft
        get() = Minecraft.getMinecraft()

    /**
     * Select the rod, wait for the aim to arrive, cast, then switch back to the sword.
     *
     * Switching away makes the hook despawn on its own. Reeling it in (right clicking again while it is out) is what
     * costs durability, so the bot never reels: it switches away as soon as the hook has hit or finished its flight.
     * That also means a new cast can't turn into a reel, so casts are only started while no hook is out.
     */
    fun useRod() {
        val player = mc_.thePlayer ?: return
        if (player.fishEntity != null) return // a hook is still out, casting now would reel it in

        val seq = Adaptive.nextRodSeq()
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        Mouse.rodAiming = true

        TimeUtils.setTimeout(fun () {
            if (seq != Adaptive.rodSeq) return
            Inventory.setInvItem("rod")
            TimeUtils.setTimeout(fun () {
                // the aim eases in smoothly, so wait until it has arrived before casting
                waitForRodAim(seq, System.currentTimeMillis() + 600) {
                    val r = RandomUtils.randomIntInRange(100, 200)
                    Adaptive.rodCastStarted()
                    Mouse.rClick(r)

                    val castAt = System.currentTimeMillis()
                    val flightMs = if (Mouse.rodFlightTicks > 0.0) (Mouse.rodFlightTicks * 50.0).toInt() else 400

                    // keep aiming until after the hook has actually been launched
                    TimeUtils.setTimeout(fun () {
                        if (seq == Adaptive.rodSeq) {
                            Mouse.setUsingProjectile(false)
                            Mouse.rodAiming = false
                        }
                    }, RandomUtils.randomIntInRange(120, 160))

                    // switch away once the hook connected, or after it has had time to fly
                    switchAwayWhenDone(seq, castAt + 80, castAt + maxOf(r + 30, flightMs + 120)) {
                        val held = mc_.thePlayer?.heldItem
                        if (held != null && !held.unlocalizedName.lowercase().contains("bow")) {
                            Inventory.setInvItem("sword")
                        }
                        TimeUtils.setTimeout(fun () {
                            if (seq == Adaptive.rodSeq && StateManager.state == StateManager.States.PLAYING) {
                                Mouse.startLeftAC()
                            }
                        }, RandomUtils.randomIntInRange(100, 150))
                    }
                }
            }, RandomUtils.randomIntInRange(50, 90))
        }, RandomUtils.randomIntInRange(10, 30))
    }

    private fun waitForRodAim(seq: Int, deadline: Long, cast: () -> Unit) {
        if (seq != Adaptive.rodSeq) return
        if (Mouse.aimError() <= Mouse.rodTolerance() || System.currentTimeMillis() >= deadline) {
            cast()
        } else {
            TimeUtils.setTimeout(fun () {
                waitForRodAim(seq, deadline, cast)
            }, 20)
        }
    }

    private fun switchAwayWhenDone(seq: Int, earliest: Long, deadline: Long, done: () -> Unit) {
        if (seq != Adaptive.rodSeq) return
        val now = System.currentTimeMillis()
        val hook = mc_.thePlayer?.fishEntity
        val hit = Adaptive.hookConnected || (hook != null && hook.caughtEntity != null)
        if ((hit && now >= earliest) || now >= deadline) {
            done()
        } else {
            TimeUtils.setTimeout(fun () {
                switchAwayWhenDone(seq, earliest, deadline, done)
            }, 20)
        }
    }

}
