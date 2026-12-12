package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.DebugLog
import best.spaghetcodes.bbwar.bot.player.Movement
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.util.BlockPos
import net.minecraft.util.EnumFacing
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Gets the player to a spot, one block at a time along the straightest path: walks where there's
 * ground, jumps up single steps, mines through walls, and bridges over the void (sneaking, so it
 * can't walk off the edge).
 */
object Navigator {

    enum class Status { MOVING, ARRIVED, STUCK, NO_BLOCKS }

    private val mc get() = DuckDueller.mc
    private val SIDES = listOf(EnumFacing.NORTH, EnumFacing.SOUTH, EnumFacing.EAST, EnumFacing.WEST)

    private var target: BlockPos? = null
    private var arrive = 1.0
    private var bridge = true
    private var bestDist = Double.MAX_VALUE
    private var lastProgressAt = 0L
    private var placeCooldown = 0
    private var lastTick = -1

    fun goTo(t: BlockPos, arriveWithin: Double, allowBridge: Boolean) {
        if (target == null || target != t) {
            bestDist = Double.MAX_VALUE
            lastProgressAt = System.currentTimeMillis()
        }
        target = t
        arrive = arriveWithin
        bridge = allowBridge
    }

    fun stop() {
        target = null
        Movement.stopForward()
        Movement.stopSneaking()
        Movement.stopSprinting()
        Movement.stopJumping()
    }

    fun distTo(t: BlockPos): Double {
        val p = mc.thePlayer
        val dx = t.x + 0.5 - p.posX
        val dz = t.z + 0.5 - p.posZ
        return sqrt(dx * dx + dz * dz)
    }

    /** Call once per game tick while navigating. */
    fun tick(): Status {
        val t = target ?: return Status.ARRIVED
        val p = mc.thePlayer ?: return Status.STUCK
        if (p.ticksExisted == lastTick) return Status.MOVING
        lastTick = p.ticksExisted
        if (placeCooldown > 0) placeCooldown--

        val dist = distTo(t)
        if (dist <= arrive) {
            stop()
            target = t // keep it, the caller decides
            return Status.ARRIVED
        }
        val now = System.currentTimeMillis()
        if (dist < bestDist - 0.4) {
            bestDist = dist
            lastProgressAt = now
        } else if (now - lastProgressAt > 5000) {
            DebugLog.event("bedwars nav: stuck ${"%.1f".format(dist)} blocks from $t")
            lastProgressAt = now
            return Status.STUCK
        }

        val f = BwWorld.feet()
        val dir = BwWorld.stepToward(f, t.x, t.z) ?: return Status.ARRIVED
        val c = f.offset(dir)
        val g = f.down()
        val cg = c.down()

        // ---- something in the way at body height
        if (BwWorld.solid(c) || BwWorld.solid(c.up())) {
            val canStepUp = BwWorld.solid(c) && !BwWorld.solid(c.up()) && !BwWorld.solid(c.up(2)) && !BwWorld.solid(f.up(2))
            if (canStepUp) {
                face(c, 10f)
                Movement.stopSneaking()
                Movement.startForward()
                if (p.onGround) Movement.singleJump(RandomUtils.randomIntInRange(120, 180))
            } else {
                Movement.stopForward()
                BwActions.mine(if (BwWorld.solid(c.up())) c.up() else c)
            }
            return Status.MOVING
        }

        // ---- no ground under us (hanging over an edge) or ahead: place a block there
        val need: BlockPos? = when {
            !BwWorld.solid(g) && p.onGround -> g
            !BwWorld.solid(cg) -> cg
            else -> null
        }
        if (need != null) {
            if (!bridge) {
                Movement.stopForward()
                return Status.STUCK
            }
            if (BwWorld.blockCount() == 0) {
                Movement.stopForward()
                return Status.NO_BLOCKS
            }
            Movement.stopSprinting()
            Movement.startSneaking() // sneaking: can't walk off the edge
            Movement.startForward()
            if (placeCooldown == 0 && BwActions.placeAt(need)) placeCooldown = 2
            return Status.MOVING
        }

        // ---- plain walking; sneak when the ground beside the next block is missing (on a bridge / near an edge)
        face(c, 18f)
        val edgy = SIDES.any { !BwWorld.solid(cg.offset(it)) }
        if (edgy) {
            Movement.stopSprinting()
            Movement.startSneaking()
        } else {
            Movement.stopSneaking()
            Movement.startSprinting()
        }
        Movement.startForward()
        return Status.MOVING
    }

    /** Turn toward the middle of a block, looking slightly down. */
    private fun face(c: BlockPos, pitch: Float) {
        val p = mc.thePlayer
        val yaw = Math.toDegrees(atan2(c.z + 0.5 - p.posZ, c.x + 0.5 - p.posX)).toFloat() - 90f
        BwAim.turnTo(yaw, pitch, 30f)
    }
}
