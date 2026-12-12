package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.DebugLog
import best.spaghetcodes.bbwar.utils.ChatUtils
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.client.gui.inventory.GuiChest
import net.minecraft.entity.passive.EntityVillager

/**
 * Buys from the item shop: opens it by right-clicking the shopkeeper, then clicks items by their name
 * (switching to the right category page if the item isn't on the current one).
 */
object Shop {

    /**
     * What to buy, in order: (part of) the name shown in the shop, its category page, its cost, and when to stop.
     */
    class Want(val name: String, val category: String, val iron: Int, val gold: Int = 0, val enough: () -> Boolean)

    /**
     * Hypixel's default Quick Buy page (the one the shop opens on): where each item sits, in case its name
     * doesn't match. Row 1 = category pages, row 2 = glass, items from slot 19.
     */
    private val QUICK_BUY = mapOf(
        "Wool" to 19, "Stone Sword" to 20, "Chainmail" to 21, "Pickaxe" to 22, "Bow" to 23, "Speed" to 24, "TNT" to 25,
        "Planks" to 28, "Iron Sword" to 29, "Iron Armor" to 30, "Shears" to 31, "Arrow" to 32, "Invisibility" to 33, "Water" to 34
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

    /** Start a shopping trip (the shop must be in reach). */
    fun start(list: List<Want>, villager: EntityVillager) {
        wants = list
        busy = true
        tries = 0
        lastCategory = null
        openedAt = System.currentTimeMillis()
        nextClickAt = openedAt + RandomUtils.randomIntInRange(250, 400)
        mc.playerController.interactWithEntitySendPacket(mc.thePlayer, villager)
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
            if (now - openedAt > 2500) {
                DebugLog.event("bedwars shop: the shop didn't open")
                busy = false
                return true
            }
            return false
        }
        if (now < nextClickAt) return false
        nextClickAt = now + RandomUtils.randomIntInRange(180, 320)

        val iron = BwWorld.count("ingotIron")
        val gold = BwWorld.count("ingotGold")
        val want = wants.firstOrNull { !it.enough() && iron >= it.iron && gold >= it.gold }
        if (want == null || ++tries > 40) {
            mc.thePlayer.closeScreen()
            busy = false
            return true
        }
        val container = mc.thePlayer.openContainer
        val shopSlots = container.inventorySlots.size - 36 // the rest is our own inventory
        var itemSlot = -1
        var categorySlot = -1
        for (i in 0 until shopSlots) {
            val stack = container.inventorySlots[i].stack ?: continue
            val name = ChatUtils.removeFormatting(stack.displayName)
            if (i >= 18 && itemSlot < 0 && name.contains(want.name, ignoreCase = true)) itemSlot = i
            if (i < 9 && name.contains(want.category, ignoreCase = true)) categorySlot = i
        }
        // not found by name: on the Quick Buy page, use where it normally is
        if (itemSlot < 0 && lastCategory == null) {
            val known = QUICK_BUY.entries.firstOrNull { want.name.contains(it.key, ignoreCase = true) || it.key.contains(want.name, ignoreCase = true) }?.value
            if (known != null && known < shopSlots && container.inventorySlots[known].stack != null) itemSlot = known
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
