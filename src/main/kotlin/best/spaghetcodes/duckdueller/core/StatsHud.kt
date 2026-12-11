package best.spaghetcodes.duckdueller.core

import best.spaghetcodes.duckdueller.DuckDueller
import best.spaghetcodes.duckdueller.bot.Session
import best.spaghetcodes.duckdueller.bot.features.Adaptive
import best.spaghetcodes.duckdueller.bot.features.Recovery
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
        if (DuckDueller.bot?.toggled() != true && Session.wins + Session.losses == 0) return

        val mc = DuckDueller.mc
        if (mc.thePlayer == null || mc.gameSettings.showDebugInfo) return

        var y = 4f
        val lines = ArrayList(Session.hudLines())
        Adaptive.hudLine()?.let { lines.add(it) }
        Recovery.label().let { if (it.isNotEmpty()) lines.add(it) }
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
