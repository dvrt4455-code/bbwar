package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.bot.DebugLog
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
            // somewhere on that face, not its exact centre - but always ON the face (an aim point past its edge
            // means the crosshair never lands on it and nothing ever gets placed)
            val aim = onFace(BwHuman.sloppy(hit, spot, 1.6), against, side)
            // place when the crosshair is on that face with last tick's aim (click first, turn after)
            if (clickFace(against, side)) { placeWaitSpot = null; return true }
            BwAim.lookAt(aim, 40f)
            // still not on it after a moment, though we're looking about right: place anyway (it was turning
            // and stalling here forever before)
            val now = System.currentTimeMillis()
            if (placeWaitSpot != spot) { placeWaitSpot = spot; placeWaitSince = now }
            // (only with the crosshair on that very block, just another face of it / an edge: a click at a
            // block we aren't looking at gets thrown back by the server - the vanishing blocks)
            val mo = mc.objectMouseOver
            val onBlock = mo != null && mo.typeOfHit == net.minecraft.util.MovingObjectPosition.MovingObjectType.BLOCK && mo.blockPos == against
            if (now - placeWaitSince > 450 && onBlock && lookingAt(aim, 6.0) && aimUnchangedThisTick() && aimSteady() && placeReady()) {
                if (mc.playerController.onPlayerRightClick(p, mc.theWorld, p.heldItem, against, side, aim)) {
                    p.swingItem()
                    lastPlaceAt = now
                    notePlaced(spot, "place")
                    placeWaitSpot = null
                    return true
                }
            }
            return false
        }
        return false
    }

    private var pillarBase: BlockPos? = null
    // every block we place, checked again a moment later: did the server keep it? (blocks vanishing = ghosts)
    private val recent = ArrayList<Triple<BlockPos, Long, String>>()
    var ghostCount = 0
    fun notePlaced(pos: BlockPos, how: String) { recent.add(Triple(pos, System.currentTimeMillis(), how)) }
    fun checkGhosts() {
        val now = System.currentTimeMillis()
        val it = recent.iterator()
        while (it.hasNext()) {
            val (pos, at, how) = it.next()
            if (now - at < 700) continue
            it.remove()
            if (!BwWorld.solid(pos) && mc.theWorld?.isBlockLoaded(pos) == true) {
                ghostCount++
                DebugLog.event("bedwars: block placed ($how) at $pos was taken back by the server (ghost #$ghostCount)")
            }
        }
    }
    private var lastPlaceAt = 0L

    /**
     * The aim hasn't moved much since last tick. The server checks a click against the rotation we sent LAST
     * tick: placing in the same tick as a big turn = a click at where we were looking before = taken back.
     */
    private var tickYaw = 0f
    private var tickPitch = 0f
    /** Call at the start of every tick, before anything turns the camera. */
    fun markTick() { mc.thePlayer?.let { tickYaw = it.rotationYaw; tickPitch = it.rotationPitch } }
    /** The camera hasn't moved yet this tick: what we're aiming at is what the server has from last tick. */
    fun aimUnchangedThisTick(): Boolean {
        val p = mc.thePlayer ?: return false
        return abs(net.minecraft.util.MathHelper.wrapAngleTo180_float(p.rotationYaw - tickYaw)) < 0.3f && abs(p.rotationPitch - tickPitch) < 0.3f
    }

    fun aimSteady(maxDeg: Float = 6f): Boolean {
        val p = mc.thePlayer ?: return false
        val dy = abs(net.minecraft.util.MathHelper.wrapAngleTo180_float(p.rotationYaw - p.prevRotationYaw))
        val dp = abs(p.rotationPitch - p.prevRotationPitch)
        return dy <= maxDeg && dp <= maxDeg
    }
    /** At most one block every 110 ms from these helpers: a burst of clicks is what the server throws back. */
    private fun placeReady() = System.currentTimeMillis() - lastPlaceAt >= 110
    private var placeWaitSpot: BlockPos? = null
    private var placeWaitSince = 0L

    /** Clamp a point onto a block face (inside its edges, on its plane). */
    fun onFace(v: Vec3, b: BlockPos, side: EnumFacing): Vec3 {
        fun c(x: Double, lo: Int) = x.coerceIn(lo + 0.15, lo + 0.85)
        var x = c(v.xCoord, b.x); var y = c(v.yCoord, b.y); var z = c(v.zCoord, b.z)
        when (side.axis) {
            EnumFacing.Axis.X -> x = b.x + 0.5 + side.frontOffsetX * 0.5
            EnumFacing.Axis.Y -> y = b.y + 0.5 + side.frontOffsetY * 0.5
            EnumFacing.Axis.Z -> z = b.z + 0.5 + side.frontOffsetZ * 0.5
        }
        return Vec3(x, y, z)
    }

    /** Is the camera pointing within this many degrees of that point? */
    fun lookingAt(v: Vec3, deg: Double): Boolean {
        val p = mc.thePlayer ?: return false
        val e = BwWorld.eyes()
        val d = e.distanceTo(v).coerceAtLeast(0.01)
        val l = p.getLook(1f)
        val dot = (l.xCoord * (v.xCoord - e.xCoord) + l.yCoord * (v.yCoord - e.yCoord) + l.zCoord * (v.zCoord - e.zCoord)) / d
        return dot >= Math.cos(Math.toRadians(deg))
    }

    /**
     * Emergency place (clutching while falling): put a block at this spot against any solid neighbour, as long
     * as we're already looking roughly at that face (within 35 degrees) - no waiting for the crosshair to land
     * exactly on it, there's no time for that when falling.
     */
    fun placeNow(spot: BlockPos): Boolean {
        val p = mc.thePlayer ?: return false
        if (BwWorld.solid(spot)) return true
        if (!BwWorld.holdBlocks()) return false
        val look = p.getLook(1f)
        val eyes = BwWorld.eyes()
        // one face to go for (not a different one every tick - that kept the camera whipping about)
        var bestF: EnumFacing? = null
        var bestHit: Vec3? = null
        var bestDot = -2.0
        for (f in PLACE_ORDER) {
            val against = spot.offset(f)
            if (!BwWorld.solid(against)) continue
            val side = f.opposite
            val hit = Vec3(against.x + 0.5 + side.frontOffsetX * 0.5, against.y + 0.5 + side.frontOffsetY * 0.5, against.z + 0.5 + side.frontOffsetZ * 0.5)
            val d = eyes.distanceTo(hit)
            if (d > 4.5) continue
            val dot = (look.xCoord * (hit.xCoord - eyes.xCoord) + look.yCoord * (hit.yCoord - eyes.yCoord) + look.zCoord * (hit.zCoord - eyes.zCoord)) / d
            if (dot > bestDot) { bestDot = dot; bestF = f; bestHit = hit }
        }
        val f = bestF ?: return false
        val hit = bestHit!!
        val against = spot.offset(f)
        val side = f.opposite
        // the normal way first: crosshair on the face (with last tick's aim)
        if (clickFace(against, side)) return true
        // else only with the aim settled on it and not turned this tick - otherwise the server takes it back
        if (bestDot >= Math.cos(Math.toRadians(10.0)) && aimUnchangedThisTick() && aimSteady() && placeReady()) {
            if (mc.playerController.onPlayerRightClick(p, mc.theWorld, p.heldItem, against, side, hit)) {
                p.swingItem()
                lastPlaceAt = System.currentTimeMillis()
                notePlaced(spot, "clutch")
                return true
            }
        }
        BwAim.lookAt(hit, 45f)
        return false
    }


    /** Tower straight up one block at a time (jump, place under our feet). Call every tick. */
    var pillarJumpAt = 0L
    fun pillarUp() {
        val p = mc.thePlayer ?: return
        if (!BwWorld.holdBlocks()) return
        val M = best.spaghetcodes.bbwar.bot.player.Movement
        if (p.onGround) {
            // stand on the middle of a solid block first (at a bridge tip our feet can be over the void, and a
            // block can't be placed under us there)
            val f = BwWorld.feet()
            var stand = f.down()
            if (!BwWorld.solid(stand)) {
                val around = ArrayList<BlockPos>()
                for (dx in -1..1) for (dz in -1..1) if (dx != 0 || dz != 0) around.add(f.down().add(dx, 0, dz))
                stand = around.filter { BwWorld.solid(it) }
                    .minByOrNull { (it.x + 0.5 - p.posX) * (it.x + 0.5 - p.posX) + (it.z + 0.5 - p.posZ) * (it.z + 0.5 - p.posZ) } ?: return
            }
            val dx = stand.x + 0.5 - p.posX
            val dz = stand.z + 0.5 - p.posZ
            if (abs(dx) > 0.2 || abs(dz) > 0.2) {
                M.startSneaking() // can't walk off while we shuffle over
                val yawR = Math.toRadians(p.rotationYaw.toDouble())
                val fwd = dx * -Math.sin(yawR) + dz * Math.cos(yawR)
                val left = dx * Math.cos(yawR) + dz * Math.sin(yawR)
                if (fwd > 0.1) { M.stopBackward(); M.startForward() } else if (fwd < -0.1) { M.stopForward(); M.startBackward() } else { M.stopForward(); M.stopBackward() }
                if (left > 0.1) { M.stopRight(); M.startLeft() } else if (left < -0.1) { M.stopLeft(); M.startRight() } else M.clearLeftRight()
                return
            }
            M.stopForward(); M.stopBackward(); M.clearLeftRight(); M.stopSneaking()
            // look straight down BEFORE jumping: the camera only turns so fast, and the block has to go in at
            // the top of the jump (last time it jumped while still turning and missed the place)
            BwAim.turnTo(p.rotationYaw, 88f, 40f)
            if (p.rotationPitch < 80f) return
            pillarBase = BwWorld.feet()
            pillarJumpAt = System.currentTimeMillis()
            M.singleJump(RandomUtils.randomIntInRange(90, 140))
            return
        }
        val base = pillarBase ?: return
        if (p.posY >= base.y + 1.0 && !BwWorld.solid(base)) {
            if (!placeAt(base)) {
                // the crosshair isn't on the block below yet: place against it directly (same as a click there)
                val below = base.down()
                val mo = mc.objectMouseOver
                if (BwWorld.solid(below) && p.rotationPitch > 82f && aimUnchangedThisTick() && aimSteady() && placeReady() && mo != null && mo.blockPos == below) {
                    val hit = Vec3(below.x + 0.5, below.y + 1.0, below.z + 0.5)
                    if (mc.playerController.onPlayerRightClick(p, mc.theWorld, p.heldItem, below, EnumFacing.UP, hit)) {
                        p.swingItem(); lastPlaceAt = System.currentTimeMillis(); notePlaced(base, "build up")
                    }
                }
            }
        }
        BwAim.turnTo(p.rotationYaw, 88f, 40f)
    }

    /**
     * Right-click the block face under the crosshair, like a real click: only if the crosshair (worked out
     * from the rotation the server already has) is on this block and this face.
     */
    fun clickFace(against: BlockPos, side: EnumFacing): Boolean {
        val p = mc.thePlayer ?: return false
        val mo = mc.objectMouseOver ?: return false
        if (mo.typeOfHit != net.minecraft.util.MovingObjectPosition.MovingObjectType.BLOCK) return false
        if (mo.blockPos != against || mo.sideHit != side) return false
        // click only with the aim the server already has (nothing turned yet this tick) and not mid-swing
        if (!aimUnchangedThisTick() || !aimSteady(12f)) return false
        if (!BwWorld.holdBlocks()) return false
        val placed = mc.playerController.onPlayerRightClick(p, mc.theWorld, p.heldItem, against, side, mo.hitVec)
        if (placed) { lastPlaceAt = System.currentTimeMillis(); notePlaced(against.offset(side), "click") }
        if (placed) p.swingItem()
        return placed
    }

    /** Keep mining this block (call every tick). Returns true once it's gone. */
    /**
     * Would breaking this block drop us? It's the block we stand on (or under our feet's edge) and below it is a
     * long fall. Standing on a bed's defence over the void and digging down is how it died ~10 times in one game.
     */
    fun floorWithDropBelow(pos: BlockPos): Boolean {
        val p = mc.thePlayer ?: return false
        if (pos.y != BwWorld.feet().y - 1) return false
        val bb = p.entityBoundingBox
        val under = pos.x + 1 > bb.minX && pos.x < bb.maxX && pos.z + 1 > bb.minZ && pos.z < bb.maxZ
        if (!under) return false
        for (k in 1..3) if (BwWorld.solid(pos.down(k))) return false
        return true
    }

    /** Blocks we hit for a long time and that never broke: the map's own (the server keeps them) - leave them. */
    val unbreakable: MutableSet<Long> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Long, Boolean>())
    private var miningPos: BlockPos? = null
    private var miningSince = 0L

    fun mine(pos: BlockPos): Boolean {
        val p = mc.thePlayer ?: return true
        if (BwWorld.air(pos) && !BwWorld.isBed(pos)) return true
        if (floorWithDropBelow(pos)) return false // never dig out our own floor over a drop
        if (unbreakable.contains(pos.toLong())) return true
        // hitting the same block for 8 s and it's still there (even end stone with a wooden pickaxe takes ~4 s):
        // it's part of the map, the server won't let it break
        val now = System.currentTimeMillis()
        if (miningPos != pos) { miningPos = pos; miningSince = now }
        else if (now - miningSince > 8000 && !BwWorld.isBed(pos)) {
            unbreakable.add(pos.toLong())
            miningPos = null
            DebugLog.event("bedwars: ${BwWorld.block(pos).localizedName} at $pos won't break (map block), leaving it")
            return true
        }
        BwWorld.holdToolFor(BwWorld.block(pos))
        val bed = BwWorld.isBed(pos)
        val face = faceToward(pos)
        // a bed is only 9/16 of a block tall: aim low on it (the middle of a full block is above it)
        val midY = if (bed) 0.28 else 0.5
        val hit = Vec3(
            pos.x + 0.5 + face.frontOffsetX * 0.45,
            pos.y + midY + (if (face == EnumFacing.UP) (if (bed) 0.28 else 0.45) else face.frontOffsetY * 0.45),
            pos.z + 0.5 + face.frontOffsetZ * 0.45
        )
        BwAim.lookAt(if (bed) hit else onFace(BwHuman.sloppy(hit, pos, 1.6), pos, face), 40f)
        // hit it where the crosshair is (what the server saw), not where we're still turning to. Either half
        // of a bed will do (breaking one breaks the whole bed)
        val mo = mc.objectMouseOver
        if (mo != null && mo.typeOfHit == net.minecraft.util.MovingObjectPosition.MovingObjectType.BLOCK &&
            (mo.blockPos == pos || (bed && BwWorld.isBed(mo.blockPos) && mo.blockPos.distanceSq(pos) <= 1.0))) {
            mc.playerController.onPlayerDamageBlock(mo.blockPos, mo.sideHit)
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
