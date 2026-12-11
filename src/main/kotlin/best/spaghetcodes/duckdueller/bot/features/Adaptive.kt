package best.spaghetcodes.duckdueller.bot.features

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.StateManager
import best.spaghetcodes.duckdueller.utils.ChatUtils
import best.spaghetcodes.duckdueller.utils.RandomUtils
import com.google.gson.Gson
import net.minecraft.util.EnumChatFormatting
import com.google.gson.reflect.TypeToken
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.util.Vec3
import java.io.File
import kotlin.math.sqrt

/**
 * Online learning for the bot.
 *
 * Two things are learned while fighting:
 *  - how long to hold each strafe direction (scored by damage dealt minus damage taken over 5 second windows)
 *  - how far to lead moving targets with the rod (scored by whether the hook actually connected)
 *
 * Each is a small epsilon-greedy bandit. Results are stored per opponent name and globally, and new choices blend
 * the opponent's own history with the global history, so a rematch starts from what worked last time while a new
 * opponent starts from what works in general. Everything is saved to config/duckdueller-adaptive.json.
 *
 * This object also decides when health is low enough to switch into the retreat behaviour (see Retreat).
 */
object Adaptive {

    private val strafeMults = doubleArrayOf(0.6, 1.0, 1.6, 2.2)
    private val leadScales = doubleArrayOf(0.4, 0.7, 1.0)
    private val rodRanges = doubleArrayOf(3.5, 4.0, 4.5) // distance the bot tries to hold while rodding
    private val styleWindows = longArrayOf(900L, 1500L, 3000L) // how long it fights with the sword after a rod hit
    private val styleNames = arrayOf("rod-heavy", "balanced", "sword-heavy")
    // whole-fight playbooks, scored by who won: how often it backs up for a rod advantage, and how far out it rods
    private val playNames = arrayOf("rod-first", "mixed", "pressure")
    private val playBackup = doubleArrayOf(1.0, 0.7, 0.35)
    private val playFar = floatArrayOf(14f, 11f, 8f)
    private const val PRESSURE_ARMS = 2 // 0 = hang back and strafe, 1 = keep pressing W until in range
    // how readily it goes in with the sword, scored every few seconds by damage dealt minus taken (like the style)
    val aggroNames = arrayOf("cautious", "balanced", "aggressive")
    // the reasons Tactics.punishWindow can give for going in; each one is scored on its own, per opponent, by what
    // happened in the 2.5 s after the bot went in for it
    val punishReasons = arrayOf("drawing bow", "eating/drinking", "their rod is out", "turned away", "finish them", "health lead", "open trade")
    private const val PUNISH_SCORE_TICKS = 50
    private const val PRIOR_WEIGHT = 3.0
    private const val SEGMENT_TICKS = 100

    // rod cycle bookkeeping, shared with Rod
    @Volatile var rodSeq = 0
    @Volatile var lastRodCast = 0L
    // how long the last cast's hook was expected to fly (ms), for the rod switch rule
    @Volatile var lastCastFlightMs = 300L

    // true once the current cast has connected with the opponent
    @Volatile var hookConnected = false

    @Synchronized
    fun nextRodSeq(): Int {
        rodSeq++
        return rodSeq
    }

    private val profiles = HashMap<String, HashMap<String, DoubleArray>>()
    private var loaded = false
    private var currentName = ""

    private var inFight = false
    private var fightTicks = 0
    private var lastMyHp = 0.0
    private var lastOppHp = 0.0
    private var segDealt = 0.0
    private var segTaken = 0.0
    private var segTicks = 0
    private var fightDealt = 0.0
    private var fightTaken = 0.0
    private var strafeArm = 1
    private var leadArm = 1
    private var rangeArm = 1
    private var pressureArm = 1
    private var styleArm = 1
    private var playArm = 0
    private var aggroArm = 1
    // the punish currently being scored: reason index, ticks so far, damage dealt / taken since it started
    private var punishIdx = -1
    private var punishTicks = 0
    private var punishDealt = 0.0
    private var punishTaken = 0.0
    private var fightCasts = 0
    private var fightHits = 0

    private var castTicks = -1
    private var castHit = false
    private var hookNearAt = -1
    private var prevHurt = 0

    private var lastLatSign = 0
    private var flips = 0

    private var retreating = false
    private var retreatEnded = false

