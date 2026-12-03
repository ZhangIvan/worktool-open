/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.fixture

import cn.worktool.open.feature.executor.fake.EDIT_TEXT
import cn.worktool.open.feature.executor.fake.FakeClock
import cn.worktool.open.feature.executor.fake.FakeExecutorNode
import cn.worktool.open.feature.executor.fake.FakeLocalFiles
import cn.worktool.open.feature.executor.fake.FakePauseGate
import cn.worktool.open.feature.executor.fake.FakeScreen
import cn.worktool.open.feature.executor.fake.TEXT_VIEW
import cn.worktool.open.feature.executor.fake.VIEW_GROUP
import cn.worktool.open.feature.executor.fake.fakeNode
import cn.worktool.open.feature.executor.fake.FakeUiDriver

/**
 * 每执行器一个「世界」：把假节点树装配成可导航的假驱动（界面跳转闭包），
 * 构造参数即故障注入开关（节点缺失/跳转失效/按钮不可点等场景）。
 *
 * 各世界共享：[FakeClock]（确定性超时）、[FakePauseGate]（FR-52 暂停门翻转）。
 */

/** 203 SEND_MESSAGE 世界。 */
class SendTextWorld(
    val targetRoom: String = "外部群测试群",
    val content: String = "您好，WorkTool-Open 协议测试消息",
    conversationPresent: Boolean = true,
    /** false = 点击会话项不切屏（点击被接受但聊天页永不出现 → 超时场景）。 */
    chatOpens: Boolean = true,
    withSendButton: Boolean = true,
    sendClickable: Boolean = true,
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    val home = HomeFixture(
        conversations = if (conversationPresent) listOf(targetRoom, "工作群") else listOf("工作群"),
    )
    val chat = ChatFixture(
        title = targetRoom,
        withSendButton = withSendButton,
        sendClickable = sendClickable,
    )
    val driver = FakeUiDriver(clock).apply {
        show(home.screen)
        if (chatOpens) {
            home.conversationNodes[targetRoom]?.let { conversationNode ->
                onClick(home.screen, conversationNode) { push(chat.screen) }
            }
            chat.sendNode?.let { sendNode ->
                onClick(chat.screen, sendNode) { chat.commitInputAsMessage() }
            }
        }
    }
}

/** 206 INIT_GROUP 世界。 */
/**
 * 206 建群世界（2026-11-30 真机形态）：首页「+」→ 菜单「发起群聊」→ 选人页顶层（企业通讯录/智能机器人 两个入口 +
 * 底栏「完成(n)」）→ 子列表（成员行 = 不可点文字 + 可点行）→ 勾选计数 → 「完成(n)」直接建群「群聊(n+1)」→
 * 群设置「群聊名称」行 → 编辑页（EditText fuz + 「确定」）改群名。
 */
