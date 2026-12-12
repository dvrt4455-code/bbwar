package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.DebugLog
import best.spaghetcodes.bbwar.utils.ChatUtils
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.client.gui.inventory.GuiChest
import net.minecraft.entity.Entity

/**
 * Buys from the item shop: opens it by right-clicking the shopkeeper, then clicks items by their name
 * (switching to the right category page if the item isn't on the current one).
 */
object Shop {

    /**
     * What to buy, in order: (part of) the name shown in the shop, its category page, its cost, and when to stop.
     */
    class Want(val name: String, val category: String, val iron: Int, val gold: Int = 0, val emerald: Int = 0, val enough: () -> Boolean)

    /**
     * The hotbar we want after shopping, slot by slot: the sword first, blocks next to it, tools, golden apples,
     * a second stack of blocks. (unlocalized-name parts)
     */
    private val HOTBAR = listOf(
        0 to listOf("swordDiamond", "swordIron", "swordStone", "swordWood"),
        1 to listOf("tile.cloth", "tile.wood", "whiteStone", "tile.clay"),
        2 to listOf("pickaxe"),
        3 to listOf("hatchet"),
        4 to listOf("shears"),
        5 to listOf("appleGold"),
        7 to listOf("tile.tnt"),
        6 to listOf("tile.cloth", "tile.wood", "whiteStone", "tile.clay")
    )
    private var arranging = 0

    /**
     * Our Quick Buy page (the one the shop opens on), slot by slot. Row 1 = category pages, row 2 = glass,
     * then three rows of seven items. Items are clicked by their slot here first.
     */
    val QUICK_BUY = mapOf(
        "Wool" to 19, "Stone Sword" to 20, "Chainmail" to 21, "Pickaxe" to 22, "Bow" to 23, "Speed" to 24, "TNT" to 25,
        "Planks" to 28, "Iron Sword" to 29, "Iron Armor" to 30, "Shears" to 31, "Arrow" to 32, "Invisibility" to 33, "Axe" to 34,
        "Bridge Egg" to 37, "Water" to 38, "Ladder" to 39, "Golden Apple" to 40, "End Stone" to 41, "Glass" to 42, "Knockback Stick" to 43
    )
    private val CATEGORIES = mapOf(
        "Quick Buy" to 0, "Blocks" to 1, "Melee" to 2, "Armor" to 3, "Tools" to 4,
        "Ranged" to 5, "Potions" to 6, "Utility" to 7, "Rotating" to 8
    )

    private val mc get() = DuckDueller.mc

    private var wants: List<Want> = emptyList()
    private var openedAt = 0L
    private var nextClickAt = 0L
    private var lastCategory: String? = null
    private var tries = 0
    var busy = false
        private set

    private var keeper: Entity? = null
    private var nextOpenTry = 0L

    /** Start a shopping trip (the shopkeeper must be in reach): right-click it until the shop opens. */
    fun start(list: List<Want>, shopkeeper: Entity) {
        wants = list
        busy = true
        tries = 0
        lastCategory = null
        keeper = shopkeeper
        openedAt = System.currentTimeMillis()
        nextOpenTry = 0L
        nextClickAt = openedAt + RandomUtils.randomIntInRange(250, 400)
    }

    private fun rightClick(e: Entity) {
        val p = mc.thePlayer
        BwAim.lookAt(net.minecraft.util.Vec3(e.posX, e.posY + e.eyeHeight * 0.8, e.posZ), 40f)
        // like a real right click: "interact at" the spot, then "interact"
        val hit = net.minecraft.util.Vec3(e.posX, e.posY + e.height * 0.6, e.posZ)
        mc.playerController.isPlayerRightClickingOnEntity(p, e, net.minecraft.util.MovingObjectPosition(e, hit))
        mc.playerController.interactWithEntitySendPacket(p, e)
        p.swingItem()
    }

