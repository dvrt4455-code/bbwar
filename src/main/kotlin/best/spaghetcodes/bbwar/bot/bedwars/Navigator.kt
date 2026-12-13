package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.DebugLog
import best.spaghetcodes.bbwar.bot.player.Movement
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.block.material.Material
import net.minecraft.util.BlockPos
import net.minecraft.util.EnumFacing
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Gets the player to a spot along a planned path (A* over the blocks): walks around walls and map
 * decorations, steps up single blocks, drops down small ledges, and only bridges where there's no ground.
 * It never digs through the map: the only blocks it may break are the ones [canBreak] allows (blocks
 * players placed this game, never near our own bed).
 */
object Navigator {

    enum class Status { MOVING, ARRIVED, STUCK, NO_BLOCKS }

    /** Which blocks we're allowed to break on the way (set by the bot). */
    var canBreak: (BlockPos) -> Boolean = { false }

    private val mc get() = DuckDueller.mc
    private val DIRS = listOf(EnumFacing.NORTH, EnumFacing.SOUTH, EnumFacing.EAST, EnumFacing.WEST)

    private var target: BlockPos? = null
    private var arrive = 1.0
    private var bridge = true

    private var path: List<BlockPos> = emptyList()
    private var idx = 0
    private var plannedAt = 0L
    private var offPathSince = 0L
    private var lastProgressAt = 0L
    private var bestDist = Double.MAX_VALUE
    private var placeCooldown = 0
    private var lastTick = -1
    private var bridging = false
    private var sprintJumping = false

    fun goTo(t: BlockPos, arriveWithin: Double, allowBridge: Boolean) {
        val old = target
        // a moving target (a player): only re-plan when it moved a few blocks
        if (old == null || old.distanceSq(t) > 9.0 || allowBridge != bridge) {
            path = emptyList()
            idx = 0
            bestDist = Double.MAX_VALUE
            lastProgressAt = System.currentTimeMillis()
            target = t
        }
        arrive = arriveWithin
        bridge = allowBridge
    }

    fun stop() {
        target = null
        path = emptyList()
        bridging = false
        bridgeDir = null
        Movement.stopBackward()
        Movement.stopForward()
        Movement.stopSneaking()
        Movement.stopSprinting()
        Movement.stopJumping()
        Movement.clearLeftRight()
    }

    fun distTo(t: BlockPos): Double {
        val p = mc.thePlayer
        val dx = t.x + 0.5 - p.posX
        val dz = t.z + 0.5 - p.posZ
        return sqrt(dx * dx + dz * dz)
    }

    // ------------------------------------------------------------------ following the path

