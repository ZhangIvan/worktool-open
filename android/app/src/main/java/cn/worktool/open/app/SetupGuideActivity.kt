/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import cn.worktool.open.core.protocol.android.AndroidKeystoreCredentialStore

/**
 * 设置引导页（BP-7/SP-3，配对前置页）：三张检测卡，全绿才放行（「完成，去配对」）。
 *
 * - 卡 a 无障碍服务：按钮直达系统无障碍设置页（ACTION_ACCESSIBILITY_SETTINGS）+
 *   **5s 轮询** enabled_accessibility_services 检测我方服务 → 绿勾
 *   （判据 [AccessibilityServiceGate]，与 MainActivity 路由同源）；
 * - 卡 b 电池优化豁免：ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 直达授权对话框，
 *   PowerManager.isIgnoringBatteryOptimizations 检测；部分 ROM 裁剪该入口 → fail-soft
 *   提示手动路径；
 * - 卡 c MIUI 自启动：静态指引文案（安全中心 → 应用管理 → 自启动）。自启动授权
 *   无公开检测 API → MIUI 设备显示「我已完成设置」手动确认（如实标注用户自述）；
 *   非 MIUI 设备 NOT_APPLICABLE 自动绿（检测不到就只显示指引，docs/14 SP-3）。
 *
 * API 33+ POST_NOTIFICATIONS 运行时请求并入本页（前台服务常驻通知需要；每次进程
 * 生命周期只请求一次，拒绝后不重复骚扰——系统自身也会节流）。请求门为进程级共享
 * [NotificationPermissionGate]（CR Q4）：主界面路径（已开无障碍、不进本页）同样有
 * 一次性请求，两入口共享「本进程只弹一次」标记。
 *
 * 放行去向由 [AppLaunchRoute.destinationAfterGuide] 决定：已配对 → 主界面（不重复
 * 配对）；未配对 → 配对引导流。卡状态机 = [SetupGuideCards]（纯 JVM 可测）。
 */
class SetupGuideActivity : Activity() {

    private val cards = SetupGuideCards.initial().toMutableMap()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val preparation = BackgroundPreparation<AppSettings>(ActivityPreparationWorker) { mainHandler.post(it) }
    private val routePreparation = BackgroundPreparation<GuidePairingRoute.Snapshot>(ActivityPreparationWorker) { mainHandler.post(it) }
    private val routeGeneration = StartupLoadCoordinator()
    private var ready = false
    private var resumed = false
    private var routeBusy = false
    private var paired: Boolean? = null
    private var routeFailed = false
    private val miuiDevice = MiuiAutostartGuide.isMiuiDevice(Build.MANUFACTURER)

    private lateinit var a11yIcon: TextView
    private lateinit var a11yStatus: TextView
    private lateinit var a11yAction: Button
    private lateinit var batteryIcon: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var batteryAction: Button
    private lateinit var miuiIcon: TextView
    private lateinit var miuiStatus: TextView
    private lateinit var miuiAction: Button
    private lateinit var doneButton: Button

    // U7 不再询问（docs/16）：三卡各自记忆（AppSettings 持久化）；已 skip 的卡折叠
    private lateinit var settings: AppSettings
    private lateinit var a11ySkip: android.widget.CheckBox
    private lateinit var batterySkip: android.widget.CheckBox
    private lateinit var miuiSkip: android.widget.CheckBox
    private lateinit var skipNote: TextView

