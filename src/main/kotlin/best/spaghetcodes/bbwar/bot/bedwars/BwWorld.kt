package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import net.minecraft.block.Block
import net.minecraft.block.material.Material
import best.spaghetcodes.bbwar.utils.ChatUtils
import net.minecraft.entity.Entity
import net.minecraft.entity.EntityLivingBase
import net.minecraft.entity.item.EntityArmorStand
import net.minecraft.entity.item.EntityItem
import net.minecraft.entity.passive.EntityVillager
import net.minecraft.init.Blocks
import net.minecraft.item.ItemStack
import net.minecraft.util.BlockPos
import net.minecraft.util.EnumFacing
import net.minecraft.util.Vec3

/** World and inventory helpers for the Bed Wars bot. */
object BwWorld {

    private val mc get() = DuckDueller.mc

    fun block(pos: BlockPos): Block = mc.theWorld.getBlockState(pos).block

    /** Something you can stand on / that blocks you. */
    fun solid(pos: BlockPos): Boolean {
        val b = block(pos)
        return b != Blocks.air && b.material.blocksMovement() && b != Blocks.bed
    }

    /**
     * A block you can stand on top of like a full block. Fences, walls, fence gates and panes are taller or
     * thinner than they look (you can't jump onto a fence, you bump into it), so they don't count.
     */
    fun standOn(pos: BlockPos): Boolean {
        if (!solid(pos)) return false
        val b = block(pos)
        return b !is net.minecraft.block.BlockFence && b !is net.minecraft.block.BlockWall &&
            b !is net.minecraft.block.BlockFenceGate && b !is net.minecraft.block.BlockPane
    }

    fun air(pos: BlockPos): Boolean = !block(pos).material.blocksMovement()

    fun isBed(pos: BlockPos): Boolean = block(pos) == Blocks.bed

    fun feet(): BlockPos = BlockPos(mc.thePlayer.posX, mc.thePlayer.posY + 0.01, mc.thePlayer.posZ)

    fun eyes(): Vec3 = Vec3(mc.thePlayer.posX, mc.thePlayer.posY + mc.thePlayer.getEyeHeight(), mc.thePlayer.posZ)

    fun center(pos: BlockPos): Vec3 = Vec3(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)

    /** The horizontal direction from a to b, one step (dominant axis). */
    fun stepToward(from: BlockPos, toX: Int, toZ: Int): EnumFacing? {
        val dx = toX - from.x
        val dz = toZ - from.z
        if (dx == 0 && dz == 0) return null
        return if (Math.abs(dx) >= Math.abs(dz)) {
            if (dx > 0) EnumFacing.EAST else EnumFacing.WEST
        } else {
            if (dz > 0) EnumFacing.SOUTH else EnumFacing.NORTH
        }
    }

    // ---------------------------------------------------------------- beds

    /**
     * Finds the beds near us, a few thousand columns per tick so the game doesn't freeze.
     * Beds have no tile entity in 1.8, so this has to look at the blocks.
     */
    class BedScan(private val origin: BlockPos, private val radius: Int, private val ySpan: Int) {
        private var x = -radius
        var done = false
            private set
        val beds = ArrayList<BlockPos>()

        fun step(columnsPerTick: Int = 3000) {
            if (done || mc.theWorld == null) return
            var columns = 0
            while (x <= radius && columns < columnsPerTick) {
                for (z in -radius..radius) {
                    for (y in -ySpan..ySpan) {
                        val p = BlockPos(origin.x + x, origin.y + y, origin.z + z)
                        if (mc.theWorld.getBlockState(p).block == Blocks.bed) beds.add(p)
                    }
                    columns++
                }
                x++
            }
            if (x > radius) done = true
        }
    }

    /** Beds come in two halves: keep one block per bed (the first one found). */
    fun distinctBeds(all: List<BlockPos>): List<BlockPos> {
        val out = ArrayList<BlockPos>()
        for (b in all) if (out.none { it.distanceSq(b) <= 2.0 }) out.add(b)
        return out
    }

    // ---------------------------------------------------------------- entities

