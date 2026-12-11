package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.bot.player.Combat
import best.spaghetcodes.duckdueller.bot.player.Mouse
import best.spaghetcodes.duckdueller.utils.RandomUtils
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.entity.projectile.EntityArrow
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Not getting shot. Three layers, from earliest to latest:
 *
 * 1. Their release. A shooter aims where we will be, from the way we are moving. So the moment their draw ends,
 *    turn the other way: the arrow goes where we were heading.
 * 2. The arrow itself. Every arrow of theirs in the air is played forward with the real physics (99% speed kept
 *    per tick, 0.05 gravity) against where we will be. If it is going to hit, step away from its line.
 * 3. Close range. Within about 10 blocks a full-power arrow arrives in 3-4 ticks, less than our ping, so the dodge
 *    has to happen before it leaves: random direction changes while they hold a full draw on us.
 * No sword blocking against arrows.
 */
object ArrowDodge {
    private var drawStart = 0L
    private var wasDrawing = false
    private var lastArrowDodge = 0L
    private val handled = HashSet<Int>()

    fun reset() {
        drawStart = 0L
        wasDrawing = false
        lastArrowDodge = 0L
        handled.clear()
    }

    /** how long they have been drawing, ms (0 when not) */
    fun drawnMs(): Long = if (wasDrawing) System.currentTimeMillis() - drawStart else 0L

    private fun pingTicks(me: EntityPlayer): Double {
        val rtt = try {
            DuckDueller.mc.netHandler?.getPlayerInfo(me.uniqueID)?.responseTime ?: 60
        } catch (e: Exception) { 60 }
        return rtt.coerceIn(0, 400) / 50.0
    }

    fun tick(me: EntityPlayer, opp: EntityPlayer, distance: Float) {
        val now = System.currentTimeMillis()
        val held = opp.heldItem?.unlocalizedName?.lowercase() ?: ""
        val drawing = held.contains("bow") && opp.isEating
        val busy = Mouse.rodAiming || Mouse.isUsingProjectile() || Mouse.isUsingPotion()

        // 1. their release: turn the other way
        if (drawing && !wasDrawing) drawStart = now
        if (!drawing && wasDrawing && held.contains("bow") && now - drawStart > 250 && distance > 5f && !busy) {
            val cur = Combat.currentDir()
            val dir = if (cur != 0) -cur else if (RandomUtils.randomBool()) 1 else -1
            Combat.dodgeTo(dir, RandomUtils.randomIntInRange(300, 450))
            DebugLog.event("ARROW release seen: turn ${if (dir > 0) "right" else "left"}")
        }
        wasDrawing = drawing

        // 3. fully drawn and pointed at us from close: the arrow will be faster than our ping, so move before it
        // leaves. change direction now and then at random while they hold the full draw, so the spot they lead to
        // keeps being wrong (a steady run one way is exactly what a lead hits)
        val ping = pingTicks(me)
        if (drawing && now - drawStart > 600 && distance in 5f..14f && Tactics.opponentAimedAtUs() && !busy &&
            now - lastArrowDodge > RandomUtils.randomIntInRange(220, 420)) {
            lastArrowDodge = now
            val cur = Combat.currentDir()
            Combat.dodgeTo(if (cur != 0) -cur else if (RandomUtils.randomBool()) 1 else -1, RandomUtils.randomIntInRange(220, 400))
        }

        // 2. arrows in the air
        val world = DuckDueller.mc.theWorld ?: return
        val mvx = me.posX - me.prevPosX
        val mvz = me.posZ - me.prevPosZ
        for (e in ArrayList(world.loadedEntityList)) {
            if (e !is EntityArrow) continue
            if (e.shootingEntity != null && e.shootingEntity !== opp) continue
            val sp = sqrt(e.motionX * e.motionX + e.motionY * e.motionY + e.motionZ * e.motionZ)
            if (sp < 0.4 || e.getDistanceToEntity(me) > 60f) continue
            val hit = impactTicks(e.posX, e.posY, e.posZ, e.motionX, e.motionY, e.motionZ, me, mvx, mvz) ?: continue

            // the arrow on the server is already about half a ping further on, and our keys take half a ping to
            // get there: that much of the time is gone before we can move
            // no blocking: always try to get off its line. with little time left it is still the best chance (a step
            // of even a few tenths of a block can take us off the edge of its path)
            val budget = hit - ping - 1.0
            if (!busy) {
                if (handled.add(e.entityId) || now - lastArrowDodge > 300) {
                    lastArrowDodge = now
                    // step off its line, to the side we are already on (never across it)
                    val side = e.motionX * (me.posZ - e.posZ) - e.motionZ * (me.posX - e.posX)
                    val awayX = if (side >= 0) -e.motionZ else e.motionZ
                    val awayZ = if (side >= 0) e.motionX else -e.motionX
                    val yaw = Math.toRadians(me.rotationYaw.toDouble())
                    val rightX = -kotlin.math.cos(yaw)
                    val rightZ = -kotlin.math.sin(yaw)
                    val dir = if (awayX * rightX + awayZ * rightZ > 0) 1 else -1
                    Combat.dodgeTo(dir, 400)
                    DebugLog.event("ARROW incoming in ${"%.1f".format(hit)}t (${"%.1f".format(budget)} after ping): dodge ${if (dir > 0) "right" else "left"}")
                }
            }
        }
        if (handled.size > 64) handled.clear()
    }

    /**
     * Ticks until the arrow reaches us if we keep moving as we are, or null if it misses. An arrow hits a player when
     * its path crosses the player's box grown by 0.3 (so about 0.6 either side of centre, 2.4 tall).
     */
    private fun impactTicks(x0: Double, y0: Double, z0: Double, vx0: Double, vy0: Double, vz0: Double,
                            me: EntityPlayer, mvx: Double, mvz: Double): Double? {
        var x = x0; var y = y0; var z = z0
        var vx = vx0; var vy = vy0; var vz = vz0
        for (t in 1..30) {
            // check a few points along this tick's step so a fast arrow can't skip past
            for (k in 1..4) {
                val f = k / 4.0
                val px = x + vx * f
                val py = y + vy * f
                val pz = z + vz * f
                val tt = t - 1 + f
                val mx = me.posX + mvx * tt
                val mz = me.posZ + mvz * tt
                if (abs(px - mx) < 0.65 && abs(pz - mz) < 0.65 && py > me.posY - 0.3 && py < me.posY + 2.1) return tt
            }
            x += vx; y += vy; z += vz
            vx *= 0.99; vy = vy * 0.99 - 0.05; vz *= 0.99
            if (y < me.posY - 6) return null
        }
        return null
    }
}
