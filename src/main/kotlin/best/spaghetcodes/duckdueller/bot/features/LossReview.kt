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
        var engageAdd = 0.0      // added to the distance the engage rod goes out at as they run in
        var meetBias = 0.0       // ticks of margin: above 0 rods back more often instead of meeting them
        var prevEngage = 0.0
        var prevMeet = 0.0
        var engagePrevSet = false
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

    // with learning switched off, none of the saved tweaks apply: the plain numbers
    private fun on(): Boolean = Adaptive.enabled()
    val castRangeAdd: Double get() = if (on()) current().castRange else 0.0
    val meleeEnterAdd: Double get() = if (on()) current().meleeEnter else 0.0
    val swordPhaseMs: Double get() = if (on()) current().swordPhase else 1600.0
    val strafeTempoMul: Double get() = if (on()) current().strafeTempo else 1.0
    val backupBiasAdd: Double get() = if (on()) current().backupBias else 0.0
    val engageAdd: Double get() = if (on()) current().engageAdd else 0.0
    val meetBias: Double get() = if (on()) current().meetBias else 0.0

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

    // ---- the engage rod and the meet decision ----
    private var engageCasts = 0
    private var engageHits = 0
    private var engageLate = 0    // they hit us shortly after an engage cast that didn't land: it went out too late
    private var lastEngageCastAt = 0L
    private var meets = 0
    private var meetsWon = 0      // after meeting them, our sword hit came first
    private var meetsLost = 0     // after meeting them, their hit came first
    private var pendingMeetAt = 0L
    private var reviews = 0
    private var loaded = false

    fun startMatch() {
        load()
        casts = 0; rodHits = 0; misses = 0; swordHits = 0; hitsTaken = 0; roddedUs = 0; converted = 0
        lastRodHitAt = 0L; lastConvertedFor = 0L
        lastMyHp = 20.0; lastOppHp = 20.0
        oppTicks = 0; oppBowTicks = 0; oppBlockTicks = 0; oppFleeTicks = 0; oppHooks = 0; oppPunishes = 0
        engageCasts = 0; engageHits = 0; engageLate = 0; lastEngageCastAt = 0L
        meets = 0; meetsWon = 0; meetsLost = 0; pendingMeetAt = 0L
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
    fun rodHit() {
        if (!active) return
        rodHits++
        lastRodHitAt = System.currentTimeMillis()
        if (lastEngageCastAt > 0 && lastRodHitAt - lastEngageCastAt < 700) {
            engageHits++
            lastEngageCastAt = 0L
        }
    }
    fun engageCast() { if (active) { engageCasts++; lastEngageCastAt = System.currentTimeMillis() } }
    fun meet() { if (active) { meets++; pendingMeetAt = System.currentTimeMillis() } }
    fun rodMiss() { if (active) misses++ }
    fun rodded() { if (active) roddedUs++ }
    fun hitTaken() {
        if (!active) return
        hitsTaken++
        val now = System.currentTimeMillis()
        if (lastRodHitAt > 0 && now - lastRodHitAt < 1500) oppPunishes++
        if (lastEngageCastAt > 0 && now - lastEngageCastAt < 800) {
            engageLate++
            lastEngageCastAt = 0L
        }
        if (pendingMeetAt > 0 && now - pendingMeetAt < 1500) {
            meetsLost++
            pendingMeetAt = 0L
        }
    }
    fun swordHit() {
        if (!active) return
        swordHits++
        val now = System.currentTimeMillis()
        if (pendingMeetAt > 0 && now - pendingMeetAt < 1500) {
            meetsWon++
            pendingMeetAt = 0L
        }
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
            val prevHpEnd = t.prevOppHpEnd // read before it is overwritten below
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

            // ---- the engage rod and the meet decision (with their own undo) ----
            if (t.engagePrevSet && prevHpEnd >= 0 && lastOppHp > prevHpEnd + 4.0) {
                t.engageAdd = t.prevEngage
                t.meetBias = t.prevMeet
                t.frozen["engage"] = 3
                t.frozen["meet"] = 3
            }
            val beforeEngage = t.engageAdd
            val beforeMeet = t.meetBias
            // engage casts that they ran through before the hook landed: throw it earlier
            if (engageCasts >= 3 && engageLate * 2 >= engageCasts && free("engage")) {
                t.engageAdd = (t.engageAdd + 0.4).coerceIn(-1.0, 2.0)
                notes.add("[$label] $engageLate of $engageCasts engage rods went out too late: throwing them earlier")
            } else if (engageCasts >= 4 && engageHits * 4 < engageCasts && engageLate * 4 < engageCasts && free("engage")) {
                // they weren't late, they just missed: from a bit closer the hook has less time to be dodged
                t.engageAdd = (t.engageAdd - 0.3).coerceIn(-1.0, 2.0)
                notes.add("[$label] engage rods $engageHits/$engageCasts and not late: throwing them a bit closer")
            }
            // meeting them sprinting kept losing the first hit: rod back more often instead
            if (meets >= 3 && meetsLost > meetsWon && free("meet")) {
                t.meetBias = (t.meetBias + 1.0).coerceIn(-2.0, 4.0)
                notes.add("[$label] met them $meets times, lost the first hit $meetsLost times: rodding back more")
            } else if (meets >= 3 && meetsWon > meetsLost * 2 && free("meet")) {
                t.meetBias = (t.meetBias - 0.5).coerceIn(-2.0, 4.0)
                notes.add("[$label] meeting them works ($meetsWon/$meets first hits): meeting more")
            }
            t.engagePrevSet = beforeEngage != t.engageAdd || beforeMeet != t.meetBias
            t.prevEngage = beforeEngage
            t.prevMeet = beforeMeet

            for (k in t.frozen.keys.toList()) t.frozen[k] = (t.frozen[k] ?: 0) - 1
            val after = doubleArrayOf(t.castRange, t.meleeEnter, t.swordPhase, t.strafeTempo, t.backupBias)
            t.prev = if (!before.contentEquals(after)) before else null
            t.reviews++
        }
        save()

        val summary = "Loss review vs $opponentName (looks like a $type): rod $rodHits/$casts, rodded back $roddedUs, rod hits to sword hits $converted/$rodHits, they hit back after our rod $oppPunishes, sword hits $swordHits dealt / $swordTrades taken, engage rods $engageHits/$engageCasts ($engageLate late), meets $meetsWon won / $meetsLost lost"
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