    /** The nearest dropped item of this kind ("ingotIron", "ingotGold", ...) within range of a point. */
    fun nearestItem(kind: String, near: Vec3, range: Double): EntityItem? {
        var best: EntityItem? = null
        var bestD = range * range
        for (e in mc.theWorld.loadedEntityList) {
            if (e is EntityItem && e.entityItem != null && e.entityItem.unlocalizedName.contains(kind)) {
                val d = e.getDistanceSq(near.xCoord, near.yCoord, near.zCoord)
                if (d < bestD) {
                    bestD = d
                    best = e
                }
            }
        }
        return best
    }

    /**
     * The item shop: Hypixel shows "ITEM SHOP" on a floating name (an armor stand) above the shopkeeper.
     * Returns the entity to right-click (the shopkeeper under that name, or the name itself), nearest to the
     * point. This doesn't pick the team upgrades shopkeeper by mistake like "nearest villager" can.
     */
    fun itemShop(near: Vec3, range: Double): Entity? {
        var stand: Entity? = null
        var bestD = range * range
        for (e in mc.theWorld.loadedEntityList) {
            if (e !is EntityArmorStand) continue
            val name = ChatUtils.removeFormatting(e.customNameTag ?: "")
            if (!name.contains("ITEM SHOP", ignoreCase = true)) continue
            val d = e.getDistanceSq(near.xCoord, near.yCoord, near.zCoord)
            if (d < bestD) {
                bestD = d
                stand = e
            }
        }
        val s = stand ?: return nearestShop(near, range)
        // the shopkeeper itself stands right under its name
        var keeper: Entity? = null
        var kd = 3.0 * 3.0
        for (e in mc.theWorld.loadedEntityList) {
            if (e === s || e is EntityArmorStand || e === mc.thePlayer || e !is EntityLivingBase) continue
            val dx = e.posX - s.posX
            val dz = e.posZ - s.posZ
            val d = dx * dx + dz * dz
            if (d < kd && Math.abs(e.posY - s.posY) < 3.5) {
                kd = d
                keeper = e
            }
        }
        return keeper ?: s
    }

    /** The nearest shopkeeper (villager) to a point; "Item Shop" if we can tell. */
    fun nearestShop(near: Vec3, range: Double): EntityVillager? {
        var best: EntityVillager? = null
        var bestD = range * range
        for (e in mc.theWorld.loadedEntityList) {
            if (e is EntityVillager) {
                val d = e.getDistanceSq(near.xCoord, near.yCoord, near.zCoord)
                // the upgrades villager is usually the other one; prefer one whose name tag mentions items
                val itemShop = e.customNameTag?.lowercase()?.contains("item") == true
                val score = if (itemShop) d * 0.25 else d
                if (score < bestD) {
                    bestD = score
                    best = e
                }
            }
        }
        return best
    }

    // ---------------------------------------------------------------- inventory

    fun count(kind: String): Int {
        var n = 0
        val inv = mc.thePlayer?.inventory?.mainInventory ?: return 0
        for (s: ItemStack? in inv) if (s != null && s.unlocalizedName.contains(kind)) n += s.stackSize
        return n
    }

    fun has(kind: String): Boolean = count(kind) > 0

    /** Put an item of this kind in hand (hotbar only). */
    fun hold(kind: String): Boolean {
        val inv = mc.thePlayer?.inventory ?: return false
        for (i in 0..8) {
            val s = inv.getStackInSlot(i)
            if (s != null && s.unlocalizedName.contains(kind)) {
                inv.currentItem = i
                return true
            }
        }
        return false
    }

    /** Hold any placeable building block (wool, clay, wood, end stone...). */
    fun holdBlocks(): Boolean {
        for (kind in listOf("cloth", "clay", "wood", "whiteStone", "glass", "obsidian")) if (hold(kind)) return true
        return false
    }

    fun blockCount(): Int = count("tile.cloth") + count("tile.clay") + count("tile.wood") + count("whiteStone")

    /** Hold the best tool for breaking this block. */
    fun holdToolFor(b: Block) {
        val m = b.material
        when {
            m == Material.cloth && hold("shears") -> return
            (m == Material.rock || b == Blocks.end_stone || b == Blocks.obsidian) && hold("pickaxe") -> return
            m == Material.wood && (hold("hatchet") || hold("axe")) -> return
            m == Material.glass -> return
        }
        // nothing better: an empty hand or a sword is fine, but don't waste the blocks we need
        if (!hold("sword")) hold("pickaxe")
    }
}
