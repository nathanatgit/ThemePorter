// Vendored from QWEA0/Liquid-Glass-Android@ea7908990247 (C:\Users\Han\AppData\Local/Temp/claude/cc9cfa003fc0e8f9/43acb8a8-3f69-4b1d-a212-96be8e25a804/scratchpad/lg/liquidglass/src/main/java/com/example/liquidglass/GlassAccessibility.kt), MIT licence: third_party/liquidglass/LICENSE
/**
 * 无障碍与省电降级检测（对应 iOS 的 Reduce Transparency / Reduce Motion / Increase Contrast）
 *
 * Android 没有与 iOS 完全一一对应的系统开关，这里取最接近的信号：
 * - 降低透明度 → 「高对比度文字」(Settings.Secure high_text_contrast_enabled)
 * - 减弱动效   → 「移除动画」(ValueAnimator.areAnimatorsEnabled / animator_duration_scale)
 * - 省电模式   → PowerManager.isPowerSaveMode（降低采样频率、关闭传感器光源）
 *
 * [LiquidGlassView] 在 attach 时查询一次并缓存；宿主可调用
 * [LiquidGlassView.refreshAccessibilityState] 主动刷新。
 */
package dev.nebula.glass

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

object GlassAccessibility {

    /**
     * 用户是否偏好降低透明度
     *
     * 以「高对比度文字」为信号：开启它的用户通常也需要更实的背景来保证可读性。
     */
    fun prefersReducedTransparency(context: Context): Boolean {
        return try {
            Settings.Secure.getInt(
                context.contentResolver,
                "high_text_contrast_enabled",
                0
            ) == 1
        } catch (_: Exception) {
            false
        }
    }

    @Volatile private var reducedAt = Long.MIN_VALUE / 2
    @Volatile private var reduced = false

    /**
     * [prefersReducedTransparency] read at most every 5 s: draw paths call this per frame, and each uncached read is
     * a settings provider query.
     */
    fun reducedTransparency(context: Context): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - reducedAt > 5000) { reducedAt = now; reduced = prefersReducedTransparency(context) }
        return reduced
    }

    /**
     * 用户是否偏好减弱动效（系统「移除动画」）
     */
    fun prefersReducedMotion(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return !ValueAnimator.areAnimatorsEnabled()
        }
        return try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 是否处于省电模式
     */
    fun isPowerSaveMode(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isPowerSaveMode
    }
}
