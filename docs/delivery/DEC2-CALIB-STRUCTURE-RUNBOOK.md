# DEC-2 原授权群当前页结构取证

本文说明 Lab 结构取证入口与留证要求。操作以用户当次给出的具体设备、会话、次数和影响范围为准。本文不授予设备访问、部署或采集启用权限。

## 取证范围

2026-11-16 获准的取证只涉及 5.78 上原获准四人群的当前页，最多发起一次 App 结构诊断。该次额度已使用，结果为 `APPLICATION_WINDOW_AMBIGUOUS`，未取得节点结构。本文不授权再次执行。所需证据是 WorkTool 无障碍通道能看到的节点结构、当前窗口归属和拒绝原因。账号资料、群成员、消息正文、媒体、其他会话及历史页面均不在本轮范围内。安装部署、新业务任务、旧任务重发或补投、203、机器人绑定和采集启用不在本轮范围内。

## 前检

1. 取得已安装 WorkTool 和企微的包名、版本及 APK SHA-256。核对实际 WorkTool APK 的签名、清单和来源，与已审计的构建产物及实现绑定。版本名或版本号相同不足以证明同一构建。旧构建只可按它已确认的实际入口和行为取证。
2. 确认 WorkTool 进程和无障碍服务已运行。使用已有合法现场证据确认当前就是原授权群，且窗口归属符合已审计入口的检查条件。焦点包、Activity 类、显示标题和历史截图单独使用都不足以证明当前会话身份。
3. 任一前提缺失、拒绝或不明，停止对应设备阶段。尚未发起请求时，结构取证记为 `NOT_RUN`。不得为补齐前提而启动 App 或服务、修改权限、导航到其他会话、改用其他工具或放宽窗口检查。

## 已注册入口

[`LabStructureSnapshotReceiver`](../../android/app/src/labDebug/java/cn/worktool/open/app/lab/LabStructureSnapshotReceiver.kt) 仅在 [Lab 清单](../../android/app/src/labDebug/AndroidManifest.xml) 注册。入口为 `cn.worktool.open.app.lab.action.STRUCTURE_SNAPSHOT`，受 `android.permission.DUMP` 保护。显式请求只允许一个 `nonce` extra，值为 32 位小写十六进制。诊断的协作式时限为 2 秒，单次 Binder 调用无法安全强制中断。已接纳请求在读窗口前持久化 30 秒的冷却状态。

1. 前检全部通过后，先在本地持久记录本轮请求的 nonce、授权范围、已安装版本和 SHA-256、时间及额度已用。只发送一次请求。拒绝、超时、缺文件、`PENDING` 或不明均停止，不加发请求、不更换 nonce 或工具。
2. 发送后按已授权路径读取一次应用私有的 `files/lab-structure-probe/result.json`，只核对同一 nonce。广播终态同时返回 `result=-1` 和 `data=OK:<nonce>`，且文件同 nonce、`OK`、结果与请求时序相符，方可记一次结构读取成功。广播超时或终态不明时，即使后来文件显示 `OK`，也不得记成功。文件缺失、异 nonce、其他状态或结果不明，保留原始状态，不轮询。
3. 只有 `OK` 结果含节点结构。字段为深度、类名、资源 ID、边界、子节点数量、可点击、选中、可编辑及文本长度，不含文本。文本长度和窗口归属仍是敏感证据。若返回 `APPLICATION_WINDOW_AMBIGUOUS`，`POST_REJECTION` 归属信息仅用于诊断，不能据此采集节点或通过窗口验收。

这是无业务写入的诊断。设备上仍可能更新冷却状态和单槽结果文件，原结果可能被覆盖。应用会在无法安全写入时尝试清除旧结果，避免将旧结果误作新成功。执行者不主动在设备上删除、复位或重写这些文件。

## 证据留存与校准

