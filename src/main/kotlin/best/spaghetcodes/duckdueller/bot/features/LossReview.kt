package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.utils.ChatUtils
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import net.minecraft.entity.player.EntityPlayer
import java.io.File

/**
 * Learns from losses only. A win against a weak opponent says nothing about what to fix, so wins are ignored.
 *
 * After a loss the match is reviewed from counters collected during it: how well our rod did, how often a rod hit
 * turned into a sword hit, how often we were rodded, the sword trades, and what the opponent did (rod use, bow use,
 * blocking, running away). From the opponent's behaviour the bot sorts it into a type (rodder, archer, blocker,
 * runner, brawler). A few tuning numbers then move a small, capped step toward fixing the biggest problem, for the
 * general set ("all") and for that type. Against a type it has lost to before it plays with that type's numbers, so
 * a lesson learned from one player carries over to any player who plays the same way.
 *
 * If the next loss is clearly worse than the one a change was made after, the change is undone and that rule is
 * frozen for a few reviews. Saved in config/duckdueller-review.json.
 */
object LossReview {

    /** one set of tuning numbers, with what is needed to undo its last change */
    class Tune {
        var castRange = 0.0      // added to the farthest distance a cast starts from
        var meleeEnter = 0.0     // added to the distance where the bot starts swinging
        var swordPhase = 1600.0  // how long a sword-only stretch lasts before it rods again
        var strafeTempo = 1.0    // multiplier on how long A/D is held: below 1 changes direction faster
        var backupBias = 0.0     // added to the chance of backing up when there is no advantage
        var reviews = 0
        var prevOppHpEnd = -1.0
        var prev: DoubleArray? = null // castRange, meleeEnter, swordPhase, strafeTempo, backupBias before the last change
        val frozen = HashMap<String, Int>()
    }

    private val tunes = HashMap<String, Tune>()
    private fun tune(key: String): Tune = tunes.getOrPut(key) { Tune() }

    /** the numbers in use right now: the opponent's type once there is something learned about it, else the general set */
    private fun current(): Tune {
        val t = tunes[opponentType()]
        return if (t != null && t.reviews > 0) t else tune("all")
    }

    val castRangeAdd: Double get() = current().castRange
    val meleeEnterAdd: Double get() = current().meleeEnter
    val swordPhaseMs: Double get() = current().swordPhase
    val strafeTempoMul: Double get() = current().strafeTempo
    val backupBiasAdd: Double get() = current().backupBias

    private const val RANGE_MIN = -3.0
    private const val RANGE_MAX = 3.0
    private const val MELEE_MIN = -0.3
    private const val MELEE_MAX = 0.8
    private const val PHASE_MIN = 700.0
    private const val PHASE_MAX = 2200.0
    private const val TEMPO_MIN = 0.6
    private const val TEMPO_MAX = 1.4
    private const val BACKUP_MIN = -0.3
    private const val BACKUP_MAX = 0.4

    // ---- this match, our side ----
    private var casts = 0
    private var rodHits = 0
    private var misses = 0
    private var swordHits = 0
    private var hitsTaken = 0
    private var roddedUs = 0
    private var converted = 0
    private var lastRodHitAt = 0L
    private var lastConvertedFor = 0L
    private var lastMyHp = 20.0
    private var lastOppHp = 20.0
    private var active = false

    // ---- this match, what the opponent did ----
    private var oppTicks = 0
    private var oppBowTicks = 0
    private var oppBlockTicks = 0
    private var oppFleeTicks = 0
    private var oppHooks = 0
    private var oppPunishes = 0   // they hit us within 1.5 s of our rod hit: they trade well after a rod
    private var reviews = 0
    private var loaded = false

    fun startMatch() {
        load()
        casts = 0; rodHits = 0; misses = 0; swordHits = 0; hitsTaken = 0; roddedUs = 0; converted = 0
        lastRodHitAt = 0L; lastConvertedFor = 0L
        lastMyHp = 20.0; lastOppHp = 20.0
        oppTicks = 0; oppBowTicks = 0; oppBlockTicks = 0; oppFleeTicks = 0; oppHooks = 0; oppPunishes = 0
        active = true
    }

    fun tick(me: EntityPlayer, opp: EntityPlayer) {
        lastMyHp = (me.health + me.absorptionAmount).toDouble()
        lastOppHp = (opp.health + opp.absorptionAmount).toDouble()
    }

    /** called every tick from the opponent model with what the opponent is doing */
    fun observe(bowDrawn: Boolean, blocking: Boolean, fleeing: Boolean) {
        if (!active) return
        oppTicks++
        if (bowDrawn) oppBowTicks++
        if (blocking) oppBlockTicks++
        if (fleeing) oppFleeTicks++
    }

    /** a new hook of theirs appeared */
    fun opponentCast() { if (active) oppHooks++ }

