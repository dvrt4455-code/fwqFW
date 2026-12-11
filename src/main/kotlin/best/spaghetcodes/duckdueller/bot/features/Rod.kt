package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import net.minecraft.client.Minecraft
import net.minecraft.entity.player.EntityPlayer
import kotlin.math.atan

interface Rod {

    private val mc_: Minecraft
        get() = Minecraft.getMinecraft()

    /**
     * Select the rod, wait for the aim to arrive, cast, then switch back to the sword.
     *
     * Switching away makes the hook despawn on its own. Reeling it in (right clicking again while it is out) is what
     * costs durability, so the bot never reels: it switches away as soon as the hook has hit or finished its flight.
     * That also means a new cast can't turn into a reel, so casts are only started while no hook is out.
     *
     * Everything here is tuned for speed: tiny delays, and the cast goes out as soon as the aim is close enough to
     * hit instead of waiting for it to be perfect.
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
                // the aim is already swinging toward the target, cast as soon as it is close enough
                waitForRodAim(seq, System.currentTimeMillis() + 220) {
                    val r = RandomUtils.randomIntInRange(70, 90)
                    Adaptive.rodCastStarted()
                    Mouse.rClick(r)

                    val castAt = System.currentTimeMillis()
                    val flightMs = if (Mouse.rodFlightTicks > 0.0) (Mouse.rodFlightTicks * 50.0).toInt() else 300

                    // keep aiming until after the hook has actually been launched
                    TimeUtils.setTimeout(fun () {
                        if (seq == Adaptive.rodSeq) {
                            Mouse.setUsingProjectile(false)
                            Mouse.rodAiming = false
                        }
                    }, RandomUtils.randomIntInRange(60, 80))

                    // switch away once the hook connected, or after it has had time to fly
                    switchAwayWhenDone(seq, castAt + 50, castAt + maxOf(r + 20, flightMs + 55), doubleArrayOf(Double.MAX_VALUE)) {
                        val held = mc_.thePlayer?.heldItem
                        if (held != null && !held.unlocalizedName.lowercase().contains("bow")) {
                            Inventory.setInvItem("sword")
                        }
                        // never swing right away, and not at all while backing off to heal
                        TimeUtils.setTimeout(fun () {
                            if (seq == Adaptive.rodSeq && StateManager.state == StateManager.States.PLAYING && !Adaptive.isRetreating()) {
                                Mouse.startLeftAC()
                            }
                        }, RandomUtils.randomIntInRange(30, 60))
                    }
                }
            }, RandomUtils.randomIntInRange(15, 30))
        }, RandomUtils.randomIntInRange(3, 10))
    }

    /**
     * The rod hit gate. The bot doesn't walk into melee before it has landed a rod hit: it holds a distance where
     * the rod connects, strafes with A and D, steps in or out with W and S only to stay in range, and rods.
     * Returns true while it is in control, the caller should skip its normal logic then.
     */
    fun rodGateTick(player: EntityPlayer, distance: Float, combo: Int, opponentCombo: Int): Boolean {
        val hasRod = Inventory.countHotbar("rod") > 0
        if (!Tactics.gateActive(distance, combo, opponentCombo, hasRod)) {
            if (Tactics.consumeGateReleased()) {
                Combat.stopRandomStrafe()
                Movement.clearLeftRight()
                Movement.stopBackward()
            }
            return false
        }

        Mouse.startTracking()
        Movement.startSprinting()
        if (distance > 3.4f) Mouse.stopLeftAC()

        val range = Adaptive.rodRange()
        // how eagerly it closes in: pressing W until it is at range, or stopping a bit earlier
        val closeIn = if (Adaptive.rodPressure()) range else range + 0.5f
        Movement.stopBackward()
        if (distance > closeIn) {
            // not in rod range yet: walk up, but zig-zag on the way instead of running in a straight line
            Movement.startForward()
            if (distance < closeIn + 10f) {
                Combat.startRandomStrafe(300, 800)
            } else {
                Combat.stopRandomStrafe()
            }
        } else {
            // in range: let go of W and move with A and D only, the rod does the work
            Movement.stopForward()
            Combat.startRandomStrafe(200, 600)
        }

        if (distance > range + 4f && !Mouse.isUsingProjectile()) {
            Movement.startJumping()
        } else {
            Movement.stopJumping()
        }

        // only rod from close range, a hit from across the arena doesn't set up anything
        val now = System.currentTimeMillis()
        if (distance <= closeIn + 0.5f && now - Adaptive.lastRodCast > 100 && !Mouse.isUsingProjectile() && !Mouse.rClickDown) {
            useRod()
        }
        return true
    }

    /**
     * How many degrees of aim error still hit: the hook is about 0.6 blocks wide, so far targets need a tighter aim
     */
    private fun aimTolerance(): Float {
        val opp = DuckDueller.bot?.opponent() ?: return 4f
        val d = EntityUtils.getDistanceNoY(mc_.thePlayer, opp).coerceAtLeast(1.5f)
        return Math.toDegrees(atan(0.3 / d.toDouble())).toFloat().coerceIn(2f, 7f)
    }

    private fun waitForRodAim(seq: Int, deadline: Long, cast: () -> Unit) {
        if (seq != Adaptive.rodSeq) return
        if (Mouse.aimError() < aimTolerance() || System.currentTimeMillis() >= deadline) {
            cast()
        } else {
            TimeUtils.setTimeout(fun () {
                waitForRodAim(seq, deadline, cast)
            }, 8)
        }
    }

    /**
     * Waits for the hook to connect and then pulls back to the sword. A miss is noticed as early as possible, as soon
     * as the hook has landed or flown past the opponent, so the next cast can go out right away.
     * closest[0] is the closest the hook has been to the opponent so far.
     */
    private fun switchAwayWhenDone(seq: Int, earliest: Long, deadline: Long, closest: DoubleArray, done: () -> Unit) {
        if (seq != Adaptive.rodSeq) return
        val now = System.currentTimeMillis()
        val hook = mc_.thePlayer?.fishEntity
        val hit = Adaptive.hookConnected || (hook != null && hook.caughtEntity != null)

        var missed = false
        if (hook != null && !hit && now >= earliest) {
            if (hook.isCollided) {
                missed = true // landed on the ground or in a wall
            } else {
                val opp = DuckDueller.bot?.opponent()
                if (opp != null) {
                    val d = hook.getDistanceToEntity(opp).toDouble()
                    if (d < closest[0]) {
                        closest[0] = d
                    } else if (d > closest[0] + 0.8) {
                        missed = true // flew past them
                    }
                }
            }
        }

        if ((hit && now >= earliest) || missed || now >= deadline) {
            done()
        } else {
            TimeUtils.setTimeout(fun () {
                switchAwayWhenDone(seq, earliest, deadline, closest, done)
            }, 10)
        }
    }

}
