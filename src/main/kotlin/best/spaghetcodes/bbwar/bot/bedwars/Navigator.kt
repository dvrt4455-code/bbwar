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
    private var bridging = false       // were we placing blocks last tick (to hesitate when a bridge starts)
    private var sprintJumping = false  // this open-ground stretch: sprint-jump it
    private var miningPos: BlockPos? = null
    private var miningSince = 0L
    private var aroundUntil = 0L      // walking around a block we couldn't break
    private var aroundLeft = false

    fun goTo(t: BlockPos, arriveWithin: Double, allowBridge: Boolean) {
        if (target == null || target != t) {
            bestDist = Double.MAX_VALUE
            lastProgressAt = System.currentTimeMillis()
        }
        if (target != t) lastDir = null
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
        val dir = pickDirection(f, t) ?: return Status.ARRIVED
        val c = f.offset(dir)
        val g = f.down()
        val cg = c.down()

        // ---- something in the way at body height
        if (BwWorld.solid(c) || BwWorld.solid(c.up())) {
            val canStepUp = BwWorld.solid(c) && !BwWorld.solid(c.up()) && !BwWorld.solid(c.up(2)) && !BwWorld.solid(f.up(2))
            if (canStepUp) {
                face(c, BwHuman.walkPitch() - 6f)
                Movement.stopSneaking()
                Movement.startForward()
                if (p.onGround) Movement.singleJump(RandomUtils.randomIntInRange(120, 180))
            } else {
                val m = if (BwWorld.solid(c.up())) c.up() else c
                if (m != miningPos) {
                    miningPos = m
                    miningSince = now
                }
                // Hypixel map blocks can't be broken: if it's not coming off, walk around it instead
                if (now - miningSince > 1800) {
                    aroundLeft = !aroundLeft
                    aroundUntil = now + RandomUtils.randomIntInRange(600, 900)
                    miningSince = now + 1000
                    DebugLog.event("bedwars nav: can't break $m, going around ${if (aroundLeft) "left" else "right"}")
                }
                if (now < aroundUntil) {
                    val side = if (aroundLeft) dir.rotateYCCW() else dir.rotateY()
                    if (BwWorld.solid(f.offset(side).down()) && !BwWorld.solid(f.offset(side)) && !BwWorld.solid(f.offset(side).up())) {
                        if (aroundLeft) { Movement.stopRight(); Movement.startLeft() } else { Movement.stopLeft(); Movement.startRight() }
                        Movement.stopForward()
                        return Status.MOVING
                    }
                }
                Movement.clearLeftRight()
                Movement.stopForward()
                BwActions.mine(m)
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
            if (!bridging) {
                bridging = true
                sprintJumping = false
                BwHuman.maybeHesitate() // a moment's pause at the edge before starting to bridge
            }
            Movement.stopSprinting()
            Movement.startSneaking() // sneaking: can't walk off the edge
            if (BwHuman.hesitating()) Movement.stopForward() else Movement.startForward()
            if (placeCooldown == 0 && BwActions.placeAt(need)) placeCooldown = BwHuman.placeDelay()
            return Status.MOVING
        }
        if (now >= aroundUntil) Movement.clearLeftRight()
        if (bridging) {
            bridging = false
            // back on open ground: maybe sprint-jump this stretch, like players do
            sprintJumping = RandomUtils.randomDoubleInRange(0.0, 1.0) < BwHuman.sprintJumpChance
        }

        // ---- plain walking; sneak when the ground beside the next block is missing (on a bridge / near an edge)
        val edgy = SIDES.any { !BwWorld.solid(cg.offset(it)) }
        // on a bridge keep looking down at the blocks (no flicking up and down between every placed block)
        face(c, if (edgy && bridge) RandomUtils.randomDoubleInRange(74.0, 79.0).toFloat() else BwHuman.walkPitch())
        if (edgy) {
            Movement.stopSprinting()
            Movement.startSneaking()
        } else {
            Movement.stopSneaking()
            Movement.startSprinting()
            // sprint-jump across open ground (only where the next few blocks have ground and nothing in the way)
            if (sprintJumping && p.onGround && dist > 5 && clearAhead(f, dir, 3)) Movement.singleJump(RandomUtils.randomIntInRange(60, 110))
        }
        Movement.startForward()
        return Status.MOVING
    }

    private var lastDir: EnumFacing? = null

    /**
     * Which way to step. Keeps going the same way while that still gets us closer, and only turns once the
     * other axis is clearly further: a diagonal trip becomes a few long straight runs instead of a zig-zag
     * (a zig-zag bridge turns 90 degrees every block, which is slow and looks botted).
     */
    private fun pickDirection(f: BlockPos, t: BlockPos): EnumFacing? {
        val dx = t.x - f.x
        val dz = t.z - f.z
        if (dx == 0 && dz == 0) return null
        val last = lastDir
        if (last != null) {
            val along = if (last.axis == EnumFacing.Axis.X) dx * last.frontOffsetX else dz * last.frontOffsetZ
            val other = if (last.axis == EnumFacing.Axis.X) Math.abs(dz) else Math.abs(dx)
            if (along > 0 && other <= along + 8) return last
        }
        val d = BwWorld.stepToward(f, t.x, t.z)
        lastDir = d
        return d
    }

    /** The next n blocks in this direction have ground under them and room to pass. */
    private fun clearAhead(from: BlockPos, dir: EnumFacing, n: Int): Boolean {
        var c = from
        for (i in 1..n) {
            c = c.offset(dir)
            if (!BwWorld.solid(c.down()) || BwWorld.solid(c) || BwWorld.solid(c.up()) || BwWorld.solid(c.up(2))) return false
        }
        return true
    }

    /** Turn toward (roughly) the middle of a block, looking ahead/down by the given pitch. */
    private fun face(c: BlockPos, pitch: Float) {
        val p = mc.thePlayer
        val aim = BwHuman.sloppy(BwWorld.center(c), c, 2.5)
        val yaw = Math.toDegrees(atan2(aim.zCoord - p.posZ, aim.xCoord - p.posX)).toFloat() - 90f
        BwAim.turnTo(yaw, pitch, 30f)
    }
}
