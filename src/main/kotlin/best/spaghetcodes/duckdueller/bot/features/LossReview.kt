package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.DebugLog
import best.spaghetcodes.duckdueller.utils.ChatUtils
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import net.minecraft.entity.player.EntityPlayer
import java.io.File

/**
 * Learns from losses only. A win against a weak opponent says nothing about what to fix, so wins are ignored. After a
 * loss the match is reviewed from counters collected during it (rod hit rate, how often a rod hit turned into a sword
 * hit, how often we were rodded, sword trades) and a few tuning numbers move a small, capped step toward fixing
 * the biggest problem. If the next loss is clearly worse than the one the change was made after, the change is undone
 * and that rule is frozen for a few reviews. The numbers are saved in config/duckdueller-review.json.
 */
object LossReview {

    // ---- tuning numbers read by the rest of the bot ----
    @Volatile var castRangeAdd = 0.0      // added to the farthest distance a cast starts from
    @Volatile var meleeEnterAdd = 0.0     // added to the distance where the bot starts swinging
    @Volatile var swordPhaseMs = 1600.0   // how long a sword-only stretch lasts before it rods again

    private const val RANGE_MIN = -3.0
    private const val RANGE_MAX = 3.0
    private const val MELEE_MIN = -0.3
    private const val MELEE_MAX = 0.8
    private const val PHASE_MIN = 700.0
    private const val PHASE_MAX = 2200.0

    // ---- this match ----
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

    // ---- memory of the previous review, for rollback ----
    private var prevOppHpEnd = -1.0
    private var prevChange: HashMap<String, Double>? = null
    private val frozen = HashMap<String, Int>()
    private var reviews = 0
    private var loaded = false

    fun startMatch() {
        load()
        casts = 0; rodHits = 0; misses = 0; swordHits = 0; hitsTaken = 0; roddedUs = 0; converted = 0
        lastRodHitAt = 0L; lastConvertedFor = 0L
        lastMyHp = 20.0; lastOppHp = 20.0
        active = true
    }

    fun tick(me: EntityPlayer, opp: EntityPlayer) {
        lastMyHp = (me.health + me.absorptionAmount).toDouble()
        lastOppHp = (opp.health + opp.absorptionAmount).toDouble()
    }