    fun enabled(): Boolean = DuckDueller.config?.adaptiveLearning ?: true

    @Synchronized
    fun isRetreating(): Boolean = retreating

    /**
     * How long the bot sticks to the sword after a close rod hit before it rods again (learned per opponent)
     */
    fun backupChance(): Double = if (enabled() && inFight) playBackup[playArm] else 1.0

    // the last few casts this fight: landed or not
    private val recentCasts = ArrayDeque<Boolean>()

    /**
     * Confident in the rod right now: it is landing back to back. 3 of the last 4 casts hit, or over the fight at
     * least half of 5+ casts. Then the bot can press in with W while rodding to make its own advantage.
     */
    @Synchronized
    fun rodConfident(): Boolean {
        val last4 = recentCasts.toList().takeLast(4)
        if (last4.size >= 3 && last4.count { it } >= 3) return true
        return fightCasts >= 5 && fightHits * 2 >= fightCasts
    }

    /** how often our rod has been landing this fight (starts from about 35% until there is data) */
    fun rodHitChance(): Double = (fightHits + 1.4) / (fightCasts + 4.0)

    /** 0 = cautious, 1 = balanced, 2 = aggressive (learned per opponent; balanced when learning is off) */
    fun aggression(): Int = if (enabled() && inFight) aggroArm else 1

    /** start scoring a charge the bot just made for this reason (ignored if one is already being scored) */
    @Synchronized
    fun startPunish(reason: String) {
        if (!enabled() || !inFight || punishIdx >= 0) return
        val i = punishReasons.indexOf(reason)
        if (i < 0) return
        punishIdx = i
        punishTicks = 0
        punishDealt = 0.0
        punishTaken = 0.0
    }

    /**
     * Is going in for this reason working against this opponent? Mean of dealt - taken over the 2.5 s after going in,
     * per opponent blended with the overall mean. After a few bad tries it stops using that reason against them, but
     * it is still tried once in a while (it might have been bad luck, or they changed how they play).
     */
    fun punishAllowed(reason: String): Boolean {
        if (!enabled() || !inFight) return true
        val i = punishReasons.indexOf(reason)
        if (i < 0) return true
        val p = profile(if (currentName.isEmpty()) "*" else currentName)
        val g = profile("*")
        val gMean = if (g["rN"]!![i] > 0.0) g["rS"]!![i] / g["rN"]!![i] else 0.5
        val value = (p["rS"]!![i] + PRIOR_WEIGHT * gMean) / (p["rN"]!![i] + PRIOR_WEIGHT)
        if (value >= -0.5 || p["rN"]!![i] < 3.0) return true
        // retried for one 3 s stretch in every 30 s (not a coin flip per call: several checks happen each tick)
        return (System.currentTimeMillis() / 3000L) % 10L == 0L
    }

    fun farCast(): Float = (if (enabled() && inFight) playFar[playArm] else 14f) + LossReview.castRangeAdd.toFloat()

    fun gateReleaseMs(): Long {
        return if (enabled() && inFight) styleWindows[styleArm] else 1500L
    }

    /**
     * One line about what the bot has learned against the current opponent, for the on screen display
     */
    fun hudLine(): String? {
        if (!enabled() || !inFight) return null
        val p = profile(if (currentName.isEmpty()) "*" else currentName)
        val casts = p["gN"]!!.sum()
        val hits = p["gS"]!!.sum()
        val rate = if (casts > 0) (hits * 100 / casts).toInt() else 0
        return "${EnumChatFormatting.AQUA}Learning: $currentName - rod $rate% (${casts.toInt()} casts), ${playNames[playArm]}/${styleNames[styleArm]}, range ${rodRanges[rangeArm]}${" | " + Tactics.jumpResetLine()}${OpponentModel.label().let { if (it.isEmpty()) "" else " | opp: $it" }}"
    }

    /**
     * The distance the bot tries to hold while it is getting its rod hit in
     */
    fun rodRange(): Float {
        return if (enabled() && inFight) rodRanges[rangeArm].toFloat() else 3.5f
    }

    /**
     * Whether the bot keeps pressing W while closing in for the rod hit, or hangs back and strafes
     */
    fun rodPressure(): Boolean {
        return if (enabled() && inFight) pressureArm == 1 else true
    }

