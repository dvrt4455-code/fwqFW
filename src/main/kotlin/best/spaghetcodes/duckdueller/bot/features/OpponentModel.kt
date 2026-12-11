package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Movement
import net.minecraft.client.Minecraft
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.entity.projectile.EntityFishHook
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * A live read on what the opponent is doing right now, refreshed every tick. The rest of the bot asks it how to
 * adjust: rod from further out when they run, strafe harder when they have a rod out, hold strafes longer when they
 * stand still, and so on. This is the fast, within-a-fight half of the adaptivity; [Adaptive] is the slow half that
 * learns across fights.
 */
object OpponentModel {
    /** away-from-us speed (blocks/tick), smoothed. Positive = they are backing off or running */
    private var radial = 0.0
    private var speed = 0.0
    private val seenHooks = HashSet<Int>()
    private var lastSwordSwing = 0L
    private var oppHoldsSword = false
    private var lastLatSign = 0
    // how many ticks the current sideways run has lasted, and how long their runs usually last (a strafer who holds A
    // for 8 ticks and then flips is predictable: keep leading while the run is young, stop leading when it is old)
    private var latRun = 0
    private var avgHold = 10.0
    var lateralSpeedNow = 0.0
    private val flips = ArrayDeque<Long>()
    // strafe pattern: the last few run lengths (ticks between A/D flips), their sideways speed while running, and
    // where they have been over the last two seconds (world x/z), to find the middle and the width of their strafe
    private val holds = ArrayDeque<Int>()
    private var strafeSpeed = 0.0
    private val trail = ArrayDeque<DoubleArray>()
    var lastStrafeMode = "-"
    private var latVel = 0.0
    private var stillTicks = 0

    // ---- getting rodded ----
    private val rodsTakenAt = ArrayDeque<Long>()
    private var lastHookNear = 0L
    private var prevMyHurt = 0
    private var wasIncoming = false
    private var lastDodge = 0L
    // how often each opponent has rodded us this session, so the next fight against them starts prepared
    private val rodderCount = HashMap<String, Int>()
    private var currentName = ""

    var rodsTaken = 0
        private set
    var incomingHook = false
    private var hookAwayX = 0.0
    private var hookAwayZ = 0.0

    /** their rod hook is out right now: they are holding a rod, not a sword, and have used their cast */
    @Volatile var theirHookOut = false
        private set

    // ---- movement prediction for the rod ----
    private var smoothVx = 0.0
    private var smoothVz = 0.0
    private var lastUx = 0.0
    private var lastUz = 1.0
    private var samples = 0

    private var prevDist = -1.0
    private var distRate = 0.0 // blocks per tick, negative = closing

    // they are in the air right now (a jump, a sprint jump in, knockback)
    @Volatile var airborne = false

    /** a sprint jump toward us: covers about 4 blocks in one jump and can't change direction until it lands */
    fun jumpingIn(): Boolean = airborne && -radial > 0.12

    var fleeing = false
        private set
    var standing = false
        private set
    var strafeRate = 0.0 // direction changes per second
        private set
    var rodOut = false
        private set
    var blocking = false
        private set

    fun reset() {
        radial = 0.0
        speed = 0.0
        seenHooks.clear()
        lastSwordSwing = 0L
        oppHoldsSword = false
        lastLatSign = 0
        latRun = 0
        avgHold = 10.0
        lateralSpeedNow = 0.0
        flips.clear()
        holds.clear()
        strafeSpeed = 0.0
        trail.clear()
        lastStrafeMode = "-"
        trueInit = false
        latVel = 0.0
        strafeHitOdds = -1.0
        stillTicks = 0
        fleeing = false
        standing = false
        strafeRate = 0.0
        rodOut = false
        blocking = false
        groundY = 0.0
        airborne = false
        rodsTakenAt.clear()
        smoothVx = 0.0
        smoothVz = 0.0
        samples = 0
        prevDist = -1.0
        distRate = 0.0
        lastHookNear = 0L
        prevMyHurt = 0
        wasIncoming = false
        rodsTaken = 0
        incomingHook = false
    }

    /**
     * The distance to judge melee decisions by: when the gap is closing, where it will be about 5 ticks from now
     * (a cast takes about that long), otherwise the real distance.
     */
    fun effectiveDistance(distance: Float): Float {
        if (distRate >= 0.0 || samples < 4) return distance
        val ticks = if (distRate < -0.3) 8.0 else 5.0 // a jump sprint closes in fast, look further ahead
        return (distance + distRate * ticks).toFloat().coerceAtLeast(0f).coerceAtMost(distance)
    }

