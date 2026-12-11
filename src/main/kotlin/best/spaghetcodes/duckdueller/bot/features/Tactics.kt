package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Inventory
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.bot.player.Movement
import best.spaghetcodes.duckdueller.utils.EntityUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import best.spaghetcodes.duckdueller.utils.TimeUtils
import best.spaghetcodes.duckdueller.utils.WorldUtils
import net.minecraft.util.MathHelper
import net.minecraft.entity.player.EntityPlayer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Shared PvP state and helpers: the "rod hit before melee" gate, the passive low health cycle and automatic
 * jumping over blocks.
 */
object Tactics {

    // while this is in the future Movement.stopJumping() is ignored, so a step jump can't be cancelled by the bot's own logic
    @Volatile var forceJumpUntil = 0L
    // while this is in the future Movement.stopForward() is ignored (the W of a jump reset)
    @Volatile var forceForwardUntil = 0L

    // when the last rod hit / sword hit landed. a "close" rod hit is one that landed from rod range, the gate only
    // counts those: a hit from across the arena doesn't set up a combo
    @Volatile var lastRodHit = 0L
    @Volatile var lastCloseRodHit = 0L
    @Volatile var lastSwordHit = 0L
    // a rod hit is only an advantage if we can reach them while it lasts. it knocks them back about 1.5 blocks and
    // stuns them for about 10 ticks; sprinting we close about 0.3 blocks a tick, so from much past 4.8 they have
    // recovered before we are in reach
    private const val CLOSE_HIT_DISTANCE = 4.8f
    private const val ROD_EDGE_MS = 1200L

    /**
     * Is the last close rod hit still an advantage? Only while we can still get into sword reach before it runs out:
     * the time we need to close the gap (sprinting, ~0.3 blocks a tick) has to fit in what is left of the window.
     */
    fun rodAdvantageLive(distance: Float): Boolean {
        if (lastCloseRodHit <= 0L) return false
        val left = ROD_EDGE_MS - (System.currentTimeMillis() - lastCloseRodHit)
        if (left <= 0L) return false
        // time to get from here into our real reach (as we see it on this server), at sprint speed
        val needMs = ((distance - ourReach()).coerceAtLeast(0f) / 0.28f) * 50f
        return needMs <= left
    }

    // inside this distance a sword hit is possible, no need to rod first
    // measured on the predicted distance a few ticks ahead, so a sprinting opponent counts as in range before he is
    const val SWORD_RANGE = 4.0f

    // closer than this a cast makes no sense
    const val MIN_CAST_RANGE = 1.8f

    // with the sword out the bot keeps swinging up to this far, even a bit out of reach (the swing costs nothing and
    // the hit lands as soon as they step in)
    const val SWING_RANGE = 4.3f

    // set every tick by the rod gate: the opponent is landing hits on us
    @Volatile var beingComboed = false

    // while this is in the future the rod gate stays off, so a fight-back can't flip-flop between rod and sword
    @Volatile var meleeLockUntil = 0L
    fun lockMelee(ms: Long) {
        DebugLog.event("melee lock ${ms}ms")
        meleeLockUntil = maxOf(meleeLockUntil, System.currentTimeMillis() + ms)
    }

    // ---------- rod on every engagement ----------

    // armed once the opponent has been out of fighting range, used up by the cast as they come back in
    @Volatile var engageArmed = true
    // while this is in the future an engage cast is being thrown or is in flight, nothing may switch off the rod
    @Volatile var engageCastUntil = 0L
    @Volatile var engageSeq = -1

    /**
     * The first check every tick: will they be in sword reach within the next ~3 ticks, and will no hook of ours land
     * on them before that? Then the sword has to be out NOW. Waiting until they are inside 3.2 blocks means they swing
     * first. A hook already flying that lands before they arrive is left alone (that's the rod advantage).
     */
    fun swordNeededNow(me: EntityPlayer, rawDistance: Float): Boolean {
        val now = System.currentTimeMillis()
        // their speed toward us only: the bot holding still while they come is the whole idea, and our own steps
        // must never be what makes it think a fight has started
        val closing = OpponentModel.approachSpeed().coerceAtLeast(0.0)
        val soon = rawDistance - closing * (3.0 + pingTicks() * 0.5) <= theirReach() || rawDistance <= theirReach()
        if (!soon) return false
        val hook = me.fishEntity
        if (hook != null && !Adaptive.hookConnected) {
            val flight = if (Mouse.rodFlightTicks > 0.0) Mouse.rodFlightTicks else 3.0
            val landsAt = Adaptive.lastRodCast + 50L + (flight * 50.0).toLong()
            val ticksToContact = if (closing > 0.02) ((rawDistance - contactDistance()) / closing - pingTicks() * 0.5).coerceAtLeast(0.0) else 99.0
            // keep the hook only if it lands with time to spare: if it misses we still need about a tick and a half
            // to drop the rod and get the sword out before they are in reach
            // and only bet on it if our rod has actually been landing this fight, unless there is plenty of time
            val trusted = Adaptive.rodHitChance() >= 0.35 || ticksToContact > 8.0
            if (trusted && landsAt > now && (landsAt - now) + MISS_RECOVERY_MS < ticksToContact * 50.0) return false
        }
        return true
    }
    @Volatile var lastStaleDrop = 0L

    /**
     * How far away the engage rod goes out. A cast takes about 2 ticks to leave (switch, aim, click on the next tick)
     * and the hook (1.5 blocks/tick, slowing) about 3-4 more to arrive. It should land when they are just outside
     * sword reach (3 blocks), so the faster we are closing in on each other, the earlier it has to go.
     */
    fun engageRodTrigger(closingIn: Double): Float {
        // a sprint jump in closes faster than the smoothed rate shows yet: count it from the start of the jump
        val closing = if (OpponentModel.jumpingIn()) maxOf(closingIn, OpponentModel.approachSpeed()) + 0.08 else closingIn
        // the hook has to land before they reach sword range (about 3.1 blocks). it takes ~3 ticks to go out (click
        // delay, aim, the next tick) and then flies at about 1.3 blocks a tick. while that happens the gap shrinks by
        // `closing` a tick. solving  d - 3.1 >= closing * (3 + d / 1.3)  for d, plus a little margin
        val c = closing.coerceIn(0.0, 0.9)
        // the landing point is pushed out by the time a miss needs to be answered (sword out, ~1.5 ticks of their run)
        val landAt = contactDistance() + c * (MISS_RECOVERY_MS / 50.0 + pingTicks() * 0.5)
        val d = (landAt + 3.0 * c) / (1.0 - c / 1.3) + 0.3 + LossReview.engageAdd // learned from losses
        // never later than a couple of blocks outside their real reach: on a laggy server that reach is 5-7 blocks
        // as we see it, and a cap of 9 made the engage rod go out when they were already hitting us
        val floor = theirReach() + 2.0f
        return maxOf(d.toFloat(), floor).coerceIn(4.2f, 12.0f)
    }

    @Volatile var lastEngageAt = 0L

    /**
     * Our round trip time in ticks (from the server's player list). With 150-200 ms ping, what we see of them is
     * about 2 ticks old and what we do reaches the server about 2 ticks late, so every "will they reach us in time"
     * decision has to look that much further ahead. Movement itself (strafing, jump resets) runs on our side and
     * isn't affected.
     */
    fun pingTicks(): Double {
        val mc = DuckDueller.mc
        val p = mc.thePlayer ?: return 1.0
        val rtt = try { mc.netHandler?.getPlayerInfo(p.uniqueID)?.responseTime ?: 50 } catch (e: Exception) { 50 }
        return (rtt.coerceIn(0, 400) / 50.0)
    }

    /**
     * A finishing arrow: they are far off and nearly dead. Running after a low player hands them time to get away;
     * an arrow (a full draw does a couple of hearts through iron) can end it from where we are. Not while they are
     * running straight at us inside 10 blocks (the draw would leave us with the bow out as they arrive).
     */
    fun finishWithBow(opp: EntityPlayer, distance: Float): Boolean {
        val hp = opp.health + opp.absorptionAmount
        if (distance > 45f) return false
        // a full draw does about 2 hearts through iron armour: 2 hearts or less is one arrow, 4 hearts two. go for
        // the kill from wherever a full draw fits before they can reach us
        val approach = OpponentModel.approachSpeed()
        return when {
            hp <= 7f -> distance >= 8f && (approach < 0.2 || distance >= 12f)    // 3.5 hearts or less: an arrow or two ends it
            hp <= 10f -> distance >= 11f && (approach < 0.15 || distance >= 16f) // 5 hearts or less, from further out
            else -> false
        }
    }

    /**
     * How far the opponent can really hit us from, measured the way the bot measures distance (centre to centre).
     * Reach is 3 blocks from their eyes to the EDGE of our hitbox (0.3 out from the centre), so ~3.4 already. On a real
     * server add lag: what we see of them is half our ping old, they see us where we were half their ping ago, and
     * servers allow some reach leniency for that. In practice ~3.8-4 blocks, a bit more the higher our ping.
     */
    /**
     * We have the sword out and they are within their reach of us (a little over): a sword exchange is on. Backing up
     * here only loses it; the bot stays forward and sprinting instead.
     */
    // ---------- taps in a sword exchange ----------
    // right after our hit lands, one short tap: usually a W tap (let go of W for a moment so the next hit is a fresh
    // sprint hit with full knockback), and now and then an S tap when they are coming straight back in (a small
    // step back so they walk into our reach a moment before we are in theirs: our hit first, theirs whiffs)
    @Volatile var tapUntil = 0L
    @Volatile var tapKind = 0 // 0 none, 1 W tap, 2 S tap
    private var tappedFor = 0L
    private var lastTapAt = 0L

    fun tapping(): Boolean = tapKind != 0 && System.currentTimeMillis() < tapUntil
    fun sTapping(): Boolean = tapKind == 2 && System.currentTimeMillis() < tapUntil

    fun exchangeTapTick(me: EntityPlayer, distance: Float, combo: Int) {
        val now = System.currentTimeMillis()
        if (tapKind != 0) {
            if (now < tapUntil) return
            val kind = tapKind
            tapKind = 0
            if (kind == 2) Movement.stopBackward()
            if (inSwordExchange()) Movement.startForward()
            return
        }
        if (!inSwordExchange() || lastSwordHit == tappedFor || now - lastSwordHit > 120) return
        // being hit: W stays down (the jump reset needs it), no taps
        if (beingComboed || me.hurtTime > 0 || now < forceForwardUntil || now - lastTapAt < 300) return
        tappedFor = lastSwordHit
        val comingBack = OpponentModel.approachSpeed() > 0.15 && distance < ourReach() + 0.3f
        if (comingBack && Math.random() < 0.6) {
            lastTapAt = now
            tapKind = 2
            tapUntil = now + RandomUtils.randomIntInRange(60, 100)
            Movement.stopForward()
            Movement.startBackward()
            DebugLog.event("S tap at ${"%.2f".format(distance)}")
        } else {
            // W tap only where it does something:
            //  - we are comboing them (our hits in a row, they aren't hitting back): tap every hit. each hit is then
            //    a fresh sprint hit that throws them out, and the slow-down stops us running into their reach
            //  - any other hit landed with them right on top of us: a tap keeps us from walking into their swing
            //  - not when they run (the chase needs full sprint), nor when the hit already threw them far
            val tooClose = distance < 2.6f
            val why = when {
                OpponentModel.fleeing -> null
                combo >= 1 && distance < 3.3f -> "combo"
                tooClose -> "close"
                else -> null
            }
            if (why != null) {
                lastTapAt = now
                tapKind = 1
                // a longer let-go the closer they are (more spacing needed), short when it's just the sprint reset
                tapUntil = now + if (tooClose) RandomUtils.randomIntInRange(80, 110) else RandomUtils.randomIntInRange(50, 75)
                Movement.stopForward()
                DebugLog.event("W tap ($why) at ${"%.2f".format(distance)}")
            }
        }
    }