class InitGroupWorld(
    val groupName: String = "客户交付群",
    contacts: List<String> = listOf("张三", "李四"),
    bots: List<String> = emptyList(),
    missingMembers: Set<String> = emptySet(),
    withPlusButton: Boolean = true,
    /** false = 「+」点击后菜单不出现（choose-init-group 超时场景）。 */
    menuOpens: Boolean = true,
    /** false = 勾选成员后底栏计数不更新（勾选未受理场景）。 */
    private val selectionCounted: Boolean = true,
    /** false = 群名编辑页「确定」受理但不回写（verify-group-renamed 场景）。 */
    renameEffective: Boolean = true,
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    val home = HomeFixture(conversations = listOf("工作群"), withPlusButton = withPlusButton)
    private val createMenu = CreateMenuFixture()
    private val contactsInList = contacts - missingMembers
    private val botsInList = bots - missingMembers
    val memberCount = contactsInList.size + botsInList.size
    val defaultName: String = "群聊(${memberCount + 1})"

    val selected = mutableListOf<String>()
    val doneButton: FakeExecutorNode = fakeNode(text = "完成(0)", cls = TEXT_VIEW, clickable = true)
    val contactsEntry: FakeExecutorNode = fakeNode(text = "企业通讯录", cls = TEXT_VIEW, clickable = false)
    val botsEntry: FakeExecutorNode = fakeNode(text = "智能机器人", cls = TEXT_VIEW, clickable = false)
    val contactsRow: FakeExecutorNode = fakeNode(cls = VIEW_GROUP, clickable = true) { add(contactsEntry) }
    val botsRow: FakeExecutorNode = fakeNode(cls = VIEW_GROUP, clickable = true) { add(botsEntry) }
    val pickerTop: FakeScreen = FakeScreen(
        "picker-top",
        fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "发起群聊", resId = "com.tencent.wework:id/o6j", cls = TEXT_VIEW))
            add(contactsRow)
            add(botsRow)
            add(doneButton)
        },
    )

    private fun memberRow(name: String): FakeExecutorNode = fakeNode(cls = VIEW_GROUP, clickable = true) {
        add(fakeNode(text = name, cls = TEXT_VIEW, clickable = false))
    }
    val contactRows: Map<String, FakeExecutorNode> = contactsInList.associateWith { memberRow(it) }
    val botRows: Map<String, FakeExecutorNode> = botsInList.associateWith { memberRow(it) }
    // 真机：底栏「完成(n)」在顶层与各子列表页都存在（同一个节点对象出现在多棵树里，只为遍历）
    val contactsList: FakeScreen = FakeScreen(
        "picker-contacts",
        fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "发起群聊", resId = "com.tencent.wework:id/o6j", cls = TEXT_VIEW))
            add(fakeNode(text = "智能机器人", cls = TEXT_VIEW))
            add(fakeNode(text = "企业通讯录", cls = TEXT_VIEW))
            add(fakeNode(text = "选择联系人", resId = "com.tencent.wework:id/o6j", cls = TEXT_VIEW))
            contactRows.values.forEach { add(it) }
            add(doneButton)
        },
    )
    // 真机：机器人子页标题仍是「发起群聊」+ 分区头「企业创建的」，不再出现「智能机器人」入口文字
    val botsList: FakeScreen = FakeScreen(
        "picker-bots",
        fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "发起群聊", resId = "com.tencent.wework:id/o6j", cls = TEXT_VIEW))
            add(fakeNode(text = "智能机器人", cls = TEXT_VIEW))
            add(fakeNode(text = "企业通讯录", cls = TEXT_VIEW))
            add(fakeNode(text = "企业创建的", cls = TEXT_VIEW))
            botRows.values.forEach { add(it) }
            add(doneButton)
        },
    )

    val chatAfterCreate = ChatFixture(title = defaultName)
    val nameValue: FakeExecutorNode = fakeNode(text = "未命名", cls = TEXT_VIEW)
    val nameRow: FakeExecutorNode = fakeNode(cls = VIEW_GROUP, clickable = true) {
        add(fakeNode(text = "群聊名称", cls = TEXT_VIEW, clickable = false))
        add(nameValue)
    }
    val settings = GroupSettingsFixture(groupName = defaultName, members = contactsInList + botsInList).also { it.screen.root.add(nameRow) }
    val nameInput: FakeExecutorNode = fakeNode(resId = "com.tencent.wework:id/fuz", cls = EDIT_TEXT, editable = true)
    val nameConfirm: FakeExecutorNode = fakeNode(text = "确定", cls = TEXT_VIEW, clickable = true)
    val renamePage: FakeScreen = FakeScreen("group-name-edit", fakeNode(cls = VIEW_GROUP) { add(nameInput); add(nameConfirm) })

    private fun select(name: String) {
        selected += name
        if (selectionCounted) doneButton.textValue = "完成(${selected.size})"
    }

    val driver = FakeUiDriver(clock).apply {
        show(home.screen)
        if (menuOpens) {
            home.plusButton?.let { plus -> onClick(home.screen, plus) { push(createMenu.screen) } }
            onClick(createMenu.screen, createMenu.initGroupItem) { push(pickerTop) }
            onClick(pickerTop, contactsRow) { push(contactsList) }
            onClick(pickerTop, botsRow) { push(botsList) }
            onClick(pickerTop, doneButton) { show(chatAfterCreate.screen) }
            onClick(chatAfterCreate.screen, chatAfterCreate.titleNode) { push(settings.screen) }
            onClick(settings.screen, nameRow) { push(renamePage) }
            onClick(renamePage, nameConfirm) {
                if (renameEffective) {
                    nameValue.textValue = nameInput.textValue
                    chatAfterCreate.titleNode.textValue = nameInput.textValue
                }
                pop()
            }
        }
        contactRows.forEach { (name, row) -> onClick(contactsList, row) { select(name) } }
        botRows.forEach { (name, row) -> onClick(botsList, row) { select(name) } }
    }
}

