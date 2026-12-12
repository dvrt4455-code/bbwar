package best.spaghetcodes.bbwar.bot.bots

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.bot.BotBase
import best.spaghetcodes.bbwar.bot.features.Bow
import best.spaghetcodes.bbwar.bot.features.BowBrain
import best.spaghetcodes.bbwar.bot.features.MeleeBrain
import best.spaghetcodes.bbwar.bot.features.MovePriority
import best.spaghetcodes.bbwar.bot.features.Rod
import best.spaghetcodes.bbwar.bot.player.Combat
import best.spaghetcodes.bbwar.bot.player.Inventory
import best.spaghetcodes.bbwar.bot.player.Mouse
import best.spaghetcodes.bbwar.bot.player.Movement
import best.spaghetcodes.bbwar.utils.*
import net.minecraft.init.Blocks
import net.minecraft.util.Vec3

class Classic : BotBase("/play duels_classic_duel"), Bow, Rod, MovePriority {

    override fun getName(): String {
        return "Classic"
    }

    init {
        setStatKeys(
            mapOf(
                "wins" to "player.stats.Duels.classic_duel_wins",
                "losses" to "player.stats.Duels.classic_duel_losses",
                "ws" to "player.stats.Duels.current_classic_winstreak",
            )
        )
    }

    var shotsFired = 0
    var maxArrows = 5

    override fun onGameStart() {
        MeleeBrain.newMatch()
        BowBrain.newMatch()
        nextBowAt = 0L
        steppingBack = false
        Movement.startSprinting()
        Movement.startForward()
        TimeUtils.setTimeout(Movement::startJumping, RandomUtils.randomIntInRange(400, 1200))
    }

    override fun onGameEnd() {
        shotsFired = 0
        Mouse.stopLeftAC()
        val i = TimeUtils.setInterval(Mouse::stopLeftAC, 100, 100)
        TimeUtils.setTimeout(fun () {
            i?.cancel()
            Mouse.stopTracking()
            Movement.clearAll()
            Combat.stopRandomStrafe()
        }, RandomUtils.randomIntInRange(200, 400))
    }

    var tapping = false
    private var steppingBack = false
    private var nextBowAt = 0L