    fun inSwordExchange(): Boolean {
        val me = DuckDueller.mc.thePlayer ?: return false
        val opp = DuckDueller.bot?.opponent() ?: return false
        if (me.heldItem?.unlocalizedName?.lowercase()?.contains("sword") != true) return false
        if (Mouse.rodAiming || Mouse.isUsingProjectile()) return false
        // only while we are actually swinging: between casts the bot rests on the sword at rod range, and backing
        // off there is fine. the reach is capped at real melee range so a big learned lag reach doesn't stretch it
        if (!Mouse.leftACOn()) return false
        // only a fight we are winning (our rod opened it, or a big health lead) is fought forward; without an
        // advantage the bot backs away instead
        if (!openedWithRod && !rodAdvantageLive(4f) && !bigHpLead()) return false
        return EntityUtils.getDistanceNoY(me, opp) <= minOf(theirReach(), 4.3f) + 0.3f
    }

    fun theirReach(): Float {
        val base = (3.8 + 0.06 * pingTicks()).toFloat().coerceAtMost(4.3f)
        // what actually happens on this server beats any formula: the distance (as we see it) at which their sword
        // hits really land on us. with lag that can be 5-7 blocks
        val learned = percentile(takenHitDist, 0.75)
        return if (learned != null) maxOf(base, learned.coerceAtMost(5.5f)) else base
    }

    /** how far (as we see it) our own sword hits actually land from, learned the same way */
    fun ourReach(): Float {
        val learned = percentile(dealtHitDist, 0.6)
        return if (learned != null) learned.coerceIn(3.2f, 6.0f) else 3.5f
    }

    // distances of real (damaging) sword hits, kept for the whole session (not reset per game): the lag is the server's
    private val takenHitDist = ArrayDeque<Float>()
    private val dealtHitDist = ArrayDeque<Float>()
    private var pendingTakenAt = 0L
    private var pendingTakenDist = 0f
    private var pendingTakenHp = 0f

    @Synchronized
    private fun percentile(q: ArrayDeque<Float>, p: Double): Float? {
        if (q.size < 4) return null
        val sorted = q.sorted()
        return sorted[((sorted.size - 1) * p).toInt()]
    }

    @Synchronized
    private fun addSample(q: ArrayDeque<Float>, d: Float) {
        q.addLast(d)
        while (q.size > 16) q.removeFirst()
    }

    /** our sword hit landed from this distance (as we saw it) */
    fun noteOurHitDistance(d: Float) { if (d in 1.5f..10f) addSample(dealtHitDist, d) }

    /** a sword hit on us: kept as a reach sample once our health shows it really did damage */
    private fun noteTakenCandidate(d: Float, hp: Float) {
        // they had the rod out a moment ago: this "sword hit" was probably their hook (they switch back to the sword
        // right after the cast). those samples pushed the learned reach to 6-7.4 blocks
        if (OpponentModel.rodRecently(900)) return
        pendingTakenAt = System.currentTimeMillis()
        pendingTakenDist = d
        pendingTakenHp = hp
    }

    private fun checkTakenCandidate(me: EntityPlayer) {
        if (pendingTakenAt == 0L) return
        val now = System.currentTimeMillis()
        if (me.health + me.absorptionAmount < pendingTakenHp - 0.5f) {
            if (pendingTakenDist in 1.5f..10f) {
                addSample(takenHitDist, pendingTakenDist)
                DebugLog.event("reach sample: hit at ${"%.2f".format(pendingTakenDist)}, their reach now ${"%.2f".format(theirReach())}")
            }
            pendingTakenAt = 0L
        } else if (now - pendingTakenAt > 400) {
            pendingTakenAt = 0L // no damage: a rod hit or immunity, not a reach sample
        }
    }

    /** where a hook or a step has to be done by: the edge of their real reach */
    fun contactDistance(): Double = theirReach() - 0.2

    // how long it takes to answer our own rod missing: switch off the rod and have the sword ready (about 1.5 ticks)
    const val MISS_RECOVERY_MS = 75.0

    /**
     * Is it safe to throw from here? Thinking one step ahead: if they start running at us the moment they see the
     * cast (a human needs ~4 ticks to react), can the whole cast - out, flight, and if it misses, the sword back out -
     * be done before they are in reach? If not, a miss leaves the bot holding the rod in their face: better to get
     * distance first (or let the sword-first check handle them).
     */
    fun safeToCast(me: EntityPlayer, rawDistance: Float): Boolean {
        // rod spam: anywhere outside their reach the cast is worth it (we defend if they get in anyway)
        if (rawDistance > theirReach() + 0.8f) return true
        val held = me.heldItem?.unlocalizedName?.lowercase() ?: ""
        val approach = maxOf(OpponentModel.approachSpeed(), 0.0)
        // already coming: their real speed. not coming: they'd have to react (~4 ticks) and then sprint at us
        val coming = approach > 0.12
        val speed = if (coming) approach else 0.28
        val ticksToContact = ((rawDistance - contactDistance()) / speed).coerceAtLeast(0.0) + (if (coming) 0.0 else 4.0)
        val castTicks = (if (held.contains("rod")) 0.5 else 1.0) + 1.5 + rawDistance / 1.3 + MISS_RECOVERY_MS / 50.0
        return castTicks <= ticksToContact
    }

    const val ROD_BACK = 0
    const val MEET = 1
    @Volatile var meetWhy = ""

    /**
     * They are running at us and the rod hasn't stopped them. Walking back is slower than their sprint, so there are
     * only two real answers: get a rod out that lands before they reach us, or meet them sprinting with the sword
     * (standing still or backing up while they sprint in hands them the first hit and the combo). This works out
     * which one is possible: ticks until they are in sword range vs ticks until a new cast could land.
     */
    fun rodOrMeet(me: EntityPlayer, rawDistance: Float): Int {
        val now = System.currentTimeMillis()
        val closing = OpponentModel.closingRate().coerceAtLeast(0.08)
        val ticksToContact = ((rawDistance - contactDistance()) / closing - pingTicks() * 0.5).coerceAtLeast(0.0)
        val hook = me.fishEntity
        // a hook already flying at them: let it land
        if (hook != null && now - Adaptive.lastRodCast < 450) {
            meetWhy = "hook in the air"
            return ROD_BACK
        }
        val held = me.heldItem?.unlocalizedName?.lowercase() ?: ""
        val clickWaitMs = (210L - (now - Mouse.lastRClickAt)).coerceAtLeast(0L)
        val readyMs = clickWaitMs + (if (hook != null) 100L else 0L) + (if (held.contains("rod")) 20L else 45L) + 40L
        // + the time to answer a miss (drop the rod, sword out), scaled up when our rod isn't landing much this fight
        val missPlan = MISS_RECOVERY_MS / 50.0 * (if (Adaptive.rodHitChance() < 0.3) 1.5 else 1.0)
        val landTicks = readyMs / 50.0 + 1.0 + rawDistance / 1.3 + missPlan
        // the margin is learned from losses: if meeting them keeps losing the first hit, it rods back more
        // on the back foot meeting them is worse (they have the momentum, we may be in the air): prefer the rod
        val backFoot = if (inDisadvantage()) 1.5 else 0.0
        return if (landTicks + 0.5 - LossReview.meetBias - backFoot < ticksToContact) {
            meetWhy = "rod lands first (${"%.1f".format(landTicks)} < ${"%.1f".format(ticksToContact)} ticks)"
            ROD_BACK
        } else {
            meetWhy = "they arrive first (${"%.1f".format(ticksToContact)} <= ${"%.1f".format(landTicks)} ticks): meet them"
            MEET
        }
    }

    /** the opponent is running in at us: an engagement is about to happen */
    fun opponentComing(): Boolean = OpponentModel.closingRate() > 0.06 || OpponentModel.approachSpeed() > 0.1

    /**
     * Keep the rod ready for the engage cast: while they run in and are a few blocks outside the engage distance, no
     * long cast goes out (a hook still in the air or the 200 ms use delay would make the bot miss the one cast that
     * matters, the one just before they reach sword range).
     */
    fun saveRodForEngage(rawDistance: Float): Boolean {
        if (!engageArmed || !opponentComing()) return false
        val trigger = engageRodTrigger(OpponentModel.closingRate())
        return rawDistance > trigger && rawDistance < trigger + 4.0f
    }

    /**
     * The bow only when it can't cost the opening: they are out beyond what a rod reaches and not running at us, or
     * they are running away. A draw takes a second and nothing else can be used during it, so drawing while they
     * come in hands them the first hit.
     */
    fun bowAllowed(distance: Float): Boolean =
        (distance >= 18f && OpponentModel.approachSpeed() < 0.15 && OpponentModel.closingRate() < 0.15) ||
            (OpponentModel.fleeing && distance >= 12f)

    // ---------- backing up for space ----------

    private var backupUntil = 0L
    private var lastBackup = 0L
    private var wasBackingUp = false
    @Volatile private var backupEnded = false

    /**
     * Without a rod hit advantage the bot doesn't just push into the opponent with W (that makes it easy to rod and
     * counter hit us). When they are in sword range and nothing is going for us, it sometimes steps back with S and
     * strafes to open the distance to rod range, and the gate takes over from there. Never while they are hitting us.
     */
    fun backupActive(distance: Float, combo: Int, hasRod: Boolean): Boolean {
        val now = System.currentTimeMillis()
        var on = false
        val noAdvantage = advantageScore < 2
        // S is slower than their sprint: backing up from someone running at us only gives them the first hit
        if (hasRod && noAdvantage && !underAttack(distance) && !OpponentModel.outpacesBackpedal() && !punishWindow(distance)) {
            if (now < backupUntil) {
                if (distance >= 5.0f) backupUntil = 0L else on = true
            } else if (inMelee && now - lastBackup > 1200 && lastCloseRodHit < now - 1500) {
                // no rod hit behind this: play it passive, back off to rod range and get the rod advantage first
                // (only when they aren't chasing, checked above: backing off is slower than their sprint)
                if (Math.random() < (Adaptive.backupChance() + LossReview.backupBiasAdd + 0.3).coerceIn(0.0, 1.0)) {
                    lastBackup = now
                    backupUntil = now + 450 + (Math.random() * 350).toLong()
                    on = true
                } else {
                    lastBackup = now - 1200 // ask again a little later
                }
            }
        } else {
            backupUntil = 0L
        }
        if (wasBackingUp && !on) backupEnded = true
        wasBackingUp = on
        return on
    }

    /** a rod just missed with them close: step back and try again from further out */
    fun requestBackup(ms: Long) {
        val now = System.currentTimeMillis()
        if (now - lastBackup < 600) return
        DebugLog.event("backup requested ${ms}ms")
        lastBackup = now
        backupUntil = now + ms
    }

    fun consumeBackupEnded(): Boolean {
        val r = backupEnded
        backupEnded = false
        return r
    }

    /** they are hitting us from close by: fight back with the sword, no rodding and no backing off */
    fun underAttack(distance: Float): Boolean =
        (beingComboed && distance < 4.6f) || (recentHits() >= 2 && distance < 4.2f)

    /** when they last hit us (sword or rod): a hit from this close means they are in range, so fight instead of rodding */
    @Volatile var lastHitTaken = 0L
    private val hitTimes = ArrayDeque<Long>()

    @Synchronized
    fun noteHitTaken() {
        val now = System.currentTimeMillis()
        lastHitTaken = now
        hitsInRow = 0
        hitTimes.addLast(now)
        while (hitTimes.isNotEmpty() && now - hitTimes.first() > 2500L) hitTimes.removeFirst()
    }