    /**
     * Multiplier applied to the strafe hold times
     */
    fun strafeMultiplier(): Double {
        return if (enabled() && inFight) strafeMults[strafeArm] else 1.0
    }

    /**
     * How far to lead a moving target with the rod, as a fraction of the hook's flight time
     */
    fun rodLeadScale(): Double {
        if (!enabled() || !inFight) return 1.0 // learning off: lead by the full flight time, the physics is right
        // opponents that change direction a lot are hard to lead, so trust the lead less
        val erratic = (1.4 - flipRate() * 0.5).coerceIn(0.4, 1.0)
        return leadScales[leadArm] * erratic
    }

    private fun flipRate(): Double {
        val seconds = maxOf(fightTicks / 20.0, 3.0)
        return flips / seconds
    }

    /**
     * Called by Rod when a cast is thrown
     */
    @Synchronized
    fun rodCastStarted() {
        lastRodCast = System.currentTimeMillis()
        castTicks = 0
        castHit = false
        hookNearAt = -1
        hookConnected = false
        // start from the opponent's current hurt flash, otherwise an old hit from before the cast counts as a rod hit
        prevHurt = DuckDueller.bot?.opponent()?.hurtTime ?: 0
    }

    private fun effectiveHp(e: EntityPlayer): Double = (e.health + e.absorptionAmount).toDouble()

    /**
     * Low health compared to the opponent. Uses hysteresis so it doesn't flicker on and off at the threshold.
     */
    @Synchronized
    fun shouldRetreat(player: EntityPlayer, opponent: EntityPlayer): Boolean {
        if (!(DuckDueller.config?.lowHpRetreat ?: true)) {
            if (retreating) {
                retreating = false
                retreatEnded = true
            }
            return false
        }

        val me = effectiveHp(player)
        val opp = effectiveHp(opponent)

        if (!retreating) {
            // behind by 2 hearts or more, or simply low (4 hearts or less) whatever they have: one combo can end it
            if (opp - me >= 4.0 || me <= 8.0) {
                retreating = true
                ChatUtils.info(if (me <= 8.0) "Low on health, playing passive" else "Lower health than the opponent, playing passive")
            }
        } else {
            if (opp - me < 1.0 && me > 11.0) {
                retreating = false
                retreatEnded = true
                ChatUtils.info("Health is even again, back to normal")
            }
        }
        return retreating
    }

    /**
     * True once, right after retreat mode ends, so the caller can release the keys it was holding
     */
    @Synchronized
    fun consumeRetreatEnded(): Boolean {
        val r = retreatEnded
        retreatEnded = false
        return r
    }