    /** 5s 轮询（onResume 起，onPause 停）。 */
    private val poll = object : Runnable {
        override fun run() {
            refreshDetections()
            mainHandler.postDelayed(this, POLL_MILLIS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prepareSettings()
    }

    private fun prepareSettings() {
        val panel = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(32,32,32,32) }
        val message = TextView(this).apply { text = "正在加载本机权限引导设置…" }
        val retry = Button(this).apply { text = "重试加载"; visibility = View.GONE }
        panel.addView(message); panel.addView(retry); setContentView(panel)
        retry.setOnClickListener { prepareSettings() }
        val app = applicationContext
        preparation.start({ AppSettings(app).also { it.prepareForUi() } }) { result ->
            if (isFinishing || isDestroyed) return@start
            val loaded = result.getOrNull()
            if (loaded == null) {
                message.text = "无法读取本机设置，账号与配对未更改。请重试。"
                retry.visibility = View.VISIBLE
            } else {
                settings = loaded
                bindGuide()
                ready = true
                if (resumed) resumeGuide()
            }
        }
    }

    private fun bindGuide() {
        setContentView(R.layout.activity_setup_guide)
        a11yIcon = findViewById(R.id.guide_a11y_icon)
        a11yStatus = findViewById(R.id.guide_a11y_status)
        a11yAction = findViewById(R.id.guide_a11y_action)
        batteryIcon = findViewById(R.id.guide_battery_icon)
        batteryStatus = findViewById(R.id.guide_battery_status)
        batteryAction = findViewById(R.id.guide_battery_action)
        miuiIcon = findViewById(R.id.guide_miui_icon)
        miuiStatus = findViewById(R.id.guide_miui_status)
        miuiAction = findViewById(R.id.guide_miui_action)
        doneButton = findViewById(R.id.guide_done)
        a11ySkip = findViewById(R.id.guide_a11y_skip)
        batterySkip = findViewById(R.id.guide_battery_skip)
        miuiSkip = findViewById(R.id.guide_miui_skip)
        skipNote = TextView(this).apply {
            text = getText(R.string.guide_skip_note)
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            visibility = View.GONE
        }
        // skip 说明行插到完成按钮前（运行时添加，避免再动布局结构）
        (doneButton.parent as android.view.ViewGroup).addView(
            skipNote,
            (doneButton.parent as android.view.ViewGroup).indexOfChild(doneButton),
        )

        a11ySkip.isChecked = settings.guideSkipAccessibility
        batterySkip.isChecked = settings.guideSkipBattery
        miuiSkip.isChecked = settings.guideSkipMiui
        a11ySkip.setOnCheckedChangeListener { _, checked -> settings.guideSkipAccessibility = checked; render() }
        batterySkip.setOnCheckedChangeListener { _, checked -> settings.guideSkipBattery = checked; render() }
        miuiSkip.setOnCheckedChangeListener { _, checked -> settings.guideSkipMiui = checked; render() }

        a11yAction.setOnClickListener { openAccessibilitySettings() }
        batteryAction.setOnClickListener { requestIgnoreBatteryOptimizations() }
        miuiAction.setOnClickListener {
            // 用户手动确认（系统不可检测；如实标注「用户自述」，不冒充系统检测）
            cards[SetupGuideCards.CardKey.MIUI_AUTOSTART] = SetupGuideCards.confirmManually(
                cards.getValue(SetupGuideCards.CardKey.MIUI_AUTOSTART),
            )
            render()
        }
        doneButton.setOnClickListener { finishGuide() }

        refreshDetections()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (ready) resumeGuide()
    }

    private fun resumeGuide() {
        requestPostNotificationsOnce()
        refreshDetections()
        mainHandler.removeCallbacks(poll)
        mainHandler.post(poll)
        checkPairingRoute(false)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        routeGeneration.invalidate()
        mainHandler.removeCallbacks(poll)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // W2G-5：通知权限拒绝 → 一次性恢复提示（本页为过渡页，深链按钮在主界面设置 tab）。
        if (requestCode == NotificationPermissionGate.REQUEST_CODE) {
            NotificationPermissionGate.onPermissionResult(this, grantResults)
        }
    }

    override fun onDestroy() {
        preparation.close(); routePreparation.close(); detectionPreparation.close()
        super.onDestroy()
    }

    // ---- 检测刷新（5s 轮询 + 关键时机；W2G-2 系统查询后台化）----

    /**
     * W2G-2 检测快照：系统 binder 读（Settings.Secure enabled 项 + PowerManager
     * 电池豁免查询）在 worker 上产出，主线程轮询只消费快照重渲染——5s 轮询驱动的
     * 引导页 UI 不再做跨进程 binder 读（U1 消除；范式同 checkPairingRoute 的
     * routePreparation：在途去重 + 结果 post 回主线程再应用）。
     */
    private data class GuideDetections(val a11yAuthorized: Boolean, val batteryExempt: Boolean)

    private var detections: GuideDetections = GuideDetections(a11yAuthorized = false, batteryExempt = false)
    private val detectionPreparation =
        BackgroundPreparation<GuideDetections>(ActivityPreparationWorker) { mainHandler.post(it) }

    private fun refreshDetections() {
        // 系统查询派发到 worker（BackgroundPreparation 在途去重：busy 时本轮跳过派发，
        // 仍以现有快照立即重渲染；结果 post 回主线程后更新快照再渲染一次）。
        detectionPreparation.start({
            val app = applicationContext
            GuideDetections(
                a11yAuthorized = AccessibilityServiceGate.isAuthorized(app),
                batteryExempt = app.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(app.packageName) == true,
            )
        }) { result ->
            if (isFinishing || isDestroyed) return@start
            result.getOrNull()?.let {
                detections = it
                renderDetections()
            }
        }
        renderDetections()
    }

    /** 快照→三卡状态映射（纯内存，主线程安全；MIUI 手动确认位保留）。 */
    private fun renderDetections() {
        // 卡 a：enabled_accessibility_services 含我方服务
        cards[SetupGuideCards.CardKey.ACCESSIBILITY] = SetupGuideCards.Card(
            SetupGuideCards.CardKey.ACCESSIBILITY,
            if (detections.a11yAuthorized) {
                SetupGuideCards.Detection.GREEN
            } else {
                SetupGuideCards.Detection.PENDING
            },
        )
        // 卡 b：电池优化白名单
        cards[SetupGuideCards.CardKey.BATTERY_OPTIMIZATION] = SetupGuideCards.Card(
            SetupGuideCards.CardKey.BATTERY_OPTIMIZATION,
            if (detections.batteryExempt) SetupGuideCards.Detection.GREEN else SetupGuideCards.Detection.PENDING,
        )
        // 卡 c：自启动授权不可检测——MIUI = PENDING（待手动确认）；非 MIUI = 不适用自动绿。
        // 保留既有 manualConfirmed（检测刷新不清掉用户确认）。
        val previous = cards.getValue(SetupGuideCards.CardKey.MIUI_AUTOSTART)
        cards[SetupGuideCards.CardKey.MIUI_AUTOSTART] = SetupGuideCards.Card(
            SetupGuideCards.CardKey.MIUI_AUTOSTART,
            if (miuiDevice) SetupGuideCards.Detection.PENDING else SetupGuideCards.Detection.NOT_APPLICABLE,
            manualConfirmed = previous.manualConfirmed,
        )
        render()
    }

    // ---- 渲染 ----

    private fun render() {
        // U7：已 skip 的卡折叠（用户明确「不再询问」= 本页不再展示该卡打扰）；
        // 取消勾选即恢复显示（可逆；勾选态经 listener 已写 AppSettings 持久化键）。
        findViewById<View>(R.id.guide_a11y_card).visibility = if (a11ySkip.isChecked) View.GONE else View.VISIBLE
        findViewById<View>(R.id.guide_battery_card).visibility = if (batterySkip.isChecked) View.GONE else View.VISIBLE
        findViewById<View>(R.id.guide_miui_card).visibility = if (miuiSkip.isChecked) View.GONE else View.VISIBLE
        skipNote.visibility =
            if (a11ySkip.isChecked || batterySkip.isChecked || miuiSkip.isChecked) View.VISIBLE else View.GONE

        val a11yCard = cards.getValue(SetupGuideCards.CardKey.ACCESSIBILITY)
        val a11yGreen = SetupGuideCards.isGreen(a11yCard)
        a11yIcon.text = if (a11yGreen) "✅" else "⚠️"
        a11yStatus.text = getString(if (a11yGreen) R.string.guide_card_a11y_on else R.string.guide_card_a11y_off)
        a11yStatus.setTextColor(getColor(if (a11yGreen) R.color.status_online else R.color.status_offline))
        a11yAction.visibility = if (a11yGreen) View.GONE else View.VISIBLE

        val batteryCard = cards.getValue(SetupGuideCards.CardKey.BATTERY_OPTIMIZATION)
        val batteryGreen = SetupGuideCards.isGreen(batteryCard)
        batteryIcon.text = if (batteryGreen) "✅" else "⚠️"
        batteryStatus.text =
            getString(if (batteryGreen) R.string.guide_card_battery_on else R.string.guide_card_battery_desc)
        batteryStatus.setTextColor(getColor(if (batteryGreen) R.color.status_online else R.color.status_offline))
        batteryAction.visibility = if (batteryGreen) View.GONE else View.VISIBLE

        val miuiCard = cards.getValue(SetupGuideCards.CardKey.MIUI_AUTOSTART)
        val miuiGreen = SetupGuideCards.isGreen(miuiCard)
        miuiIcon.text = if (miuiGreen) "✅" else "ℹ️"
        miuiStatus.text = getString(
            when {
                miuiCard.detection == SetupGuideCards.Detection.NOT_APPLICABLE -> R.string.guide_card_miui_na
                miuiCard.manualConfirmed -> R.string.guide_card_miui_confirmed
                else -> R.string.guide_card_miui_desc
            },
        )
        miuiStatus.setTextColor(
            getColor(
                when {
                    miuiCard.detection == SetupGuideCards.Detection.NOT_APPLICABLE -> R.color.status_online
                    miuiCard.manualConfirmed -> R.color.status_online
                    else -> R.color.text_secondary
                },
            ),
        )
        miuiAction.visibility =
            if (!miuiDevice || miuiCard.manualConfirmed) View.GONE else View.VISIBLE

        // 放行：三卡全绿，**或**无障碍卡已「不再询问」（U7：skip = 用户明确放弃
        // 引导，启动路由也不再强制回本页——若仍锁死完成按钮会成死路）。
        // 电池/MIUI 卡 skip 不放行（两者本就不强制路由，只是折叠卡面）。
        doneButton.isEnabled = !routeBusy && SetupGuideCards.canFinish(cards.values, a11ySkip.isChecked)
        doneButton.text = when {
            routeBusy -> "正在核对原配对…"
            routeFailed -> "配对状态读取失败，点击重试"
            paired == true -> getString(R.string.guide_done_to_main)
            paired == false -> getString(R.string.guide_done)
            else -> "核对配对后继续"
        }
    }

    // ---- 各卡动作 ----

    private fun openAccessibilitySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }.onFailure {
            Toast.makeText(this, "无法打开系统页面，请在系统设置中手动找到无障碍服务；当前权限未改变", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("BatteryLife") // 系统文档要求显式标注：白名单意图须用户知情授权
    private fun requestIgnoreBatteryOptimizations() {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        // 部分 ROM 裁剪该入口 → fail-soft（不 crash，引导手动路径）
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, R.string.guide_card_battery_failed, Toast.LENGTH_LONG).show()
        }
    }