    // ---------- knowing when we are on the back foot ----------

    @Volatile var disadvantageUntil = 0L
    @Volatile var disadvantageWhy = ""
    @Volatile private var disadvantageSince = 0L

    fun inDisadvantage(): Boolean = System.currentTimeMillis() < disadvantageUntil

    /**
     * Every tick: are we on the back foot right now, and why. In 1.8.9 these are the moments the other player has the
     * initiative, and walking in or trading then just feeds them hits:
     *  - they just rodded us: knocked back, sprint gone, and they are about to charge in
     *  - they are comboing us (2+ hits in a row with nothing back)
     *  - we are in the air from their knockback: no strafing, no sprint reset until we land
     *  - we hold the rod or bow while they are in sword reach with a sword
     *  - our rod just missed and they are close
     * It lasts a moment after the cause and ends early as soon as we land a hit of our own.
     */
    fun disadvantageTick(me: EntityPlayer, opp: EntityPlayer, distance: Float) {
        checkTakenCandidate(me)
        val now = System.currentTimeMillis()
        val myHeld = me.heldItem?.unlocalizedName?.lowercase() ?: ""
        val oppSword = opp.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true
        var why = ""
        var hold = 0L
        when {
            now - OpponentModel.lastRodTaken() < 900 -> { why = "they rodded us"; hold = 900 }
            opponentComboNow >= 2 && now - lastHitTaken < 900 -> { why = "they are comboing us"; hold = 700 }
            !me.onGround && me.hurtTime > 0 && distance < 6f -> { why = "knocked into the air"; hold = 400 }
            !myHeld.contains("sword") && oppSword && distance < theirReach() -> { why = "wrong item in their reach"; hold = 300 }
            missRecently() && distance < 5f -> { why = "our rod missed, they're close"; hold = 500 }
        }
        if (why.isNotEmpty()) {
            if (!inDisadvantage()) {
                disadvantageSince = now
                DebugLog.event("DISADVANTAGE: $why")
            }
            disadvantageWhy = why
            disadvantageUntil = maxOf(disadvantageUntil, now + hold)
        }
        // we landed something since it started: the initiative is back with us
        if (inDisadvantage() && (lastSwordHit > disadvantageSince || lastRodHit > disadvantageSince)) {
            disadvantageUntil = 0L
            DebugLog.event("disadvantage over: we landed a hit")
        }
    }

    // ---------- countering a hit the moment it lands ----------

    @Volatile var counterChargeUntil = 0L
    @Volatile var lastCounter = ""

    /**
     * Called from the network thread on the hurt packet for us: the exact tick we take a hit. Picks the counter for
     * what hit us and where we end up, and does it right away on the next game tick:
     *  - a sword hit and they are still in reach: hit straight back. Their hit doesn't make them immune, ours lands
     *    with knockback right now, so sword out, sprint back on (getting hit drops it, a sprint hit knocks back more)
     *    and swing
     *  - a sword hit that knocked us out of reach while they chase: the rod is the combo breaker, throw it as they
     *    come in (armed engage rod)
     *  - their rod hit us: they are holding a rod, not a sword, for a moment. close enough, go in and punish that
     *  - an arrow: they are on the bow. in rod range, rod them; further out the arrow dodging carries on
     */
    fun onHurt() {
        val mc = DuckDueller.mc
        mc.addScheduledTask {
            try { counterHit() } catch (e: Exception) { }
        }
    }

    private fun counterHit() {
        val mc = DuckDueller.mc
        val me = mc.thePlayer ?: return
        val opp = DuckDueller.bot?.opponent() ?: return
        val now = System.currentTimeMillis()
        val dx = me.posX - opp.posX
        val dz = me.posZ - opp.posZ
        val d = sqrt(dx * dx + dz * dz).toFloat()
        val oppHeld = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        val myHeld = me.heldItem?.unlocalizedName?.lowercase() ?: ""
        val hasRod = (0..8).any { me.inventory.getStackInSlot(it)?.unlocalizedName?.lowercase()?.contains("rod") == true }

        val kind = when {
            OpponentModel.hookJustHit() || (oppHeld.contains("rod") && d > 3.6f) -> "rod"
            oppHeld.contains("bow") && d > 5f -> "arrow"
            else -> "sword"
        }

        if (kind == "sword") {
            noteTakenCandidate(d, me.health + me.absorptionAmount)
            lastSwordTakenAt = now
        }
        when (kind) {
            "sword" -> if (d <= SWING_RANGE) {
                lastCounter = "hit back"
                // drop whatever else is going on (a cast being aimed, the bow) and swing
                if (Mouse.rodAiming || Mouse.isUsingProjectile()) {
                    Adaptive.nextRodSeq()
                    Mouse.rodAiming = false
                    Mouse.setUsingProjectile(false)
                    if (Mouse.rClickDown) Mouse.rClickUp()
                }
                if (!myHeld.contains("sword")) Inventory.setInvItem("sword")
                lockMelee(600)
                Mouse.startTracking()
                Movement.startSprinting()
                Mouse.startLeftAC() // swing back where we stand: passive, no running in without an advantage
            } else if (hasRod) {
                lastCounter = "rod them as they chase"
                // knocked out of reach: arm the engage rod now (it fires as soon as they come in), and don't stay
                // locked onto the sword
                meleeLockUntil = 0L
                engageArmed = true
                lastEngageAt = 0L
            }
            "rod" -> if (d <= theirReach()) {
                // they rodded us from right in front: they still hold the rod, hit them before they switch
                lastCounter = "hit them while they hold the rod"
                if (Mouse.rodAiming || Mouse.isUsingProjectile()) {
                    Adaptive.nextRodSeq()
                    Mouse.rodAiming = false
                    Mouse.setUsingProjectile(false)
                    if (Mouse.rClickDown) Mouse.rClickUp()
                }
                if (!myHeld.contains("sword")) Inventory.setInvItem("sword")
                lockMelee(700)
                Mouse.startTracking()
                Mouse.startLeftAC()
            } else if (hasRod) {
                lastCounter = "rod back"
                engageArmed = true
                lastEngageAt = 0L
            }
            "arrow" -> if (d < 13f && hasRod) {
                lastCounter = "rod the archer"
                engageArmed = true
                lastEngageAt = 0L
            } else {
                lastCounter = "close in on the archer"
            }
        }
        DebugLog.event("HIT TAKEN ($kind at ${"%.2f".format(d)}) -> $lastCounter")
    }

    /** how many times we were hit in the last 2.5 s */
    @Synchronized
    fun recentHits(): Int {
        val now = System.currentTimeMillis()
        while (hitTimes.isNotEmpty() && now - hitTimes.first() > 2500L) hitTimes.removeFirst()
        return hitTimes.size
    }

    /** one hit just landed on us: take some distance (back up, strafe) and keep rodding. a second one means fight */
    fun justHit(): Boolean = System.currentTimeMillis() - lastHitTaken < 1500L

    // ---------- block hitting ----------

    /**
     * Holds right click with the sword while the opponent is in melee range, so every hit we take is cut down while
     * we keep swinging. Lets go the moment anything else needs the right click (rod, gap, potion) or they are out
     * of reach.
     */
    fun blockHitTick(me: EntityPlayer, distance: Float) {
        val held = me.heldItem?.unlocalizedName?.lowercase() ?: ""
        val busy = Mouse.isUsingProjectile() || Mouse.rodAiming || Mouse.rClickDown || Mouse.isUsingPotion()
        // a block hit is a tap, not a hold: holding block in 1.8.9 slows you to a crawl and drops your sprint, so you
        // lose every first hit and every trade. tap it for a moment right after landing a hit (it resets the sprint
        // like a W-tap), and only hold it while they are comboing us and we can't hit back (halves their damage)
        val now = System.currentTimeMillis()
        val afterOurHit = now - lastSwordHit < 70
        // no "tanking" block while being comboed: blocking slows you to a crawl, so the bot just stood in their combo.
        // the answer to a combo is the timed jump reset, strafing out of their aim and hitting back (or the rod once
        // knocked out of reach)
        val tanking = false
        // guarding: standing our ground without an advantage while they swing at us from in reach. a sword block
        // halves melee damage, and since the bot is standing anyway the slow walk while blocking costs little
        val opp = DuckDueller.bot?.opponent()
        val theySwing = opp != null && (opp.isSwingInProgress || OpponentModel.swungRecently(200))
        // with high ping their swing shows up too late to block in time: guard as soon as they are in reach and aimed
        val guarding = now < passiveContactUntil && !beingComboed && me.hurtTime == 0 &&
                distance <= theirReach() && opponentAimedAtUs() && (theySwing || pingTicks() > 2.4)
        val melee = (DuckDueller.config?.blockHit ?: true) && distance <= theirReach() && (afterOurHit || tanking || guarding)
        val want = held.contains("sword") && !busy && melee
        Mouse.setBlocking(want)
    }

    // set each tick by the bots while they hold their ground without an advantage (passive contact)
    @Volatile var passiveContactUntil = 0L

    // ---------- jump hits ----------

    /** one jump that the bot's own "stay on the ground" logic can't cancel halfway */
    fun jumpNow(holdMs: Long) {
        val now = System.currentTimeMillis()
        if (now < forceJumpUntil) return
        forceJumpUntil = now + holdMs
        Movement.startJumping()
        TimeUtils.setTimeout(fun () { Movement.stopJumping() }, holdMs.toInt() + 10)
    }

    private var lastJumpHitFor = 0L
    private var comboJumpToggle = false

    /**
     * Jump hits only where they pay off (Classic / OP), checked every tick:
     *  - combo crit: right after our hit they are in its knockback and can't take another hit for about 10 ticks. a
     *    jump ~4 ticks after our hit has us falling exactly when that runs out, so the next hit is a critical hit
     *    (150%). every other hit, only while they are on the ground and in reach, and never while they hit back
     *  - high ground: they stand a block above us in reach, a jump is the only way to hit them
     *  - chasing someone running away out of a fight: a sprint jump is the fastest way to move (7.1 vs 5.6 blocks/s)
     */
    fun jumpHitTick(me: EntityPlayer, opp: EntityPlayer, distance: Float, combo: Int) {
        val name = DuckDueller.bot?.getName() ?: return
        if (name != "Classic" && name != "OP") return
        if (!me.onGround || Mouse.isUsingProjectile() || Mouse.rodAiming) return
        val now = System.currentTimeMillis()
        val sword = me.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true

        // combo crit
        val sinceHit = now - lastSwordHit
        if (sword && combo >= 1 && sinceHit in 150..260 && lastJumpHitFor != lastSwordHit && opp.onGround &&
            distance in 2.2f..3.6f && !underAttack(distance) && lastSwordHit > lastHitTaken) {
            lastJumpHitFor = lastSwordHit
            comboJumpToggle = !comboJumpToggle
            if (comboJumpToggle) {
                DebugLog.event("jump hit (combo crit) at ${"%.2f".format(distance)}")
                jumpNow(120)
            }
            return
        }
        // high ground
        if (sword && opp.onGround && opp.posY - me.posY > 0.6 && distance < 4.0f) {
            jumpNow(120)
            return
        }
        // chase a runner from out of the fight
        if (OpponentModel.fleeing && distance > 6f && distance < 20f && mayPush(distance, combo) && Movement.forward()) {
            jumpNow(100)
        }
    }

    // ---------- jump reset ----------

    // arm 0 = take the hit as it comes, arm 1 = jump as it lands. each arm is scored by whether we got hit again
    // within 800 ms: the bot tries both and slowly leans toward whichever works better for it
    private val jrTried = doubleArrayOf(0.0, 0.0)
    private val jrGood = doubleArrayOf(0.0, 0.0)
    private var jrArm = -1
    private var jrAt = 0L
    private var jrPrevHurt = 0

