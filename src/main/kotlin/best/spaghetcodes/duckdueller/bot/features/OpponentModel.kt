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


    fun tick(me: EntityPlayer, opp: EntityPlayer) {
        val now = System.currentTimeMillis()
        val mx = opp.posX - opp.prevPosX
        val mz = opp.posZ - opp.prevPosZ
        val ux = me.posX - opp.posX
        val uz = me.posZ - opp.posZ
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
                if (latRun >= 2) avgHold = (avgHold * 0.7 + latRun * 0.3).coerceIn(4.0, 30.0)
                latRun = 0
            } else {
                latRun++
            }
            lastLatSign = sign
        }
        while (flips.isNotEmpty() && now - flips.first() > 2000) flips.removeFirst()
        strafeRate = flips.size / 2.0

        stillTicks = if (abs(mx) + abs(mz) < 0.02) stillTicks + 1 else 0
        standing = stillTicks >= 12

        if (opp.onGround) groundY = opp.posY
        airborne = !opp.onGround
        val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        rodOut = held.contains("rod")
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
    fun runInfo(): String = "run=$latRun/${"%.0f".format(avgHold)} lat=${"%.2f".format(lateralSpeedNow)}"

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
