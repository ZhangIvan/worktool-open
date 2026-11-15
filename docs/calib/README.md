# 校准资产（CALIB assets）schema 草案

状态：**草案（结构标记期）**——Wave7 L2 车道（CALIB provenance 收编，DEC-2 离线面）。
本文定义校准资产 JSON 的目标结构（selectors + 结构断言 + provenance 签署绑定），
以及 Wave6 C2 实战工具的参数化入口。**本草案不改动任何生产解析器**；落 v2 解析器
是独立提交（届时同步升 `RuleConfigParser.CURRENT_VERSION` 并补定向测试）。

## 1. 工具链与数据流（Wave6 C2 循环收编）

```
实机 uiautomator dump（scratch，绝不直接入库）
  → test/calib_sanitize.py  净化 → 合成夹具 XML（test resources / scratch）
  → test/calib_verify.py    复算 → 逐断言 PASS/FAIL（exit code 门禁）
  → 校准资产 JSON（本文 schema：selectors + structuralAssertions + provenance）
```

- 净化器：多窗口根选择（包名 + 页面标记 rid 恰好命中 1 个活动窗口根）→
  值族 rid（如 `cxt`）非空 text → `Synthetic value`；白名单外非空 text →
  `Synthetic text`；content-desc 一律清空；`--check-pii` 只读关键词扫描门禁。
  来源：Wave6 C2 实战脚本 `w6c2-sanitize-runner.txt`（2026-11-13）参数化。
  用法：
  `python -I test/calib_sanitize.py --whitelist-file wl.txt -o out "dump.xml=ibi"`
- 复算器：断言定义 JSON 驱动，三种谓词（exists / ancestor / rightValue，几何口径
  = Wave6 C2 执行器校准：右邻 `v.left ≥ label.right` + 垂直重叠 `v.top < label.bottom
  且 v.bottom > label.top`）；exit 0=全过 1=有 FAIL 2=定义/环境错误。
  来源：Wave6 C2 实战脚本 `w6c2-verify-nav-runner.txt`（2026-11-13）参数化。
  用法：
  `python -I test/calib_verify.py --fixtures-dir dumps --assertions assertions.json`

## 2. 目标 schema（v2 草案）

```jsonc
{
  "version": 2,                                  // 资产 schema 版本（解析器门禁）
  "profileId": "wework-profile503.wecom-5_0_13-84802",
  "target": {                                    // 校准对象（版本漂移即停的比对源）
    "package": "com.tencent.wework",
    "version": "5.0.13",
    "build": 84802
  },
  "selectors": [                                 // 与 v1 完全同形（RuleConfigParser 现口径）
    {
      "id": "wework.profile503.message",
      "match": {
        "resourceId": "com.tencent.wework:id/ibi",
        "text": "消息",
        "className": "android.widget.TextView"
      },
      "chain": []
    }
  ],
  "structuralAssertions": [                      // 结构断言（test/calib_verify.py 同形谓词）
    {
      "id": "nav01-message-tab",
      "kind": "exists",                          // exists | ancestor | rightValue
      "fixture": "message-home-synthetic.xml",   // 净化夹具（相对资产所在目录或 fixtures 根）
      "selector": { "rid": "ibi", "text": "消息" },
      "expect": 1
    },
    {
      "id": "fields-name-row",
      "kind": "ancestor",
      "fixture": "profile-fields-synthetic.xml",
      "selector": { "rid": "cxu", "text": "姓名" },
      "ancestorRid": "j_f",                      // 行祖先 resource-id 后缀
      "maxDepth": 6
    },
    {
      "id": "fields-name-value",
      "kind": "rightValue",
      "fixture": "profile-fields-synthetic.xml",
      "selector": { "rid": "cxu", "text": "姓名" },
      "ancestorRid": "j_f",
      "valueRid": "cxt",                         // 行子树内取值节点族
      "expect": 1,
      "requireText": true                        // 取值节点须非空 text
    }
  ],
  "provenance": {                                // 出身与签署绑定（W6-L3 F1，见 §3）
    "origin": "DEVICE_CALIBRATED",               // DEVICE_CALIBRATED | SYNTHETIC_TEST
    "descriptorSha256": "<selectors+structuralAssertions 规范化字节的 SHA-256>",
    "reviewRecord": {                            // 人工复核记录（review record）
      "sha256": "<reviewRecordBytes 的 SHA-256>",
      "ref": "<复核记录归档位置（本地私有目录引用，不含正文）>"
    },
    "signOff": {                                 // CalibrationProvenanceSignOff 对应面
      "version": 1,
      "signedBy": "<签署人标识（≤128 字节 UTF-8）>",
      "signedAtMillis": 0,
      "binding": ["profileId", "descriptorSha256", "reviewRecordSha256"]
    }
  }
}
```

