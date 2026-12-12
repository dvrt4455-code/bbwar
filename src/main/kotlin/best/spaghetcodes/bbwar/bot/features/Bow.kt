package best.spaghetcodes.bbwar.bot.features

import best.spaghetcodes.bbwar.bot.HumanCheck
import best.spaghetcodes.bbwar.bot.StateManager
import best.spaghetcodes.bbwar.bot.player.Inventory
import best.spaghetcodes.bbwar.bot.player.Mouse
import best.spaghetcodes.bbwar.utils.RandomUtils
import best.spaghetcodes.bbwar.utils.TimeUtils

interface Bow {

    fun useBow(distance: Float, cb: () -> Unit) {
        if (ThrowMatch.active) return
        Mouse.stopLeftAC()
        Mouse.setUsingProjectile(true)
        HumanCheck.bowStart()
        TimeUtils.setTimeout(fun () {
            Inventory.setInvItem("bow")
            HumanCheck.bowSwitched()
            TimeUtils.setTimeout(fun () {
                val r = when (distance) {
                    in 0f..7f -> RandomUtils.randomIntInRange(700, 900)
                    in 7f..15f -> RandomUtils.randomIntInRange(1000, 1200)
                    else -> RandomUtils.randomIntInRange(1300, 1500)
                }
                Mouse.rClick(r)
                HumanCheck.bowDraw(r)
                TimeUtils.setTimeout(fun () { HumanCheck.bowRelease(Mouse.aimError) }, r)
                TimeUtils.setTimeout(fun () {
                    Mouse.setUsingProjectile(false)
                    Inventory.setInvItem("sword")
                    HumanCheck.bowBack()
                    TimeUtils.setTimeout(fun () {
                        if (StateManager.state == StateManager.States.PLAYING) {
                            Mouse.startLeftAC()
                            cb()
                        }
                    }, RandomUtils.randomIntInRange(100, 200))
                }, r + RandomUtils.randomIntInRange(100, 150))
            }, RandomUtils.randomIntInRange(100, 200))
        }, RandomUtils.randomIntInRange(50, 100))
    }

}