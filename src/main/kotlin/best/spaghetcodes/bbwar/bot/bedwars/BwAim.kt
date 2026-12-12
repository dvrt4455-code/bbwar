package best.spaghetcodes.bbwar.bot.bedwars

import best.spaghetcodes.bbwar.DuckDueller
import best.spaghetcodes.bbwar.utils.RandomUtils
import net.minecraft.util.MathHelper
import net.minecraft.util.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/** Turns the camera toward a point at a limited speed (a little noise, no instant snaps). */
object BwAim {

    private val mc get() = DuckDueller.mc

    /** Yaw/pitch to look at this point from our eyes. */
    fun anglesTo(target: Vec3): FloatArray {
        val eyes = BwWorld.eyes()
        val dx = target.xCoord - eyes.xCoord
        val dy = target.yCoord - eyes.yCoord
        val dz = target.zCoord - eyes.zCoord
        val yaw = Math.toDegrees(atan2(dz, dx)).toFloat() - 90f
        val pitch = (-Math.toDegrees(atan2(dy, sqrt(dx * dx + dz * dz)))).toFloat()
        return floatArrayOf(yaw, pitch)
    }

    /**
     * Turn toward the point by at most maxStep degrees this tick. Returns how far off we still are (degrees).
     */
    fun lookAt(target: Vec3, maxStep: Float = 35f): Float {
        if (mc.thePlayer == null) return 999f
        val want = anglesTo(target)
        return turnTo(want[0], want[1], maxStep)
    }

    private var overshootYaw = 0f
    private var lastWantYaw = Float.NaN

    fun turnTo(yaw: Float, pitch: Float, maxStep: Float = 35f): Float {
        val p = mc.thePlayer ?: return 999f
        // a slow hand drift on top of the target, and the game's own turn speed
        val drift = BwHuman.drift()
        val cap = minOf(maxStep, BwHuman.turnSpeed)
        // new target far away: sometimes swing a little past it first (corrected over the next ticks)
        if (lastWantYaw.isNaN() || abs(MathHelper.wrapAngleTo180_float(yaw - lastWantYaw)) > 25f) {
            val turn = MathHelper.wrapAngleTo180_float(yaw - p.rotationYaw)
            overshootYaw = if (abs(turn) > 30f && RandomUtils.randomDoubleInRange(0.0, 1.0) < BwHuman.overshootChance)
                turn * RandomUtils.randomDoubleInRange(0.05, 0.14).toFloat() else 0f
        }
        lastWantYaw = yaw
        val dyaw = MathHelper.wrapAngleTo180_float(yaw + overshootYaw + drift[0] - p.rotationYaw)
        val dpitch = pitch + drift[1] - p.rotationPitch
        val off = sqrt(dyaw * dyaw + dpitch * dpitch)
        if (abs(dyaw) < 3f) overshootYaw *= 0.5f // reached the overshoot: come back
        // ease: most of the way while far, gentler close in (no snapping onto the exact angle)
        val f = if (off > 20f) RandomUtils.randomDoubleInRange(0.45, 0.7).toFloat() else RandomUtils.randomDoubleInRange(0.3, 0.55).toFloat()
        val sy = (dyaw * f).coerceIn(-cap, cap)
        val sp = (dpitch * f).coerceIn(-cap * 0.7f, cap * 0.7f)
        p.rotationYaw += sy
        p.rotationPitch = (p.rotationPitch + sp).coerceIn(-90f, 90f)
        // how far off the real target we are (without the drift)
        val ry = MathHelper.wrapAngleTo180_float(yaw - p.rotationYaw)
        val rp = pitch - p.rotationPitch
        return sqrt(ry * ry + rp * rp)
    }
}
