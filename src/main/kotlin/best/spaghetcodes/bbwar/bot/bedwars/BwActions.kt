package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import net.minecraft.util.BlockPos
import net.minecraft.util.EnumFacing
import net.minecraft.util.Vec3
import best.spaghetcodes.bbwar.utils.RandomUtils
import kotlin.math.abs

/** Placing and breaking blocks, looking at what we place / break like a player would. */
object BwActions {

    private val mc get() = DuckDueller.mc
    private val PLACE_ORDER = listOf(EnumFacing.DOWN, EnumFacing.NORTH, EnumFacing.SOUTH, EnumFacing.EAST, EnumFacing.WEST, EnumFacing.UP)

    /**
     * Place a block (from the hotbar) at this spot, against any solid neighbour. Turns toward the face first;
     * returns true once it was placed this tick.
     */
    fun placeAt(spot: BlockPos): Boolean {
        val p = mc.thePlayer ?: return false
        if (BwWorld.solid(spot)) return true
        if (!BwWorld.holdBlocks()) return false
        for (f in PLACE_ORDER) {
            val against = spot.offset(f)
            if (!BwWorld.solid(against)) continue
            val side = f.opposite // the face of 'against' that touches 'spot'
            val hit = Vec3(
                against.x + 0.5 + side.frontOffsetX * 0.5,
                against.y + 0.5 + side.frontOffsetY * 0.5,
                against.z + 0.5 + side.frontOffsetZ * 0.5
            )
            if (BwWorld.eyes().distanceTo(hit) > 4.4) continue
            // somewhere on that face, not its exact centre
            val off = BwAim.lookAt(BwHuman.sloppy(hit, spot, 1.6), 40f)
            if (off > 12f) return false // still turning
            val placed = mc.playerController.onPlayerRightClick(p, mc.theWorld, p.heldItem, against, side, hit)
            if (placed) p.swingItem()
            return placed
        }
        return false
    }

    private var pillarBase: BlockPos? = null

    /** Tower straight up one block at a time (jump, place under our feet). Call every tick. */
    fun pillarUp() {
        val p = mc.thePlayer ?: return
        if (!BwWorld.holdBlocks()) return
        if (p.onGround) {
            pillarBase = BwWorld.feet()
            BwAim.turnTo(p.rotationYaw, 88f, 40f)
            best.spaghetcodes.bbwar.bot.player.Movement.singleJump(RandomUtils.randomIntInRange(90, 140))
            return
        }
        val base = pillarBase ?: return
        BwAim.turnTo(p.rotationYaw, 88f, 40f)
        if (p.posY >= base.y + 1.05 && !BwWorld.solid(base)) placeAt(base)
    }

    /** Keep mining this block (call every tick). Returns true once it's gone. */
    fun mine(pos: BlockPos): Boolean {
        val p = mc.thePlayer ?: return true
        if (BwWorld.air(pos) && !BwWorld.isBed(pos)) return true
        BwWorld.holdToolFor(BwWorld.block(pos))
        val face = faceToward(pos)
        val hit = Vec3(
            pos.x + 0.5 + face.frontOffsetX * 0.45,
            pos.y + 0.5 + face.frontOffsetY * 0.45,
            pos.z + 0.5 + face.frontOffsetZ * 0.45
        )
        val off = BwAim.lookAt(BwHuman.sloppy(hit, pos, 1.6), 40f)
        if (off < 20f) {
            mc.playerController.onPlayerDamageBlock(pos, face)
            p.swingItem()
        }
        return false
    }

    /** The face of a block that points at us. */
    fun faceToward(pos: BlockPos): EnumFacing {
        val e = BwWorld.eyes()
        val dx = e.xCoord - (pos.x + 0.5)
        val dy = e.yCoord - (pos.y + 0.5)
        val dz = e.zCoord - (pos.z + 0.5)
        return when {
            abs(dy) > abs(dx) && abs(dy) > abs(dz) -> if (dy > 0) EnumFacing.UP else EnumFacing.DOWN
            abs(dx) > abs(dz) -> if (dx > 0) EnumFacing.EAST else EnumFacing.WEST
            else -> if (dz > 0) EnumFacing.SOUTH else EnumFacing.NORTH
        }
    }

    /** The first block between our eyes and this point (what we'd have to break to reach it), or null. */
    fun firstObstacle(target: BlockPos): BlockPos? {
        val hit = mc.theWorld.rayTraceBlocks(BwWorld.eyes(), BwWorld.center(target)) ?: return null
        val pos = hit.blockPos ?: return null
        return if (pos == target) null else pos
    }
}
