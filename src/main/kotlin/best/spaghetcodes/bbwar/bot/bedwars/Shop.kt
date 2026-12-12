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

    /** What to buy, in order: the name shown in the shop, its category page, iron cost, and when to stop. */
    class Want(val name: String, val category: String, val iron: Int, val enough: () -> Boolean)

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
        val want = wants.firstOrNull { !it.enough() && iron >= it.iron }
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
            if (i >= 9 && name.equals(want.name, ignoreCase = true)) itemSlot = i
            if (i < 9 && name.contains(want.category, ignoreCase = true)) categorySlot = i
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
