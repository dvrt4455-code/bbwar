package best.spaghetcodes.bbwar.bot.features

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.DebugLog
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.entity.player.EntityPlayer
import net.minecraft.entity.projectile.EntityArrow
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Arrows, both ways.
 *
 * Dodging: the original only swapped A/D every 1-2s while they held a bow. Now:
 *  - arrows already in the air from them are simulated (same physics as the game: 0.99 drag, 0.05 gravity); one
 *    that would hit gets dodged sideways, to the side that gets out of its line fastest
 *  - while they're drawing, the bot changes direction at a random moment around when a real player lets go
 *    (and every so often after), so a pre-aimed lead shot misses; the timing is different every draw
 *
 * Shooting: the original only shot when the angle between our look and theirs was 20-70 degrees, so someone running
 * straight away (looking the same way as us) never got shot. Now it shoots when they're actually getting away
 * (moving away from us, or looking away) at range, when they're low and out of sword range, and back at them in a
 * bow duel.
 */
object BowBrain {

    // ---- their draw
    private var drawStartTick = -1
    private var nextJukeTick = -1
    private var jukeDir = 0
    private var jukeUntil = 0L

    // ---- incoming arrow
    private var dodgeDir = 0
    private var dodgeUntil = 0L
    private val dodged = HashSet<Int>()

    fun newMatch() {
        drawStartTick = -1
        nextJukeTick = -1
        jukeDir = 0
        jukeUntil = 0L
        dodgeDir = 0
        dodgeUntil = 0L
        dodged.clear()
    }

    private fun holdsBow(p: EntityPlayer): Boolean =
        p.heldItem != null && p.heldItem.unlocalizedName.lowercase().contains("bow")

    /** our right as a world x/z direction */
    private fun rightVec(me: EntityPlayer): DoubleArray {
        val yaw = Math.toRadians(me.rotationYaw.toDouble())
        return doubleArrayOf(-cos(yaw), -sin(yaw))
    }

    /**
     * Strafe for arrows this tick: -1 left, 1 right, 0 nothing to do. [current] is the side we're strafing now.
     */
    fun dodge(me: EntityPlayer, opp: EntityPlayer, current: Int): Int {
        val now = System.currentTimeMillis()

        // 1) an arrow of theirs that's going to hit us
        val world = DuckDueller.mc.theWorld
        if (world != null) {
            for (e in world.loadedEntityList) {
                if (e !is EntityArrow || e.shootingEntity != opp) continue
                if (dodged.contains(e.entityId)) continue
                val speed = sqrt(e.motionX * e.motionX + e.motionY * e.motionY + e.motionZ * e.motionZ)
                if (speed < 0.3) continue // stuck in the ground / spent
                val hitIn = ticksUntilHit(e, me) ?: continue
                if (hitIn < 2) continue // too late to do anything
                dodged.add(e.entityId)
                // perpendicular to the arrow, toward the side we're already off its line (or the way we're going)
                val hx = e.motionX
                val hz = e.motionZ
                val len = sqrt(hx * hx + hz * hz).coerceAtLeast(1e-4)
                val px = -hz / len
                val pz = hx / len
                val offX = me.posX - e.posX
                val offZ = me.posZ - e.posZ
                var side = offX * px + offZ * pz
                if (abs(side) < 0.15) {
                    // dead on: keep going the way we already move, else random
                    val r = rightVec(me)
                    val curWorld = current.toDouble()
                    side = if (current != 0) (r[0] * px + r[1] * pz) * curWorld else if (RandomUtils.randomBool()) 1.0 else -1.0
                }
                val sx = px * side
                val sz = pz * side
                val r = rightVec(me)
                dodgeDir = if (sx * r[0] + sz * r[1] > 0) 1 else -1
                dodgeUntil = now + RandomUtils.randomIntInRange(260, 420)
                DebugLog.event("arrow incoming, hits in $hitIn ticks: dodge ${if (dodgeDir > 0) "right" else "left"}")
                break
            }
        }
        if (dodged.size > 64) dodged.clear()
        if (now < dodgeUntil) return dodgeDir

        // 2) they're drawing: change direction around when they'll let go (different moment every draw)
        if (holdsBow(opp) && opp.isUsingItem) {
            val t = me.ticksExisted
            if (drawStartTick == -1) {
                drawStartTick = t
                nextJukeTick = t + RandomUtils.randomIntInRange(9, 20)
            }
            if (t >= nextJukeTick) {
                jukeDir = when {
                    RandomUtils.randomDoubleInRange(0.0, 1.0) < 0.15 -> current // sometimes don't (unreadable)
                    current != 0 -> -current
                    else -> if (RandomUtils.randomBool()) 1 else -1
                }
                jukeUntil = now + RandomUtils.randomIntInRange(250, 550)
                nextJukeTick = t + RandomUtils.randomIntInRange(7, 15)
            }
            if (now < jukeUntil && jukeDir != 0) return jukeDir
        } else {
            drawStartTick = -1
            if (now >= jukeUntil) jukeDir = 0
            if (now < jukeUntil && jukeDir != 0) return jukeDir
        }
        return 0
    }

