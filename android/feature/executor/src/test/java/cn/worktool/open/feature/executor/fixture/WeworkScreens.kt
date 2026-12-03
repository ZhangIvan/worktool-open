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
 * 企微界面 FakeNode 夹具（T3.1 任务卡 ③）：每指令 ≥1 棵假节点树，
 * 执行器在其上走通全步骤（JVM 纯测试）。
 *
 * 树形与 [cn.worktool.open.feature.executor.runtime.WeworkScreenRules] 内置占位
 * 选择器一一对应（resourceId/text 占位值，待 D1 真机 dump 校准后由外置规则
 * 配置替换——fixtures 与执行器都不需要改，R1 缓解）。
 *
 * 五个必备界面面（任务卡原文）：
 * 会话列表 [HomeFixture] / 聊天页 [ChatFixture] / 建群弹窗 [CreateGroupDialogFixture] /
 * 群设置 [GroupSettingsFixture] / 好友请求 [FriendRequestsFixture]；
 * 其余为支撑跳转的次要界面（发起菜单/编辑页/成员选择/成员详情/通讯录）。
 */

/** 会话列表（主界面）：底部 Tab + 「+」入口 + 搜索入口 + 会话项。 */
class HomeFixture(
    conversations: List<String>,
    withContactsTab: Boolean = true,
    withPlusButton: Boolean = true,
    /**
     * 消息页右上搜索入口（真机 dump uitree-msg-home.xml：`o7a` desc=「搜索，按钮」，
     * 真机 clickable=false 靠手势回退点击；Fake 无手势通道故置 clickable=true）。
     * 默认 false=既有「会话定位失败」路径测试口径不变（搜索兜底场景显式开启）。
     */
    withSearchEntry: Boolean = false,
) {
    val messageTab: FakeExecutorNode = fakeNode(text = "消息", cls = TEXT_VIEW, clickable = true)
    val contactsTab: FakeExecutorNode? =
        if (withContactsTab) fakeNode(text = "通讯录", cls = TEXT_VIEW, clickable = true) else null
    val plusButton: FakeExecutorNode? =
        if (withPlusButton) {
            // G5 校准 2026-11-12（WeCom 5.0.13(84802)）：顶栏「+」= TextView `o70`。
            fakeNode(resId = "com.tencent.wework:id/o70", cls = TEXT_VIEW, clickable = true)
        } else {
            null
        }
    val searchEntryNode: FakeExecutorNode? =
        if (withSearchEntry) {
            fakeNode(
                resId = "com.tencent.wework:id/o7a",
                cls = TEXT_VIEW,
                clickable = true,
                contentDesc = "搜索，按钮",
            )
        } else {
            null
        }

    /** 会话名 → 名称节点（点击进入聊天页的锚点；G5 校准 2026-11-12：标题 `n45`——`ibi` 为时间/底栏 Tab 标签）。 */
    val conversationNodes: Map<String, FakeExecutorNode> = conversations.associateWith { name ->
        fakeNode(
            text = name,
            resId = "com.tencent.wework:id/ibi",
            cls = TEXT_VIEW,
            clickable = true,
        )
    }

    private val conversationList: FakeExecutorNode = fakeNode(cls = VIEW_GROUP, scrollable = true) {
        conversationNodes.values.forEach { nameNode ->
            add(
                fakeNode(cls = VIEW_GROUP, clickable = true) {
                    add(nameNode)
                    add(fakeNode(text = "最近一条消息", cls = TEXT_VIEW))
                },
            )
        }
    }

    val screen: FakeScreen = FakeScreen(
        name = "home",
        root = fakeNode(cls = VIEW_GROUP, resId = "com.tencent.wework:id/home_root") {
            add(fakeNode(cls = VIEW_GROUP) { add(fakeNode(text = "企业微信", cls = TEXT_VIEW)) })
            add(conversationList)
            plusButton?.let { add(it) }
            searchEntryNode?.let { add(it) }
            // G5 校准 2026-11-12（WeCom 5.0.13(84802)）：底栏容器 `ibe`（LinearLayout），
            // Tab 定位经 WeworkScreenRules.bottomBarTab 以此容器限定范围。
            add(
                fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/ibe") {
                    add(messageTab)
                    contactsTab?.let { add(it) }
                },
            )
        },
    )
}

