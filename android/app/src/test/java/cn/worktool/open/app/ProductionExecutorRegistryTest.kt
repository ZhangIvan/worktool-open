package cn.worktool.open.app

import java.io.File
import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.exec.*
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.ports.*
import cn.worktool.open.feature.executor.query.QueryResultSink
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Pure JVM composition and synthetic UI, plus a source assertion. Never starts a session or device. */
class ProductionExecutorRegistryTest {
    @Test fun controllerProbeUsesActualProductionConsumerOrFails() {
        val lines = mutableListOf<String>()
        val f = ProfileRuleFixture()
        val b = bindings(mutableListOf())
        val plan = ProductionExecutorRegistry(f.loader(), controllerLog = { lines += it }).create(b)
            .executorFor(303)!!.buildPlan(CommandIntent.RobotControllerTest("sensitive-name"))
        assertEquals(cn.worktool.open.feature.executor.exec.StepOutcome.Success, plan.steps.single().action(ProfileDriver()))
        assertEquals(1, lines.size)
        assertFalse(lines.single().contains("sensitive-name"))
        // R12 三态码级断言：接收器缺=101002(缺陷);用户关日志=101020(可操作);其他写失败=STEP_ERROR。
        val missing = ProductionExecutorRegistry(f.loader()).create(b).executorFor(303)!!
            .buildPlan(CommandIntent.RobotControllerTest())
        val missingFailure = missing.steps.single().action(ProfileDriver())
                as cn.worktool.open.feature.executor.exec.StepOutcome.Failure
        assertEquals(ExecutorErrorCodes.COMMAND_UNSUPPORTED, missingFailure.errorCode)
        val disabled = ProductionExecutorRegistry(f.loader(),
            controllerLog = { throw cn.worktool.open.feature.executor.exec.ControllerLogDisabledException() }).create(b)
            .executorFor(303)!!.buildPlan(CommandIntent.RobotControllerTest())
        val disabledFailure = disabled.steps.single().action(ProfileDriver())
                as cn.worktool.open.feature.executor.exec.StepOutcome.Failure
        assertEquals(ExecutorErrorCodes.LOCAL_LOG_CHANNEL_DISABLED, disabledFailure.errorCode)
        val broken = ProductionExecutorRegistry(f.loader(), controllerLog = { error("storage broken") }).create(b)
            .executorFor(303)!!.buildPlan(CommandIntent.RobotControllerTest())
        val brokenFailure = broken.steps.single().action(ProfileDriver())
                as cn.worktool.open.feature.executor.exec.StepOutcome.Failure
        assertEquals(ExecutorErrorCodes.STEP_ERROR, brokenFailure.errorCode)
    }

    @Test fun labLoopUsesSameControllerLogAssembly() {
        // R12 回归：lab 配对回路必须与产品主回路共用 ControllerLogSink（装配分叉根因）。
        val source = File("src/labDebug/java/cn/worktool/open/app/lab/LabPairingActivity.kt").readText()
        assertTrue("Lab 回路必须经 ControllerLogSink 装配 controllerLog",
            source.contains("ControllerLogSink.of("))
        assertEquals("主 registry 与 queryRegistry 两处装配都必须显式传 controllerLog",
            2, Regex("controllerLog = controllerLog").findAll(source).count())
        val runtime = File("src/main/java/cn/worktool/open/app/SessionRuntime.kt").readText()
        assertTrue("产品主回路必须同样经 ControllerLogSink 装配",
            runtime.contains("controllerLog = ControllerLogSink.of({ logEnabled }, logsDir, clock))"))
    }

    @Test fun exactPackagedCalibrationSelectsDrawerPlanInProductionRegistry() {
        val build = ProductionProfileRules.WeComBuild("com.tencent.wework", "5.0.13", 84802L)
        val loader = ProductionProfileRules({ build }, { File("src/main/assets/$it").inputStream() })
        val output = mutableListOf<JsonObject>()
        val plan = ProductionExecutorRegistry(loader).create(bindings(output)).executorFor(503)!!
            .buildPlan(CommandIntent.GetMyInfo())
        assertEquals(listOf("profile-home-once", "profile-pace-back", "profile-message-tab",
            "profile-pace-message", "profile-menu", "profile-pace-menu", "profile-drawer-name",
            "profile-pace-drawer", "profile-card-name", "profile-pace-card", "profile-read-visible-fields", "profile-return-home"),
            plan.steps.map { it.id })
        assertTrue(output.isEmpty())
        assertTrue(plan.paramsSummary.contains("phone=unobserved"))
    }