    override fun onAttack() {
        val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())
        if (distance < 3) {
            if (mc.thePlayer != null && mc.thePlayer.heldItem != null) {
                val n = mc.thePlayer.heldItem.unlocalizedName.lowercase()
                if (n.contains("rod")) { // wait after hitting with the rod
                    val t = RandomUtils.randomIntInRange(230, 340)
                    Combat.wTap(t)
                    tapping = true
                    combo--
                    TimeUtils.setTimeout(fun () {
                        tapping = false
                    }, t)
                } else if (n.contains("sword")) {
                    // blockhit, but not every single hit and not always the same length
                    if (RandomUtils.randomDoubleInRange(0.0, 1.0) < MeleeBrain.blockhitChance) {
                        Mouse.rClick(RandomUtils.randomIntInRange(65, 120))
                    }
                }
            }
        } else {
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
        }
        if (combo >= 3) {
            Movement.clearLeftRight()
        }
    }

    override fun onTick() {
        var needJump = false
        val lowGround = if (mc.thePlayer != null && opponent() != null) {
            MeleeBrain.lowGround(mc.thePlayer, opponent()!!, EntityUtils.getDistanceNoY(mc.thePlayer, opponent()))
        } else 0
        if (mc.thePlayer != null) {
            // (we're the one below and they're close: stay on the low ground, don't hop up onto their level)
            if (WorldUtils.blockInFront(mc.thePlayer, 2f, 0.5f) != Blocks.air && mc.thePlayer.onGround && lowGround != 3) {
                needJump = true
                Movement.singleJump(RandomUtils.randomIntInRange(150, 250))
            }
        }
        if (opponent() != null && mc.theWorld != null && mc.thePlayer != null) {
            if (!mc.thePlayer.isSprinting) {
                Movement.startSprinting()
            }

            val distance = EntityUtils.getDistanceNoY(mc.thePlayer, opponent())

            if (distance < (DuckDueller.config?.maxDistanceLook ?: 150)) {
                Mouse.startTracking()
            } else {
                Mouse.stopTracking()
            }

            if (distance < (DuckDueller.config?.maxDistanceAttack ?: 10)) {
                if (mc.thePlayer.heldItem != null && mc.thePlayer.heldItem.unlocalizedName.lowercase().contains("sword")) {
                    Mouse.startLeftAC()
                }
            } else {
                Mouse.stopLeftAC()
            }

            if (distance > 8.8) {
                if (opponent() != null && opponent()!!.heldItem != null && opponent()!!.heldItem.unlocalizedName.lowercase().contains("bow")) {
                    if (WorldUtils.blockInFront(mc.thePlayer, 2f, 0.5f) == Blocks.air) {
                        if (!EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!) && !needJump) {
                            Movement.stopJumping()
                        } else {
                            Movement.startJumping()
                        }
                    } else {
                        Movement.startJumping()
                    }
                } else {
                    Movement.startJumping()
                }
            } else {
                if (!needJump) {
                    Movement.stopJumping()
                }
            }

            val movePriority = arrayListOf(0, 0)
            var clear = false
            var randomStrafe = false

            // low ground: on the high ground up close, either step back so they have to climb to us, or drop
            // down onto them with a jump (falling hits crit)
            if (lowGround == 2) {
                Movement.stopForward()
                Movement.startBackward()
                steppingBack = true
            } else if (steppingBack) {
                Movement.stopBackward()
                steppingBack = false
            }
            if (lowGround == 1 && MeleeBrain.shouldDropJump(distance)) {
                Movement.singleJump(RandomUtils.randomIntInRange(90, 160))
            }

            if (lowGround == 2) {
                // stepping back (above)
            } else if (distance < 1 || (distance < MeleeBrain.comboStopDist && combo >= 1)) {
                Movement.stopForward()
            } else {
                if (!tapping) {
                    Movement.startForward()
                }
            }

            if (distance < 1.5 && mc.thePlayer.heldItem != null && !mc.thePlayer.heldItem.unlocalizedName.lowercase().contains("sword")) {
                Inventory.setInvItem("sword")
                Mouse.rClickUp()
                Mouse.startLeftAC()
            }

            if ((distance in 5.7..6.5 || distance in 9.0..9.5) && !EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!)) {
                if (!Mouse.isUsingProjectile()) {
                    useRod()
                }
            }

            if (combo >= 3 && distance >= 3.2 && mc.thePlayer.onGround) {
                Movement.singleJump(RandomUtils.randomIntInRange(100, 150))
            }

            // bow: the original's cases, plus running away / low hp out of sword range / bow duel (BowBrain)
            val canShoot = distance > 5 && !Mouse.isUsingProjectile() && shotsFired < maxArrows && System.currentTimeMillis() >= nextBowAt
            val bowNow = canShoot && combo < 2 && BowBrain.shouldShoot(mc.thePlayer, opponent()!!, distance)
            if (bowNow || (EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!) && distance in 3.5f..30f) || (distance in 28.0..33.0 && !EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!))) {
                if (canShoot) {
                    clear = true
                    useBow(distance, fun () {
                        shotsFired++
                        nextBowAt = System.currentTimeMillis() + RandomUtils.randomIntInRange(150, 650)
                    })
                } else {
                    clear = false
                    if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                        movePriority[0] += 4
                    } else {
                        movePriority[1] += 4
                    }
                }
            } else {
                if (EntityUtils.entityFacingAway(mc.thePlayer, opponent()!!)) {
                    if (WorldUtils.leftOrRightToPoint(mc.thePlayer, Vec3(0.0, 0.0, 0.0))) {
                        movePriority[0] += 4
                    } else {
                        movePriority[1] += 4
                    }
                } else {
                    if (distance in 15f..8f) {
                        randomStrafe = true
                    } else {
                        randomStrafe = false
                        if (opponent() != null && opponent()!!.heldItem != null && (opponent()!!.heldItem.unlocalizedName.lowercase().contains("bow") || opponent()!!.heldItem.unlocalizedName.lowercase().contains("rod"))) {
                            randomStrafe = true
                            if (distance < 15 && !needJump) {
                                Movement.stopJumping()
                            }
                        } else {
                            if (distance < 8) {
                                // away from their aim, but committed for a while, reacting late (and not always),
                                // with the odd pause / fake (see MeleeBrain)
                                val side = MeleeBrain.strafe(mc.thePlayer, MeleeBrain.awayFromTheirAim(mc.thePlayer, opponent()!!), true)
                                when (side) {
                                    -1 -> movePriority[0] += 5
                                    1 -> movePriority[1] += 5
                                    else -> clear = true
                                }
                            }
                        }
                    }
                }
            }

            // nothing preferred: the original pressed a random A/D every tick (jitter). hold planned steps instead
            if (!clear && !randomStrafe && movePriority[0] == movePriority[1]) {
                when (MeleeBrain.strafe(mc.thePlayer, 0, distance < 8)) {
                    -1 -> movePriority[0] += 1
                    1 -> movePriority[1] += 1
                    else -> clear = true
                }
            }

            // arrows: dodge one that's going to hit, and juke around when they let go of a draw (BowBrain)
            if (distance > 4) {
                val cur = if (Movement.left()) -1 else if (Movement.right()) 1 else 0
                when (BowBrain.dodge(mc.thePlayer, opponent()!!, cur)) {
                    -1 -> { clear = false; randomStrafe = false; movePriority[0] += 10 }
                    1 -> { clear = false; randomStrafe = false; movePriority[1] += 10 }
                }
            }

            handle(clear, randomStrafe, movePriority)
        }
    }

}