    /** Call once per game tick while navigating. */
    fun tick(): Status {
        val t = target ?: return Status.ARRIVED
        val p = mc.thePlayer ?: return Status.STUCK
        if (p.ticksExisted == lastTick) return Status.MOVING
        lastTick = p.ticksExisted
        if (placeCooldown > 0) placeCooldown--
        val now = System.currentTimeMillis()

        val dist = distTo(t)
        if (dist <= arrive && abs(t.y - BwWorld.feet().y) <= 3) {
            stop()
            target = t // keep it, the caller decides
            return Status.ARRIVED
        }
        if (dist < bestDist - 0.4) {
            bestDist = dist
            lastProgressAt = now
        }
        if (now - lastProgressAt > 6000) {
            // remember where we got stuck so the next plan goes another way
            for (k in idx + 1..minOf(idx + 2, path.size - 1)) avoid[path[k].toLong()] = now + 45000
            // stuck here before: avoid the whole area around this spot (the same plan kept coming back - 136
            // re-plans in one game), and back out of it first
            val here = BwWorld.feet()
            val again = stuckSpots.count { it.second > now - 60000 && it.first.distanceSq(here) < 9.0 }
            stuckSpots.add(Pair(here, now))
            stuckSpots.removeAll { it.second < now - 60000 }
            if (again >= 1) {
                for (dx in -2..2) for (dy in -1..2) for (dz in -2..2) {
                    val b = here.add(dx, dy, dz)
                    if (b != here) avoid[b.toLong()] = now + 60000
                }
                backOutUntil = now + 700
            }
            DebugLog.event("bedwars nav: stuck ${"%.1f".format(dist)} blocks from $t, re-planning around it")
            lastProgressAt = now
            path = emptyList()
            Movement.clearAll()
            return Status.STUCK
        }

        // in the air from a build-up jump: hold still (no keys) until we land on the new block
        if (!p.onGround && now - BwActions.pillarJumpAt < 900) {
            Movement.stopForward(); Movement.stopBackward(); Movement.clearLeftRight(); Movement.stopSprinting()
            BwActions.pillarUp()
            return Status.MOVING
        }
        if (now < backOutUntil) {
            Movement.stopForward(); Movement.clearLeftRight(); Movement.startSneaking(); Movement.startBackward()
            return Status.MOVING
        } else if (backOutUntil != 0L) { backOutUntil = 0L; Movement.stopBackward(); Movement.stopSneaking() }
        val f = BwWorld.feet()
        // hanging past the edge mid-bridge (our feet are over the next, not yet placed, block): finish placing
        // it, whatever the path-tracking thinks
        if (bridging && bridge && p.onGround && !BwWorld.solid(f.down())) {
            val d = bridgeDir
            if (d != null && BwWorld.solid(f.down().offset(d.opposite))) return speedBridge(d)
        }

        // commit to the route: only plan again when it's used up, or now and then (15 s) in case the world
        // changed (new chunks loaded, someone broke our bridge). Re-planning all the time makes it waver.
        if (path.isEmpty() || idx >= path.size - 1 || (now - plannedAt > 15000 && !bridging)) {
            // nothing found last time: don't search again every single tick (it found nothing 857 times in a
            // row once) - wait a second and a half between tries
            if (path.size < 2 && now - plannedAt < 1500) { Movement.stopForward(); return if (!bridge || BwWorld.blockCount() == 0) Status.NO_BLOCKS else Status.MOVING }
            plan(f, t)
            if (path.size < 2) {
                Movement.stopForward()
                // can't get anywhere from here (and can't bridge): say so, the caller decides
                return if (!bridge || BwWorld.blockCount() == 0) Status.NO_BLOCKS else Status.MOVING
            }
        }

        // where are we on the path?
        var found = -1
        for (j in idx until minOf(idx + 6, path.size)) {
            val n = path[j]
            if (n.x == f.x && n.z == f.z && n.y == f.y) { found = j; break }
        }
        if (found < 0) for (j in idx until minOf(idx + 6, path.size)) {
            val n = path[j]
            if (n.x == f.x && n.z == f.z && abs(n.y - f.y) <= 1) { found = j; break }
        }
        if (found >= 0) {
            if (found > idx) lastProgressAt = now
            idx = found
            offPathSince = 0L
        } else {
            if (offPathSince == 0L) offPathSince = now
            if (now - offPathSince > 1200) { // knocked off / slipped: plan again from here
                offPathSince = 0L
                plan(f, t)
                return Status.MOVING
            }
        }
        if (idx >= path.size - 1) {
            path = emptyList()
            return Status.MOVING
        }
        val next = path[idx + 1]
        // ---- build straight up (the route climbs here): stand in the middle, jump, place under our feet
        if (next.x == f.x && next.z == f.z && next.y == f.y + 1 && (p.onGround || p.motionY > -0.1)) {
            // stuck building here (can't get a block down): plan another way round
            if (pillarSpot != f.toLong()) { pillarSpot = f.toLong(); pillarSince = now }
            else if (now - pillarSince > 3500) {
                DebugLog.event("bedwars nav: can't build up at $f, finding another way")
                pillarSpot = 0L
                avoid[next.toLong()] = now + 20000
                plan(f, t)
                return Status.MOVING
            }
            if (BwWorld.blockCount() == 0) return noBlocks()
            if (bridging) { bridging = false; bridgeDir = null; lastHeading = null }
            Movement.stopForward(); Movement.stopBackward(); Movement.stopSprinting(); Movement.stopSneaking()
            val cx = f.x + 0.5 - p.posX
            val cz = f.z + 0.5 - p.posZ
            if (p.onGround && (abs(cx) > 0.22 || abs(cz) > 0.22)) {
                strafeToward(cx, cz)
                return Status.MOVING
            }
            Movement.clearLeftRight()
            if (pillarLogAt != f.toLong()) {
                pillarLogAt = f.toLong()
                DebugLog.event("bedwars nav: building up at $f")
            }
            BwActions.pillarUp()
            lastProgressAt = now
            return Status.MOVING
        }
        val dir = BwWorld.stepToward(f, next.x, next.z)
        if (dir == null) {
            // the next spot is straight above or below us but we can't build/drop here: re-plan
            if (now - lastProgressAt > 1500) { plan(f, t); lastProgressAt = now }
            return Status.MOVING
        }

        // ---- a gap jump in the path: sprint at it and jump right at the edge
        val cur0 = path[idx]
        val gap = abs(next.x - cur0.x) + abs(next.z - cur0.z)
        if (gap > 1) {
            // face straight across first (standing on our block), get sprint speed, jump right at the edge
            val yaw = dir.horizontalIndex * 90f
            BwAim.turnTo(yaw, BwHuman.walkPitch(), 20f)
            Movement.stopSneaking()
            Movement.clearLeftRight()
            val along = p.posX * dir.frontOffsetX + p.posZ * dir.frontOffsetZ
            val edge = (cur0.x + 0.5) * dir.frontOffsetX + (cur0.z + 0.5) * dir.frontOffsetZ + 0.5
            // real speed (position change per tick; the motion fields are after friction and read low)
            val speed = sqrt((p.posX - p.prevPosX) * (p.posX - p.prevPosX) + (p.posZ - p.prevPosZ) * (p.posZ - p.prevPosZ))
            val yawErr = abs(net.minecraft.util.MathHelper.wrapAngleTo180_float(yaw - p.rotationYaw))
            if (bridging) { bridging = false; bridgeDir = null; lastHeading = null }
            if (!p.onGround) {
                // in the air: straight on; once over the landing block, let go of W (and brake) so we don't
                // fly past a narrow landing
                Movement.clearLeftRight()
                val landC = (next.x + 0.5) * dir.frontOffsetX + (next.z + 0.5) * dir.frontOffsetZ
                if (along > landC - 0.35) {
                    Movement.stopForward(); Movement.stopSprinting()
                    if (along > landC) Movement.startBackward() else Movement.stopBackward()
                }
                return Status.MOVING
            }
            Movement.stopBackward()
            if (yawErr > 12f) {
                Movement.stopForward(); Movement.stopBackward(); Movement.stopSprinting()
                return Status.MOVING
            }
            // too slow and already at the edge: back up for a run-up, once, then commit to the jump
            if (!gapCommitted && gap - 1 >= 2 && speed < 0.2 && along > edge - 0.9) runUp = true
            if (runUp) {
                Movement.stopForward(); Movement.stopSprinting(); Movement.startBackward()
                if (along < edge - 1.8 || !BwWorld.solid(BwWorld.feet().down().offset(dir.opposite))) { runUp = false; gapCommitted = true }
                return Status.MOVING
            }
            Movement.stopBackward()
            if (gap - 1 >= 2) Movement.startSprinting() else Movement.stopSprinting()
            Movement.startForward()
            if (along > edge - 0.25) {
                gapCommitted = false
                Movement.singleJump(RandomUtils.randomIntInRange(90, 140))
                DebugLog.event("bedwars nav: jumping a ${gap - 1}-block gap")
            }
            return Status.MOVING
        }

        // ---- something in the way (changed since we planned)
        if (!passable(next) || !passable(next.up())) {
            val block = if (!passable(next.up())) next.up() else next
            val canStepUp = BwWorld.solid(next) && passable(next.up()) && passable(next.up(2)) && passable(f.up(2))
            if (lastBlockedAt != next.toLong() || (canStepUp && now - lastBlockedReplan > 3000)) {
                // try a way over / round it first (once): mining is the last resort
                lastBlockedReplan = now
                lastBlockedAt = next.toLong()
                plan(f, t)
                return Status.MOVING
            }
            if (BwWorld.solid(block) && canBreak(block)) {
                Movement.stopForward()
                BwActions.mine(block)
            } else {
                plan(f, t)
            }
            return Status.MOVING
        }

        // ---- step up
        if (next.y > f.y) {
            // a step up: face it squarely, walk (no sprint, no strafing - a missed step over the void is death),
            // jump once lined up and right at it
            face(next, BwHuman.walkPitch() - 6f)
            Movement.stopSneaking()
            Movement.stopSprinting()
            Movement.clearLeftRight()
            val sx = next.x + 0.5 - p.posX
            val sz = next.z + 0.5 - p.posZ
            val sd = sqrt(sx * sx + sz * sz)
            val want = Math.toDegrees(atan2(sz, sx)).toFloat() - 90f
            val err = abs(net.minecraft.util.MathHelper.wrapAngleTo180_float(want - p.rotationYaw))
            if (err < 30f) Movement.startForward() else Movement.stopForward()
            if (p.onGround && err < 20f && sd < 1.4) Movement.singleJump(RandomUtils.randomIntInRange(120, 180))
            return Status.MOVING
        }

        // ---- no ground ahead at this level: speed bridge
        if (next.y == f.y && !BwWorld.solid(next.down())) {
            if (!bridge) {
                Movement.stopForward()
                path = emptyList()
                return Status.MOVING
            }
            if (!bridging) {
                bridging = true
                sprintJumping = false
                Movement.stopForward()
                Movement.stopSprinting()
            }
            // standing on a block boundary the "next step" can flip between two directions every moment: once
            // bridging, don't swap to a direction that leads away from the target (keep the one we have)
            var bd = dir
            val old = bridgeDir
            if (old != null && old != dir && bridging) {
                val tx = t.x - f.x
                val tz = t.z - f.z
                val dotNew = dir.frontOffsetX * tx + dir.frontOffsetZ * tz
                val dotOld = old.frontOffsetX * tx + old.frontOffsetZ * tz
                if (dotNew < 0 && dotOld >= 0) bd = old
            }
            bridgeDir = bd
            return speedBridge(bd)
        }
        if (bridging) {
            bridging = false
            bridgeDir = null
            lastHeading = null
            DebugLog.event("bedwars bridge: done, $placedCount placed so far, $ghosts removed by the server")
            Movement.stopBackward()
            Movement.stopSneaking()
            Movement.clearLeftRight()
            sprintJumping = RandomUtils.randomDoubleInRange(0.0, 1.0) < BwHuman.sprintJumpChance
        }

        // ---- walking (or dropping down a ledge)
        // Keys and camera are separate, like a player: the keys always push us toward where we're going
        // (W/A/S/D picked from where we face right now), while the camera turns at its own pace. So we never
        // stand still waiting for the camera, and never walk the wrong way while it turns.
        if (stealth) Movement.startSneaking() else if (!edgeSneak) Movement.stopSneaking()
        val narrow = DIRS.any { !BwWorld.solid(next.down().offset(it)) } || DIRS.any { !BwWorld.solid(f.down().offset(it)) }
        val cur = path[idx]
        val prevDir = if (idx > 0) BwWorld.stepToward(path[idx - 1], cur.x, cur.z) else null
        val cornerDist = sqrt((cur.x + 0.5 - p.posX) * (cur.x + 0.5 - p.posX) + (cur.z + 0.5 - p.posZ) * (cur.z + 0.5 - p.posZ))
        // where to go: open ground -> the furthest route point in a straight line; a corner on a narrow path ->
        // the middle of the corner block first; otherwise the next step (with centring on narrow paths)
        val far = if (!narrow) furthestStraight(f) else null
        // follow the route like a player: steer at a point a little way further along it ("pure pursuit"). On
        // open ground, at the furthest route point we can see in a straight line instead.
        val carrot = if (far != null) doubleArrayOf(far.x + 0.5, far.z + 0.5) else pursuit(p.posX, p.posZ, if (narrow) 0.9 else 1.6)
        val gx = carrot[0] - p.posX
        val gz = carrot[1] - p.posZ
        val atCorner = false
        // the camera looks a bit further along the route than the feet go (players look where they're going)
        val view = if (far != null) carrot else pursuit(p.posX, p.posZ, 3.0)
        val lookYaw = Math.toDegrees(atan2(view[1] - p.posZ, view[0] - p.posX)).toFloat() - 90f
        BwAim.turnTo(lookYaw, BwHuman.walkPitch(), 20f)
        // walked into something (a 1-block step the smoothed line cut across): jump it if there's room above;
        // still blocked after a moment: steer at the next step's centre instead of the smoothed line
        var mx = gx
        var mz = gz
        if (p.isCollidedHorizontally && p.onGround) {
            if (bumpSince == 0L) bumpSince = now
            val ux = gx / sqrt(gx * gx + gz * gz).coerceAtLeast(0.01)
            val uz = gz / sqrt(gx * gx + gz * gz).coerceAtLeast(0.01)
            val front = BlockPos(p.posX + ux * 0.7, p.posY + 0.5, p.posZ + uz * 0.7)
            if (BwWorld.solid(front) && passable(front.up()) && passable(front.up(2)) && passable(f.up(2)))
                Movement.singleJump(RandomUtils.randomIntInRange(90, 140))
            if (now - bumpSince > 700) {
                mx = next.x + 0.5 - p.posX
                mz = next.z + 0.5 - p.posZ
            }
        } else if (p.onGround) bumpSince = 0L
        val forwardish = moveToward(mx, mz, !atCorner && !stealth)
        // sprint-jump clear straight stretches when we're facing the way we go
        val gd = sqrt(gx * gx + gz * gz)
        if (!narrow && forwardish && p.onGround && dist > 4 && gd > 3.5 && landingSafe(gx / gd, gz / gd) && RandomUtils.randomIntInRange(0, 99) < 85)
            Movement.singleJump(RandomUtils.randomIntInRange(60, 110))
        return Status.MOVING
    }

