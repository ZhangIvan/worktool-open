/*
 * Copyright 2026 WorkTool-Open 贡献者（Apache-2.0，见仓库根 LICENSE）。
 */
package admin

import (
	"encoding/json"
	"strings"
)

// adminCommandCatalog 为管理台指令目录常量（2026-11-04 所有者反馈②③）。
// 编号面=openapi 注册表（53 条，openapi_registry.go——两处同步维护；52 条基线 + 601 M3-4 设备域试点纯追加）
// ∪ 管理台直提型 6 条（102/301/302/305/306/307，2026-11-28；REST 兼容面刻意不收，见下
// 「管理台直提型」节与 consoleOnlyCatalogTypes）= 59 条；中文名与
// scheduler/dryrun.go plannedActionNames 同源；风险级取 ClassifyRisk 口径
// （L1={206,207,213,220,227,228,229,230}、L2={219,234,304}∪{236,237,238,239,240,244
// ——S7 补缺六条显式钉 L2（scheduler/guard.go riskClassByType），其余 L0；
// docs/01 FR-53 裁决③基线）；required=该指令最小可提交必填字段（=端侧执行器
// 载荷解析必填口径，compat/prevalidate.go 必填表为其提交面子集——203/206/213/
// 220/226/234 已入提交预校验）；example=最小可提交示例（合成值，端侧可消费）。
// 排序=编号升序；group=发送页分组。
//
// 机器可校验注册表（2026-11-04 契约注册表车道）：每条目另带 status 能力履历
// 标记（Status* 常量）与 rawMsg 语义注记（rawMsgNote，按结果数据通道推导）；
// 不变量由 catalog_registry_test.go 逐条机检（编号集合=registry、example 过
// prevalidate、risk=ClassifyRisk、status/rawMsg 口径）。rawMsg 注记为推导值
// （单一事实源=结果通道装配，见 rawMsgNote 注），不入表避免逐行重复漂移。
//
// ---- 指令字段契约冻结（2026-11-05 契约冻结车道，docs/16 同名节） ----
//
// 52 条冻结基线 example 逐一对照端侧执行器载荷解析路径（feature:executor
// IntentNormalizer——设备侧唯一线上字段读取点）审计：22 条漂移，30 条一致。
// 决策规则：默认以执行器语义为准修 example；仅当 example 原字段名更符合
// upstream openapi 契约（local-private/parity apifox 字段级比对 + upstream
// WeworkController @param 注解）时改执行器读取并在对应条目注释登记迁移。
// 全表决策注记（逐条目理由见各 entry 行注释；端侧消费由跨语言夹具
// protocol/fixtures/admin-command-examples.json + Kotlin CatalogExampleContractTest
// 机检，夹具↔本表同步由 TestCatalogExamplesFixtureInSync 锁定）：
//   1. catalog example 改（字段幻影/缺漏，17 条）：202（loop.on→loopEnabled，
//      upstream 202 无字段、我方 B1 开关扩展自拟名）；204/205/208/209/218/227/
//      228/229/230/238（字段缺漏或 originTitle/titleList 错位——upstream 契约
//      与执行器同名，见各条）；210/211/224（补 objectName 等执行器必填——
//      210/211/224 为 WorkTool-Open 自拟 card schema，upstream originalContent
//      映射留 T3.2 候选）；223（corpName→objectName，upstream api-59089854
//      schema required）；514（messageId→objectName，upstream doc-9564531 §514）。
//   2. catalog Required 补齐执行器必填（2 条）：511（objectName 必填未标）、
//      514（同前）。
//   3. 执行器迁移（example 原字段更合 upstream 契约，4 指令）：203
//      （targetRoom→titleList 主读）、206（groupMembers→selectList 主读）、
//      207/225（targetRoom→groupName 主读）——IntentNormalizer 决策注释；
//      候选名 targetRoom 降级迁移期只读别名（T3.2 apifox 冒烟后撤），
//      groupMembers 退役不再读取。
//
// ---- WAVE4 AD-3 REC 落账（2026-11-14 用户批复「REC 按建议」，user-adjudicated；
//      落账锚=V2-STATE.wave4.addendum.approvals，建议原文=WAVE4-L4-P4PACK-SPEC2.md
//      §四；八项涉 catalog/fixtures/spec 文件变更=D1/D2/D6/D7/D8/D9/REC-206/
//      REC-240，逐条目注记见下；D4（206 端侧 fail-closed）与 REC-304（维持现
//      语义）=纯文档化裁决不涉本表） ----
//   D1=509：Required 改 nil（filePath 端侧可选，缺省=当前日志文件）。
//   D2=514：Required 维持 [objectName]（提交面子集），条目补双模式注记。
//   D6=213：Required 维持 [friend.phone]（添加主语义提交面），条目补双语义注记。
//   D7=225：Required 改 [groupName, memberName]（memberName 主名），修正 2026-11-05
//      冻结注记中「upstream 与执行器同读 friend.name」失实句（端侧实况=memberName
//      主读→friend.name 兜底），example 改 canonical memberName 形态。
//   D8=236：Required 维持 [friend.name]（提交面子集），条目补两口径注记。
//   D9=239：Required/example 改 newGroupName 主名（端侧主读），groupName 降级
//      迁移期只读别名（T3.2 冒烟后撤，203 targetRoom 同型）；spec 必填集块+fixtures
//      两锁内同步。
//   REC-206：行名去「备注」（六步无备注步，备注能力在 207 groupRemark 就位），
//      fixtures name 同步。
//   REC-240：URL 字段冻结=顶层 fileUrl（210/211/218/224 推送族同名一致），objectName
//      降级迁移期只读别名（T3.2 冒烟后撤，203 targetRoom 同型），Required 补齐
//      fileUrl（原 [groupName] 漏 URL 必填=目录欠账 D-10 销账）。
//
// ---- 管理台直提型补目录（2026-11-28） ----
//
// 缺口根因（仅目录一层）：102/301/302/305/306/307 端侧执行器均已实装
// （feature:executor ExecutorRegistry），服务端 ClassifyRisk 亦已定级（102/301/302/
// 306/307 在 plannedActionNames 内=L0；305 刻意不登记 → 未登记 fail-closed L2，
// REV-SRV-05「305 同 304 L2 门」，dryrun.go/guard.go 注与端侧 RobotQueueRemoveExecutor
// 自报 L2 同级；以 protocol/risk-levels.json 为准），handleCommandSubmit 本就放行
// ——但 adminCommandCatalog 未登记，管理台下拉开不出这 6 型（admin-e2e 实测：Cron
// 工作台默认值 102 在目录里不存在，下拉显示 201 而实际提交 102）。REST 兼容面
// （openapi_registry.go 排除集全量登记：11/101/102/283/301/302/305/306/307）维持不收，
// 本批不动注册表；端侧 App 目录镜像（fixture 三份字节锁）亦不动——冻结夹具
// protocol/fixtures/admin-command-examples.json 保持 53 条，本 6 型不入夹具
// （Kotlin CatalogExampleContractTest 不覆盖；catalog_test.go 显式例外集锁定）。
// 参数字段逐一对照 IntentNormalizer 读取路径（见各条行注）；真机取证口径 =
// docs/delivery/R15-MATRIX.md（102/306/301/302 达标各 5 发以空参数提交；307 配置链
// S6 验收、非本型回执；305 无回执——B 批 L2 待跑）。同批在 handleCommandSubmit 为
// 本 6 型补 compat 必填表 fail-fast（consoleOnlyCatalogTypes 选择；表外类型透传，
// REST 面内类型行为不变）。
type adminCommandEntry struct {
	Type     int
	Name     string
	Risk     string
	Required []string
	Example  string
	Group    string
	// Status 能力履历标记（StatusRegistered/Implemented/Wired/Verified）。
	// 当前口径（2026-11-04）：501/502/513=verified，其余全部
	// implemented（端侧执行器均已在 feature:executor defaultFullBatch 实装）；
	// registered 保留给 Unimplemented 执行器条目（235/243 等排期批入册时使用，
	// 现目录无）。verified 与支持矩阵翻格门不是同一口径：501/502=回执+数据本体
	// 双面真机核对（矩阵 ✅，docs/05）；513=回执终态面 succeeded ec=0 ×2（
	// local-private/evidence/session10、session11）+ 数据本体回调面已捕获
	// （2026-11-05 session21 evidence-513-callback-chain.json：HMAC POST 全量
	// 513 data + exec_result rawMsg=指令原文形态核对素材在）——剩两缺口：
	// 含 H1/H2 构建 poll 窗内终态复验、状态机面 execution_unknown 缺陷
	// （session21 FINDING-query-exec-result-after-rebuild.md）。矩阵侧 513 行
	// ⬜ 不翻（docs/05 v1.11，差异显式登记非漂移）。
	Status string
}

