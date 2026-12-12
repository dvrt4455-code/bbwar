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

    fun turnTo(yaw: Float, pitch: Float, maxStep: Float = 35f): Float {
        val p = mc.thePlayer ?: return 999f
        val dyaw = MathHelper.wrapAngleTo180_float(yaw - p.rotationYaw)
        val dpitch = pitch - p.rotationPitch
        val off = sqrt(dyaw * dyaw + dpitch * dpitch)
        // ease: take most of the way, capped, with a hint of noise so it isn't perfectly mechanical
        val f = RandomUtils.randomDoubleInRange(0.55, 0.8).toFloat()
        var sy = (dyaw * f).coerceIn(-maxStep, maxStep)
        var sp = (dpitch * f).coerceIn(-maxStep * 0.7f, maxStep * 0.7f)
        if (abs(dyaw) < 1.5f) sy = dyaw
        if (abs(dpitch) < 1.5f) sp = dpitch
        p.rotationYaw += sy
        p.rotationPitch = (p.rotationPitch + sp).coerceIn(-90f, 90f)
        return off
    }
}
