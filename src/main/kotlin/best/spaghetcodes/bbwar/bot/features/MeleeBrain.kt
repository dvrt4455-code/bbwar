package best.spaghetcodes.bbwar.bot.features

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.block.material.Material
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.util.BlockPos
import net.minecraft.util.MathHelper
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Makes the fighting less robotic without making it weaker.
 *
 * The original re-decides its strafe every tick (away from the opponent's crosshair up close, a random key every
 * tick further out), so it mirrors every move they make instantly and in the same way every time. Here the bot
 * commits to a move for a while, notices a change in their aim only after a human reaction time (and not always),
 * sometimes keeps going, pauses or fakes the other way, and every match rolls its own style (how fast it reacts,
 * how long it holds a direction, how often it blockhits / w-taps). The best move is still the most common one.
 *
 * It also counters the low ground: up close, the player below wins trades. On the high ground the bot either drops
 * down onto them with a jump (falling hits are crits) or steps back so they have to climb to it; on the low ground
 * it doesn't hop up onto their level.
 */
object MeleeBrain {

    // ---- this match's style (rolled every game)
    private var reactMin = 140
    private var reactMax = 300
    private var reactChance = 0.8
    private var holdMin = 200
    private var holdMax = 650
    private var pauseChance = 0.12
    private var fakeChance = 0.08
    private var keepChance = 0.15
    var blockhitChance = 0.7
        private set
    var wTapChance = 0.8
        private set
    var comboStopDist = 2.7
        private set
    private var dropChance = 0.7

    // ---- strafe plan
    private var dir = 0 // -1 left, 1 right, 0 none
    private var until = 0L
    private var reactAt = 0L
    private var lastPreferred = 0

    // ---- low ground plan
    private var highPlan = 0 // 0 none, 1 drop onto them, 2 step back
    private var highPlanUntil = 0L
    private var dropJumped = false

    fun newMatch() {
        reactMin = RandomUtils.randomIntInRange(110, 190)
        reactMax = reactMin + RandomUtils.randomIntInRange(90, 200)
        reactChance = RandomUtils.randomDoubleInRange(0.65, 0.9)
        holdMin = RandomUtils.randomIntInRange(160, 280)
        holdMax = holdMin + RandomUtils.randomIntInRange(250, 550)
        pauseChance = RandomUtils.randomDoubleInRange(0.06, 0.16)
        fakeChance = RandomUtils.randomDoubleInRange(0.04, 0.12)
        keepChance = RandomUtils.randomDoubleInRange(0.1, 0.22)
        blockhitChance = RandomUtils.randomDoubleInRange(0.55, 0.85)
        wTapChance = RandomUtils.randomDoubleInRange(0.65, 0.9)
        comboStopDist = RandomUtils.randomDoubleInRange(2.45, 2.9)
        dropChance = RandomUtils.randomDoubleInRange(0.55, 0.8)
        dir = 0
        until = 0L
        reactAt = 0L
        lastPreferred = 0
        highPlan = 0
        highPlanUntil = 0L
    }

    /**
     * The side (-1 left, 1 right) away from where the opponent is aiming, as seen by us facing them, or 0 when
     * they're aiming right at us (within a few degrees).
     */
    fun awayFromTheirAim(me: EntityPlayer, opp: EntityPlayer): Int {
        val yawToMe = Math.toDegrees(atan2(me.posZ - opp.posZ, me.posX - opp.posX)).toFloat() - 90f
        val off = MathHelper.wrapAngleTo180_float(yawToMe - opp.rotationYaw)
        if (kotlin.math.abs(off) < 4f) return 0
        // off > 0: they'd have to turn to their right to hit us, so we're on their right = our left. go further left
        return if (off > 0) -1 else 1
    }