// 指令能力履历标记（终态=verified；演进方向 registered→implemented→wired→verified）。
const (
	// StatusRegistered 已注册（REST 面可提交）但端侧执行器
	// UnimplementedCommandExecutor/未实现——提交放行而端侧不可执行，UI 须明示。
	StatusRegistered = "registered"
	// StatusImplemented 端侧执行器已实装（ExecutorRegistry defaultFullBatch）。
	StatusImplemented = "implemented"
	// StatusWired 管线端到端贯通（真机联调通过，含结果回执链路）。
	StatusWired = "wired"
	// StatusVerified 真机验证通过（结果数据本体经实测核对）。
	StatusVerified = "verified"
)

// rawMsg 语义注记（回执/回调中 rawMsg 字段在本条目下的语义；口径 = api/outbox.go
// compatExecResultBody「端侧携 rawMsg 即透传、缺失回落指令原文」+ wire.ExecResult.RawMsg）。
const (
	// rawMsgNoteQueryData：端侧 QueryResultSink 出口执行器（501/502/509，
	// ExecutorRegistry 装配）——查询结果数据本体经 RAW_CONFIRM rawMsg 透传。
	rawMsgNoteQueryData = "查询结果数据本体（端侧 RAW_CONFIRM rawMsg 透传：名单/文件元数据 JSON，api-44952776）"
	// rawMsgNoteStructured：端侧 StructuredResultSink 出口执行器（503~508/511~515）
	// ——数据本体经 socketType=2 结构化上行另行推送（511/512/513/515 → query_result
	// 事件回调，events.md §五）；本条目回执 rawMsg 缺省=指令原文。
	rawMsgNoteStructured = "数据本体经端侧结构化上行另行推送（socketType=2；511/512/513/515 → query_result 事件回调）；回执 rawMsg=指令原文"
	// rawMsgNotePayloadEcho：动作/运维类——回执 rawMsg=指令原文（commands.payload
	// 回查，compat 层缺失回填）。
	rawMsgNotePayloadEcho = "回执 rawMsg=指令原文（commands.payload 回查，compat 缺失回填）"
	// rawMsgNoteDeviceReport：管理台直提型 301/302（RobotLogExecutorBase）——日志文本
	// 取尾部快照（或 log 指定文本，≤8192 字）经端→云 WS 上报帧另行回传（type=301/302，
	// socketType=2；SR-06 脱敏归端口实现方）；回执 rawMsg=指令原文。
	rawMsgNoteDeviceReport = "日志文本经端→云 WS 上报帧另行回传（type=301/302，socketType=2，≤8192 字，SR-06 脱敏）；回执 rawMsg=指令原文"
	// rawMsgNoteQueueSnapshot：管理台直提型 306（RobotQueueGetExecutor）——端侧待执行
	// 队列快照 messageIdList（showMessageHistory=true 另附 commandList）经结构化上行
	// 另行推送（socketType=2）；回执 rawMsg=指令原文。
	rawMsgNoteQueueSnapshot = "端侧待执行队列快照 messageIdList（showMessageHistory=true 另附 commandList）经结构化上行另行推送（socketType=2）；回执 rawMsg=指令原文"
)