/**
 * 搜索页（openConversation 搜索框兜底，2026-11-05）：搜索框（SEARCH_INPUT=`m0f`，
 * 真机为 SearchView，Fake 以 EDIT_TEXT 承载 SET_TEXT 语义）+ 过滤页签 +
 * 结果条目（SEARCH_RESULT_ITEM）。树形证据：local-private/evidence/session21/
 * uitree-search-page.xml（m0f desc=「搜索，搜索框，空白」；页签 全部/联系人/群聊…）。
 */
class SearchPageFixture(results: List<String> = emptyList()) {
    val inputNode: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/m0f",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    /** 结果名 → 名称节点（输入后由测试装配点击效果追加进 [resultList]；可点击=点击被接受）。 */
    val resultNodes: Map<String, FakeExecutorNode> = results.associateWith { name ->
        fakeNode(
            text = name,
            resId = "com.tencent.wework:id/search_result_item_name",
            cls = TEXT_VIEW,
            clickable = true,
        )
    }

    /** 结果列表容器（真机为 ViewPager `pnv`；本流程不滚它，仅承载结果行）。 */
    val resultList: FakeExecutorNode = fakeNode(
        cls = VIEW_GROUP,
        resId = "com.tencent.wework:id/pnv",
        scrollable = true,
    )

    /** 过滤页签（dump 形态：全部已选中/联系人/群聊/面聊/聊天记录/邮件/文档）。 */
    val filterTabs: List<FakeExecutorNode> = listOf("全部", "联系人", "群聊", "面聊", "聊天记录", "邮件", "文档")
        .map { fakeNode(text = it, cls = TEXT_VIEW, clickable = true) }

    val screen: FakeScreen = FakeScreen(
        name = "search",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(cls = VIEW_GROUP) { add(inputNode) })
            add(fakeNode(cls = VIEW_GROUP) { filterTabs.forEach { add(it) } })
            add(resultList)
        },
    )
}

/** 聊天页：标题（点击进群设置）+ 消息列表 + 输入框 + 发送按钮。 */
class ChatFixture(
    title: String,
    initialMessages: List<String> = emptyList(),
    withSendButton: Boolean = true,
    sendClickable: Boolean = true,
) {
    val titleNode: FakeExecutorNode = fakeNode(
        text = title,
        resId = "com.tencent.wework:id/o6j",
        cls = TEXT_VIEW,
        clickable = true,
    )

    /** 消息列表容器（发送后追加 TextView）。 */
    val messageList: FakeExecutorNode = fakeNode(cls = VIEW_GROUP, scrollable = true) {
        initialMessages.forEach { add(fakeNode(text = it, cls = TEXT_VIEW)) }
    }

    val inputNode: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/iu5",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    val sendNode: FakeExecutorNode? =
        if (withSendButton) {
            // 2026-11-15 W7C3b live 校准：发送钮=iu1 Button text='发送'（输入非空显形）；
            // 旧校准 ith 实为消息文本节点（语义迁移至 CHAT_MESSAGE_TEXT）。
            fakeNode(
                text = "发送",
                resId = "com.tencent.wework:id/iu1",
                cls = "android.widget.Button",
                clickable = sendClickable,
            )
        } else {
            null
        }

    val screen: FakeScreen = FakeScreen(
        name = "chat",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(cls = VIEW_GROUP) { add(titleNode) })
            add(messageList)
            add(
                fakeNode(cls = VIEW_GROUP) {
                    add(inputNode)
                    sendNode?.let { add(it) }
                },
            )
        },
    )

    /** 当前已上屏消息文本（断言用）。 */
    fun messageTexts(): List<String?> = messageList.children.map { it.textValue }

    /** 发送生效：把输入框文本落为一条消息并清空输入框（send 点击效果闭包调用）。 */
    fun commitInputAsMessage() {
        val text = inputNode.textValue
        if (!text.isNullOrBlank()) {
            messageList.add(fakeNode(text = text, cls = TEXT_VIEW))
            inputNode.textValue = null
        }
    }
}

