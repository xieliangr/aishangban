package com.aishangban.auto

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无障碍服务：负责执行点击手势、唤醒屏幕与解锁。
 *
 * v1.0.6 修复：点击路径补上 lineTo（只有 moveTo 在不少机型上不会形成有效点击），
 * 并通过 GestureResultCallback 区分「手势已提交」与「点击真正完成」，
 * 避免日志误报“点击成功”而目标 App 实际没有反应。
 */
class AutoAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AccessibilityUtils.notifyServiceStateChanged(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        AccessibilityUtils.notifyServiceStateChanged(this)
        super.onDestroy()
    }

    fun wakeAndUnlock() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                performGlobalAction(GLOBAL_ACTION_WAKE)
                return
            }
            val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
            if (!pm.isInteractive) {
                @Suppress("Deprecation")
                val wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "aishangban:wake"
                )
                try {
                    wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
                } finally {
                    if (wakeLock.isHeld) wakeLock.release()
                }
            }
        }
    }

    fun dismissKeyguard() {
        runCatching {
            val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                GLOBAL_ACTION_DISMISS_KEYGUARD_SECURE
            } else {
                GLOBAL_ACTION_DISMISS_KEYGUARD
            }
            performGlobalAction(action)
        }
    }

    companion object {
        private const val WAKE_LOCK_TIMEOUT_MS = 3_000L
        private const val GLOBAL_ACTION_WAKE = 16
        private const val GLOBAL_ACTION_DISMISS_KEYGUARD = 15
        private const val GLOBAL_ACTION_DISMISS_KEYGUARD_SECURE = 18

        @Volatile
        private var instance: AutoAccessibilityService? = null

        val isRunning: Boolean get() = instance != null

        fun getInstance(): AutoAccessibilityService? = instance

        /**
         * 执行点击。返回值只表示手势是否成功提交给系统；真正结果通过 [onResult] 回调：
         * true = GestureResultCallback.onCompleted，false = 提交失败或被取消。
         */
        fun performClick(x: Int, y: Int, onResult: (Boolean) -> Unit): Boolean {
            val service = instance
            if (service == null) {
                onResult(false)
                return false
            }
            val reported = AtomicBoolean(false)
            fun report(value: Boolean) {
                if (reported.compareAndSet(false, true)) onResult(value)
            }
            return runCatching {
                val path = Path().apply {
                    moveTo(x.toFloat(), y.toFloat())
                    // moveTo 只设置起点，必须形成线段才会被识别为一次点击
                    lineTo(x.toFloat() + 1f, y.toFloat() + 1f)
                }
                val stroke = GestureDescription.StrokeDescription(path, 50L, CLICK_DURATION_MS)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val dispatched = service.dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) = report(true)
                        override fun onCancelled(gestureDescription: GestureDescription?) = report(false)
                    },
                    Handler(Looper.getMainLooper())
                )
                if (!dispatched) report(false)
                dispatched
            }.onFailure {
                report(false)
            }.getOrDefault(false)
        }

        private const val CLICK_DURATION_MS = 100L
    }
}
