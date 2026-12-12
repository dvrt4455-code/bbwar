package best.spaghetcodes.bbwar.bot.bots

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.BotBase
import best.spaghetcodes.bbwar.bot.StateManager
import best.spaghetcodes.bbwar.bot.features.MeleeBrain
import best.spaghetcodes.bbwar.bot.features.MovePriority
import best.spaghetcodes.bbwar.bot.player.Combat
import best.spaghetcodes.bbwar.bot.player.Inventory
import best.spaghetcodes.bbwar.bot.player.Mouse
import best.spaghetcodes.bbwar.bot.player.Movement
import best.spaghetcodes.bbwar.utils.*
import net.minecraft.init.Blocks
import net.minecraft.util.Vec3
import java.util.*
import kotlin.math.abs

class Boxing : BotBase("/play duels_boxing_duel"), MovePriority {

    override fun getName(): String {
        return "Boxing"
    }

    init {
        setStatKeys(
            mapOf(
                "wins" to "player.stats.Duels.boxing_duel_wins",
                "losses" to "player.stats.Duels.boxing_duel_losses",
                "ws" to "player.stats.Duels.current_boxing_winstreak",
            )
        )
    }

    private var tapping = false
    private var fishTimer: Timer? = null

    override fun onGameStart() {
        MeleeBrain.newMatch() // this match's style: reaction speed, how long it holds a strafe, tap chances
        Movement.startSprinting()
        Movement.startForward()
        if (DuckDueller.config?.boxingFish == true) {
            TimeUtils.setTimeout(this::fishFunc, RandomUtils.randomIntInRange(10000, 20000))
        }
    }

    private fun fishFunc(fish: Boolean = true) {
        if (StateManager.state == StateManager.States.PLAYING) {
            if (fish) {
                Inventory.setInvItem("fish")
            } else {
                Inventory.setInvItem("sword")
            }
            fishTimer = TimeUtils.setTimeout(fun () {
                fishFunc(!fish)
            }, RandomUtils.randomIntInRange(10000, 20000))
        }
    }

    override fun onGameEnd() {
        TimeUtils.setTimeout(fun () {
            Movement.clearAll()
            Mouse.stopLeftAC()
            Mouse.stopTracking()
            Combat.stopRandomStrafe()
            fishTimer?.cancel()
        }, RandomUtils.randomIntInRange(100, 300))
    }

    override fun onAttack() {
        // w-tap most hits (length varies), sometimes a quick s-tap instead, sometimes neither
        val r = RandomUtils.randomDoubleInRange(0.0, 1.0)
        if (r < MeleeBrain.wTapChance) {
            val t = RandomUtils.randomIntInRange(65, 150)
            Combat.wTap(t)
            tapping = true
            TimeUtils.setTimeout(fun () {
                tapping = false
            }, t)
        } else if (r < MeleeBrain.wTapChance + 0.08) {
            val t = RandomUtils.randomIntInRange(50, 90)
            Movement.stopForward()
            Combat.sTap(t)
            tapping = true
            TimeUtils.setTimeout(fun () {
                tapping = false
                Movement.startForward()
            }, t + RandomUtils.randomIntInRange(10, 40))
        }
        if (combo >= 3) {
            Movement.clearLeftRight()
        }
    }

    override fun onTick() {
        if (mc.thePlayer != null) {
            if (WorldUtils.blockInFront(mc.thePlayer, 2f, 0.5f) != Blocks.air && mc.thePlayer.onGround) {
                Movement.singleJump(RandomUtils.randomIntInRange(150, 250))
            }
        }
        if (opponent() != null && mc.theWorld != null && mc.thePlayer != null) {
            val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())

            if (distance < (DuckDueller.config?.maxDistanceLook ?: 150)) {
                Mouse.startTracking()
            } else {
                Mouse.stopTracking()
            }

            if (combo < 3) {
                if (distance < (DuckDueller.config?.maxDistanceAttack ?: 10)) {
                    Mouse.startLeftAC()
                } else {
                    Mouse.stopLeftAC()
                }
            } else {
                if (distance < 3.5) {
                    Mouse.startLeftAC()
                } else {
                    Mouse.stopLeftAC()
                }
            }

            if (combo >= 3 && distance >= 3.2 && mc.thePlayer.onGround) {
                Movement.singleJump(RandomUtils.randomIntInRange(100, 150))
            }

            if (distance < 1.5 || (distance < MeleeBrain.comboStopDist && combo >= 1)) {
                Movement.stopForward()
            } else {
                if (!tapping) {
                    Movement.startForward()
                }
            }

            val movePriority = arrayListOf(0, 0)
            var clear = false
            var randomStrafe = false

            if (!EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!)) {
                // Strafe away from their aim, but committed for a while: notice a change after a human reaction
                // time (and not always), with the odd pause or fake. Further out, hold planned steps instead of
                // the original's new random key every tick.
                val preferred = if (distance < 8) MeleeBrain.awayFromTheirAim(mc.thePlayer, opponent()!!) else 0
                when (MeleeBrain.strafe(mc.thePlayer, preferred, distance < 8)) {
                    -1 -> movePriority[0] += 5
                    1 -> movePriority[1] += 5
                    else -> clear = true
                }
            } else {
                // runner
                if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                    movePriority[0] += 4
                } else {
                    movePriority[1] += 4
                }
            }

            handle(clear, randomStrafe, movePriority)
        }
    }

}