package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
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
        if (player.fishEntity != null) {
            // a hook is still out, casting now would reel it in. one that was just thrown is left to fly, but an old
            // one (its flick away was skipped, it is stuck in the ground or on them) is dropped by switching off the
            // rod for a tick, otherwise every cast from here on returns here and the bot just stands holding the rod
            if (System.currentTimeMillis() - Adaptive.lastRodCast > 700) dropStaleHook()
            return
        }

        // the hook is always dropped with the hotbar switch trick (switch off the rod for a tick), never reeled in:
        // reeling costs durability, a switch costs nothing
        val fast = true
        // don't even pick the rod up until a throw would be allowed: since the last cast the sword has to have been in
        // hand for 150 ms (so the server has dropped that hook). selecting the rod early and then having the throw
        // refused is what made the hotbar flicker rod / sword / rod
        if (!readyToPickUpRod()) return
        if (player.hurtTime >= 8) return // never start a cast on the knockback tick (lag back)
        val seq = Adaptive.nextRodSeq()
        DebugLog.event("useRod #$seq")
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        Mouse.rodAiming = true

        TimeUtils.setTimeout(fun () {
            if (seq != Adaptive.rodSeq) return
            val alreadyRod = mc_.thePlayer?.heldItem?.unlocalizedName?.lowercase()?.contains("rod") == true
            if (!alreadyRod) Inventory.setInvItem("rod")
            // already holding the rod (fast mode keeps it in hand): no switch to wait for
            val switchWait = if (alreadyRod) RandomUtils.randomIntInRange(0, 4) else RandomUtils.randomIntInRange(10, 18)
            TimeUtils.setTimeout(fun () {
                // the aim is already swinging toward the target, cast as soon as it is close enough
                // the aim is usually already there (pre-aimed while rodding), so this rarely waits
                val aimWait = if (System.currentTimeMillis() < Tactics.fastCastUntil) 30L else 60L
                waitForRodAim(seq, System.currentTimeMillis() + aimWait) {
                    // the game ignores a use click for 200 ms after the last one
                    whenClickReady(seq) {
                        if (opponentInMelee()) {
                            abortRod()
                            return@whenClickReady
                        }
                        // a hook that is still out would be reeled in by this click (and cost durability), not cast
                        if (mc_.thePlayer?.fishEntity != null) {
                            flickRod(seq)
                            // the hook is gone as soon as the flick starts: throw again right away instead of waiting for the next tick
                            TimeUtils.setTimeout(fun () {
                                if (seq == Adaptive.rodSeq) {
                                    Adaptive.nextRodSeq(); Mouse.setUsingProjectile(false); Mouse.rodAiming = false
                                    if (StateManager.state == StateManager.States.PLAYING && Brain.rodding() &&
                                        !opponentInMelee() && mc_.thePlayer?.fishEntity == null) useRod()
                                }
                            }, 170) // after the sword has been held long enough for the server to drop the hook
                            return@whenClickReady
                        }
                        // durability guard: a cast is only sent if, since the last cast, the rod has been switched away
                        // and the other item held long enough (150 ms) for the server to have dropped the old hook.
                        // otherwise this click would reel that hook in and cost durability: drop it first, cast later
                        if (!castIsSafe()) {
                            DebugLog.event("cast held back: old hook may still be out on the server, switching off the rod first")
                            Adaptive.nextRodSeq(); Mouse.setUsingProjectile(false); Mouse.rodAiming = false
                            Inventory.setInvItem("sword")
                            return@whenClickReady
                        }
                        val r = RandomUtils.randomIntInRange(70, 90)
                        if ((mc_.thePlayer?.hurtTime ?: 0) >= 8) {
                            // knocked back this very moment: a click now is what got us lagged back. drop this cast
                            DebugLog.event("cast cancelled: knockback tick")
                            Adaptive.nextRodSeq(); Mouse.setUsingProjectile(false); Mouse.rodAiming = false
                            return@whenClickReady
                        }
                        if (mc_.thePlayer?.heldItem?.unlocalizedName?.lowercase()?.contains("rod") != true) {
                            // (a cast "sent" without the rod in hand used to lock the rod for the rest of the game)
                            DebugLog.event("cast cancelled: the rod isn't in hand")
                            Adaptive.nextRodSeq(); Mouse.setUsingProjectile(false); Mouse.rodAiming = false
                            return@whenClickReady
                        }
                        Adaptive.rodCastStarted()
                        run {
                            val me0 = mc_.thePlayer
                            val o0 = DuckDueller.bot?.opponent()
                            if (me0 != null && o0 != null) Tactics.noteCastGeometry(me0, o0)
                        }
                        LossReview.cast()
                        DebugLog.event("CAST #$seq sent aimErr=${"%.1f".format(Mouse.aimError())} flight=${"%.1f".format(Mouse.rodFlightTicks)} ${OpponentModel.runInfo()}")
                        Mouse.useItemOnce()

                        val castAt = System.currentTimeMillis()
                        val flightMs = if (Mouse.rodFlightTicks > 0.0) (Mouse.rodFlightTicks * 50.0).toInt() else 300
                        Adaptive.lastCastFlightMs = flightMs.toLong()
                        // engage rod: keep the rod in hand until the hook has had time to land (switching away kills it)
                        if (seq == Tactics.engageSeq) Tactics.engageCastUntil = maxOf(Tactics.engageCastUntil, castAt + Tactics.hookHoldMs())

                        // keep aiming until after the hook has actually been launched
                        TimeUtils.setTimeout(fun () {
                            if (seq == Adaptive.rodSeq) {
                                Mouse.setUsingProjectile(false)
                                Mouse.rodAiming = false
                            }
                        }, RandomUtils.randomIntInRange(60, 80))

                        // fast mode drops the hook by flicking to another hotbar slot and back (no reel click, no
                        // durability loss, and no extra 200 ms click delay), so it can go as soon as the hook is done
                        // the hook needs a few ticks to be thrown, and a use click is only sent on the next tick: don't drop it before
                        val earliest = castAt + 140
                        // the hook has to live on the server until it has landed: see Tactics.hookHoldMs
                        val deadline = maxOf(castAt + maxOf((r + 20).toLong(), Tactics.hookHoldMs()), earliest)

                        // wait for the hook to connect or miss, then pull back
                        switchAwayWhenDone(seq, earliest, deadline, doubleArrayOf(Double.MAX_VALUE, 0.0, 0.0, 0.0, 0.0)) { closest ->
                            // a miss with them close: don't stand there, back off and rod again from further out
                            // (the hurt flash can arrive a little after the hook is done, so give it a moment)
                            TimeUtils.setTimeout(fun () {
                                if (!Adaptive.hookConnected) {
                                    // a miss we actually saw (it landed or flew past them): correct the aim from it
                                    if (closest[4] > 0.5 && closest[0] < 50.0) Tactics.learnFromMiss(closest[1], closest[2], closest[3])
                                    Tactics.rodMissed()
                                    val o = DuckDueller.bot?.opponent()
                                    val me = mc_.thePlayer
                                    if (o != null && me != null && EntityUtils.getDistanceNoY(me, o) < 6.5f) Tactics.requestBackup(700)
                                }
                            }, 150)
                            if (fast) {
                                // flick away and back: the hook dies when the held item changes, so the next cast
                                // can go out right away. whoever is in charge switches back to the sword when the
                                // rod phase is over
                                flickRod(seq)
                            } else {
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
                    }
                }
            }, switchWait)
        }, RandomUtils.randomIntInRange(3, 10))
    }

    /**
     * Drop a hook that is out for no reason: switching the held item away makes the game remove it on the next tick.
     * The rod gate selects the rod again for the next cast.
     */
    private fun dropStaleHook() {
        val now = System.currentTimeMillis()
        if (now - Tactics.lastStaleDrop < 250) return
        Tactics.lastStaleDrop = now
        DebugLog.event("stale hook dropped")
        Adaptive.nextRodSeq()
        Mouse.setUsingProjectile(false)
        Mouse.rodAiming = false
        if (Mouse.rClickDown) Mouse.rClickUp()
        Inventory.setInvItem("sword")
    }

    /**
     * Safe to send a cast: no cast yet this game, or the rod was switched away after the last cast and the other item
     * stayed in hand for 150+ ms (at least two server ticks, so the server saw it and dropped the hook).
     */
    private fun readyToPickUpRod(): Boolean {
        if (Adaptive.lastRodCast == 0L) return true
        val now = System.currentTimeMillis()
        val left = Inventory.lastLeftRodAt
        if (left <= Adaptive.lastRodCast) {
            // the rod was never switched away after the last cast: do that first (no cast now)
            val held = mc_.thePlayer?.heldItem?.unlocalizedName?.lowercase() ?: ""
            if (held.contains("rod")) {
                Inventory.setInvItem("sword")
                return false
            }
            // not holding the rod anyway (the switch happened some other way): the hook can't be alive. repair the
            // record instead of refusing every cast for the rest of the game
            if (mc_.thePlayer?.fishEntity == null && now - Adaptive.lastRodCast >= 100) {
                Inventory.lastLeftRodAt = Adaptive.lastRodCast + 1
                return true
            }
            return false
        }
        val held = mc_.thePlayer?.heldItem?.unlocalizedName?.lowercase() ?: ""
        // already holding a freshly selected rod (after enough time on the sword): fine. otherwise wait on the sword
        // 100ms (two server ticks) on the sword is enough for the server to have dropped the old hook
        return if (held.contains("rod")) Inventory.lastSelectedRodAt - left >= 100 else now - left >= 100
    }

    private fun castIsSafe(): Boolean {
        val now = System.currentTimeMillis()
        if (Adaptive.lastRodCast == 0L) return true
        val left = Inventory.lastLeftRodAt
        if (left <= Adaptive.lastRodCast) return false
        val heldOff = (if (Inventory.lastSelectedRodAt > left) Inventory.lastSelectedRodAt else now) - left
        return heldOff >= 100
    }

    private fun flickRod(seq: Int) {
        // no "is the hook still there?" check: with high ping the client often hasn't even seen the hook arrive yet.
        // every cast gets its hotbar switch, always: off the rod and onto the sword, and the bot STAYS on the sword.
        // the rod only comes back out for the next cast itself (useRod selects it right before throwing), so between
        // casts there is never a rod in hand with a hook that might still be out, even if the opponent runs off
        DebugLog.event("switch to sword to drop hook")
        Inventory.setInvItem("sword")
    }

    private fun opponentInMelee(): Boolean {
        val opp = DuckDueller.bot?.opponent() ?: return false
        val me = mc_.thePlayer ?: return false
        val d = EntityUtils.getDistanceNoY(me, opp)
        // fight (don't cast) only when the rod gate has let go, they are comboing us, or they are right on top of us.
        // being in sword range alone is not a reason: the gate rods there on purpose
        // passive mode (low health) casts without the gate: there, being close is the point (a close rod hit), so only
        // being comboed stops a cast. checking the gate there aborted every cast and flickered rod/sword all match
        if (System.currentTimeMillis() < Tactics.deliberateCastUntil) return me.hurtTime >= 8
        // the plan has moved on to the sword (attack / defend), or we were just hit: no cast now
        return Brain.plan == Brain.Plan.ATTACK || Brain.plan == Brain.Plan.DEFEND || me.hurtTime >= 8
    }

    /**
     * Drop everything rod related and go back to swinging: a pending cast is cancelled, the aim flags are cleared
     * and the sword comes out.
     */
    private fun abortRod() {
        DebugLog.event("abortRod -> sword")
        Adaptive.nextRodSeq()
        Mouse.setUsingProjectile(false)
        Mouse.rodAiming = false
        if (Mouse.rClickDown) Mouse.rClickUp()
        Inventory.setInvItem("sword")
        Mouse.startLeftAC()
        Tactics.lockMelee(700)
    }

    private fun whenClickReady(seq: Int, then: () -> Unit) {
        if (seq != Adaptive.rodSeq) return
        if (System.currentTimeMillis() - Mouse.lastRClickAt >= 210) {
            then()
        } else {
            TimeUtils.setTimeout(fun () { whenClickReady(seq, then) }, 8)
        }
    }

    /**
     * The rod hit gate. The bot doesn't walk into melee before it has landed a rod hit: it holds a distance where
     * the rod connects, strafes with A and D, steps in or out with W and S only to stay in range, and rods.
     * Returns true while it is in control, the caller should skip its normal logic then.
     */
    /**
     * Carries out the plan [Brain] picked this tick. Returns false only for MELEE (no rod at all), where the bot's
     * plain sword code runs instead.
     */
    fun planTick(player: EntityPlayer, rawDistance: Float, combo: Int, opponentCombo: Int): Boolean {
        val opp = DuckDueller.bot?.opponent() ?: return false
        Tactics.beingComboed = opponentCombo >= 2
        val now = System.currentTimeMillis()
        val held = player.heldItem?.unlocalizedName?.lowercase() ?: ""
        val plan = Brain.decide(player, opp, rawDistance)
        if (plan == Brain.Plan.MELEE) return false

        Mouse.startTracking()
        Movement.startSprinting()
        // a hook stuck out for no reason (nothing cast for a while): drop it, never stand there holding the rod
        if (player.fishEntity != null && !Mouse.isUsingProjectile() && now - Adaptive.lastRodCast > 1500 && held.contains("rod")) dropStaleHook()

        when (plan) {
            Brain.Plan.ATTACK -> {
                Mouse.rodPreAim = false
                // a cast still being set up is dropped, a hook already flying is left to land (the switch waits for it)
                if (Mouse.rodAiming && now - Adaptive.lastRodCast > 300) abortRodQuiet()
                if (!held.contains("sword")) Inventory.setInvItem("sword")
                val standingTarget = Tactics.openingNow() && Tactics.openingWhy == "standing still"
                if (Tactics.hitAndBackActive(rawDistance) && !standingTarget) {
                    // hit and back: our hit landed, step out of their reach while they are in our knockback
                    Movement.stopForward()
                    Movement.startBackward()
                    Combat.startRandomStrafe(150, 350)
                } else if (rawDistance > Tactics.ourReach()) {
                    // charge: straight in, sprinting, timed jump for a crit on arrival
                    Movement.stopBackward()
                    Combat.stopRandomStrafe()
                    Movement.clearLeftRight()
                    Movement.startForward()
                    if (Tactics.critJumpNow(player, rawDistance)) Tactics.jumpNow(RandomUtils.randomIntInRange(90, 130).toLong())
                } else {
                    // in reach: keep the pressure on, but don't run through them (spacing for the next hit)
                    Movement.stopBackward()
                    if (rawDistance < 1.2f || (rawDistance < 2.7f && combo >= 1)) Movement.stopForward() else Movement.startForward()
                    Combat.startRandomStrafe(150, 350)
                }
                if (rawDistance <= maxOf(Tactics.SWING_RANGE, Tactics.ourReach() + 0.3f, Tactics.theirReach() + 0.3f)) Mouse.startLeftAC() else Mouse.stopLeftAC()
            }
            Brain.Plan.COMBO_BREAK, Brain.Plan.ROD_FIRST -> {
                Mouse.stopLeftAC()
                Mouse.rodPreAim = true
                // start the throw once; while it is being set up, let it finish (calling again would restart it)
                if (!Mouse.rodAiming && !Mouse.isUsingProjectile() && !Mouse.rClickDown && Mouse.aimError() < 25f) {
                    if (plan == Brain.Plan.COMBO_BREAK) DebugLog.event("COMBO BREAKER rod at ${"%.2f".format(rawDistance)}")
                    else DebugLog.event("ROD FIRST at ${"%.2f".format(rawDistance)}")
                    Tactics.markDeliberateCast()
                    Tactics.fastCastUntil = now + 400
                    useRod()
                } else if (Mouse.rodAiming) {
                    Tactics.markDeliberateCast() // keep the pre-click check from cancelling it
                }
                Movement.stopForward()
                Movement.stopJumping()
                // never walk backwards into their reach: S can't sprint, so every hit they land gets full knockback and
                // ours none. only a step back while they are still a block outside their reach and not chasing
                val roomToBack = rawDistance > Tactics.theirReach() + 1.0f && rawDistance < Tactics.theirReach() + 2.0f &&
                        !OpponentModel.outpacesBackpedal()
                if (roomToBack) Movement.startBackward() else Movement.stopBackward()
                Combat.startRandomStrafe(150, 350)
            }
            Brain.Plan.DEFEND -> {
                Tactics.passiveContactUntil = now + 120 // lets the block hit guard their swings
                Mouse.rodPreAim = false
                if (Mouse.rodAiming && now - Adaptive.lastRodCast > 300) abortRodQuiet()
                if (!held.contains("sword")) Inventory.setInvItem("sword")
                Movement.stopJumping()
                Movement.stopBackward()
                // never backpedal here: walking backwards can't sprint, so their hits land with full knockback and
                // ours with none (that is how weak players were beating it). instead: once they are in our reach, W and
                // sprint into the trade so our hit carries knockback; until then hold ground, strafing out of their aim
                val hitRecently = Tactics.underAttack(rawDistance) || now - Tactics.lastHitTaken < 600
                if (rawDistance <= Tactics.ourReach() + 0.3f) Movement.startForward() else Movement.stopForward()
                Combat.startRandomStrafe(150, 350)
                // swing wherever they can hit us from (their hits land from 4-5 blocks on this server: swinging only
                // inside our usual reach left it standing there not swinging while they hit it)
                val swingRange = maxOf(Tactics.SWING_RANGE, Tactics.theirReach() + 0.3f, if (hitRecently) Tactics.ourReach() + 0.6f else 0f)
                if (rawDistance <= swingRange) Mouse.startLeftAC() else Mouse.stopLeftAC()
            }
            Brain.Plan.ROD -> rodPlay(player, opp, rawDistance)
            Brain.Plan.MELEE -> return false
        }
        return true
    }

    /**
     * Passive rod play: keep rod distance (from their real reach), strafe, back away when they come closer, walk up
     * only from far away (or when pressing in on a rod opening), and throw the rod every time it's ready.
     */
    private fun rodPlay(player: EntityPlayer, opp: EntityPlayer, rawDistance: Float) {
        val now = System.currentTimeMillis()
        // between casts the sword is in hand: if they are in reach, it swings (it used to just stand there)
        val swordIn = player.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true
        if (swordIn && !Mouse.rodAiming && rawDistance <= maxOf(Tactics.SWING_RANGE, Tactics.theirReach() + 0.3f)) Mouse.startLeftAC()
        else Mouse.stopLeftAC()
        // the aim follows the hook's solution the whole time, so a cast never has to snap the camera
        Mouse.rodPreAim = rawDistance > Tactics.MELEE_EXIT
        Movement.stopJumping()

        Tactics.rodPressTick(opp, rawDistance)
        val pressing = Tactics.pressingForRod()
        val reach = Tactics.theirReach()
        // by default the rod is played with PRESSURE: walk them down (hard strafing) to just outside their reach and
        // rod from there, so the rod lands often and the advantage comes to us. sitting at rod range waiting doesn't
        // find anything. only on the back foot (just rodded / hit, a press that failed) or behind on health does it
        // hold the old distance and back away
        val holdBack = (Tactics.inDisadvantage() || Tactics.backingOffAfterPress() || Tactics.behindOnHp()) && !Tactics.cornered()
        val holdMin = if (holdBack) maxOf(6.5f, reach + 2.4f) else if (pressing) reach + 0.6f else reach + 0.8f
        val holdMax = if (holdBack) maxOf(8.5f, reach + 4.2f) else if (pressing) reach + 0.4f else reach + 1.6f
        if (rawDistance > (if (holdBack) holdMax + 1f else holdMax)) {
            Movement.stopBackward()
            Movement.startForward()
            Combat.startRandomStrafe(300, 800)
        } else if (rawDistance < holdMin && !OpponentModel.outpacesBackpedal() && rawDistance > Tactics.theirReach() + 0.5f) {
            // a step back only while they aren't running at us and aren't about to be in reach (backpedalling into a
            // sprinting player just hands them a full-knockback hit)
            Movement.stopForward()
            Movement.startBackward()
            Combat.startRandomStrafe(200, 500)
        } else {
            Movement.stopForward()
            Movement.stopBackward()
            Combat.startRandomStrafe(if (Tactics.inDisadvantage()) 150 else 200, if (Tactics.inDisadvantage()) 400 else 600)
        }

        // rod every time it's ready, anywhere a hook reaches
        // (the aim has to be roughly there already: a throw started 20-80 degrees off was skipped half a second later,
        // a wasted rod cycle. the pre-aim brings it round within a tick or two)
        if (rawDistance <= 15f && rawDistance >= 1.3f && Tactics.safeToCast(player, rawDistance) &&
            !Mouse.isUsingProjectile() && !Mouse.rClickDown && now - Adaptive.lastRodCast > 100 && Mouse.aimError() < 15f) {
            useRod()
        }
    }

    /** drop a cast that is being set up, without the sword lock and auto click abortRod adds */
    private fun abortRodQuiet() {
        Adaptive.nextRodSeq()
        Mouse.setUsingProjectile(false)
        Mouse.rodAiming = false
        if (Mouse.rClickDown) Mouse.rClickUp()
    }

    fun rodGateTick(player: EntityPlayer, rawDistance: Float, combo: Int, opponentCombo: Int): Boolean {
        // a sprinting opponent closes a block in the time a cast takes, so judge by where he will be in a moment
        val distance = OpponentModel.effectiveDistance(rawDistance)
        val hasRod = Inventory.countHotbar("rod") > 0
        // sword range is decided on where they really are: the old predicted distance called a sprinting opponent
        // "in melee" from about 6 blocks out, which stopped the rod and sent the bot in with W and no advantage
        Tactics.updateMelee(rawDistance)
        Tactics.engagementTick(rawDistance)
        Tactics.beingComboed = opponentCombo >= 2
        // they are on us: fight back for a moment. once the knockback has carried us out of reach and they are
        // chasing, the lock goes and the gate rods them straight away (the best moment to rod)
        // they are hitting us and we are still in reach: fight back. knocked out of reach: no lock, the rod answers
        if (Tactics.underAttack(distance) && rawDistance < Tactics.theirReach()) Tactics.lockMelee(1000)
        if (distance >= 5.0f) Tactics.meleeLockUntil = 0L

        // hit and back: we just landed our hit, step back out of their reach while they are knocked away, sword still
        // out (if they come straight back in reach it swings), then the rod takes over again from range
        if (Tactics.inSwordExchange() && (Tactics.hitAndBackActive(rawDistance) || Tactics.disengageActive(distance, combo, opponentCombo, hasRod) ||
                    Tactics.backupActive(distance, combo, hasRod))) {
            // we wanted space, but they are in reach with our sword out: backing up now just hands them the trade.
            // fight it out forward (sprint hits push them out; then the back-off carries on from out of reach)
            Mouse.rodPreAim = false
            Mouse.startTracking()
            Movement.stopBackward()
            Movement.startForward()
            Movement.startSprinting()
            Mouse.startLeftAC()
            Combat.startRandomStrafe(150, 350)
            return true
        }
        if (Tactics.hitAndBackActive(rawDistance)) {
            Mouse.rodPreAim = false
            Mouse.startTracking()
            Movement.stopForward()
            Movement.startBackward()
            Movement.stopJumping()
            Combat.startRandomStrafe(150, 350)
            if (rawDistance <= Tactics.SWING_RANGE) Mouse.startLeftAC() else Mouse.stopLeftAC()
            return true
        }
        if (Tactics.consumeHitAndBackEnded()) Movement.stopBackward()

        // combo breaker: they just hit us and chase, we are a step outside their reach -> rod right now, before the
        // sword-first check would pull the sword and walk us into their next hit
        if (Tactics.comboBreakerNow(player, rawDistance)) {
            DebugLog.event("COMBO BREAKER rod at ${"%.2f".format(rawDistance)}")
            Tactics.markDeliberateCast()
            Tactics.fastCastUntil = System.currentTimeMillis() + 400
            useRod()
            if (Mouse.rodAiming) {
                Tactics.engageSeq = Adaptive.rodSeq
                Tactics.engageCastUntil = System.currentTimeMillis() + 350 // hold the rod for the throw, extended over its flight
                Mouse.rodPreAim = true
                Mouse.startTracking()
                Movement.stopForward()
                Combat.startRandomStrafe(150, 350)
                return true
            }
        }

        // the first decision every tick: they are about to be in reach and no hook lands first -> sword out right now,
        // whatever the rod was doing. the gate then sees the melee lock and hands over to the sword fight
        // they are about to be in reach and we have no rod hit yet: the rod goes out now, from close (rod first), and
        // the sword after. only when the rod can't go out (cooling down, hook out, just hit) does the sword come first
        if (Tactics.swordNeededNow(player, rawDistance) && Tactics.closeRodReady(player, rawDistance)) {
            DebugLog.event("ROD FIRST as they come in at ${"%.2f".format(rawDistance)}")
            Tactics.markDeliberateCast()
            Tactics.fastCastUntil = System.currentTimeMillis() + 400
            useRod()
            if (Mouse.rodAiming) {
                Mouse.rodPreAim = true
                Mouse.startTracking()
                Mouse.stopLeftAC()
                Movement.stopForward()
                Combat.startRandomStrafe(150, 350)
                return true
            }
        }
        if (Tactics.swordNeededNow(player, rawDistance)) {
            val h = player.heldItem?.unlocalizedName?.lowercase() ?: ""
            if (Mouse.rodAiming || Mouse.isUsingProjectile() || Mouse.rClickDown || !h.contains("sword") || System.currentTimeMillis() < Tactics.engageCastUntil) {
                DebugLog.event("SWORD NOW at ${"%.2f".format(rawDistance)} (closing ${"%.2f".format(OpponentModel.closingRate())})")
                Tactics.engageCastUntil = 0L
                Mouse.rodPreAim = false
                abortRod()
            }
            Tactics.lockMelee(400)
            Mouse.startLeftAC()
        } else if (engageRodTick(player, rawDistance, combo, opponentCombo, hasRod)) return true

        // they jumped in and are about to land on us: no surprise. stay on the ground (from below our reach is full and
        // theirs isn't), sword out and swinging as they drop into reach, so our hit lands first
        if (OpponentModel.jumpingIn() && rawDistance <= 3.9f && System.currentTimeMillis() >= Tactics.engageCastUntil) {
            val h = player.heldItem?.unlocalizedName?.lowercase() ?: ""
            if (Mouse.rodAiming || Mouse.isUsingProjectile() || !h.contains("sword")) abortRod() else Tactics.lockMelee(500)
            DebugLog.event("they jump in at ${"%.2f".format(rawDistance)}: sword up")
            Mouse.rodPreAim = false
            Mouse.startTracking()
            Movement.stopJumping()
            Movement.startSprinting()
            Mouse.startLeftAC()
            return true
        }

        // watchdog: the rod in hand, a hook out and nothing has been cast for a while (the hook is stuck somewhere):
        // drop it so the bot doesn't just stand there holding the rod
        if (player.fishEntity != null && !Mouse.isUsingProjectile() && System.currentTimeMillis() - Adaptive.lastRodCast > 1500) {
            val h = player.heldItem?.unlocalizedName?.lowercase() ?: ""
            if (h.contains("rod")) dropStaleHook()
        }

        // after a sword burst: back off to get spacing back, then the gate takes over and rods again
        if (Tactics.disengageActive(distance, combo, opponentCombo, hasRod)) {
            Mouse.startTracking()
            // backing off never means stopping the swing while they are still in reach
            if (distance <= Tactics.SWING_RANGE && player.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true) Mouse.startLeftAC() else Mouse.stopLeftAC()
            Movement.stopForward()
            Movement.startBackward()
            Combat.startRandomStrafe(300, 700)
            return true
        }
        if (Tactics.consumeDisengageEnded()) {
            Movement.stopBackward()
        }

        // no advantage and they are close: step back and strafe for rod range instead of pushing in with W
        if (Tactics.backupActive(distance, combo, hasRod)) {
            Mouse.startTracking()
            Movement.stopForward()
            Movement.startBackward()
            Combat.startRandomStrafe(250, 600)
            if (player.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true) Mouse.startLeftAC()
            return true
        }
        if (Tactics.consumeBackupEnded()) {
            Movement.stopBackward()
        }

        val gateOn = Tactics.gateActive(distance, combo, opponentCombo, hasRod)
        // while rodding, the aim follows the hook's solution all the time, so a cast never snaps the camera
        Mouse.rodPreAim = gateOn && hasRod && rawDistance > Tactics.MELEE_EXIT
        if (!gateOn) {
            if (Tactics.consumeGateReleased()) {
                Combat.stopRandomStrafe()
                Movement.clearLeftRight()
                Movement.stopBackward()
            }
            // they are in sword range: nothing rod related may hold the bot back, swing right now
            if (Tactics.inMelee || Tactics.underAttack(distance)) {
                val h = player.heldItem?.unlocalizedName?.lowercase() ?: ""
                if (Mouse.isUsingProjectile() || Mouse.rodAiming || h.contains("rod")) abortRod()
                // being hit: change direction often so their aim has to keep correcting
                if (Tactics.underAttack(distance)) Combat.startRandomStrafe(150, 380)
                else if (h.contains("sword")) Mouse.startLeftAC()
                return false
            }
            // fast rod mode keeps the rod in hand, so go back to the sword once the rod phase is over
            val held = player.heldItem
            if (held != null && held.unlocalizedName.lowercase().contains("rod") && !Mouse.isUsingProjectile() &&
                !Mouse.rClickDown && System.currentTimeMillis() - Adaptive.lastRodCast > 120) {
                Inventory.setInvItem("sword")
                Mouse.startLeftAC()
            }
            return false
        }

        Mouse.startTracking()
        Movement.startSprinting()
        // sword out and they are (nearly) in reach: swing
        if (distance > Tactics.SWING_RANGE) {
            Mouse.stopLeftAC()
        } else if (player.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true) {
            Mouse.startLeftAC()
        }

        val range = Adaptive.rodRange()
        // the distance the bot wants while rodding: just outside sword reach. close, because a rod hit only knocks them
        // back a little and the sword has to be able to follow it up right away
        val keepAway = 4.6f + OpponentModel.rangeBonus().coerceAtMost(0.6f)
        // how eagerly it closes in: pressing W until it is at range, or stopping a bit earlier
        val closeIn = (if (Adaptive.rodPressure()) range else range + 0.5f) + OpponentModel.rangeBonus() + OpponentModel.closeInDelta()
        val chased = OpponentModel.outpacesBackpedal()

        // they are running in at us and nothing has stopped them: rod back if a cast can still land first, otherwise
        // meet them sprinting with the sword. never stand still (or back up) while they sprint in
        if (Tactics.opponentComing() && rawDistance < 5.8f && rawDistance > Tactics.MELEE_ENTER && !Tactics.inMelee) {
            if (Tactics.rodOrMeet(player, rawDistance) == Tactics.MEET && Tactics.closeRodReady(player, rawDistance)) {
                DebugLog.event("ROD FIRST instead of meeting at ${"%.2f".format(rawDistance)}")
                Tactics.markDeliberateCast()
                Tactics.fastCastUntil = System.currentTimeMillis() + 400
                useRod()
                if (Mouse.rodAiming) {
                    Mouse.rodPreAim = true
                    Mouse.startTracking()
                    Movement.stopForward()
                    Combat.startRandomStrafe(150, 350)
                    return true
                }
            }
            if (Tactics.rodOrMeet(player, rawDistance) == Tactics.MEET) {
                LossReview.meet()
                DebugLog.event("MEET at ${"%.2f".format(rawDistance)}: ${Tactics.meetWhy}")
                val h = player.heldItem?.unlocalizedName?.lowercase() ?: ""
                if (Mouse.isUsingProjectile() || Mouse.rodAiming || h.contains("rod")) abortRod() else Tactics.lockMelee(700)
                Mouse.rodPreAim = false
                Mouse.startTracking()
                Movement.stopBackward()
                Movement.startSprinting()
                // stand and hit-select only when they aren't already comboing us: under a combo standing still just takes
                // the next hit, so then meet them sprinting (our hit back lands with knockback)
                if (!Tactics.rodAdvantageLive(rawDistance) && opponentCombo < 2 && !Tactics.underAttack(rawDistance)) {
                    // on the back foot (in the air, sprint gone): running in loses the first hit anyway. stay put,
                    // strafe away from their aim and swing the moment they step into reach (hit select)
                    Movement.stopForward()
                    Combat.startRandomStrafe(150, 350)
                } else if (Tactics.rodAdvantageLive(rawDistance)) {
                    Combat.stopRandomStrafe()
                    Movement.startForward()
                } else {
                    // no advantage: never run into them, strafe off their line and swing as they arrive
                    Movement.stopForward()
                    Combat.startRandomStrafe(150, 350)
                }
                if (rawDistance <= Tactics.SWING_RANGE) Mouse.startLeftAC()
                return true
            }
        }
        // passive spacing: hold 5.5-8.5 blocks and let the rod do the work. walk in only from far away, back off when
        // they are inside 5.5 and not chasing (S is slower than their sprint, so never against a chaser), otherwise
        // stand and strafe against their aim. no W into rod range: our own steps are what used to start fights
        // confident in the rod (it's landing back to back): press in with W while rodding to make our own advantage,
        // holding just outside their reach instead of 5.5-8.5 away. never on the back foot
        Tactics.rodPressTick(DuckDueller.bot?.opponent() ?: return true, rawDistance)
        val pressing = Tactics.pressingForRod()
        // pressing in holds just outside their REAL reach (~4 blocks on a laggy server, not 3)
        // the passive distance is measured from their REAL reach: on this server they hit from 5-7 blocks as we see it,
        // so a fixed 5.5-8.5 had the bot rodding from inside their reach and taking hits for every cast
        val reach = Tactics.theirReach()
        val holdMin = if (Tactics.inDisadvantage() || Tactics.backingOffAfterPress()) maxOf(6.5f, reach + 2.4f)
            else if (pressing) reach + 0.6f else maxOf(5.5f, reach + 1.8f) + (if (Tactics.behindOnHp()) 1.0f else 0f)
        val holdMax = if (pressing) reach + 0.4f else maxOf(8.5f, reach + 4.2f)
        if (rawDistance > holdMax + 1f) {
            Movement.stopBackward()
            Movement.startForward()
            Combat.startRandomStrafe(300, 800)
        } else if (rawDistance < holdMin) { // back away even from a chaser: passive until the rod lands
            Movement.stopForward()
            Movement.startBackward()
            Combat.startRandomStrafe(200, 500)
        } else {
            Movement.stopForward()
            Movement.stopBackward()
            Combat.startRandomStrafe(if (Tactics.inDisadvantage()) 150 else 200, if (Tactics.inDisadvantage()) 400 else 600)
        }

        Movement.stopJumping() // no hopping while rodding: stay on the ground, strafing

        // rod all the way in: start casting from far away while walking up (hits from afar still push them back
        // and cost them their approach), but the gate only lets go after a hit from close range
        val now = System.currentTimeMillis()
        // the rod goes out at any range a hook can reach (about 15 blocks), every time it's ready: rod first, always
        // think ahead: a cast that would leave us holding the rod in their face if it misses waits (the spacing above
        // backs off first when they aren't chasing; when they are, rod-or-meet and the sword-first check take over)
        if (distance <= maxOf(closeIn + 0.5f, Adaptive.farCast(), 15f) && !Tactics.inMelee && Tactics.safeToCast(player, rawDistance) && now - Adaptive.lastRodCast > 100 && !Mouse.isUsingProjectile() && !Mouse.rClickDown) {
            useRod()
        }
        return true
    }

    /**
     * Rod before every engagement. In 1.8.9 a hook hit is a 0 damage hit: it still knocks them back and kills
     * their sprint, so whoever lands the rod as the other one runs in gets to swing first. And for about half a
     * second after it, a sword hit still does its full damage. So every time the opponent comes back in from range,
     * the rod goes out just before they reach sword range, timed by how fast the gap is closing. Once per approach:
     * it re-arms when they are out at range again. Returns true while it is in control.
     */
    private fun engageRodTick(player: EntityPlayer, rawDistance: Float, combo: Int, opponentCombo: Int, hasRod: Boolean): Boolean {
        val now = System.currentTimeMillis()
        // re-armed whenever they are back out of the fight for a moment, not only from far away: in Classic the
        // exchanges rarely go further than 6-7 blocks apart
        // re-armed shortly after each engage cast, wherever they are: every new approach gets its rod
        if (now - Tactics.lastEngageAt > 900) Tactics.engageArmed = true

        if (now < Tactics.engageCastUntil && player.fishEntity == null && now - Adaptive.lastRodCast > 150 &&
            Adaptive.lastRodCast > Tactics.lastEngageAt) {
            Tactics.engageCastUntil = 0L // the cast went out and the hook is already gone: nothing to hold for
        }
        if (now < Tactics.engageCastUntil) {
            // a hit on us from point blank: forget the hook, fight
            if (Tactics.underAttack(rawDistance) && rawDistance < 3.0f) {
                Tactics.engageCastUntil = 0L
                return false
            }
            // the cast is going out / the hook is flying: hold the rod, strafe, don't run into them
            Mouse.rodPreAim = true
            Mouse.startTracking()
            Mouse.stopLeftAC()
            Movement.stopForward()
            Movement.stopBackward()
            Combat.startRandomStrafe(200, 450)
            return true
        }

        if (!hasRod || !Tactics.engageArmed || Tactics.inCombo(combo)) return false
        // being comboed only stops it while they are still in reach: once their knockback has put us out of reach and
        // they chase, this is exactly the rod that breaks the combo
        if (Mouse.isUsingPotion() || (Tactics.underAttack(rawDistance) && rawDistance < Tactics.theirReach())) return false
        if (!Tactics.opponentComing()) return false
        val closing = OpponentModel.closingRate()
        val trigger = Tactics.engageRodTrigger(closing)
        if (rawDistance > trigger || rawDistance < Tactics.MIN_CAST_RANGE + 0.8f) return false

        // this is the cast that matters. a bow being drawn is let go of, and an older hook from a long cast is
        // dropped (switching off the rod for a tick), so the engage cast can go out right after
        if (Mouse.rClickDown && !Mouse.rodAiming) Mouse.rClickUp()
        if (Mouse.isUsingProjectile() && !Mouse.rodAiming) Mouse.setUsingProjectile(false)
        if (player.fishEntity != null) {
            if (now - Adaptive.lastRodCast > 150) dropStaleHook()
            return false // armed stays on, the cast goes out on the next tick
        }
        if (Mouse.rodAiming || now - Mouse.lastRClickAt < 200) return false

        run {
            Tactics.engageArmed = false
            Tactics.lastEngageAt = now
            LossReview.engageCast()
            DebugLog.event("ENGAGE rod at ${"%.2f".format(rawDistance)} closing=${"%.2f".format(closing)} trigger=${"%.2f".format(trigger)}")
            useRod()
            Tactics.engageSeq = Adaptive.rodSeq
            Tactics.engageCastUntil = now + 400 // extended over the hook's flight once the click goes out
            Mouse.startTracking()
            Movement.stopForward()
            Movement.stopBackward()
            return true
        }

        return false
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
        val now = System.currentTimeMillis()
        val err = Mouse.aimError()
        // against a strafer: if most of the ways he could move right now dodge this throw, hold it a moment (up to
        // 150ms past the plan) for a better one: right after he turns his next few ticks are easy to call
        val odds = OpponentModel.strafeHitOdds
        // (no more waiting for a "better moment" against strafers: it slowed the rod down too much)
        if (err < aimTolerance()) {
            cast()
        } else if (now >= deadline) {
            // the aim hasn't arrived. close enough: throw. far off (about 1 in 7 throws went out 6+ degrees off): give it
            // a little longer, and if it still isn't there, don't waste the throw
            if (err < aimTolerance() * 2f) cast()
            else if (now < deadline + 150) TimeUtils.setTimeout(fun () { waitForRodAim(seq, deadline, cast) }, 8)
            else {
                DebugLog.event("throw skipped: aim ${"%.1f".format(err)} deg off")
                Adaptive.nextRodSeq(); Mouse.setUsingProjectile(false); Mouse.rodAiming = false
            }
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
    private fun switchAwayWhenDone(seq: Int, earliest: Long, deadline: Long, closest: DoubleArray, done: (DoubleArray) -> Unit) {
        if (seq != Adaptive.rodSeq) return
        val now = System.currentTimeMillis()
        val hook = mc_.thePlayer?.fishEntity
        val hit = Adaptive.hookConnected || (hook != null && hook.caughtEntity != null)

        var missed = false
        val opp = DuckDueller.bot?.opponent()
        // where the hook is relative to their body centre, kept for the closest point (that is the miss)
        if (hook != null && !hit && opp != null) {
            val d = hook.getDistanceToEntity(opp).toDouble()
            if (d < closest[0]) {
                closest[0] = d
                closest[1] = hook.posX - opp.posX
                closest[2] = hook.posY - (opp.posY + opp.height * 0.5)
                closest[3] = hook.posZ - opp.posZ
            }
        }
        if (hook != null && !hit && now >= earliest) {
            if (hook.isCollided) {
                missed = true // landed on the ground or in a wall
            } else if (opp != null && hook.getDistanceToEntity(opp).toDouble() > closest[0] + 0.8) {
                missed = true // flew past them
            }
        }
        if (missed) closest[4] = 1.0

        if ((hit && now >= earliest) || missed || now >= deadline) {
            done(closest)
        } else {
            TimeUtils.setTimeout(fun () {
                switchAwayWhenDone(seq, earliest, deadline, closest, done)
            }, 10)
        }
    }

}
