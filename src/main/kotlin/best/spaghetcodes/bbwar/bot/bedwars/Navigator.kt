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
            DebugLog.event("bedwars nav: stuck ${"%.1f".format(dist)} blocks from $t, re-planning")
            lastProgressAt = now
            path = emptyList()
            Movement.clearAll()
            return Status.STUCK
        }

        val f = BwWorld.feet()
        // in the middle of a speed bridge (maybe hanging over the edge): keep going
        if (bridging && bridge) {
            val d = bridgeDir
            if (d != null && !BwWorld.solid(f.down().offset(d)) || (!BwWorld.solid(f.down()) && p.onGround)) {
                if (d != null && stillBridging(f, d)) return speedBridge(d)
            }
        }

        if (path.isEmpty() || idx >= path.size - 1 || (now - plannedAt > 5000 && !bridging)) {
            plan(f, t)
            if (path.size < 2) {
                Movement.stopForward()
                return Status.MOVING // nothing found (yet): the stuck timer decides
            }
        }

        // where are we on the path?
        var found = -1
        for (j in idx until minOf(idx + 6, path.size)) {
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
        val dir = BwWorld.stepToward(f, next.x, next.z) ?: return Status.MOVING

        // ---- something in the way (changed since we planned)
        if (!passable(next) || !passable(next.up())) {
            val block = if (!passable(next.up())) next.up() else next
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
            face(next, BwHuman.walkPitch() - 6f)
            Movement.stopSneaking()
            Movement.startForward()
            if (p.onGround) Movement.singleJump(RandomUtils.randomIntInRange(120, 180))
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
            bridgeDir = dir
            return speedBridge(dir)
        }
        if (bridging) {
            bridging = false
            bridgeDir = null
            Movement.stopBackward()
            Movement.stopSneaking()
            Movement.clearLeftRight()
            sprintJumping = RandomUtils.randomDoubleInRange(0.0, 1.0) < BwHuman.sprintJumpChance
        }

        // ---- walking (or dropping down a ledge)
        val dropping = next.y < f.y
        val edgy = !dropping && DIRS.any { !BwWorld.solid(next.down().offset(it)) }
        face(next, if (edgy && bridge) RandomUtils.randomDoubleInRange(74.0, 79.0).toFloat() else BwHuman.walkPitch())
        if (edgy) {
            Movement.stopSprinting()
            Movement.startSneaking()
        } else {
            Movement.stopSneaking()
            Movement.startSprinting()
            if (sprintJumping && p.onGround && dist > 5 && straightAhead(4)) Movement.singleJump(RandomUtils.randomIntInRange(60, 110))
        }
        Movement.startForward()
        return Status.MOVING
    }

    // ------------------------------------------------------------------ speed bridging

    private var bridgeDir: EnumFacing? = null
    private var crouchedAt = 0L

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
    private fun speedBridge(d: EnumFacing): Status {
        val p = mc.thePlayer
        if (BwWorld.blockCount() == 0) {
            Movement.stopBackward()
            Movement.startSneaking()
            return noBlocks()
        }
        BwWorld.holdBlocks()
        val f = BwWorld.feet()
        // the block we're on (or hanging from): the last solid one under us, going backwards along d
        var s = f.down()
        if (!BwWorld.solid(s)) s = s.offset(d.opposite)
        if (!BwWorld.solid(s)) {
            // nothing under us at all (falling / knocked off): nothing to do here
            Movement.stopBackward()
            return Status.MOVING
        }
        while (BwWorld.solid(s.offset(d)) && s.distanceSq(f.down()) < 4.0) s = s.offset(d)
        val t = s.offset(d) // where the next block goes

        // how far past the edge of s our centre is (positive = over the void)
        val along = p.posX * d.frontOffsetX + p.posZ * d.frontOffsetZ
        val edge = (s.x + 0.5) * d.frontOffsetX + (s.z + 0.5) * d.frontOffsetZ + 0.5
        val over = along - edge

        // face back the way we came, looking down
        val travelYaw = Math.toDegrees(atan2(d.frontOffsetZ.toDouble(), d.frontOffsetX.toDouble())).toFloat() - 90f
        val faceYaw = travelYaw + 180f
        val now = System.currentTimeMillis()
        val atEdge = over > -0.08
        if (atEdge) {
            // aim at the side of the block we're on (the face pointing where we're going)
            val hit = net.minecraft.util.Vec3(
                s.x + 0.5 + d.frontOffsetX * 0.5,
                s.y + 0.55 + RandomUtils.randomDoubleInRange(-0.12, 0.12),
                s.z + 0.5 + d.frontOffsetZ * 0.5
            )
            BwAim.lookAt(hit, 25f)
        } else {
            BwAim.turnTo(faceYaw + RandomUtils.randomDoubleInRange(-2.0, 2.0).toFloat(), 77.5f + RandomUtils.randomDoubleInRange(-1.0, 1.0).toFloat(), 25f)
        }

        // walk backwards; crouch right at the edge (can't fall off), un-crouch once the block is down
        Movement.stopForward()
        Movement.stopSprinting()
        Movement.startBackward()
        if (!BwWorld.solid(t) && over > 0.02) {
            if (!Movement.sneaking()) crouchedAt = now
            Movement.startSneaking()
        } else if (BwWorld.solid(t) || over < -0.2) {
            Movement.stopSneaking()
        }

        // place: only with the crosshair on that face (what the server saw), a tick or two after crouching
        if (!BwWorld.solid(t) && atEdge && placeCooldown == 0 && now - crouchedAt > RandomUtils.randomIntInRange(15, 60)) {
            if (BwActions.clickFace(s, d)) {
                placeCooldown = RandomUtils.randomIntInRange(1, 3)
                lastProgressAt = now
            }
        }

        // stay in the middle of the bridge: strafe back toward the centre line
        val side = if (d.axis == EnumFacing.Axis.X) p.posZ - (s.z + 0.5) else p.posX - (s.x + 0.5)
        if (abs(side) > 0.18) {
            // left of the player (in world terms) given its yaw
            val yawR = Math.toRadians(p.rotationYaw.toDouble())
            val leftX = Math.cos(yawR)
            val leftZ = Math.sin(yawR)
            val wantX = if (d.axis == EnumFacing.Axis.Z) -side else 0.0
            val wantZ = if (d.axis == EnumFacing.Axis.X) -side else 0.0
            if (wantX * leftX + wantZ * leftZ > 0) { Movement.stopRight(); Movement.startLeft() } else { Movement.stopLeft(); Movement.startRight() }
        } else {
            Movement.clearLeftRight()
        }
        return Status.MOVING
    }

    private fun noBlocks(): Status {
        Movement.stopForward()
        return Status.NO_BLOCKS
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
        return !m.blocksMovement() && m != Material.lava && m != Material.fire
    }

    private fun standable(pos: BlockPos): Boolean = BwWorld.solid(pos.down()) && passable(pos) && passable(pos.up())

    private class Node(val pos: BlockPos, val g: Double, val f: Double, val parent: Node?, val dir: EnumFacing?, val bridged: Boolean)

    private fun plan(start: BlockPos, t: BlockPos) {
        plannedAt = System.currentTimeMillis()
        idx = 0
        val w = if (bridge) 3.5 else 1.4 // greedy toward the target; bridging costs ~4 per block
        fun h(p: BlockPos): Double = (abs(t.x - p.x) + abs(t.z - p.z)) * w + abs(t.y - p.y) * 0.5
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

        while (open.isNotEmpty() && expanded < 6000) {
            val cur = open.poll()
            if ((best[cur.pos.toLong()] ?: Double.MAX_VALUE) < cur.g) continue
            expanded++
            if (goal(cur.pos)) { reached = cur; break }
            val ch = h(cur.pos)
            if (ch < closestH) { closestH = ch; closest = cur }

            for (d in DIRS) {
                val n = cur.pos.offset(d)
                val turn = if (cur.dir != null && cur.dir != d) (if (cur.bridged) 3.0 else 0.4) else 0.0
                var to: BlockPos? = null
                var cost = 0.0
                var bridged = false
                if (standable(n)) {
                    to = n; cost = 1.0
                } else if (standable(n.up()) && passable(cur.pos.up(2))) {
                    to = n.up(); cost = 1.6 // step up (jump)
                } else if (passable(n) && passable(n.up())) {
                    // drop down a small ledge?
                    for (k in 1..3) {
                        val dn = n.down(k)
                        if (!passable(dn)) break
                        if (standable(dn)) { to = dn; cost = 1.0 + k * 0.6; break }
                    }
                    // nothing below: bridge across at this level
                    if (to == null && bridge && cur.pos.y == start.y) {
                        to = n; cost = 4.0; bridged = true
                    }
                } else if (BwWorld.solid(n.down())) {
                    // blocked: only through blocks we're allowed to break (placed by players)
                    val lo = if (!passable(n)) n else null
                    val hi = if (!passable(n.up())) n.up() else null
                    if ((lo == null || canBreak(lo)) && (hi == null || canBreak(hi))) {
                        to = n; cost = 5.0
                    }
                }
                if (to == null) continue
                val g = cur.g + cost + turn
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
