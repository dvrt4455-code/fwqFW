package best.spaghetcodes.duckdueller.bot

import best.spaghetcodes.duckdueller.DuckDueller
import com.google.gson.Gson
import net.minecraft.util.EnumChatFormatting
import java.io.File
import java.math.RoundingMode
import java.text.DecimalFormat

object Session {

    var wins = 0
    var losses = 0
    var startTime: Long = -1

    // all time totals, kept in config/duckdueller-stats.json
    var totalWins = 0
    var totalLosses = 0
    private var loaded = false

    private class Saved(val wins: Int = 0, val losses: Int = 0)

    private fun file(): File = File(DuckDueller.mc.mcDataDir, "config/duckdueller-stats.json")

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val f = file()
            if (f.exists()) {
                val saved = Gson().fromJson(f.readText(), Saved::class.java)
                if (saved != null) {
                    totalWins = saved.wins
                    totalLosses = saved.losses
                }
            }
        } catch (e: Exception) {
            // a missing or broken file just means starting from zero
        }
    }

    private fun save() {
        try {
            val f = file()
            f.parentFile?.mkdirs()
            f.writeText(Gson().toJson(Saved(totalWins, totalLosses)))
        } catch (e: Exception) {
            // not worth crashing over
        }
    }

    fun recordWin() {
        load()
        wins++
        totalWins++
        save()
    }

    fun recordLoss() {
        load()
        losses++
        totalLosses++
        save()
    }

    private fun ratio(w: Int, l: Int): String {
        val df = DecimalFormat("#.##")
        df.roundingMode = RoundingMode.DOWN
        return df.format(w.toFloat() / (if (l == 0) 1F else l.toFloat()))
    }

    /**
     * The lines of the on screen counter
     */
    fun hudLines(): List<String> {
        load()
        val g = EnumChatFormatting.GREEN
        val r = EnumChatFormatting.RED
        val p = EnumChatFormatting.LIGHT_PURPLE
        val x = EnumChatFormatting.RESET
        return listOf(
            "${EnumChatFormatting.GOLD}DuckDueller",
            "Session: ${g}${wins}W${x} - ${r}${losses}L${x}  ${p}${ratio(wins, losses)}${x}",
            "All time: ${g}${totalWins}W${x} - ${r}${totalLosses}L${x}  ${p}${ratio(totalWins, totalLosses)}${x}"
        )
    }

    fun getSession(): String {
        return "Session: ${EnumChatFormatting.GREEN}Wins: $wins${EnumChatFormatting.RESET} - ${EnumChatFormatting.RED}Losses: $losses${EnumChatFormatting.RESET} - W/L: ${EnumChatFormatting.LIGHT_PURPLE}${ratio(wins, losses)}${EnumChatFormatting.RESET}"
    }

}
