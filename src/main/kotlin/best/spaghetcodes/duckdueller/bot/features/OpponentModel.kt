package best.spaghetcodes.duckdueller.bot.features

import net.minecraft.entity.player.EntityPlayer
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
    private var lastLatSign = 0
    private val flips = ArrayDeque<Long>()
    private var stillTicks = 0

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
        lastLatSign = 0
        flips.clear()
        stillTicks = 0
        fleeing = false
        standing = false
        strafeRate = 0.0
        rodOut = false
        blocking = false
    }

    fun tick(me: EntityPlayer, opp: EntityPlayer) {
        val now = System.currentTimeMillis()
        val mx = opp.posX - opp.prevPosX
        val mz = opp.posZ - opp.prevPosZ
        val ux = me.posX - opp.posX
        val uz = me.posZ - opp.posZ
        val dist = max(sqrt(ux * ux + uz * uz), 0.1)

        // component of their movement pointing away from us
        val away = -(mx * ux + mz * uz) / dist
        radial = radial * 0.8 + away * 0.2
        speed = speed * 0.8 + sqrt(mx * mx + mz * mz) * 0.2
        fleeing = radial > 0.12 && dist > 3.5

        // sideways movement relative to us, counting direction changes over the last two seconds
        val lat = (mx * uz - mz * ux) / dist
        val sign = if (lat > 0.03) 1 else if (lat < -0.03) -1 else 0
        if (sign != 0) {
            if (lastLatSign != 0 && sign != lastLatSign) flips.addLast(now)
            lastLatSign = sign
        }
        while (flips.isNotEmpty() && now - flips.first() > 2000) flips.removeFirst()
        strafeRate = flips.size / 2.0

        stillTicks = if (abs(mx) + abs(mz) < 0.02) stillTicks + 1 else 0
        standing = stillTicks >= 12

        val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        rodOut = held.contains("rod")
        blocking = opp.isBlocking
    }

    /** extra blocks to the distance it casts from: reach them when they are running, or sitting behind a block */
    fun rangeBonus(): Float {
        var b = 0f
        if (fleeing) b += 1.0f
        if (blocking) b += 0.4f
        return b
    }

    /** multiplier on strafe hold times. below 1 = change direction faster, above 1 = hold longer */
    fun strafeScale(): Double {
        var s = 1.0
        if (rodOut) s *= 0.7          // they can rod us, keep moving unpredictably
        if (strafeRate >= 3.0) s *= 0.75 // a fast strafer: match the tempo
        if (standing) s *= 1.5        // a sitting target: steady strafes are enough
        return s
    }

    fun label(): String {
        val tags = ArrayList<String>()
        if (fleeing) tags.add("running")
        if (rodOut) tags.add("rod")
        if (blocking) tags.add("blocking")
        if (standing) tags.add("still")
        if (strafeRate >= 3.0) tags.add("strafing")
        return if (tags.isEmpty()) "" else tags.joinToString("/")
    }
}
