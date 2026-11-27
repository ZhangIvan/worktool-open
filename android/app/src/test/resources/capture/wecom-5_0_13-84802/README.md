# 企微 5.0.13（84802）群聊页净化夹具

来源：2026-11-26 真机（Redmi K30 / Android 12）群聊页 `MessageListActivity` 的 `uiautomator dump`，
经 `test/calib_sanitize.py`（空白名单等价物 `--allow __never_appears__ --marker-rid j62`）净化后入库。

- 所有非空文本一律为 `Synthetic text`，content-desc 全部清空；**不含任何真实姓名、消息内容、设备标识**。
- 类名、资源 ID 后缀（企微混淆 ID，如 `j62`/`cyi`/`ixq`/`j78`/`ixa`）、层级与边界是真实的——这正是校准需要的结构信息。
- 原始 dump 只存在于取证当次的内存盘，从未落盘。

| 文件 | 内容 |
|------|------|
| `group-chat-outgoing-rows-sanitized.xml` | 列表可见行均为**出向**消息行（带头/不带头两种）+ 一张系统提示卡片 + 空尾行 |
| `group-chat-incoming-robot-reply-sanitized.xml` | 含一条**入向**消息行（群内机器人的回复：发送者头部 + 多段富内容正文） |
| `group-chat-structure-probe.txt` | 同一页的无文本结构探针输出（类名/资源 ID/边界/子节点数/标记/**文本长度**；不含文本、描述、哈希） |

~~已知缺口：尚无真人发送的纯文本入向行样本~~（2026-11-27 已取得，见下节）。原文：**尚无真人发送的纯文本入向行样本**（该测试群历史里没有）。真人入向行的骨架以机器人行
（发送者头部在前、正文容器为气泡外层直接子节点）为依据建模，待拿到真人样本后复核 `CaptureCalibrationRealTreeTest` 的常数。

## group-chat-incoming-human-structure-probe.txt（2026-11-27 新增）

真人（账号 ovan）在测试群发出的两条纯文本入向消息所在页面的结构探针输出（lab 变体 `LabStructureSnapshotReceiver`，
`status=OK`）。格式：`深度|类名|资源ID|边界|子节点数|可点击|…|文本长度`，**不含任何文本**（末列只是长度）。

它实证了**真人入向行与 AI/机器人行是两种骨架**：

| 骨架 | 气泡外层 `ixq` 的子节点顺序 | 正文容器 `ixa` 相对外层深度 |
|------|----------------------------|---------------------------|
| 真人行 ×2 | `[ImageView j3b 头像(靠左 x=28), RelativeLayout j3o >(ViewGroup j77 发送者头部 > 名字, RelativeLayout ixb > ixa > … > TextView ith), LinearLayout iyc 空尾]` | 3 |
| AI/机器人行 | `[ViewGroup j78 发送者头部, RelativeLayout ixa 正文(多段富内容)]`，无头像 | 1 |
| 出向行 | `[LinearLayout j3n >(状态位, 正文), ImageView j3b 头像(靠右 x=947), …]`，头像恒在末位 | — |

旧校准只认「首子节点 = 发送者头部」为入向，会把真人行当成出向行跳过（真人消息一条也采不到）。
现行校准：`inboundMarkerClass=android.view.ViewGroup` + `bodyDepth=1`（AI 行），另加
`inboundAvatarClass=android.widget.ImageView` + `bodyDepthWithAvatar=3`（真人行）。
