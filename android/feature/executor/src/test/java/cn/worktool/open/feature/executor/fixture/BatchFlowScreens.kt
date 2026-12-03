/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.fixture

import cn.worktool.open.feature.executor.fake.EDIT_TEXT
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode

/**
 * 对等计划批（docs/10 §B B2~B4）FakeNode 界面夹具：
 * 富气泡聊天页 / 长按菜单 / 转发面板 / 多选面板 / 「+」面板 / 微盘 / 文件选择器 /
 * 推荐条表单 / 待办表单 / 群看板 / 扫码流 / 群活码 / 通讯录操作面 /
 * 工作台·打卡·日历 / 抽屉企业列表 / 我-设置-存储空间。
 * 树形与 WeworkScreenRules 内置占位选择器一一对应（同 WeworkScreens.kt 口径）。
 */

/** 富气泡聊天页：按**企微 5.0.13(84802) 真实骨架**建行（[Wecom5ChatSkeleton]；旧夹具的
 *  「发送人 TextView + 正文 TextView 同父兄弟」骨架与真机不符——昵称在发送者头部 ViewGroup 内，
 *  与正文容器是叔侄关系，2026-11-29 更正）。bubbles 的 (sender, content) 建为机器人入向行
 *  （发送者头部 j78 > 昵称，正文容器为兄弟）；正文节点 = ith（CHAT_MESSAGE_TEXT）。
 *  W7 审计 F1 标注：实机 ith 为 clickable=false/long-clickable=true；fakeNode 基建
 *  LONG_CLICK 同判 isClickable（UiNode 接缝无 isLongClickable），故可长按节点在夹具
 *  里以 clickable 表达——生产路径经手势回退不依赖该属性（见 FakeExecutorNode 注释）。 */
class RichChatFixture(
    title: String,
    bubbles: List<Pair<String, String>> = emptyList(),
    withInput: Boolean = true,
) {
    val titleNode: FakeExecutorNode = fakeNode(
        text = title,
        resId = "com.tencent.wework:id/o6j",
        cls = TEXT_VIEW,
        clickable = true,
    )

    private val rows: List<Wecom5ChatSkeleton.Row> = bubbles.map { (sender, content) ->
        Wecom5ChatSkeleton.robotRow(nickname = sender, body = content)
    }

    /** 气泡正文节点（长按/定位锚点；定位主径=findByText，回退=CHAT_MESSAGE_TEXT 选择器 ith——W7C3b 2026-11-15）。 */
    val bubbleNodes: List<FakeExecutorNode> = rows.map { it.textNode }

    /** 消息列表（真机：ListView j62 > 行 RelativeLayout cyi > 气泡外层 ixq）。 */
    val messageList: FakeExecutorNode = Wecom5ChatSkeleton.listView().apply {
        rows.forEach { add(it.node) }
    }

    val inputNode: FakeExecutorNode? =
        if (withInput) {
            fakeNode(resId = "com.tencent.wework:id/iu5", cls = EDIT_TEXT, editable = true, clickable = true)
        } else {
            null
        }

    val sendNode: FakeExecutorNode = fakeNode(
        // 2026-11-15 W7C3b live 校准：发送钮=iu1 Button text='发送'（输入非空显形）；
        // 旧校准 ith 实为消息文本节点（语义迁移至 CHAT_MESSAGE_TEXT/气泡正文）。
        text = "发送",
        resId = "com.tencent.wework:id/iu1",
        cls = "android.widget.Button",
        clickable = true,
    )

    val screen: FakeScreen = FakeScreen(
        name = "rich-chat-$title",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(cls = VIEW_GROUP) { add(titleNode) })
            add(messageList)
            inputNode?.let {
                add(fakeNode(cls = VIEW_GROUP) { add(it); add(sendNode) })
            }
        },
    )

    /** 当前列表内全部消息文本（先序；断言用）。 */
    fun bubbleContents(): List<String?> = messageTexts(messageList)

    private fun messageTexts(node: FakeExecutorNode): List<String?> = buildList {
        node.textValue?.let { add(it) }
        node.children.forEach { addAll(messageTexts(it)) }
    }

    /** 发送生效：输入框文本落为一条**出向行**（本机消息无昵称，真实骨架）并清空输入框（send 点击效果闭包调用）。 */
    fun commitInputAsMessage() {
        val text = inputNode?.textValue
        if (!text.isNullOrBlank()) {
            messageList.add(Wecom5ChatSkeleton.outgoingRow(body = text).node)
            inputNode?.textValue = null
        }
    }
}

/** 长按消息菜单（items 提供哪些菜单项；缺项=菜单不支持该操作）。 */
class MessageMenuFixture(items: Set<String> = setOf("回复", "转发", "撤回", "多选", "逐条转发", "合并转发")) {
    val itemNodes: Map<String, FakeExecutorNode> = items.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val screen: FakeScreen = FakeScreen(
        name = "message-menu",
        root = fakeNode(cls = VIEW_GROUP) { itemNodes.values.forEach { add(it) } },
    )
}