    /**
     * Called every tick by the bot
     */
    @Synchronized
    fun tick(player: EntityPlayer?, opponent: EntityPlayer?) {
        val playing = StateManager.state == StateManager.States.PLAYING
        if (player == null || opponent == null || !playing) {
            retreating = false
            retreatEnded = false
            if (inFight) endFight()
            return
        }
        if (!enabled()) return

        if (!inFight) startFight(player, opponent)
        fightTicks++

        // damage dealt / taken, from health changes
        val myHp = effectiveHp(player)
        val oppHp = effectiveHp(opponent)
        if (myHp < lastMyHp) segTaken += lastMyHp - myHp
        if (oppHp < lastOppHp) segDealt += lastOppHp - oppHp
        if (punishIdx >= 0) {
            if (myHp < lastMyHp) punishTaken += lastMyHp - myHp
            if (oppHp < lastOppHp) punishDealt += lastOppHp - oppHp
            punishTicks++
            if (punishTicks >= PUNISH_SCORE_TICKS) {
                record("rN", "rS", punishIdx, punishDealt - punishTaken)
                ChatUtils.info("Adaptive: went in for '${punishReasons[punishIdx]}' -> dealt ${"%.1f".format(punishDealt)}, took ${"%.1f".format(punishTaken)}")
                punishIdx = -1
            }
        }
        lastMyHp = myHp
        lastOppHp = oppHp

        // how often the opponent changes strafe direction (sideways speed relative to the line between us)
        val dx = opponent.posX - player.posX
        val dz = opponent.posZ - player.posZ
        val d = sqrt(dx * dx + dz * dz)
        if (d > 1.0) {
            val vx = opponent.posX - opponent.prevPosX
            val vz = opponent.posZ - opponent.prevPosZ
            val lat = (vx * -dz + vz * dx) / d
            val sign = if (lat > 0.06) 1 else if (lat < -0.06) -1 else 0
            if (sign != 0) {
                if (lastLatSign != 0 && sign != lastLatSign) flips++
                lastLatSign = sign
            }
        }

        // score the strafe setting every few seconds, then choose the next one
        segTicks++
        if (segTicks >= SEGMENT_TICKS) {
            record("sN", "sS", strafeArm, segDealt - segTaken)
            record("yN", "yS", styleArm, segDealt - segTaken)
            record("aN", "aS", aggroArm, segDealt - segTaken)
            fightDealt += segDealt
            fightTaken += segTaken
            segDealt = 0.0
            segTaken = 0.0
            segTicks = 0
            strafeArm = pick("sN", "sS", strafeMults.size, 0.0)
            styleArm = pick("yN", "yS", styleWindows.size, 0.0)
            aggroArm = pick("aN", "aS", aggroNames.size, 0.0)
        }

        // score the rod lead once we know whether the hook connected
        if (castTicks >= 0) {
            castTicks++
            val hook = player.fishEntity
            // a rod hit needs both: the hook was at the opponent, and he flashed hurt a moment later. the hook
            // never latches onto players on the client, and a hurt flash alone can be our own sword hit
            if (hook != null) {
                val box = opponent.entityBoundingBox.expand(1.0, 1.0, 1.0)
                if (box.isVecInside(Vec3(hook.posX, hook.posY, hook.posZ))) hookNearAt = castTicks
            }
            val fresh = opponent.hurtTime > prevHurt && opponent.hurtTime >= 8
            val swordRecent = System.currentTimeMillis() - Tactics.lastSwordHit < 350
            if (fresh && castTicks > 1 && hookNearAt >= 0 && castTicks - hookNearAt <= 7 && !swordRecent) castHit = true
            // out of sword reach a hurt flash right after a cast can only be the hook, even if the hook position was missed
            if (fresh && castTicks > 1 && !swordRecent && d > 4.2) castHit = true
            prevHurt = opponent.hurtTime
            if (castHit) {
                if (!hookConnected) Tactics.rodHit(d.toFloat()) // tells the rod hit gate and the passive cycle
                hookConnected = true
            }
            if (castHit || castTicks >= 18) {
                val reward = if (castHit) 1.0 else 0.0
                fightCasts++
                if (castHit) fightHits++
                recentCasts.addLast(castHit)
                while (recentCasts.size > 5) recentCasts.removeFirst()
                record("lN", "lH", leadArm, reward)
                record("gN", "gS", rangeArm, reward)
                record("pN", "pS", pressureArm, reward)
                castTicks = -1
                leadArm = pick("lN", "lH", leadScales.size, 0.5)
                rangeArm = pick("gN", "gS", rodRanges.size, 0.5)
                pressureArm = pick("pN", "pS", PRESSURE_ARMS, 0.5)
            }
        }
    }

    private fun startFight(player: EntityPlayer, opponent: EntityPlayer) {
        loadIfNeeded()
        pending.clear() // a previous fight whose result never came in
        inFight = true
        fightTicks = 0
        currentName = opponent.name.lowercase()
        lastMyHp = effectiveHp(player)
        lastOppHp = effectiveHp(opponent)
        segDealt = 0.0
        segTaken = 0.0
        segTicks = 0
        fightDealt = 0.0
        fightTaken = 0.0
        castTicks = -1
        lastLatSign = 0
        flips = 0
        fightCasts = 0
        recentCasts.clear()
        fightHits = 0
        strafeArm = pick("sN", "sS", strafeMults.size, 0.0)
        styleArm = pick("yN", "yS", styleWindows.size, 0.0)
        leadArm = pick("lN", "lH", leadScales.size, 0.5)
        rangeArm = pick("gN", "gS", rodRanges.size, 0.5)
        pressureArm = pick("pN", "pS", PRESSURE_ARMS, 0.5)
        playArm = pick("bN", "bS", playNames.size, 0.0)
        aggroArm = pick("aN", "aS", aggroNames.size, 0.0)
        punishIdx = -1
        ChatUtils.info("Adaptive vs $currentName: ${aggroNames[aggroArm]} with the sword")
        ChatUtils.info("Adaptive vs $currentName: playbook ${playNames[playArm]}, ${styleNames[styleArm]}, strafe x${strafeMults[strafeArm]}, rod lead x${leadScales[leadArm]}, rod range ${rodRanges[rangeArm]}, ${if (pressureArm == 1) "pressing" else "hanging back"} (exploring ${(epsilon() * 100).toInt()}% of the time)")
    }

