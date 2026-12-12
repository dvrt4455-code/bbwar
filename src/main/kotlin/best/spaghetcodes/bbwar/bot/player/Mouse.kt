package best.spaghetcodes.bbwar.bot.player

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.utils.EntityUtils
import best.spaghetcodes.bbwar.utils.RandomUtils
import best.spaghetcodes.bbwar.utils.TimeUtils
import net.minecraft.client.settings.KeyBinding
import net.minecraft.util.MathHelper
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent
import net.minecraftforge.fml.common.gameevent.TickEvent
import kotlin.math.abs

object Mouse {

    private var leftAC = false
    var rClickDown = false

    private var tracking = false

    private var _usingProjectile = false
    private var _usingPotion = false
    private var _runningAway = false

    private var leftClickDur = 0

    private var lastLeftClick = 0L

    private var runningRotations: FloatArray? = null

    private var splashAim = 0.0

    // how far the camera is from its target, and whether a rod is being aimed
    @Volatile var aimError = 0f
    @Volatile var rodAiming = false

    // ---- rods (any distance): same aim point, same top speed, same cast timing as the original, but not
    // snappy. the original jumps the camera a fixed amount twice a tick (a constant-speed jump up to the lead point,
    // then a jump back down after the cast). here: one step per game tick that starts gently, gets smaller as it
    // arrives, and is spread smoothly over the rendered frames; after the cast it eases back down to their body
    @Volatile var rodSettleUntil = 0L
    private var rodLastTick = -1
    private var lastStepYaw = 0f
    private var lastStepPitch = 0f
    @Volatile private var pendingYaw = 0f
    @Volatile private var pendingPitch = 0f
    private var lastFrameNs = 0L

    private fun flushPending() {
        val p = DuckDueller.mc.thePlayer ?: return
        if (pendingYaw != 0f || pendingPitch != 0f) {
            p.rotationYaw += pendingYaw
            p.rotationPitch = (p.rotationPitch + pendingPitch).coerceIn(-90f, 90f)
            pendingYaw = 0f
            pendingPitch = 0f
        }
    }

    /** spreads the rod step over the frames of the tick (~45ms), so it glides instead of jumping */
    @SubscribeEvent
    fun onRender(ev: TickEvent.RenderTickEvent) {
        if (ev.phase != TickEvent.Phase.START) return
        val now = System.nanoTime()
        val dt = (now - lastFrameNs) / 1_000_000_000.0f
        lastFrameNs = now
        val p = DuckDueller.mc.thePlayer ?: return
        if (pendingYaw == 0f && pendingPitch == 0f) return
        if (dt <= 0f || dt > 0.1f) return
        val f = (dt / 0.035f).coerceIn(0f, 1f)
        val sy = pendingYaw * f
        val sp = pendingPitch * f
        // setAngles is what real mouse movement uses (units of 0.15 degrees)
        p.setAngles(sy / 0.15f, -sp / 0.15f)
        pendingYaw -= sy
        pendingPitch -= sp
        if (abs(pendingYaw) < 0.01f) pendingYaw = 0f
        if (abs(pendingPitch) < 0.01f) pendingPitch = 0f
    }

    /** one eased step per game tick toward the original's rod aim point; top speed = the original's (2 steps a tick) */
    private fun rodStep(rotations: FloatArray, maxRotH: Float, maxRotV: Float, lookRand: Double) {
        val player = DuckDueller.mc.thePlayer
        if (player.ticksExisted == rodLastTick) return
        rodLastTick = player.ticksExisted
        flushPending()
        val ey = MathHelper.wrapAngleTo180_float(rotations[0] - player.rotationYaw)
        val ep = rotations[1] - player.rotationPitch
        aimError = kotlin.math.sqrt((ey * ey + ep * ep).toDouble()).toFloat()
        // a bit above the original's top speed, so the gentler start/finish still gets there in time
        var capH = maxRotH * 2.3f
        var capV = maxRotV * 2.3f
        if (!rodAiming) {
            // coming back down after the cast: a bit slower
            capH *= 0.85f
            capV *= 0.8f
        }
        val noise = lookRand * 0.3
        // ease out: a random 80-92% of what's left; ease in: at most 80% of the top speed faster than last tick
        val ease = RandomUtils.randomDoubleInRange(0.8, 0.92).toFloat()
        var sy = (ey * ease + RandomUtils.randomDoubleInRange(-noise, noise).toFloat()).coerceIn(-capH, capH)
        var sp = (ep * ease * RandomUtils.randomDoubleInRange(0.93, 1.0).toFloat() + RandomUtils.randomDoubleInRange(-noise, noise).toFloat()).coerceIn(-capV, capV)
        val limH = abs(lastStepYaw) + capH * 0.8f
        val limV = abs(lastStepPitch) + capV * 0.8f
        if (abs(sy) > limH) sy = kotlin.math.sign(sy) * limH
        if (abs(sp) > limV) sp = kotlin.math.sign(sp) * limV
        lastStepYaw = sy
        lastStepPitch = sp
        pendingYaw = sy
        pendingPitch = sp
    }