/** 转发接收人面板：搜索框 + 接收人条目 + 确认按钮。 */
class ForwardPickerFixture(
    receivers: List<String>,
    withConfirm: Boolean = true,
) {
    val receiverNodes: Map<String, FakeExecutorNode> = receivers.associateWith {
        fakeNode(text = it, resId = "com.tencent.wework:id/relay_picker_item_name", cls = TEXT_VIEW, clickable = true)
    }

    val searchInput: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/relay_picker_input",
        cls = EDIT_TEXT,
        editable = true,
    )

    val confirmNode: FakeExecutorNode? =
        if (withConfirm) fakeNode(resId = "com.tencent.wework:id/relay_picker_confirm", cls = TEXT_VIEW, clickable = true) else null

    val screen: FakeScreen = FakeScreen(
        name = "forward-picker",
        root = fakeNode(cls = VIEW_GROUP) {
            add(searchInput)
            receiverNodes.values.forEach { add(it) }
            confirmNode?.let { add(it) }
        },
    )
}

/** 多选面板：消息勾选条目 + 模式按钮（逐条/合并转发）+ 确认。 */
class MultiSelectFixture(
    messages: List<String>,
    modes: Set<String> = setOf("逐条转发", "合并转发"),
) {
    val messageNodes: Map<String, FakeExecutorNode> = messages.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val modeNodes: Map<String, FakeExecutorNode> = modes.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val confirmNode: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/relay_picker_confirm",
        cls = TEXT_VIEW,
        clickable = true,
    )

    val screen: FakeScreen = FakeScreen(
        name = "multi-select",
        root = fakeNode(cls = VIEW_GROUP) {
            messageNodes.values.forEach { add(it) }
            modeNodes.values.forEach { add(it) }
            add(confirmNode)
        },
    )
}

/** 聊天「+」面板（微盘/文件/待办入口；缺项=界面不支持）。 */
class PlusPanelFixture(entries: Set<String> = setOf("微盘", "文件", "待办")) {
    val entryNodes: Map<String, FakeExecutorNode> = entries.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val screen: FakeScreen = FakeScreen(
        name = "plus-panel",
        root = fakeNode(cls = VIEW_GROUP) { entryNodes.values.forEach { add(it) } },
    )
}

/** 微盘页：搜索框 + 文件/图片条目 + 发送按钮。 */
class MicroDiskFixture(items: List<String>, withSend: Boolean = true) {
    val searchInput: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/micro_disk_search_input",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    val itemNodes: Map<String, FakeExecutorNode> = items.associateWith {
        fakeNode(text = it, resId = "com.tencent.wework:id/micro_disk_item_name", cls = TEXT_VIEW, clickable = true)
    }

    val sendNode: FakeExecutorNode? =
        if (withSend) fakeNode(text = "发送", cls = TEXT_VIEW, clickable = true) else null

    val screen: FakeScreen = FakeScreen(
        name = "micro-disk",
        root = fakeNode(cls = VIEW_GROUP) {
            add(searchInput)
            itemNodes.values.forEach { add(it) }
            sendNode?.let { add(it) }
        },
    )
}

/** 文件选择器（218 落盘文件可见）。 */
class FilePickerFixture(files: List<String>) {
    val fileNodes: Map<String, FakeExecutorNode> = files.associateWith {
        fakeNode(text = it, resId = "com.tencent.wework:id/file_picker_item_name", cls = TEXT_VIEW, clickable = true)
    }

    val screen: FakeScreen = FakeScreen(
        name = "file-picker",
        root = fakeNode(cls = VIEW_GROUP) { fileNodes.values.forEach { add(it) } },
    )
}

/** 推荐条表单（235）：收款金额输入+发起收款 / 商品条目+发送。 */
class RecommendFormFixture(
    withAmountInput: Boolean = true,
    products: List<String> = emptyList(),
) {
    val amountInput: FakeExecutorNode? =
        if (withAmountInput) {
            fakeNode(resId = "com.tencent.wework:id/recommend_amount_input", cls = EDIT_TEXT, editable = true, clickable = true)
        } else {
            null
        }

    val collectConfirm: FakeExecutorNode? =
        if (withAmountInput) fakeNode(text = "发起收款", cls = TEXT_VIEW, clickable = true) else null

    val productNodes: Map<String, FakeExecutorNode> = products.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val sendNode: FakeExecutorNode = fakeNode(text = "发送", cls = TEXT_VIEW, clickable = true)

    val screen: FakeScreen = FakeScreen(
        name = "recommend-form",
        root = fakeNode(cls = VIEW_GROUP) {
            amountInput?.let { add(it) }
            collectConfirm?.let { add(it) }
            productNodes.values.forEach { add(it) }
            add(sendNode)
        },
    )
}

/** 待办表单（221）：内容输入 + 添加按钮。 */
class TodoFormFixture(withSubmit: Boolean = true) {
    val contentInput: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/todo_content_input",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    val submitNode: FakeExecutorNode? =
        if (withSubmit) fakeNode(text = "添加", cls = TEXT_VIEW, clickable = true) else null

