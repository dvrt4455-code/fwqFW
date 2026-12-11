package best.spaghetcodes.duckdueller.bot

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.features.OpponentModel
import best.spaghetcodes.duckdueller.bot.features.Tactics
import best.spaghetcodes.duckdueller.bot.player.Mouse
import net.minecraft.entity.player.EntityPlayer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/**
 * A flight recorder. While a match is going it writes one line per tick (distance, rod/melee decision, held item,
 * pressed keys, click state, health) plus a line for every notable event (cast, abort, flick, hit, miss, item
 * switch, zone change), to config/duckdueller-debug/game-<time>.log. Send a log to whoever is fixing the bot and
 * they can see exactly what it did and why instead of guessing from what it looked like.
 */
object DebugLog {

    private val lock = Any()
    private val buf = StringBuilder()
    private var file: File? = null
    private var startMs = 0L
    private var lastFlush = 0L

    private fun on(): Boolean = DuckDueller.config?.debugLog ?: true

    private fun dir(): File = File(DuckDueller.mc.mcDataDir, "config/duckdueller-debug")

    fun startGame() {
        if (!on()) return
        synchronized(lock) {
            try {
                flushLocked()
                val d = dir()
                d.mkdirs()
                // keep the last 8 matches
                d.listFiles()?.sortedBy { it.name }?.dropLast(7)?.forEach { it.delete() }
                val name = "game-" + SimpleDateFormat("yyyyMMdd-HHmmss").format(Date()) + ".log"
                file = File(d, name)
                startMs = System.currentTimeMillis()
                buf.setLength(0)
                buf.append("# DuckDueller debug log, one line per tick. d = distance, eff = predicted distance\n")
            } catch (e: Exception) {
                file = null
            }
        }
    }

    fun endGame(): String? {
        synchronized(lock) {
            val f = file ?: return null
            flushLocked()
            file = null
            return f.name
        }
    }

    private fun stamp(): String = String.format("%6d", System.currentTimeMillis() - startMs)

    fun event(msg: String) {
        if (file == null || !on()) return
        synchronized(lock) {
            buf.append(stamp()).append("  >> ").append(msg).append('\n')
        }
    }

    fun tick(me: EntityPlayer, opp: EntityPlayer, distance: Float, combo: Int, opponentCombo: Int) {
        if (file == null || !on()) return
        val gs = DuckDueller.mc.gameSettings
        fun k(down: Boolean, c: String) = if (down) c else "-"
        val held = (me.heldItem?.unlocalizedName ?: "none").removePrefix("item.")
        val oppHeld = (opp.heldItem?.unlocalizedName ?: "none").removePrefix("item.")
        val line = StringBuilder()
        line.append(stamp())
        line.append(" d=").append(String.format("%.2f", distance))
        line.append(" eff=").append(String.format("%.2f", OpponentModel.effectiveDistance(distance)))
        line.append(if (Tactics.inMelee) " MELEE" else " range")
        line.append(" gate=").append(Tactics.gateWhy.replace(' ', '_'))
        line.append(" held=").append(held)
        line.append(" opp=").append(oppHeld)
        line.append(" keys=")
            .append(k(gs.keyBindForward.isKeyDown, "W")).append(k(gs.keyBindBack.isKeyDown, "S"))
            .append(k(gs.keyBindLeft.isKeyDown, "A")).append(k(gs.keyBindRight.isKeyDown, "D"))
            .append(k(gs.keyBindJump.isKeyDown, "J")).append(k(me.isSprinting, "s"))
        line.append(" use=").append(if (gs.keyBindUseItem.isKeyDown) "down" else "up")
        line.append(" AC=").append(if (Mouse.leftACOn()) "on" else "off")
        line.append(" flags=")
            .append(k(Mouse.rodAiming, "A")).append(k(Mouse.isUsingProjectile(), "P")).append(k(Mouse.rClickDown, "R")).append(k(Mouse.isBlocking(), "B"))
        line.append(" hook=").append(if (me.fishEntity != null) "out" else "none")
        line.append(" hp=").append(String.format("%.0f/%.0f", me.health, opp.health))
        line.append(" combo=").append(combo).append("/").append(opponentCombo)
        line.append(" advantage=").append(Tactics.advantageScore)
        line.append(" miss=").append(if (Tactics.missRecently()) "recent" else "-")
        line.append(" opp:").append(OpponentModel.label())
        synchronized(lock) {
            buf.append(line).append('\n')
            val now = System.currentTimeMillis()
            if (now - lastFlush > 2000) flushLocked()
        }
    }

    // the disk write happens on its own thread: a write on the game thread (or the network thread waiting for the
    // lock) is a hitch the server can notice
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "duckdueller-debuglog").apply { isDaemon = true }
    }

    private fun flushLocked() {
        val f = file
        if (f == null || buf.isEmpty()) return
        val text = buf.toString()
        buf.setLength(0)
        lastFlush = System.currentTimeMillis()
        writer.execute {
            try {
                f.appendText(text)
            } catch (e: Exception) {
                // a debug log must never get in the way
            }
        }
    }
}