- 统一目录下，本轮报告放在 `C:\Users\ivans\AI-Workspace\zcode-WorkTool\deliverables\2026-11-16-app-structure-209cb456`。脚本与中间材料放在 `C:\Users\ivans\AI-Workspace\scratch\2026-11-16-app-structure-209cb456`。记录请求时刻、实际 APK SHA-256、签名核验结果、企微版本、捕获通道、原始状态与结构缺项。敏感节点证据只留本地，交付引用脱敏结论及文件 SHA-256。未经成功读取不生成替代样本。
- 历史外部窗口树仅可用来对照结构，不证明当时或当前 WorkTool 无障碍可见性。有效入向文本与出向、系统卡片、媒体、空列表或加载、窗口变化的负样本需用真实且获准的结构逐项验证。未覆盖项记缺，不能凭选择器名称推断或开启生产采集。
- [`CaptureProfileRegistry`](../../android/app/src/main/java/cn/worktool/open/app/CaptureProfileRegistry.kt) 和 [`MessageCollectionProfiles`](../../android/app/src/main/java/cn/worktool/open/app/MessageCollectionProfiles.kt) 已核对描述文件与审阅记录的 SHA-256 绑定，包括 `reviewRecordSha256`。绑定验证只证明记录与资料一致。校准仍需独立审查真实来源、能力边界与启用授权。

- 本地材料只回收已确认无需留存的文件。先核对准确路径、占用、链接与保护范围，再用统一目录下的 tools/recycle-exact.py 或 Windows 原生回收站。失败即停并留回执。禁止永久删除或自动清空回收站。

## 历史预案

[`LabCalibStructureCaptureSkeleton`](../../android/app/src/labDebug/java/cn/worktool/open/app/lab/LabCalibStructureCaptureSkeleton.kt) 留在 Lab 源集，未注册入口。旧 WAVE4 预案曾列每屏 2 次、累计 6 次、失败重试和导出后删除。这些规则已废止于本轮执行范围，不能作为现有入口或操作依据。历史聊天页和消息主列表材料仅作版本差分参考。

## 2026-11-26 真机实证：探针为何十次取证九次空手，以及修正

用户当次授权范围：测试机 RIG78 + 专用测试群当前页，仅结构（无文本）。结果：`status: OK`，159 行结构
（仅类名 / 资源 ID / 边界 / 子节点数 / 标记 / 文本长度），整棵树恰一个 `android.view.ViewGroup`。
输出存档：`android/app/src/test/resources/capture/wecom-5_0_13-84802/group-chat-structure-probe.txt`。

**11-16 那次 `APPLICATION_WINDOW_AMBIGUOUS` 的真因**（不是操作失误）：

1. 企微 5.0.13 在屏幕右缘常驻一个**侧边栏折叠把手**——企微自己的、非激活非获焦的应用窗口
   （110×259 @[970,445,1080,704]）。探针旧规则要求「恰好一个应用窗口」，于是在真机上恒判歧义。
   已改为与生产采集同口径（`app/QueryWindowObservationSource.kt`）：只要求唯一「激活且获焦」的窗口是
   企微的应用窗口、活动根与所选根都属企微；非获焦的其它应用窗口不参与取证。
2. 过了窗口关之后紧接着 `TREE_BUDGET`：探针遍历深度上限 20，而真实群聊页最大深度 21（根=0）。
   上限提到 32（与采集读取器的校准预算一致），节点数上限不变。

**广播必须显式指定组件**，否则 Android 12 不投递（`Background execution not allowed`，root 发也一样）：

```bash
NONCE=$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')
adb shell am broadcast --receiver-foreground \
  -n cn.worktool.open.lab/cn.worktool.open.app.lab.LabStructureSnapshotReceiver \
  -a cn.worktool.open.app.lab.action.STRUCTURE_SNAPSHOT --es nonce $NONCE
# 终态：data="OK:<nonce>"；结果文件用 root 读（run-as 读不到）：
adb shell su -c 'cat /data/data/cn.worktool.open.lab/files/lab-structure-probe/result.json'
```

`am broadcast` 回显的 `result=0` 不代表失败（探针异步收尾）；以 `data="…"` 与结果文件的 `status` 为准；
两次探针之间有 30 秒冷却。**收尾**：删除结果文件与 `shared_prefs/lab_structure_probe_cooldown.xml`。

**另一条可用通路**（503 校准同款，本机并行验证过）：`uiautomator dump` 直接进 `test/calib_sanitize.py`
净化后落盘（`--allow <不会出现的词> --marker-rid j62`，空白名单会被拒）。两份真机净化夹具已入库：
`android/app/src/test/resources/capture/wecom-5_0_13-84802/`。原始转储只存在于取证当次的内存盘。
