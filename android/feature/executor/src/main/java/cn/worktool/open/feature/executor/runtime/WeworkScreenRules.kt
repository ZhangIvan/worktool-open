/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package cn.worktool.open.feature.executor.runtime

import cn.worktool.open.core.accessibility.rules.ChainRelation
import cn.worktool.open.core.accessibility.rules.ChainStep
import cn.worktool.open.core.accessibility.rules.MatchSpec
import cn.worktool.open.core.accessibility.rules.RuleConfig
import cn.worktool.open.core.accessibility.rules.RuleConfigException
import cn.worktool.open.core.accessibility.rules.SelectorDef
import cn.worktool.open.core.accessibility.rules.SelectorEngine
import cn.worktool.open.core.accessibility.tree.UiNode

/** 企微界面选择器 ID（执行器引用键；值可被外置规则配置覆盖，docs/01 R1 缓解）。 */
object WeworkSelectorIds {
    /**
     * 会话列表项名称文本（203/207/225 定位目标会话；2026-11-24 真机更正：会话标题
     * TextView `ibi`、时间 `gnv`、预览 `n45`——G5(11-12) 记录的「标题 n45/时间 ibi/
     * 预览 gnv」与实测树角色互换。`ibi` 同时是底部 Tab 标签 ID（零边界）：运行期
     * 定位先走 findByText 精确文本，ID 仅回退且带 text 复核（CommonSteps.openConversation），
     * 误中底栏无副作用）。
     */
    const val CONVERSATION_LIST_CONTAINER = "wework.conversation.list_container"
    const val CONVERSATION_ITEM_NAME = "wework.conversation.item_name"
    /** 会话行预览文本（5.0.13：TextView `n45`，挂在行内 `db3` 分支下——非标题兄弟）。 */
    const val CONVERSATION_ITEM_PREVIEW = "wework.conversation.item_preview"

    /**
     * 主界面底部 Tab 栏容器（G5 校准 2026-11-12，WeCom 5.0.13(84802)：LinearLayout
     * `ibe`，内层 ViewGroup `na2`，四 Tab 标签共用 `ibi` 仅文本可区分——证据
     * CALIB-FINDINGS.md #1）。Tab 定位一律经 [WeworkScreenRules.bottomBarTab]
     * 以本容器限定范围（页面标题与 Tab 同文，如顶栏 o6j「消息」可点）；找不到 =
     * 如实失败，不猜坐标。
     */
    const val BOTTOM_TAB_BAR = "wework.nav.bottom_bar"

    /** 主界面底部「消息」Tab（501 会话定位入口，对齐原版 goHome）。 */
    const val MESSAGE_TAB = "wework.nav.message_tab"

    /** 聊天页标题（校准 2026-11-04：标题栏 TextView `o6j`，text=「群名(N)」）。 */
    const val CHAT_TITLE = "wework.chat.title"

    /**
     * 聊天页右上「更多」入口（校准 2026-11-04：desc=「更多，按钮」，`o70`）。
     * 群设置导航真入口——点标题 `o6j` 真机实测**不进**设置页，须点「更多」。
     */
    const val CHAT_MORE_ENTRY = "wework.chat.more"

    /** 聊天页输入框（校准 2026-11-04：EditText `iu5`；2026-11-15 W7C3b live 复验：真实会话页暴露、可点激活、键盘态 bounds 上移）。 */
    const val CHAT_INPUT = "wework.chat.input"

    /** 聊天页发送按钮（2026-11-15 W7C3b live 校准修正：`iu1` Button text='发送'，click=true——输入非空才显形；
     * 旧校准 `ith` 实为消息文本节点（见 CHAT_MESSAGE_TEXT），作发送钮 0 命中=双轮 live 实证）。 */
    const val CHAT_SEND = "wework.chat.send"

    /** 主界面右上「+」入口（G5 校准 2026-11-12，WeCom 5.0.13(84802)：顶栏 TextView `o70`，clickable）。 */
    const val HOME_CREATE_PLUS = "wework.home.create_plus"

    /** 发起群聊菜单项。 */
    const val INIT_GROUP_MENU = "wework.group.init_menu"

    /** 建群弹窗：群名输入框。 */
    const val GROUP_NAME_INPUT = "wework.group.name_input"

    /** 建群弹窗：完成/创建按钮。 */
    const val GROUP_CREATE_CONFIRM = "wework.group.create_confirm"
    /** 群名编辑页「确定」（2026-11-30 真机：GroupNameEditActivity，TextView o78）。 */
    const val GROUP_NAME_CONFIRM = "wework.group.name_confirm"
    /** 群设置页「群管理」行 → 二级页 GroupManagerActivity 里有「解散群聊」（2026-11-30 真机）。 */
    const val SETTINGS_GROUP_MANAGE_ENTRY = "wework.group.settings.manage_entry"
    /** 群设置页主体 ViewPager pnv（2026-11-30 真机：「群管理」行偶发在首屏之下，需向下滚一次）。 */
    const val SETTINGS_PAGER = "wework.group.settings.pager"
    const val SETTINGS_MEMBER_LIST_PAGE = "wework.group.settings.member_list_page"
    /** 解散确认弹窗：正文「解散群聊后，所有群成员都会被移出群聊」+ 按钮「解散」（不是「确定」）。 */
    const val DIALOG_DISMISS_TEXT = "wework.dialog.dismiss_text"
    const val DIALOG_DISMISS_CONFIRM = "wework.dialog.dismiss_confirm"
    /** 解散后验：聊天页提示「你已解散群聊，所有群成员被移出了群聊」。 */
    const val DISMISSED_NOTICE = "wework.chat.dismissed_notice"
    /** 退群（2026-12-01 真机，非群主）：设置页滚到底「退出群聊」行 → 底部弹层「即将退出群聊“…”」+ 按钮「退出」（不是「确定」）。 */
    const val DIALOG_EXIT_SHEET_TEXT = "wework.dialog.exit_sheet_text"
    const val DIALOG_EXIT_CONFIRM = "wework.dialog.exit_confirm"
    /** 退群后验：聊天页提示含「已退出」。 */
    const val EXITED_NOTICE = "wework.chat.exited_notice"

    /** 群设置：群公告入口。 */
    const val SETTINGS_ANNOUNCEMENT_ENTRY = "wework.group.settings.announcement_entry"

    /** 群公告编辑：输入框。 */
    const val SETTINGS_ANNOUNCEMENT_INPUT = "wework.group.settings.announcement_input"

    /** 群公告编辑：确定按钮。 */
    const val SETTINGS_ANNOUNCEMENT_CONFIRM = "wework.group.settings.announcement_confirm"

    /** 群设置：添加成员入口。 */
    const val SETTINGS_ADD_MEMBER_ENTRY = "wework.group.settings.add_member_entry"

    /** 添加成员（拉人）：确定按钮。 */
    const val SETTINGS_ADD_MEMBER_CONFIRM = "wework.group.settings.add_member_confirm"

    /**
     * 成员详情页「移出群聊」入口（207 踢人步，Wave3 R4 补全）。
     * **NOT_CALIBRATED**：占位默认 text=「移出群聊」（企微群主/管理员成员详情族
     * 语义），未经真机 dump 校准——**live 复验待校准**，真机未命中=如实
     * NODE_NOT_FOUND，不猜坐标；漂移时优先外置规则配置覆盖。
     */
    const val MEMBER_REMOVE_ENTRY = "wework.group.member.remove_entry"

    /**
     * 移出成员确认弹窗「移出」按钮（207 踢人步）。
     * **NOT_CALIBRATED**：占位默认 text=「移出」，**live 复验待校准**（同上）。
     */
    const val MEMBER_REMOVE_CONFIRM = "wework.group.member.remove_confirm"

    /** 成员详情：备注输入框。 */
    const val MEMBER_MARK_INPUT = "wework.group.member.mark_input"