    @Test fun productionSourceWiresBothRegistries() {
        val source = File("src/main/java/cn/worktool/open/app/SessionRuntime.kt").readText()
        assertTrue("Production assembly must create its version-aware factory",
            source.contains("val executorRegistries = ProductionExecutorRegistry.fromContext(appContext, controllerLog ="))
        assertTrue("Each query attempt must use the same factory with its own sinks",
            source.contains("executorRegistries.create(bindings.withQueryOutputs(querySink, structured))"))
        assertTrue("Base registry must not retain a default-profile bypass",
            source.contains("val registry = executorRegistries.create(bindings)"))
        assertFalse("SessionRuntime must have no direct defaultFullBatch assembly",
            source.contains("ExecutorRegistry.defaultFullBatch("))
    }

    @Test fun actualDefaultRegistryAllowsPlaceholderFixtureButProductionCatalogRefuses() {
        val oldOutput = mutableListOf<JsonObject>()
        val oldDriver = ProfileDriver(defaultIds = true)
        val old = execute(ExecutorRegistry.defaultFullBatch(bindings(oldOutput)), oldDriver)
        assertEquals(ExecutionStatus.SUCCEEDED, old.status)
        assertEquals(1, oldOutput.size)
        println("BASELINE actual defaultFullBatch + placeholder synthetic tree succeeds; not device evidence")

        val output = mutableListOf<JsonObject>()
        val production = ProductionExecutorRegistry(ProductionProfileRules({ ProfileRuleFixture.build },
            { error("Empty production catalog must not read an asset") })).create(bindings(output))
        val driver = ProfileDriver(defaultIds = true)
        val report = execute(production, driver)
        assertEquals(ExecutionStatus.FAILED, report.status)
        assertEquals(ExecutorErrorCodes.COMMAND_UNSUPPORTED, report.errorCode)
        assertEquals(ProductionProfileRules.UNAVAILABLE_REASON, report.errorReason)
        assertTrue(output.isEmpty()); assertEquals(0, driver.clicks); assertEquals(0, driver.backs)
        assertTrue("Existing query-window foreground observation still runs", driver.observations > 0)
    }

    @Test fun exactConfiguredRulesReachRealExecutorAndPreservePayload() {
        val f = ProfileRuleFixture()
        val output = mutableListOf<JsonObject>()
        val registry = ProductionExecutorRegistry(f.loader()).create(bindings(output))
        val driver = ProfileDriver(name = "Synthetic One", corp = "Synthetic Corp")
        assertEquals(ExecutionStatus.SUCCEEDED, execute(registry, driver).status)
        assertEquals(1, f.reads); assertEquals(1, driver.clicks)
        assertEquals(buildJsonObject {
            put("name", "Synthetic One"); put("corporation", "Synthetic Corp")
            put("alias", ""); put("gender", ""); put("job", ""); put("phone", "")
            put("showName", "Synthetic One"); put("sumInfo", "Synthetic One Synthetic Corp"); put("workSign", "")
        }, output.single())
    }

    @Test fun customProfileRulesDoNotFallBackToPlaceholderTree() {
        val output = mutableListOf<JsonObject>()
        val registry = ProductionExecutorRegistry(ProfileRuleFixture().loader()).create(bindings(output))
        assertEquals(ExecutionStatus.FAILED, execute(registry, ProfileDriver(defaultIds = true)).status)
        assertTrue(output.isEmpty())
    }

    @Test fun unavailablePlansNeverUseDriverAndHaveOneFixedRefusal() {
        for (configure in listOf<(ProfileRuleFixture) -> Unit>(
            { it.observed = null }, { it.observed = ProfileRuleFixture.build.copy(versionCode = 8) },
            { it.queryFailure = SecurityException("private detail") }, { it.json = "{" },
        )) {
            val f = ProfileRuleFixture().also(configure)
            val output = mutableListOf<JsonObject>()
            val plan = ProductionExecutorRegistry(f.loader()).create(bindings(output)).executorFor(503)!!
                .buildPlan(CommandIntent.GetMyInfo())
            assertEquals(listOf("profile-rules-unavailable"), plan.steps.map { it.id })
            val failure = plan.steps.single().action(unused<UiDriver>()) as StepOutcome.Failure
            assertEquals(ExecutorErrorCodes.COMMAND_UNSUPPORTED, failure.errorCode)
            assertEquals(ProductionProfileRules.UNAVAILABLE_REASON, failure.reason)
            assertTrue(output.isEmpty())
        }
    }