/** 「+」发起菜单（发起群聊入口）。 */
class CreateMenuFixture {
    val initGroupItem: FakeExecutorNode = fakeNode(text = "发起群聊", cls = TEXT_VIEW, clickable = true)

    val screen: FakeScreen = FakeScreen(
        name = "create-menu",
        root = fakeNode(cls = VIEW_GROUP) {
            add(initGroupItem)
            add(fakeNode(text = "加朋友", cls = TEXT_VIEW))
            add(fakeNode(text = "扫一扫", cls = TEXT_VIEW))
        },
    )
}

/** 建群弹窗：群名输入 + 成员勾选 + （可选）公告输入 + 完成按钮。 */
class CreateGroupDialogFixture(
    selectableMembers: List<String>,
    withAnnouncementField: Boolean = false,
    withConfirm: Boolean = true,
) {
    val nameInput: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/group_name_input",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    val announcementInput: FakeExecutorNode? =
        if (withAnnouncementField) {
            fakeNode(resId = "com.tencent.wework:id/announcement_input", cls = EDIT_TEXT, editable = true)
        } else {
            null
        }

    /** 可选成员（缺失成员=模拟通讯录中不存在，选择步骤 NODE_NOT_FOUND）。 */
    val memberNodes: Map<String, FakeExecutorNode> = selectableMembers.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val confirmNode: FakeExecutorNode? =
        if (withConfirm) {
            fakeNode(resId = "com.tencent.wework:id/group_create_confirm", cls = TEXT_VIEW, clickable = true)
        } else {
            null
        }

    val screen: FakeScreen = FakeScreen(
        name = "create-group",
        root = fakeNode(cls = VIEW_GROUP) {
            add(nameInput)
            announcementInput?.let { add(it) }
            add(fakeNode(cls = VIEW_GROUP) { memberNodes.values.forEach { add(it) } })
            confirmNode?.let { add(it) }
        },
    )
}

/** 群设置页：成员条 + 群公告/群备注/添加成员入口。 */
class GroupSettingsFixture(
    groupName: String,
    members: List<String>,
    withAnnouncementEntry: Boolean = true,
    withRemarkEntry: Boolean = true,
    withAddMemberEntry: Boolean = true,
) {
    val titleNode: FakeExecutorNode = fakeNode(text = groupName, cls = TEXT_VIEW)

    /** 成员名节点（点击进成员详情）。 */
    val memberNodes: Map<String, FakeExecutorNode> = members.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val announcementEntry: FakeExecutorNode? =
        if (withAnnouncementEntry) fakeNode(text = "群公告", cls = TEXT_VIEW, clickable = true) else null

    /** 公告预览文本（公告编辑生效后的断言锚点）。 */
    val announcementPreview: FakeExecutorNode? =
        announcementEntry?.let { fakeNode(text = "（暂无公告）", cls = TEXT_VIEW) }

    val remarkEntry: FakeExecutorNode? =
        if (withRemarkEntry) fakeNode(text = "群备注", cls = TEXT_VIEW, clickable = true) else null

    val remarkPreview: FakeExecutorNode? =
        remarkEntry?.let { fakeNode(text = "（暂无备注）", cls = TEXT_VIEW) }

    val addMemberEntry: FakeExecutorNode? =
        if (withAddMemberEntry) fakeNode(text = "添加成员", cls = TEXT_VIEW, clickable = true) else null

    private val memberStrip: FakeExecutorNode = fakeNode(cls = VIEW_GROUP) {
        memberNodes.values.forEach { add(it) }
    }

    /** 真机树：成员网格下方的「查看全部群成员」行（225 用它区分「成员详情页」与「群设置页」）。 */
    val viewAllMembers: FakeExecutorNode = fakeNode(text = "查看全部群成员", cls = TEXT_VIEW)

    val screen: FakeScreen = FakeScreen(
        name = "group-settings",
        root = fakeNode(cls = VIEW_GROUP) {
            add(titleNode)
            add(memberStrip)
            add(viewAllMembers)
            announcementEntry?.let {
                add(
                    fakeNode(cls = VIEW_GROUP) {
                        add(it)
                        announcementPreview?.let { p -> add(p) }
                    },
                )
            }
            remarkEntry?.let {
                add(
                    fakeNode(cls = VIEW_GROUP) {
                        add(it)
                        remarkPreview?.let { p -> add(p) }
                    },
                )
            }
            addMemberEntry?.let { add(it) }
        },
    )

    /** 拉人生效：成员条追加新成员（成员选择「确定」效果闭包调用；断言走全树 findByText）。 */
    fun appendMembers(newMembers: List<String>) {
        newMembers.forEach { name ->
            memberStrip.add(fakeNode(text = name, cls = TEXT_VIEW, clickable = true))
        }
    }

    /**
     * 踢人生效：成员区摘除成员（移出确认「移出」效果闭包调用；断言走全树
     * findByText）。成员不在区中=无操作（不虚构移除）。
     */
    fun removeMember(member: String) {
        memberNodes[member]?.detachFromParent()
    }
}