    /** 成员详情：标签输入框。 */
    const val MEMBER_TAG_INPUT = "wework.group.member.tag_input"

    /** 成员详情：确定按钮。 */
    const val MEMBER_MARK_CONFIRM = "wework.group.member.mark_confirm"

    /** 主界面底部「通讯录」Tab。 */
    const val CONTACTS_TAB = "wework.nav.contacts_tab"

    /** 通讯录「新的朋友」入口。 */
    const val NEW_FRIENDS_ENTRY = "wework.contacts.new_friends_entry"
    /** 「添加客户」页里的「搜索手机号添加」行（213 真机 2026-12-03）。 */
    const val ADD_FRIEND_PHONE_SEARCH_ENTRY = "wework.contacts.add_friend_phone_search"
    /** 「添加」页的「新的客户」页签（212 待处理外部联系人申请在这里；真机 2026-12-03）。 */
    const val FRIEND_NEW_CUSTOMERS_TAB = "wework.contacts.friend_new_customers_tab"
    /** 企微风控限制弹窗文案容器（「当前功能暂时被限制…」；真机 2026-12-03 添加外部联系人触发）。 */
    const val WEWORK_RISK_RESTRICTED_NOTICE = "wework.common.risk_restricted_notice"
    /** 「新的客户」列表空态文案（真机 2026-12-03，TextView enz）。 */
    const val FRIEND_REQUEST_EMPTY_HINT = "wework.contacts.friend_request_empty_hint"

    /** 好友请求行「接受」按钮。 */
    const val FRIEND_ACCEPT_BUTTON = "wework.contacts.friend_accept"

    /** 通讯录「群聊」入口（501 群列表导航）。 */
    const val GROUP_CHAT_ENTRY = "wework.contacts.group_chat_entry"

    /** 群聊列表滚动容器（501 分页读取）。 */
    const val GROUP_LIST_CONTAINER = "wework.contacts.group_list_container"

    /** 群聊列表项群名文本（501 分页读取）。 */
    const val GROUP_LIST_ITEM = "wework.contacts.group_list_item"

    /** 通讯录联系人列表滚动容器（校准 2026-11-04：RecyclerView `l_8`；G5 校准 2026-11-12 复核一致）。 */
    const val CONTACTS_LIST_CONTAINER = "wework.contacts.list_container"

    /** 通讯录联系人条目名称文本（校准 2026-11-04：TextView `hlo`；G5 校准 2026-11-12 复核一致——hlo 族稳定锚）。 */
    const val CONTACT_LIST_ITEM = "wework.contacts.contact_item"

    /** 通讯录联系人条目行（G5 校准 2026-11-12，WeCom 5.0.13(84802)：ViewGroup `lqg`，行可点、内层 hlo 名称不可点）。 */
    const val CONTACT_ITEM_ROW = "wework.contacts.contact_row"

    // ---- 对等计划扩展批（docs/10 §B B1~B4）选择器（占位默认同上口径，待真机校准） ----

    /**
     * 聊天页消息气泡内容文本（204/205/226 定位目标消息；定位主径=findByText 精确文本）。
     * 2026-11-15 W7C3b live 校准（chat 页 dump 双证）：`ith` TextView=消息文本节点
     * （click=false / long-clickable=true——226 长按撤回锚）；chat 页 ith×2 实证。
     * 旧占位 `chat_message_text` 从未命中任何实机页面。
     */
    const val CHAT_MESSAGE_TEXT = "wework.chat.message_text"

    /** 聊天页「+」面板入口（208/209 微盘、221 待办入口）。 */
    const val CHAT_PLUS_ENTRY = "wework.chat.plus_entry"

    /** 长按消息菜单「回复」项（204）。 */
    const val CHAT_MENU_REPLY = "wework.chat.menu.reply"
    /** 旧版企微（5.7.x 校准）长按菜单项叫「回复」；5.0.13 真机叫「引用」——主选「引用」，兜底「回复」。 */
    const val CHAT_MENU_REPLY_LEGACY = "wework.chat.menu.reply_legacy"
    /** 聊天页消息列表（真机 ListView j62）：204 引用回复向「更早」翻页找被引用消息。 */
    const val CHAT_MESSAGE_LIST = "wework.chat.message_list"

    /** 长按消息菜单「转发」项（205/227/228）。 */
    const val CHAT_MENU_RELAY = "wework.chat.menu.relay"

    /** 长按消息菜单「撤回」项（226）。 */
    const val CHAT_MENU_RECALL = "wework.chat.menu.recall"

    /** 长按消息菜单「多选」项（227/228 多条勾选）。 */
    const val CHAT_MENU_MULTI_SELECT = "wework.chat.menu.multi_select"

    /** 转发/合并转发接收人搜索输入框。 */
    const val RELAY_PICKER_INPUT = "wework.relay.picker_input"

    /** 转发接收人条目名称文本。 */
    const val RELAY_PICKER_ITEM = "wework.relay.picker_item"

    /** 转发/多选确认（发送）按钮。 */
    const val RELAY_PICKER_CONFIRM = "wework.relay.picker_confirm"

    /**
     * 消息页顶部搜索入口（校准 2026-11-04：纯 desc 节点「搜索，按钮」，`o7a`）。
     * G5 校准 2026-11-12（WeCom 5.0.13(84802)）：本版 dump 中 o7a desc 未入白名单、
     * clickable=false——desc 锚未命中时按**结构定位**兜底（[WeworkScreenRules.topBarSearchEntry]：
     * o6j「消息」标题与 o70「+」之间、纵向跨标题带的顶栏节点；本版实证可点开搜索页）。
     */
    const val HOME_SEARCH_ENTRY = "wework.home.search_entry"

    /** 搜索页输入框（校准 2026-11-04：SearchEditText `m0f`；G5 校准 2026-11-12 复核一致——跨版本稳定）。 */
    const val SEARCH_INPUT = "wework.search.input"

    /**
     * 搜索结果条目名称文本。
     * **NOT_CALIBRATED（G5 2026-11-12）**：本轮脱敏 dump 未捕获结果行 id；openConversation
     * 搜索兜底的结果定位已按**文本=会话名**（findByText）实现，不再依赖本 ID。
     */
    const val SEARCH_RESULT_ITEM = "wework.search.result_item"

    /** 群设置「解散群聊」入口（219）。 */
    const val SETTINGS_DISMISS_ENTRY = "wework.group.settings.dismiss_entry"

    /** 群设置「退出群聊」入口（244）。 */
    const val SETTINGS_EXIT_ENTRY = "wework.group.settings.exit_entry"

    /** 通用确认弹窗「确定」按钮。 */
    const val DIALOG_CONFIRM = "wework.dialog.confirm"

    /** 删除类确认弹窗「删除」按钮（234/236）。 */
    const val DIALOG_DELETE_CONFIRM = "wework.dialog.delete_confirm"

    /** 群设置「群二维码」入口（504）。 */
    const val SETTINGS_GROUP_QRCODE_ENTRY = "wework.group.settings.qrcode_entry"

    /** 群设置页群名标题文本（214/512/515 读真实群名）。 */
    const val SETTINGS_GROUP_NAME_TITLE = "wework.group.settings.name_title"

    /** 群设置「群主」值文本（214/512）。 */
    const val SETTINGS_GROUP_OWNER = "wework.group.settings.owner_value"
    /** 群设置页行值（2026-11-24 真机校准：行容器 > [hm2>nn5>标签] + [lkv>lm8 值]；GroupSettingsRows）。 */
    const val SETTINGS_ROW_VALUE = "wework.group.settings.row_value"

    /** 群成员列表滚动容器（214/512 分页读取）。 */
    const val GROUP_MEMBER_LIST_CONTAINER = "wework.group.member_list_container"

    /** 群成员条目名称文本（214/512 分页读取）。 */
    const val GROUP_MEMBER_LIST_ITEM = "wework.group.member_item"