    /**
     * One hotbar fix per call: put the first item that isn't where [HOTBAR] wants it into its slot (a hotbar
     * swap click on the item). False when everything is in place.
     */
    private var sortNextAt = 0L
    private var sortMoves = 0
    private var lastSortFrom = -1

    /**
     * After shopping: open our inventory (E), put sword / blocks / tools / golden apples on the hotbar, close.
     * Call every tick with when the sorting started; true when done.
     */
    fun sortHotbar(started: Long): Boolean {
        val now = System.currentTimeMillis()
        val p = mc.thePlayer ?: return true
        if (now - started > 5000 || sortMoves >= 8) return finishSort()
        if (mc.currentScreen !is net.minecraft.client.gui.inventory.GuiInventory) {
            if (mc.currentScreen != null) return false // the shop is still closing
            if (!needsSort(p.inventoryContainer)) return finishSort()
            mc.displayGuiScreen(net.minecraft.client.gui.inventory.GuiInventory(p))
            sortNextAt = now + RandomUtils.randomIntInRange(200, 350)
            return false
        }
        if (now < sortNextAt) return false
        sortNextAt = now + RandomUtils.randomIntInRange(150, 300)
        // the player inventory container: 9..35 main inventory, 36..44 the hotbar
        if (!arrangeStep(p.inventoryContainer, 9 - 0, playerContainer = true)) return finishSort()
        sortMoves++
        return false
    }

    private fun finishSort(): Boolean {
        if (mc.currentScreen is net.minecraft.client.gui.inventory.GuiInventory) mc.thePlayer.closeScreen()
        sortMoves = 0
        lastSortFrom = -1
        return true
    }

    private fun needsSort(c: net.minecraft.inventory.Container): Boolean {
        for ((slot, kinds) in HOTBAR) {
            val have = kinds.firstOrNull { k -> (9..44).any { c.inventorySlots[it].stack?.unlocalizedName?.contains(k) == true } } ?: continue
            val here = c.inventorySlots[36 + slot].stack
            if (here == null || !here.unlocalizedName.contains(have)) {
                // only worth it if one is somewhere we could move it from
                if ((9..44).any { it != 36 + slot && c.inventorySlots[it].stack?.unlocalizedName?.contains(have) == true }) return true
            }
        }
        return false
    }

    private fun arrangeStep(container: net.minecraft.inventory.Container, shopSlotsIn: Int, playerContainer: Boolean = false): Boolean {
        // the 36 player slots start here in this container (main inventory first, then the hotbar)
        val shopSlots = if (playerContainer) 9 else shopSlotsIn
        fun stackAt(hotbar: Int) = container.inventorySlots[shopSlots + 27 + hotbar].stack
        fun matches(st: net.minecraft.item.ItemStack?, kinds: List<String>) = st != null && kinds.any { st.unlocalizedName.contains(it) }
        val usedSlots = HashSet<Int>()
        for ((slot, kinds) in HOTBAR) {
            // the best kind we have, in list order (e.g. the iron sword before the stone one)
            val kind = kinds.firstOrNull { k -> (0 until 36).any { container.inventorySlots[shopSlots + it].stack?.unlocalizedName?.contains(k) == true } } ?: continue
            val here = stackAt(slot)
            if (here != null && here.unlocalizedName.contains(kind)) { usedSlots.add(shopSlots + 27 + slot); continue }
            // find one elsewhere (main inventory, or a hotbar slot that isn't already one of ours)
            var from = -1
            for (i in 0 until 36) {
                val ci = shopSlots + i
                if (ci == shopSlots + 27 + slot || ci in usedSlots) continue
                val st = container.inventorySlots[ci].stack ?: continue
                if (!st.unlocalizedName.contains(kind)) continue
                // don't pull an item out of a hotbar slot that's already the right place for it
                if (i >= 27) {
                    val hb = i - 27
                    val want = HOTBAR.firstOrNull { it.first == hb }
                    if (want != null && matches(st, want.second) && hb < slot) continue
                }
                from = ci; break
            }
            if (from < 0) continue
            if (from == lastSortFrom) return false // the same move again: it didn't take, stop
            lastSortFrom = from
            mc.playerController.windowClick(container.windowId, from, slot, 2, mc.thePlayer)
            DebugLog.event("bedwars inventory: moved ${ChatUtils.removeFormatting(container.inventorySlots[shopSlots + 27 + slot].stack?.displayName ?: "?")} to hotbar slot ${slot + 1}")
            return true
        }
        return false
    }