/**
 * 成员移出链夹具（207 踢人步，Wave3 R4）：成员详情页（名+「移出群聊」入口）
 * + 移出确认弹窗（「移出」按钮）。与 MEMBER_REMOVE_ENTRY / MEMBER_REMOVE_CONFIRM
 * 占位默认对齐——**NOT_CALIBRATED，live 复验待校准**（真机校准后由外置规则
 * 配置覆盖，fixtures 不需要改）。
 */
class MemberRemoveFixture(
    memberName: String,
    withRemoveEntry: Boolean = true,
    withRemoveConfirm: Boolean = true,
) {
    val nameNode: FakeExecutorNode = fakeNode(text = memberName, cls = TEXT_VIEW)

    /** 成员详情「移出群聊」入口（MEMBER_REMOVE_ENTRY 默认 text 占位）。 */
    val removeEntry: FakeExecutorNode? =
        if (withRemoveEntry) fakeNode(text = "移出群聊", cls = TEXT_VIEW, clickable = true) else null

    val detailScreen: FakeScreen = FakeScreen(
        name = "member-remove-detail",
        root = fakeNode(cls = VIEW_GROUP) {
            add(nameNode)
            removeEntry?.let { add(it) }
        },
    )

    /** 移出确认弹窗「移出」按钮（MEMBER_REMOVE_CONFIRM 默认 text 占位）。 */
    val confirmNode: FakeExecutorNode? =
        if (withRemoveConfirm) fakeNode(text = "移出", cls = TEXT_VIEW, clickable = true) else null

    val confirmScreen: FakeScreen = FakeScreen(
        name = "member-remove-confirm",
        root = fakeNode(cls = VIEW_GROUP) { confirmNode?.let { add(it) } },
    )
}

/** 文本编辑页（群公告/群备注共用：选择器同 announcement_input/announcement_confirm）。 */
class EditorFixture(
    private val screenName: String = "editor",
    /** false = 编辑页缺「确定」按钮（CR-t31-T31-R1：变更未保存必须失败上报）。 */
    withConfirm: Boolean = true,
) {
    val inputNode: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/announcement_input",
        cls = EDIT_TEXT,
        editable = true,
        clickable = true,
    )

    val confirmNode: FakeExecutorNode? =
        if (withConfirm) {
            fakeNode(
                resId = "com.tencent.wework:id/announcement_confirm",
                cls = TEXT_VIEW,
                clickable = true,
            )
        } else {
            null
        }

    val screen: FakeScreen = FakeScreen(
        name = screenName,
        root = fakeNode(cls = VIEW_GROUP) {
            add(inputNode)
            confirmNode?.let { add(it) }
        },
    )
}

/** 添加成员（拉人）选择页。 */
class MemberPickerFixture(
    candidates: List<String>,
) {
    val candidateNodes: Map<String, FakeExecutorNode> = candidates.associateWith {
        fakeNode(text = it, cls = TEXT_VIEW, clickable = true)
    }

    val confirmNode: FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/member_add_confirm",
        cls = TEXT_VIEW,
        clickable = true,
    )

    val screen: FakeScreen = FakeScreen(
        name = "member-picker",
        root = fakeNode(cls = VIEW_GROUP) {
            candidateNodes.values.forEach { add(it) }
            add(confirmNode)
        },
    )
}