// rawMsgNote 返回条目的 rawMsg 语义注记（按结果数据通道三分；通道归属 =
// feature:executor ExecutorRegistry 出口绑定：querySink={501,502,509}、
// structured={503~508,511~515}，510 上传日志与动作类无数据本体轨道；
// 管理台直提型 301/302 走 MessageReportSink 上报帧、306 走 StructuredResultSink）。
func rawMsgNote(commandType int) string {
	switch commandType {
	case 502:
		return rawMsgNoteQueryData + "。nameList 为按读取顺序返回的显示名，可能重复；联系人范围与完整性待核对。"
	case 501, 509:
		return rawMsgNoteQueryData
	case 503, 504, 505, 506, 507, 508, 511, 512, 513, 514, 515:
		return rawMsgNoteStructured
	case 301, 302:
		return rawMsgNoteDeviceReport
	case 306:
		return rawMsgNoteQueueSnapshot
	default:
		return rawMsgNotePayloadEcho
	}
}

// jsonKindAtPath 取 example JSON 对象中点号路径值的参数类型（string/array/object/
// number/boolean；路径缺失或类型未知 → 空串。嵌套路径如 friend.phone）。
func jsonKindAtPath(ex map[string]json.RawMessage, path string) string {
	parts := strings.Split(path, ".")
	var raw json.RawMessage = nil
	node := ex
	for i, p := range parts {
		v, ok := node[p]
		if !ok {
			return ""
		}
		if i == len(parts)-1 {
			raw = v
			break
		}
		if err := json.Unmarshal(v, &node); err != nil || node == nil {
			return ""
		}
	}
	if raw == nil {
		return ""
	}
	var s string
	if json.Unmarshal(raw, &s) == nil {
		return "string"
	}
	var arr []json.RawMessage
	if json.Unmarshal(raw, &arr) == nil {
		return "array"
	}
	var obj map[string]json.RawMessage
	if json.Unmarshal(raw, &obj) == nil {
		return "object"
	}
	var n float64
	if json.Unmarshal(raw, &n) == nil {
		return "number"
	}
	var b bool
	if json.Unmarshal(raw, &b) == nil {
		return "boolean"
	}
	return ""
}

// commandParamSchema 为条目的参数类型表（能力矩阵，?withSchema=1 输出）：每个
// required 路径 → 参数类型（由 example 值形态导出——example 经注册表校验测试
// 锁定为最小合法载荷，类型与 compat prevalidate 必填表传递一致）。路径缺失
// → ""（表内必填而示例缺字段 = 注册表缺陷，校验测试拦截）。
func commandParamSchema(example string, required []string) map[string]any {
	ex := map[string]json.RawMessage{}
	_ = json.Unmarshal([]byte(example), &ex) // example 合法性由注册表测试锁定
	types := make(map[string]any, len(required))
	for _, p := range required {
		types[p] = jsonKindAtPath(ex, p)
	}
	return map[string]any{"required": types}
}