    /** 群公告当前值文本（214/512 读取）。 */
    const val SETTINGS_ANNOUNCEMENT_VALUE = "wework.group.settings.announcement_value"

    /** 群备注当前值文本（512/515 读取）。 */
    const val SETTINGS_GROUP_REMARK_VALUE = "wework.group.settings.remark_value"

    /** 通讯录「我的客户」入口（507/236）。 */
    const val MY_CUSTOMERS_ENTRY = "wework.contacts.my_customers_entry"

    /** 联系人/成员详情页名称标题（220/213 修改语义）。 */
    const val CONTACT_DETAIL_NAME = "wework.contacts.detail_name"

    /** 联系人详情页「添加好友」按钮（220）。 */
    const val CONTACT_ADD_FRIEND_BUTTON = "wework.contacts.add_friend_button"

    /** 联系人详情页「…」更多菜单入口（234）。 */
    const val CONTACT_DETAIL_MORE = "wework.contacts.detail_more"

    /** 联系人详情菜单「删除」项（234）。 */
    const val CONTACT_DELETE_ENTRY = "wework.contacts.delete_entry"

    /** 联系人详情备注输入框（213 修改语义）。 */
    const val CONTACT_MARK_INPUT = "wework.contacts.mark_input"

    /** 联系人详情确定按钮（213 修改语义）。 */
    const val CONTACT_MARK_CONFIRM = "wework.contacts.mark_confirm"

    /** 通讯录「添加朋友」入口（213 添加语义）。 */
    const val ADD_FRIEND_ENTRY = "wework.contacts.add_friend_entry"

    /** 添加朋友「发送申请」按钮（213）。 */
    const val ADD_FRIEND_SEND_BUTTON = "wework.contacts.add_friend_send"

    /** 主界面底部「工作台」Tab（222/511 入口）。 */
    const val WORKBENCH_TAB = "wework.nav.workbench_tab"

    /**
     * 工作台页的纵向懒加载列表（222/511 入口查找前可滚动）。2026-12-02 真机（RIG78 / 企微 5.0.13）：
     * RecyclerView l_8 [0,227][1080,2201]；顶部「AI 开放能力升级」横幅出现时「日程」入口被挤到折叠区，
     * 懒加载列表里折叠区条目**不在无障碍树中**——必须先有界滚动再找入口。
     */
    const val WORKBENCH_LIST = "wework.nav.workbench_list"

    /** 工作台「打卡」入口（222）。 */
    const val CLOCK_ENTRY = "wework.workbench.clock_entry"

    /** 打卡页「上班打卡/下班打卡」按钮（222）。 */
    const val CLOCK_ACTION_BUTTON = "wework.clock.action_button"

    /**
     * 工作台「日程」入口（511）。
     * **2026-12-02 真机校准（Redmi K30 / 企微 5.0.13(84802)，证据
     * local-private/evidence/2026-12-02/511-calendar/{facts,calendar-structure}.json）**：
     * 工作台日程入口标签是「日程」（TextView mid1Txt，本身不可点，可点祖先=外层
     * ViewGroup）；整个工作台**没有「日历」文本**——此前占位 text="日历" 恒不命中，
     * 是 pA 批 511 回执 201001「未找到日历入口」的根因。2026-11-05 的
     * 「未认证企业无日历入口」观察据此更正。
     */
    const val CALENDAR_ENTRY = "wework.workbench.calendar_entry"

    /** 日历页标题「yyyy年M月」（511 页面身份锚点，2026-12-02 真机：TextView o64）。 */
    const val CALENDAR_PAGE_TITLE = "wework.calendar.page_title"

    /**
     * 日历月网格（511 日期格定位，2026-12-02 真机：GridView l_8）。子节点=日期格
     * RelativeLayout（可点），content-desc=日号（"2"）；**每月 1 号那格 desc 为「12月」**，
     * 前月尾巴格（"29"、"30"）也在网格里——定位须以「M月」格为起点按序数取，不能按 desc 全局找。
     * 网格可滚动（第五行折叠），27 日以后需先滚一屏。
     */
    const val CALENDAR_MONTH_GRID = "wework.calendar.month_grid"

    /**
     * 网格下方的选中日期头部容器（511 落点校验，2026-12-02 真机：RelativeLayout drx；
     * 内含 TextView mme「12月2日 周三 (今天)」）。点击日期格后必须核对该文本含「M月D日」，
     * 否则视为没落在日历页（真机实证：点「12」格曾被企微拉起 AiAssistantSceneMessageListActivity）。
     */
    const val CALENDAR_DAY_HEADER = "wework.calendar.day_header"

    /**
     * 日历当日列表条目标题文本（511）。2026-12-02 晚真机（自建测试日程「WT-511-自测」后的真实行，
     * 证据 local-private/evidence/2026-12-02/511-calendar/{mrow,mdetail}.xml）：真实行 = 可点 LinearLayout
     * ＞ 时间列（mxj 开始 / er2 结束）+ 色条 b35 + LinearLayout dzu ＞ **TextView n5g 标题**。
     * 空态提示行是另一种形态（RelativeLayout ＞ TextView mme「预定会议...」，点击打开 CalendarCreateActivity
     * 新建表单）——用 n5g 只会采到真实行；执行器另按文本把提示行识别为空态、绝不点击。
     */
    const val MEETING_LIST_ITEM = "wework.calendar.meeting_item"

    /**
     * 空态提示行文本（511）。2026-12-02 晚真机：RelativeLayout ＞ TextView mme「预定会议...」，点它打开
     * CalendarCreateActivity（可写表单）。只用来**确认**「无会议」（提示行在场=列表已渲染且为空），
     * 绝不点击；没有它也没有真实行 = 列表未渲染/形态未知，不能判为无会议。
     */
    const val MEETING_LIST_EMPTY_HINT = "wework.calendar.meeting_empty_hint"

    /**
     * 日历当日列表区域（511 分页读取与滚动）。2026-12-02 晚真机：ViewPager lwz（androidx.viewpager.widget.ViewPager，
     * 可滚动=横向翻到**次日**）内每页一个 RecyclerView（同边界）。采集与滚动都必须限定在**第 0 页（当天）的 RecyclerView**：
     * 容器选择器 = lwz → CHILD index 0；直接滚 ViewPager 会把列表翻到次日、后续详情定位点错页。
     */
    const val CALENDAR_MEETING_LIST_CONTAINER = "wework.calendar.meeting_list_container"

    /**
     * 日历 ViewPager 本体（511 空态确认用）：lwz（androidx.viewpager.widget.ViewPager）。空态结论前要核对
     * 「其它页是否出现真实行」——ViewPager 子节点顺序不是「第 0 页=当天」的保证（2026-12-02 晚真机：有会议日被读成空日）。
     */
    const val CALENDAR_PAGER = "wework.calendar.pager"

    /**
     * 会议/日程详情「预定时间」文本（511 详情页锚点：详情未渲染完不读字段）。2026-12-02 晚真机
     * （CalendarEventDetailActivity）：TextView nqf，例「12月2日 周三 (今天) 下午 8:00 - 9:00」。
     */
    const val MEETING_DETAIL_SCHEDULED_TIME = "wework.calendar.meeting_detail_scheduled_time"

    /**
     * 会议详情「实际时间」值文本（511；未开始的会议/日程页面无此字段 → 如实空串）。
     * 2026-12-02 晚真机的日程详情页没有该字段，resourceId 仍为占位（永不命中=如实空串）；会议形态待样本。
     */
    const val MEETING_DETAIL_ACTUAL_TIME = "wework.calendar.meeting_detail_actual_time"

    /**
     * 会议/日程详情「组织人」值文本（511）。2026-12-02 晚真机：行 RelativeLayout bz9 ＞ TextView bza「组织人」
     * + 兄弟 RelativeLayout bz8 ＞ [ImageView 头像, TextView dka 名字]——按「组织人」标签 → 兄弟 +1 → 子节点 1 定位。
     */
    const val MEETING_DETAIL_ORGANIZER = "wework.calendar.meeting_detail_organizer"