/** 成员详情页（225）：备注输入 + 标签输入 + 确定。 */
class MemberDetailFixture(
    memberName: String,
    withMarkInput: Boolean = true,
    withTagInput: Boolean = true,
    withConfirm: Boolean = true,
) {
    val markInput: FakeExecutorNode? =
        if (withMarkInput) {
            fakeNode(resId = "com.tencent.wework:id/d67", cls = EDIT_TEXT, editable = true)
        } else {
            null
        }

    val tagInput: FakeExecutorNode? =
        if (withTagInput) {
            fakeNode(resId = "com.tencent.wework:id/member_tag_input", cls = EDIT_TEXT, editable = true)
        } else {
            null
        }

    val confirmNode: FakeExecutorNode? =
        if (withConfirm) {
            fakeNode(resId = "com.tencent.wework:id/o70", text = "保存", cls = TEXT_VIEW, clickable = true)
        } else {
            null
        }

    val screen: FakeScreen = FakeScreen(
        name = "member-detail",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = memberName, cls = TEXT_VIEW))
            markInput?.let { add(it) }
            tagInput?.let { add(it) }
            confirmNode?.let { add(it) }
        },
    )
}

/**
 * 通讯录页（好友请求入口 + 501「群聊」入口 + 502 联系人分页列表）。
 * [friendPages] 传 null = 旧形态（PassFriendWorld：仅静态张三文本，无列表容器）。
 */
class ContactsFixture(
    withNewFriendsEntry: Boolean = true,
    /** 真机 2026-12-03：通讯录页「添加客户」富行（212/213 入口）。 */
    withAddCustomerEntry: Boolean = false,
    /** 联系人分页数据（502；首屏=第 1 页，滚动经 [appendNextFriendPage] 追加）。 */
    friendPages: List<List<String>>? = null,
    /** 「群聊」入口（501 导航第二步）。 */
    withGroupChatEntry: Boolean = false,
) {
    private val pages: List<List<String>>? = friendPages
    private var nextFriendPage: Int = 1

    val newFriendsEntry: FakeExecutorNode? =
        if (withNewFriendsEntry) fakeNode(text = "新的朋友", cls = TEXT_VIEW, clickable = true) else null

    val addCustomerEntry: FakeExecutorNode? =
        if (withAddCustomerEntry) fakeNode(text = "添加客户", cls = TEXT_VIEW, clickable = true) else null

    val groupChatEntry: FakeExecutorNode? =
        if (withGroupChatEntry) fakeNode(text = "群聊", cls = TEXT_VIEW, clickable = true) else null

    /** 联系人列表滚动容器（CONTACTS_LIST_CONTAINER 选择器锚点）。 */
    val friendList: FakeExecutorNode? = friendPages?.let {
        fakeNode(
            cls = VIEW_GROUP,
            resId = "com.tencent.wework:id/l_8",
            scrollable = true,
        ) {
            add(fakeNode(text = "企业通讯录", cls = TEXT_VIEW))
            it.first().forEach { name -> add(contactItemNode(name)) }
        }
    }

    /** 滚动追加下一页联系人（页耗尽返回 false → 分页读取判「无新增」收敛）。 */
    fun appendNextFriendPage(): Boolean {
        val next = pages?.getOrNull(nextFriendPage) ?: return false
        nextFriendPage++
        next.forEach { friendList?.add(contactItemNode(it)) }
        return true
    }

    /** 追加单个命名联系人（无限滚动护栏场景用）。 */
    fun appendNamedFriend(name: String) {
        friendList?.add(contactItemNode(name))
    }

    private fun contactItemNode(name: String): FakeExecutorNode = fakeNode(
        resId = "com.tencent.wework:id/lqg", cls = VIEW_GROUP,
    ) {
        add(fakeNode(text = name, resId = "com.tencent.wework:id/hlo", cls = TEXT_VIEW))
    }

    val screen: FakeScreen = FakeScreen(
        name = "contacts",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "通讯录", cls = TEXT_VIEW))
            newFriendsEntry?.let { add(it) }
            addCustomerEntry?.let { add(it) }
            groupChatEntry?.let { add(it) }
            friendList?.let { add(it) } ?: add(fakeNode(text = "张三", cls = TEXT_VIEW))
            // G5 校准 2026-11-12（02-contacts dump）：通讯录页同有底栏 `ibe`（消息/通讯录 Tab）。
            add(
                fakeNode(cls = "android.widget.LinearLayout", resId = "com.tencent.wework:id/ibe") {
                    add(fakeNode(text = "消息", cls = TEXT_VIEW, clickable = true))
                    add(fakeNode(text = "通讯录", cls = TEXT_VIEW, clickable = true))
                },
            )
        },
    )
}