    fun jumpResetLine(): String {
        val r0 = ((jrGood[0] + 1) * 100 / (jrTried[0] + 2)).toInt()
        val r1 = ((jrGood[1] + 1) * 100 / (jrTried[1] + 2)).toInt()
        return "jump reset ${r1}% vs ${r0}% without"
    }

    // when we last took melee knockback, to tell a combo (hit again with no reply) from a single trade hit
    @Volatile private var lastMeleeKbAt = 0L

    /**
     * Called from the network thread the moment a velocity packet for us arrives, i.e. the exact tick the knockback
     * lands. A jump reset only works when the jump is pressed right as the knockback is applied: a jump a tick or two
     * late doesn't take anything off the knockback, it only puts the bot in the air where it can't strafe or reset
     * its sprint. So it is only done here, on the packet, and only when it is worth it:
     *  - it's a sword hit from close by (not our rod or an arrow from range), and we are on the ground running at them
     *  - they are comboing us: this is at least their second hit in a row with no hit back from us in between.
     *    A single hit in a trade is taken normally, we hit straight back instead
     *  - not more than once a second
     * Whether it helps against this opponent is still scored (hit again within 800 ms or not), and if not jumping
     * clearly works better it stops doing it.
     */
    fun onSelfVelocity() {
        if (DuckDueller.config?.jumpReset == false) return
        val mc = DuckDueller.mc
        val me = mc.thePlayer ?: return
        val opp = DuckDueller.bot?.opponent() ?: return
        val now = System.currentTimeMillis()
        val distance = sqrt((me.posX - opp.posX) * (me.posX - opp.posX) + (me.posZ - opp.posZ) * (me.posZ - opp.posZ)).toFloat()
        val oppSword = opp.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true
        if (distance > 4.5f || !oppSword || OpponentModel.hookJustHit()) return

        val prev = lastMeleeKbAt
        lastMeleeKbAt = now
        val comboOnUs = prev > 0 && now - prev < 1500 && lastSwordHit < prev
        // the first hit of a combo is the one to reset: they are sprinting into us, and less knockback keeps us in
        // range to hit straight back instead of being carried into their next hit
        val sprintHit = opp.isSprinting && OpponentModel.approachSpeed() > 0.08
        if (!(comboOnUs || sprintHit) || now - lastJumpReset < 800) return
        // (no "holding W" requirement: in passive play it almost never is, so the reset never fired)
        if (!me.onGround || Mouse.isUsingProjectile() || Mouse.rodAiming) return

        val r0 = (jrGood[0] + 1) / (jrTried[0] + 2)
        val r1 = (jrGood[1] + 1) / (jrTried[1] + 2)
        val arm = if (Math.random() < 0.1) 1 else if (r1 + 0.1 >= r0) 1 else 0
        jrArm = arm
        jrAt = now
        if (arm == 0) return

        lastJumpReset = now
        DebugLog.event("jump reset")
        mc.addScheduledTask {
            if (now >= forceJumpUntil) {
                // a jump reset is a sprint jump into them: W and sprint for the moment of the jump
                forceJumpUntil = System.currentTimeMillis() + 100
                forceForwardUntil = System.currentTimeMillis() + 160
                Movement.startSprinting()
                Movement.startForward()
                Movement.startJumping()
                TimeUtils.setTimeout(fun () { Movement.stopJumping() }, 110)
            }
        }
    }

    @Volatile private var lastJumpReset = 0L

    /** scores the last jump reset decision: were we hit again within 800 ms */
    fun jumpResetTick(me: EntityPlayer, distance: Float) {
        if (DuckDueller.config?.jumpReset == false) return
        val now = System.currentTimeMillis()
        val h = me.hurtTime
        val newHit = h > jrPrevHurt && h >= 8
        jrPrevHurt = h
        if (jrArm >= 0) {
            if (newHit && now - jrAt > 60) {
                jrTried[jrArm] += 1.0 // hit again soon after: that choice didn't get us out
                jrArm = -1
            } else if (now - jrAt > 800) {
                jrTried[jrArm] += 1.0
                jrGood[jrArm] += 1.0
                jrArm = -1
            }
        }
    }

    // ---------- rod hit gate ----------

    // when the current gate started, 0 = not active
    @Volatile var gateSince = 0L
    private var gateGiveUpUntil = 0L
    private var wasGate = false
    @Volatile private var gateReleased = false

    // ---------- disengaging after a sword burst ----------

    private var disengageUntil = 0L
    private var lastDisengage = 0L
    private var wasDisengaging = false
    @Volatile private var disengageEnded = false

    /**
     * Strong players don't stay in melee for ever: after a sword burst they back off (S plus a strafe, no W),
     * rod from range, then come back in. Returns true while the bot should be backing off.
     */
    fun disengageActive(distance: Float, combo: Int, opponentCombo: Int, hasRod: Boolean): Boolean {
        val now = System.currentTimeMillis()
        var on = false
        // the same for disengaging: against a chaser, walking backwards can't open any space
        if (hasRod && OpponentModel.outpacesBackpedal()) {
            disengageUntil = 0L
        } else if (hasRod) {
            if (now < disengageUntil) {
                if (distance >= 5.0f) disengageUntil = 0L else on = true
            } else {
                // the sword burst has run its course (how long that is gets learned) and nothing is going on
                val burstOver = lastCloseRodHit > 0 && now - lastCloseRodHit > Adaptive.gateReleaseMs() + 600
                if (burstOver && inMelee && combo <= 1 && opponentCombo < 1 && now - lastDisengage > 2500) {
                    disengageUntil = now + 700
                    lastDisengage = now
                    on = true
                }
            }
        }
        if (wasDisengaging && !on) disengageEnded = true
        wasDisengaging = on
        return on
    }

    fun consumeDisengageEnded(): Boolean {
        val r = disengageEnded
        disengageEnded = false
        return r
    }

    // ---------- passive low health cycle ----------

    const val PHASE_ROD = 0 // get a rod hit in at close range
    const val PHASE_STRIKE = 1 // go in for a sword hit
    const val PHASE_BACK = 2 // back away, then rod again

    @Volatile var passiveOn = false
    @Volatile var passivePhase = PHASE_ROD
    @Volatile var phaseStart = 0L

    private var lastStepJump = 0L

    // ---------- bow dodging ----------

    private var dodgeUntil = 0L
    private var dodging = false

    /**
     * Dodges arrows. While the opponent has a bow drawn (and for a moment after, while the arrow is in the air) the
     * bot keeps closing in but zig-zags with quick A/D changes and jumps, which makes it much harder to hit.
     * Returns true while it is in control, the caller should skip its normal logic then.
     */
    @Volatile private var lastDodgeEnd = 0L
    private var lastPressureLog = 0L

    fun dodgeTick(opponent: EntityPlayer, distance: Float): Boolean {
        val now = System.currentTimeMillis()
        val busy = Mouse.isUsingProjectile() || Mouse.rClickDown || Mouse.isUsingPotion()

        val held = opponent.heldItem?.unlocalizedName?.lowercase() ?: ""
        // the "eating" flag is what other players send while they draw a bow
        if (!busy && held.contains("bow") && opponent.isEating && distance > 6f && distance < 45f) {
            // dodge in short bursts with a gap, so the rod can still go out at a bow user in between (a hit interrupts the draw)
            if (now - lastDodgeEnd > 450) dodgeUntil = now + 450
        }

        // an arrow dodge only makes sense with room to spare: once they are close the bot has to fight (rod / sword)
        if (distance < 6.5f) dodgeUntil = 0L

        if (busy || now >= dodgeUntil) {
            if (dodging) {
                dodging = false
                lastDodgeEnd = now
                Combat.stopRandomStrafe()
            }
            return false
        }

        dodging = true
        Mouse.startTracking()
        Mouse.stopLeftAC()
        Movement.startSprinting()
        Movement.stopBackward()
        // far out, close the gap while dodging; inside rod range don't run at them, just dodge and let the rod work.
        // with a health lead, pressure them: zig-zag forward at any range. a player drawing a bow is slowed to a
        // crawl and can't swing, so walking in on them costs nothing and takes their space away
        val me = DuckDueller.mc.thePlayer
        val hpLead = me != null && me.health + me.absorptionAmount >= 8f &&
                (me.health + me.absorptionAmount) - (opponent.health + opponent.absorptionAmount) >= 4f
        if (distance > 15f || hpLead) Movement.startForward() else Movement.stopForward()
        if (hpLead && now - lastPressureLog > 1500) {
            lastPressureLog = now
            DebugLog.event("they draw the bow, we lead on health: zig-zag in at ${"%.1f".format(distance)}")
        }
        // runs long enough to actually move out of where they aimed (a quick zig-zag stays in the same spot); the
        // turn at their release is done by ArrowDodge
        Combat.startRandomStrafe(250, 550)
        return true
    }

    fun reset() {
        engageArmed = true
        engageCastUntil = 0L
        lastEngageAt = 0L
        counterChargeUntil = 0L
        hitAndBackUntil = 0L
        hitsInRow = 0
        rodPressUntil = 0L
        rodBackOffUntil = 0L
        disadvantageUntil = 0L
        disadvantageWhy = ""
        engageSeq = -1
        OpponentModel.reset()
        ArrowDodge.reset()
        Brain.reset()
        openedWithRod = false
        apartSince = 0L
        leadBias = 0.0; sideBias = 0.0; vertBias = 0.0; radBias = 0.0
        missStreak = 0
        dodgeUntil = 0L
        dodging = false
        forceJumpUntil = 0L
        lastRodHit = 0L
        lastCloseRodHit = 0L
        lastSwordHit = 0L
        gateSince = 0L
        gateGiveUpUntil = 0L
        wasGate = false
        gateReleased = false
        lastHitTaken = 0L
        hitTimes.clear()
        passiveOn = false
        passivePhase = PHASE_ROD
        phaseStart = 0L
        disengageUntil = 0L
        lastDisengage = 0L
        wasDisengaging = false
        disengageEnded = false
        beingComboed = false
        Mouse.setBlocking(false)
        gateChangedAt = 0L
        gateOffSince = 0L
        fightUntil = 0L
        missStreak = 0
        lastMissAt = 0L
        inMelee = false
        lastRodMiss = 0L
        meleeLockUntil = 0L
        jrArm = -1
        jrPrevHurt = 0
        lastMeleeKbAt = 0L
        lastJumpReset = 0L
        backupUntil = 0L
        lastBackup = 0L
        wasBackingUp = false
        backupEnded = false
    }

    @Volatile var lastRodMiss = 0L

    @Volatile var fightUntil = 0L
    private var missStreak = 0
    private var lastMissAt = 0L

    fun rodMissed() {
        val now = System.currentTimeMillis()
        missStreak = if (now - lastMissAt < 5000) missStreak + 1 else 1
        lastMissAt = now
        // the rod keeps missing: stop wasting time on it and fight with the sword while they are close
        // (it used to give up on the rod after 2 misses and fight with the sword for 2.5s: that is walking into hits
        // and breaks rod first. now the aim corrects itself from each miss, and casts get pickier instead)
        if (missStreak >= 2) DebugLog.event("rod missed $missStreak in a row: waiting for better moments")
        LossReview.rodMiss()
        DebugLog.event("rod MISSED")
        lastRodMiss = now
    }

    // ---------- learning from misses ----------
    // where each cast went relative to them, fed back into the aim: lead (ahead of / behind a strafer), side (left /
    // right of a target that wasn't strafing), height (over / under) and length (short / long). half of each miss is
    // corrected on the next cast, so a steady error is gone after two or three casts. per game
    private var castUx = 0.0
    private var castUz = 1.0
    private var castSide = 0
    @Volatile var leadBias = 0.0
    @Volatile var sideBias = 0.0
    @Volatile var vertBias = 0.0
    @Volatile var radBias = 0.0