    private fun endFight() {
        if (segTicks >= 40) {
            record("sN", "sS", strafeArm, (segDealt - segTaken) * SEGMENT_TICKS / segTicks)
            record("yN", "yS", styleArm, (segDealt - segTaken) * SEGMENT_TICKS / segTicks)
            record("aN", "aS", aggroArm, (segDealt - segTaken) * SEGMENT_TICKS / segTicks)
            fightDealt += segDealt
            fightTaken += segTaken
        }
        // score the whole fight: who won, and by how much
        if (fightTicks >= 60) {
            val margin = ((fightDealt - fightTaken) / 10.0).coerceIn(-1.0, 1.0)
            record("bN", "bS", playArm, -1.0 + margin) // only ever applied if this was a loss
        }
        inFight = false
        castTicks = -1
        save()
        val rate = if (fightCasts > 0) fightHits * 100 / fightCasts else 0
        ChatUtils.info("Adaptive: fight over (dealt ${"%.1f".format(fightDealt)}, took ${"%.1f".format(fightTaken)}, rod hits $fightHits/$fightCasts = $rate%)")
    }

    // ---------- learning ----------

    private fun profile(name: String): HashMap<String, DoubleArray> {
        return profiles.getOrPut(name) {
            hashMapOf(
                "sN" to DoubleArray(strafeMults.size),
                "sS" to DoubleArray(strafeMults.size),
                "lN" to DoubleArray(leadScales.size),
                "lH" to DoubleArray(leadScales.size),
                "gN" to DoubleArray(rodRanges.size),
                "gS" to DoubleArray(rodRanges.size),
                "pN" to DoubleArray(PRESSURE_ARMS),
                "pS" to DoubleArray(PRESSURE_ARMS),
                "yN" to DoubleArray(styleWindows.size),
                "yS" to DoubleArray(styleWindows.size),
                "bN" to DoubleArray(playNames.size),
                "bS" to DoubleArray(playNames.size),
                "aN" to DoubleArray(aggroNames.size),
                "aS" to DoubleArray(aggroNames.size),
                "rN" to DoubleArray(punishReasons.size),
                "rS" to DoubleArray(punishReasons.size)
            )
        }
    }

    // learning only from losses: what happens during a fight is held here, and only written into the profiles
    // if the fight turns out to be a loss. a win (often against a weaker player) teaches nothing and is dropped
    private class Pending(val name: String, val nKey: String, val sKey: String, val arm: Int, val reward: Double)
    private val pending = ArrayList<Pending>()
    private var pendingSince = 0L

    private fun record(nKey: String, sKey: String, arm: Int, reward: Double) {
        pending.add(Pending(currentName, nKey, sKey, arm, reward))
    }

    private fun apply(pnd: Pending) {
        val names = if (pnd.name.isEmpty()) listOf("*") else listOf(pnd.name, "*")
        for (name in names) {
            val p = profile(name)
            p[pnd.nKey]!![pnd.arm] += 1.0
            p[pnd.sKey]!![pnd.arm] += pnd.reward
        }
    }

    /**
     * The match result, from the end of game title. Only a loss is learned from: every setting that was in use is
     * scored with how it went (mostly badly), so next time the bot leans away from what it was doing when it lost.
     */
    @Synchronized
    fun matchResult(won: Boolean) {
        loadIfNeeded()
        if (won) {
            if (pending.isNotEmpty()) ChatUtils.info("Adaptive: won, nothing to learn (${pending.size} notes dropped)")
        } else if (pending.isNotEmpty()) {
            for (pnd in pending) apply(pnd)
            ChatUtils.info("Adaptive: lost, learned from ${pending.size} notes of this fight")
            save()
        }
        pending.clear()
    }

    /**
     * Epsilon-greedy choice. An arm's value is its mean reward against this opponent, blended with its mean reward
     * against everyone (worth PRIOR_WEIGHT samples) so sparse data doesn't swing the choice too hard.
     */
    /**
     * How often it tries something other than its current best. High while it knows little, it settles down as
     * it collects fights.
     */
    private fun epsilon(): Double {
        val n = profile("*")["sN"]?.sum() ?: 0.0
        return (0.30 - 0.004 * n).coerceIn(0.08, 0.30)
    }