/** 群聊列表页（501）：分页懒加载容器（滚动追加下一页；[infinite]=异常不收敛场景）。 */
class GroupListFixture(
    pages: List<List<String>>,
    /** true = 每次滚动都追加新群（护栏 VERIFY_FAILED 场景）。 */
    private val infinite: Boolean = false,
    /** true = 群条目可点击（508 逐群进详情场景；501 只读保持 false）。 */
    private val itemClickable: Boolean = false,
) {
    private val pagesInternal: List<List<String>> = pages
    private var nextPage: Int = 1
    private var syntheticIndex: Int = 0

    val listContainer: FakeExecutorNode = fakeNode(
        cls = VIEW_GROUP,
        resId = "com.tencent.wework:id/group_list_container",
        scrollable = true,
    ) {
        pages.first().forEach { name -> add(groupItemNode(name)) }
    }

    /** 滚动追加下一页群（页耗尽返回 false；infinite 永续追加）。 */
    fun appendNextPage(): Boolean {
        if (infinite) {
            syntheticIndex++
            listContainer.add(groupItemNode("滚动测试群-$syntheticIndex"))
            return true
        }
        val next = pagesInternal.getOrNull(nextPage) ?: return false
        nextPage++
        next.forEach { listContainer.add(groupItemNode(it)) }
        return true
    }

    /** 当前容器内全部群名（断言用）。 */
    fun groupNames(): List<String?> = listContainer.children.map { it.textValue }

    private fun groupItemNode(name: String): FakeExecutorNode = fakeNode(
        text = name,
        resId = "com.tencent.wework:id/group_list_item_name",
        cls = TEXT_VIEW,
        clickable = itemClickable,
    )

    val screen: FakeScreen = FakeScreen(
        name = "group-list",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "群聊", cls = TEXT_VIEW))
            add(listContainer)
        },
    )
}

/** 好友请求页：请求行（姓名 + 接受按钮），接受后行消失。 */
class FriendRequestsFixture(
    requesters: List<String>,
    /** 真机 2026-12-03：「新的客户」空态文案 TextView enz（清空后验凭据）。 */
    withEmptyHint: Boolean = true,
) {
    val emptyHint: FakeExecutorNode? =
        if (withEmptyHint) fakeNode(text = "新的客户添加申请将在此展示", resId = "com.tencent.wework:id/enz", cls = TEXT_VIEW) else null


    class RequestRow(requester: String) {
        val nameNode: FakeExecutorNode = fakeNode(text = requester, cls = TEXT_VIEW)
        val acceptNode: FakeExecutorNode = fakeNode(text = "接受", cls = TEXT_VIEW, clickable = true)
        val rowNode: FakeExecutorNode = fakeNode(cls = VIEW_GROUP) {
            add(nameNode)
            add(acceptNode)
        }
    }

    val rows: List<RequestRow> = requesters.map { RequestRow(it) }

    /** 剩余待处理请求行（断言用）。 */
    fun remaining(): List<RequestRow> = rows.filter { it.rowNode.parent != null }

    val screen: FakeScreen = FakeScreen(
        name = "friend-requests",
        root = fakeNode(cls = VIEW_GROUP) {
            rows.forEach { add(it.rowNode) }
            emptyHint?.let { add(it) }
        },
    )
}