    val screen: FakeScreen = FakeScreen(
        name = "todo-form",
        root = fakeNode(cls = VIEW_GROUP) {
            add(contentInput)
            submitNode?.let { add(it) }
        },
    )
}

/** 群看板添加网页页（240）：URL 输入 + 确定。 */
class BoardWebpageFixture(withSubmit: Boolean = true) {
    val urlInput: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/board_url_input",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    val submitNode: FakeExecutorNode? =
        if (withSubmit) fakeNode(text = "确定", cls = TEXT_VIEW, clickable = true) else null

    val screen: FakeScreen = FakeScreen(
        name = "board-webpage",
        root = fakeNode(cls = VIEW_GROUP) {
            add(urlInput)
            submitNode?.let { add(it) }
        },
    )
}

/** 扫码结果页（233/243）：加入群聊按钮。 */
class ScanResultFixture(withJoin: Boolean = true, joinClickable: Boolean = true) {
    val joinNode: FakeExecutorNode? =
        if (withJoin) fakeNode(text = "加入群聊", cls = TEXT_VIEW, clickable = joinClickable) else null

    val screen: FakeScreen = FakeScreen(
        name = "scan-result",
        root = fakeNode(cls = VIEW_GROUP) { joinNode?.let { add(it) } },
    )
}

/** 群活码生成页（239）：新群名输入 + 生成确认 + 保存到相册。 */
class LiveQrFixture(
    withSave: Boolean = true,
    saveClickable: Boolean = true,
) {
    val nameInput: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/live_qr_name_input",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    val confirmNode: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/live_qr_confirm",
        cls = TEXT_VIEW,
        clickable = true,
    )

    val saveNode: FakeExecutorNode? =
        if (withSave) fakeNode(text = "保存到相册", cls = TEXT_VIEW, clickable = saveClickable) else null

    /** 群二维码内容节点（保存后出现）。 */
    val qrContentNode: FakeExecutorNode = fakeNode(
        text = "https://work.weixin.qq.cn/liveqr/xyz",
        resId = "com.tencent.wework:id/group_qrcode_content",
        cls = TEXT_VIEW,
    )

    val screen: FakeScreen = FakeScreen(
        name = "live-qr",
        root = fakeNode(cls = VIEW_GROUP) {
            add(nameInput)
            add(confirmNode)
            saveNode?.let { add(it) }
        },
    )
}

/** 通讯录操作面：添加朋友页（搜索框+结果+发送）。 */
/**
 * 213 真机链（2026-12-03，RIG78/5.0.13）：通讯录「添加客户」→ FriendAddTabActivity「搜索手机号添加」
 * → WechatFriendAddSearchActivity（SearchView m0f；结果行 RelativeLayout lqs 内 TextView
 * 「网络查找手机/邮箱：<号码>」）→ ContactDetailBaseContentActivity（外部微信用户：底部 bs7「添加为联系人」；
 * 本企业同事/已是联系人：只有「发消息」）。点「添加为联系人」被风控拦下时是弹窗 dnb「当前功能暂时被限制…」+「我知道了」/「查看详情」。
 */
class AddFriendPageFixture(
    results: List<String> = emptyList(),
) {
    val searchInput: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/m0f",
        cls = "android.widget.SearchView",
        editable = true,
        clickable = true,
    )

    /** 结果行 lqs（可点容器）→ 内含「网络查找手机/邮箱：<号码>」文字。 */
    val resultRows: Map<String, FakeExecutorNode> = results.associateWith { phone ->
        fakeNode(resId = "com.tencent.wework:id/lqs", cls = "android.widget.RelativeLayout", clickable = true) {
            add(fakeNode(text = "网络查找手机/邮箱：$phone", cls = TEXT_VIEW))
        }
    }

    val screen: FakeScreen = FakeScreen(
        name = "phone-search",
        root = fakeNode(cls = VIEW_GROUP) {
            add(searchInput)
            resultRows.values.forEach { add(it) }
        },
    )
}

/**
 * 「添加客户」页（FriendAddTabActivity）：「搜索手机号添加」行——真机 p4g 文字节点不可点、可点祖先是 FrameLayout m0x；
 * 产品驱动的 click 带 bounds 中心手势回退，点文字即点到祖先。假驱动没有祖先后退，这里文字节点直接 clickable。
 */
class AddCustomerPageFixture(
    withPhoneSearch: Boolean = true,
) {
    val phoneSearchText: FakeExecutorNode? =
        if (withPhoneSearch) fakeNode(text = "搜索手机号添加", resId = "com.tencent.wework:id/p4g", cls = TEXT_VIEW, clickable = true) else null

    val screen: FakeScreen = FakeScreen(
        name = "add-customer",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "添加客户", resId = "com.tencent.wework:id/ndg", cls = TEXT_VIEW))
            phoneSearchText?.let { t ->
                add(fakeNode(resId = "com.tencent.wework:id/m0x", cls = "android.widget.FrameLayout", clickable = true) { add(t) })
            }
        },
    )
}