    @Test fun reusedBaseRegistryRechecksVersionAndNeverKeepsSuccessfulRules() {
        val f = ProfileRuleFixture()
        val output = mutableListOf<JsonObject>()
        val registry = ProductionExecutorRegistry(f.loader()).create(bindings(output))
        assertEquals(ExecutionStatus.SUCCEEDED, execute(registry, ProfileDriver()).status)
        f.observed = ProfileRuleFixture.build.copy(versionCode = 8)
        val next = ProfileDriver()
        assertEquals(ExecutionStatus.FAILED, execute(registry, next).status)
        assertEquals(2, f.reads); assertEquals(1, f.opens.size)
        assertEquals(1, output.size); assertEquals(0, next.clicks); assertEquals(0, next.backs)
        f.observed = ProfileRuleFixture.build
        assertEquals(ExecutionStatus.SUCCEEDED, execute(registry, ProfileDriver()).status)
        assertEquals(3, f.reads); assertEquals(2, output.size)
        f.queryFailure = IllegalStateException("private")
        assertEquals(ExecutionStatus.FAILED, execute(registry, ProfileDriver()).status)
        assertEquals(2, output.size)
    }

    @Test fun reboundAttemptsCaptureOnlyTheirOwnSinksAndRecheckVersion() {
        val f = ProfileRuleFixture()
        val factory = ProductionExecutorRegistry(f.loader())
        val baseOutput = mutableListOf<JsonObject>()
        val base = bindings(baseOutput)
        val first = mutableListOf<JsonObject>(); val second = mutableListOf<JsonObject>()
        fun rebound(output: MutableList<JsonObject>) = factory.create(base.withQueryOutputs(
            QueryResultSink { _, _ -> error("503 must use structured sink") },
            StructuredResultSink { type, body -> assertEquals(503, type); output.add(body) }))
        val firstRegistry = rebound(first); val secondRegistry = rebound(second)
        assertEquals(ExecutionStatus.SUCCEEDED, execute(firstRegistry, ProfileDriver(name = "Synthetic First")).status)
        assertEquals(ExecutionStatus.SUCCEEDED, execute(secondRegistry, ProfileDriver(name = "Synthetic Second")).status)
        f.observed = ProfileRuleFixture.build.copy(versionCode = 8)
        assertEquals(ExecutionStatus.FAILED, execute(rebound(second), ProfileDriver()).status)
        assertEquals("Synthetic First", first.single().getValue("name").jsonPrimitive.content)
        assertEquals("Synthetic Second", second.single().getValue("name").jsonPrimitive.content)
        assertTrue(baseOutput.isEmpty()); assertEquals(3, f.reads)
    }

    @Test fun otherCommandRegistrationsStayUnchanged() {
        val f = ProfileRuleFixture()
        val b = bindings(mutableListOf())
        val baseline = ExecutorRegistry.defaultFullBatch(b)
        val candidate = ProductionExecutorRegistry(f.loader()).create(b)
        assertEquals(baseline.supportedTypes, candidate.supportedTypes)
        for (type in baseline.supportedTypes - 503)
            assertEquals("Non-profile command $type must keep its executor", baseline.executorFor(type)!!::class,
                candidate.executorFor(type)!!::class)
        assertEquals(0, f.reads)
    }

    @Test fun emptyNameStillRefusesAndMissingOptionalCorpRemainsEmpty() {
        for (name in listOf<String?>(null, "", " \t ")) {
            val output = mutableListOf<JsonObject>()
            val registry = ProductionExecutorRegistry(ProfileRuleFixture().loader()).create(bindings(output))
            assertEquals(ExecutionStatus.FAILED, execute(registry, ProfileDriver(name = name)).status)
            assertTrue(output.isEmpty())
        }
        val output = mutableListOf<JsonObject>()
        val registry = ProductionExecutorRegistry(ProfileRuleFixture().loader()).create(bindings(output))
        assertEquals(ExecutionStatus.SUCCEEDED, execute(registry, ProfileDriver(corp = null, omitCorp = true)).status)
        assertEquals("", output.single().getValue("corporation").jsonPrimitive.content)
    }

    @Test fun pauseAndForegroundSafetyGatesKeepTheirExistingPrecedence() {
        val output = mutableListOf<JsonObject>()
        val registry = ProductionExecutorRegistry(ProductionProfileRules({ null }, { error("No asset") }))
            .create(bindings(output))
        val driver = ProfileDriver()
        val paused = object : PauseManager {
            override fun isPaused() = true
            override fun pauseSource() = "synthetic-user-takeover"
        }
        assertEquals(ExecutionStatus.PAUSED, CommandRunner(driver, paused).execute(CommandIntent.GetMyInfo(), registry).status)
        assertEquals(0, driver.observations)
        driver.foreground = false
        val report = execute(registry, driver)
        assertEquals(ExecutorErrorCodes.TARGET_APP_LAUNCH_FAILED, report.errorCode)
        assertEquals(0, driver.clicks); assertEquals(0, driver.backs); assertTrue(output.isEmpty())
    }

