package best.spaghetcodes.bbwar.bot

import best.spaghetcodes.bbwar.bot.player.Mouse
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.util.MathHelper
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Watches for anything that may look bot-like, mostly around the rod and the bow, and writes it to the debug log:
 * a '!!' line the moment it happens, and a summary at the end of the match.
 *
 * What it looks at:
 *  - camera: snaps (a big turn in one tick), the same turn speed several ticks in a row (a speed cap is visible as a
 *    perfectly constant speed), pitch jumping fast while aiming the rod
 *  - rod: switch -> cast time, cast -> back to sword time, aim error at the cast, casts sent before the aim arrived,
 *    how regular the casts are (the same rhythm every time)
 *  - bow: switch -> draw time, draw length, aim error at release, a draw with the camera dead still (no human holds
 *    perfectly still while tracking), how regular the shots are
 *  - clicks: CPS and how even the gaps between clicks are
 *  - item switches: switching faster than a hand could
 */
object HumanCheck {
    // per tick camera
    private var lastYaw = 0f
    private var lastPitch = 0f
    private var haveLast = false
    private var lastAbsYaw = -1f
    private var sameSpeedRun = 0
    private var snaps = 0
    private var sameSpeedRuns = 0
    private var ticks = 0

    // rod
    private var rodStartAt = 0L
    private var rodSwitchAt = 0L
    private var rodCastAt = 0L
    private var lastRodCastAt = 0L
    private var rodStartPitch = 0f
    private var rodMaxPitchSpeed = 0f
    private val rodSwitchToCast = ArrayList<Double>()
    private val rodCastToBack = ArrayList<Double>()
    private val rodErr = ArrayList<Double>()
    private val rodGaps = ArrayList<Double>()
    private val rodPitchRise = ArrayList<Double>()
    private var rodTimeouts = 0
    private var rodBlind = 0
    private var rodPitchSnaps = 0

    // bow
    private var bowStartAt = 0L
    private var bowSwitchAt = 0L
    private var bowDrawAt = 0L
    private var bowReleaseAt = 0L
    private var lastShotAt = 0L
    private var bowRotation = 0f
    private val bowSwitchToDraw = ArrayList<Double>()
    private val bowDraws = ArrayList<Double>()
    private val bowErr = ArrayList<Double>()
    private val bowGaps = ArrayList<Double>()
    private val bowReleaseToBack = ArrayList<Double>()
    private var bowStill = 0

    // clicks and switches
    private var lastClickAt = 0L
    private val clickGaps = ArrayList<Double>()
    private var lastSwitchAt = 0L
    private var fastSwitches = 0

    fun reset() {
        haveLast = false; lastAbsYaw = -1f; sameSpeedRun = 0; snaps = 0; sameSpeedRuns = 0; ticks = 0
        rodStartAt = 0L; rodSwitchAt = 0L; rodCastAt = 0L; lastRodCastAt = 0L
        rodSwitchToCast.clear(); rodCastToBack.clear(); rodErr.clear(); rodGaps.clear(); rodPitchRise.clear()
        rodTimeouts = 0; rodBlind = 0; rodPitchSnaps = 0
        bowStartAt = 0L; bowSwitchAt = 0L; bowDrawAt = 0L; bowReleaseAt = 0L; lastShotAt = 0L
        bowSwitchToDraw.clear(); bowDraws.clear(); bowErr.clear(); bowGaps.clear(); bowReleaseToBack.clear(); bowStill = 0
        lastClickAt = 0L; clickGaps.clear(); lastSwitchAt = 0L; fastSwitches = 0
    }

    /** once per game tick: our camera change since the last tick (also returned for the log line) */
    fun tick(me: EntityPlayer): FloatArray {
        if (!haveLast) {
            haveLast = true
            lastYaw = me.rotationYaw
            lastPitch = me.rotationPitch
            return floatArrayOf(0f, 0f)
        }
        ticks++
        val dy = MathHelper.wrapAngleTo180_float(me.rotationYaw - lastYaw)
        val dp = me.rotationPitch - lastPitch
        lastYaw = me.rotationYaw
        lastPitch = me.rotationPitch
        val ay = abs(dy)

        if (ay >= 40f || abs(dp) >= 25f) {
            snaps++
            DebugLog.flag("camera snap: ${"%.1f".format(dy)} yaw / ${"%.1f".format(dp)} pitch in one tick")
        }
        // the same (non-trivial) turn speed tick after tick: a speed cap showing
        if (ay > 2f && lastAbsYaw > 0f && abs(ay - lastAbsYaw) < 0.05f) {
            sameSpeedRun++
            if (sameSpeedRun == 3) {
                sameSpeedRuns++
                DebugLog.flag("camera turning at exactly ${"%.2f".format(ay)} deg/tick 4 ticks in a row (looks like a speed cap)")
            }
        } else {
            sameSpeedRun = 0
        }
        lastAbsYaw = ay

        if (Mouse.rodAiming) {
            if (abs(dp) > rodMaxPitchSpeed) rodMaxPitchSpeed = abs(dp)
            if (abs(dp) > 12f) {
                rodPitchSnaps++
                DebugLog.flag("rod aim: pitch moved ${"%.1f".format(dp)} deg in one tick")
            }
        }
        if (bowDrawAt != 0L && bowReleaseAt < bowDrawAt) bowRotation += ay + abs(dp)
        return floatArrayOf(dy, dp)
    }