/** 企微风控限制弹窗（点「添加为联系人」之后）。 */
class RiskRestrictedDialogFixture {
    val notice: FakeExecutorNode = fakeNode(text = "当前功能暂时被限制，详细原因请移动端查看企业微信团队推送消息", resId = "com.tencent.wework:id/dnb", cls = TEXT_VIEW)
    val dismiss: FakeExecutorNode = fakeNode(text = "我知道了", resId = "com.tencent.wework:id/dnc", cls = TEXT_VIEW, clickable = true)
    val detail: FakeExecutorNode = fakeNode(text = "查看详情", resId = "com.tencent.wework:id/dnf", cls = TEXT_VIEW, clickable = true)
    val screen: FakeScreen = FakeScreen(
        name = "risk-restricted",
        root = fakeNode(cls = VIEW_GROUP) { add(notice); add(dismiss); add(detail) },
    )
}

/** 联系人详情页（213 修改/220 群成员/234 删除入口）。 */
class ContactDetailFixture(
    name: String,
    withAddButton: Boolean = false,
    withMarkInput: Boolean = false,
    withMarkConfirm: Boolean = true,
    withMore: Boolean = true,
) {
    val nameNode: FakeExecutorNode = fakeNode(
        text = name,
        resId = "com.tencent.wework:id/contact_detail_name",
        cls = TEXT_VIEW,
    )

    /** 真机 2026-12-03：资料页底部按钮 bs7「添加为联系人」（CONTACT_ADD_FRIEND_BUTTON 按 resourceId 取）。 */
    val addFriendNode: FakeExecutorNode? =
        if (withAddButton) fakeNode(text = "添加为联系人", resId = "com.tencent.wework:id/bs7", cls = TEXT_VIEW, clickable = true) else null

    /** 只有「发消息」（本企业同事/已是联系人）。 */
    val sendMessageNode: FakeExecutorNode? =
        if (withAddButton) null else fakeNode(text = "发消息", resId = "com.tencent.wework:id/bsc", cls = TEXT_VIEW, clickable = true)

    val markInput: FakeExecutorNode? =
        if (withMarkInput) {
            fakeNode(resId = "com.tencent.wework:id/contact_mark_input", cls = EDIT_TEXT, editable = true, clickable = true)
        } else {
            null
        }

    val markConfirm: FakeExecutorNode? =
        if (withMarkInput && withMarkConfirm) {
            fakeNode(resId = "com.tencent.wework:id/contact_mark_confirm", cls = TEXT_VIEW, clickable = true)
        } else {
            null
        }

    val moreNode: FakeExecutorNode? =
        if (withMore) fakeNode(resId = "com.tencent.wework:id/contact_detail_more", clickable = true) else null

    val screen: FakeScreen = FakeScreen(
        name = "contact-detail",
        root = fakeNode(cls = VIEW_GROUP) {
            add(nameNode)
            addFriendNode?.let { add(it) }
            sendMessageNode?.let { add(it) }
            markInput?.let { add(it) }
            markConfirm?.let { add(it) }
            moreNode?.let { add(it) }
        },
    )
}

/** 删除菜单 + 删除确认弹窗（234/236 共用两屏）。 */
class DeleteFlowFixture(withDeleteMenu: Boolean = true, withConfirm: Boolean = true) {
    val deleteMenuNode: FakeExecutorNode? =
        if (withDeleteMenu) fakeNode(text = "删除", cls = TEXT_VIEW, clickable = true) else null

    val menuScreen: FakeScreen = FakeScreen(
        name = "delete-menu",
        root = fakeNode(cls = VIEW_GROUP) { deleteMenuNode?.let { add(it) } },
    )

    val confirmNode: FakeExecutorNode? =
        if (withConfirm) fakeNode(text = "删除", cls = TEXT_VIEW, clickable = true) else null

    val confirmScreen: FakeScreen = FakeScreen(
        name = "delete-confirm",
        root = fakeNode(cls = VIEW_GROUP) { confirmNode?.let { add(it) } },
    )
}

/** 「我的客户」列表页（236/507）：条目 + 批量删除按钮 + 容器（分页）。 */
class MyCustomersFixture(
    names: List<String>,
    pages: List<List<String>>? = null,
    withEntry: Boolean = true,
    withDeleteButton: Boolean = true,
) {
    private val pagesInternal: List<List<String>> = pages ?: listOf(names)
    private var nextPage = 1

    val entryNode: FakeExecutorNode? =
        // G5R 真机校准（1c25c2c）：入口锚=行节点 `mid1Txt`+文本（text-only 会命中不可点区块标题）。
        if (withEntry) fakeNode(
            text = "我的客户",
            resId = "com.tencent.wework:id/mid1Txt",
            cls = TEXT_VIEW,
            clickable = true,
        ) else null

    val deleteButton: FakeExecutorNode? =
        if (withDeleteButton) fakeNode(text = "删除", cls = TEXT_VIEW, clickable = true) else null

    val listContainer: FakeExecutorNode? = fakeNode(
        cls = "androidx.recyclerview.widget.RecyclerView",
        scrollable = true,
    ) {
        pagesInternal.first().forEach { add(customerNode(it)) }
    }

    fun appendNextPage(): Boolean {
        val next = pagesInternal.getOrNull(nextPage) ?: return false
        nextPage++
        next.forEach { listContainer?.add(customerNode(it)) }
        return true
    }

    private fun customerNode(name: String): FakeExecutorNode = fakeNode(
        text = name,
        resId = "com.tencent.wework:id/hlo",
        cls = TEXT_VIEW,
        clickable = true,
    )

    val screen: FakeScreen = FakeScreen(
        name = "my-customers",
        root = fakeNode(cls = VIEW_GROUP) {
            deleteButton?.let { add(it) }
            listContainer?.let { add(it) }
        },
    )
}

