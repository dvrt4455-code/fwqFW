package best.spaghetcodes.duckdueller.core

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.Session
import best.spaghetcodes.duckdueller.bot.features.Adaptive
import net.minecraftforge.client.event.RenderGameOverlayEvent
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent

/**
 * Draws the win / loss counter in the top left corner of the screen
 */
object StatsHud {

    @SubscribeEvent
    fun onRender(ev: RenderGameOverlayEvent.Post) {
        if (ev.type != RenderGameOverlayEvent.ElementType.ALL) return
        if (DuckDueller.config?.showStatsHud == false) return
        val mc = DuckDueller.mc
        if (mc.thePlayer == null || mc.gameSettings.showDebugInfo) return

        // hudLines() loads the all time totals, so check after it: the counter stays up whenever there is anything
        // to show (it used to vanish after a restart with the bot off, because this session was still 0 - 0)
        val lines = ArrayList(Session.hudLines())
        if (DuckDueller.bot?.toggled() != true && Session.wins + Session.losses + Session.totalWins + Session.totalLosses == 0) return

        var y = 4f
        Adaptive.hudLine()?.let { lines.add(it) }
        if (DuckDueller.bot?.toggled() == true && DuckDueller.bot?.opponent() != null) {
            lines.add(best.spaghetcodes.duckdueller.bot.player.Mouse.swingDebug())
            lines.add("rod gate: ${best.spaghetcodes.duckdueller.bot.features.Tactics.gateWhy}${if (best.spaghetcodes.duckdueller.bot.features.Tactics.inMelee) " [MELEE]" else ""}")
        }
        for (line in lines) {
            mc.fontRendererObj.drawStringWithShadow(line, 4f, y, 0xFFFFFF)
            y += 10f
        }
    }

}
