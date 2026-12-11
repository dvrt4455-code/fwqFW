package best.spaghetcodes.duckdueller.bot.bots

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.features.Retreat
import best.spaghetcodes.duckdueller.bot.BotBase
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.bot.features.Bow
import best.spaghetcodes.duckdueller.bot.features.MovePriority
import best.spaghetcodes.duckdueller.bot.features.Rod
import best.spaghetcodes.duckdueller.bot.features.Tactics
import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.*
import net.minecraft.init.Blocks
import net.minecraft.util.Vec3

class Classic : BotBase("/play duels_classic_duel"), Bow, Rod, Retreat, MovePriority {

    override fun getName(): String {
        return "Classic"
    }

    init {
        setStatKeys(
            mapOf(
                "wins" to "player.stats.Duels.classic_duel_wins",
                "losses" to "player.stats.Duels.classic_duel_losses",
                "ws" to "player.stats.Duels.current_classic_winstreak",
            )
        )
    }

    var shotsFired = 0
    var maxArrows = 5

    override var lastGap = 0L

    override fun onGameStart() {
        Movement.startSprinting()
        Movement.startForward()
    }

    override fun onGameEnd() {
        shotsFired = 0
        Mouse.stopLeftAC()
        val i = TimeUtils.setInterval(Mouse::stopLeftAC, 100, 100)
        TimeUtils.setTimeout(fun () {
            i?.cancel()
            Mouse.stopTracking()
            Movement.clearAll()
            Combat.stopRandomStrafe()
        }, RandomUtils.randomIntInRange(200, 400))
    }

    var tapping = false