/** 「我」页（503/237 入口）：姓名 + 企业 + 设置入口。 */
class MePageFixture(
    name: String = "机器人一号",
    corp: String = "A公司",
    withSettings: Boolean = true,
) {
    val nameNode: FakeExecutorNode = fakeNode(text = name, resId = "com.tencent.wework:id/me_name", cls = TEXT_VIEW)
    val corpNode: FakeExecutorNode = fakeNode(text = corp, resId = "com.tencent.wework:id/me_corp", cls = TEXT_VIEW)
    val settingsNode: FakeExecutorNode? =
        if (withSettings) fakeNode(text = "设置", cls = TEXT_VIEW, clickable = true) else null
    val meTab: FakeExecutorNode = fakeNode(text = "我", cls = TEXT_VIEW, clickable = true)

    val screen: FakeScreen = FakeScreen(
        name = "me",
        root = fakeNode(cls = VIEW_GROUP) {
            add(nameNode)
            add(corpNode)
            settingsNode?.let { add(it) }
        },
    )
}

/** 设置-存储空间页（237）：设置列表页（存储空间入口）→ 存储空间页（清理）→ 确认弹窗。 */
class StorageCleanFixture(withClean: Boolean = true, withConfirm: Boolean = true) {
    /** 设置列表页「存储空间」入口。 */
    val storageEntry: FakeExecutorNode = fakeNode(text = "存储空间", cls = TEXT_VIEW, clickable = true)

    val settingsScreen: FakeScreen = FakeScreen(
        name = "wework-settings",
        root = fakeNode(cls = VIEW_GROUP) { add(storageEntry) },
    )

    val cleanButton: FakeExecutorNode? =
        if (withClean) fakeNode(text = "清理", cls = TEXT_VIEW, clickable = true) else null

    val screen: FakeScreen = FakeScreen(
        name = "storage",
        root = fakeNode(cls = VIEW_GROUP) { cleanButton?.let { add(it) } },
    )

    val confirmNode: FakeExecutorNode? =
        if (withConfirm) fakeNode(text = "确定", cls = TEXT_VIEW, clickable = true) else null

    val confirmScreen: FakeScreen = FakeScreen(
        name = "storage-confirm",
        root = fakeNode(cls = VIEW_GROUP) { confirmNode?.let { add(it) } },
    )
}

/** 工作台页（222/511/239 入口）：打卡/日程/客户群入口。 */
class WorkbenchFixture(
    withClock: Boolean = true,
    withCalendar: Boolean = false,
    withCustomerGroup: Boolean = false,
) {
    val clockEntry: FakeExecutorNode? =
        if (withClock) fakeNode(text = "打卡", cls = TEXT_VIEW, clickable = true) else null

    /**
     * 「日程」入口标签（2026-12-02 真机：TextView mid1Txt 本身不可点，可点的是外层 ViewGroup——
     * 整个工作台没有「日历」文本）。跳转注册在 [calendarEntryGroup] 上。
     */
    val calendarEntry: FakeExecutorNode? =
        if (withCalendar) fakeNode(text = "日程", resId = "com.tencent.wework:id/mid1Txt", cls = TEXT_VIEW) else null

    /** 「日程」入口的可点容器（511 经最近可点祖先点击）。 */
    val calendarEntryGroup: FakeExecutorNode? = calendarEntry?.let { entry ->
        fakeNode(cls = VIEW_GROUP, clickable = true) { add(entry) }
    }

    val customerGroupEntry: FakeExecutorNode? =
        if (withCustomerGroup) fakeNode(text = "客户群", cls = TEXT_VIEW, clickable = true) else null

    val workbenchTab: FakeExecutorNode = fakeNode(text = "工作台", cls = TEXT_VIEW, clickable = true)

    /** 工作台纵向懒加载列表（真机 RecyclerView l_8 [0,227][1080,2201]；入口挂在它里面，折叠区条目不在树上）。 */
    val workbenchList: FakeExecutorNode = fakeNode(
        cls = "androidx.recyclerview.widget.RecyclerView",
        resId = "com.tencent.wework:id/l_8",
        scrollable = true,
    ) {
        clockEntry?.let { add(it) }
        calendarEntryGroup?.let { add(it) }
        customerGroupEntry?.let { add(it) }
    }

    val screen: FakeScreen = FakeScreen(
        name = "workbench",
        root = fakeNode(cls = VIEW_GROUP) { add(workbenchList) },
    )
}