    /**
     * Which way to strafe now (-1 left, 1 right, 0 none). [preferred] is the best side (0 if there isn't one),
     * [melee] true up close (shorter commitments).
     */
    fun strafe(me: EntityPlayer, preferred: Int, melee: Boolean): Int {
        val now = System.currentTimeMillis()
        if (preferred != 0 && preferred != lastPreferred) {
            // their aim moved to the other side: notice it after a reaction time
            reactAt = now + RandomUtils.randomIntInRange(reactMin, reactMax)
        }
        if (preferred != 0) lastPreferred = preferred

        var replan = now >= until
        if (reactAt != 0L && now >= reactAt) {
            reactAt = 0L
            if (dir != lastPreferred && RandomUtils.randomDoubleInRange(0.0, 1.0) < reactChance) replan = true
        }
        if (dir != 0 && !sideFree(me, dir)) replan = true

        if (replan) {
            val best = if (lastPreferred != 0 && melee) lastPreferred else if (RandomUtils.randomBool()) 1 else -1
            val r = RandomUtils.randomDoubleInRange(0.0, 1.0)
            val scale = if (melee) 1.0 else 1.6
            when {
                r < pauseChance -> {
                    dir = 0
                    until = now + RandomUtils.randomIntInRange(110, 280)
                }
                r < pauseChance + fakeChance -> {
                    dir = -best
                    until = now + RandomUtils.randomIntInRange(130, 260)
                }
                r < pauseChance + fakeChance + keepChance && dir != 0 -> {
                    until = now + (RandomUtils.randomIntInRange(holdMin, holdMax) * scale * 0.7).toLong()
                }
                else -> {
                    dir = if (melee) best else -dir.let { if (it == 0) -best else it }
                    until = now + (RandomUtils.randomIntInRange(holdMin, holdMax) * scale).toLong()
                }
            }
            if (dir != 0 && !sideFree(me, dir)) {
                dir = if (sideFree(me, -dir)) -dir else 0
            }
        }
        return dir
    }

    /** a wall right beside us, or a 3+ block drop, on that side */
    private fun sideFree(me: EntityPlayer, side: Int): Boolean {
        val world = DuckDueller.mc.theWorld ?: return true
        val yaw = Math.toRadians(me.rotationYaw.toDouble())
        // right of where we look is (-cos, -sin) in x/z for minecraft's yaw
        val rx = -cos(yaw) * side
        val rz = -sin(yaw) * side
        for (d in listOf(0.7, 1.3)) {
            val x = me.posX + rx * d
            val z = me.posZ + rz * d
            val feet = BlockPos(x, me.posY + 0.1, z)
            if (world.getBlockState(feet).block.material.isSolid && world.getBlockState(feet.up()).block.material.isSolid) return false
            var drop = true
            for (dy in 1..3) {
                if (world.getBlockState(feet.down(dy)).block.material != Material.air) {
                    drop = false
                    break
                }
            }
            if (drop) return false
        }
        return true
    }

    /**
     * Low ground: returns what to do this tick up close:
     * 0 = nothing special, 1 = drop onto them (keep going forward, jump off for a crit), 2 = step back, 3 = we're
     * the one below, don't hop up.
     */
    fun lowGround(me: EntityPlayer, opp: EntityPlayer, distance: Float): Int {
        val now = System.currentTimeMillis()
        val dy = me.posY - opp.posY
        if (distance > 5.5f || !opp.onGround) {
            if (now > highPlanUntil) highPlan = 0
            return 0
        }
        if (dy < -0.5) return 3
        if (dy > 0.6 && dy < 4.0 && me.onGround) {
            if (highPlan == 0 || now > highPlanUntil) {
                highPlan = if (RandomUtils.randomDoubleInRange(0.0, 1.0) < dropChance) 1 else 2
                highPlanUntil = now + if (highPlan == 1) RandomUtils.randomIntInRange(700, 1300) else RandomUtils.randomIntInRange(250, 500)
                dropJumped = false
            }
            return highPlan
        }
        if (now > highPlanUntil) highPlan = 0
        return 0
    }

    /** jump off the edge once per drop plan, at a slightly random moment */
    fun shouldDropJump(distance: Float): Boolean {
        if (dropJumped || highPlan != 1) return false
        if (distance in 2.2f..4.2f && RandomUtils.randomDoubleInRange(0.0, 1.0) < 0.35) {
            dropJumped = true
            return true
        }
        return false
    }
}
