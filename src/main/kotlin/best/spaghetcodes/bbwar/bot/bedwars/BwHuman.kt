package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.player.Movement
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.util.BlockPos
import net.minecraft.util.Vec3
import kotlin.math.sin

/**
 * Makes the Bed Wars bot move less like a machine. Every game rolls its own style (how fast it turns,
 * how sloppy its aim is, how often it pauses or sprint-jumps), and the camera always has a little slow
 * drift on top, like a hand on a mouse.
 */
object BwHuman {

    private val mc get() = DuckDueller.mc

    // ---- this game's style
    var turnSpeed = 30f          // top degrees per tick
        private set
    var aimSloppiness = 0.08     // how far from the exact point it aims (blocks)
        private set
    private var driftAmp = 0.5f  // degrees of slow camera drift
    private var phase1 = 0.0
    private var phase2 = 0.0
    var pauseChance = 0.25       // chance of a short hesitation before starting to bridge
        private set
    var sprintJumpChance = 0.35  // chance per open-ground stretch to sprint-jump
        private set
    var overshootChance = 0.25   // big turns sometimes go a bit too far, then come back
        private set
    private var walkPitchBase = 15f

    // ---- per stretch / idle state
    private var walkPitch = 15f
    private var nextPitchChangeAt = 0L
    private var nextIdleAt = 0L
    private var idleYaw = 0f
    private var idlePitch = 0f
    private var pauseUntil = 0L

    fun newGame() {
        turnSpeed = RandomUtils.randomDoubleInRange(22.0, 38.0).toFloat()
        aimSloppiness = RandomUtils.randomDoubleInRange(0.04, 0.14)
        driftAmp = RandomUtils.randomDoubleInRange(0.25, 0.8).toFloat()
        phase1 = RandomUtils.randomDoubleInRange(0.0, 6.28)
        phase2 = RandomUtils.randomDoubleInRange(0.0, 6.28)
        pauseChance = RandomUtils.randomDoubleInRange(0.12, 0.35)
        sprintJumpChance = RandomUtils.randomDoubleInRange(0.2, 0.6)
        overshootChance = RandomUtils.randomDoubleInRange(0.1, 0.35)
        walkPitchBase = RandomUtils.randomDoubleInRange(8.0, 24.0).toFloat()
        walkPitch = walkPitchBase
        pauseUntil = 0L
    }

    /** Slow, smooth camera drift (yaw, pitch) in degrees, different every game. */
    fun drift(): FloatArray {
        val t = System.currentTimeMillis() / 1000.0
        val y = (sin(t * 0.9 + phase1) * driftAmp + sin(t * 2.3 + phase2) * driftAmp * 0.4).toFloat()
        val p = (sin(t * 0.7 + phase2) * driftAmp * 0.6 + sin(t * 1.9 + phase1) * driftAmp * 0.3).toFloat()
        return floatArrayOf(y, p)
    }

    /** A point near this one (not the exact centre), the same each time for the same spot so it doesn't jitter. */
    fun sloppy(v: Vec3, key: BlockPos, scale: Double = 1.0): Vec3 {
        val h = (key.x * 73856093) xor (key.y * 19349663) xor (key.z * 83492791)
        val r = java.util.Random(h.toLong() xor phase1.toBits())
        val s = aimSloppiness * scale
        return Vec3(
            v.xCoord + (r.nextDouble() * 2 - 1) * s,
            v.yCoord + (r.nextDouble() * 2 - 1) * s,
            v.zCoord + (r.nextDouble() * 2 - 1) * s
        )
    }

    /** Where to look (pitch) while walking: changes now and then, not glued to one value. */
    fun walkPitch(): Float {
        val now = System.currentTimeMillis()
        if (now >= nextPitchChangeAt) {
            walkPitch = (walkPitchBase + RandomUtils.randomDoubleInRange(-8.0, 10.0)).toFloat().coerceIn(-5f, 40f)
            nextPitchChangeAt = now + RandomUtils.randomIntInRange(700, 2500)
        }
        return walkPitch
    }

    /** A short hesitation (e.g. before starting a bridge). True while it lasts. */
    fun hesitating(): Boolean = System.currentTimeMillis() < pauseUntil

    fun maybeHesitate() {
        if (RandomUtils.randomDoubleInRange(0.0, 1.0) < pauseChance) {
            pauseUntil = System.currentTimeMillis() + RandomUtils.randomIntInRange(120, 450)
        }
    }

    /** Ticks to wait between placing blocks (players aren't a metronome). */
    fun placeDelay(): Int = if (RandomUtils.randomDoubleInRange(0.0, 1.0) < 0.75) 2 else RandomUtils.randomIntInRange(3, 5)

    /**
     * Standing around (at the generator, waiting): look about now and then, sometimes a little hop or a step.
     * Call every tick while idle; it turns the camera itself.
     */
    fun idle(safeToStep: Boolean) {
        val p = mc.thePlayer ?: return
        val now = System.currentTimeMillis()
        if (now >= nextIdleAt) {
            nextIdleAt = now + RandomUtils.randomIntInRange(900, 3500)
            idleYaw = p.rotationYaw + RandomUtils.randomDoubleInRange(-70.0, 70.0).toFloat()
            idlePitch = RandomUtils.randomDoubleInRange(-12.0, 35.0).toFloat()
            val r = RandomUtils.randomDoubleInRange(0.0, 1.0)
            if (r < 0.12 && p.onGround) Movement.singleJump(RandomUtils.randomIntInRange(80, 140))
            else if (r < 0.22 && safeToStep) {
                if (RandomUtils.randomBool()) Movement.startLeft() else Movement.startRight()
                best.spaghetcodes.bbwar.utils.TimeUtils.setTimeout(fun () { Movement.clearLeftRight() }, RandomUtils.randomIntInRange(80, 200))
            }
        }
        BwAim.turnTo(idleYaw, idlePitch, turnSpeed * 0.35f)
    }
}