    private fun pick(nKey: String, sKey: String, size: Int, default: Double): Int {
        if (RandomUtils.randomDoubleInRange(0.0, 1.0) < epsilon()) {
            return RandomUtils.randomIntInRange(0, size - 1)
        }
        val p = profile(if (currentName.isEmpty()) "*" else currentName)
        val g = profile("*")
        var best = 0
        var bestValue = -Double.MAX_VALUE
        for (i in 0 until size) {
            val gMean = if (g[nKey]!![i] > 0.0) g[sKey]!![i] / g[nKey]!![i] else default
            val value = (p[sKey]!![i] + PRIOR_WEIGHT * gMean) / (p[nKey]!![i] + PRIOR_WEIGHT)
            if (value > bestValue) {
                bestValue = value
                best = i
            }
        }
        return best
    }

    // ---------- persistence ----------

    private fun file(): File = File(DuckDueller.mc.mcDataDir, "config/duckdueller-adaptive.json")

    private fun valid(v: HashMap<String, DoubleArray>): Boolean {
        return v["sN"]?.size == strafeMults.size && v["sS"]?.size == strafeMults.size &&
                v["lN"]?.size == leadScales.size && v["lH"]?.size == leadScales.size &&
                v["gN"]?.size == rodRanges.size && v["gS"]?.size == rodRanges.size &&
                v["pN"]?.size == PRESSURE_ARMS && v["pS"]?.size == PRESSURE_ARMS &&
                v["yN"]?.size == styleWindows.size && v["yS"]?.size == styleWindows.size &&
                v["bN"]?.size == playNames.size && v["bS"]?.size == playNames.size
    }

    /**
     * Profiles saved by an older version don't have the newer learning tables, add empty ones so what was
     * already learned about strafing and the rod lead isn't thrown away
     */
    private fun fillMissing(v: HashMap<String, DoubleArray>) {
        if (v["gN"] == null) v["gN"] = DoubleArray(rodRanges.size)
        if (v["gS"] == null) v["gS"] = DoubleArray(rodRanges.size)
        if (v["pN"] == null) v["pN"] = DoubleArray(PRESSURE_ARMS)
        if (v["pS"] == null) v["pS"] = DoubleArray(PRESSURE_ARMS)
        if (v["yN"] == null) v["yN"] = DoubleArray(styleWindows.size)
        if (v["yS"] == null) v["yS"] = DoubleArray(styleWindows.size)
        if (v["bN"] == null) v["bN"] = DoubleArray(playNames.size)
        if (v["bS"] == null) v["bS"] = DoubleArray(playNames.size)
        if (v["aN"]?.size != aggroNames.size) v["aN"] = DoubleArray(aggroNames.size)
        if (v["aS"]?.size != aggroNames.size) v["aS"] = DoubleArray(aggroNames.size)
        if (v["rN"]?.size != punishReasons.size) v["rN"] = DoubleArray(punishReasons.size)
        if (v["rS"]?.size != punishReasons.size) v["rS"] = DoubleArray(punishReasons.size)
    }

    private fun loadIfNeeded() {
        if (loaded) return
        loaded = true
        try {
            val f = file()
            if (f.exists()) {
                val type = object : TypeToken<HashMap<String, HashMap<String, DoubleArray>>>() {}.type
                val data: HashMap<String, HashMap<String, DoubleArray>>? = Gson().fromJson(f.readText(), type)
                if (data != null) {
                    for ((k, v) in data) {
                        fillMissing(v)
                        if (valid(v)) profiles[k] = v
                    }
                }
            }
        } catch (e: Exception) {
            // a missing or corrupted file just means starting fresh
        }
    }

    private fun save() {
        try {
            if (profiles.size > 150) {
                val drop = profiles.entries
                    .filter { it.key != "*" }
                    .sortedBy { it.value["sN"]?.sum() ?: 0.0 }
                    .take(profiles.size - 150)
                    .map { it.key }
                for (k in drop) profiles.remove(k)
            }
            val f = file()
            f.parentFile?.mkdirs()
            f.writeText(Gson().toJson(profiles))
        } catch (e: Exception) {
            // not worth crashing over
        }
    }

}