    fun noteCastGeometry(me: EntityPlayer, opp: EntityPlayer) {
        val dx = opp.posX - me.posX
        val dz = opp.posZ - me.posZ
        val d = sqrt(dx * dx + dz * dz).coerceAtLeast(0.1)
        castUx = dx / d
        castUz = dz / d
        val side = (opp.posX - opp.prevPosX) * -castUz + (opp.posZ - opp.prevPosZ) * castUx
        castSide = if (side > 0.05) 1 else if (side < -0.05) -1 else 0
    }

    /** [vx],[vy],[vz]: hook minus their body centre, where the hook got closest (or landed) */
    fun learnFromMiss(vx: Double, vy: Double, vz: Double) {
        val lat = vx * -castUz + vz * castUx
        val rad = vx * castUx + vz * castUz
        // that close it would have hit: something else went wrong (the hook was removed, lag), nothing to learn
        if (abs(lat) < 0.5 && vy > -1.1 && vy < 1.3 && rad > -0.6) return
        if (castSide != 0) leadBias = (leadBias - 0.5 * lat * castSide).coerceIn(-1.2, 1.2)
        else sideBias = (sideBias - 0.5 * lat).coerceIn(-0.8, 0.8)
        if (vy < -1.1 || vy > 1.3) vertBias = (vertBias - 0.5 * (vy - 0.1)).coerceIn(-0.8, 0.8)
        if (rad < -0.6) radBias = (radBias - 0.4 * rad).coerceIn(-1.0, 1.0)
        DebugLog.event("miss was ${"%.2f".format(lat)} side (${if (castSide == 0) "still" else "strafing"}), " +
            "${"%.2f".format(vy)} high, ${"%.2f".format(rad)} long -> corrections lead=${"%.2f".format(leadBias)} " +
            "side=${"%.2f".format(sideBias)} height=${"%.2f".format(vertBias)} length=${"%.2f".format(radBias)}")
    }

    /** after misses in a row, only throw when the strafe prediction is surer */
    fun castOddsNeeded(): Double = if (missStreak >= 4) 0.75 else if (missStreak >= 2) 0.65 else 0.5

    fun missRecently(): Boolean = System.currentTimeMillis() - lastRodMiss < 1100

    fun rodHit(distance: Float) {
        val now = System.currentTimeMillis()
        lastRodMiss = 0L
        missStreak = 0
        fightUntil = 0L
        lastRodHit = now
        // "close" is measured from how far a sword hit really lands on this server: with lag our hits land from 5-6
        // blocks as we see it, so a rod hit from there is one we can follow up
        // on a laggy server every distance we see is 2-3 blocks too long (their sword hits land from 6-9 blocks as we
        // see it, our rod hits land at 7-8): "close enough to follow up" scales with the reach measured on THIS server.
        // with a fixed 6.5 cap, 64 of 73 rod hits in one game were never followed up
        if (distance <= maxOf(CLOSE_HIT_DISTANCE, ourReach() + 3.5f).coerceAtMost(8.5f)) {
            lastCloseRodHit = now
            openedWithRod = true
            fightOpenedAt = now
            apartSince = 0L
            // nothing rod related may hold the bot back now: the engage hold and the pre-aim end, it goes in
            engageCastUntil = 0L
            rodPressUntil = 0L
            rodBackOffUntil = 0L
            Mouse.rodPreAim = false
            DebugLog.event("rod knockback landed at ${"%.2f".format(distance)}: fight is open")
            // the advantage is now: sword out right away (it drops the hook too) so the charge starts this tick
            DuckDueller.mc.addScheduledTask {
                val me = DuckDueller.mc.thePlayer
                if (me != null && me.heldItem?.unlocalizedName?.lowercase()?.contains("rod") == true) {
                    Mouse.rodAiming = false
                    Mouse.setUsingProjectile(false)
                    if (Mouse.rClickDown) Mouse.rClickUp()
                    Inventory.setInvItem("sword")
                }
            }
        }
        LossReview.rodHit()
        DebugLog.event("ROD HIT at ${"%.2f".format(distance)}")
    }

    fun swordHit() {
        val now = System.currentTimeMillis()
        lastSwordHit = now
        hitsInRow++
        // hit and back: after the hit (two in a row with a big health lead), step back out of reach while they are
        // still in our knockback, before they can trade, and get the rod going again
        // off a rod hit: a proper combo (3 hits) before stepping back; big health lead 2; anything else 1
        // against someone standing still there is nothing to back off from: keep hitting
        val needed = if (openingNow() && openingWhy == "standing still") 99 else if (now - lastCloseRodHit < 2500) 3 else if (bigHpLead()) 2 else 1
        if (hitsInRow >= needed) {
            hitAndBackUntil = now + 450 + (Math.random() * 250).toLong()
            hitsInRow = 0
        }
    }

    // ---------- pressing in on a rod opening ----------

    @Volatile var rodPressUntil = 0L
    @Volatile var rodPressWhy = ""
    @Volatile private var rodPressStart = 0L
    @Volatile var rodBackOffUntil = 0L
    private var openingGoneSince = 0L

    /**
     * Is the opponent in a spot where a rod should land? Then it's worth walking up into close rod range to throw it.
     *  - standing still, or moving in a straight line (not changing strafe direction): easy to lead
     *  - in the air: can't change direction until they land
     *  - using an item (drawing the bow, eating, blocking): moving at a crawl
     *  - their rod is out: they are busy with it, not dodging
     *  - looking away from us: they can't react to the cast
     */
    fun rodOpening(opp: EntityPlayer, distance: Float): String {
        if (distance > 9f || distance < theirReach()) return ""
        val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        return when {
            // (removed: "moving in a straight line" - that included someone running straight at us, "in the air" -
            // everyday strafe jumping, and "blocking": each sent the bot walking into fights it wasn't ready for)
            behindOnHp() || beingComboed || inDisadvantage() -> ""
            opp.isEating && !held.contains("sword") -> if (held.contains("bow")) "drawing their bow" else "eating"
            OpponentModel.theirHookOut && !held.contains("sword") && OpponentModel.approachSpeed() < 0.1 -> "their rod is out"
            OpponentModel.standing -> "standing still"
            (opponentAimOffset()?.let { kotlin.math.abs(it) > 100.0 } ?: false) -> "looking away"
            else -> ""
        }
    }

    /**
     * Every tick: start pressing in when a rod opening shows up, and stop when it's gone (for a moment), when a rod
     * hit lands (then the advantage takes over), or when a cast made while pressing misses: then it didn't work,
     * back off to rod range again.
     */
    fun rodPressTick(opp: EntityPlayer, distance: Float) {
        val now = System.currentTimeMillis()
        val why = rodOpening(opp, distance)
        if (now < rodPressUntil) {
            if (lastRodHit > rodPressStart) {
                rodPressUntil = 0L // it worked: the rod advantage takes over
            } else if (lastRodMiss > rodPressStart) {
                rodPressUntil = 0L
                rodBackOffUntil = now + 900
                DebugLog.event("press in didn't work (rod missed): backing off")
            } else if (why.isEmpty()) {
                if (openingGoneSince == 0L) openingGoneSince = now
                if (now - openingGoneSince > 300) {
                    rodPressUntil = 0L
                    rodBackOffUntil = now + 600
                    DebugLog.event("opening gone: backing off")
                }
            } else {
                openingGoneSince = 0L
            }
        } else if (why.isNotEmpty() && now >= rodBackOffUntil && !inDisadvantage() && !behindOnHp()) {
            rodPressStart = now
            rodPressUntil = now + 1800
            rodPressWhy = why
            openingGoneSince = 0L
            DebugLog.event("rod opening ($why): pressing in")
        }
    }

    fun pressingForRod(): Boolean = System.currentTimeMillis() < rodPressUntil && !inDisadvantage()
    fun backingOffAfterPress(): Boolean = System.currentTimeMillis() < rodBackOffUntil

    // ---------- the combo breaker ----------

    @Volatile var fastCastUntil = 0L

    /**
     * They have just hit us and are chasing to keep the combo going, and their knockback has put us a step outside
     * their reach: this is THE moment for the rod. A hook that lands as they run back in knocks them back and kills
     * their sprint, and the combo is over. The bot throws it right away (short aim wait) instead of pulling the sword
     * and walking into their next hit.
     */
    fun comboBreakerNow(me: EntityPlayer, rawDistance: Float): Boolean {
        val now = System.currentTimeMillis()
        if (opponentComboNow < 1 || now - lastHitTaken > 1200) return false
        // knocked out of OUR reach (we can't hit back from here) and not too far: rod them. the moments right after
        // their hit are the best: for about 10 ticks their next hit can't hurt us, so the cast has time. (this used
        // to wait until we were outside THEIR reach, which with the lag reach was only 5.7-7 blocks: in a combo the
        // bot sat at 3.5-5.7 neither rodding nor swinging)
        if (rawDistance <= ourReach() + 0.2f || rawDistance > 8f) return false
        if (me.fishEntity != null || Mouse.rodAiming || Mouse.isUsingProjectile() || now - Mouse.lastRClickAt < 200) return false
        return (0..8).any { me.inventory.getStackInSlot(it)?.unlocalizedName?.lowercase()?.contains("rod") == true }
    }

    // ---------- the rod switch rule ----------

    /**
     * Every tick, whatever else is going on: the rod is only ever in hand to throw. Once a cast's hook has had its
     * flight time (plus a little), switch to the sword - that drops the hook with no durability cost. A rod selected
     * but not thrown within half a second goes away too. This runs on its own, so no other part of the bot cancelling
     * or replacing a cast can ever leave the rod in hand with a hook out.
     */
    fun rodSwitchTick(me: EntityPlayer) {
        val held = me.heldItem?.unlocalizedName?.lowercase() ?: return
        if (!held.contains("rod")) return
        val now = System.currentTimeMillis()
        val cast = Adaptive.lastRodCast
        val selected = Inventory.lastSelectedRodAt
        if (cast > 0L && cast >= selected) {
            val window = hookHoldMs()
            if (now - cast > window) {
                DebugLog.event("rod switch rule: hook time over, to the sword")
                if (Mouse.rClickDown) Mouse.rClickUp()
                Mouse.rodAiming = false
                Mouse.setUsingProjectile(false)
                Inventory.setInvItem("sword")
            }
        } else if (selected > 0L && now - selected > 500L && !Mouse.rodAiming) {
            DebugLog.event("rod switch rule: rod out but not thrown, to the sword")
            Inventory.setInvItem("sword")
        }
    }

    // ---------- hit and back ----------

    @Volatile var hitAndBackUntil = 0L
    @Volatile private var hitsInRow = 0

    /**
     * Stepping back right after our hit. This is the one moment S works: they are being knocked away from us and
     * can't swing for a moment, so walking backwards opens real space. It stops as soon as they are out of reach
     * (~5 blocks), if they are already chasing us again faster than we can back up, or if they hit us (then the
     * counter takes over).
     */
    private var wasHitAndBack = false
    fun consumeHitAndBackEnded(): Boolean {
        val active = System.currentTimeMillis() < hitAndBackUntil
        val ended = wasHitAndBack && !active
        wasHitAndBack = active
        return ended
    }

    fun hitAndBackActive(distance: Float): Boolean {
        val now = System.currentTimeMillis()
        if (now >= hitAndBackUntil) return false
        if (distance >= 5.2f || OpponentModel.outpacesBackpedal() || lastHitTaken > lastSwordHit) {
            hitAndBackUntil = 0L
            return false
        }
        return true
    }

    fun recentlyRodHit(): Boolean = System.currentTimeMillis() - lastRodHit < 600