    /**
     * The point [look] blocks further along the route (horizontally) than where we are closest to it.
     */
    private fun pursuit(px: Double, pz: Double, look: Double): DoubleArray {
        val from = maxOf(0, idx - 1)
        val to = minOf(path.size - 1, idx + 10)
        if (to <= from) return doubleArrayOf(path[to].x + 0.5, path[to].z + 0.5)
        // closest point on the route's segments
        var bestSeg = from
        var bestT = 0.0
        var bestD = Double.MAX_VALUE
        for (k in from until to) {
            val ax = path[k].x + 0.5; val az = path[k].z + 0.5
            val bx = path[k + 1].x + 0.5; val bz = path[k + 1].z + 0.5
            val dx = bx - ax; val dz = bz - az
            val len2 = dx * dx + dz * dz
            val t = if (len2 < 1e-6) 0.0 else (((px - ax) * dx + (pz - az) * dz) / len2).coerceIn(0.0, 1.0)
            val cx = ax + dx * t; val cz = az + dz * t
            val d = (px - cx) * (px - cx) + (pz - cz) * (pz - cz)
            if (d < bestD) { bestD = d; bestSeg = k; bestT = t }
        }
        // walk [look] further along
        var left = look
        var k = bestSeg
        var t = bestT
        while (k < to) {
            val ax = path[k].x + 0.5; val az = path[k].z + 0.5
            val bx = path[k + 1].x + 0.5; val bz = path[k + 1].z + 0.5
            val segLen = sqrt((bx - ax) * (bx - ax) + (bz - az) * (bz - az))
            val rest = segLen * (1 - t)
            if (rest >= left && segLen > 1e-6) {
                val tt = t + left / segLen
                return doubleArrayOf(ax + (bx - ax) * tt, az + (bz - az) * tt)
            }
            left -= rest
            k++
            t = 0.0
        }
        return doubleArrayOf(path[to].x + 0.5, path[to].z + 0.5)
    }

