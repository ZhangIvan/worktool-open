package cn.worktool.open.app

import cn.worktool.open.core.accessibility.tree.UiNode
import cn.worktool.open.core.protocol.ItemMessageBean
import cn.worktool.open.core.protocol.SubMessageBean

/** Static source subset only. Not an approved profile for any installed WeCom version.
 * j2.w A/F fallback SHA256 bfe637615089b42d8e3504db577938f6d6c90336e534cff3b2f7e28fd22f023b;
 * r3.e0.z fallback SHA256 b2fa936809a41cae3655ca980190f37565a776c22e18d7eed3af8249ef2d73ba.
 * No navigation, waits, notification interpretation, media guesses or stable-message dedup.
 */
internal object OriginalApkTextTreeProfile {
    const val algorithm = "original-apk-received-text-subset-v1"
    val sourceHashes: Map<String, String> = mapOf(
        "j2.w.A_F" to "bfe637615089b42d8e3504db577938f6d6c90336e534cff3b2f7e28fd22f023b",
        "r3.e0.z" to "b2fa936809a41cae3655ca980190f37565a776c22e18d7eed3af8249ef2d73ba",
    )

    fun supportsList(className: String?): Boolean =
        className == "android.widget.ListView" || className == "androidx.recyclerview.widget.RecyclerView"

    /** Source-subset test entry. Runtime consumes the rows chosen by MessageRoomReader. */
    fun parse(root: UiNode, spec: RoomPageStructure = RoomPageStructure.SYNTHETIC_UNCALIBRATED): List<SubMessageBean> {
        val nodes=descendants(root,spec)
        check(nodes.none { it.className == spec.loadingClass }) { "Loading tree" }
        val lists=nodes.filter { supportsList(it.className) }
        val list=lists.singleOrNull() ?: error("Ambiguous message list")
        return parseVerifiedRows(children(list), spec)
    }

    /**
     * 解析语义（收件方向 / 气泡外层 / 正文唯一文本 / 发送者结构 / 可选行头）不变，但结构常数
     * 自 2026-11-26 起取自校准描述 [spec]，不再是写死的字面量：企微 5.0.13 的真机净化夹具证明
     * 入向行气泡外层的**首子节点是发送者头部（android.view.ViewGroup）而非头像**，正文容器是
     * 气泡外层的**直接子节点**（深度 1）——旧字面量解析不了任何一条真实入向行。
     * 运行时由 [MessageCollectionProfiles] 传入已激活档案的 RoomPageStructure；缺省仍是合成草稿。
     */
    fun parseVerifiedRows(
        rows: List<UiNode>,
        spec: RoomPageStructure = RoomPageStructure.SYNTHETIC_UNCALIBRATED,
    ): List<SubMessageBean> {
        check(rows.size in 1..100) { "Unsupported row count" }
        return rows.asReversed().map { parseRow(it, spec) }
    }
    /**
     * 单行解析探针：与 [parseRow] 完全同一套规则，任何不满足都返回 null（不抛）。
     * [cn.worktool.open.app.MessageRoomReader.readRoom] 用它决定哪些行可采——过滤与解析必须是同一判定，
     * 否则「读取器认为可采、解析器却抛异常」的行会让整页在异常路径上丢失（2026-11-27 独立审计发现）。
     */
    fun tryParseRow(row: UiNode, spec: RoomPageStructure = RoomPageStructure.SYNTHETIC_UNCALIBRATED): SubMessageBean? =
        runCatching { parseRow(row, spec) }.getOrNull()

    private fun parseRow(row:UiNode,spec: RoomPageStructure):SubMessageBean {
        val children=children(row)
        val outer=children.filter { it.className==spec.bubbleContainerClass }.singleOrNull() ?: error("Unsupported message direction")
        check(outer.childCount>=2 && outer.childAt(0)?.className==spec.inboundMarkerClass) { "Only received rows supported" }
        val body=atDepth(outer,spec.bodyDepth).filter { it.className==spec.bodyContainerClass }.singleOrNull() ?: error("Ambiguous text body")
        val contents=descendants(body,spec)
        check(contents.none { it.className==spec.loadingClass || it.className==spec.mediaClass }) { "Loading or nontext body" }
        val text=contents.filter { it.className==spec.displayTitleClass }.singleOrNull()?.text ?: error("Nontext body")
        check(text.isNotBlank() && text !in spec.placeholderTexts && text.length<=8192) { "Empty/loading/oversized text" }
        val senderGroup=descendants(row,spec).firstOrNull { it.className==spec.senderStructureClass } ?: error("Missing sender structure")
        val names=descendants(senderGroup,spec).filter { it.className==spec.displayTitleClass }.mapNotNull { it.text?.takeIf(String::isNotBlank) }
        check(names.isNotEmpty() && names.size<=16) { "Missing sender text" }
        val headers=children.filter { it.className=="android.widget.LinearLayout" }
        check(headers.size<=1) { "Ambiguous row header" }
        val items=mutableListOf<ItemMessageBean>()
        headers.singleOrNull()?.let { head -> descendants(head,spec).filter { it.className==spec.displayTitleClass }
            .mapNotNull { it.text?.takeIf(String::isNotBlank) }.forEach { items += ItemMessageBean(feature=0,text=it) } }
        items += ItemMessageBean(feature=2,text=text)
        return SubMessageBean(sender=0,textType=1,itemMessageList=items,nameList=names)
    }
    private fun children(node:UiNode)= (0 until node.childCount).map { node.childAt(it) ?: error("Unreadable node") }
    private fun atDepth(node:UiNode,depth:Int):List<UiNode> = if(depth==0)listOf(node) else children(node).flatMap { atDepth(it,depth-1) }
    private fun descendants(root:UiNode,spec: RoomPageStructure = RoomPageStructure.SYNTHETIC_UNCALIBRATED):List<UiNode> {
        val result=mutableListOf<UiNode>()
        fun walk(node:UiNode,depth:Int) {
            check(depth<=spec.maxDepth && result.size<spec.maxNodes && node.childCount<=spec.maxChildren) { "Tree budget exceeded" }
            result+=node;children(node).forEach { walk(it,depth+1) }
        }
        walk(root,0);return result
    }
}