    fun cast() { if (active) casts++ }
    fun rodHit() { if (active) { rodHits++; lastRodHitAt = System.currentTimeMillis() } }
    fun rodMiss() { if (active) misses++ }
    fun rodded() { if (active) roddedUs++ }
    fun hitTaken() {
        if (!active) return
        hitsTaken++
        if (lastRodHitAt > 0 && System.currentTimeMillis() - lastRodHitAt < 1500) oppPunishes++
    }
    fun swordHit() {
        if (!active) return
        swordHits++
        val now = System.currentTimeMillis()
        if (lastRodHitAt > 0 && now - lastRodHitAt < 2500 && lastConvertedFor != lastRodHitAt) {
            converted++
            lastConvertedFor = lastRodHitAt
        }
    }

    /** what kind of player this is, from what they have done so far this match */
    fun opponentType(): String {
        if (oppTicks < 100) return "all"
        return when {
            oppHooks >= 8 || roddedUs >= 4 -> "rodder"
            oppBowTicks >= 30 -> "archer"
            oppBlockTicks.toDouble() / oppTicks > 0.25 -> "blocker"
            oppFleeTicks.toDouble() / oppTicks > 0.2 -> "runner"
            else -> "brawler"
        }
    }

    /** a win: nothing is learned from it */
    fun won() { active = false }

    /** a loss: review it, change the tuning a little, remember what was changed */
    fun lost(opponentName: String) {
        if (!active) return
        active = false
        load()
        // a match that ended before anything happened has nothing in it to learn from
        if (casts < 6 && hitsTaken < 5) {
            DebugLog.event("loss review skipped, too little happened")
            return
        }
        reviews++
        val type = opponentType()
        val notes = ArrayList<String>()
        val all = tune("all")
        val sets = if (type == "all") listOf(all) else listOf(all, tune(type))

        val hitRate = if (casts > 0) rodHits.toDouble() / casts else 1.0
        val conv = if (rodHits > 0) converted.toDouble() / rodHits else 1.0
        val swordTrades = hitsTaken - roddedUs // hits that were not rods

        for (t in sets) {
            val label = if (t === all) "general" else type
            // was the last change a mistake? the opponent had more health left than after the previous loss
            val pv = t.prev
            if (pv != null && t.prevOppHpEnd >= 0 && lastOppHp > t.prevOppHpEnd + 4.0) {
                t.castRange = pv[0]; t.meleeEnter = pv[1]; t.swordPhase = pv[2]; t.strafeTempo = pv[3]; t.backupBias = pv[4]
                for (k in listOf("range", "melee", "phase", "strafe", "backup")) t.frozen[k] = 3
                notes.add("[$label] last change made it worse, undone")
            }
            t.prevOppHpEnd = lastOppHp
            val before = doubleArrayOf(t.castRange, t.meleeEnter, t.swordPhase, t.strafeTempo, t.backupBias)
            fun free(k: String) = (t.frozen[k] ?: 0) <= 0

            // rod mostly missing: cast from closer, where the hook has less time to be dodged
            if (casts >= 8 && hitRate < 0.25 && free("range")) {
                t.castRange = (t.castRange - 1.0).coerceIn(RANGE_MIN, RANGE_MAX)
                notes.add("[$label] rod hit rate ${(hitRate * 100).toInt()}%: casting from closer")
            // they rod us a lot and win that: answer from farther away
            } else if (roddedUs >= 4 && roddedUs > rodHits && free("range")) {
                t.castRange = (t.castRange + 1.0).coerceIn(RANGE_MIN, RANGE_MAX)
                notes.add("[$label] rodded $roddedUs times, more than we landed: casting from farther")
            }

            // rod hits that didn't lead to a sword hit (or they hit right back): rod again sooner
            if (rodHits >= 4 && (conv < 0.35 || oppPunishes >= rodHits / 2 + 1) && free("phase")) {
                t.swordPhase = (t.swordPhase - 300.0).coerceIn(PHASE_MIN, PHASE_MAX)
                notes.add("[$label] only $converted/$rodHits rod hits became sword hits, they hit back $oppPunishes times: shorter sword stretches")
            } else if (rodHits >= 4 && conv > 0.7 && swordTrades > swordHits * 2 && free("phase")) {
                t.swordPhase = (t.swordPhase + 200.0).coerceIn(PHASE_MIN, PHASE_MAX)
                notes.add("[$label] converted rod hits but lost the trades: longer sword stretches")
            }

            // lost the sword trades badly: start swinging earlier
            if (swordTrades >= 6 && swordTrades > swordHits * 2 && free("melee")) {
                t.meleeEnter = (t.meleeEnter + 0.3).coerceIn(MELEE_MIN, MELEE_MAX)
                notes.add("[$label] lost the sword trades ($swordHits dealt, $swordTrades taken): swinging from further out")
            }

            // movement: getting hit a lot, by rods from range or by the sword, means the movement is too predictable
            if ((roddedUs >= 4 || (swordTrades >= 6 && swordTrades > swordHits * 2)) && free("strafe")) {
                t.strafeTempo = (t.strafeTempo * 0.85).coerceIn(TEMPO_MIN, TEMPO_MAX)
                notes.add("[$label] got hit a lot ($roddedUs rods, $swordTrades sword hits): changing strafe direction faster")
            } else if (hitsTaken <= 4 && casts >= 8 && free("strafe")) {
                // lost without being hit much: the strafing is fine, maybe too busy to aim and hit, calm it down a little
                t.strafeTempo = (t.strafeTempo * 1.1).coerceIn(TEMPO_MIN, TEMPO_MAX)
                notes.add("[$label] hardly got hit, strafing a bit slower")
            }
            // backing up: with no rod landing and sword trades being lost, give it more room to rod from; against a
            // runner, backing off only gives them more room to get away
            if (hitRate < 0.3 && swordTrades >= 6 && free("backup")) {
                t.backupBias = (t.backupBias + 0.15).coerceIn(BACKUP_MIN, BACKUP_MAX)
                notes.add("[$label] rod missing and trades lost: backing up more to get room for the rod")
            } else if (type == "runner" && free("backup")) {
                t.backupBias = (t.backupBias - 0.15).coerceIn(BACKUP_MIN, BACKUP_MAX)
                notes.add("[$label] lost to a runner: backing up less, chasing more")
            }

            for (k in t.frozen.keys.toList()) t.frozen[k] = (t.frozen[k] ?: 0) - 1
            val after = doubleArrayOf(t.castRange, t.meleeEnter, t.swordPhase, t.strafeTempo, t.backupBias)
            t.prev = if (!before.contentEquals(after)) before else null
            t.reviews++
        }
        save()

        val summary = "Loss review vs $opponentName (looks like a $type): rod $rodHits/$casts, rodded back $roddedUs, rod hits to sword hits $converted/$rodHits, they hit back after our rod $oppPunishes, sword hits $swordHits dealt / $swordTrades taken"
        ChatUtils.info(summary)
        if (notes.isEmpty()) ChatUtils.info("Loss review: nothing stood out, settings unchanged") else notes.forEach { ChatUtils.info("Loss review: $it") }
        DebugLog.event("loss review: $summary | ${notes.joinToString("; ")} | now range=${castRangeAdd} melee=${meleeEnterAdd} phase=${swordPhaseMs} strafe=${strafeTempoMul} backup=${backupBiasAdd}")
    }

