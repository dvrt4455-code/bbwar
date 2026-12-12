package best.spaghetcodes.bbwar.bot.features

import best.spaghetcodes.bbwar.bot.HumanCheck
import best.spaghetcodes.bbwar.bot.StateManager
import best.spaghetcodes.bbwar.bot.player.Inventory
import best.spaghetcodes.bbwar.bot.player.Mouse
import best.spaghetcodes.bbwar.utils.RandomUtils
import best.spaghetcodes.bbwar.utils.TimeUtils
import net.minecraft.client.Minecraft

interface Rod {

    private val mc_: Minecraft
        get() = Minecraft.getMinecraft()

    fun useRod() {
        if (ThrowMatch.active) return
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        Mouse.rodAiming = true
        HumanCheck.rodStart(mc_.thePlayer)
        TimeUtils.setTimeout(fun () {
            Inventory.setInvItem("rod")
            HumanCheck.rodSwitched()
            TimeUtils.setTimeout(fun () {
                HumanCheck.rodCast(mc_.thePlayer, Mouse.aimError, false)
                val r = RandomUtils.randomIntInRange(100, 200)
                Mouse.rClick(r)
                TimeUtils.setTimeout(fun () {
                    Mouse.setUsingProjectile(false)
                    Mouse.rodAiming = false
                    // ease back down to their body instead of snapping
                    Mouse.rodSettleUntil = System.currentTimeMillis() + RandomUtils.randomIntInRange(200, 300)
                }, RandomUtils.randomIntInRange(30, 70))
                TimeUtils.setTimeout(fun () {
                    if (mc_.thePlayer.heldItem != null && !mc_.thePlayer.heldItem.unlocalizedName.lowercase().contains("bow")) {
                        Inventory.setInvItem("sword")
                        HumanCheck.rodBack()
                    }
                    TimeUtils.setTimeout(fun () {
                        if (StateManager.state == StateManager.States.PLAYING) {
                            Mouse.startLeftAC()
                        }
                    }, RandomUtils.randomIntInRange(100, 150))
                }, r + RandomUtils.randomIntInRange(250, 400))
            }, RandomUtils.randomIntInRange(50, 90))
        }, RandomUtils.randomIntInRange(10, 30))
    }

}