    /** 消息页左上抽屉（企业列表）入口（223/506）。 */
    const val DRAWER_ENTRY = "wework.home.drawer_entry"

    /** 抽屉企业条目名称文本（223/506）。 */
    const val CORP_LIST_ITEM = "wework.drawer.corp_item"
    /** 企业列表容器（5.0.13 抽屉：d88 > 行 dfi > 企业名 ick + 勾选 ImageView；无「我的企业」标题）。 */
    const val CORP_LIST_CONTAINER = "wework.drawer.corp_list_container"

    /** 消息页当前企业名文本（223 切换后校验）。 */
    const val HOME_CORP_NAME = "wework.home.corp_name"

    /** 主界面底部「我」Tab（237/503 入口）。 */
    const val ME_TAB = "wework.nav.me_tab"

    /** 「我」页「设置」入口（237）。 */
    const val SETTINGS_ENTRY = "wework.me.settings_entry"

    /** 设置「存储空间」入口（237）。 */
    const val STORAGE_ENTRY = "wework.settings.storage_entry"

    /** 存储空间「清理」按钮（237）。 */
    const val CLEAN_STORAGE_BUTTON = "wework.settings.clean_button"

    /** 聊天「+」面板「微盘」入口（208/209）。 */
    const val MICRO_DISK_ENTRY = "wework.chat.micro_disk_entry"

    /** 微盘搜索输入框（208/209）。 */
    const val MICRO_DISK_SEARCH_INPUT = "wework.micro_disk.search_input"

    /** 微盘文件/图片条目名称文本（208/209）。 */
    const val MICRO_DISK_ITEM = "wework.micro_disk.item_name"

    /** 微盘「发送」按钮（208/209）。 */
    const val MICRO_DISK_SEND_BUTTON = "wework.micro_disk.send"

    /** 收款金额输入框（235 发起收款表单）。 */
    const val RECOMMEND_AMOUNT_INPUT = "wework.recommend.amount_input"

    /** 收款表单「发起收款」按钮（235）。 */
    const val RECOMMEND_COLLECT_CONFIRM = "wework.recommend.collect_confirm"

    /** 推荐表单「发送」按钮（235 名片/图册）。 */
    const val RECOMMEND_SEND_BUTTON = "wework.recommend.send"

    /** 聊天「+」面板「待办」入口（221）。 */
    const val CHAT_TODO_ENTRY = "wework.chat.todo_entry"

    /** 待办内容输入框（221）。 */
    const val TODO_CONTENT_INPUT = "wework.todo.content_input"

    /** 待办「添加」按钮（221）。 */
    const val TODO_SUBMIT = "wework.todo.submit"

    /** 群管理「群看板」入口（240）。 */
    const val GROUP_BOARD_ENTRY = "wework.group.board_entry"

    /** 群看板「添加」按钮（240）。 */
    const val GROUP_BOARD_ADD = "wework.group.board_add"

    /** 群看板网页链接输入框（240）。 */
    const val BOARD_URL_INPUT = "wework.board.url_input"

    /** 群看板「确定」按钮（240）。 */
    const val BOARD_SUBMIT = "wework.board.submit"

    /** 「+」菜单/工作台「扫一扫」入口（233）。 */
    const val SCAN_ENTRY = "wework.home.scan_entry"

    /** 扫一扫「相册」入口（233）。 */
    const val SCAN_ALBUM_ENTRY = "wework.scan.album_entry"

    /**
     * 扫一扫相册选图网格容器（233 选图步，W4Q6 补）：容器+首图（最近一张）模式
     * 对齐 501/507 已校准容器族；**占位默认未真机校准，live 复验待校准**——
     * 漂移时优先外置规则配置覆盖。
     */
    const val SCAN_ALBUM_GRID_CONTAINER = "wework.scan.album_grid_container"

    /**
     * 扫一扫相册网格最近一张图片条目（233 选图步，W4Q6 补；首图=最近，同 243
     * 「相册第一张」假设）：**占位默认未真机校准，live 复验待校准**。
     */
    const val SCAN_ALBUM_RECENT_IMAGE = "wework.scan.album_recent_image"

    /** 扫码结果「加入群聊」按钮（233/243）。 */
    const val SCAN_JOIN_BUTTON = "wework.scan.join_button"

    /** 工作台「客户群」入口（239）。 */
    const val CUSTOMER_GROUP_ENTRY = "wework.workbench.customer_group_entry"

    /** 群活码新建群名输入框（239）。 */
    const val LIVE_QR_NAME_INPUT = "wework.live_qr.name_input"

    /** 群活码生成确认按钮（239）。 */
    const val LIVE_QR_CONFIRM = "wework.live_qr.confirm"

    /** 群活码「保存到相册」按钮（239）。 */
    const val LIVE_QR_SAVE_BUTTON = "wework.live_qr.save"

    /** 多选后「逐条转发」模式按钮（227）。 */
    const val RELAY_MODE_SEQUENCE = "wework.chat.menu.relay_sequence"

    /** 多选后「合并转发」模式按钮（228）。 */
    const val RELAY_MODE_MERGE = "wework.chat.menu.relay_merge"

    /** 聊天「+」面板「文件」入口（218）。 */
    const val CHAT_FILE_ENTRY = "wework.chat.file_entry"

    /** 文件选择器条目名称文本（218）。 */
    const val FILE_PICKER_ITEM = "wework.file.picker_item"

    /** 「我」页姓名文本（503）。 */
    const val ME_NAME = "wework.me.name"

    /** 「我」页企业名文本（503）。 */
    const val ME_CORP = "wework.me.corp"

    /** 「我的客户」列表滚动容器（507）。 */
    const val MY_CUSTOMERS_LIST_CONTAINER = "wework.contacts.my_customers_container"

    /** 「我的客户」条目名称文本（507）。 */
    const val MY_CUSTOMERS_LIST_ITEM = "wework.contacts.my_customer_item"

    /** 群二维码内容文本（504/239）。 */
    const val GROUP_QRCODE_CONTENT = "wework.group.qrcode_content"
}

/**
 * 企微界面规则（T3.1）：选择器解析门面，**复用** core:accessibility 的
 * [SelectorEngine]/[MatchSpec]/[SelectorDef]（T2.4 交付），不另造匹配引擎。
 *
 * 选择器来源优先级：外置 [RuleConfig]（企微改版只改配置不改代码，R1）→
 * [DEFAULTS] 内置默认值。核心导航/聊天/搜索/通讯录族已于 2026-11-04 按真机
 * D1 dump 校准（证据：local-private/evidence/session21/uitree-*.xml，企微
 * 当前版本混淆短 ID 实测）；未校准条目仍为占位并在注释登记 NOT_CALIBRATED，
 * 真机未命中时如实失败，不虚构成功。
 */
class WeworkScreenRules(private val config: RuleConfig? = null) {

    private val engine = SelectorEngine()

    /** Null rejects ambiguous chain steps or incomplete bounded traversal. */
    fun findAllUniqueChains(root: UiNode, selectorId: String): List<UiNode>? =
        engine.resolveAllUniqueChains(root, def(selectorId))

    /** 按选择器 ID 解析定义（配置缺失该 ID 且无默认 = 规则错误，fail-fast）。 */
    fun def(id: String): SelectorDef =
        config?.selector(id) ?: DEFAULTS[id]
        ?: throw RuleConfigException("选择器 id='$id' 无定义（配置与内置默认均缺失）")

    /** 第一个命中节点；界面树中不存在返回 null。 */
    fun find(root: UiNode, selectorId: String): UiNode? =
        engine.resolveFirst(root, def(selectorId))

    /** 全部命中节点（多目标步骤用，如批量通过好友）。 */
    fun findAll(root: UiNode, selectorId: String): List<UiNode> =
        engine.resolveAll(root, def(selectorId))