    /**
     * True if a hit that was just registered was the fishing rod and not the sword.
     */
    fun isRodHit(distance: Float): Boolean {
        val held = DuckDueller.mc.thePlayer?.heldItem?.unlocalizedName?.lowercase() ?: ""
        if (held.contains("rod")) return true
        // a hit with anything else in hand was a sword hit, however recent the last cast was
        return false
    }

    fun setPhase(phase: Int) {
        passivePhase = phase
        phaseStart = System.currentTimeMillis()
    }

    // ---------- gate ----------

    /**
     * The bot doesn't walk into melee until it has landed a rod hit. While the gate is active it holds a distance
     * where the rod hits, strafes and rods. It lets go once a rod hit lands, when a sword combo is going, when the
     * opponent is the one comboing us, and it gives up for a while if the rod just isn't connecting.
     */
    private var gateChangedAt = 0L

    fun gateActive(distance: Float, combo: Int, opponentCombo: Int, hasRod: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val raw = computeGate(distance, combo, opponentCombo, hasRod)
        // a decision to rod or to fight sticks for a moment, otherwise a distance that hovers around a threshold
        // flips the bot between rod and sword every tick and nothing ever gets thrown. real changes of situation
        // (they are comboing us, we are comboing them, no rod) take effect right away.
        val forced = !hasRod || rodAdvantageLive(distance) || (now < meleeLockUntil && distance < theirReach() + 0.1f) || (now < fightUntil && distance < MELEE_EXIT) || inCombo(combo) || (opponentCombo >= 2 && distance < MELEE_EXIT) || inMelee
        var on = raw
        // a decision sticks only for a moment (just enough to stop flickering): slow switching is what let players
        // walk into us while we were still "rodding"
        if (raw != wasGate && !inMelee && now - gateChangedAt < (if (forced) 0 else 60)) {
            on = wasGate
            if (on && gateSince == 0L) gateSince = now
            if (!on) gateSince = 0L
        }
        if (on != wasGate) {
            gateChangedAt = now
            DebugLog.event("rod gate ${if (on) "ON" else "OFF"} ($gateWhy)")
        }
        if (wasGate && !on) gateReleased = true
        if (on) gateOffSince = 0L else if (gateOffSince == 0L) gateOffSince = now
        wasGate = on
        return on
    }

    fun consumeGateReleased(): Boolean {
        val r = gateReleased
        gateReleased = false
        return r
    }

    @Volatile var gateWhy = ""
    @Volatile private var gateOffSince = 0L

    // The one rule that decides rod or sword by distance, with a gap between going in and coming out so a distance
    // hovering around a number can't flip it: inside MELEE_ENTER the bot swings (sword only, no rodding), and it
    // stays swinging until they are further than MELEE_EXIT. Outside that it rods unless it already has the advantage.
    // (the enter distance is nudged by what the loss review learned, the gap to the exit distance stays 1 block)
    // sword reach is 3 blocks: the sword zone starts just inside 3.2 and ends at 3.6, so anyone close but out of
    // reach (3.6+) gets rodded instead of the bot waiting there with the sword
    val MELEE_ENTER: Float get() = theirReach() - 0.1f + LossReview.meleeEnterAdd.toFloat()
    val MELEE_EXIT: Float get() = MELEE_ENTER + 0.4f
    @Volatile var inMelee = false

    fun updateMelee(distance: Float) {
        val was = inMelee
        if (inMelee) {
            if (distance >= MELEE_EXIT) inMelee = false
        } else if (distance <= MELEE_ENTER) {
            inMelee = true
        }
        if (was != inMelee) DebugLog.event("zone -> ${if (inMelee) "MELEE" else "range"} at ${"%.2f".format(distance)}")
    }

    /**
     * One number for who is ahead right now, used to decide between going in (sword) and holding back (rod, strafe,
     * back off). Positive = we have the advantage. Pieces:
     *  +2 / +1  a rod hit from close range landed recently (fresh / still counts)
     *  +1       they are still staggered from a hit (hurt flash running)
     *  +1 / -1  we lead / trail by 2+ hearts
     *  +1 / -1  we are comboing them / they are comboing us
     *  -1       our rod just missed
     *  -1       they hold a rod and are within range to cast it at us while we have nothing going
     */
    @Volatile var advantageScore = 0
    @Volatile var advantageWhy = ""

    /**
     * Who has the upper hand right now, from the things that actually decide a 1.8.9 exchange (health is only a
     * small part of it). Positive = us. Pieces:
     *  +2 / +1  our rod hit landed from close range (fresh / still counts); -2 if they rodded us after it
     *  +1 / -1  they / we are in the knockback of a hit right now (hurt flash): whoever got hit has lost their sprint
     *           and is being pushed away, the other one gets to swing next
     *  +1 / -1  we are sprinting and they aren't / the other way round: a sprint hit deals the big knockback
     *  +1 / -1  we / they are moving into the other one faster: more momentum wins the first hit
     *  +1       they aren't holding a sword (bow, rod, food out): they can't hit back straight away
     *  -1       they are blocking with the sword (our hits do half damage)
     *  +1 / -1  we are comboing them / they are comboing us
     *  -1       our rod just missed
     *  +1 / -1  we lead / trail by 3+ hearts
     */
    fun advantage(combo: Int, opponentCombo: Int): Int {
        val now = System.currentTimeMillis()
        val me = DuckDueller.mc.thePlayer
        val opp = DuckDueller.bot?.opponent()
        var s = 0
        val why = StringBuilder()
        fun add(v: Int, w: String) {
            s += v
            why.append(if (v > 0) "+$v " else "$v ").append(w).append(", ")
        }
        val sinceHit = now - lastCloseRodHit
        val takenAt = OpponentModel.lastRodTaken()
        val rodded = takenAt > lastCloseRodHit && now - takenAt < 1800
        if (rodded) add(-2, "they rodded us")
        else if (lastCloseRodHit > 0 && me != null && opp != null) {
            val dNow = EntityUtils.getDistanceNoY(me, opp)
            if (rodAdvantageLive(dNow)) add(2, "rod hit, still in time to use it")
        }
        if (me != null && opp != null) {
            // only an edge we made counts: they are in the knockback of OUR hit. our own sprint or speed toward them
            // is not an advantage, it's just us pressing W (counting it made the bot think W itself was an advantage)
            val ourHitRecent = now - lastSwordHit < 500 || now - lastRodHit < 600
            if (opp.hurtTime > 0 && ourHitRecent) add(1, "they're in our knockback")
            if (me.hurtTime > 0) add(-1, "we're in knockback")
            // they are the one sprinting in at us with a sword: they will likely get the first hit
            if (opp.isSprinting && OpponentModel.approachSpeed() > 0.2 && (opp.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true)) add(-1, "they're rushing us")
            val dx = opp.posX - me.posX
            val dz = opp.posZ - me.posZ
            val d = sqrt(dx * dx + dz * dz).coerceAtLeast(0.1)
            // height: reach is measured from the eyes to the nearest point of the other box. a player above you is
            // still in your full reach (their box covers your eye height), but you are below theirs, so they have to
            // reach further. and someone knocked into the air can't strafe or sprint-reset until they land
            if (d < 6.0) {
                val up = opp.posY - me.posY
                if (up > 0.3 && !opp.onGround) add(1, "they're in the air (low ground)")
                else if (up < -0.3 && !me.onGround) add(-1, "we're in the air")
            }
            val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
            if (!held.contains("sword") && d < 8.0) add(1, "no sword in their hand")
            if (OpponentModel.blocking) add(-1, "they're blocking")
            val lead = (me.health + me.absorptionAmount) - (opp.health + opp.absorptionAmount)
            if (lead >= 6f) add(1, "health lead") else if (lead <= -6f) add(-1, "behind on health")
        }
        if (combo >= 1) add(1, "our combo")
        if (opponentCombo >= 1) add(-1, "their combo")
        if (missRecently()) add(-1, "rod missed")
        advantageScore = s
        advantageWhy = why.toString().trimEnd(',', ' ')
        return s
    }

    /** advantage needed to go in with the sword instead of rodding: learned per opponent (cautious needs more) */
    fun advantageNeeded(): Int = when (Adaptive.aggression()) { 0 -> 5; 2 -> 3; else -> 4 }

    /** a sword combo is running: we hit them recently and keep hitting */
    fun inCombo(combo: Int): Boolean = combo >= 2 && System.currentTimeMillis() - lastSwordHit < 800

    /**
     * May the bot press in with W and fight? Only with an advantage: a rod hit it can still use, or it is the one
     * winning the exchange right now (it hit them last, recently). Out of fighting range (6+) it may walk. Without
     * that, contact is answered standing: strafe, and swing as they step into reach.
     */
    /**
     * A big health lead: 4+ hearts ahead, or they are at 3 hearts or less while we have at least 3 hearts more. Only
     * then does health alone let the bot press in. Still not carelessly: never while we are on the back foot or they
     * are comboing us, and the rod on their approach and the sword-first check still run first.
     */
    fun bigHpLead(): Boolean {
        val me = DuckDueller.mc.thePlayer ?: return false
        val opp = DuckDueller.bot?.opponent() ?: return false
        val mine = me.health + me.absorptionAmount
        val theirs = opp.health + opp.absorptionAmount
        // much more health than them AND healthy ourselves: 4+ hearts ahead with at least 6 hearts left. them being
        // low means nothing if we are low too (a 1 heart vs 4 hearts "lead" is one combo from losing)
        val big = mine >= 12f && mine - theirs >= 8f
        return big && !inDisadvantage() && opponentComboNow < 1
    }

    // ---------- rod first ----------
    // the current fight was opened by our rod knockback. until that has happened the bot doesn't attack: it rods and
    // holds its distance (it still hits back if they come into its reach). the fight counts as over, and the next one
    // needs its own rod hit, once they have been out of range for a moment or once they turn it around on us
    @Volatile var openedWithRod = false
    private var apartSince = 0L

    // ---------- openings: reading the opponent ----------
    // a clear advantage is not only our rod hit. every tick the opponent is read: standing still / afk, not looking at
    // us, using an item (bow, food: slowed and can't swing), holding the rod instead of the sword, knocked back and
    // flying away from us, slowed down with no sprint, in the air from a hit (can't change direction). any of these,
    // in a range we can get to before it is over, is an opening: the bot goes in and attacks
    @Volatile var openingUntil = 0L
    @Volatile var openingWhy = ""
    private var lastOpeningLog = 0L

    fun openingNow(): Boolean = System.currentTimeMillis() < openingUntil

    private fun readOpening(me: EntityPlayer, opp: EntityPlayer, d: Float): String? {
        if (beingComboed || opponentComboNow >= 1 || inDisadvantage()) return null
        if (System.currentTimeMillis() - lastHitTaken < 800) return null // they just hit us: not an opening
        val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        val aimOff = opponentAimOffset()?.let { abs(it) } ?: 0.0
        val behind = behindOnHp()
        // afk / standing still and not swinging: nothing to fear
        if (OpponentModel.stillTicks() >= 20 && OpponentModel.sinceSwing() > 1500 && d < 14f) return "standing still"
        // drawing a bow / eating: slowed to a crawl, can't swing until they let go
        if (opp.isEating && !held.contains("sword") && d < 9f) return "using an item"
        // behind on health: only the two safe ones above
        if (behind) return null
        // after OUR hit: knocked back and flying away from us, their sprint gone
        if (opp.hurtTime > 4 && OpponentModel.awaySpeed() > 0.12 && d < 7f &&
            (System.currentTimeMillis() - lastSwordHit < 500 || System.currentTimeMillis() - lastRodHit < 500)) return "knocked back"
        // turned right away from us (not a flick of the mouse: it has to last, see openingTick)
        if (aimOff > 100.0 && d < 8f) return "looking away"
        // bow in hand (not drawing) up close: a switch away from the sword. (a rod in hand is not: rodders are dangerous)
        if (held.contains("bow") && d < 5f) return "bow in hand"
        return null
    }