    private fun execute(registry: ExecutorRegistry, driver: ProfileDriver) =
        CommandRunner(driver, NeverPausedPauseManager()).execute(CommandIntent.GetMyInfo(), registry)

    private fun bindings(output: MutableList<JsonObject>) = ExecutorBindings(
        querySink = QueryResultSink { _, _ -> error("Unexpected raw result") }, files = unused(),
        structured = StructuredResultSink { type, body -> assertEquals(503, type); output.add(body) },
        batch = unused(), report = unused(), session = unused(), loop = unused(), console = unused(), queue = unused(),
        resources = unused(), logs = unused(), logUpload = unused(), remoteFiles = unused(), qrJoin = unused(),
        appConfig = unused(), corp = unused(), deviceConfig = unused())

    private inline fun <reified T> unused(): T = java.lang.reflect.Proxy.newProxyInstance(
        T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        error("Unexpected unused interface: ${method.name}")
    } as T

    /** Synthetic platform observations feed the real QueryWindowGuard. No Android or session APIs. */
    private class ProfileDriver(private val defaultIds: Boolean = false, name: String? = "Synthetic User",
        corp: String? = "Synthetic Corp", omitCorp: Boolean = false) : UiDriver, QueryWindowDriverFactory {
        var clicks = 0; var backs = 0; var observations = 0; var foreground = true
        private var now = 0L
        private val defaults = WeworkScreenRules()
        private fun node(id: String, value: String? = null): Node {
            if (!defaultIds) return Node("synthetic:" + when(id) {
                WeworkSelectorIds.CONTACTS_TAB -> "contacts"; WeworkSelectorIds.ME_TAB -> "me"
                WeworkSelectorIds.ME_NAME -> "name"; else -> "corp"
            }, value)
            val m = defaults.def(id).match
            return Node(m.resourceId, value ?: m.text, m.className, m.contentDesc)
        }
        // G5 校准 2026-11-12：Tab 定位以底栏容器 ibe 限定——合成主界面树按校准结构建模。
        private val me = node(WeworkSelectorIds.ME_TAB)
        private val bottomBar = Node(
            viewIdResourceName = "com.tencent.wework:id/ibe",
            className = "android.widget.LinearLayout",
            children = mutableListOf(node(WeworkSelectorIds.CONTACTS_TAB), me),
        )
        private val home = Node(children = mutableListOf(bottomBar))
        private val profile = Node(children = mutableListOf(node(WeworkSelectorIds.ME_NAME, name)))
        private var root = home
        init {
            me.action = { clicks++; root = profile; true }
            if (!omitCorp) profile.children.add(node(WeworkSelectorIds.ME_CORP, corp))
        }
        override fun openQueryWindowDriver() = QueryWindowGuard(this, {
            observations++
            if (foreground) QueryWindowObservation(root, if (root === home) 1 else 2) else null
        }, { goBack() })
        override fun currentRoot(): UiNode = root
        override fun click(node: UiNode) = node.performAction(NodeAction.CLICK)
        override fun goBack(): Boolean { backs++; return false }
        override fun inputText(node: UiNode, text: String): Boolean = error("No input expected")
        override fun scroll(node: UiNode, direction: ScrollDirection): Boolean = error("No scroll expected")
        override fun sleep(ms: Long) { now += ms }
        override fun nowMillis() = now
    }

    private class Node(override val viewIdResourceName: String? = null, override val text: String? = null,
        override val className: String? = "android.widget.TextView", override val contentDescription: String? = null,
        val children: MutableList<Node> = mutableListOf()) : UiNode {
        var action: (() -> Boolean)? = null
        override val packageName = "com.tencent.wework"
        override val windowId = 1
        override val isVisibleToUser = true
        override val isEnabled = true
        override val isClickable get() = action != null
        override val isScrollable = false
        override val isEditable = false
        override val childCount get() = children.size
        override val bounds = NodeRect(0, 0, 100, 50)
        override val parent: UiNode? = null
        override fun childAt(index: Int): UiNode? = children.getOrNull(index)
        override fun performAction(action: Int, textArgument: String?): Boolean =
            if (action == NodeAction.CLICK) this.action?.invoke() ?: false else false
    }
}