    /** 动态精确文本匹配（会话名/成员名等运行期目标）。 */
    fun findByText(root: UiNode, text: String): UiNode? =
        engine.resolveFirst(
            root,
            SelectorDef(
                id = "dynamic.text=$text",
                match = MatchSpec(text = text, className = TEXT_VIEW),
            ),
        )

    /** 动态精确文本匹配的全命中形态（唯一性判定/结果行文本定位）。 */
    fun findAllByText(root: UiNode, text: String): List<UiNode> =
        engine.resolveAll(
            root,
            SelectorDef(
                id = "dynamic.text=$text",
                match = MatchSpec(text = text, className = TEXT_VIEW),
            ),
        )

    /** 动态子串文本匹配的全部命中（226 撤回提示计数：新提示 = 条数比长按前多）。 */
    fun findAllTextContains(root: UiNode, contains: String): List<UiNode> =
        engine.resolveAll(
            root,
            SelectorDef(
                id = "dynamic.textContains=$contains",
                match = MatchSpec(textContains = contains, className = TEXT_VIEW),
            ),
        )

    /** 动态子串文本匹配（发送后消息上屏校验）。 */
    fun findTextContains(root: UiNode, contains: String): UiNode? =
        engine.resolveFirst(
            root,
            SelectorDef(
                id = "dynamic.textContains=$contains",
                match = MatchSpec(textContains = contains, className = TEXT_VIEW),
            ),
        )

    /**
     * 底部 Tab 栏范围限定的 Tab 定位（G5 校准 2026-11-12，WeCom 5.0.13(84802)）：
     * 四 Tab 标签共用 `ibi` 仅文本可区分，且页面标题与 Tab 同文（消息页顶栏 o6j
     * 「消息」自身 clickable）——纯文本匹配会先序误中标题。本方法以底栏容器
     * （[WeworkSelectorIds.BOTTOM_TAB_BAR]）限定查找范围，容器内仍用既有
     * MatchSpec 文本匹配；容器或文本缺失 = 空（调用方如实 NODE_NOT_FOUND，
     * 不猜坐标、不放宽范围）。
     */
    fun bottomBarTabs(root: UiNode, tabSelectorId: String): List<UiNode> {
        val bar = find(root, WeworkSelectorIds.BOTTOM_TAB_BAR) ?: return emptyList()
        return findAll(bar, tabSelectorId)
    }

    /** [bottomBarTabs] 的首个命中形态（单 Tab 导航步）。 */
    fun bottomBarTab(root: UiNode, tabSelectorId: String): UiNode? =
        bottomBarTabs(root, tabSelectorId).firstOrNull()

    /**
     * 消息页顶栏搜索入口的结构定位（G5 校准 2026-11-12，WeCom 5.0.13(84802)）：
     * 本版 o7a desc 未入白名单且 clickable=false（desc 锚不可用），实证可点开
     * 搜索页的节点 = **o6j「消息」标题与 o70「+」之间、纵向覆盖标题带的顶栏节点**
     * （几何关系全部相对两锚点推得，无硬编码坐标；横幅浮层节点因纵向不覆盖标题
     * 带/横向越界被排除）。非唯一命中或锚点缺失 = null（如实失败）。
     */
    fun topBarSearchEntry(root: UiNode): UiNode? {
        val title = find(root, WeworkSelectorIds.CHAT_TITLE) ?: return null
        val plus = find(root, WeworkSelectorIds.HOME_CREATE_PLUS) ?: return null
        val titleBox = title.bounds
        val plusBox = plus.bounds
        if (titleBox.isEmpty || plusBox.isEmpty) return null
        val candidates = mutableListOf<UiNode>()
        fun visit(node: UiNode) {
            if (node !== title && node !== plus) {
                val box = node.bounds
                if (!box.isEmpty &&
                    box.top <= titleBox.top && box.bottom >= titleBox.bottom && // 纵向覆盖标题带
                    box.left >= titleBox.right && box.right <= plusBox.left      // 横向严格介于两锚之间
                ) {
                    candidates += node
                }
            }
            for (index in 0 until node.childCount) {
                node.childAt(index)?.let { visit(it) }
            }
        }
        visit(root)
        return candidates.singleOrNull()
    }