/** 207 UPDATE_GROUP 世界（公告/备注/拉人/踢人——踢人 Wave3 R4 补全）。 */
class UpdateGroupWorld(
    val targetGroup: String = "外部群测试群",
    existingMembers: List<String> = listOf("王五", "赵六"),
    /** 本轮要拉入的成员（=意图 addMembers；选择页候选人=其超集）。 */
    addMembers: List<String> = listOf("张三"),
    /** 选择页缺失的成员（拉人 NODE_NOT_FOUND 场景）。 */
    missingMembers: Set<String> = emptySet(),
    /** 本轮要移出的成员（=意图 removeMembers；须在 existingMembers 中才可定位）。 */
    removeMembers: List<String> = emptyList(),
    /** false = 成员详情页缺「移出群聊」入口（非群主/管理员族场景）。 */
    withRemoveEntry: Boolean = true,
    /** false = 移出确认弹窗缺「移出」按钮（界面拒绝移出场景）。 */
    withRemoveConfirm: Boolean = true,
    /** false = 点击「移出」后界面未真正移除成员（移出后验 VERIFY_FAILED 场景）。 */
    removeEffective: Boolean = true,
    withAnnouncementEntry: Boolean = true,
    withRemarkEntry: Boolean = true,
    withAddMemberEntry: Boolean = true,
    /** false = 备注编辑页缺「确定」按钮（CR-t31-T31-R1 场景）。 */
    withRemarkConfirm: Boolean = true,
    groupOpens: Boolean = true,
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    private val toAdd = addMembers
    val home = HomeFixture(conversations = listOf(targetGroup, "工作群"))
    val chat = ChatFixture(title = targetGroup)
    val settings = GroupSettingsFixture(
        groupName = targetGroup,
        members = existingMembers,
        withAnnouncementEntry = withAnnouncementEntry,
        withRemarkEntry = withRemarkEntry,
        withAddMemberEntry = withAddMemberEntry,
    )

    /** 公告/备注各一编辑页（选择器同名、screen 实例分离，回写各自预览）。 */
    private val announcementEditor = EditorFixture(screenName = "announcement-editor")
    private val remarkEditor = EditorFixture(screenName = "remark-editor", withConfirm = withRemarkConfirm)
    val picker = MemberPickerFixture(candidates = addMembers - missingMembers + "钱七")

    /** 踢人链：每成员一套详情页+确认弹窗（占位选择器对齐，NOT_CALIBRATED）。 */
    private val removeFixtures: Map<String, MemberRemoveFixture> =
        removeMembers.associateWith {
            MemberRemoveFixture(it, withRemoveEntry, withRemoveConfirm)
        }

    val driver = FakeUiDriver(clock).apply {
        show(home.screen)
        if (groupOpens) {
            home.conversationNodes[targetGroup]?.let { conversationNode ->
                onClick(home.screen, conversationNode) { push(chat.screen) }
            }
            onClick(chat.screen, chat.titleNode) { push(settings.screen) }
            settings.announcementEntry?.let { entry ->
                onClick(settings.screen, entry) { push(announcementEditor.screen) }
                announcementEditor.confirmNode?.let { confirm ->
                    onClick(announcementEditor.screen, confirm) {
                        // 预览写全文（变更后校验步骤按「含新文本」断言，对齐真机预览语义）
                        settings.announcementPreview?.textValue =
                            "（已更新）" + announcementEditor.inputNode.textValue.orEmpty()
                        pop()
                    }
                }
            }
            settings.remarkEntry?.let { entry ->
                onClick(settings.screen, entry) { push(remarkEditor.screen) }
                remarkEditor.confirmNode?.let { confirm ->
                    onClick(remarkEditor.screen, confirm) {
                        settings.remarkPreview?.textValue =
                            "（已更新）" + remarkEditor.inputNode.textValue.orEmpty()
                        pop()
                    }
                }
            }
            settings.addMemberEntry?.let { entry ->
                onClick(settings.screen, entry) { push(picker.screen) }
            }
            onClick(picker.screen, picker.confirmNode) {
                settings.appendMembers(toAdd)
                pop()
            }
            // 踢人链：定位成员 → 详情「移出群聊」→ 确认弹窗「移出」（生效即摘除成员）。
            removeFixtures.forEach { (member, fixture) ->
                settings.memberNodes[member]?.let { memberNode ->
                    onClick(settings.screen, memberNode) { push(fixture.detailScreen) }
                    fixture.removeEntry?.let { entry ->
                        onClick(fixture.detailScreen, entry) { push(fixture.confirmScreen) }
                    }
                    fixture.confirmNode?.let { confirm ->
                        onClick(fixture.confirmScreen, confirm) {
                            if (removeEffective) settings.removeMember(member)
                            pop() // 确认弹窗 → 成员详情
                            pop() // 成员详情 → 群设置
                        }
                    }
                }
            }
        }
    }
}