    fun abort() {
        busy = false
        if (mc.currentScreen is GuiChest) mc.thePlayer.closeScreen()
    }

    /** Call every tick while busy. Returns true when done. */
    fun tick(): Boolean {
        if (!busy) return true
        val now = System.currentTimeMillis()
        val screen = mc.currentScreen
        if (screen !is GuiChest) {
            if (now - openedAt > 4000) {
                DebugLog.event("bedwars shop: the shop didn't open")
                busy = false
                return true
            }
            val k = keeper
            if (k != null) {
                BwAim.lookAt(net.minecraft.util.Vec3(k.posX, k.posY + k.eyeHeight * 0.8, k.posZ), 40f)
                if (now >= nextOpenTry) {
                    nextOpenTry = now + RandomUtils.randomIntInRange(250, 450)
                    rightClick(k)
                }
            }
            return false
        }
        if (now < nextClickAt) return false
        nextClickAt = now + RandomUtils.randomIntInRange(180, 320)

        val iron = BwWorld.count("ingotIron")
        val gold = BwWorld.count("ingotGold")
        val emerald = BwWorld.count("emerald")
        val container = mc.thePlayer.openContainer
        val shopSlots = container.inventorySlots.size - 36 // the rest is our own inventory
        val want = wants.firstOrNull { !it.enough() && iron >= it.iron && gold >= it.gold && emerald >= it.emerald }
        if (want == null || ++tries > 40) {
            mc.thePlayer.closeScreen()
            busy = false
            return true
        }
        var itemSlot = -1
        var categorySlot = -1
        if (lastCategory == null) {
            val entry = QUICK_BUY.entries.firstOrNull { want.name.contains(it.key, ignoreCase = true) || it.key.contains(want.name, ignoreCase = true) }
            val known = entry?.value
            if (known != null && known < shopSlots) {
                val st = container.inventorySlots[known].stack
                // the layout can be changed in-game: check the slot still holds that item
                if (st != null && ChatUtils.removeFormatting(st.displayName).contains(entry.key.split(" ").last(), ignoreCase = true)) itemSlot = known
            }
        }
        if (itemSlot < 0) for (i in 0 until shopSlots) {
            val stack = container.inventorySlots[i].stack ?: continue
            val name = ChatUtils.removeFormatting(stack.displayName)
            if (i >= 18 && itemSlot < 0 && name.contains(want.name, ignoreCase = true)) itemSlot = i
            if (i < 9 && name.contains(want.category, ignoreCase = true)) categorySlot = i
        }
        if (categorySlot < 0) {
            val known = CATEGORIES.entries.firstOrNull { want.category.contains(it.key, ignoreCase = true) }?.value
            if (known != null && known < shopSlots && container.inventorySlots[known].stack != null) categorySlot = known
        }
        when {
            itemSlot >= 0 -> {
                mc.playerController.windowClick(container.windowId, itemSlot, 0, 0, mc.thePlayer)
                DebugLog.event("bedwars shop: bought ${want.name}")
            }
            categorySlot >= 0 && lastCategory != want.category -> {
                lastCategory = want.category
                mc.playerController.windowClick(container.windowId, categorySlot, 0, 0, mc.thePlayer)
            }
            else -> {
                // can't find it: skip this item
                DebugLog.event("bedwars shop: couldn't find ${want.name}")
                wants = wants.filter { it !== want }
            }
        }
        return false
    }
}