    private var candidateWhy = ""
    private var candidateSince = 0L

    fun openingTick(me: EntityPlayer, opp: EntityPlayer, d: Float) {
        val now = System.currentTimeMillis()
        val why = readOpening(me, opp, d)
        if (why == null) {
            candidateWhy = ""
            candidateSince = 0L
            return
        }
        // it has to last a moment (a few ticks), so one odd reading doesn't send the bot in. a knockback we caused
        // is acted on at once
        if (why != candidateWhy) {
            candidateWhy = why
            candidateSince = now
        }
        val need = when (why) { "knocked back" -> 0L; "looking away" -> 300L; else -> 150L }
        if (now - candidateSince < need) return
        openingUntil = now + 300 // refreshed every tick while it lasts, gone 0.3s after
        if (why != openingWhy || now - lastOpeningLog > 2000) {
            lastOpeningLog = now
            DebugLog.event("OPENING ($why) at ${"%.1f".format(d)}: going in")
        }
        openingWhy = why
    }

    fun engagementTick(rawDistance: Float) {
        val now = System.currentTimeMillis()
        if (rawDistance > theirReach() + 2.5f) {
            if (apartSince == 0L) apartSince = now
            if (openedWithRod && now - apartSince > 700) {
                openedWithRod = false
                DebugLog.event("fight over (apart): next one needs a rod hit first")
            }
        } else {
            apartSince = 0L
        }
        if (openedWithRod && beingComboed) {
            openedWithRod = false
            DebugLog.event("they turned it around: back to rod first")
        }
        // the advantage from one rod hit lasts one exchange, not the rest of the match: once they hit us back, or
        // our sword hasn't landed for a moment, that exchange is over and the next one starts with the rod again
        // (mid-match the players are rarely far enough apart for the "apart" rule above, so the bot used to sword
        // fight for the rest of the game after its first rod hit)
        if (openedWithRod) {
            val lastOurs = maxOf(lastSwordHit, fightOpenedAt, lastCloseRodHit)
            if (lastSwordTakenAt > fightOpenedAt && lastSwordTakenAt > lastSwordHit) {
                openedWithRod = false
                DebugLog.event("exchange over (they hit back): rod again")
            } else if (now - lastOurs > 1200) {
                openedWithRod = false
                DebugLog.event("exchange over (no hit for 1.2s): rod again")
            }
        }
    }
    @Volatile var fightOpenedAt = 0L
    @Volatile var lastSwordTakenAt = 0L

    /**
     * How long after a cast the rod has to stay in hand. Switching items removes the hook on the server, and our
     * switch reaches the server as late as our cast did, so the hook only lives there for as long as we wait. It
     * needs its flight plus a server tick or two (the hook spawns on the tick after the click, the hit is checked on
     * the hook's tick). Switching after flight + 55ms killed most hooks right as they arrived (9% rod hit rate).
     */
    fun hookHoldMs(): Long = (Adaptive.lastCastFlightMs + 100L).coerceIn(200L, 1600L)

    /** a cast of ours may still be flying on the server: switching off the rod now would delete it */
    fun hookProtected(): Boolean {
        val c = Adaptive.lastRodCast
        if (c <= 0L || c < Inventory.lastSelectedRodAt) return false
        return System.currentTimeMillis() - c < hookHoldMs()
    }

    /**
     * The hard rod-first rule, checked on every single attack click: no sword hit goes out unless our rod has opened
     * this fight, or they are hitting us (we always hit back), or we have a big health lead. Modes without a rod
     * (Sumo, Boxing) aren't affected.
     */
    private var lastHeldBackLog = 0L
    fun attackAllowed(): Boolean {
        val now = System.currentTimeMillis()
        if (openedWithRod || rodAdvantageLive(4f) || openingNow()) return true
        if (now - lastHitTaken < 1500 || beingComboed) return true
        if (bigHpLead()) return true
        val me = DuckDueller.mc.thePlayer ?: return true
        // they are close enough to hit us: always defend. rod first is about how a fight starts (the rod goes out
        // as they come in, see closeRodReady), not about letting them hit a bot that won't swing
        val opp = DuckDueller.bot?.opponent()
        if (opp != null && EntityUtils.getDistanceNoY(me, opp) <= theirReach() + 0.3f) return true
        val hasRod = (0..8).any { me.inventory.getStackInSlot(it)?.unlocalizedName?.lowercase()?.contains("rod") == true }
        if (!hasRod) return true
        if (now - lastHeldBackLog > 1000) {
            lastHeldBackLog = now
            DebugLog.event("swing held back: no rod hit yet this fight")
        }
        return false
    }

    // a cast that is meant to go out up close (rod first, close rod, combo breaker): the "they are in melee, abort"
    // check right before the click must not cancel it, only a hit on us that very moment does
    @Volatile var deliberateCastUntil = 0L
    fun markDeliberateCast() { deliberateCastUntil = System.currentTimeMillis() + 500 }

    /**
     * The rod can go out right now as they come into close range, before the sword: no hook out, no cast going, the
     * last cast long enough ago, and they haven't just hit us (then we fight back first).
     */
    fun closeRodReady(me: EntityPlayer, rawDistance: Float): Boolean {
        val now = System.currentTimeMillis()
        if (openedWithRod || rodAdvantageLive(rawDistance)) return false
        // a rod lands from point blank too (the hook only needs a tick to get there)
        if (rawDistance < 1.3f || rawDistance > theirReach() + 2.0f) return false
        if (me.fishEntity != null || Mouse.rodAiming || Mouse.isUsingProjectile() || Mouse.rClickDown) return false
        // after their hit we have time: for about half a second their next hit can't hurt us, so from about 5 ticks
        // into the knockback (none of it on the knockback tick itself) the rod can go back at them
        if (now - Adaptive.lastRodCast < 350 || me.hurtTime > 5) return false
        // they are charging in: the throw (switch, aim, half a ping, flight) has to land before they are in reach,
        // otherwise the bot stands there holding the rod and takes the hit. too late -> the sword (DEFEND) instead
        val approach = OpponentModel.approachSpeed()
        if (approach > 0.12 && rawDistance > theirReach()) {
            val throwTicks = 2.0 + pingTicks() * 0.5 + rawDistance / 1.3
            if ((rawDistance - theirReach()) / approach < throwTicks) return false
        }
        // inside their reach the rod is only safe when they can't hurt us for the next few ticks: we were just hit
        // (hurtTime 5..1: about 5 more ticks of hit immunity), or they can't swing right now (no sword in hand,
        // drawing / eating, looking away). otherwise holding the rod in their reach just hands them a free hit
        if (rawDistance <= theirReach()) {
            val opp = DuckDueller.bot?.opponent() ?: return false
            val oppSword = opp.heldItem?.unlocalizedName?.lowercase()?.contains("sword") == true
            val immune = me.hurtTime in 1..5
            val theyCantSwing = !oppSword || opp.isEating || !opponentAimedAtUs()
            if (!immune && !theyCantSwing) return false
        }
        return (0..8).any { me.inventory.getStackInSlot(it)?.unlocalizedName?.lowercase()?.contains("rod") == true }
    }

    /** we have less health than them (by a heart or more): play it even safer */
    fun behindOnHp(): Boolean {
        val me = DuckDueller.mc.thePlayer ?: return false
        val opp = DuckDueller.bot?.opponent() ?: return false
        // 2 hearts or more: one hit's difference is normal mid-match, and holding back for it made the bot sit back
        // for half of every game
        return me.health + me.absorptionAmount <= opp.health + opp.absorptionAmount - 4f
    }

    fun mayPush(distance: Float, combo: Int): Boolean {
        val now = System.currentTimeMillis()
        if (hitAndBackActive(distance)) return false
        // far apart: walking up is fine (the rod gate handles rod range). "far" is measured from their real reach:
        // a fixed 6 let the bot walk in and swing without a rod hit wherever the lag reach was over 6
        if (distance > maxOf(6f, theirReach() + 2.5f)) return true
        if (rodAdvantageLive(distance)) return true
        if (openingNow()) return true
        if (bigHpLead() && !underAttack(distance)) return true
        // low on health: no pressing on just because we hit last, only a rod hit we can use sends us in
        val me = DuckDueller.mc.thePlayer
        if (me != null && me.health + me.absorptionAmount <= 8f) return false
        // keep a combo going only in a fight our rod opened, and never when we are behind on health (then only a
        // fresh rod hit sends us in)
        if (!openedWithRod || behindOnHp()) return false
        return combo >= 1 && now - lastSwordHit < 700 && lastSwordHit > lastHitTaken
    }

    /**
     * Jump so that the bot is falling as it reaches them: a hit while falling is a critical hit (150% damage), and
     * sprint jumping is also the fastest way in, which wins the first hit. A jump takes about 12 ticks and falls
     * for the second half of it, so it goes when they are about 8 ticks of closing speed outside reach.
     */
    fun critJumpNow(me: EntityPlayer, distance: Float): Boolean {
        val now = System.currentTimeMillis()
        if (!me.onGround || now < forceJumpUntil) return false
        // only on a real crit opening: they are stunned by our rod hit or still in the knockback of our sword hit, so
        // they can't punish us for being in the air
        val opening = rodAdvantageLive(distance) || now - lastSwordHit < 500
        if (!opening) return false
        val closing = OpponentModel.closingRate().coerceIn(0.2, 0.7)
        val trigger = (3.0 + closing * 8.0).toFloat().coerceIn(3.6f, 6.5f)
        return abs(distance - trigger) <= 0.35f
    }

    private fun computeGate(distance: Float, combo: Int, opponentCombo: Int, hasRod: Boolean): Boolean {
        val now = System.currentTimeMillis()
        fun off(why: String): Boolean {
            gateSince = 0L
            gateWhy = why
            return false
        }
        val adv = advantage(combo, opponentCombo) // every tick, also while in melee, other code reads it
        if (!hasRod) return off("no rod in hotbar")
        if (now < gateGiveUpUntil) return off("gave up for a moment")
        // fighting back after being hit: stay on the sword for a moment
        // (only while they are actually close: a lock left over from a moment ago must not send the bot rushing in)
        if (now < meleeLockUntil && distance < theirReach() + 0.1f) return off("fighting back")
        // right on top of them the rod can't be aimed, and the hook needs room: just fight
        // (the melee zone is updated by the rod gate tick from the real distance, not the predicted one passed here)
        if (inMelee) return off("melee range, swinging")
        // the rod keeps missing: fight while they are close, but keep rodding as soon as they are out of reach
        if (now < fightUntil && distance < MELEE_EXIT) return off("rod keeps missing, fighting")
        // got a close rod hit (or are trading sword hits): time to go in. this only lasts a moment (how long is
        // learned), if they get away from the combo the gate comes back and the bot rods again
        // an advantage is used, not held on to: after a stretch of sword-only play with no combo going, rod again
        val swordOnlyTooLong = gateOffSince > 0L && now - gateOffSince > LossReview.swordPhaseMs.toLong() && combo < 2 && distance > MELEE_EXIT
        // a rod hit from close range landed: go in now, while they are knocked back with their sprint gone
        if (rodAdvantageLive(distance)) return off("rod hit landed, going in")
        if (openingNow()) return off("opening: $openingWhy")
        // a big health lead: inside 5 blocks go for it with the sword (outside that the rod keeps going)
        if (bigHpLead() && distance < 5.0f) return off("big health lead, going in")
        // a sword combo is running: keep it going, the rod would only break it
        // (only in a fight our rod opened: a combo that started without one goes back to the rod, which gives the
        // rod knockback first and then the bot goes in)
        if (inCombo(combo) && distance < 6f && openedWithRod) return off("in a combo")
        // rod first, always: no going in on anything but a rod hit. the only exception is an opening where they
        // can't fight back at all (drawing a bow / eating right in front of us), and even then only point blank
        // they are comboing us right on top of us: hit back. once we are knocked out of reach, the rod is the combo breaker
        if (opponentCombo >= 2 && distance < MELEE_EXIT) return off("they are comboing")
        // beyond what a hook can reach, just run in
        if (distance > 18f) return off("too far (${distance.toInt()})")
        if (gateSince == 0L) gateSince = now
        gateWhy = "rodding"
        return true
    }

