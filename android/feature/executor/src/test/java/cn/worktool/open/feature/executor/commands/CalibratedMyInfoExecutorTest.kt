package cn.worktool.open.feature.executor.commands

import cn.worktool.open.core.accessibility.rules.RuleConfigParser
import cn.worktool.open.core.accessibility.tree.*
import cn.worktool.open.feature.executor.exec.ExecutorRegistry
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.intent.CommandIntent
import cn.worktool.open.feature.executor.ports.StructuredResultSink
import cn.worktool.open.feature.executor.runtime.*
import kotlinx.serialization.json.*
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** Sanitized copies of observed full-tree structure (2026-11-15 W6C2 live dumps); never live acceptance. */
class CalibratedMyInfoExecutorTest {
    private class Node(val attrs: MutableMap<String,String>, override var parent: UiNode? = null) : UiNode {
        val children = mutableListOf<Node>()
        override val packageName get() = attrs["package"]
        override val windowId = 1
        override val isVisibleToUser get() = attrs["visible-to-user"] == "true"
        override val isEnabled get() = attrs["enabled"] == "true"
        override val text get() = attrs["text"]
        override val contentDescription get() = attrs["content-desc"]
        override val viewIdResourceName get() = attrs["resource-id"]
        override val className get() = attrs["class"]
        override val isClickable get() = attrs["clickable"] == "true"
        override val isScrollable = false
        override val isEditable = false
        override val childCount get() = children.size
        override fun childAt(index: Int) = children.getOrNull(index)
        override val bounds: NodeRect get() = Regex("-?\\d+").findAll(attrs.getValue("bounds")).map { it.value.toInt() }.toList().let { NodeRect(it[0],it[1],it[2],it[3]) }
        override fun performAction(action: Int, textArgument: String?) = isClickable
        fun all(): List<Node> = listOf(this) + children.flatMap { it.all() }
        fun id(id: String) = all().filter { it.viewIdResourceName == "com.tencent.wework:id/$id" }
    }
    private fun page(name: String): Node {
        val input = javaClass.getResourceAsStream("/profile503/$name-synthetic.xml")!!
        val doc = input.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        fun read(el: Element, parent: Node?): Node {
            val attrs=(0 until el.attributes.length).associate { el.attributes.item(it).let { a -> a.nodeName to a.nodeValue } }.toMutableMap()
            val n=Node(attrs,parent)
            for(i in 0 until el.childNodes.length) (el.childNodes.item(i) as? Element)?.let { n.children += read(it,n) }
            return n
        }
        val roots=doc.documentElement.childNodes
        return (0 until roots.length).mapNotNull { roots.item(it) as? Element }.map { read(it,null) }.single { node -> listOf("ibi", "mfv", "n85", "j_9").any { node.id(it).isNotEmpty() } }
    }
    private inner class Driver : UiDriver {
        val pages=listOf("before-navigation","message-home","drawer","profile-detail","profile-fields").map(::page)
        var stage=0; var time=0L; var backs=0; var backRestores=false
        var replacement: Node?=null
        val actions=mutableListOf<Pair<String,Long>>()
        override fun currentRoot(): UiNode = replacement ?: pages[stage]
        override fun click(node: UiNode): Boolean {
            actions += (node.viewIdResourceName.orEmpty() to time)
            if(!node.isClickable)return false
            stage++;return true
        }
        override fun goBack(): Boolean { backs++;actions += "back" to time;if(backRestores)replacement=null;return backRestores }
        override fun inputText(node: UiNode,text:String)=error("no input")
        override fun scroll(node: UiNode,direction:ScrollDirection)=error("no scroll")
        override fun sleep(ms:Long){time+=ms}
        override fun nowMillis()=time
    }
    private val rules get()=WeworkScreenRules(RuleConfigParser.parse(File("../../app/src/main/assets/wework-profile/wecom-5_0_13-84802.json").readText()))
    private val output=mutableListOf<JsonObject>()
    private val gate=FakePauseGate()
    private fun registry()=ExecutorRegistry.of(CalibratedMyInfoExecutor(StructuredResultSink { _,body -> output += body },rules))
    private fun run(d:Driver)=CommandRunner(d,gate).execute(CommandIntent.GetMyInfo(),registry())
    @Test fun observedRouteReadsSevenLabelledRowsAndNeverUsesLandlineAsPhone() {
        val d=Driver()
        val fields=d.pages[4]
        fields.id("cxt").forEachIndexed { i,n -> n.attrs["text"]="Value-$i" }
        val result=run(d)
        assertEquals(result.errorReason,ExecutionStatus.SUCCEEDED,result.status)
        val got=output.single()
        assertEquals("Value-0",got["name"]?.jsonPrimitive?.content)
        assertEquals("Value-1",got["alias"]?.jsonPrimitive?.content)
        assertEquals("Value-2",got["gender"]?.jsonPrimitive?.content)
        assertEquals("Value-3",got["showName"]?.jsonPrimitive?.content)
        assertEquals("Value-4",got["workSign"]?.jsonPrimitive?.content)
        assertEquals("Value-5",got["corporation"]?.jsonPrimitive?.content)
        assertEquals("Value-8",got["job"]?.jsonPrimitive?.content)
        assertEquals("",got["phone"]?.jsonPrimitive?.content)
        assertEquals("Value-0 Value-5",got["sumInfo"]?.jsonPrimitive?.content)
        // 进入阶段零 Back;归位步(profile-return-home,2026-11-24)在结果发出后最多 RETURN_HOME_MAX_BACKS 次 Back
        //——假驱动的 Back 不翻页(仍停在个人信息页),故 4 次耗尽;点击动作仍恰 4 次。
        assertEquals(4,d.actions.count { it.first != "back" })
        assertTrue("归位步 Back 次数须在 0..RETURN_HOME_MAX_BACKS(本假驱动 Back 被拒即止)", d.backs in 0..CalibratedMyInfoExecutor.RETURN_HOME_MAX_BACKS)
        assertTrue(d.actions.zipWithNext().all { (a,b)->b.second-a.second>=800 })
        assertTrue(d.time-d.actions.last().second>=800)
        assertEquals("",d.actions.first().first) // Actual clickable parent has no resource ID.
    }
    @Test fun invalidFieldsNeverEmitPartialData() {
        for(mode in listOf("missing","duplicate-label","duplicate-value","blank","unreadable","wrong-title","loading","wrong-package","cross-row")) {
            output.clear();val d=Driver();val root=d.pages[4];val value=root.id("cxt").first();val label=root.id("cxu").first { it.text=="姓名" }
            when(mode) {
                "missing" -> (value.parent as Node).children.remove(value)
                "duplicate-label" -> (label.parent as Node).children += Node(label.attrs.toMutableMap(),label.parent)
                "duplicate-value" -> (value.parent as Node).children += Node(value.attrs.toMutableMap(),value.parent)
                "blank" -> value.attrs["text"]=" "
                "unreadable" -> value.attrs["visible-to-user"]="false"
                "wrong-title" -> root.id("o64").single().attrs["text"]="Other"
                "loading" -> value.attrs["class"]="android.widget.ProgressBar"
                "wrong-package" -> root.attrs["package"]="other.app"
                "cross-row" -> value.attrs["bounds"]="[821,604][988,742]"
            }
            assertEquals(mode,ExecutionStatus.FAILED,run(d).status);assertTrue(mode,output.isEmpty())
        }
    }
    @Test fun oneBackMaximumAndPacing() {
        val d=Driver();d.replacement=page("profile-fields");d.backRestores=true
        assertEquals(ExecutionStatus.SUCCEEDED,run(d).status);assertEquals(1 + CalibratedMyInfoExecutor.RETURN_HOME_MAX_BACKS,d.backs) // 1 次进入 + 归位 4 次
        assertTrue(d.actions.zipWithNext().all { (a,b)->b.second-a.second>=800 })
        output.clear();val no=Driver();no.replacement=page("profile-fields")
        assertEquals(ExecutionStatus.FAILED,run(no).status);assertEquals(1,no.backs);assertTrue(output.isEmpty())
    }
    @Test fun duplicateMenuAndRejectedClickableParentFailWithoutResult() {
        for(duplicate in listOf(true,false)) {
            output.clear();val d=Driver()
            if(duplicate){val menu=d.pages[1].id("o7p").single();(menu.parent as Node).children += Node(menu.attrs.toMutableMap(),menu.parent)}
            else {
                // W6C2: the clickable unit is the nearest clickable RelativeLayout ancestor (d2),
                // not the direct parent (live d1 is already non-clickable).
                var cur: Node = d.pages[0].id("ibi").single { it.text=="消息" }.parent as Node
                while (!(cur.attrs["class"]=="android.widget.RelativeLayout" && cur.attrs["clickable"]=="true")) cur = cur.parent as Node
                cur.attrs["clickable"]="false"
            }
            assertEquals(ExecutionStatus.FAILED,run(d).status);assertTrue(output.isEmpty())
        }
    }
    @Test fun dryRunAndPauseDoNotNavigate() {
        val d=Driver();CommandRunner(d,gate).dryRun(CommandIntent.GetMyInfo(),registry());gate.paused=true
        assertEquals(ExecutionStatus.PAUSED,run(d).status);assertTrue(d.actions.isEmpty());assertTrue(output.isEmpty())
    }
}