    // ---- API 33+ 通知运行时权限（并入引导页；进程级共享门，见 [NotificationPermissionGate]）----

    private fun requestPostNotificationsOnce() {
        NotificationPermissionGate.requestOnce(this)
    }

    // ---- 放行 ----

    private fun finishGuide() {
        if (!SetupGuideCards.canFinish(cards.values, a11ySkip.isChecked)) return
        checkPairingRoute(true)
    }

    private fun checkPairingRoute(navigate: Boolean) {
        if (!resumed || routeBusy) return
        val ticket = routeGeneration.beginLoad(settings.serverAddress) ?: return
        routeBusy = true; render()
        val app = applicationContext
        val accepted = routePreparation.start({
            GuidePairingRoute.read({ settings.serverAddress }, {
                val snapshot = CredentialCommitAuthority.snapshot(AndroidKeystoreCredentialStore(app))
                (snapshot.first != null) to snapshot.second
            }, CredentialCommitAuthority::revision)
        }) { result ->
            routeBusy = false
            if (isFinishing || isDestroyed || !resumed) return@start
            if (!routeGeneration.markApplied(ticket, settings.serverAddress)) { render(); return@start }
            val snapshot = result.getOrNull()
            if (snapshot == null || !snapshot.current(settings.serverAddress, CredentialCommitAuthority.revision())) {
                paired = null; routeFailed = true; render(); return@start
            }
            paired = snapshot.paired; routeFailed = false; render()
            if (navigate && SetupGuideCards.canFinish(cards.values, a11ySkip.isChecked)) navigateAfterGuide(snapshot.paired)
        }
        if (!accepted) { routeBusy = false; routeGeneration.invalidate(); routeFailed = true; render() }
    }

    private fun navigateAfterGuide(paired: Boolean) {
        val destination = AppLaunchRoute.destinationAfterGuide(paired)
        val target = if (destination == AppLaunchRoute.Route.MAIN) {
            MainActivity::class.java
        } else {
            PairingActivity::class.java
        }
        startActivity(
            Intent(this, target).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            },
        )
        finish()
    }

    private companion object {
        const val POLL_MILLIS = 5_000L
    }
}