    /**
     * Press the movement keys that best push us along this world direction, given where we face now.
     * Returns true if that's (nearly) straight forward. Sprints only when going forward.
     */
    private fun moveToward(wx: Double, wz: Double, sprintOk: Boolean): Boolean {
        val p = mc.thePlayer
        val len = sqrt(wx * wx + wz * wz)
        if (len < 0.05) {
            Movement.stopForward(); Movement.stopBackward(); Movement.clearLeftRight()
            return false
        }
        val yawR = Math.toRadians(p.rotationYaw.toDouble())
        val fx = -Math.sin(yawR); val fz = Math.cos(yawR)   // forward
        val lx = Math.cos(yawR); val lz = Math.sin(yawR)     // left
        val f = (wx * fx + wz * fz) / len
        val l = (wx * lx + wz * lz) / len
        if (f > 0.38) { Movement.stopBackward(); Movement.startForward() }
        else if (f < -0.38) { Movement.stopForward(); Movement.startBackward() }
        else { Movement.stopForward(); Movement.stopBackward() }
        if (l > 0.38) { Movement.stopRight(); Movement.startLeft() }
        else if (l < -0.38) { Movement.stopLeft(); Movement.startRight() }
        else Movement.clearLeftRight()
        // never walk into the void: if there's no ground (within 7 blocks down) just ahead of where these
        // keys take us, sneak (sneaking can't walk off an edge) until the route says otherwise
        val spd = sqrt((p.posX - p.prevPosX) * (p.posX - p.prevPosX) + (p.posZ - p.prevPosZ) * (p.posZ - p.prevPosZ))
        val ahead = 0.55 + spd * 3
        val ax = p.posX + wx / len * ahead
        val az = p.posZ + wz / len * ahead
        var ground = false
        for (k in 0..7) if (BwWorld.solid(BlockPos(ax, p.posY - 0.5 - k, az))) { ground = true; break }
        if (!ground && p.onGround) {
            if (!edgeSneak) DebugLog.event("bedwars nav: void just ahead, sneaking")
            edgeSneak = true
            Movement.startSneaking(); Movement.stopSprinting()
            return false
        }
        if (edgeSneak) { edgeSneak = false; if (!stealth) Movement.stopSneaking() }
        if (sprintOk && f > 0.85) Movement.startSprinting() else Movement.stopSprinting()
        return f > 0.95
    }

    // ------------------------------------------------------------------ speed bridging

    private var bridgeDir: EnumFacing? = null
    private var crouchedAt = 0L
    private var lastPlaceAt = 0L
    private var bridgeYawOff = 0f
    private var bridgePitch = 81f
    private var crouchTicks = 0
    private var lastPlaced: BlockPos? = null
    private var ghosts = 0
    private var placedCount = 0

    private var pillarLogAt = 0L
    private var lastBlockedReplan = 0L
    private var lastBlockedAt = 0L
    private val stuckSpots = ArrayList<Pair<BlockPos, Long>>()
    private var backOutUntil = 0L
    /** Sneak while walking (close to an enemy bed: name tag hidden). */
    var stealth = false
    private var bumpSince = 0L
    private var edgeSneak = false
    private var runUp = false
    private var gapCommitted = false