    /** simulates the arrow; ticks until it passes through our body, or null if it misses */
    private fun ticksUntilHit(a: EntityArrow, me: EntityPlayer): Int? {
        var x = a.posX
        var y = a.posY
        var z = a.posZ
        var vx = a.motionX
        var vy = a.motionY
        var vz = a.motionZ
        // where we'll be if we keep moving like this
        val mvx = me.posX - me.prevPosX
        val mvz = me.posZ - me.prevPosZ
        for (t in 1..40) {
            x += vx
            y += vy
            z += vz
            vx *= 0.99
            vy *= 0.99
            vz *= 0.99
            vy -= 0.05
            val ex = me.posX + mvx * t
            val ez = me.posZ + mvz * t
            val dx = x - ex
            val dz = z - ez
            if (dx * dx + dz * dz < 0.75 * 0.75 && y > me.posY - 0.2 && y < me.posY + 2.0) return t
            if (y < me.posY - 6) return null
        }
        return null
    }

    /**
     * Whether to take a bow shot now (only called when not already using a projectile and arrows are left).
     * [distance] flat distance, [shots] arrows fired, [combo] our combo.
     */
    fun shouldShoot(me: EntityPlayer, opp: EntityPlayer, distance: Float): Boolean {
        if (distance < 7f || distance > 40f) return false
        // their movement relative to us: positive = getting away
        val dx = opp.posX - me.posX
        val dz = opp.posZ - me.posZ
        val len = sqrt(dx * dx + dz * dz).coerceAtLeast(1e-4)
        val awaySpeed = ((opp.posX - opp.prevPosX) * dx + (opp.posZ - opp.prevPosZ) * dz) / len
        // are they looking away from us (back turned)?
        val oyaw = Math.toRadians(opp.rotationYaw.toDouble())
        val lookX = -sin(oyaw)
        val lookZ = cos(oyaw)
        val lookingAway = (lookX * dx + lookZ * dz) / len > 0.35
        val myClosing = ((me.posX - me.prevPosX) * dx + (me.posZ - me.prevPosZ) * dz) / len
        val oppHp = opp.health
        val running = awaySpeed > 0.08 || (lookingAway && awaySpeed > -0.02)

        val reason = when {
            // running away / kiting: we won't catch them in time
            running && distance >= 9f -> "running away"
            // low and out of sword range: finish them
            oppHp <= 12f && distance >= 9f && myClosing < 0.2 -> "low hp ${"%.0f".format(oppHp)}"
            oppHp <= 12f && running -> "low hp running"
            // bow duel: they're shooting at us from range, shoot back
            holdsBow(opp) && distance >= 14f -> "bow duel"
            else -> null
        } ?: return false
        DebugLog.event("bow: $reason (d=${"%.1f".format(distance)}, their hp=${"%.0f".format(oppHp)})")
        return true
    }
}