/** 打卡页（222）：范围内提示 + 打卡按钮 + 结果文案。 */
class ClockPageFixture(
    inRange: Boolean = true,
    withActionButton: Boolean = true,
    actionLabel: String = "上班打卡",
    successText: String = "上班·正常",
) {
    val rangeMarker: FakeExecutorNode? =
        if (inRange) fakeNode(text = "你已在打卡范围内", cls = TEXT_VIEW) else null

    val actionButton: FakeExecutorNode? =
        if (withActionButton) {
            fakeNode(resId = "com.tencent.wework:id/cdh", cls = "android.widget.RelativeLayout", clickable = true)
        } else {
            null
        }

    /** 打卡结果文案（点击打卡按钮后出现）。 */
    val resultNode: FakeExecutorNode = fakeNode(text = successText, cls = TEXT_VIEW)

    val screen: FakeScreen = FakeScreen(
        name = "clock",
        root = fakeNode(cls = VIEW_GROUP) {
            rangeMarker?.let { add(it) }
            actionButton?.let {
                add(
                    fakeNode(cls = VIEW_GROUP) {
                        add(fakeNode(text = actionLabel, cls = TEXT_VIEW))
                        add(it)
                    },
                )
            }
        },
    )
}

/**
 * 日历页骨架（511，2026-12-02 真机形态，证据 local-private/evidence/2026-12-02/511-calendar/）：
 * 标题 o64「yyyy年M月」+ 月网格 GridView l_8（日期格=RelativeLayout，可点，content-desc=日号，
 * 每月 1 号那格是「M月」；可带折叠区格子）+ 选中日期头部 drx>mme「M月D日 周X」+ 可选的当日列表区。
 */
class CalendarPageFixture(
    val month: Int,
    val day: Int,
    year: Int = 2026,
    /** 可见格子的 content-desc（缺省：前月尾巴 29/30 + 「M月」+ 2..26，与真机 12 月首屏同形）。 */
    visibleDescs: List<String> = listOf("29", "30", "${month}月") + (2..26).map(Int::toString),
    /** 折叠区格子（网格 FORWARD 滚动后由测试经 [revealHiddenCells] 追加）。 */
    hiddenDescs: List<String> = emptyList(),
    /** 当日列表区（[CalendarMeetingFixture.listContainer] 或空态）；null=没有列表区。 */
    list: FakeExecutorNode? = null,
    headerText: String = "${month}月${day}日",
    weekday: String = "周四",
    isToday: Boolean = false,
    screenName: String = "calendar",
) {
    val monthTitle: FakeExecutorNode =
        fakeNode(text = "${year}年${month}月", resId = "com.tencent.wework:id/o64", cls = TEXT_VIEW)

    val visibleCells: List<FakeExecutorNode> =
        visibleDescs.map { fakeNode(cls = RELATIVE_LAYOUT, contentDesc = it, clickable = true) }

    val hiddenCells: List<FakeExecutorNode> =
        hiddenDescs.map { fakeNode(cls = RELATIVE_LAYOUT, contentDesc = it, clickable = true) }

    val monthGrid: FakeExecutorNode = fakeNode(
        cls = "android.widget.GridView",
        resId = "com.tencent.wework:id/l_8",
        scrollable = true,
    ) {
        visibleCells.forEach { add(it) }
    }

    val dayHeader: FakeExecutorNode = fakeNode(cls = RELATIVE_LAYOUT, resId = "com.tencent.wework:id/drx") {
        // 真机头部格式：「12月4日 周五」/「12月2日 周三 (今天)」——日期后带星期（当天再加「(今天)」）
        add(fakeNode(text = headerText + " " + weekday + if (isToday) " (今天)" else "", resId = "com.tencent.wework:id/mme", cls = TEXT_VIEW))
    }

    val root: FakeExecutorNode = fakeNode(cls = VIEW_GROUP) {
        add(monthTitle)
        add(monthGrid)
        add(dayHeader)
        list?.let { add(it) }
    }

    val screen: FakeScreen = FakeScreen(screenName, root)

    /** 折叠区滚出（测试在 onScroll 效果里调用）。 */
    fun revealHiddenCells() {
        hiddenCells.forEach { monthGrid.add(it) }
    }

    fun cell(desc: String): FakeExecutorNode? =
        (visibleCells + hiddenCells).firstOrNull { it.contentDescription == desc }

    companion object {
        private const val RELATIVE_LAYOUT = "android.widget.RelativeLayout"
    }
}

/**
 * 日历当日会议列表页（511）：[CalendarPageFixture] 骨架 + 当日列表 ViewPager lwz（分页懒加载容器，
 * 滚动经 [appendNextMeetingPage] 追加下一页；条目文本 mme）。详情页导航闭包由测试 driver 装配侧注册
 * （onClick 需 FakeUiDriver；详情屏用 [MeetingDetailFixture]）。空态见 [emptyStateRow]。
 */