    /** Until then, routes don't drop more than 2 blocks (we just built up on purpose: stay up there). */
    private var pillarSpot = 0L
    private var pillarSince = 0L
    var noBigDropsUntil = 0L

    /** The next path steps still need a bridge in this direction. */
    private fun stillBridging(f: BlockPos, d: EnumFacing): Boolean {
        for (k in 0..2) if (!BwWorld.solid(f.down().offset(d, k + 1))) return true
        return false
    }

    /**
     * Speed bridge, like a player: face back the way we came, look down at the edge, hold S. Walk backwards
     * un-crouched (fast); right at the edge crouch (so we can't fall), place against the side of the block
     * we're on, un-crouch and keep walking. A block is only placed once the crosshair is on that face.
     */
    /** The block holding us up: right under our feet, or (standing on its edge/corner) one beside it. */
    fun support(): BlockPos? {
        val p = mc.thePlayer ?: return null
        val f = BwWorld.feet()
        if (BwWorld.solid(f.down())) return f.down()
        var best: BlockPos? = null
        var bestD = 99.0
        for (dx in -1..1) for (dz in -1..1) {
            val b = f.down().add(dx, 0, dz)
            if (!BwWorld.solid(b)) continue
            // our box is 0.6 wide: it touches b if our centre is within 0.8 of its centre on both axes
            val ox = abs(p.posX - (b.x + 0.5)); val oz = abs(p.posZ - (b.z + 0.5))
            if (ox > 0.81 || oz > 0.81) continue
            val dd = ox * ox + oz * oz
            if (dd < bestD) { bestD = dd; best = b }
        }
        return best
    }

    /** Hanging on the corner of a block (nothing straight under our feet): shuffle back onto it, crouched. */
    private fun stepOntoSupport(sup: BlockPos): Status {
        val p = mc.thePlayer
        val vx = sup.x + 0.5 - p.posX
        val vz = sup.z + 0.5 - p.posZ
        val yawR = Math.toRadians(p.rotationYaw.toDouble())
        val fwdX = -sin(yawR); val fwdZ = cos(yawR)
        val fwd = vx * fwdX + vz * fwdZ
        Movement.startSneaking(); Movement.stopSprinting()
        if (fwd > 0.1) { Movement.stopBackward(); Movement.startForward() } else if (fwd < -0.1) { Movement.stopForward(); Movement.startBackward() } else { Movement.stopForward(); Movement.stopBackward() }
        val side = vx * cos(yawR) + vz * sin(yawR)
        if (abs(side) > 0.1) strafeToward(vx, vz) else Movement.clearLeftRight()
        return Status.MOVING
    }

    private fun speedBridge(d: EnumFacing): Status {
        val p = mc.thePlayer
        if (BwWorld.blockCount() == 0) {
            Movement.stopBackward()
            Movement.startSneaking()
            return noBlocks()
        }
        BwWorld.holdBlocks()
        val f = BwWorld.feet()
        // the block we're on (or hanging from), and where the next block goes
        var s = f.down()
        if (!BwWorld.solid(s)) s = s.offset(d.opposite)
        if (!BwWorld.solid(s)) {
            // standing on the corner of a block beside us (a diagonal bridge): get back onto it - doing
            // nothing here froze us for 13 s once
            val sup = support()
            if (p.onGround && sup != null) return stepOntoSupport(sup)
            Movement.stopBackward()
            return Status.MOVING // nothing under us (knocked off / falling)
        }
        while (BwWorld.solid(s.offset(d)) && s.distanceSq(f.down()) < 4.0) s = s.offset(d)
        val t = s.offset(d)

        // how far past the edge of s (toward t) our centre is: positive = hanging over the void
        val along = p.posX * d.frontOffsetX + p.posZ * d.frontOffsetZ
        val edge = (s.x + 0.5) * d.frontOffsetX + (s.z + 0.5) * d.frontOffsetZ + 0.5
        val over = along - edge

        // straight or diagonal? (a diagonal bridge alternates two directions: build it walking diagonally)
        val diag = diagonalPartner(d)
        val hx = d.frontOffsetX + (diag?.frontOffsetX ?: 0)
        val hz = d.frontOffsetZ + (diag?.frontOffsetZ ?: 0)
        val heading = Pair(hx, hz)
        val now = System.currentTimeMillis()
        if (heading != lastHeading && !p.onGround) {
            // don't start a bridge in mid-air (off a step-up jump): land first, then turn round
            Movement.stopForward(); Movement.stopBackward(); Movement.clearLeftRight()
            return Status.MOVING
        }
        if (heading != lastHeading) {
            lastHeading = heading
            bridgeYawOff = RandomUtils.randomDoubleInRange(-1.0, 1.0).toFloat()
            bridgePitch = RandomUtils.randomDoubleInRange(79.0, 80.5).toFloat()
            DebugLog.event("bedwars bridge: ${if (diag != null) "diagonal " else ""}${d.name.lowercase()}${if (diag != null) "+" + diag.name.lowercase() else ""} (${BwWorld.blockCount()} blocks)")
        }
        val travelYaw = Math.toDegrees(atan2(hz.toDouble(), hx.toDouble())).toFloat() - 90f
        val wantYaw = travelYaw + 180f + bridgeYawOff
        val yawErr = abs(net.minecraft.util.MathHelper.wrapAngleTo180_float(wantYaw - p.rotationYaw))
        val facePoint = net.minecraft.util.Vec3(s.x + 0.5 + d.frontOffsetX * 0.5, s.y + 0.5, s.z + 0.5 + d.frontOffsetZ * 0.5)
        // place once clearly past the edge and crouched (the server has us there), crosshair on the face
        if (!BwWorld.solid(t) && placeCooldown == 0 && over >= 0.13 && crouchTicks >= 1 && Movement.sneaking()) {
            if (BwActions.clickFace(s, d)) {
                placeCooldown = 1
                lastProgressAt = now
                lastPlaceAt = now
                lastPlaced = t
                placedCount++
            }
        }
        // (placed first, with last tick's aim - the server checks the click against that - then adjust the aim)
        if (over > 0.05 && yawErr < 50f) {
            if (diag == null) {
                // straight: keep the yaw, let the pitch settle on the middle of the block's side
                val eyeY = p.posY + p.getEyeHeight()
                val wantPitch = Math.toDegrees(atan2(eyeY - (s.y + 0.5), over)).toFloat().coerceIn(79f, 86f)
                BwAim.turnTo(wantYaw, wantPitch, 4f)
            } else {
                BwAim.lookAt(facePoint, 7f) // diagonal: small turns onto whichever side is next
            }
        } else {
            BwAim.turnTo(wantYaw, bridgePitch, if (yawErr > 8f) 18f else 3.5f)
        }

        // did the server take back the last block (a ghost block)? log it, then just place it again
        val lp = lastPlaced
        if (lp != null && now - lastPlaceAt < 1500 && !BwWorld.solid(lp)) {
            ghosts++
            DebugLog.event("bedwars bridge: block at $lp was removed by the server (ghost #$ghosts, over=${"%.2f".format(over)})")
            lastPlaced = null
        } else if (lp != null && now - lastPlaceAt >= 1500) lastPlaced = null

        // still turning around to start the bridge: don't move yet (backing up / centring with the wrong facing
        // walks us off the side)
        if (yawErr > 25f) {
            Movement.stopForward()
            Movement.stopBackward()
            Movement.clearLeftRight()
            Movement.startSneaking()
            return Status.MOVING
        }
        // speed bridge: walk backwards UN-crouched, crouch just before the edge, place, un-crouch, repeat
        Movement.stopForward()
        Movement.stopSprinting()
        Movement.startBackward()
        if (!BwWorld.solid(t) && over > -0.18) {
            if (!Movement.sneaking()) crouchTicks = 0
            Movement.startSneaking()
            crouchTicks++
        } else {
            Movement.stopSneaking()
            crouchTicks = 0
        }


        // straight bridges: stay on the centre line
        if (diag == null) {
            val side = if (d.axis == EnumFacing.Axis.X) p.posZ - (s.z + 0.5) else p.posX - (s.x + 0.5)
            if (abs(side) > 0.22) {
                strafeToward(if (d.axis == EnumFacing.Axis.Z) -side else 0.0, if (d.axis == EnumFacing.Axis.X) -side else 0.0)
            } else Movement.clearLeftRight()
        } else Movement.clearLeftRight()
        return Status.MOVING
    }