    override fun onAttack() {
        val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())
        if (Tactics.isRodHit(distance)) {
            // a rod hit isn't a combo hit. no waiting around either: the opponent has just been knocked back,
            // so the best thing is to charge straight in while they are still off balance
            combo--
            Tactics.rodHit(EntityUtils.getDistanceNoY(mc.thePlayer, opponent())) // where it landed decides if it's worth going in
            tapping = false
            Movement.startForward()
            return
        }
        Tactics.swordHit()
        // no sprint resets (W-taps) after hits: removed on purpose
        if (distance < 3) {
            if (mc.thePlayer != null && mc.thePlayer.heldItem != null) {
                val n = mc.thePlayer.heldItem.unlocalizedName.lowercase()
                // the block hit is held by Tactics.blockHitTick now, the old tap-block made the bot stop swinging
                if (n.contains("sword") && DuckDueller.config?.blockHit != true) {
                    Mouse.rClick(RandomUtils.randomIntInRange(80, 100)) // otherwise just blockhit
                }
            }
        }
        if (combo >= 3) {
            Movement.clearLeftRight()
        }
    }

    override fun onTick() {
        var needJump = false
        if (mc.thePlayer != null) {
            if (WorldUtils.blockInFront(mc.thePlayer, 2f, 0.5f) != Blocks.air && mc.thePlayer.onGround) {
                needJump = true
                Movement.singleJump(RandomUtils.randomIntInRange(150, 250))
            }
        }
        if (opponent() != null && mc.theWorld != null && mc.thePlayer != null) {
            if (!mc.thePlayer.isSprinting) {
                Movement.startSprinting()
            }

            val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())

            if (distance < (DuckDueller.config?.maxDistanceLook ?: 150)) {
                Mouse.startTracking()
            } else {
                Mouse.stopTracking()
            }

            // dodge arrows while the opponent has a bow drawn
            if (Tactics.dodgeTick(opponent()!!, distance)) {
                return
            }

            // eating: don't switch away to the rod or sword in the middle of it, keep moving instead
            if (System.currentTimeMillis() - lastGap < 2300) {
                Mouse.startTracking()
                Combat.startRandomStrafe(250, 600)
                return
            }
            if (Tactics.gapNow(mc.thePlayer.health, distance, opponentCombo, combo, System.currentTimeMillis() - lastGap) &&
                Inventory.countHotbar("gold") > 0 && !Mouse.isUsingProjectile()) {
                useGap(distance, false, true)
                return
            }

            // very low health compared to the opponent: back away, spam the rod, heal
            // finishing arrow: far off and nearly dead, shoot instead of chasing. checked before the rod logic and the
            // low health mode, which both take over the whole tick (it never got here behind them)
            if (Tactics.finishWithBow(opponent()!!, distance) && !Mouse.isUsingProjectile() && !Mouse.rClickDown &&
                Inventory.countHotbar("bow") > 0 && Inventory.countAll("arrow") > 0) {
                DebugLog.event("finishing arrow at ${"%.1f".format(distance)}")
                useBow(distance, fun () { shotsFired++ })
                return
            }
            if (Mouse.isUsingProjectile() && distance > 6f && mc.thePlayer.heldItem?.unlocalizedName?.lowercase()?.contains("bow") == true) {
                // a draw is in progress: keep still-ish and let it finish (strafing only, no rod logic interfering)
                Mouse.startTracking()
                Movement.stopForward()
                Combat.startRandomStrafe(200, 500)
                return
            }

            if (retreatTick(mc.thePlayer, opponent()!!, distance)) {
                return
            }

            // don't walk into melee without a rod hit first: hold rod range, strafe and rod until one lands
            if (rodGateTick(mc.thePlayer, distance, combo, opponentCombo)) {
                return
            }

            // they are off balance after a rod hit: charge in, hop for speed, swing as soon as they are in reach
            // passive: no pressing in without an advantage. contact without one is answered standing still,
            // strafing against their aim and swinging as they step into reach
            if (!Tactics.mayPush(distance, combo) && !Mouse.isUsingProjectile()) {
                Tactics.passiveContactUntil = System.currentTimeMillis() + 120 // lets the block-hit guard their swings
                Mouse.startTracking()
                Movement.startSprinting()
                // rod first: no rod advantage yet, they aren't hitting us or running us down, and they are outside
                // our sword reach (so we aren't trading): don't stand in their reach waiting, step back out to rod
                // distance and let the rod start it
                if (!Tactics.rodAdvantageLive(distance) && Inventory.countHotbar("rod") > 0 && !Tactics.underAttack(distance) &&
                    !best.spaghetcodes.duckdueller.bot.features.OpponentModel.outpacesBackpedal() && distance > Tactics.ourReach()) {
                    Movement.stopForward()
                    Mouse.stopLeftAC()
                    Movement.startBackward()
                    Combat.startRandomStrafe(200, 450)
                    return
                }
                Movement.stopBackward()
                if (Tactics.inSwordExchange() || (Tactics.underAttack(distance) && distance <= Tactics.theirReach())) {
                    // being comboed in their reach: standing still is how you stay in a combo. keep sprinting into them
                    // so our hit back lands with knockback, and keep strafing out of their aim
                    Movement.startForward()
                } else {
                    Movement.stopForward()
                }
                Movement.stopJumping()
                Combat.startRandomStrafe(150, 350)
                val held = mc.thePlayer.heldItem?.unlocalizedName?.lowercase() ?: ""
                if (distance < 3.8f && !held.contains("sword")) Inventory.setInvItem("sword")
                // no rod advantage: only swing back when they are really in our reach, never start swinging early
                // rod first, even up close: no rod hit yet and they aren't hitting us -> rod them from here (a close
                // rod is easy to land), then the sword. being hit: swing back, a little beyond our usual reach (their
                // hits land from further on this server, so do ours)
                val hitBack = Tactics.underAttack(distance) || System.currentTimeMillis() - Tactics.lastHitTaken < 1500
                if (!hitBack && !Tactics.rodAdvantageLive(distance) && !Tactics.openedWithRod && Inventory.countHotbar("rod") > 0 &&
                    distance >= 2.0f && mc.thePlayer.fishEntity == null && !Mouse.rodAiming && !Mouse.isUsingProjectile() &&
                    System.currentTimeMillis() - best.spaghetcodes.duckdueller.bot.features.Adaptive.lastRodCast > 450) {
                    Mouse.stopLeftAC()
                    DebugLog.event("close rod at ${"%.2f".format(distance)}: no rod hit yet")
                    useRod()
                    return
                }
                val swingRange = if (hitBack) Tactics.ourReach() + 0.6f else Tactics.ourReach()
                if (distance <= swingRange && held.contains("sword")) Mouse.startLeftAC() else Mouse.stopLeftAC()
                return
            }

            if (Tactics.chargeNow(distance) && !Mouse.isUsingProjectile() &&
                mc.thePlayer.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true) {
                Mouse.startTracking()
                Combat.stopRandomStrafe()
                Movement.startSprinting()
                Movement.stopBackward()
                if (!tapping) Movement.startForward()
                // time the jump so we are falling as we get there: a critical hit, and the fastest way in
                if (Tactics.critJumpNow(mc.thePlayer, distance)) Tactics.jumpNow(RandomUtils.randomIntInRange(90, 130).toLong())
                if (distance <= Tactics.SWING_RANGE) Mouse.startLeftAC()
                return
            }

            if (distance < (DuckDueller.config?.maxDistanceAttack ?: 10)) {
                if (mc.thePlayer.heldItem != null && mc.thePlayer.heldItem.unlocalizedName.lowercase().contains("sword")) {
                    Mouse.startLeftAC()
                }
            } else {
                Mouse.stopLeftAC()
            }

            // jumping is kept to a minimum: over blocks, and the timed crit jump on a real opening. hopping around
            // the arena gives away the low ground and the ability to strafe or reset sprint while in the air
            if (!needJump) Movement.stopJumping()

            val movePriority = arrayListOf(0, 0)
            var clear = false
            var randomStrafe = false

            if (distance < 1 || (distance < 2.7 && combo >= 1)) {
                Movement.stopForward()
            } else {
                if (!tapping) {
                    Movement.startForward()
                }
            }

            if (distance < 1.5 && mc.thePlayer.heldItem != null && !mc.thePlayer.heldItem.unlocalizedName.lowercase().contains("sword")) {
                Inventory.setInvItem("sword")
                Mouse.rClickUp()
                Mouse.startLeftAC()
            }

            // no jumping while comboing: they are the one in the air from our knockback, and staying on the ground
            // keeps the low-ground reach edge (a player above you has to reach further down to hit you)

            if ((EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!) && distance in 3.5f..30f) || (distance in 28.0..33.0 && !EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!)) ||
                (distance in 16.0..28.0 && shotsFired < maxArrows && !Tactics.underAttack(distance))) {
                if (distance > 5 && !Mouse.isUsingProjectile() && shotsFired < maxArrows && Tactics.bowAllowed(distance)) {
                    clear = true
                    useBow(distance, fun () {
                        shotsFired++
                    })
                } else {
                    clear = false
                    if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                        movePriority[0] += 4
                    } else {
                        movePriority[1] += 4
                    }
                }
            } else {
                if (EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!)) {
                    if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                        movePriority[0] += 4
                    } else {
                        movePriority[1] += 4
                    }
                } else {
                    if (distance in 8f..15f) {
                        randomStrafe = true
                    } else {
                        randomStrafe = false
                        if (opponent() != null && opponent()!!.heldItem != null && (opponent()!!.heldItem.unlocalizedName.lowercase().contains("bow") || opponent()!!.heldItem.unlocalizedName.lowercase().contains("rod"))) {
                            randomStrafe = true
                            if (distance < 15 && !needJump) {
                                Movement.stopJumping()
                            }
                        } else {
                            if (distance < 8) {
                                val rotations = EntityUtils.getRotations(opponent()!!, mc.thePlayer, false)
                                if (rotations != null) {
                                    if (rotations[0] < 0) {
                                        movePriority[1] += 5
                                    } else {
                                        movePriority[0] += 5
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (Tactics.recentlyRodHit()) {
                clear = true // charge straight in after a rod hit instead of strafing
            }

            handle(clear, randomStrafe, movePriority)
        }
    }

}