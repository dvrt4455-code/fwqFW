package best.spaghetcodes.duckdueller.bot.bots

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.features.Retreat
import best.spaghetcodes.duckdueller.bot.BotBase
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.bot.features.*
import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.*
import net.minecraft.init.Blocks
import net.minecraft.util.Vec3
import java.util.Random
import kotlin.math.floor

class OP : BotBase("/play duels_op_duel"), Bow, Rod, Retreat, MovePriority, Potion, Gap {

    override fun getName(): String {
        return "OP"
    }

    init {
        setStatKeys(
            mapOf(
                "wins" to "player.stats.Duels.op_duel_wins",
                "losses" to "player.stats.Duels.op_duel_losses",
                "ws" to "player.stats.Duels.current_op_winstreak",
            )
        )
    }

    var shotsFired = 0
    var maxArrows = 20

    var speedDamage = 16386
    var regenDamage = 16385

    var speedPotsLeft = 2
    var regenPotsLeft = 2
    var gapsLeft = 6

    var lastSpeedUse = 0L
    var lastRegenUse = 0L
    override var lastPotion = 0L
    override var lastGap = 0L

    var tapping = false

    override fun onGameStart() {
        Movement.startSprinting()
        Movement.startForward()
    }

    override fun onGameEnd() {
        shotsFired = 0

        speedPotsLeft = 2
        regenPotsLeft = 2
        gapsLeft = 6

        lastSpeedUse = 0L
        lastRegenUse = 0L
        lastPotion = 0L
        lastGap = 0L

        Mouse.stopLeftAC()
        val i = TimeUtils.setInterval(Mouse::stopLeftAC, 100, 100)
        TimeUtils.setTimeout(fun () {
            i?.cancel()
            Mouse.stopTracking()
            Movement.clearAll()
            Combat.stopRandomStrafe()
        }, RandomUtils.randomIntInRange(200, 400))
    }

    override fun onAttack() {
        val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())
        if (Tactics.isRodHit(distance)) {
            // a rod hit isn't a combo hit, and there's no waiting: charge in while they are knocked back
            combo--
            Tactics.rodHit(EntityUtils.getDistanceNoY(mc.thePlayer, opponent())) // where it landed decides if it's worth going in
            tapping = false
            Movement.startForward()
            return
        }
        Tactics.swordHit()
        if (mc.thePlayer != null && mc.thePlayer.heldItem != null) {
            val n = mc.thePlayer.heldItem.unlocalizedName.lowercase()
            if (n.contains("sword")) {
                if (distance < 2) {
                    if (DuckDueller.config?.blockHit != true) Mouse.rClick(RandomUtils.randomIntInRange(60, 90)) // otherwise just blockhit
                }
                // no sprint resets (W-taps) after hits: removed on purpose
            }
        }
    }

    override fun onTick() {
        if (opponent() != null && mc.theWorld != null && mc.thePlayer != null) {
            if (!mc.thePlayer.isSprinting) {
                Movement.startSprinting()
            }

            val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())

            var hasSpeed = false
            for (effect in mc.thePlayer.activePotionEffects) {
                if (effect.effectName.lowercase().contains("speed")) {
                    hasSpeed = true
                }
            }

            if (distance < (DuckDueller.config?.maxDistanceLook ?: 150)) {
                Mouse.startTracking()
            } else {
                Mouse.stopTracking()
            }

            // dodge arrows while the opponent has a bow drawn
            if (Tactics.dodgeTick(opponent()!!, distance)) {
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

            // after a rod hit, or when they have left themselves open: charge in, hop for speed, swing in reach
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

            // jumping kept to a minimum (obstacles, fire, the timed crit jump on a real opening)
            if (!Mouse.isRunningAway()) Movement.stopJumping()

            val movePriority = arrayListOf(0, 0)
            var clear = false
            var randomStrafe = false

            if (distance < 0.7 || (distance < 1.4 && combo >= 1)) {
                Movement.stopForward()
            } else {
                if (!tapping) {
                    Movement.startForward()
                }
            }

            if (distance < 1.5 && mc.thePlayer.heldItem != null && !mc.thePlayer.heldItem.unlocalizedName.lowercase().contains("sword") && !Mouse.isUsingPotion()) {
                Inventory.setInvItem("sword")
                Mouse.rClickUp()
                Mouse.startLeftAC()
            }

            if (!hasSpeed && speedPotsLeft > 0 && System.currentTimeMillis() - lastSpeedUse > 15000 && System.currentTimeMillis() - lastPotion > 3500) {
                useSplashPotion(speedDamage, distance < 3.5, EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!))
                speedPotsLeft--
                lastSpeedUse = System.currentTimeMillis()
            }

            if (WorldUtils.blockInFront(mc.thePlayer, 3f, 1.5f) != Blocks.air) {
                // wall
                Mouse.setRunningAway(false)
            }

            if (((distance > 3 && mc.thePlayer.health < 12) || mc.thePlayer.health < 9) && combo < 2 && mc.thePlayer.health <= opponent()!!.health) {
                // time to pot up
                if (!Mouse.isUsingProjectile() && !Mouse.isRunningAway() && !Mouse.isUsingPotion() && System.currentTimeMillis() - lastPotion > 3500) {
                    if (regenPotsLeft > 0 && System.currentTimeMillis() - lastRegenUse > 3500) {
                        useSplashPotion(regenDamage, distance < 2, EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!))
                        regenPotsLeft--
                        lastRegenUse = System.currentTimeMillis()
                    } else {
                        if (regenPotsLeft == 0 && System.currentTimeMillis() - lastRegenUse > 4000) {
                            if (gapsLeft > 0 && System.currentTimeMillis() - lastGap > 4000) {
                                useGap(distance, distance < 2, EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!))
                                gapsLeft--
                            }
                        }
                    }
                }
            }

            if (!Mouse.isUsingProjectile() && !Mouse.isRunningAway() && !Mouse.isUsingPotion() && !Mouse.rClickDown && System.currentTimeMillis() - lastGap > 2500) {
                if ((EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!) && distance in 3.5f..30f) || (distance in 28.0..33.0 && !EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!))) {
                    if (distance > 10 && shotsFired < maxArrows && System.currentTimeMillis() - lastPotion > 5000 && Tactics.bowAllowed(distance)) {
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
                    if (opponent()!!.isInvisibleToPlayer(mc.thePlayer)) {
                        clear = false
                        if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                            movePriority[0] += 4
                        } else {
                            movePriority[1] += 4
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
                                    if (distance < 15) {
                                        Movement.stopJumping()
                                    }
                                } else {
                                    if (distance < 8) {
                                        val swap = floor(combo.toDouble() / RandomUtils.randomIntInRange(3, 6).toDouble())
                                        /*if (EntityUtils.entityMovingLeft(mc.thePlayer, opponent()!!)) {
                                            if (swap % 2 == 0.0) {
                                                movePriority[1] += 1
                                            } else {
                                                movePriority[0] += 1
                                            }
                                        } else {
                                            if (swap % 2 == 0.0) {
                                                movePriority[0] += 1
                                            } else {
                                                movePriority[1] += 1
                                            }
                                        }*/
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
                }
            }

            if (WorldUtils.blockInPath(mc.thePlayer, RandomUtils.randomIntInRange(3, 7), 1f) == Blocks.fire) {
                Movement.singleJump(RandomUtils.randomIntInRange(200, 400))
            }

            if (Tactics.recentlyRodHit()) {
                clear = true // charge straight in after a rod hit instead of strafing
            }

            handle(clear, randomStrafe, movePriority)
        }
    }
}