    private var lastHeading: Pair<Int, Int>? = null

    /** If the next path steps alternate between d and one other direction, that direction (diagonal bridge). */
    private fun diagonalPartner(d: EnumFacing): EnumFacing? {
        if (idx + 1 >= path.size) return null
        var other: EnumFacing? = null
        var changes = 0
        var prev: EnumFacing? = null
        for (k in idx until minOf(idx + 6, path.size - 1)) {
            val a = path[k]
            val b2 = path[k + 1]
            val dir = BwWorld.stepToward(a, b2.x, b2.z) ?: continue
            if (dir != d) {
                if (other == null) other = dir else if (other != dir) return null
            }
            if (prev != null && prev != dir) changes++
            prev = dir
        }
        return if (other != null && other.axis != d.axis && changes >= 2) other else null
    }

    /** Press A or D to move toward a world-space direction (sideways relative to where we face). */
    private fun strafeToward(wantX: Double, wantZ: Double) {
        val yawR = Math.toRadians(mc.thePlayer.rotationYaw.toDouble())
        val leftX = Math.cos(yawR)
        val leftZ = Math.sin(yawR)
        if (wantX * leftX + wantZ * leftZ > 0) { Movement.stopRight(); Movement.startLeft() } else { Movement.stopLeft(); Movement.startRight() }
    }

    /**
     * How many blocks a trip from here to t would need (the bridged steps of a planned route). Plans without
     * touching the current route. -1 if no route was found at all.
     */
    fun estimateBlocks(t: BlockPos): Int {
        val savedTarget = target; val savedPath = path; val savedIdx = idx; val savedBridge = bridge; val savedArrive = arrive
        target = t; bridge = true; arrive = 2.5
        plan(BwWorld.feet(), t)
        val p = path
        var n = 0
        for (k in 1 until p.size) {
            val node = p[k]
            val prev = p[k - 1]
            val jump = abs(node.x - prev.x) + abs(node.z - prev.z) > 1
            if (!jump && !BwWorld.solid(node.down())) n++
        }
        val found = p.size > 1
        target = savedTarget; path = savedPath; idx = savedIdx; bridge = savedBridge; arrive = savedArrive
        return if (found) n else -1
    }

    /** True while we're in the middle of building a bridge. */
    fun isBridging(): Boolean = bridging && target != null

    /** Throw the current path away (we moved somewhere it doesn't expect, e.g. after towering up). */
    fun replan() {
        path = emptyList()
        bridging = false
        bridgeDir = null
        lastHeading = null
    }

    private fun noBlocks(): Status {
        Movement.stopForward()
        return Status.NO_BLOCKS
    }

    /**
     * The furthest of the next few route points (same level, all on ground) we can walk to in a straight line:
     * ground under every step of the line, nothing in the way at body height. Null if only the next one.
     */
    private fun furthestStraight(f: BlockPos): BlockPos? {
        val p = mc.thePlayer
        var best: BlockPos? = null
        val last = minOf(idx + 7, path.size - 1)
        for (k in idx + 1..last) {
            val c = path[k]
            if (c.y != f.y || !BwWorld.standOn(c.down())) break
            if (k > 0 && abs(c.x - path[k - 1].x) + abs(c.z - path[k - 1].z) > 1) break // a gap jump: not here
            if (k >= idx + 2 && lineClear(p.posX, p.posZ, c.x + 0.5, c.z + 0.5, f.y)) best = c
        }
        return best
    }

