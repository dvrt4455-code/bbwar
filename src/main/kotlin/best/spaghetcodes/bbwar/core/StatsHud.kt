package best.spaghetcodes.bbwar.core

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.Session
import net.minecraft.util.EnumChatFormatting
import net.minecraftforge.client.event.RenderGameOverlayEvent
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import java.io.File

/**
 * Win / loss counter in the top left corner: this session, and all time (saved to config/bbwar-stats.txt).
 */
object StatsHud {
    private var loaded = false
    private var totalWins = 0
    private var totalLosses = 0
    private var seenWins = 0
    private var seenLosses = 0
    private var totalFinals = 0
    private var totalBeds = 0
    private var seenFinals = 0
    private var seenBeds = 0

    private fun file(): File = File(DuckDueller.mc.mcDataDir, "config/bbwar-stats.txt")

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val parts = file().readText().trim().split(" ")
            totalWins = parts.getOrNull(0)?.toIntOrNull() ?: 0
            totalLosses = parts.getOrNull(1)?.toIntOrNull() ?: 0
            totalFinals = parts.getOrNull(2)?.toIntOrNull() ?: 0
            totalBeds = parts.getOrNull(3)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            // no file yet
        }
    }

    private fun save() {
        try {
            file().writeText("$totalWins $totalLosses $totalFinals $totalBeds")
        } catch (e: Exception) {
        }
    }

    @SubscribeEvent
    fun onRender(ev: RenderGameOverlayEvent.Post) {
        if (ev.type != RenderGameOverlayEvent.ElementType.ALL) return
        if (DuckDueller.config?.showStatsHud == false) return
        val mc = DuckDueller.mc
        if (mc.thePlayer == null || mc.gameSettings.showDebugInfo) return
        load()

        // add whatever the session counter gained since the last frame to the all time totals
        if (Session.wins != seenWins || Session.losses != seenLosses || Session.finalKills != seenFinals || Session.bedsBroken != seenBeds) {
            totalFinals += (Session.finalKills - seenFinals).coerceAtLeast(0)
            totalBeds += (Session.bedsBroken - seenBeds).coerceAtLeast(0)
            seenFinals = Session.finalKills
            seenBeds = Session.bedsBroken
            totalWins += (Session.wins - seenWins).coerceAtLeast(0)
            totalLosses += (Session.losses - seenLosses).coerceAtLeast(0)
            seenWins = Session.wins
            seenLosses = Session.losses
            save()
        }

        val g = EnumChatFormatting.GREEN
        val r = EnumChatFormatting.RED
        val w = EnumChatFormatting.WHITE
        val y = EnumChatFormatting.YELLOW
        val a = EnumChatFormatting.AQUA
        mc.fontRendererObj.drawStringWithShadow("${w}Session: ${g}${Session.wins}W ${r}${Session.losses}L ${y}${Session.finalKills} finals ${a}${Session.bedsBroken} beds", 4f, 4f, 0xFFFFFF)
        mc.fontRendererObj.drawStringWithShadow("${w}All time: ${g}${totalWins}W ${r}${totalLosses}L ${y}${totalFinals} finals ${a}${totalBeds} beds", 4f, 14f, 0xFFFFFF)
    }
}