    fun cast() { if (active) casts++ }
    fun rodHit() { if (active) { rodHits++; lastRodHitAt = System.currentTimeMillis() } }
    fun rodMiss() { if (active) misses++ }
    fun rodded() { if (active) roddedUs++ }
    fun hitTaken() { if (active) hitsTaken++ }
    fun swordHit() {
        if (!active) return
        swordHits++
        val now = System.currentTimeMillis()
        if (lastRodHitAt > 0 && now - lastRodHitAt < 2500 && lastConvertedFor != lastRodHitAt) {
            converted++
            lastConvertedFor = lastRodHitAt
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
        val notes = ArrayList<String>()

        // 1. was the last change a mistake? the opponent had more health left than after the previous loss
        val pc = prevChange
        if (pc != null && prevOppHpEnd >= 0 && lastOppHp > prevOppHpEnd + 4.0) {
            castRangeAdd = pc["castRangeAdd"] ?: castRangeAdd
            meleeEnterAdd = pc["meleeEnterAdd"] ?: meleeEnterAdd
            swordPhaseMs = pc["swordPhaseMs"] ?: swordPhaseMs
            for (k in listOf("castRangeAdd", "meleeEnterAdd", "swordPhaseMs")) frozen[k] = 3
            notes.add("last change made it worse, undone")
        }
        prevOppHpEnd = lastOppHp

        val before = hashMapOf("castRangeAdd" to castRangeAdd, "meleeEnterAdd" to meleeEnterAdd, "swordPhaseMs" to swordPhaseMs)
        fun free(k: String): Boolean = (frozen[k] ?: 0) <= 0

        val hitRate = if (casts > 0) rodHits.toDouble() / casts else 1.0
        val conv = if (rodHits > 0) converted.toDouble() / rodHits else 1.0
        val swordTrades = hitsTaken - roddedUs // hits that were not rods

        // 2. rod mostly missing: cast from closer, where the hook has less time to be dodged
        if (casts >= 8 && hitRate < 0.25 && free("castRangeAdd")) {
            castRangeAdd = (castRangeAdd - 1.0).coerceIn(RANGE_MIN, RANGE_MAX)
            notes.add("rod hit rate ${(hitRate * 100).toInt()}%: casting from closer")
        // 3. the opponent rods us a lot and wins that: answer from farther away
        } else if (roddedUs >= 4 && roddedUs > rodHits && free("castRangeAdd")) {
            castRangeAdd = (castRangeAdd + 1.0).coerceIn(RANGE_MIN, RANGE_MAX)
            notes.add("rodded $roddedUs times, more than we landed: casting from farther")
        }

        // 4. rod hits that didn't lead to a sword hit: chasing doesn't work, rod again sooner
        if (rodHits >= 4 && conv < 0.35 && free("swordPhaseMs")) {
            swordPhaseMs = (swordPhaseMs - 300.0).coerceIn(PHASE_MIN, PHASE_MAX)
            notes.add("only ${converted}/$rodHits rod hits became sword hits: shorter sword stretches")
        } else if (rodHits >= 4 && conv > 0.7 && swordTrades > swordHits * 2 && free("swordPhaseMs")) {
            // converting fine but losing the sword fight afterwards: stay on the sword a little longer
            swordPhaseMs = (swordPhaseMs + 200.0).coerceIn(PHASE_MIN, PHASE_MAX)
            notes.add("converted rod hits but lost the trades: longer sword stretches")
        }

        // 5. lost the sword trades badly: start swinging earlier
        if (swordTrades >= 6 && swordTrades > swordHits * 2 && free("meleeEnterAdd")) {
            meleeEnterAdd = (meleeEnterAdd + 0.3).coerceIn(MELEE_MIN, MELEE_MAX)
            notes.add("lost the sword trades ($swordHits dealt, $swordTrades taken): swinging from further out")
        }

        for (k in frozen.keys.toList()) frozen[k] = (frozen[k] ?: 0) - 1

        val changed = before.any { (k, v) ->
            val now = when (k) { "castRangeAdd" -> castRangeAdd; "meleeEnterAdd" -> meleeEnterAdd; else -> swordPhaseMs }
            now != v
        }
        prevChange = if (changed) before else null
        save()

        val summary = "Loss review vs $opponentName: rod $rodHits/$casts, rodded back $roddedUs, rod hits to sword hits $converted/$rodHits, sword hits $swordHits dealt / $swordTrades taken"
        ChatUtils.info(summary)
        if (notes.isEmpty()) ChatUtils.info("Loss review: nothing stood out, settings unchanged") else notes.forEach { ChatUtils.info("Loss review: $it") }
        DebugLog.event("loss review: $summary | ${notes.joinToString("; ")} | castRangeAdd=$castRangeAdd meleeEnterAdd=$meleeEnterAdd swordPhaseMs=$swordPhaseMs")
    }

    fun line(): String = "review: range ${"%+.1f".format(castRangeAdd)}, melee ${"%+.1f".format(meleeEnterAdd)}, sword ${swordPhaseMs.toInt()}ms ($reviews losses reviewed)"

    // ---------- persistence ----------

    private fun file(): File = File(DuckDueller.mc.mcDataDir, "config/duckdueller-review.json")

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val f = file()
            if (!f.exists()) return
            val type = object : TypeToken<HashMap<String, Double>>() {}.type
            val d: HashMap<String, Double> = Gson().fromJson(f.readText(), type) ?: return
            castRangeAdd = (d["castRangeAdd"] ?: 0.0).coerceIn(RANGE_MIN, RANGE_MAX)
            meleeEnterAdd = (d["meleeEnterAdd"] ?: 0.0).coerceIn(MELEE_MIN, MELEE_MAX)
            swordPhaseMs = (d["swordPhaseMs"] ?: 1600.0).coerceIn(PHASE_MIN, PHASE_MAX)
            reviews = (d["reviews"] ?: 0.0).toInt()
        } catch (e: Exception) {
            // starting from the defaults is fine
        }
    }

    private fun save() {
        try {
            val f = file()
            f.parentFile?.mkdirs()
            val d = hashMapOf("castRangeAdd" to castRangeAdd, "meleeEnterAdd" to meleeEnterAdd, "swordPhaseMs" to swordPhaseMs, "reviews" to reviews.toDouble())
            f.writeText(Gson().toJson(d))
        } catch (e: Exception) {
            // not worth crashing over
        }
    }
}