    // the height they last stood at, so a jump can be followed down to where they will land
    @Volatile var groundY = 0.0

    /**
     * Where their feet will be in [ticks] ticks. On the ground that is where they are; in the air (a jump, a sprint
     * jump, knockback) a player moves by their vertical speed, which then loses 0.08 to gravity and 2% to drag every
     * tick, until they land back on the height they jumped from.
     */
    fun predictY(opp: EntityPlayer, ticks: Double): Double {
        if (opp.onGround || ticks <= 0.0) return opp.posY
        var y = opp.posY
        var vy = (opp.posY - opp.prevPosY).coerceIn(-1.0, 0.6)
        var t = 0.0
        while (t < ticks) {
            vy = (vy - 0.08) * 0.98
            y += vy
            if (vy < 0 && y <= groundY) return groundY
            t += 1.0
        }
        return y
    }

    /** their overall speed, blocks per tick (smoothed) */
    fun speed(): Double = speed

    /** how fast they are moving toward us, blocks per tick (sprint is about 0.28, sprint jumping about 0.36) */
    fun approachSpeed(): Double = -radial

    /** how fast the distance between us is shrinking, blocks per tick (both players' movement), 0 if it isn't */
    fun closingRate(): Double = if (samples < 4) 0.0 else (-distRate).coerceAtLeast(0.0)

    /**
     * Backing off with S only works if they aren't coming after us. Walking backwards can't sprint: it is 4.3
     * blocks/s (0.216 per tick), and with a strafe held as well only about 0.15 per tick of that goes straight back.
     * A sprinting player comes in at 0.28, so once they are chasing at more than that, S just hands them the first
     * hit. The space has to come from knockback (rod, sword) instead.
     */
    fun outpacesBackpedal(): Boolean = samples >= 4 && -radial > 0.15

    /** their hook was next to us a moment ago (so a hit we just took was probably the rod) */
    /**
     * They are fighting with a sword right now: swinging it, or sprinting at us with it out and about to arrive.
     * Rodding then only gives them a free hit, the answer is to fight.
     */
    fun engaging(distance: Float): Boolean {
        if (!oppHoldsSword || distance >= 6.0f) return false
        val now = System.currentTimeMillis()
        return now - lastSwordSwing < 700 || (distRate < -0.25 && distance < 5.0f)
    }

    fun lastRodTaken(): Long = rodsTakenAt.lastOrNull() ?: 0L

    /** they swung their sword within the last [ms] milliseconds */
    fun swungRecently(ms: Long): Boolean = System.currentTimeMillis() - lastSwordSwing < ms

    fun hookJustHit(): Boolean = System.currentTimeMillis() - lastHookNear < 450

    /** true once this opponent has landed a couple of rod hits on us, in this fight or earlier ones this session */
    fun isRodder(): Boolean = rodsTaken >= 2 || (rodderCount[currentName] ?: 0) >= 4

    /** the rod we throw back / how much closer to stand to stop them rodding for free */
    fun closeInDelta(): Float = if (isRodder()) -0.6f else 0f

    private fun trackRods(me: EntityPlayer, opp: EntityPlayer, now: Long) {
        currentName = opp.name ?: ""
        var near = false
        var incoming = false
        var anyHook = false
        val w = Minecraft.getMinecraft().theWorld
        if (w != null) {
            for (e in ArrayList(w.loadedEntityList)) {
                if (e is EntityFishHook && e.angler === opp) {
                    anyHook = true
                    if (seenHooks.add(e.entityId)) LossReview.opponentCast()
                    val d = e.getDistanceToEntity(me)
                    if (d < 3.0f) near = true
                    if (d < 14f && e.caughtEntity == null) {
                        val dot = e.motionX * (me.posX - e.posX) + e.motionZ * (me.posZ - e.posZ)
                        if (dot > 0 && sqrt(e.motionX * e.motionX + e.motionZ * e.motionZ) > 0.3) {
                            incoming = true
                            // which side of the hook's path we are on: dodge further to that side, never across it
                            val side = e.motionX * (me.posZ - e.posZ) - e.motionZ * (me.posX - e.posX)
                            hookAwayX = if (side >= 0) -e.motionZ else e.motionZ
                            hookAwayZ = if (side >= 0) e.motionX else -e.motionX
                        }
                    }
                }
            }
        }
        if (near) lastHookNear = now

        // we just got hurt with their hook next to us: that was a rod hit
        if (me.hurtTime > prevMyHurt && me.hurtTime >= 8 && now - lastHookNear < 400) {
            rodsTakenAt.addLast(now)
            val cur = Combat.currentDir()
            Combat.dodgeTo(if (cur != 0) -cur else if (Math.random() < 0.5) 1 else -1, 260)
            LossReview.rodded()
            rodderCount[currentName] = (rodderCount[currentName] ?: 0) + 1
        }
        prevMyHurt = me.hurtTime
        while (rodsTakenAt.isNotEmpty() && now - rodsTakenAt.first() > 12000) rodsTakenAt.removeFirst()
        rodsTaken = rodsTakenAt.size

        // their hook is flying at us: change direction and hop so it doesn't land where we were heading
        incomingHook = incoming
        theirHookOut = anyHook
        if (incoming && !wasIncoming && now - lastDodge > 700) {
            lastDodge = now
            // step to the side away from the hook's path (A/D relative to where we face), plus a step back if they
            // aren't chasing. never toward them: that's walking into their follow up
            val yaw = Math.toRadians(me.rotationYaw.toDouble())
            val rightX = -kotlin.math.cos(yaw)
            val rightZ = -kotlin.math.sin(yaw)
            val dir = if (hookAwayX * rightX + hookAwayZ * rightZ > 0) 1 else -1
            Combat.dodgeTo(dir, 350)
            Movement.stopForward()
            if (!outpacesBackpedal()) Combat.sTap(200)
        }
        wasIncoming = incoming
    }