class CalendarMeetingFixture(
    /** 首屏会议条目（兼容旧单页形态）。 */
    meetings: List<String>,
    withList: Boolean = true,
    /** 滚动分页数据（null=单页；首屏=第 1 页）。 */
    pages: List<List<String>>? = null,
    month: Int = 11,
    day: Int = 5,
    /** 次日页（ViewPager 第 1 页）里的条目：真机同边界同形，执行器必须只看第 0 页。 */
    nextPageRows: List<String> = emptyList(),
    /** 空日：第 0 页放一行「预定会议...」空态提示（真机形态；执行器据此*确认*无会议，零行则如实失败）。 */
    emptyHint: Boolean = false,
) {
    private val pageData: List<List<String>> = if (withList) {
        pages ?: listOf(meetings)
    } else {
        emptyList()
    }

    private var nextPage: Int = 1

    /** 会议名 → 条目标题节点（真机 TextView n5g；可点击=详情导航生效锚点；511 逐会进详情）。 */
    val meetingNodes: Map<String, FakeExecutorNode> = pageData.flatten().associateWith {
        fakeNode(text = it, resId = "com.tencent.wework:id/n5g", cls = TEXT_VIEW, clickable = true)
    }

    /** 当前选中日（当天）的 RecyclerView：visible=true；容器选择器链到「第一个可见子页」，采集与滚动都限定在当天列表。 */
    val listContainer: FakeExecutorNode = fakeNode(
        cls = "androidx.recyclerview.widget.RecyclerView",
        scrollable = true,
        visible = true,
    ) {
        pageData.firstOrNull()?.forEach { name -> add(meetingNodes.getValue(name)) }
        if (emptyHint) add(emptyStateRow())
    }

    /** 外层 ViewPager lwz（真机可横向翻到次日；执行器不滚它，容器选择器链到其第 0 个子节点）。 */
    val pager: FakeExecutorNode = fakeNode(
        cls = "androidx.viewpager.widget.ViewPager",
        resId = "com.tencent.wework:id/lwz",
        scrollable = true,
    ) {
        // 真机：5 个离屏子页按日期升序，昨天 visible=false，当天与明天 visible=true（同边界）；「当前页」= 第一个可见子页
        add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", visible = false) { add(emptyStateRow()) })
        add(listContainer)
        nextPageRows.forEach { name -> add(fakeNode(cls = "androidx.recyclerview.widget.RecyclerView", visible = true) { add(fakeNode(text = name, resId = "com.tencent.wework:id/n5g", cls = TEXT_VIEW, clickable = true)) }) }
    }

    /** 页面骨架：标题 + 网格 + 「M月D日」头部 + 列表区（ViewPager）。 */
    val page: CalendarPageFixture = CalendarPageFixture(month = month, day = day, list = pager, screenName = "calendar-meeting")

    /** 滚动追加下一页会议（页耗尽返回 false → 分页读取判「无新增」收敛）。 */
    fun appendNextMeetingPage(): Boolean {
        val next = pageData.getOrNull(nextPage) ?: return false
        nextPage++
        next.forEach { name -> listContainer.add(meetingNodes.getValue(name)) }
        return true
    }

    /** 当前容器内全部会议名（断言用）。 */
    fun meetingNames(): List<String?> = listContainer.children.map { it.textValue }

    val screen: FakeScreen get() = page.screen

    companion object {
        /**
         * 空态提示行（2026-12-02 真机：列表区两页各一行「预定会议...」，文本节点 mme 不可点、
         * 外层行 RelativeLayout 可点——点开是 CalendarCreateActivity 新建表单）。测试用它证明执行器绝不点击。
         */
        fun emptyStateRow(): FakeExecutorNode = fakeNode(cls = "android.widget.RelativeLayout", clickable = true) {
            add(fakeNode(text = "预定会议...", resId = "com.tencent.wework:id/mme", cls = TEXT_VIEW))
        }
    }
}

/**
 * 会议/日程详情页（511，2026-12-02 晚真机形态 CalendarEventDetailActivity）：标题 + 预定时间行 nqf +
 * 「组织人」行（标签 bza → 兄弟 RelativeLayout ＞ [头像, 名字 dka]）+「日历」行 +「提醒」行。
 * 「实际时间」字段在日程详情页不存在（withActual=true 时才放一个占位 id 节点，模拟会议形态）。
 */
