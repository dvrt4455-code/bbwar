package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.DebugLog
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.scoreboard.ScorePlayerTeam
import net.minecraft.util.BlockPos

/**
 * Reads the Bed Wars sidebar ("R Red: ✔", "B Blue: 2", "G Green: ✘", "... YOU"): which teams still have
 * their bed, which are bedless with players left (final kills!), which are out. Teams are keyed by their colour
 * code (the "c" of "§c"), the same code the players' name tags use, so players can be matched to a line.
 */
object BwScoreboard {
    enum class State { BED, NO_BED, OUT }
    class Team(val code: Char, val name: String, val state: State, val alive: Int, val us: Boolean)

    private val mc get() = DuckDueller.mc
    var teams: Map<Char, Team> = emptyMap()
        private set
    private var lastRead = 0L
    private val logged = HashMap<Char, State>()

    private val LINE = Regex("^([A-Z]) ([A-Za-z]+): (.+)$")

    fun update() {
        val now = System.currentTimeMillis()
        if (now - lastRead < 1000) return
        lastRead = now
        val world = mc.theWorld ?: return
        val sb = world.scoreboard ?: return
        val obj = sb.getObjectiveInDisplaySlot(1) ?: return
        val out = HashMap<Char, Team>()
        for (score in sb.getSortedScores(obj)) {
            val raw = ScorePlayerTeam.formatPlayerName(sb.getPlayersTeam(score.playerName), score.playerName)
            val code = firstColour(raw) ?: continue
            val text = strip(raw).trim()
            val m = LINE.find(text) ?: continue
            var rest = m.groupValues[3].trim()
            val us = rest.endsWith("YOU")
            rest = rest.removeSuffix("YOU").trim()
            val state: State
            var alive = 0
            when {
                rest.startsWith("✔") || rest.startsWith("✓") -> state = State.BED
                rest.startsWith("✘") || rest.startsWith("✗") -> state = State.OUT
                rest.firstOrNull()?.isDigit() == true -> { state = State.NO_BED; alive = rest.takeWhile { it.isDigit() }.toInt() }
                else -> continue
            }
            out[code] = Team(code, m.groupValues[2], state, alive, us)
        }
        if (out.isEmpty()) return
        teams = out
        for (t in out.values) if (logged[t.code] != t.state) {
            logged[t.code] = t.state
            DebugLog.event("bedwars scoreboard: ${t.name}${if (t.us) " (us)" else ""} ${when (t.state) {
                State.BED -> "has its bed"; State.NO_BED -> "has NO bed, ${t.alive} left (final kills)"; State.OUT -> "is out" }}")
        }
    }

    /** Our own team's colour code (the line marked YOU). */
    fun ourCode(): Char? = teams.values.firstOrNull { it.us }?.code

    /** The colour code in a mob's name tag (Dream Defenders / Bedbugs are named in their team's colour). */
    fun nameCode(s: String): Char? = firstColour(s)

    /** The sidebar shows Bed Wars team lines ("R Red: ✔" ...): we're in a game, not a lobby. */
    fun hasTeamLines(): Boolean {
        val world = mc.theWorld ?: return false
        val sb = world.scoreboard ?: return false
        val obj = sb.getObjectiveInDisplaySlot(1) ?: return false
        return sb.getSortedScores(obj).any { score ->
            val raw = ScorePlayerTeam.formatPlayerName(sb.getPlayersTeam(score.playerName), score.playerName)
            LINE.find(strip(raw).trim()) != null
        }
    }

    fun reset() { teams = emptyMap(); logged.clear(); votes.clear() }

    /** The team colour code of a player (from their name tag's team prefix). */
    fun teamOf(e: EntityPlayer): Char? {
        val t = mc.theWorld?.scoreboard?.getPlayersTeam(e.name) ?: return null
        return firstColour(t.colorPrefix)
    }

    fun stateOf(e: EntityPlayer): State? = teamOf(e)?.let { teams[it]?.state }

    /** Teams that lost their bed but still have players: finish them. */
    fun bedlessCodes(): Set<Char> = teams.values.filter { it.state == State.NO_BED && !it.us }.map { it.code }.toSet()

    // which enemy bed belongs to which team: seen their players near it
    private val votes = HashMap<Long, HashMap<Char, Int>>()

    fun vote(bed: BlockPos, e: EntityPlayer) {
        val c = teamOf(e) ?: return
        val m = votes.getOrPut(bed.toLong()) { HashMap() }
        m[c] = (m[c] ?: 0) + 1
    }

    fun bedTeam(bed: BlockPos): Char? = votes[bed.toLong()]?.maxByOrNull { it.value }?.takeIf { it.value >= 3 }?.key

    /** This bed's team is known and the scoreboard says the bed is gone (or the team is out). */
    fun bedGone(bed: BlockPos): Boolean {
        val c = bedTeam(bed) ?: return false
        val s = teams[c]?.state ?: return false
        return s != State.BED
    }

    private fun firstColour(s: String): Char? {
        var i = s.indexOf('§')
        while (i >= 0 && i + 1 < s.length) {
            val c = s[i + 1].lowercaseChar()
            if (c in "0123456789abcdef") return c
            i = s.indexOf('§', i + 1)
        }
        return null
    }

    private fun strip(s: String) = s.replace(Regex("§."), "")
}
