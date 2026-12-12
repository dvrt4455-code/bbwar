package best.spaghetcodes.bbwar.bot.features

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.DebugLog
import best.spaghetcodes.bbwar.bot.player.Mouse
import net.minecraft.entity.player.EntityPlayer

/**
 * "Throw When Opponent Low": once the opponent's health drops to the set value, the bot stops attacking for the rest
 * of the match (no swings, rod, bow or block hits) and lets them win. It keeps looking at them and moving, so it
 * doesn't just freeze. In boxing nobody loses health (first to 100 hits wins), so there it goes by our hit count.
 */
object ThrowMatch {

    @Volatile var active = false
        private set

    fun reset() {
        active = false
    }

    /** @param boxingHits hits we've landed this game in boxing, or -1 in other modes */
    fun tick(opp: EntityPlayer, boxingHits: Int = -1) {
        if (active || DuckDueller.config?.throwWhenLow != true) return
        if (boxingHits >= 0) {
            val limit = DuckDueller.config?.throwBoxingHits ?: 85
            if (boxingHits >= limit) throwNow("boxing: $boxingHits hits landed")
            return
        }
        val hp = opp.health
        if (hp > 0f && hp <= (DuckDueller.config?.throwHp ?: 4).toFloat()) {
            throwNow("opponent at ${"%.1f".format(hp)} hp")
        }
    }

    private fun throwNow(why: String) {
        active = true
        Mouse.stopLeftAC()
        Mouse.rClickUp()
        DebugLog.event("throwing: $why, no more attacks this match")
    }
}
