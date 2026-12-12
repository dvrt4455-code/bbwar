package best.spaghetcodes.bbwar.bot

import java.lang.reflect.Method

/**
 * Works alongside the DuelSync mod (optional; nothing changes if it isn't installed).
 *
 * While a DuelSync duel is active (finding a match with a friend, or playing it), DuelSync
 * handles queueing, dodging, leaving and reconnecting. During that time the bot skips all of
 * its own queue/dodge/reconnect logic and lobby movement, and only fights.
 */
object DuelSyncBridge {
    private var looked = false
    private var isBusy: Method? = null

    fun active(): Boolean {
        if (!looked) {
            looked = true
            isBusy = try {
                Class.forName("com.duelsync.DuelSync").getMethod("isBusy")
            } catch (e: Throwable) {
                null
            }
        }
        return try {
            isBusy?.invoke(null) as? Boolean ?: false
        } catch (e: Throwable) {
            false
        }
    }
}