    /** Ground all along the line (with a little width for our body) and room to walk through. */
    private fun lineClear(x0: Double, z0: Double, x1: Double, z1: Double, y: Int): Boolean {
        val dx = x1 - x0
        val dz = z1 - z0
        val len = sqrt(dx * dx + dz * dz)
        val n = (len / 0.3).toInt().coerceAtLeast(1)
        val px = -dz / len * 0.3
        val pz = dx / len * 0.3
        for (i in 0..n) {
            for (side in -1..1) {
                val x = x0 + dx * i / n + px * side
                val z = z0 + dz * i / n + pz * side
                val b = BlockPos(x, y.toDouble(), z)
                if (!BwWorld.standOn(b.down()) || !passable(b) || !passable(b.up())) return false
            }
        }
        return true
    }

    /** Ground (at most a block lower) all along the next 4.5 blocks this way: a sprint-jump lands safely. */
    private fun landingSafe(ux: Double, uz: Double): Boolean {
        val p = mc.thePlayer
        var d = 0.5
        while (d <= 4.5) {
            val x = p.posX + ux * d
            val z = p.posZ + uz * d
            val b = BlockPos(x, p.posY - 0.5, z)
            if (!BwWorld.solid(b) && !BwWorld.solid(b.down())) return false
            if (BwWorld.solid(b.up()) || BwWorld.solid(b.up(2))) return false
            d += 0.5
        }
        return true
    }

    /** The next few path steps go the same way on plain ground (safe to sprint-jump). */
    private fun straightAhead(n: Int): Boolean {
        if (idx + n >= path.size) return false
        val a = path[idx]
        val b = path[idx + 1]
        val dx = b.x - a.x
        val dz = b.z - a.z
        for (k in 1..n) {
            val c = path[idx + k]
            val pr = path[idx + k - 1]
            if (c.x - pr.x != dx || c.z - pr.z != dz || c.y != a.y || !BwWorld.solid(c.down())) return false
        }
        return true
    }

    /**
     * Look along the path: at the centre of the last of the next few steps that go the same way, so the
     * camera stays steady on a straight stretch and the walk stays on the middle of a narrow bridge.
     */
    private fun faceAhead(pitch: Float) {
        val p = mc.thePlayer
        if (idx + 1 >= path.size) return
        val first = path[idx + 1]
        val dx = first.x - path[idx].x
        val dz = first.z - path[idx].z
        var k = idx + 1
        while (k + 1 < path.size && k < idx + 5 && path[k + 1].x - path[k].x == dx && path[k + 1].z - path[k].z == dz) k++
        val c = path[k]
        val yaw = Math.toDegrees(atan2(c.z + 0.5 - p.posZ, c.x + 0.5 - p.posX)).toFloat() - 90f
        BwAim.turnTo(yaw, pitch, 20f)
    }

    /** Turn toward (roughly) the middle of a block, looking ahead/down by the given pitch. */
    private fun face(c: BlockPos, pitch: Float) {
        val p = mc.thePlayer
        val aim = BwHuman.sloppy(BwWorld.center(c), c, 2.5)
        val yaw = Math.toDegrees(atan2(aim.zCoord - p.posZ, aim.xCoord - p.posX)).toFloat() - 90f
        BwAim.turnTo(yaw, pitch, 30f)
    }

    // ------------------------------------------------------------------ planning (A*)

    private fun passable(pos: BlockPos): Boolean {
        val b = BwWorld.block(pos)
        val m = b.material
        return !m.blocksMovement() && m != Material.lava && m != Material.fire && m != Material.web && m != Material.cactus
    }

    private fun standable(pos: BlockPos): Boolean = BwWorld.standOn(pos.down()) && passable(pos) && passable(pos.up())

    /** Ground next to this spot missing on some side (a drop right there): walking along edges is how you fall. */
    private fun atEdge(pos: BlockPos): Boolean {
        val g = pos.down()
        for (d in DIRS) {
            val n = g.offset(d)
            if (!BwWorld.solid(n) && !BwWorld.solid(n.down()) && !BwWorld.solid(n.down(2))) return true
        }
        return false
    }

    /** Something to land on within a few blocks under this spot (falling there wouldn't be into the void). */
    private fun safeBelow(pos: BlockPos): Boolean {
        for (k in 1..5) if (BwWorld.solid(pos.down(k))) return true
        return false
    }

    /** Spots we got stuck at recently (planning avoids them for a while). */
    private val avoid = HashMap<Long, Long>()

    private class Node(val pos: BlockPos, val g: Double, val f: Double, val parent: Node?, val dir: EnumFacing?, val bridged: Boolean)