    // ---------- rod ----------
    fun rodStart(me: EntityPlayer?) {
        rodStartAt = System.currentTimeMillis()
        rodSwitchAt = 0L
        rodStartPitch = me?.rotationPitch ?: 0f
        rodMaxPitchSpeed = 0f
        DebugLog.event("rod: start (pitch ${"%.1f".format(rodStartPitch)})")
    }

    fun rodSwitched() {
        rodSwitchAt = System.currentTimeMillis()
        DebugLog.event("rod: switched to the rod ${rodSwitchAt - rodStartAt}ms after start")
    }

    fun rodCast(me: EntityPlayer?, err: Float, timedOut: Boolean) {
        val now = System.currentTimeMillis()
        rodCastAt = now
        val s2c = if (rodSwitchAt > 0) (now - rodSwitchAt).toDouble() else -1.0
        if (s2c >= 0) rodSwitchToCast.add(s2c)
        rodErr.add(err.toDouble())
        val rise = (me?.rotationPitch ?: 0f) - rodStartPitch
        rodPitchRise.add(rise.toDouble())
        if (lastRodCastAt > 0 && now - lastRodCastAt < 5000) rodGaps.add((now - lastRodCastAt).toDouble())
        lastRodCastAt = now
        if (timedOut) rodTimeouts++
        DebugLog.event("rod: CAST ${s2c.toInt()}ms after the switch, aim err ${"%.1f".format(err)}, pitch ${"%.1f".format(me?.rotationPitch ?: 0f)} " +
            "(moved ${"%+.1f".format(rise)} while aiming, max ${"%.1f".format(rodMaxPitchSpeed)} deg/tick)${if (timedOut) ", aim never arrived (timed out)" else ""}")
        if (err > 6f) {
            rodBlind++
            DebugLog.flag("rod cast with the aim ${"%.1f".format(err)} deg off")
        }
        if (s2c in 0.0..45.0) DebugLog.flag("rod cast only ${s2c.toInt()}ms after switching to it")
    }

    fun rodBack() {
        val now = System.currentTimeMillis()
        if (rodCastAt > 0) {
            val d = (now - rodCastAt).toDouble()
            rodCastToBack.add(d)
            DebugLog.event("rod: back to the sword ${d.toInt()}ms after the cast")
        }
    }

    // ---------- bow ----------
    fun bowStart() {
        bowStartAt = System.currentTimeMillis()
        bowSwitchAt = 0L
        DebugLog.event("bow: start")
    }

    fun bowSwitched() {
        bowSwitchAt = System.currentTimeMillis()
        DebugLog.event("bow: switched to the bow ${bowSwitchAt - bowStartAt}ms after start")
    }

    fun bowDraw(holdMs: Int) {
        val now = System.currentTimeMillis()
        bowDrawAt = now
        bowRotation = 0f
        val s2d = if (bowSwitchAt > 0) (now - bowSwitchAt).toDouble() else -1.0
        if (s2d >= 0) bowSwitchToDraw.add(s2d)
        bowDraws.add(holdMs.toDouble())
        if (lastShotAt > 0) bowGaps.add((now - lastShotAt).toDouble())
        lastShotAt = now
        DebugLog.event("bow: DRAW for ${holdMs}ms, ${s2d.toInt()}ms after the switch")
    }

    fun bowRelease(err: Float) {
        val now = System.currentTimeMillis()
        bowReleaseAt = now
        bowErr.add(err.toDouble())
        DebugLog.event("bow: RELEASE after ${now - bowDrawAt}ms, aim err ${"%.1f".format(err)}, camera moved ${"%.1f".format(bowRotation)} deg during the draw")
        if (bowRotation < 0.5f && now - bowDrawAt > 400) {
            bowStill++
            DebugLog.flag("bow drawn with the camera dead still (${"%.2f".format(bowRotation)} deg in ${now - bowDrawAt}ms)")
        }
        if (err > 4f) DebugLog.flag("bow released with the aim ${"%.1f".format(err)} deg off")
    }

    fun bowBack() {
        val now = System.currentTimeMillis()
        if (bowReleaseAt > 0) {
            bowReleaseToBack.add((now - bowReleaseAt).toDouble())
            DebugLog.event("bow: back to the sword ${now - bowReleaseAt}ms after release")
        }
    }