字段细则：

- `selectors[]`：与现行 v1 资产逐字段同形（`id` / `match{text,textContains,
  resourceId,className,contentDesc}` / `chain`），迁移零改动。
- `structuralAssertions[]`：断言对象与 `test/calib_verify.py` 的断言定义完全同形
  （「资产即断言源」——复算器可直接投喂本资产文件）。`fixture` 指向**净化后**夹具，
  绝不指向原始 dump。
- `provenance.signOff.binding`：**必须含 `reviewRecordSha256`**（W6-L3 F1 强制前置，
  见 §3）；结构标记期（无真实签署）整个 `signOff`/`reviewRecord` 保持 `null`。

## 3. 签署绑定面：reviewRecordBytes 纳入（W6-L3 F1 强制前置）

现行代码事实（`android/app/src/main/java/cn/worktool/open/app/CaptureProfileRegistry.kt`）：

- `CalibrationProvenanceSignOff` 绑定面 = `profileId + descriptorSha256`
  （`binds()` 仅比对这两项）；
- `InstallMaterial` 已携带 `reviewRecordBytes` 且安装时独立校验
  （`MessageCaptureReviewValidator` + 重算 descriptor 哈希），但**签署标记不覆盖
  review record**——同 profileId + 同 descriptor 换装 review record 可通过绑定校验。

W6-L3 F1（DEC-2 裁决包生效条件，见
`docs/delivery/DEC2-CALIB-STRUCTURE-RUNBOOK.md` §3 步骤 5）：DEC-2 落真实签署时，
签署绑定面必须纳入 reviewRecordBytes（例如以 reviewRecordSha256 参与绑定比对），
并补定向测试（同材料换 review record 必须被 `SIGNOFF_NOT_BOUND_TO_MATERIAL` 拒绝）。
本 schema 的 `provenance.signOff.binding` 字段即为此预留：**binding 数组缺
`reviewRecordSha256` 的 DEVICE_CALIBRATED 资产不得进入 ACTIVE**（结构标记期
signOff 为 null，同样不得 ACTIVE——与现行「无签署的实机出身机制上不可 ACTIVE」
同向）。

## 4. 现有 503 资产迁移示例

现状：`android/app/src/main/assets/wework-profile/wecom-5_0_13-84802.json`
（WeCom 5.0.13/84802，Wave6 C2 live 重校准产物）只有 `version: 1` + `selectors`
（16 条：主页 Tab ×2、菜单、抽屉、名片入口、名片、字段页、标题、取值族、
字段标签 ×8）。现行解析器（`android/core/accessibility/.../RuleConfigParser.kt`）
**未知键一律报错**，唯一豁免是 `_` 前缀注释键。

迁移写法（不碰生产代码、不升解析器版本）：新段落以 `_` 前缀键追加到既有资产——

```jsonc
{
  "version": 1,
  "selectors": [ /* ……既有 16 条原样不动…… */ ],
  "_structuralAssertions": [ /* §2 同形结构断言；复算器直接投喂本文件即可 */ ],
  "_provenance": {
    "origin": "DEVICE_CALIBRATED",
    "descriptorSha256": null,                    // 结构标记期：未铸真实签署
    "reviewRecord": null,
    "signOff": null,
    "_note": "v2 解析器落地时改名为 structuralAssertions/provenance 并升 version"
  }
}
```

- 既有净化夹具（本仓已入库，即当时实战产物）：
  `android/feature/executor/src/test/resources/profile503/*.xml`
  （`message-home-synthetic` / `drawer-synthetic` / `profile-detail-synthetic` /
  `profile-fields-synthetic` / `before-navigation-synthetic`）。
- 复算入口（资产即断言源）：
  `python -I test/calib_verify.py --fixtures-dir android/feature/executor/src/test/resources/profile503 --assertions android/app/src/main/assets/wework-profile/wecom-5_0_13-84802.json`
- 再校准循环（live dump → 净化 → 复算 → 修资产）只动资产与夹具；
  `_provenance.signOff` 落真实值前必须先完成 §3 绑定面扩展。

## 5. 卫生红线

- 夹具只能经 `test/calib_sanitize.py` 产出；原始 dump 永不入库、不进交付件。
- 净化器默认在写盘前自检残留（白名单外 text / 非空 content-desc 一律中止）；
  交付前另跑 `--check-pii --keyword …` 关键词门禁（退出码 1=命中即阻断）。
- 工具与资产禁止内置真实姓名、设备 IP、绝对私有路径；文本白名单经参数传入。
- `descriptorSha256`/`reviewRecord.sha256` 的原始材料（descriptor 字节、review
  record 正文）只存本地私有目录；仓内只留哈希与元数据。