var adminCommandCatalog = []adminCommandEntry{
	// 102 控制台提示（管理台直提型；ConsoleToastExecutor）：字段=errorCode(int)+
	// errorReason(string)，均**可选**（Beans.kt intOrNull/stringOrNull；缺省 0/空串）
	// → Required=nil；example 携带两字段=提示内容本体（空参数形态仅记录不弹窗）。
	// 端侧 60s 节流+二次熔断：窗口内第二条**停止无障碍主功能**并弹系统对话框——
	// 非纯提示，管理台连发须知情（分级仍按 risk-levels.json=L0，本表不另立）。
	// 真机达标 5/5 以空参数提交（R15-MATRIX A 批）。不产生数据本体，rawMsg 默认支线。
	{102, "控制台提示", "L0", nil, `{"type":102,"errorCode":1001,"errorReason":"示例提示文本"}`, "运维", StatusImplemented},
	{201, "停止任务回首页", "L0", nil, `{"type":201}`, "会话与循环", StatusImplemented},
	// 202 冻结决策（2026-11-05）：upstream 202=无字段（仅重启主循环）；我方 B1
	// 开关扩展为执行器语义权威——开关字段=loopEnabled（string "true"/"false"，
	// fail-closed）；catalog 原 loop.on 为两侧均不消费的幻影字段 → 修 example。
	{202, "主循环开关", "L0", []string{"loopEnabled"}, `{"type":202,"loopEnabled":"false"}`, "会话与循环", StatusImplemented},
	// 203 冻结决策（2026-11-05）：执行器迁移例——原执行器读候选名 targetRoom，
	// 而 catalog/prevalidate/upstream api-23520034（titleList:string[]，建议单目标）
	// 同为 titleList → IntentNormalizer 改 titleList 主读（多元素显式拒绝，
	// targetRoom 降级迁移期别名）。example 本来就是冻结形态，不变。
	{203, "发送文本消息", "L0", []string{"titleList", "receivedContent"}, `{"type":203,"titleList":["成员甲"],"receivedContent":"你好"}`, "消息·发送", StatusImplemented},
	// 204 冻结决策（2026-11-05）：example 缺 upstream/执行器同名的
	// receivedName+originalContent（引用定位键，非空断言）→ 补齐。
	{204, "引用回复消息", "L0", []string{"titleList", "receivedName", "originalContent", "receivedContent"}, `{"type":204,"titleList":["成员甲"],"receivedName":"发送人昵称","originalContent":"被引用消息原文","receivedContent":"收到"}`, "消息·发送", StatusImplemented},
	// 205 冻结决策（2026-11-05）：originTitle 为两侧均不消费的幻影字段
	// （upstream=receivedName+originalContent 定位原文，nameList=接收人）→
	// 修 example 对齐 upstream/执行器同名四必填。
	{205, "转发消息", "L0", []string{"titleList", "receivedName", "originalContent", "nameList"}, `{"type":205,"titleList":["来源会话"],"receivedName":"发送人昵称","originalContent":"消息原文","nameList":["成员乙"]}`, "消息·发送", StatusImplemented},
	// 206 冻结决策（2026-11-05）：执行器迁移例——原执行器成员读候选名
	// groupMembers（目录按 selectList 提交被端侧静默忽略=拉人名单丢失），
	// upstream initGroup「selectList 添加群成员名称列表」= catalog 同名 →
	// IntentNormalizer 改 selectList 主读，groupMembers 退役。example 不变。
	// 行名落账（2026-11-14 WAVE4 AD-3·REC-206，user-adjudicated）：行名去
	// 「备注」——InitGroupExecutor 六步无备注步，备注能力在 207 groupRemark
	// 就位；fixtures name 同步（TestCatalogExamplesFixtureInSync 锁内）。
	{206, "创建群（拉人/公告）", "L1", []string{"groupName", "selectList"}, `{"type":206,"groupName":"交付群","selectList":["成员甲"]}`, "群·写操作", StatusImplemented},
	// 207 冻结决策（2026-11-05）：目标字段=执行器迁移例（targetRoom→groupName
	// 主读，upstream updateGroup「groupName 待修改的群」）；公告字段 catalog 原
	// groupAnnouncement 为 upstream 206 的字段名（207 upstream=newGroupAnnouncement，
	// catalog 与 upstream 亦不符）→ example 从执行器自拟名 announcement。
	// W4 N6 补齐（2026-11-14）：example 补踢人名单 removeMembers（Wave3 R4 端侧
	// 补全的自拟字段名，对齐 addMembers 命名族，IntentNormalizer.normalizeUpdateGroup
	// 消费；服务端 L1 白名单守护面 guard.payloadRecipients 已收编——207 含拉人/
	// 踢人语义而示例缺踢人字段=文档面漂移）。Required 面核对维持 {groupName,
	// announcement}：removeMembers 为可选变更字段（执行器至少一项变更语义
	// announcement|groupRemark|addMembers|removeMembers 无法入 Required 表达）。
	{207, "修改群配置（含拉人/踢人）", "L1", []string{"groupName", "announcement"}, `{"type":207,"groupName":"交付群","announcement":"新公告","removeMembers":["成员丙"]}`, "群·写操作", StatusImplemented},
	// 208 冻结决策（2026-11-05）：fileUrl 为幻影字段（微盘推送不下载——
	// upstream api-23520748=type,titleList,objectName(微盘里存在)；执行器读
	// objectName）→ 修 example。
	{208, "推送微盘图片", "L0", []string{"titleList", "objectName"}, `{"type":208,"titleList":["成员甲"],"objectName":"微盘图片.png"}`, "文件·推送", StatusImplemented},
	{209, "推送微盘文件", "L0", []string{"titleList", "objectName"}, `{"type":209,"titleList":["成员甲"],"objectName":"微盘文件.pdf"}`, "文件·推送", StatusImplemented},
	// 210 冻结决策（2026-11-05）：执行器 card schema 必填 objectName(标题)+
	// fileUrl(跳转)；catalog 缺 objectName → 补。upstream pushMicroprogram 用
	// originalContent 承载链接（我方自拟 fileUrl 留 T3.2 候选）。
	{210, "推送小程序", "L0", []string{"titleList", "objectName", "fileUrl"}, `{"type":210,"titleList":["成员甲"],"objectName":"小程序名","fileUrl":"https://example.com/mp"}`, "文件·推送", StatusImplemented},
	// 211 冻结决策（2026-11-05）：执行器 card schema 必填 objectName+fileUrl
	// （upstream pushOffice 按文档名检索无 URL——我方等价实现保留 URL 通道，
	// docs/10 B4 已登记）→ example 补 objectName。
	{211, "推送腾讯文档", "L0", []string{"titleList", "objectName", "fileUrl"}, `{"type":211,"titleList":["成员甲"],"objectName":"交付文档","fileUrl":"https://example.com/doc"}`, "文件·推送", StatusImplemented},
	{212, "通过全部待处理好友请求", "L0", nil, `{"type":212}`, "联系人", StatusImplemented},
	// 213 双语义注记（2026-11-14 WAVE4 AD-3·REC-D6，user-adjudicated）：
	// Required=[friend.phone]=添加主语义提交面维持；端侧双语义——添加语义
	// phone 必填；修改语义 friend.name 定位（端侧 friend 必填且 phone|name
	// 至少其一，leavingMsg 有无=分流键，IntentNormalizer.normalizeAddFriend
	// addPlan/modifyPlan 双语义计划）；prevalidate fail-fast=添加主语义提交面
	// 同口径维持（表内 213 行不动）。
	{213, "按手机号添加好友", "L1", []string{"friend.phone"}, `{"type":213,"friend":{"phone":"13800000000","leavingMsg":"你好"}}`, "联系人", StatusImplemented},
	{214, "展示群信息", "L0", []string{"groupName"}, `{"type":214,"groupName":"交付群"}`, "群·查询", StatusImplemented},
	// 218 冻结决策（2026-11-05）：upstream api-43191166=type,titleList,objectName,
	// fileUrl,fileType(image/audio/video/*) 全必填——执行器同读此五项，example 缺
	// objectName+fileType → 补齐（同 objectName 防缓存覆盖、fileType=* 通配）。
	{218, "推送文件", "L0", []string{"titleList", "objectName", "fileUrl", "fileType"}, `{"type":218,"titleList":["成员甲"],"objectName":"交付文件.bin","fileUrl":"https://example.com/f.bin","fileType":"*"}`, "文件·推送", StatusImplemented},
	{219, "解散群", "L2", []string{"groupName"}, `{"type":219,"groupName":"交付群"}`, "群·高风险", StatusImplemented},
	{220, "从群添加好友", "L1", []string{"groupName", "friend.name"}, `{"type":220,"groupName":"交付群","friend":{"name":"成员乙"}}`, "联系人", StatusImplemented},
	{221, "添加待办", "L0", []string{"titleList", "receivedContent"}, `{"type":221,"titleList":["成员甲"],"receivedContent":"待办内容"}`, "效率", StatusImplemented},
	{222, "打卡", "L0", nil, `{"type":222}`, "效率", StatusImplemented},
	// 223 冻结决策（2026-11-05）：corpName 为幻影字段（upstream api-59089854
	// schema required=objectName「目标企业名称」= 执行器同名）→ 修 example。
	{223, "切换企业", "L0", []string{"objectName"}, `{"type":223,"objectName":"目标企业名"}`, "会话与循环", StatusImplemented},
	// 224 冻结决策（2026-11-05）：执行器自拟 card schema（WorkTool-Open 自拟，
	// 命令注释已登记）必填 objectName(标题)+extraText(副标题)+fileUrl(跳转) →
	// example 补齐。upstream pushLink 用 receivedContent/originalContent 分承
	// 副标题/链接，留 T3.2 候选。
	{224, "推送链接", "L0", []string{"titleList", "objectName", "extraText", "fileUrl"}, `{"type":224,"titleList":["成员甲"],"objectName":"标题","extraText":"副标题","fileUrl":"https://example.com"}`, "文件·推送", StatusImplemented},
	// 225 冻结决策（2026-11-05）：目标字段=执行器迁移例（targetRoom→groupName
	// 主读，upstream modifyGroupMemberInfo「groupName」）；selectList 为幻影字段
	// （成员定位非顶层名单）。原注「upstream 与执行器同读 friend.name」为失实句
	// ——端侧实况（IntentNormalizer.normalizeModifyMember）=memberName 主读→
	// friend.name 兼容兜底，2026-11-14 WAVE4 AD-3·REC-D7（user-adjudicated）
	// 修正。
	// 225 裁决落账（2026-11-14 WAVE4 AD-3·REC-D7，user-adjudicated）：Required
	// 改 [groupName, memberName]（memberName 主名=端侧主读，friend.name 兼容
	// 兜底）；markName|tagList 至少一项变更为端侧必填约束（至少一项语义无法入
	// Required 表达，本注记承载）；example 改 canonical memberName 形态
	// （friend 形态兼容读合法，fixtures 同步——TestCatalogExamplesFixtureInSync
	// 锁内）。
	{225, "修改群成员备注/标签", "L0", []string{"groupName", "memberName"}, `{"type":225,"groupName":"交付群","memberName":"成员乙","markName":"重要"}`, "群·写操作", StatusImplemented},
	// 226 冻结决策（2026-11-12 裁决 A-226）：originalContent 语义冻结为「待撤回消息
	// 原文文本」——端侧 RecallMessageExecutor 按原文 locateBubble 定位首个命中气泡
	// 长按撤回并校验系统提示（企微 UI 自动化无 messageId 可读面，字段名本义即原文；
	// 同原文多消息定位首个命中为既有行为，2 分钟撤回窗由 verify 步守护）。旧 example
	// 「被撤回消息ID」为文档漂移 → 修 example 值（字段名/required 不变）。
	{226, "撤回消息", "L0", []string{"titleList", "originalContent"}, `{"type":226,"titleList":["成员甲"],"originalContent":"待撤回消息原文"}`, "消息·管理", StatusImplemented},
	// 227 冻结决策（2026-11-05）：originTitle 幻影 → upstream/执行器同名三必填
	// titleList(源会话)+messageList(原文定位键)+nameList(接收人)。
	{227, "批量转发", "L1", []string{"titleList", "messageList", "nameList"}, `{"type":227,"titleList":["来源会话"],"messageList":[{"originalContent":"消息原文一","textType":1},{"originalContent":"消息原文二","textType":1}],"nameList":["成员甲"]}`, "消息·发送", StatusImplemented},
	{228, "合并转发", "L1", []string{"titleList", "messageList", "nameList"}, `{"type":228,"titleList":["来源会话"],"messageList":[{"originalContent":"消息原文一","textType":1}],"nameList":["成员甲"]}`, "消息·发送", StatusImplemented},
	// 229 冻结决策（2026-11-05）：upstream/执行器=weworkMessageList(消息对象数组，
	// 元素最小集 {textType,receivedContent})+nameList(接收人；本指令无 titleList)
	// ——catalog 原 titleList+receivedContent 为 238 形态错位 → 修 example。
	{229, "批量发送", "L1", []string{"weworkMessageList", "nameList"}, `{"type":229,"weworkMessageList":[{"textType":1,"receivedContent":"通知"}],"nameList":["成员甲","成员乙"]}`, "消息·发送", StatusImplemented},
	// 230 冻结决策（2026-11-05）：messageList 是 227/228 的字段（230 upstream/
	// 执行器=weworkMessageList+nameList）→ 修 example。
	{230, "合并发送", "L1", []string{"weworkMessageList", "nameList"}, `{"type":230,"weworkMessageList":[{"textType":1,"receivedContent":"内容一"}],"nameList":["成员甲"]}`, "消息·发送", StatusImplemented},
	{233, "扫一扫", "L0", nil, `{"type":233}`, "效率", StatusImplemented},
	{234, "删除联系人", "L2", []string{"friend.name"}, `{"type":234,"friend":{"name":"成员丙"}}`, "联系人·高风险", StatusImplemented},
	// 236 两口径注记（2026-11-14 WAVE4 AD-3·REC-D8，user-adjudicated）：
	// Required=[friend.name]=提交面子集维持；端侧 nameList 优先、friend.name
	// 兼容兜底，≤50/次（IntentNormalizer.normalizeDeleteSingleDirectional；
	// spec §4.2 236 行注已文档化）。
	{236, "删除单向联系人", "L2", []string{"friend.name"}, `{"type":236,"friend":{"name":"成员丙"}}`, "联系人", StatusImplemented},
	{237, "清理企微缓存", "L2", nil, `{"type":237}`, "运维·高风险", StatusImplemented},
	// 238 冻结决策（2026-11-05）：receivedContent=JSON 数组字符串（≥2 条非空
	// 文本，upstream「批量发送至少需要两条非空文本」101011 族）——原 example 纯
	// 字符串端侧解析必败 → 修值形态（字段名不变）。
	{238, "批量发送文本", "L2", []string{"titleList", "receivedContent"}, `{"type":238,"titleList":["成员甲"],"receivedContent":"[\"文本一\",\"文本二\"]"}`, "消息·发送", StatusImplemented},
	// 239 裁决落账（2026-11-14 WAVE4 AD-3·REC-D9，user-adjudicated）：canonical
	// 修正——Required/example 改 newGroupName 主名（端侧 IntentNormalizer.
	// normalizeLiveQr 主读，spec §4.2 239 行文「newGroupName 必填、兼容
	// groupName」一致，spec 内部两处互不一致消除）；groupName 降级迁移期只读
	// 别名（T3.2 冒烟后撤，203 targetRoom 同型）；spec 必填集块（239 行）+fixtures
	// 同步——TestSpecSection42RequiredInSync+TestCatalogExamplesFixtureInSync
	// 两锁内一次四面同步。
	{239, "创建客户群活码", "L2", []string{"newGroupName"}, `{"type":239,"newGroupName":"客户群"}`, "群·写操作", StatusImplemented},
	// 240 裁决落账（2026-11-14 WAVE4 AD-3·REC-240，user-adjudicated）：URL 字段
	// 冻结=顶层 fileUrl（与 210/211/218/224 推送族同名一致；fixtures example 已用
	// fileUrl）；objectName 降级迁移期只读别名（T3.2 冒烟后撤，203 targetRoom
	// 同型，IntentNormalizer.normalizeBoardWebpage 读序同步迁移=fileUrl 主读）；
	// Required 补齐 fileUrl——URL 端侧必填 http(s)，原 [groupName] 漏 URL 必填=
	// 目录欠账 D-10 销账；spec 必填集块（240 行）同步（TestSpecSection42
	// RequiredInSync 锁内）。
	{240, "添加群公告网页", "L2", []string{"groupName", "fileUrl"}, `{"type":240,"groupName":"交付群","fileUrl":"https://example.com/board"}`, "群·写操作", StatusImplemented},
	{244, "退出群", "L2", []string{"groupName"}, `{"type":244,"groupName":"交付群"}`, "群·写操作", StatusImplemented},
	// 301/302 运行/错误日志上报（管理台直提型；RobotLogExecutorBase）：唯一字段
	// log(string，可选)——IntentNormalizer.normalizeRobotLog：log 指定即上报该文本、
	// 缺省=端口尾部快照（≤8192 字，空则 NODE_NOT_FOUND）。提交面主语义=拉取设备
	// 日志尾部 → example 取空参数形态（真机达标各 5 发均以 {type} 提交，前置=设备
	// 日志通道非空）；log 为覆盖语义，不入示例防误导（此处登记）。数据本体经
	// WS 上报帧另行回传（rawMsgNoteDeviceReport）。WS 会话须在线。
	{301, "运行日志上报", "L0", nil, `{"type":301}`, "运维", StatusImplemented},
	{302, "错误日志上报", "L0", nil, `{"type":302}`, "运维", StatusImplemented},
	{303, "接口连通测试", "L0", nil, `{"type":303}`, "运维", StatusImplemented},
	{304, "清空待执行队列", "L2", nil, `{"type":304}`, "队列", StatusImplemented},
	// 305 移除待执行指令（管理台直提型；RobotQueueRemoveExecutor）：originalContent=
	// 待移除 messageId（=服务端 commandId，端侧 PauseManager.deferred 按 commandId
	// 键），中英逗号分隔批量；缺省即 invalid 101001（IntentNormalizer.
	// normalizeQueueRemove；messageIds 为兼容别名，提交面要求 canonical
	// originalContent——同 203 titleList 口径，compat 必填表同步收编 305 行）。
	// 端侧幂等恒成功（未找到的 id 记说明不报错）。**L2 刻意不登记**（REV-SRV-05
	// 「305 同 304 L2 门」：队列操作须经独立 approver；dryrun.go/guard.go 注、端侧
	// 执行器自报 L2；risk-levels.json 无 305=未登记 fail-closed，登记即拆门）→ 提交
	// 先落 awaiting_approval，决议后携 approvalId 重交。真机无回执（R15-MATRIX B 批
	// 待跑：队列中待执行指令 ≥1 为前置）——status 维持 implemented。
	{305, "移除待执行指令", "L2", []string{"originalContent"}, `{"type":305,"originalContent":"3fa85f64-5717-4562-b3fc-2c963f66afa6"}`, "队列", StatusImplemented},
	// 306 查询待执行队列（管理台直提型；RobotQueueGetExecutor）：唯一字段
	// showMessageHistory——**字符串** "true"（IntentNormalizer: extraString(...)?.
	// lowercase()=="true"；JSON 布尔 true 非 JsonPrimitive 字符串 → 被忽略为 false，
	// 与 202 loopEnabled 同坑）→ example 用字符串形态示范；Required=nil（真机达标
	// 5 发以空参数提交）。快照经结构化上行另行推送（rawMsgNoteQueueSnapshot）。
	{306, "查询待执行队列", "L0", nil, `{"type":306,"showMessageHistory":"true"}`, "队列", StatusImplemented},
	// 307 配置更新通知（管理台直提型；RobotConfigUpdatedExecutor）：**载荷忽略**
	// （通知即全量重拉 GET /api/v2/device-config，校验+原子落盘+读回；失败=保持旧
	// 配置）→ Required=nil、example 仅 type。常规触发源=管理台保存设备域期望值后
	// 经 pipeline 下发（config_state_admin.go notifyDeviceConfigUpdated，幂等键
	// config-notify-*）；REST 面不收。真机：配置链 S6 五步验收通过（非本型 ≥5 回执，
	// R15-MATRIX B 批 🟡）。
	{307, "配置更新通知（全量重拉）", "L0", nil, `{"type":307}`, "设备配置", StatusImplemented},
	{501, "查询群信息（按名单）", "L0", []string{"selectList"}, `{"type":501,"selectList":["成员甲、成员乙、成员丙、成员丁"]}`, "查询", StatusVerified},
	{502, "查询好友列表", "L0", nil, `{"type":502}`, "查询", StatusVerified},
	{503, "查询我的信息", "L0", nil, `{"type":503}`, "查询", StatusImplemented},
	{504, "获取群二维码", "L0", []string{"groupName"}, `{"type":504,"groupName":"交付群"}`, "查询", StatusImplemented},
	{505, "查询最近会话", "L0", nil, `{"type":505}`, "查询", StatusImplemented},
	{506, "查询企业列表", "L0", nil, `{"type":506}`, "查询", StatusImplemented},
	{507, "查询全部好友", "L0", nil, `{"type":507}`, "查询", StatusImplemented},
	{508, "查询全部群", "L0", nil, `{"type":508}`, "查询", StatusImplemented},
	// 509 裁决落账（2026-11-14 WAVE4 AD-3·REC-D1，user-adjudicated）：
	// Required 改 nil——filePath 端侧可选（IntentNormalizer.normalizeGetLocalFile
	// 空缺=默认当前日志文件），原 [filePath] 与端侧可执行面矛盾（缺 filePath 且
	// 其余合法的载荷端侧可成功=语义可选，漂移 D-1 销账）；509 提交面 prevalidate
	// 表外透传维持；example 保留 filePath 形态（可选字段示例可消费）。
	{509, "上传本地文件/日志", "L0", nil, `{"type":509,"filePath":"/sdcard/Download/文件.pdf"}`, "运维", StatusImplemented},
	{510, "上传运行日志包", "L0", nil, `{"type":510,"logDate":"2026-11-04"}`, "运维", StatusImplemented},
	// 511 冻结决策（2026-11-05）：upstream doc-9564531 §511 objectName(yyyy-MM-dd)
	// = schema required（执行器同读且必填）——example 本已可消费，补 Required 标注。
	{511, "查询会议信息", "L0", []string{"objectName"}, `{"type":511,"objectName":"2026-11-04"}`, "查询", StatusImplemented},
	{512, "查询群成员信息", "L0", []string{"groupName"}, `{"type":512,"groupName":"交付群"}`, "查询", StatusImplemented},
	// 513 口径加注（2026-11-05 矩阵口径对齐车道）：此处 StatusVerified=回执终态面
	// （真机 succeeded ec=0 ×2，local-private/evidence/session10/s10f-result.json、
	// session11/s11-summary.json）；数据本体经 query_result 事件回调的契约面未实测
	// 捕获、含 H1/H2 构建复测未收敛（session20 poll 90s timeout），支持矩阵 513 行
	// ⬜ 不翻（docs/05 v1.10 证据口径节+513 行；收敛后同步全义）。
	{513, "查询设备资源", "L0", nil, `{"type":513}`, "查询", StatusVerified},
	// 514 冻结决策（2026-11-05）：messageId 为幻影字段（upstream doc-9564531 §514
	// messageId 模式承载字段=objectName，时间段模式=logStartTime/logEndTime）→
	// 修 example 并补 Required（objectName 单项即最小可提交）。
	// 双模式注记（2026-11-14 WAVE4 AD-3·REC-D2，user-adjudicated）：Required
	// 维持 [objectName]=messageId 模式最小可提交面（提交面子集）；端侧双模式
	// ——objectName（messageId 模式，originalContent 兼容读）或
	// logStartTime/logEndTime（时间段模式）至少其一、双模式互斥单飞
	// （spec §4.2 514 行注+必填集块注同口径）；prevalidate 表外维持。
	{514, "查询日志片段", "L0", []string{"objectName"}, `{"type":514,"objectName":"消息ID"}`, "运维", StatusImplemented},
	{515, "查询群名信息", "L0", []string{"groupName"}, `{"type":515,"groupName":"交付群"}`, "查询", StatusImplemented},
	// 601 M3-4 设备域试点（2026-11-14 WAVE5-T2a 纯追加；rc2 冻结目录语义不动）：
	// 设备运行时段配置下发（runtime_window，FR-52 域；docs/17 §4.4）。6xx 段首型
	// ——现用段位 grep 证实未占用（留证 scratch w5-t2a/601-type-number-occupancy
	// -evidence.txt；上游 apifox 无 6xx 页面=我方扩展段，同 510~515 先例；apifox
	// 页面核对以 spec/catalog/fixtures 三面一致替代——本项目无 apifox 实体）。
	// 载荷：domain=试点域短名 runtime_window；version=期望版本（configAck 携回）；
	// runtimeWindow 三键写 AppSettings 运行时段（端侧 RuntimeWindowConfigExecutor
	// 经 DeviceConfigPort）。回执 metaJson 携 configAck:{domain,version}→服务端
	// 推进 persisted；301 configVersions 块推进 runtime；伪版本拒收。主下发面=
	// 设备域 reconcile（幂等键 config-<domain>-<desiredVersion>）；REST 直提面
	// 随注册表放行（L0，无企微 UI 副作用——设备本地配置写）。rawMsg=指令原文
	// （无查询数据本体轨道，rawMsgNote 默认支线）。
	{601, "设备运行时段配置下发", "L0", []string{"domain", "version", "runtimeWindow.enabled", "runtimeWindow.startMinute", "runtimeWindow.endMinute"}, `{"type":601,"domain":"runtime_window","version":1,"runtimeWindow":{"enabled":true,"startMinute":480,"endMinute":1320}}`, "设备配置", StatusImplemented},
}

// consoleOnlyCatalogTypes 为「管理台直提型」集合：在目录内、但**不在** REST 兼容面
// 注册表（api/openapi_registry.go 排除集）——管理台 /admin/commands 是其唯一提交面。
// 用途：①handleCommandSubmit 仅为本集合补 compat 必填表 fail-fast（REST 面内类型
// 本就经兼容面 prevalidate，行为不变；本集合此前无任何提交面必填校验，305 缺
// originalContent 要到端侧才 101001）；②catalog_registry_test 锁「集合 = 目录中
// OpenAPIIntent 为空的类型」（防 REST 面被悄悄放开或目录混入未登记型）；
// ③catalog_test 夹具同步锁的显式例外（冻结夹具不收本集合）。两处同步维护。
var consoleOnlyCatalogTypes = map[int]bool{
	102: true, 301: true, 302: true, 305: true, 306: true, 307: true,
}