    // where the server last said they are (Entity.serverPos, in 1/32 blocks). other players are drawn smoothed over
    // 3 ticks, so posX trails this by 1-2 ticks; a turn shows up here that much sooner. the server sends player
    // positions every 2 ticks, so the speed is worked out per update over the ticks it covers
    @Volatile var trueX = 0.0
    @Volatile var trueZ = 0.0
    private var trueInit = false
    private var tickNo = 0
    private var lastTrueTick = 0
    private var trueVx = 0.0
    private var trueVz = 0.0

    private fun updateTrue(opp: EntityPlayer) {
        tickNo++
        val tx = opp.serverPosX / 32.0
        val tz = opp.serverPosZ / 32.0
        if (!trueInit || abs(tx - opp.posX) > 4.0 || abs(tz - opp.posZ) > 4.0) {
            // first sample, or something odd (a teleport): start over from here
            trueInit = true
            trueX = tx; trueZ = tz
            trueVx = opp.posX - opp.prevPosX; trueVz = opp.posZ - opp.prevPosZ
            lastTrueTick = tickNo
            return
        }
        if (tx != trueX || tz != trueZ) {
            val n = (tickNo - lastTrueTick).coerceIn(1, 4)
            trueVx = ((tx - trueX) / n).coerceIn(-0.6, 0.6)
            trueVz = ((tz - trueZ) / n).coerceIn(-0.6, 0.6)
            trueX = tx; trueZ = tz
            lastTrueTick = tickNo
        } else if (tickNo - lastTrueTick > 3) {
            trueVx = 0.0; trueVz = 0.0 // no update for a while: they stopped
        }
    }

    fun tick(me: EntityPlayer, opp: EntityPlayer) {
        val now = System.currentTimeMillis()
        updateTrue(opp)
        val mx = trueVx
        val mz = trueVz
        val ux = me.posX - trueX
        val uz = me.posZ - trueZ
        val dist = max(sqrt(ux * ux + uz * uz), 0.1)

        // smoothed velocity, a single tick of movement is too noisy to aim with
        smoothVx = smoothVx * 0.55 + mx.coerceIn(-0.4, 0.4) * 0.45
        smoothVz = smoothVz * 0.55 + mz.coerceIn(-0.4, 0.4) * 0.45
        lastUx = ux / dist
        lastUz = uz / dist
        samples++
        if (prevDist >= 0) distRate = distRate * 0.5 + (dist - prevDist) * 0.5
        prevDist = dist

        // component of their movement pointing away from us
        val away = -(mx * ux + mz * uz) / dist
        radial = radial * 0.8 + away * 0.2
        speed = speed * 0.8 + sqrt(mx * mx + mz * mz) * 0.2
        fleeing = radial > 0.12 && dist > 3.5

        // sideways movement relative to us, counting direction changes over the last two seconds
        val lat = (mx * uz - mz * ux) / dist
        val sign = if (lat > 0.03) 1 else if (lat < -0.03) -1 else 0
        if (sign != 0) {
            if (lastLatSign != 0 && sign != lastLatSign) {
                flips.addLast(now)
                if (latRun >= 2) {
                    avgHold = (avgHold * 0.7 + latRun * 0.3).coerceIn(4.0, 30.0)
                    holds.addLast(latRun.coerceAtMost(40))
                    while (holds.size > 6) holds.removeFirst()
                }
                latRun = 0
            } else {
                latRun++
            }
            lastLatSign = sign
        }
        while (flips.isNotEmpty() && now - flips.first() > 2000) flips.removeFirst()
        strafeRate = flips.size / 2.0
        if (sign != 0) strafeSpeed = strafeSpeed * 0.8 + abs(lat).coerceAtMost(0.4) * 0.2
        latVel = latVel * 0.3 + lat.coerceIn(-0.4, 0.4) * 0.7
        // a run that has gone on far longer than their usual ones means they stopped strafing: forget the old pattern
        if (latRun > 30) holds.clear()
        trail.addLast(doubleArrayOf(trueX, trueZ))
        while (trail.size > 40) trail.removeFirst()

        stillTicks = if (abs(mx) + abs(mz) < 0.02) stillTicks + 1 else 0
        standing = stillTicks >= 12

        if (opp.onGround) groundY = opp.posY
        airborne = !opp.onGround
        val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        rodOut = held.contains("rod")
        if (rodOut || theirHookOut) lastRodSeenAt = now
        oppHoldsSword = held.contains("sword")
        if (oppHoldsSword && opp.isSwingInProgress) lastSwordSwing = now
        blocking = opp.isBlocking
        LossReview.observe(held.contains("bow") && opp.isEating, blocking, fleeing)

        trackRods(me, opp, now)
    }