    private fun plan(start0: BlockPos, t: BlockPos) {
        // on the corner of a block (nothing right under our feet): plan from the block we're really on, not
        // from mid-air (the route then walked straight off the edge)
        val sup = if (mc.thePlayer?.onGround == true && !BwWorld.solid(start0.down())) support() else null
        val start = if (sup != null) sup.up() else start0
        plannedAt = System.currentTimeMillis()
        idx = 0
        // greedy toward the target, but not so greedy it bridges past islands it could walk over
        val w = if (bridge) 1.4 else 1.2 // less greedy: a walkable island off to the side (diamond gen) beats bridging straight
        // (plus a little of the straight-line distance: a diagonal trip becomes a diagonal staircase)
        fun h(p: BlockPos): Double = (abs(t.x - p.x) + abs(t.z - p.z)) * w + abs(t.y - p.y) * 1.5 +
            0.3 * sqrt(((t.x - p.x) * (t.x - p.x) + (t.z - p.z) * (t.z - p.z)).toDouble())
        fun goal(p: BlockPos): Boolean {
            val dx = t.x - p.x
            val dz = t.z - p.z
            return sqrt((dx * dx + dz * dz).toDouble()) <= maxOf(arrive, 0.9) && abs(t.y - p.y) <= 3
        }

        val open = PriorityQueue<Node>(compareBy { it.f })
        val best = HashMap<Long, Double>()
        val startNode = Node(start, 0.0, h(start), null, null, false)
        open.add(startNode)
        best[start.toLong()] = 0.0
        var closest = startNode
        var closestH = h(start)
        var expanded = 0
        var reached: Node? = null

        val nowMs = System.currentTimeMillis()
        avoid.entries.removeIf { it.value < nowMs }
        while (open.isNotEmpty() && expanded < 50000) {
            val cur = open.poll()
            if ((best[cur.pos.toLong()] ?: Double.MAX_VALUE) < cur.g) continue
            expanded++
            if (goal(cur.pos)) { reached = cur; break }
            val ch = h(cur.pos)
            if (ch < closestH) { closestH = ch; closest = cur }

            // build straight up one block (jump + place under us): costs a block and some time
            // only near the target (to get up to a bed or a ledge), and only from a real block or a pillar
            // we're already building: building up far away just wastes time and gets us knocked off
            val nearT = (cur.pos.x - t.x) * (cur.pos.x - t.x) + (cur.pos.z - t.z) * (cur.pos.z - t.z) <= 10 * 10
            val realBase = BwWorld.solid(cur.pos.down()) || cur.parent?.pos == cur.pos.down()
            val wallNext = DIRS.any { !passable(cur.pos.offset(it)) }
            if (bridge && (nearT || wallNext) && realBase && cur.pos.y < t.y + 3 && passable(cur.pos.up(2)) && passable(cur.pos.up(3))) {
                val up = cur.pos.up()
                val key = up.toLong()
                val g = cur.g + 3.5
                if (!avoid.containsKey(key) && g < (best[key] ?: Double.MAX_VALUE)) {
                    best[key] = g
                    open.add(Node(up, g, g + h(up), cur, cur.dir, true))
                }
            }
            for (d in DIRS) {
                val n = cur.pos.offset(d)
                val turn = if (cur.dir != null && cur.dir != d) (if (cur.bridged) 0.15 else 0.4) else 0.0
                var to: BlockPos? = null
                var cost = 0.0
                var bridged = false
                if (standable(n)) {
                    to = n; cost = 1.0
                } else if (standable(n.up()) && passable(cur.pos.up(2))) {
                    to = n.up(); cost = 1.6 // step up (jump)
                } else if (passable(n) && passable(n.up())) {
                    // drop down onto lower ground? (up to 6 blocks: a little fall damage beats a long bridge)
                    val maxDrop = if (System.currentTimeMillis() < noBigDropsUntil) 2 else 6
                    for (k in 1..maxDrop) {
                        val dn = n.down(k)
                        if (!passable(dn)) break
                        if (standable(dn)) { to = dn; cost = if (k <= 3) 1.0 + k * 0.6 else 2.0 + k; break }
                    }
                    // a 1-2 block gap with ground after it: sprint-jump it, even over the void (no blocks used).
                    // Over the void a 2-gap needs a run-up block behind us to get sprint speed.
                    // (not off a bridge we're building: we'd be facing backwards with no run-up)
                    if (to == null && passable(cur.pos.up(2)) && !cur.bridged && cur.parent?.bridged != true) {
                        val runUp = standable(cur.pos.offset(d.opposite)) && cur.parent?.pos == cur.pos.offset(d.opposite)
                        for (g in 1..2) {
                            var clear = true
                            var overVoid = false
                            for (k in 1..g) {
                                val m = cur.pos.offset(d, k)
                                if (!passable(m) || !passable(m.up()) || !passable(m.up(2))) { clear = false; break }
                                if (!safeBelow(m)) overVoid = true
                            }
                            if (!clear) break
                            if (overVoid && (!runUp || g > 1)) break // over the void only a 1-block gap
                            val risk = if (overVoid) 1.2 else 0.0
                            val land = cur.pos.offset(d, g + 1)
                            if (standable(land) && passable(land.up(2))) { to = land; cost = 1.6 + g + risk; break }
                            // landing a block lower is fine; a block higher only over a 1-gap
                            if (standable(land.down()) && passable(land.up())) { to = land.down(); cost = 1.8 + g + risk; break }
                        }
                    }
                    // nothing below: bridge across at this level
                    if (to == null && bridge) {
                        to = n; cost = 5.0; bridged = true // placing costs a lot more than walking: reuse bridges
                    }
                } else if (BwWorld.solid(n.down())) {
                    // blocked: only through blocks we're allowed to break (placed by players)
                    val lo = if (!passable(n)) n else null
                    val hi = if (!passable(n.up())) n.up() else null
                    // (a last resort: stepping up, building up over it or going round is cheaper - breaking
                    // other people's bridges just to walk through was silly)
                    if ((lo == null || canBreak(lo)) && (hi == null || canBreak(hi))) {
                        to = n; cost = if (lo != null && hi != null) 14.0 else 10.0
                    }
                }
                if (to == null) continue
                if (avoid.containsKey(to.toLong()) && to.distanceSq(start) > 2.0 * 2.0) continue
                val g = cur.g + cost + turn + (if (!bridged && cost < 4.0 && atEdge(to)) 1.5 else 0.0) // keep to the middle, away from drops
                val key = to.toLong()
                if (g < (best[key] ?: Double.MAX_VALUE)) {
                    best[key] = g
                    open.add(Node(to, g, g + h(to), cur, d, bridged))
                }
            }
        }
        val end = reached ?: closest
        val out = ArrayList<BlockPos>()
        var n: Node? = end
        while (n != null) { out.add(n.pos); n = n.parent }
        out.reverse()
        path = out
        DebugLog.event("bedwars nav: planned ${out.size} steps to $t (${if (reached != null) "reaches it" else "partial"}, $expanded nodes)")
    }
}