    companion object {
        private const val TEXT_VIEW = "android.widget.TextView"
        private const val EDIT_TEXT = "android.widget.EditText"
        private const val VIEW_GROUP_PLACEHOLDER = "android.view.ViewGroup"

        /** 内置占位默认（与 fixtures 假节点树对齐；真机校准后由配置覆盖）。 */
        val DEFAULTS: Map<String, SelectorDef> = mapOf(
            // ---- 真机校准批（2026-11-04 D1 dump，企微当前版本实测；混淆短 ID 随版本
            // 可能漂移——漂移时优先用外置规则配置覆盖，其次改此处并附新 dump 证据）----
            // Historical session21 home dumps: unique db5 RecyclerView; not scrollability.
            WeworkSelectorIds.CONVERSATION_LIST_CONTAINER to sel(
                resourceId = "com.tencent.wework:id/db5",
                className = "androidx.recyclerview.widget.RecyclerView",
            ),
            // 2026-11-24 真机校准更正（RIG78 / 5.0.13(84802)，uitree 逐行核对 7 行一致）：
            // 会话标题 = TextView ibi、时间 = gnv、预览 = n45——G5 记录的「标题 n45」把
            // 预览行 id 误记为标题，致 512/515/214 唯一匹配路径恒不命中（501 走 findByText
            // 不受影响）。ibi 同时是底栏 Tab 标签 id（零边界）：列表内匹配受 db5 容器限定，
            // 全树匹配一律带 text 复核（openConversation/RecentListScope 既有纪律）。
            WeworkSelectorIds.CONVERSATION_ITEM_NAME to sel(
                resourceId = "com.tencent.wework:id/ibi",
                className = TEXT_VIEW,
            ),
            // 2026-11-25 真机校准（uitree-true-closed-home-1125.xml 7 行核对）：行=无 id RelativeLayout
            // （db5 直接子节点）> [dan LinearLayout > (ibi 标题, dai View)] + [dan RelativeLayout >
            // dau > (gnv 时间…)] + [db3 LinearLayout > n45 预览]。标题父节点只有标题一个文本子节点
            // → 283 的「预览=标题兄弟」判定对每条会话恒空、零事件空过成功（审计发现）。
            WeworkSelectorIds.CONVERSATION_ITEM_PREVIEW to sel(
                resourceId = "com.tencent.wework:id/n45",
                className = TEXT_VIEW,
            ),
            // G5 校准 2026-11-12（WeCom 5.0.13(84802)）：底栏容器 ibe（LinearLayout）；
            // 四 Tab 标签共用 ibi 仅文本可区分，页面标题与 Tab 同文（顶栏 o6j「消息」
            // 可点）——Tab 定位经 WeworkScreenRules.bottomBarTab 以容器限定范围。
            WeworkSelectorIds.BOTTOM_TAB_BAR to sel(
                resourceId = "com.tencent.wework:id/ibe",
                className = "android.widget.LinearLayout",
            ),
            WeworkSelectorIds.MESSAGE_TAB to sel(
                text = "消息",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CHAT_TITLE to sel(
                resourceId = "com.tencent.wework:id/o6j",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CHAT_MORE_ENTRY to sel(
                contentDesc = "更多，按钮",
            ),
            WeworkSelectorIds.CHAT_INPUT to sel(
                resourceId = "com.tencent.wework:id/iu5",
                className = EDIT_TEXT,
            ),
            // 2026-11-15 W7C3b live 校准：iu1=发送按钮（Button text='发送'，输入非空显形）；
            // ith=消息文本（另见 CHAT_MESSAGE_TEXT），旧归发送钮系误校准。
            WeworkSelectorIds.CHAT_SEND to sel(
                resourceId = "com.tencent.wework:id/iu1",
                className = "android.widget.Button",
            ),
            WeworkSelectorIds.HOME_CREATE_PLUS to sel(
                resourceId = "com.tencent.wework:id/o70",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.INIT_GROUP_MENU to sel(
                text = "发起群聊",
                className = TEXT_VIEW,
            ),
            // 2026-11-30 真机：群名编辑页 EditText fuz
            WeworkSelectorIds.GROUP_NAME_INPUT to sel(
                resourceId = "com.tencent.wework:id/fuz",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.GROUP_NAME_CONFIRM to sel(text = "确定", className = TEXT_VIEW),
            WeworkSelectorIds.SETTINGS_GROUP_MANAGE_ENTRY to sel(text = "群管理", className = TEXT_VIEW),
            WeworkSelectorIds.SETTINGS_PAGER to sel(
                resourceId = "com.tencent.wework:id/pnv",
                className = "android.view.View",
            ),
            WeworkSelectorIds.SETTINGS_MEMBER_LIST_PAGE to sel(
                resourceId = "com.tencent.wework:id/l_8",
                className = "androidx.recyclerview.widget.RecyclerView",
            ),
            WeworkSelectorIds.DIALOG_DISMISS_TEXT to SelectorDef(
                id = WeworkSelectorIds.DIALOG_DISMISS_TEXT,
                match = MatchSpec(textContains = "解散群聊后", className = TEXT_VIEW),
            ),
            WeworkSelectorIds.DIALOG_DISMISS_CONFIRM to sel(text = "解散", className = TEXT_VIEW),
            WeworkSelectorIds.DISMISSED_NOTICE to SelectorDef(
                id = WeworkSelectorIds.DISMISSED_NOTICE,
                match = MatchSpec(textContains = "你已解散群聊", className = TEXT_VIEW),
            ),
            WeworkSelectorIds.GROUP_CREATE_CONFIRM to sel(
                resourceId = "com.tencent.wework:id/group_create_confirm",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_ENTRY to sel(
                text = "群公告",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_INPUT to sel(
                resourceId = "com.tencent.wework:id/announcement_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_CONFIRM to sel(
                resourceId = "com.tencent.wework:id/announcement_confirm",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.SETTINGS_ADD_MEMBER_ENTRY to sel(
                text = "添加成员",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.SETTINGS_ADD_MEMBER_CONFIRM to sel(
                resourceId = "com.tencent.wework:id/member_add_confirm",
                className = TEXT_VIEW,
            ),
            // 207 踢人族（Wave3 R4 占位默认，NOT_CALIBRATED——live 复验待校准；
            // 与 fixtures 假节点树对齐，真机校准后由外置规则配置覆盖）。
            WeworkSelectorIds.MEMBER_REMOVE_ENTRY to sel(text = "移出群聊", className = TEXT_VIEW),
            WeworkSelectorIds.MEMBER_REMOVE_CONFIRM to sel(text = "移出", className = TEXT_VIEW),
            // 2026-11-30 真机校准：备注二级页 ContactRemarkColleagueEditActivity 的备注框是 EditText d67（预填显示名）
            WeworkSelectorIds.MEMBER_MARK_INPUT to sel(
                resourceId = "com.tencent.wework:id/d67",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.MEMBER_TAG_INPUT to sel(
                resourceId = "com.tencent.wework:id/member_tag_input",
                className = EDIT_TEXT,
            ),
            // 真机：备注页右上角「保存」（TextView o70）
            WeworkSelectorIds.MEMBER_MARK_CONFIRM to sel(text = "保存", className = TEXT_VIEW),
            WeworkSelectorIds.CONTACTS_TAB to sel(
                text = "通讯录",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.NEW_FRIENDS_ENTRY to sel(
                text = "新的朋友",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.FRIEND_ACCEPT_BUTTON to sel(
                text = "接受",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.GROUP_CHAT_ENTRY to sel(
                text = "群聊",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.GROUP_LIST_CONTAINER to sel(
                resourceId = "com.tencent.wework:id/group_list_container",
                className = VIEW_GROUP_PLACEHOLDER,
            ),
            WeworkSelectorIds.GROUP_LIST_ITEM to sel(
                resourceId = "com.tencent.wework:id/group_list_item_name",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CONTACTS_LIST_CONTAINER to sel(
                resourceId = "com.tencent.wework:id/l_8",
            ),
            WeworkSelectorIds.CONTACT_LIST_ITEM to sel(
                resourceId = "com.tencent.wework:id/hlo",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CONTACT_ITEM_ROW to sel(
                resourceId = "com.tencent.wework:id/lqg",
                className = VIEW_GROUP_PLACEHOLDER,
            ),
            // 2026-11-15 W7C3b live 校准：ith=消息文本节点（long-clickable，226 长按锚）。
            WeworkSelectorIds.CHAT_MESSAGE_TEXT to sel(
                resourceId = "com.tencent.wework:id/ith",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CHAT_PLUS_ENTRY to sel(text = "+"),
            // 2026-11-30 真机（企微 5.0.13）：入向消息长按菜单 = 复制/转发/引用/添加至/新建文档/多选/问大圆/置顶/翻译/准确/不准确/删除
            WeworkSelectorIds.CHAT_MENU_REPLY to sel(text = "引用", className = TEXT_VIEW),
            WeworkSelectorIds.CHAT_MENU_REPLY_LEGACY to sel(text = "回复", className = TEXT_VIEW),
            WeworkSelectorIds.CHAT_MESSAGE_LIST to sel(
                resourceId = "com.tencent.wework:id/j62",
                className = "android.widget.ListView",
            ),
            WeworkSelectorIds.CHAT_MENU_RELAY to sel(text = "转发", className = TEXT_VIEW),
            WeworkSelectorIds.CHAT_MENU_RECALL to sel(text = "撤回", className = TEXT_VIEW),
            WeworkSelectorIds.CHAT_MENU_MULTI_SELECT to sel(text = "多选", className = TEXT_VIEW),
            WeworkSelectorIds.RELAY_PICKER_INPUT to sel(
                resourceId = "com.tencent.wework:id/relay_picker_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.RELAY_PICKER_ITEM to sel(
                resourceId = "com.tencent.wework:id/relay_picker_item_name",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.RELAY_PICKER_CONFIRM to sel(
                resourceId = "com.tencent.wework:id/relay_picker_confirm",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.HOME_SEARCH_ENTRY to sel(
                contentDesc = "搜索，按钮",
            ),
            WeworkSelectorIds.SEARCH_INPUT to sel(
                resourceId = "com.tencent.wework:id/m0f",
            ),
            // 2026-12-03 真机（RIG78/5.0.13，「添加客户」→「搜索手机号添加」→输入后的结果行）：
            // 可点行是 RelativeLayout lqs，文字子节点无 id（「网络查找手机/邮箱：<号码>」）；按容器 id 取。
            WeworkSelectorIds.SEARCH_RESULT_ITEM to sel(
                resourceId = "com.tencent.wework:id/lqs",
                className = "android.widget.RelativeLayout",
            ),
            WeworkSelectorIds.SETTINGS_DISMISS_ENTRY to sel(text = "解散群聊", className = TEXT_VIEW),
            WeworkSelectorIds.SETTINGS_EXIT_ENTRY to sel(text = "退出群聊", className = TEXT_VIEW),
            WeworkSelectorIds.DIALOG_EXIT_SHEET_TEXT to SelectorDef(
                id = WeworkSelectorIds.DIALOG_EXIT_SHEET_TEXT,
                match = MatchSpec(textContains = "即将退出群聊", className = TEXT_VIEW),
            ),
            WeworkSelectorIds.DIALOG_EXIT_CONFIRM to sel(text = "退出", className = TEXT_VIEW),
            WeworkSelectorIds.EXITED_NOTICE to SelectorDef(
                id = WeworkSelectorIds.EXITED_NOTICE,
                match = MatchSpec(textContains = "已退出", className = TEXT_VIEW),
            ),
            WeworkSelectorIds.DIALOG_CONFIRM to sel(text = "确定", className = TEXT_VIEW),
            WeworkSelectorIds.DIALOG_DELETE_CONFIRM to sel(text = "删除", className = TEXT_VIEW),
            WeworkSelectorIds.SETTINGS_GROUP_QRCODE_ENTRY to sel(text = "群二维码", className = TEXT_VIEW),
            // 群设置页行结构（校准 2026-11-04）：行标签=hn1、行值=lm8（「群聊名称」行的
            // 值节点=真实群名；lm8 为多行复用值 ID，必须以行标签锚定 + sibling 取值）。
            WeworkSelectorIds.SETTINGS_GROUP_NAME_TITLE to sel(
                text = "群聊名称",
                className = TEXT_VIEW,
                chain = listOf(
                    ChainStep(
                        relation = ChainRelation.SIBLING,
                        match = MatchSpec(resourceId = "com.tencent.wework:id/lm8"),
                    ),
                ),
            ),
            WeworkSelectorIds.SETTINGS_ROW_VALUE to sel(
                resourceId = "com.tencent.wework:id/lm8",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.SETTINGS_GROUP_OWNER to sel(
                resourceId = "com.tencent.wework:id/group_owner_value",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.GROUP_MEMBER_LIST_CONTAINER to sel(
                resourceId = "com.tencent.wework:id/group_member_list_container",
                className = VIEW_GROUP_PLACEHOLDER,
            ),
            WeworkSelectorIds.GROUP_MEMBER_LIST_ITEM to sel(
                resourceId = "com.tencent.wework:id/group_member_item",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.SETTINGS_ANNOUNCEMENT_VALUE to sel(
                resourceId = "com.tencent.wework:id/group_announcement_value",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.SETTINGS_GROUP_REMARK_VALUE to sel(
                resourceId = "com.tencent.wework:id/group_remark_value",
                className = TEXT_VIEW,
            ),
            // 2026-11-12 G5R live 修正：text-only 匹配命中区块标题（无 id 不可点且无最近可点祖先）；
            // 真入口=可点行容器内的 mid1Txt（真机取证 g4-evidence/CALIB-STRUCTURES contacts 屏）。
            WeworkSelectorIds.MY_CUSTOMERS_ENTRY to sel(
                resourceId = "com.tencent.wework:id/mid1Txt",
                text = "我的客户",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CONTACT_DETAIL_NAME to sel(
                resourceId = "com.tencent.wework:id/contact_detail_name",
                className = TEXT_VIEW,
            ),
            // 2026-12-03 真机：外部群成员资料页底部按钮是「添加为联系人」（TextView bs7），不是「添加好友」
            WeworkSelectorIds.CONTACT_ADD_FRIEND_BUTTON to sel(
                resourceId = "com.tencent.wework:id/bs7",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CONTACT_DETAIL_MORE to sel(
                resourceId = "com.tencent.wework:id/contact_detail_more",
            ),
            WeworkSelectorIds.CONTACT_DELETE_ENTRY to sel(text = "删除", className = TEXT_VIEW),
            WeworkSelectorIds.CONTACT_MARK_INPUT to sel(
                resourceId = "com.tencent.wework:id/contact_mark_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.CONTACT_MARK_CONFIRM to sel(
                resourceId = "com.tencent.wework:id/contact_mark_confirm",
                className = TEXT_VIEW,
            ),
            // 2026-12-03 真机：通讯录页入口是「添加客户」（富行 lqg 内 TextView mid1Txt，右侧 rightTxt「支持加微信」）
            WeworkSelectorIds.ADD_FRIEND_ENTRY to sel(text = "添加客户", className = TEXT_VIEW),
            WeworkSelectorIds.ADD_FRIEND_SEND_BUTTON to sel(text = "发送", className = TEXT_VIEW),
            WeworkSelectorIds.ADD_FRIEND_PHONE_SEARCH_ENTRY to sel(text = "搜索手机号添加", className = TEXT_VIEW),
            WeworkSelectorIds.FRIEND_NEW_CUSTOMERS_TAB to sel(text = "新的客户", className = TEXT_VIEW),
            WeworkSelectorIds.WEWORK_RISK_RESTRICTED_NOTICE to sel(
                resourceId = "com.tencent.wework:id/dnb",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.FRIEND_REQUEST_EMPTY_HINT to sel(
                text = "新的客户添加申请将在此展示",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.WORKBENCH_TAB to sel(text = "工作台", className = TEXT_VIEW),
            WeworkSelectorIds.WORKBENCH_LIST to sel(
                resourceId = "com.tencent.wework:id/l_8",
                className = "androidx.recyclerview.widget.RecyclerView",
            ),
            WeworkSelectorIds.CLOCK_ENTRY to sel(text = "打卡", className = TEXT_VIEW),
            // 2026-12-03 真机取证（RIG78，AttendanceActivity2）：打卡按钮是可点 RelativeLayout cdh，内含 TextView cdo
            // 「上班打卡」+ 时间 + cdp「请09:00前打卡」；定位关时页顶 oe 是「定位失败」且点按钮无响应；定位开后 oe=「当前打卡位置」，
            // 点按钮弹底部指引页「你已体验手机打卡」。入口：本企业工作台网格无「打卡」，走全局搜索「工作台应用 › 打卡」(mid1Txt)。
            WeworkSelectorIds.CLOCK_ACTION_BUTTON to sel(
                resourceId = "com.tencent.wework:id/cdh",
                className = "android.widget.RelativeLayout",
            ),
            // 2026-12-02 真机校准（Redmi K30 / 企微 5.0.13(84802)，证据
            // local-private/evidence/2026-12-02/511-calendar/）：工作台入口标签「日程」；
            // 日历页标题 o64；月网格 GridView l_8；选中日期头部 drx；当日列表 ViewPager lwz；条目文本 mme。
            WeworkSelectorIds.CALENDAR_ENTRY to sel(text = "日程", className = TEXT_VIEW),
            WeworkSelectorIds.CALENDAR_PAGE_TITLE to sel(
                resourceId = "com.tencent.wework:id/o64",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CALENDAR_MONTH_GRID to sel(
                resourceId = "com.tencent.wework:id/l_8",
                className = "android.widget.GridView",
            ),
            WeworkSelectorIds.CALENDAR_DAY_HEADER to sel(
                resourceId = "com.tencent.wework:id/drx",
                className = "android.widget.RelativeLayout",
            ),
            // 2026-12-02 晚真机（自建测试日程后的真实行/详情页，证据 local-private/evidence/2026-12-02/511-calendar/）：
            // 条目标题 n5g；容器 = ViewPager lwz → 第 0 页 RecyclerView；详情预定时间 nqf；组织人 = 「组织人」标签 → 兄弟 +1 → 子节点 1。
            WeworkSelectorIds.MEETING_LIST_ITEM to sel(
                resourceId = "com.tencent.wework:id/n5g",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.MEETING_LIST_EMPTY_HINT to sel(
                resourceId = "com.tencent.wework:id/mme",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CALENDAR_MEETING_LIST_CONTAINER to sel(
                resourceId = "com.tencent.wework:id/lwz",
                className = "androidx.viewpager.widget.ViewPager",
                // 2026-12-02 晚真机：ViewPager 暴露 5 个离屏子页（子节点按日期升序），当前选中日 = 第一个可见子页
                chain = listOf(ChainStep(ChainRelation.CHILD, match = MatchSpec(
                    className = "androidx.recyclerview.widget.RecyclerView", visibleToUser = true))),
            ),
            WeworkSelectorIds.CALENDAR_PAGER to sel(
                resourceId = "com.tencent.wework:id/lwz",
                className = "androidx.viewpager.widget.ViewPager",
            ),
            WeworkSelectorIds.MEETING_DETAIL_SCHEDULED_TIME to sel(
                resourceId = "com.tencent.wework:id/nqf",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.MEETING_DETAIL_ACTUAL_TIME to sel(
                resourceId = "com.tencent.wework:id/meeting_detail_actual_time", // 占位：日程详情无此字段=如实空串
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.MEETING_DETAIL_ORGANIZER to sel(
                text = "组织人",
                className = TEXT_VIEW,
                // 真机：行 bz9 ＞ [bza「组织人」, bz8＞头像, ViewGroup＞dka 名字, k4h 箭头]——名字容器是标签的第 2 个兄弟
                chain = listOf(ChainStep(ChainRelation.SIBLING, offset = 2), ChainStep(ChainRelation.CHILD, index = 0)),
            ),
            // 2026-11-24 真机校准（Redmi K30 / 企微 5.0.13(84802)，证据
            // local-private/evidence/2026-11-24/uitree-after-506-fail.xml 与
            // uitree-me-tab-after-505-fail.xml[抽屉打开态]）：此前三处均为占位 id，
            // 506「抽屉入口缺失」恒败。入口=消息页左上菜单 TextView o7p（desc「菜单，…，按钮」，
            // desc 随提醒状态变化故不参与匹配；与 503 profile 的 wework.profile503.menu 同源）。
            WeworkSelectorIds.DRAWER_ENTRY to sel(
                resourceId = "com.tencent.wework:id/o7p",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.CORP_LIST_CONTAINER to sel(
                resourceId = "com.tencent.wework:id/d88",
            ),
            WeworkSelectorIds.CORP_LIST_ITEM to sel(
                resourceId = "com.tencent.wework:id/ick",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.HOME_CORP_NAME to sel(
                resourceId = "com.tencent.wework:id/home_corp_name",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.ME_TAB to sel(text = "我", className = TEXT_VIEW),
            WeworkSelectorIds.SETTINGS_ENTRY to sel(text = "设置", className = TEXT_VIEW),
            WeworkSelectorIds.STORAGE_ENTRY to sel(text = "存储空间", className = TEXT_VIEW),
            WeworkSelectorIds.CLEAN_STORAGE_BUTTON to sel(text = "清理", className = TEXT_VIEW),
            WeworkSelectorIds.MICRO_DISK_ENTRY to sel(text = "微盘", className = TEXT_VIEW),
            WeworkSelectorIds.MICRO_DISK_SEARCH_INPUT to sel(
                resourceId = "com.tencent.wework:id/micro_disk_search_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.MICRO_DISK_ITEM to sel(
                resourceId = "com.tencent.wework:id/micro_disk_item_name",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.MICRO_DISK_SEND_BUTTON to sel(text = "发送", className = TEXT_VIEW),
            WeworkSelectorIds.RECOMMEND_AMOUNT_INPUT to sel(
                resourceId = "com.tencent.wework:id/recommend_amount_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.RECOMMEND_COLLECT_CONFIRM to sel(text = "发起收款", className = TEXT_VIEW),
            WeworkSelectorIds.RECOMMEND_SEND_BUTTON to sel(text = "发送", className = TEXT_VIEW),
            WeworkSelectorIds.CHAT_TODO_ENTRY to sel(text = "待办", className = TEXT_VIEW),
            WeworkSelectorIds.TODO_CONTENT_INPUT to sel(
                resourceId = "com.tencent.wework:id/todo_content_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.TODO_SUBMIT to sel(text = "添加", className = TEXT_VIEW),
            WeworkSelectorIds.GROUP_BOARD_ENTRY to sel(text = "群看板", className = TEXT_VIEW),
            WeworkSelectorIds.GROUP_BOARD_ADD to sel(text = "添加", className = TEXT_VIEW),
            WeworkSelectorIds.BOARD_URL_INPUT to sel(
                resourceId = "com.tencent.wework:id/board_url_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.BOARD_SUBMIT to sel(text = "确定", className = TEXT_VIEW),
            WeworkSelectorIds.SCAN_ENTRY to sel(text = "扫一扫", className = TEXT_VIEW),
            WeworkSelectorIds.SCAN_ALBUM_ENTRY to sel(text = "相册", className = TEXT_VIEW),
            // 233 选图步（W4Q6 补）：容器+首图两选择器为占位默认（相册页网格未真机
            // 校准，live 复验待校准）；选择器形态沿用既有版本化模式，漂移时外置配置覆盖。
            WeworkSelectorIds.SCAN_ALBUM_GRID_CONTAINER to sel(
                resourceId = "com.tencent.wework:id/scan_album_grid_container",
                className = VIEW_GROUP_PLACEHOLDER,
            ),
            WeworkSelectorIds.SCAN_ALBUM_RECENT_IMAGE to sel(
                resourceId = "com.tencent.wework:id/scan_album_recent_image",
                className = "android.widget.ImageView",
            ),
            WeworkSelectorIds.SCAN_JOIN_BUTTON to sel(text = "加入群聊", className = TEXT_VIEW),
            WeworkSelectorIds.CUSTOMER_GROUP_ENTRY to sel(text = "客户群", className = TEXT_VIEW),
            WeworkSelectorIds.LIVE_QR_NAME_INPUT to sel(
                resourceId = "com.tencent.wework:id/live_qr_name_input",
                className = EDIT_TEXT,
            ),
            WeworkSelectorIds.LIVE_QR_CONFIRM to sel(
                resourceId = "com.tencent.wework:id/live_qr_confirm",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.LIVE_QR_SAVE_BUTTON to sel(text = "保存到相册", className = TEXT_VIEW),
            WeworkSelectorIds.RELAY_MODE_SEQUENCE to sel(text = "逐条转发", className = TEXT_VIEW),
            WeworkSelectorIds.RELAY_MODE_MERGE to sel(text = "合并转发", className = TEXT_VIEW),
            WeworkSelectorIds.CHAT_FILE_ENTRY to sel(text = "文件", className = TEXT_VIEW),
            WeworkSelectorIds.FILE_PICKER_ITEM to sel(
                resourceId = "com.tencent.wework:id/file_picker_item_name",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.ME_NAME to sel(
                resourceId = "com.tencent.wework:id/me_name",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.ME_CORP to sel(
                resourceId = "com.tencent.wework:id/me_corp",
                className = TEXT_VIEW,
            ),
            // 2026-11-14 G4-CAL 校准修正（live 实证 FULL-PAGE-SET.json contacts 页）：
            // 原占位符 my_customers_container/my_customer_item 在 WeCom 5.0.13 不存在。
            // 实际结构：RecyclerView 为滚动容器；hlo=联系人名称 TextView（5 实例确认）。
            WeworkSelectorIds.MY_CUSTOMERS_LIST_CONTAINER to sel(
                className = "androidx.recyclerview.widget.RecyclerView",
            ),
            WeworkSelectorIds.MY_CUSTOMERS_LIST_ITEM to sel(
                resourceId = "com.tencent.wework:id/hlo",
                className = TEXT_VIEW,
            ),
            WeworkSelectorIds.GROUP_QRCODE_CONTENT to sel(
                resourceId = "com.tencent.wework:id/group_qrcode_content",
                className = TEXT_VIEW,
            ),
        )

        private fun sel(
            text: String? = null,
            resourceId: String? = null,
            className: String? = null,
            contentDesc: String? = null,
            visibleToUser: Boolean? = null,
            chain: List<ChainStep> = emptyList(),
        ) = SelectorDef(
            id = "",
            match = MatchSpec(
                text = text,
                textContains = null,
                resourceId = resourceId,
                className = className,
                contentDesc = contentDesc,
                visibleToUser = visibleToUser,
            ),
            chain = chain,
        )
    }
}

/** 步骤超时参数（执行器构造注入；测试用小值确定性复现超时）。 */
data class StepTimeouts(
    /** 单步等待界面状态的最长毫秒数。 */
    val awaitNodeMs: Long = 5_000,
    /** 轮询间隔毫秒数。 */
    val pollMs: Long = 200,
)