    /**
     * Where the opponent is heading, as a velocity (blocks/tick) to lead the rod with. Movement toward or away from
     * us is led fully (the hook is flying that way too, so it is easy to predict), but sideways movement is damped by
     * how often they change direction: a player who flips A/D every half second is probably about to reverse, so
     * leading him by the full flight time throws the hook into empty space behind him.
     */
    /** they haven't swung their sword for this long (ms) */
    fun sinceSwing(): Long = if (lastSwordSwing == 0L) 99999L else System.currentTimeMillis() - lastSwordSwing
    /** how long they have stood (nearly) still, in ticks */
    fun stillTicks(): Int = stillTicks
    /** moving away from us right now (blocks/tick, smoothed) */
    fun awaySpeed(): Double = radial

    /** when they last had the rod in hand or a hook out */
    @Volatile var lastRodSeenAt = 0L
    fun rodRecently(ms: Long): Boolean = System.currentTimeMillis() - lastRodSeenAt < ms

    fun runInfo(): String = "run=$latRun/${"%.0f".format(avgHold)} lat=${"%.2f".format(lateralSpeedNow)} $lastStrafeMode"

    /**
     * Where a strafing player will be, sideways, [ticks] ticks from what we see now, as a world x/z offset from where
     * he is. Null when he isn't strafing back and forth (then the plain velocity lead is right).
     *
     * Leading a strafer by his speed times the hook's flight throws it where he would be if he never turned, but with
     * 150-200ms ping the lead is 12-16 ticks and most strafers turn every 5-10. So: play his A/D pattern forward
     * (finish this run, turn, run his usual length, turn...) to get where he should be. Each turn we have to guess
     * adds doubt (his runs aren't all the same length), and the more doubt, the more the aim moves to the middle of
     * the strip he has been strafing over, which is where he spends the most time. Never aims outside that strip.
     */
    fun strafeOffset(ticks: Double): DoubleArray? {
        if (samples < 8 || standing || holds.size < 2 || strafeRate < 1.0 || lastLatSign == 0 || trail.size < 10) {
            lastStrafeMode = "lin"
            strafeHitOdds = -1.0
            return null
        }
        val lx = lastUz  // sideways axis, the same one lat is measured along
        val lz = -lastUx
        val vmax = strafeSpeed.coerceIn(0.05, 0.35)

        // every way his next runs could go, from the run lengths he has actually used: this run ends like one of
        // them, the runs after like one of them. each is played forward tick by tick with real ground momentum
        // (a turn takes a few ticks to come to full speed the other way, it isn't instant)
        val ends = ArrayList<Double>()
        for (hj in holds) {
            val rem = (hj - latRun).toDouble().coerceAtLeast(0.5)
            for (hi in holds) ends.add(playStrafe(rem, hi.toDouble().coerceAtLeast(2.0), vmax, ticks))
        }

        // the strip he strafes over, relative to where he is now
        val cx = trail.last()[0]
        val cz = trail.last()[1]
        var lo = 0.0
        var hi = 0.0
        var sum = 0.0
        for (p in trail) {
            val o = (p[0] - cx) * lx + (p[1] - cz) * lz
            if (o < lo) lo = o
            if (o > hi) hi = o
            sum += o
        }
        val middle = sum / trail.size
        val width = hi - lo

        // aim at the spot that the most of those endings fall within hook reach of (the hook's box and his together
        // are about 0.7 wide either side; 0.6 leaves a margin). ties go to the spot nearer the middle of them
        val reach = 0.6
        ends.sort()
        val median = ends[ends.size / 2]
        val candidates = ArrayList<Double>(ends)
        candidates.add(middle)
        candidates.add(median)
        var best = median
        var bestCount = -1
        for (c in candidates) {
            val cc = if (width > 0.6) c.coerceIn(lo - 0.4, hi + 0.4) else c
            var n = 0
            for (e in ends) if (abs(e - cc) <= reach) n++
            if (n > bestCount || (n == bestCount && abs(cc - median) < abs(best - median))) {
                bestCount = n
                best = cc
            }
        }
        // centre the spot on the endings it covers, so the margin is even both sides
        var cs = 0.0
        var cn = 0
        for (e in ends) if (abs(e - best) <= reach) { cs += e; cn++ }
        if (cn > 0) best = cs / cn
        strafeHitOdds = bestCount.toDouble() / ends.size
        lastStrafeMode = "strafe t=${"%.1f".format(ticks)} odds=${"%.2f".format(strafeHitOdds)} off=${"%.2f".format(best)} w=${"%.1f".format(width)}"
        return doubleArrayOf(lx * best, lz * best)
    }