    // ---------- clicks, switches ----------
    fun click() {
        val now = System.currentTimeMillis()
        if (lastClickAt > 0 && now - lastClickAt < 400) clickGaps.add((now - lastClickAt).toDouble())
        lastClickAt = now
    }

    fun switched(slot: Int, item: String) {
        val now = System.currentTimeMillis()
        val gap = now - lastSwitchAt
        if (DebugLog.active()) DebugLog.event("switch to slot $slot ($item)${if (lastSwitchAt > 0 && gap < 2000) ", ${gap}ms after the last switch" else ""}")
        if (lastSwitchAt > 0 && gap < 50) {
            fastSwitches++
            DebugLog.flag("two item switches ${gap}ms apart")
        }
        lastSwitchAt = now
    }

    // ---------- summary ----------
    private fun stats(name: String, v: List<Double>, unit: String): String {
        if (v.isEmpty()) return "#   $name: none"
        val mean = v.average()
        val sd = sqrt(v.map { (it - mean) * (it - mean) }.average())
        val cv = if (mean != 0.0) sd / abs(mean) else 0.0
        return "#   $name: n=${v.size} mean=${"%.1f".format(mean)}$unit sd=${"%.1f".format(sd)} min=${"%.1f".format(v.minOrNull())} " +
            "max=${"%.1f".format(v.maxOrNull())} spread=${"%.0f".format(cv * 100)}%"
    }

    private fun tooRegular(v: List<Double>, limit: Double): Boolean {
        if (v.size < 5) return false
        val mean = v.average()
        if (mean == 0.0) return false
        val sd = sqrt(v.map { (it - mean) * (it - mean) }.average())
        return sd / abs(mean) < limit
    }

    fun summary(): List<String> {
        val out = ArrayList<String>()
        out.add("# ===== SUMMARY: things that may look bot-like =====")
        out.add("# camera: $ticks ticks, $snaps snaps, $sameSpeedRuns runs of an exactly constant turn speed")
        out.add("# rod:")
        out.add(stats("switch -> cast", rodSwitchToCast, "ms"))
        out.add(stats("cast -> back to sword", rodCastToBack, "ms"))
        out.add(stats("aim error at the cast", rodErr, "deg"))
        out.add(stats("pitch change while aiming", rodPitchRise, "deg"))
        out.add(stats("time between casts", rodGaps, "ms"))
        out.add("#   casts before the aim arrived (timed out): $rodTimeouts, casts more than 6 deg off: $rodBlind, pitch jumps over 12 deg/tick: $rodPitchSnaps")
        out.add("# bow:")
        out.add(stats("switch -> draw", bowSwitchToDraw, "ms"))
        out.add(stats("draw length", bowDraws, "ms"))
        out.add(stats("aim error at release", bowErr, "deg"))
        out.add(stats("release -> back to sword", bowReleaseToBack, "ms"))
        out.add(stats("time between shots", bowGaps, "ms"))
        out.add("#   draws with the camera dead still: $bowStill")
        out.add("# clicks:")
        out.add(stats("gap between clicks", clickGaps, "ms"))
        if (clickGaps.isNotEmpty()) out.add("#   average CPS while clicking: ${"%.1f".format(1000.0 / clickGaps.average())}")
        out.add("# item switches under 50ms apart: $fastSwitches")

        val warn = ArrayList<String>()
        if (snaps > 0) warn.add("$snaps camera snaps")
        if (sameSpeedRuns > 0) warn.add("$sameSpeedRuns runs of an exactly constant turn speed (speed cap visible)")
        if (rodTimeouts > 0) warn.add("$rodTimeouts rod casts before the aim arrived")
        if (rodBlind > 0) warn.add("$rodBlind rod casts more than 6 deg off")
        if (rodPitchSnaps > 0) warn.add("$rodPitchSnaps pitch jumps over 12 deg/tick while aiming the rod")
        if (tooRegular(rodSwitchToCast, 0.12)) warn.add("switch -> cast time almost the same every time")
        if (tooRegular(rodCastToBack, 0.10)) warn.add("cast -> sword time almost the same every time")
        if (tooRegular(rodGaps, 0.10)) warn.add("rod casts at an almost fixed rhythm")
        if (bowStill > 0) warn.add("$bowStill bow draws with the camera dead still")
        if (tooRegular(bowDraws, 0.06)) warn.add("bow draw length almost the same every time")
        if (tooRegular(bowSwitchToDraw, 0.12)) warn.add("switch -> draw time almost the same every time")
        if (tooRegular(clickGaps, 0.12)) warn.add("click gaps very even")
        if (fastSwitches > 0) warn.add("$fastSwitches item switches under 50ms apart")
        out.add("# flagged: " + (if (warn.isEmpty()) "nothing" else warn.joinToString("; ")))
        return out
    }
}