/** 225 MODIFY_GROUP_MEMBER_INFO 世界。 */
class MemberInfoWorld(
    val targetGroup: String = "外部群测试群",
    val memberName: String = "王五",
    membersInGroup: List<String>? = null,
    withMarkInput: Boolean = true,
    withConfirm: Boolean = true,
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    private val members = membersInGroup ?: listOf(memberName, "赵六")
    val home = HomeFixture(conversations = listOf(targetGroup, "工作群"))
    val chat = ChatFixture(title = targetGroup)
    val settings = GroupSettingsFixture(groupName = targetGroup, members = members)
    val memberDetail = MemberDetailFixture(
        memberName = memberName,
        withMarkInput = withMarkInput,
        withConfirm = withConfirm,
    )

    /** 保存后的成员详情页：显示新备注（成功判据=写入后验，真机保存后回到这里）。 */
    val savedDetail: FakeScreen = FakeScreen(
        name = "member-detail-saved",
        root = fakeNode(cls = VIEW_GROUP) {
            add(fakeNode(text = "重点客户-王五", cls = TEXT_VIEW))
            add(fakeNode(text = memberName, cls = TEXT_VIEW))
        },
    )

    val driver = FakeUiDriver(clock).apply {
        show(home.screen)
        onClick(home.screen, home.conversationNodes.getValue(targetGroup)) { push(chat.screen) }
        onClick(chat.screen, chat.titleNode) { push(settings.screen) }
        settings.memberNodes[memberName]?.let { memberNode ->
            onClick(settings.screen, memberNode) { push(memberDetail.screen) }
        }
        if (withConfirm) {
            onClick(memberDetail.screen, memberDetail.confirmNode!!) { pop(); push(savedDetail) }
        }
    }
}