    /** share (0-1) of the ways a strafer could move that the current rod aim would catch; -1 when not strafing */
    @Volatile var strafeHitOdds = -1.0

    /**
     * Sideways distance a strafer covers in [ticks]: he keeps this direction for [rem] more ticks, then turns every
     * [run] ticks. On the ground speed changes by 45% of the gap to full speed each tick (friction keeps 0.546).
     */
    private fun playStrafe(rem: Double, run: Double, vmax: Double, ticks: Double): Double {
        var v = latVel
        var dir = lastLatSign.toDouble()
        var left = rem
        var pos = 0.0
        var t = 0.0
        while (t < ticks) {
            val step = minOf(1.0, ticks - t)
            v = v * 0.546 + dir * vmax * 0.454
            pos += v * step
            t += step
            left -= 1.0
            if (left <= 0.0) {
                dir = -dir
                left += run
            }
        }
        return pos
    }

    fun leadVelocity(horizon: Double = 7.0): DoubleArray? {
        if (samples < 4) return null
        // split into the part along the line to us and the sideways part
        val rad = smoothVx * lastUx + smoothVz * lastUz
        val lx = smoothVx - rad * lastUx
        val lz = smoothVz - rad * lastUz
        lateralSpeedNow = sqrt(lx * lx + lz * lz)
        // sideways lead from the run model: they keep going for the rest of an average run, and after that they are
        // about as likely to be coming back as going on, so that part counts half and backwards
        var lateral = 1.0
        if (!standing && strafeRate >= 1.0) {
            val rem = (avgHold - latRun).coerceAtLeast(0.0)
            val h = horizon.coerceAtLeast(1.0)
            val net = if (h <= rem) h else rem - 0.5 * (h - rem)
            lateral = (net / h).coerceIn(-0.3, 1.0)
        }
        // a bigger adaptive scale is applied by the caller on top of this
        return doubleArrayOf(rad * lastUx + lx * lateral, rad * lastUz + lz * lateral)
    }

    /** extra blocks to the distance it casts from: reach them when they are running, or sitting behind a block */
    fun rangeBonus(): Float {
        var b = 0f
        if (fleeing) b += 1.0f
        if (blocking) b += 0.4f
        if (isRodder()) b += 0.5f // they rod us, rod them back from just as far
        return b
    }

    /** multiplier on strafe hold times. below 1 = change direction faster, above 1 = hold longer */
    fun strafeScale(): Double {
        var s = 1.0
        if (rodOut) s *= 0.7          // they can rod us, keep moving unpredictably
        if (isRodder()) s *= 0.75     // and they have been landing it
        if (strafeRate >= 3.0) s *= 0.75 // a fast strafer: match the tempo
        if (standing) s *= 1.5        // a sitting target: steady strafes are enough
        return s
    }

    fun label(): String {
        val tags = ArrayList<String>()
        if (fleeing) tags.add("running")
        if (rodOut) tags.add("rod")
        if (rodsTaken > 0) tags.add("rodded x$rodsTaken")
        if (blocking) tags.add("blocking")
        if (standing) tags.add("still")
        if (strafeRate >= 3.0) tags.add("strafing")
        return if (tags.isEmpty()) "" else tags.joinToString("/")
    }
}
