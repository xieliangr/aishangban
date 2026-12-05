package com.aishangban.auto

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Random

/**
 * 闹钟接收器与调度器。
 *
 * v1.0.6 修复：
 * - goAsync() 不再持有整个多步骤任务。广播 ANR 超时为前台 10 秒 / 后台 60 秒，
 *   原实现把 finish() 放到任务结束或 120 秒兜底，任务较长时必然触发 ANR，
 *   进程被系统结束，表现为「跑着跑着自动退出」。现在 onReceive 内尽快 finish()，
 *   长时间运行交给无障碍服务（系统绑定服务）与 TaskManager 自己的 WakeLock。
 * - 精确闹钟权限缺失时降级为 setWindow/set，任务不中断。
 * - 取消与设置闹钟的 PendingIntent flag 保持一致，避免重复闹钟。
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        val wakeLock = acquireShortWakeLock(context)
        try {
            val index = intent.getIntExtra(EXTRA_TIME_INDEX, -1)
            if (index < 0) {
                runCatching { LogManager(context).log("闹钟处理异常", "缺少时段索引") }
                return
            }

            runCatching {
                val log = LogManager(context)
                log.log("闹钟触发", "时段 #${index + 1} 进程被唤醒，开始处理")
                val steps = IconConfigManager(context).getEnabledStepsWithDelays()
                if (steps.size < TaskManager.MIN_STEPS_FOR_TASK) {
                    log.log("闹钟触发", "时段 #${index + 1} 坐标点不足，跳过")
                } else {
                    log.log("闹钟触发", "时段 #${index + 1}，${steps.size} 个坐标点 开始执行")
                    TaskManager.startNew(context, steps, object : TaskManager.TaskCallback {
                        override fun onStepStart(step: Int) = log.log("开始点击", "图标 #$step")
                        override fun onStepSuccess(step: Int) = log.log("点击成功", "图标 #$step")
                        override fun onTaskError(message: String) {
                            log.log("任务错误", message)
                        }
                        override fun onTaskFinished() {
                            log.log("任务结束", "全部步骤已执行完成")
                        }
                    })
                }
                // 无论任务是否启动，都先把下一天的闹钟排上，避免被 ROM 清理后彻底失效
                scheduleOne(context, index, forceTomorrow = true)
            }.onFailure {
                runCatching { LogManager(context).log("闹钟处理异常", it.message ?: "") }
            }
        } finally {
            // 关键：必须在广播 ANR 超时前 finish()，不能等到任务结束。
            releaseShortWakeLock(wakeLock)
            runCatching { pendingResult.finish() }
        }
    }

    private fun acquireShortWakeLock(context: Context): PowerManager.WakeLock? = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        @Suppress("Deprecation")
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aishangban:alarm_receiver")
        lock.acquire(WAKE_LOCK_HOLD_MS)
        lock
    }.getOrNull()

    private fun releaseShortWakeLock(lock: PowerManager.WakeLock?) {
        runCatching { lock?.let { if (it.isHeld) it.release() } }
    }

    companion object {
        const val EXTRA_TIME_INDEX = "time_index"
        private const val MAX_LOOKAHEAD_DAYS = 365
        /** 非精确闹钟的弹性窗口（10 分钟），权限被回收时仍可触发。 */
        private const val FLEX_INTERVAL_MS = 10 * 60 * 1000L
        /** 仅覆盖 onReceive 同步处理阶段，绝不跨多步骤任务持有。 */
        private const val WAKE_LOCK_HOLD_MS = 5_000L

        /** 重新计算并安排所有已保存时间段的闹钟。 */
        fun scheduleAlarms(context: Context) {
            cancelAlarms(context)
            val prefs = Prefs(context)
            for (i in 0 until prefs.timeCount) scheduleOne(context, i, forceTomorrow = false)
        }

        /** 安排单个时间段的下一次闹钟：在 [开始, 结束) 区间内随机取一个时间点。 */
        fun scheduleOne(context: Context, index: Int, forceTomorrow: Boolean) {
            runCatching {
                val prefs = Prefs(context)
                val range = prefs.getRange(index) ?: return@runCatching
                if (!range.isValid) return@runCatching

                val config = IconConfigManager(context)
                // 所有星期都被关闭时不再排班，否则 365 天兜底后仍会在禁用日执行
                if (!(1..7).any { config.isWeekdayEnabled(it) }) {
                    LogManager(context).log("闹钟跳过", "没有启用任何执行日")
                    return@runCatching
                }

                val rangeSeconds = range.endTotalSeconds - range.startTotalSeconds
                val target = range.startTotalSeconds + Random().nextInt(rangeSeconds)
                val hour = target / 3600
                val minute = (target % 3600) / 60
                val second = target % 60

                LogManager(context).log(
                    "闹钟计算",
                    "范围=${range.displayText} 目标=" +
                        "%02d:%02d:%02d".format(hour, minute, second)
                )

                val calendar = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, second)
                    set(Calendar.MILLISECOND, 0)
                }
                if (forceTomorrow || calendar.before(Calendar.getInstance())) {
                    calendar.add(Calendar.DAY_OF_YEAR, 1)
                }

                var guard = MAX_LOOKAHEAD_DAYS
                while (!config.isWeekdayEnabled(calendar.get(Calendar.DAY_OF_WEEK)) && guard-- > 0) {
                    calendar.add(Calendar.DAY_OF_YEAR, 1)
                }
                if (guard <= 0) return@runCatching

                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    ?: return@runCatching
                val exact = canScheduleExact(alarmManager)
                if (!exact) {
                    LogManager(context).log(
                        "兼容模式",
                        "精确闹钟权限未开启，改用非精确闹钟，任务仍会执行（可能延后数分钟）"
                    )
                }

                val intent = Intent(context, AlarmReceiver::class.java).apply {
                    putExtra(EXTRA_TIME_INDEX, index)
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    index,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                if (exact) {
                    alarmManager.setAlarmClock(
                        AlarmManager.AlarmClockInfo(calendar.timeInMillis, pendingIntent),
                        pendingIntent
                    )
                } else {
                    val scheduled = runCatching {
                        alarmManager.setWindow(
                            AlarmManager.RTC_WAKEUP,
                            calendar.timeInMillis,
                            FLEX_INTERVAL_MS,
                            pendingIntent
                        )
                    }.isSuccess
                    if (!scheduled) {
                        runCatching {
                            alarmManager.set(AlarmManager.RTC_WAKEUP, calendar.timeInMillis, pendingIntent)
                        }
                    }
                }

                val label = if (forceTomorrow) "下次执行" else "首次执行"
                val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                    .format(Date(calendar.timeInMillis))
                LogManager(context).log(label, "${if (exact) "精确" else "兼容"} $time")
            }.onFailure {
                runCatching { LogManager(context).log("闹钟安排异常", it.message ?: "") }
            }
        }

        /** 取消所有已安排的闹钟。flag 必须与 scheduleOne 完全一致。 */
        fun cancelAlarms(context: Context) {
            runCatching {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    ?: return
                for (i in 0 until MAX_ALARM_SLOTS) {
                    val intent = Intent(context, AlarmReceiver::class.java).apply {
                        putExtra(EXTRA_TIME_INDEX, i)
                    }
                    val pendingIntent = PendingIntent.getBroadcast(
                        context,
                        i,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    alarmManager.cancel(pendingIntent)
                }
            }
        }

        private fun canScheduleExact(alarmManager: AlarmManager): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) alarmManager.canScheduleExactAlarms()
            else true

        private const val MAX_ALARM_SLOTS = 100
    }
}