class MeetingDetailFixture(
    scheduledTime: String,
    actualTime: String,
    organizer: String,
    withScheduled: Boolean = true,
    withActual: Boolean = true,
    withOrganizer: Boolean = true,
    screenName: String = "meeting-detail",
) {
    val titleNode: FakeExecutorNode = fakeNode(text = "WT-511-自测", resId = "com.tencent.wework:id/bzt", cls = TEXT_VIEW)

    val scheduledNode: FakeExecutorNode? =
        if (withScheduled) fakeNode(text = scheduledTime, resId = "com.tencent.wework:id/nqf", cls = TEXT_VIEW) else null

    val actualNode: FakeExecutorNode? =
        if (withActual) fakeNode(text = actualTime, resId = "com.tencent.wework:id/meeting_detail_actual_time", cls = TEXT_VIEW) else null

    val organizerNode: FakeExecutorNode? =
        if (withOrganizer) {
            // 真机：RelativeLayout bz9 ＞ [bza「组织人」TextView, bz8 RelativeLayout＞pba 头像, ViewGroup＞dka 名字 TextView, k4h 箭头]
            fakeNode(cls = RELATIVE_LAYOUT) {
                add(fakeNode(text = "组织人", resId = "com.tencent.wework:id/bza", cls = TEXT_VIEW))
                add(fakeNode(cls = RELATIVE_LAYOUT) { add(fakeNode(cls = "android.widget.ImageView", resId = "com.tencent.wework:id/pba")) })
                add(fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = organizer, resId = "com.tencent.wework:id/dka", cls = TEXT_VIEW)) })
                add(fakeNode(cls = "android.widget.ImageView", resId = "com.tencent.wework:id/k4h"))
            }
        } else {
            null
        }

    val screen: FakeScreen = FakeScreen(
        name = screenName,
        root = fakeNode(cls = VIEW_GROUP) {
            add(titleNode)
            scheduledNode?.let { add(it) }
            actualNode?.let { add(it) }
            organizerNode?.let { add(it) }
        },
    )

    private companion object {
        const val RELATIVE_LAYOUT = "android.widget.RelativeLayout"
    }
}

/** 消息页左上抽屉（223/506）：企业条目。 */
class CorpDrawerFixture(
    corps: List<String>,
    currentCorp: String,
    withDrawer: Boolean = true,
) {
    val drawerEntry: FakeExecutorNode? =
        if (withDrawer) fakeNode(resId = "com.tencent.wework:id/o7p", clickable = true) else null

    val corpNodes: Map<String, FakeExecutorNode> = corps.associateWith {
        fakeNode(text = it, resId = "com.tencent.wework:id/ick", cls = TEXT_VIEW, clickable = true)
    }

    val homeCorpNode: FakeExecutorNode = fakeNode(
        text = currentCorp,
        resId = "com.tencent.wework:id/home_corp_name",
        cls = TEXT_VIEW,
    )

    val drawerScreen: FakeScreen = FakeScreen(
        name = "corp-drawer",
        root = fakeNode(cls = VIEW_GROUP) { corpNodes.values.forEach { add(it) } },
    )
}

/** 群设置扩展页（群二维码入口 + 二维码内容屏，504）。 */
class GroupQrFixture(withEntry: Boolean = true) {
    val qrEntry: FakeExecutorNode? =
        if (withEntry) fakeNode(text = "群二维码", cls = TEXT_VIEW, clickable = true) else null

    val qrContent: FakeExecutorNode = fakeNode(
        text = "https://work.weixin.qq.cn/qr/abc",
        resId = "com.tencent.wework:id/group_qrcode_content",
        cls = TEXT_VIEW,
    )

    val qrScreen: FakeScreen = FakeScreen(
        name = "group-qrcode",
        root = fakeNode(cls = VIEW_GROUP) { add(qrContent) },
    )
}

/** 群详情扩展（群名标题/群主/公告值/成员列表容器——214/508 用）。 */
class GroupDetailFixture(
    groupName: String,
    owner: String = "群主甲",
    announcement: String = "（暂无公告）",
    members: List<String> = emptyList(),
) {
    // 真机校准（2026-11-04）：群设置页「群聊名称」行=标签 hn1 + 值 lm8（sibling 取值）。
    val titleNode: FakeExecutorNode = fakeNode(
        text = groupName,
        resId = "com.tencent.wework:id/lm8",
        cls = TEXT_VIEW,
    )
    val titleLabelNode: FakeExecutorNode = fakeNode(
        text = "群聊名称",
        resId = "com.tencent.wework:id/hn1",
        cls = TEXT_VIEW,
    )
    val ownerNode: FakeExecutorNode = fakeNode(text = owner, resId = "com.tencent.wework:id/group_owner_value", cls = TEXT_VIEW)
    val announcementNode: FakeExecutorNode = fakeNode(
        text = announcement,
        resId = "com.tencent.wework:id/group_announcement_value",
        cls = TEXT_VIEW,
    )

    val memberContainer: FakeExecutorNode = fakeNode(
        cls = VIEW_GROUP,
        resId = "com.tencent.wework:id/group_member_list_container",
        scrollable = true,
    ) {
        members.forEach { add(fakeNode(text = it, resId = "com.tencent.wework:id/group_member_item", cls = TEXT_VIEW)) }
    }

    val screen: FakeScreen = FakeScreen(
        name = "group-detail-$groupName",
        root = fakeNode(cls = VIEW_GROUP) {
            add(titleLabelNode)
            add(titleNode)
            add(ownerNode)
            add(announcementNode)
            add(memberContainer)
        },
    )
}
