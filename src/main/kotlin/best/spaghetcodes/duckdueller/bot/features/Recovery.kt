package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.utils.RandomUtils
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

/**
 * What to do when the opponent has the advantage (they rodded us, they are comboing us, we are clearly behind):
 *  0 ENGAGE   fight with the sword right now, give them no time to follow up
 *  1 BACKOFF  step back and strafe out of reach, then rod from range
 *  2 ROD      rod them away from where we are, a rod hit gets the knockback back on our side
 * Each time it is behind it picks one for about 1.8 s. Afterwards the choice is scored by damage dealt minus damage
 * taken in that window, and the bot leans toward whichever has worked better (with some exploring). The scores are
 * kept in config/duckdueller-recovery.json so it keeps learning between sessions.
 */
object Recovery {
    const val ENGAGE = 0
    const val BACKOFF = 1
    const val ROD = 2
    private val names = arrayOf("engage", "back off", "rod")

    private val n = DoubleArray(3)
    private val sum = DoubleArray(3)
    private var loaded = false

    @Volatile var arm = -1
        private set
    private var until = 0L
    private var lastEnd = 0L
    private var startMy = 0.0
    private var startOpp = 0.0

    fun reset() {
        arm = -1; until = 0L; lastEnd = 0L
    }

    fun label(): String = if (arm >= 0) "recovery: ${names[arm]}" else ""

    /** @return the arm in force right now, or -1 */
    fun tick(advantage: Int, distance: Float, hasRod: Boolean, myHp: Double, oppHp: Double): Int {
        load()
        val now = System.currentTimeMillis()
        if (arm >= 0) {
            if (now < until) return arm
            // window over: score it
            val reward = (((startMy - myHp) * -1.0) + (startOpp - oppHp)) / 6.0
            n[arm] += 1.0
            sum[arm] += reward.coerceIn(-1.5, 1.5)
            save()
            arm = -1
            lastEnd = now
        }
        if (advantage <= -2 && now - lastEnd > 2500 && distance < 9f) {
            var pick = if (RandomUtils.randomDoubleInRange(0.0, 1.0) < 0.25) RandomUtils.randomIntInRange(0, 2) else best()
            if (pick == ROD && (!hasRod || distance < 2.5f)) pick = ENGAGE
            if (pick == BACKOFF && distance < 2.2f) pick = ENGAGE // cannot out-walk someone on top of us
            arm = pick
            until = now + 1800
            startMy = myHp
            startOpp = oppHp
            return arm
        }
        return -1
    }

    private fun best(): Int {
        var b = 0
        var bv = -1e9
        for (i in 0..2) {
            val v = (sum[i] + 0.0) / (n[i] + 2.0) // two virtual neutral samples keep a single lucky window from deciding
            if (v > bv) { bv = v; b = i }
        }
        return b
    }

    fun summary(): String = (0..2).joinToString(", ") { "${names[it]} ${(n[it]).toInt()}x ${"%+.2f".format(if (n[it] > 0) sum[it] / n[it] else 0.0)}" }

    private fun file(): File = File(DuckDueller.mc.mcDataDir, "config/duckdueller-recovery.json")

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val f = file()
            if (!f.exists()) return
            val type = object : TypeToken<HashMap<String, DoubleArray>>() {}.type
            val d: HashMap<String, DoubleArray> = Gson().fromJson(f.readText(), type) ?: return
            val dn = d["n"]; val ds = d["sum"]
            if (dn != null && ds != null && dn.size == 3 && ds.size == 3) {
                for (i in 0..2) { n[i] = dn[i]; sum[i] = ds[i] }
            }
        } catch (e: Exception) {
            // start fresh
        }
    }

    private fun save() {
        try {
            val f = file()
            f.parentFile?.mkdirs()
            f.writeText(Gson().toJson(hashMapOf("n" to n, "sum" to sum)))
        } catch (e: Exception) {
            // not worth crashing over
        }
    }
}
