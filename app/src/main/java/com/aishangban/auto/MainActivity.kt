package com.aishangban.auto

import android.Manifest
import android.app.AlarmManager
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Calendar
import java.util.Date
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 主界面。
 *
 * 闪退修复点 #8：
 * 1) 所有 findViewById 都用安全方式获取，缺少视图时不再 NPE；
 * 2) 权限申请与跳转系统设置都包 runCatching，避免 ActivityNotFoundException；
 * 3) 坐标输入全部安全解析并校验，非法输入给出提示而不是抛异常；
 * 4) RecyclerView 删除使用 bindingAdapterPosition，避免旧位置越界崩溃；
 * 5) 时间段读取使用 Prefs 安全封装。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var iconManager: IconConfigManager
    private lateinit var prefs: Prefs

    private val timeRanges = mutableListOf<TimeRange>()
    private val coordInputs = mutableMapOf<Int, Pair<EditText, EditText>>()
    private val delayInputs = mutableMapOf<Int, EditText>()
    private val switches = mutableMapOf<Int, Switch>()
    private val weekdayButtons = mutableMapOf<Int, Button>()
    private val weekdayButtonState = mutableMapOf<Int, Boolean>()

    private var pendingStartHour = 0
    private var pendingStartMinute = 0
    private var accessibilityWarnedThisSession = false

    /** 监听无障碍服务连接/断开，即时刷新界面状态。 */
    private val serviceStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateServiceStatus(findViewById(R.id.serviceStatus))
        }
    }
    private var receiverRegistered = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted == false) toast("建议开启通知权限以接收任务状态")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // v1.0.5：启动路径逐段兜底。任何一段初始化异常都只记录日志，绝不让异常
        // 冒泡到主线程导致「打开闪一下就退出」。宁可某些功能降级，也要保证界面能打开。
        runCatching {
            iconManager = IconConfigManager(this)
            iconManager.ensureDefaults()
            prefs = Prefs(this)
        }.onFailure { logStartupError("初始化配置", it) }

        if (this::iconManager.isInitialized && this::prefs.isInitialized) {
            runCatching { initViews() }.onFailure { logStartupError("初始化界面", it) }
            runCatching { loadSavedData() }.onFailure { logStartupError("加载数据", it) }
            runCatching { checkPermissions() }.onFailure { logStartupError("权限检查", it) }
        }
    }

    /** 启动阶段异常统一在这里记录，绝不抛出。 */
    private fun logStartupError(stage: String, error: Throwable) {
        runCatching { LogManager(this).log("启动异常-$stage", error.message ?: error.toString()) }
    }

    private fun initViews() {
        val statusText = findViewById<TextView>(R.id.serviceStatus)
        val iconContainer = findViewById<LinearLayout>(R.id.iconListContainer)
        val weekdayContainer = findViewById<LinearLayout>(R.id.weekdayContainer)

        updateServiceStatus(statusText)

        for (step in 1..IconConfigManager.MAX_STEPS) {
            iconContainer?.addView(createCoordRow(step))
            if (step < IconConfigManager.MAX_STEPS) {
                iconContainer?.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1
                    )
                    setBackgroundColor(
                        ContextCompat.getColor(this@MainActivity, R.color.divider)
                    )
                })
            }
        }
        if (weekdayContainer != null) initWeekdayButtons(weekdayContainer)

        renderTimeList()

        findViewById<View>(R.id.btnStartService)?.setOnClickListener {
            if (!AutoAccessibilityService.isRunning &&
                AccessibilityUtils.isEnabledInSystem(this)
            ) {
                toast("服务开启中未连接：请在设置里关闭再打开一次无障碍开关")
            }
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { toast("无法打开无障碍设置") }
        }
        findViewById<View>(R.id.btnAddTime)?.setOnClickListener { showRangePicker() }
        findViewById<View>(R.id.btnStop)?.setOnClickListener {
            TaskManager.stopActive()
            AlarmReceiver.cancelAlarms(this)
            LogManager(this).log("手动停止", "已取消所有闹钟")
            toast("任务已停止，闹钟已取消")
        }
        findViewById<View>(R.id.btnLog)?.setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }
        findViewById<View>(R.id.btnSave)?.setOnClickListener { saveAll() }
    }

    /**
     * 重新渲染时间段列表。
     *
     * 这里改用 LinearLayout 平铺条目，而不是 RecyclerView：
     * 页面外层是 ScrollView，ScrollView 里嵌套 wrap_content 的 RecyclerView
     * 在部分系统上高度测量不可靠，只会显示第一个条目，导致第二个时间段
     * “看不到也滑不到”。时间段数量很少（通常 1~3 个），直接平铺更简单可靠，
     * 且能随外层 ScrollView 一起正常滚动。
     */
    private fun renderTimeList() {
        val container = findViewById<LinearLayout>(R.id.timeList) ?: return
        container.removeAllViews()

        if (timeRanges.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.time_empty)
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                gravity = android.view.Gravity.CENTER
                background = ContextCompat.getDrawable(context, R.drawable.bg_time_item)
                setPadding(dpToPx(12), dpToPx(22), dpToPx(12), dpToPx(22))
            }
            container.addView(empty)
        } else {
            timeRanges.forEachIndexed { index, range ->
                container.addView(createTimeRow(range, index))
            }
        }

        findViewById<TextView>(R.id.timeCountText)?.text =
            getString(R.string.time_count, timeRanges.size)
    }

    private fun createTimeRow(range: TimeRange, index: Int): View {
        val row = layoutInflater.inflate(R.layout.item_time, null, false)
        val indexText = row.findViewById<TextView>(R.id.timeIndex)
        indexText.text = (index + 1).toString()

        row.findViewById<TextView>(R.id.timeText).text = range.displayText

        row.findViewById<View>(R.id.deleteBtn).setOnClickListener {
            // 用捕获的 index 删除，删除后立即重绘，避免持有旧 position 越界
            if (index in timeRanges.indices) {
                timeRanges.removeAt(index)
                renderTimeList()
            }
        }
        return row
    }

    private fun createCoordRow(step: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(48)
            )
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

        val switch = Switch(this).apply {
            isChecked = iconManager.isEnabled(step)
            layoutParams = LinearLayout.LayoutParams(dpToPx(44), -2)
        }
        switches[step] = switch
        row.addView(switch)

        val label = TextView(this).apply {
            text = step.toString()
            textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.primary))
            background = ContextCompat.getDrawable(context, R.drawable.bg_step_badge)
            layoutParams = LinearLayout.LayoutParams(dpToPx(30), dpToPx(30)).apply {
                setMargins(0, 0, dpToPx(6), 0)
            }
        }
        row.addView(label)

        val saved = iconManager.getPoint(step)
        val xInput = makeCoordInput("X", saved?.x?.toString().orEmpty(), 70)
        val yInput = makeCoordInput("Y", saved?.y?.toString().orEmpty(), 70)
        row.addView(xInput)
        row.addView(yInput)
        coordInputs[step] = xInput to yInput

        val delayInput = makeCoordInput("秒", iconManager.getPointDelay(step).toString(), 60)
        row.addView(delayInput)
        delayInputs[step] = delayInput

        return row
    }

    /** 统一的坐标/间隔输入框：圆角背景、居中、数字键盘。 */
    private fun makeCoordInput(hint: String, value: String, widthDp: Int): EditText =
        EditText(this).apply {
            this.hint = hint
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            background = ContextCompat.getDrawable(context, R.drawable.bg_input)
            setPadding(0, dpToPx(10), 0, dpToPx(10))
            layoutParams = LinearLayout.LayoutParams(dpToPx(widthDp), -2).apply {
                setMargins(dpToPx(3), 0, dpToPx(3), 0)
            }
            if (value.isNotEmpty()) setText(value)
        }

    private fun initWeekdayButtons(container: LinearLayout) {
        val labels = arrayOf("日", "一", "二", "三", "四", "五", "六")
        for (i in 0..6) {
            val dayOfWeek = i + 1
            val button = Button(this).apply {
                text = labels[i]
                textSize = 14f
                isAllCaps = false
                minHeight = 0
                minimumHeight = 0
                layoutParams = LinearLayout.LayoutParams(0, dpToPx(42), 1f).apply {
                    setMargins(dpToPx(2), 0, dpToPx(2), 0)
                }
            }
            val enabled = iconManager.isWeekdayEnabled(dayOfWeek)
            weekdayButtonState[dayOfWeek] = enabled
            updateWeekdayButtonColor(button, enabled)
            button.setOnClickListener {
                val current = weekdayButtonState[dayOfWeek] ?: true
                val next = !current
                weekdayButtonState[dayOfWeek] = next
                updateWeekdayButtonColor(button, next)
            }
            weekdayButtons[dayOfWeek] = button
            container.addView(button)
        }
    }

    private fun updateWeekdayButtonColor(button: Button, enabled: Boolean) {
        button.background = if (enabled) {
            android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    ContextCompat.getColor(this, R.color.primary),
                    ContextCompat.getColor(this, R.color.accent)
                )
            ).apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(21).toFloat()
            }
        } else {
            roundedDrawable(ContextCompat.getColor(this, R.color.weekday_off))
        }
        button.setTextColor(
            ContextCompat.getColor(this, if (enabled) R.color.white else R.color.weekday_off_text)
        )
    }

    /** 生成圆角背景，让星期按钮更柔和。 */
    private fun roundedDrawable(color: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(21).toFloat()
            setColor(color)
        }

    private fun updateServiceStatus(statusText: TextView?) {
        if (statusText == null) return
        val connected = AutoAccessibilityService.isRunning
        val enabledInSystem = AccessibilityUtils.isEnabledInSystem(this)
        val dotColorRes: Int
        when {
            connected -> {
                statusText.text = getString(R.string.service_running)
                dotColorRes = R.color.status_running
            }
            enabledInSystem -> {
                // 系统开关开着但进程内实例尚未绑定：进程重启后的过渡态，不是"未开启"。
                // 系统会自行重新绑定，提示用户而不是误导其重复去设置页开关。
                statusText.text = getString(R.string.service_reconnecting)
                dotColorRes = R.color.status_reconnecting
            }
            else -> {
                statusText.text = getString(R.string.service_stopped)
                dotColorRes = R.color.status_stopped
            }
        }
        // 状态条位于渐变头图上：文字统一白色，靠左侧圆点的颜色区分状态
        statusText.setTextColor(ContextCompat.getColor(this, R.color.white))
        ContextCompat.getDrawable(this, R.drawable.bg_status_dot)?.mutate()?.let { dot ->
            dot.setTint(ContextCompat.getColor(this, dotColorRes))
            statusText.setCompoundDrawablesWithIntrinsicBounds(dot, null, null, null)
        }
    }

    private fun showRangePicker() {
        val now = Calendar.getInstance()
        // Activity 正在结束/旋转后弹窗可能抛 BadTokenException，
        // 这类主线程异常会交回系统处理器结束进程，必须兜住。
        runCatching {
            TimePickerDialog(
                this,
                { _, startHour, startMinute ->
                    pendingStartHour = startHour
                    pendingStartMinute = startMinute
                    runCatching {
                        TimePickerDialog(
                            this,
                            { _, endHour, endMinute ->
                                val range = TimeRange(pendingStartHour, pendingStartMinute, endHour, endMinute)
                                if (!range.isValid) {
                                    toast("结束时间必须晚于开始时间")
                                } else {
                                    timeRanges.add(range)
                                    renderTimeList()
                                    toast("已添加第 ${timeRanges.size} 个时间段，别忘点保存")
                                }
                            },
                            now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), true
                        ).show()
                    }.onFailure { logStartupError("结束时间弹窗", it) }
                },
                now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), true
            ).show()
        }.onFailure { logStartupError("开始时间弹窗", it) }
    }

    private fun loadSavedData() {
        runCatching {
            for (i in 0 until prefs.timeCount) {
                prefs.getRange(i)?.let { timeRanges.add(it) }
            }
            renderTimeList()
        }.onFailure { LogManager(this).log("加载配置异常", it.message ?: "") }
    }

    private fun saveAll() {
        val switchStates = switches.mapValues { it.value.isChecked }
        iconManager.setEnabledBatch(switchStates)
        iconManager.setWeekdaysBatch(weekdayButtonState)

        var validCount = 0
        for (step in 1..IconConfigManager.MAX_STEPS) {
            val pair = coordInputs[step] ?: continue
            val xs = pair.first.text?.toString()?.trim().orEmpty()
            val ys = pair.second.text?.toString()?.trim().orEmpty()
            if (xs.isEmpty() || ys.isEmpty()) {
                iconManager.removePoint(step)
            } else {
                val x = xs.toIntOrNull()
                val y = ys.toIntOrNull()
                if (x != null && y != null && x in 0..10000 && y in 0..10000) {
                    iconManager.setPoint(step, x, y)
                    if (switchStates[step] == true) validCount++
                } else {
                    toast("图标 #$step 坐标无效，已跳过")
                }
            }

            delayInputs[step]?.let { input ->
                val delay = input.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 10
                input.setText(delay.toString())
                iconManager.setPointDelay(step, delay)
            }
        }

        if (validCount < 2) {
            toast("请至少设置2个图标的坐标并启用")
            return
        }
        if (timeRanges.isEmpty()) {
            toast("请至少添加一个时间段")
            return
        }

        prefs.saveRanges(timeRanges)
        AlarmReceiver.scheduleAlarms(this)
        toast("保存成功！每天将在时间段内随机时间执行一轮")
    }

    private fun checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }

        val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            // v1.0.5：绝不在这里 startActivity 跳转系统设置页。
            // 用户平时不打开 App（任务定时自动跑），exactAlarmHintShown 一直是 false；
            // 一旦权限被 ROM 回收，首次打开就被强制踢到设置页，表现为「闪一下就退出」。
            // 任务调度层已自动降级为非精确闹钟，这里只做文字提示，不打断用户。
            if (!prefs.exactAlarmHintShown) {
                prefs.markExactAlarmHintShown()
                toast("精确闹钟权限未开启，任务将以兼容模式运行（可能延后几分钟）")
            }
            // v1.0.6：不在这里无条件 cancel+reschedule。
            // onResume 的 ensureAlarmsAndWarnAccessibility() 已按「每天一次」兜底补排，
            // 每次打开都重排会导致下一次执行时间反复随机化，甚至同一天跑多轮。
        }
    }

    override fun onStart() {
        super.onStart()
        if (!receiverRegistered) {
            runCatching {
                // targetSdk 34 在 Android 13+ 必须显式声明导出标志，
                // 两参数 registerReceiver 会抛 SecurityException 并被吞掉，导致状态永不刷新。
                ContextCompat.registerReceiver(
                    this,
                    serviceStateReceiver,
                    IntentFilter(AccessibilityUtils.ACTION_SERVICE_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching { updateServiceStatus(findViewById(R.id.serviceStatus)) }
        runCatching { ensureAlarmsAndWarnAccessibility() }
            .onFailure { logStartupError("恢复检查", it) }
    }

    /**
     * v1.0.4：每次打开应用做两件事——
     * 1) 系统无障碍开关被关（常见于国产 ROM 夜间强制停止/清理后台）时明确提示用户，
     *    因为 App 无法自行重新打开该开关，只能引导用户去设置里开一次；
     * 2) 每天兜底重新调度一次闹钟，防止闹钟被 ROM 清理后彻底失效。
     */
    private fun ensureAlarmsAndWarnAccessibility() {
        // 无障碍被系统关闭时提示（只在本进程内提示一次，避免频繁弹出）
        if (!AutoAccessibilityService.isRunning && !AccessibilityUtils.isEnabledInSystem(this)) {
            if (!accessibilityWarnedThisSession) {
                accessibilityWarnedThisSession = true
                toast("无障碍服务已被系统关闭，请点「开启无障碍服务」重新打开，否则定时任务不会执行")
            }
        }

        // 每天兜底重新排一次闹钟（保存配置的前提下）
        if (prefs.timeCount > 0) {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
            if (prefs.alarmEnsureDay != today) {
                AlarmReceiver.scheduleAlarms(this)
                prefs.markAlarmEnsured(today)
                LogManager(this).log("闹钟兜底", "每日重新调度已执行")
            }
        }
    }

    override fun onStop() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(serviceStateReceiver) }
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