    /**
     * Right after a rod hit (or any clear advantage) the opponent is off balance and being knocked back: sprint in,
     * hop to keep the speed, and swing as soon as they are in reach. Waiting around here gives the advantage back.
     * The same when they have left themselves open (see [punishWindow]).
     */
    fun chargeNow(distance: Float): Boolean {
        if (distance <= MELEE_ENTER || distance >= 10f || underAttack(distance)) return false
        if (inDisadvantage()) return false // on the back foot: no running in, reset first
        // passive: only a rod hit we can still use, an opening, or a big health lead sends the bot in
        return rodAdvantageLive(distance) || openingNow() || (bigHpLead() && distance < 5.5f)
    }

    @Volatile var punishWhy = ""

    /**
     * When to go in with the sword without waiting for a rod hit. In 1.8.9 the player who arrives with more speed
     * gets the first hit, and the first hit's knockback is what starts a combo. So the sword is right when they can't
     * meet us at full speed with a sword of their own:
     *  - drawing a bow: using an item slows them to a crawl and they can't swing until they let go
     *  - eating or drinking (gap, potion): same, and a hit doesn't cancel it for free
     *  - their rod is out: they are holding the rod, not the sword, and their cast is spent
     *  - turned away from us (running, looking for something): they can't hit back straight away
     *  - nearly dead (3 hearts or less) while we are healthier: finish it before they get away to heal
     *  - we lead by 3+ hearts and they aren't comboing us: trading is in our favour
     * Never while they are comboing us, and never into a player blocking with the sword unless they are slowed.
     */
    fun punishWindow(distance: Float): Boolean {
        val me = DuckDueller.mc.thePlayer
        val opp = DuckDueller.bot?.opponent()
        if (me == null || opp == null || distance > 9f || underAttack(distance)) {
            punishWhy = ""
            return false
        }
        val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        val using = opp.isEating // other players: "using an item" (bow draw, eating, drinking, blocking)
        val myHp = me.health + me.absorptionAmount
        val theirHp = opp.health + opp.absorptionAmount
        val want = Math.toDegrees(atan2(me.posZ - opp.posZ, me.posX - opp.posX)) - 90.0
        val turnedAway = abs(MathHelper.wrapAngleTo180_double(want - opp.rotationYaw)) > 110.0
        // how readily it goes in is learned per opponent: cautious only takes the safe openings, aggressive also
        // takes smaller health leads and plain trades when they come in without a rod advantage
        val aggro = Adaptive.aggression()
        val finishHp = when (aggro) { 0 -> 4f; 2 -> 8f; else -> 6f }
        val awayRange = if (aggro == 2) 7f else 6f
        val reasons = ArrayList<String>()
        if (using && held.contains("bow")) reasons.add("drawing bow")
        if (using && !held.contains("sword") && !held.contains("bow")) reasons.add("eating/drinking")
        if (OpponentModel.theirHookOut && !held.contains("sword") && distance < 6.5f) reasons.add("their rod is out")
        if (!OpponentModel.blocking) {
            if (turnedAway && distance < awayRange) reasons.add("turned away")
            if (theirHp <= finishHp && myHp >= 12f && myHp >= theirHp + 8f && distance < 7f) reasons.add("finish them")
            // aggressive: a plain trade is fine as long as they aren't the one comboing and we aren't behind
        }
        // skip reasons that keep going badly against this opponent
        punishWhy = reasons.firstOrNull { Adaptive.punishAllowed(it) } ?: ""
        return punishWhy.isNotEmpty()
    }

    // their current hit streak on us, kept in step by the bot
    @Volatile var opponentComboNow = 0

    /**
     * Eat the golden apple when it is safe: low health, they are far away and not on top of us, not mid-fight
     */
    fun gapNow(hp: Float, distance: Float, opponentCombo: Int, combo: Int, sinceLastGap: Long): Boolean =
        hp <= 11f && distance >= 8f && opponentCombo < 1 && combo < 1 && sinceLastGap > 6000L && !OpponentModel.rodOut

    // ---------- movement awareness ----------

    /**
     * Which way to strafe to stay away from an edge: 1 = go right (there is an edge on the left), -1 = go left,
     * 0 = no edge close by
     */
    // ---------- walls, drops and the border ----------
    // free space (blocks, up to 3) behind us and to each side, relative to where we face (we face the opponent).
    // blocked = a wall at body height, a drop of more than ~1.5 blocks, or the world border
    @Volatile var spaceBehind = 5.0
    @Volatile var spaceLeft = 5.0
    @Volatile var spaceRight = 5.0
    @Volatile var spaceBackLeft = 5.0
    @Volatile var spaceBackRight = 5.0
    private var lastWallLog = 0L

    private fun freeAlong(p: EntityPlayer, ux: Double, uz: Double, maxDist: Double): Double {
        val w = DuckDueller.mc.theWorld ?: return maxDist
        var d = 0.5
        while (d <= maxDist) {
            val ox = ux * d
            val oz = uz * d
            if (w.getCollidingBoundingBoxes(p, p.entityBoundingBox.offset(ox, 0.05, oz)).isNotEmpty()) return d - 0.5
            if (w.getCollidingBoundingBoxes(p, p.entityBoundingBox.offset(ox, -1.6, oz)).isEmpty()) return d - 0.5
            if (w.worldBorder.getClosestDistance(p.posX + ox, p.posZ + oz) < 0.6) return d - 0.5
            d += 0.5
        }
        return maxDist
    }

    /** too little room behind (straight back, or diagonally back the way we are strafing): no walking backwards */
    fun backBlocked(): Boolean {
        if (spaceBehind < 2.0) return true
        if (Movement.left() && spaceBackLeft < 1.5) return true
        if (Movement.right() && spaceBackRight < 1.5) return true
        return false
    }
    /** getting near a wall / edge behind us: work our way out sideways toward open space, don't hold back here */
    fun cornered(): Boolean = spaceBehind < 3.0

    fun wallTick(me: EntityPlayer) {
        try {
            val yaw = Math.toRadians(me.rotationYaw.toDouble())
            val fx = -sin(yaw)
            val fz = cos(yaw)
            val rx = -cos(yaw)
            val rz = -sin(yaw)
            spaceBehind = freeAlong(me, -fx, -fz, 5.0)
            spaceRight = freeAlong(me, rx, rz, 5.0)
            spaceLeft = freeAlong(me, -rx, -rz, 5.0)
            val d = 0.70710678
            spaceBackRight = freeAlong(me, (-fx + rx) * d, (-fz + rz) * d, 5.0)
            spaceBackLeft = freeAlong(me, (-fx - rx) * d, (-fz - rz) * d, 5.0)
        } catch (e: Exception) {
            spaceBehind = 5.0; spaceLeft = 5.0; spaceRight = 5.0; spaceBackLeft = 5.0; spaceBackRight = 5.0
        }
        if (backBlocked() && Movement.backward()) {
            Movement.stopBackward()
            val now = System.currentTimeMillis()
            if (now - lastWallLog > 1500) {
                lastWallLog = now
                DebugLog.event("back to the wall/edge (${"%.1f".format(spaceBehind)} behind): sliding out to the ${if (spaceLeft > spaceRight) "left" else "right"}")
            }
        }
    }

    fun edgeBias(): Int {
        val p = DuckDueller.mc.thePlayer ?: return 0
        if (DuckDueller.mc.theWorld == null) return 0
        // getting cornered: strafe out toward the side with more room, and keep going that way until there is room
        // behind again (backing into a wall leaves only one way to go: straight into their combo)
        if (cornered() && abs(spaceLeft - spaceRight) >= 0.5) return if (spaceRight > spaceLeft) 1 else -1
        // a wall or drop beside us (or diagonally behind on that side): don't strafe into it
        if ((spaceLeft < 1.2 || spaceBackLeft < 1.0) && spaceRight >= 1.5) return 1
        if ((spaceRight < 1.2 || spaceBackRight < 1.0) && spaceLeft >= 1.5) return -1
        return try {
            val left = WorldUtils.airOnLeft(p, 2f)
            val right = WorldUtils.airOnRight(p, 2f)
            if (left && !right) 1 else if (right && !left) -1 else 0
        } catch (e: Exception) {
            0
        }
    }

    /**
     * Is the opponent looking at us right now? Then changing direction quickly matters more.
     */
    /**
     * How far their crosshair is off us, in degrees, signed: above 0 means they would have to turn right to look at
     * us (we are on their right). Null without an opponent.
     */
    fun opponentAimOffset(): Double? {
        val p = DuckDueller.mc.thePlayer ?: return null
        val o = DuckDueller.bot?.opponent() ?: return null
        val want = Math.toDegrees(atan2(p.posZ - o.posZ, p.posX - o.posX)) - 90.0
        return MathHelper.wrapAngleTo180_double(want - o.rotationYaw)
    }

    fun opponentAimedAtUs(): Boolean {
        val p = DuckDueller.mc.thePlayer ?: return false
        val o = DuckDueller.bot?.opponent() ?: return false
        val want = Math.toDegrees(atan2(p.posZ - o.posZ, p.posX - o.posX)) - 90.0
        return abs(MathHelper.wrapAngleTo180_double(want - o.rotationYaw)) < 12.0
    }

    // ---------- jumping ----------

    /**
     * Call every tick while playing. Looks where the player is actually heading (so it also works while strafing)
     * and jumps when there is something in the way that is taller than a step but low enough to jump onto.
     */
    fun stepJumpTick() {
        val mc = DuckDueller.mc
        val player = mc.thePlayer ?: return
        val world = mc.theWorld ?: return
        if (!player.onGround) return
        // being knocked back: the "heading" below would be the knockback, and a jump now is a jump reset in all but
        // name (it fired even with the jump reset switched off)
        if (player.hurtTime > 0) return

        val now = System.currentTimeMillis()
        if (now - lastStepJump < 250) return

        var dx = player.posX - player.prevPosX
        var dz = player.posZ - player.prevPosZ
        val speed = sqrt(dx * dx + dz * dz)
        if (speed > 0.03) {
            dx /= speed
            dz /= speed
        } else if (Movement.forward() || Movement.backward()) {
            // standing against something while trying to walk: use the look direction
            val yaw = Math.toRadians(player.rotationYaw.toDouble())
            val sign = if (Movement.forward() && !Movement.backward()) 1.0 else -1.0
            dx = -sin(yaw) * sign
            dz = cos(yaw) * sign
        } else {
            return
        }

        val box = player.entityBoundingBox
        // look further ahead the faster we go, a sprint covers a lot of ground before the jump gets going
        val ahead = if (speed > 0.2) 0.95 else 0.55

        // anything taller than a normal step (0.6) in the way?
        val inWay = world.getCollidingBoundingBoxes(player, box.offset(dx * ahead, 0.62, dz * ahead))
        if (inWay.isEmpty()) return

        // and is there room to get on top of it? (a full jump clears about 1.25 blocks)
        val room = world.getCollidingBoundingBoxes(player, box.offset(dx * 0.5, 1.0, dz * 0.5))
        if (!room.isEmpty()) return

        lastStepJump = now
        forceJumpUntil = now + 230
        Movement.startJumping()
        TimeUtils.setTimeout(fun () {
            Movement.stopJumping()
        }, 240)
    }

}