    fun leftClick() {
        if (best.spaghetcodes.bbwar.bot.features.ThrowMatch.active) return
        if (DuckDueller.config?.autoClicker == false) return
        if (DuckDueller.bot?.toggled() == true && DuckDueller.mc.thePlayer != null && !DuckDueller.mc.thePlayer.isUsingItem) {
            DuckDueller.mc.thePlayer.swingItem()
            best.spaghetcodes.bbwar.bot.HumanCheck.click()
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, true)
            if (DuckDueller.mc.objectMouseOver != null && DuckDueller.mc.objectMouseOver.entityHit != null) {
                DuckDueller.mc.playerController.attackEntity(DuckDueller.mc.thePlayer, DuckDueller.mc.objectMouseOver.entityHit)
            }
        }
    }

    fun rClick(duration: Int) {
        if (best.spaghetcodes.bbwar.bot.features.ThrowMatch.active) return
        if (DuckDueller.bot?.toggled() == true) {
            if (!rClickDown) {
                rClickDown()
                TimeUtils.setTimeout(this::rClickUp, duration)
            }
        }
    }

    fun startLeftAC() {
        if (best.spaghetcodes.bbwar.bot.features.ThrowMatch.active) return
        if (DuckDueller.bot?.toggled() == true) {
            leftAC = true
        }
    }

    fun stopLeftAC() {
        // no need to check for toggled state here
        leftAC = false
    }

    fun startTracking() {
        tracking = true
    }

    fun stopTracking() {
        tracking = false
    }

    fun setUsingProjectile(proj: Boolean) {
        _usingProjectile = proj
    }

    fun isUsingProjectile(): Boolean {
        return _usingProjectile
    }

    fun setUsingPotion(potion: Boolean) {
        _usingPotion = potion
        if (!_usingPotion) {
            splashAim = 0.0
        }
    }

    fun isUsingPotion(): Boolean {
        return _usingPotion
    }

    fun setRunningAway(runningAway: Boolean) {
        _runningAway = runningAway
        runningRotations = null // make sure to clear this, otherwise running away gets buggy asf
    }

    fun isRunningAway(): Boolean {
        return _runningAway
    }

    private fun leftACFunc() {
        if (DuckDueller.bot?.toggled() == true && leftAC) {
            if (!DuckDueller.mc.thePlayer.isUsingItem) {
                val minCPS = DuckDueller.config?.minCPS ?: 10
                val maxCPS = DuckDueller.config?.maxCPS ?: 14

                if (System.currentTimeMillis() >= lastLeftClick + (1000 / RandomUtils.randomIntInRange(minCPS, maxCPS))) {
                    leftClick()
                    lastLeftClick = System.currentTimeMillis()
                }
            }
        }
    }

    private fun rClickDown() {
        if (DuckDueller.bot?.toggled() == true) {
            rClickDown = true
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, true)
        }
    }

    fun rClickUp() {
        if (DuckDueller.bot?.toggled() == true) {
            rClickDown = false
            KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindUseItem.keyCode, false)
        }
    }

    @SubscribeEvent
    fun onTick(ev: TickEvent.ClientTickEvent) {
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true) {
            if (leftAC) {
                leftACFunc()
            }

            if (leftClickDur > 0) {
                leftClickDur--
            } else if (DuckDueller.config?.autoClicker != false) {
                // (with the auto clicker off, leave the attack key alone so your own clicks aren't cut off)
                KeyBinding.setKeyBindState(DuckDueller.mc.gameSettings.keyBindAttack.keyCode, false)
            }
        }
        if (DuckDueller.mc.thePlayer != null && DuckDueller.bot?.toggled() == true && tracking && DuckDueller.bot?.opponent() != null) {
            if (_runningAway) {
                _usingProjectile = false
            }
            var rotations = EntityUtils.getRotations(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent(), false)

            if (rotations != null) {
                if (_runningAway) {
                    if (runningRotations == null) {
                        runningRotations = rotations
                        runningRotations!![0] += 180 + RandomUtils.randomDoubleInRange(-5.0, 5.0).toFloat()
                    }
                    rotations = runningRotations!!
                }

                if (_usingPotion) {
                    if (splashAim == 0.0) {
                        splashAim = RandomUtils.randomDoubleInRange(80.0, 90.0)
                    }
                    rotations[1] = splashAim.toFloat()
                }

                val lookRand = (DuckDueller.config?.lookRand ?: 0).toDouble()
                var dyaw = ((rotations[0] - DuckDueller.mc.thePlayer.rotationYaw) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()
                var dpitch = ((rotations[1] - DuckDueller.mc.thePlayer.rotationPitch) + RandomUtils.randomDoubleInRange(-lookRand, lookRand)).toFloat()

                val factor = when (EntityUtils.getDistanceNoY(DuckDueller.mc.thePlayer, DuckDueller.bot?.opponent()!!)) {
                    in 0f..10f -> 1.0f
                    in 10f..20f -> 0.6f
                    in 20f..30f -> 0.4f
                    else -> 0.2f
                }

                aimError = kotlin.math.sqrt((dyaw * dyaw + dpitch * dpitch).toDouble()).toFloat()

                val rodSmooth = (rodAiming || System.currentTimeMillis() < rodSettleUntil) && !_runningAway && !_usingPotion

                val maxRotH = (DuckDueller.config?.lookSpeedHorizontal ?: 10).toFloat() * factor
                val maxRotV = (DuckDueller.config?.lookSpeedVertical ?: 5).toFloat() * factor

                if (rodSmooth) {
                    rodStep(rotations, maxRotH, maxRotV, lookRand)
                    return
                }
                flushPending()
                rodLastTick = -1
                lastStepYaw = 0f
                lastStepPitch = 0f

                if (abs(dyaw) > maxRotH) {
                    dyaw = if (dyaw > 0) {
                        maxRotH
                    } else {
                        -maxRotH
                    }
                }

                if (abs(dpitch) > maxRotV) {
                    dpitch = if (dpitch > 0) {
                        maxRotV
                    } else {
                        -maxRotV
                    }
                }

                DuckDueller.mc.thePlayer.rotationYaw += dyaw
                DuckDueller.mc.thePlayer.rotationPitch += dpitch
            }
        }
    }

}