    fun line(): String = "review: ${opponentType()} range ${"%+.1f".format(castRangeAdd)}, melee ${"%+.1f".format(meleeEnterAdd)}, sword ${swordPhaseMs.toInt()}ms, strafe x${"%.2f".format(strafeTempoMul)}, backup ${"%+.2f".format(backupBiasAdd)} ($reviews losses reviewed)"

    // ---------- persistence ----------

    private fun file(): File = File(DuckDueller.mc.mcDataDir, "config/duckdueller-review.json")

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val f = file()
            if (!f.exists()) return
            val type = object : TypeToken<HashMap<String, HashMap<String, Double>>>() {}.type
            val d: HashMap<String, HashMap<String, Double>> = Gson().fromJson(f.readText(), type) ?: return
            for ((k, v) in d) {
                if (k == "_meta") { reviews = (v["reviews"] ?: 0.0).toInt(); continue }
                val t = tune(k)
                t.castRange = (v["castRange"] ?: 0.0).coerceIn(RANGE_MIN, RANGE_MAX)
                t.meleeEnter = (v["meleeEnter"] ?: 0.0).coerceIn(MELEE_MIN, MELEE_MAX)
                t.swordPhase = (v["swordPhase"] ?: 1600.0).coerceIn(PHASE_MIN, PHASE_MAX)
                t.strafeTempo = (v["strafeTempo"] ?: 1.0).coerceIn(TEMPO_MIN, TEMPO_MAX)
                t.backupBias = (v["backupBias"] ?: 0.0).coerceIn(BACKUP_MIN, BACKUP_MAX)
                t.reviews = (v["reviews"] ?: 0.0).toInt()
            }
        } catch (e: Exception) {
            // starting from the defaults is fine
        }
    }

    private fun save() {
        try {
            val f = file()
            f.parentFile?.mkdirs()
            val d = HashMap<String, HashMap<String, Double>>()
            for ((k, t) in tunes) {
                d[k] = hashMapOf("castRange" to t.castRange, "meleeEnter" to t.meleeEnter, "swordPhase" to t.swordPhase, "strafeTempo" to t.strafeTempo, "backupBias" to t.backupBias, "reviews" to t.reviews.toDouble())
            }
            d["_meta"] = hashMapOf("reviews" to reviews.toDouble())
            f.writeText(Gson().toJson(d))
        } catch (e: Exception) {
            // not worth crashing over
        }
    }
}