/** 212 PASS_ALL_FRIEND_REQUEST 世界。 */
class PassFriendWorld(
    requesters: List<String> = listOf("新好友甲", "新好友乙"),
    withContactsTab: Boolean = true,
    withNewFriendsEntry: Boolean = true,
    /** false = 列表清空后没有空态文案（清空后验必须失败）。 */
    withEmptyHint: Boolean = true,
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    val home = HomeFixture(
        conversations = listOf("工作群"),
        withContactsTab = withContactsTab,
    )
    // 真机 2026-12-03：通讯录 →「添加客户」→ FriendAddTabActivity「新的客户」页签 → 申请列表
    val contacts = ContactsFixture(withNewFriendsEntry = false, withAddCustomerEntry = withNewFriendsEntry)
    // 真机：ndg 文字不可点、可点祖先是右侧 RelativeLayout；产品驱动点文字有手势回退，假驱动直接给 clickable
    val addCustomerTab = fakeNode(text = "新的客户", resId = "com.tencent.wework:id/ndg", cls = TEXT_VIEW, clickable = true)
    val addCustomerPage = FakeScreen(
        name = "add-customer",
        root = fakeNode(cls = "android.widget.RelativeLayout", clickable = true) { add(addCustomerTab) },
    )
    val requests = FriendRequestsFixture(requesters = requesters, withEmptyHint = withEmptyHint)

    val driver = FakeUiDriver(clock).apply {
        show(home.screen)
        if (withContactsTab) {
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
        }
        if (withNewFriendsEntry) {
            onClick(contacts.screen, contacts.addCustomerEntry!!) { push(addCustomerPage) }
            onClick(addCustomerPage, addCustomerTab) { push(requests.screen) }
        }
        requests.rows.forEach { row ->
            onClick(requests.screen, row.acceptNode) { row.rowNode.detachFromParent() }
        }
    }
}

/** 501 GET_GROUP_INFO 世界（通讯录 → 群聊 → 分页懒加载）。 */
class GroupListWorld(
    /** 群名名单（= 消息列表会话标题；未命名群=成员名串）。 */
    groupNames: List<String> = listOf("成员甲、成员乙、成员丙、成员丁"),
    /** 未命名群聊天页头（「群聊(N)」形态）。 */
    chatHeader: String = "群聊(4)",
    conversationPresent: Boolean = true,
    /** false = 点击会话项不切屏（群头永不出现 → 超时场景）。 */
    chatOpens: Boolean = true,
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    val home = HomeFixture(
        conversations = if (conversationPresent) groupNames + listOf("工作群") else listOf("工作群"),
    )
    val chat = ChatFixture(title = chatHeader)
    val driver = FakeUiDriver(clock).apply {
        show(home.screen)
        if (chatOpens && conversationPresent) {
            groupNames.forEach { name ->
                home.conversationNodes[name]?.let { node ->
                    onClick(home.screen, node) { push(chat.screen) }
                }
            }
        }
    }
}

/** 502 GET_FRIEND_INFO 世界（通讯录联系人分页懒加载）。 */
class FriendListWorld(
    friendPages: List<List<String>> = listOf(
        listOf("张三", "李四", "王五"),
        listOf("赵六"),
    ),
    infiniteScroll: Boolean = false,
    withContactsTab: Boolean = true,
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    val home = HomeFixture(
        conversations = listOf("工作群"),
        withContactsTab = withContactsTab,
    )
    private val pages = friendPages
    private val infinite = infiniteScroll
    private var synthetic = 0
    val contacts = ContactsFixture(
        withNewFriendsEntry = false,
        friendPages = friendPages,
    )

    val driver = FakeUiDriver(clock).apply {
        show(home.screen)
        if (withContactsTab) {
            onClick(home.screen, home.contactsTab!!) { push(contacts.screen) }
        }
        contacts.friendList?.let { list ->
            onScrollResult(contacts.screen, list) {
                if (infinite) {
                    synthetic++
                    contacts.appendNamedFriend("滚动测试好友-$synthetic")
                    true
                } else {
                    contacts.appendNextFriendPage()
                }
            }
        }
    }
}

/** 509 GET_LOCAL_FILE 世界（纯文件面，无界面导航；文件表 + 默认日志路径）。 */
class LocalFileWorld(
    files: Map<String, Long> = mapOf(
        "/data/local/tmp/worktool/logs/robot.log" to 4096L,
        "/sdcard/Download/手册.pdf" to 1_048_576L,
    ),
    defaultLogPath: String? = "/data/local/tmp/worktool/logs/robot.log",
) {
    val clock = FakeClock()
    val gate = FakePauseGate()
    val filePort = FakeLocalFiles(files, defaultLogPath)
    val driver = FakeUiDriver(clock)
}
