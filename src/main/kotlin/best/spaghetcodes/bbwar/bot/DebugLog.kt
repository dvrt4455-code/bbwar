package best.spaghetcodes.bbwar.bot

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.player.Mouse
import net.minecraft.entity.player.EntityPlayer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Flight recorder: one line per game tick while a match is on, plus a line for every notable event (rod and bow
 * steps, item switches, hits), to config/bbwar-debug/game-<time>.log. At the end of the match HumanCheck adds a
 * summary of everything that may look bot-like (see HumanCheck). Writing happens on a background thread.
 */
object DebugLog {
    private val lock = Any()
    private val buf = StringBuilder()
    private var file: File? = null
    private var startMs = 0L
    private var lastFlush = 0L
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "bbwar-debuglog").apply { isDaemon = true } }

    private fun on(): Boolean = DuckDueller.config?.debugLog ?: true
    private fun dir(): File = File(DuckDueller.mc.mcDataDir, "config/bbwar-debug")

    fun active(): Boolean = file != null

    fun startGame() {
        if (!on()) return
        synchronized(lock) {
            try {
                flushLocked()
                val d = dir()
                d.mkdirs()
                // keep the last 15 matches
                d.listFiles()?.sortedBy { it.name }?.dropLast(14)?.forEach { it.delete() }
                file = File(d, "game-" + SimpleDateFormat("yyyyMMdd-HHmmss").format(Date()) + ".log")
                startMs = System.currentTimeMillis()
                buf.setLength(0)
                buf.append("# BBWar version ${best.spaghetcodes.bbwar.DuckDueller.VERSION}\n")
                buf.append("# DuckDueller debug log. one line per game tick: d = distance, rot = our yaw/pitch change this tick,\n")
                buf.append("# err = degrees from where the aim wants to be, flags P = projectile aim, A = rod aim, R = right click held\n")
                buf.append("# '!!' lines are things that may look bot-like. a summary is at the end\n")
            } catch (e: Exception) {
                file = null
            }
        }
        HumanCheck.reset()
    }

    fun endGame(result: String) {
        if (file == null) return
        event("GAME OVER: $result")
        for (line in HumanCheck.summary()) raw(line)
        synchronized(lock) {
            flushLocked()
            file = null
        }
    }

    private fun stamp(): String = String.format("%6d", System.currentTimeMillis() - startMs)

    fun event(msg: String) {
        if (file == null || !on()) return
        synchronized(lock) {
            buf.append(stamp()).append("  >> ").append(msg).append('\n')
            if (System.currentTimeMillis() - lastFlush > 1000) flushLocked()
        }
    }

    /** something that may look bot-like */
    fun flag(msg: String) {
        if (file == null || !on()) return
        synchronized(lock) { buf.append(stamp()).append("  !! ").append(msg).append('\n') }
    }

    private fun raw(line: String) {
        synchronized(lock) { buf.append(line).append('\n') }
    }

    fun tick(me: EntityPlayer, opp: EntityPlayer?, distance: Float, combo: Int, opponentCombo: Int, dyaw: Float, dpitch: Float) {
        if (file == null || !on()) return
        val gs = DuckDueller.mc.gameSettings
        fun k(down: Boolean, c: String) = if (down) c else "-"
        val held = (me.heldItem?.unlocalizedName ?: "none").removePrefix("item.")
        val oppHeld = (opp?.heldItem?.unlocalizedName ?: "none").removePrefix("item.")
        val line = StringBuilder()
        line.append(stamp())
        line.append(" pos=").append(String.format("%.2f,%.2f,%.2f", me.posX, me.posY, me.posZ)).append(if (me.onGround) "g" else "a")
        line.append(" d=").append(String.format("%.2f", distance))
        line.append(" held=").append(held)
        line.append(" opp=").append(oppHeld)
        line.append(" keys=")
            .append(k(gs.keyBindForward.isKeyDown, "W")).append(k(gs.keyBindBack.isKeyDown, "S"))
            .append(k(gs.keyBindLeft.isKeyDown, "A")).append(k(gs.keyBindRight.isKeyDown, "D"))
            .append(k(gs.keyBindJump.isKeyDown, "J")).append(k(me.isSprinting, "s")).append(k(gs.keyBindSneak.isKeyDown, "C"))
        line.append(" flags=").append(k(Mouse.isUsingProjectile(), "P")).append(k(Mouse.rodAiming, "A")).append(k(Mouse.rClickDown, "R"))
        line.append(" rot=").append(String.format("%+.1f/%+.1f", dyaw, dpitch))
        line.append(" pitch=").append(String.format("%.1f", me.rotationPitch))
        line.append(" err=").append(String.format("%.1f", Mouse.aimError))
        line.append(" hook=").append(if (me.fishEntity != null) "out" else "none")
        line.append(" hp=").append(String.format("%.0f/%.0f", me.health, opp?.health ?: 0f))
        line.append(" combo=").append(combo).append("/").append(opponentCombo)
        synchronized(lock) {
            buf.append(line).append('\n')
            if (System.currentTimeMillis() - lastFlush > 2000) flushLocked()
        }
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
            }
        }
    }
}
