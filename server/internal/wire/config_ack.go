package wire

import (
	"encoding/json"
	"io"
	"strings"
)

// ConfigAckClaim 为 601 设备运行时段配置指令成功回执在 metaJson 携带的配置确认
// （M3-4 设备域试点，WAVE5-T2a；docs/17 §4.4「设备域回报①」）：设备已按该版本
// 写入 AppSettings 并落盘（persisted 语义）。解析纪律与 queryPagination 同型：
// 严格对象形状 + 重复键拒绝 + 未知字段拒绝；仅在 type=601 且 errorCode=0 的回执
// 上有义，其余回执（含提及 configAck 的异常形态）呈现为 invalid claim（审计面），
// 绝不静默当作缺席。
type ConfigAckClaim struct {
	Domain  string
	Version int64
}

// DeviceRuntimeWindowDomain 为试点域短名（config_state 全域键 =
// device.<deviceId>.runtime_window；回执/301 块内携短名，设备身份由会话承载）。
const DeviceRuntimeWindowDomain = "runtime_window"

// ConfigAckClaimFromResult 从 601 成功回执的 metaJson 解析 configAck。
// present=false = 该回执无 configAck（含非 601 回执与旧端设备——无回报能力，
// 域保持 unreportable）；present=true 且 err 非 nil = 形状非法（fail-closed 证据）。
func ConfigAckClaimFromResult(r *ExecResult) (claim *ConfigAckClaim, present bool, err error) {
	if r == nil || r.Type != TypeDeviceRuntimeWindow || r.ErrorCode != 0 || len(r.MetaJSON) == 0 || len(r.MetaJSON) > 64*1024 {
		return nil, false, nil
	}
	if !strings.Contains(r.MetaJSON, "configAck") {
		return nil, false, nil
	}
	d := json.NewDecoder(strings.NewReader(r.MetaJSON))
	if start, e := d.Token(); e != nil || start != json.Delim('{') {
		return nil, true, errorString("invalid result metadata")
	}
	var rawAck json.RawMessage
	seen := map[string]bool{}
	for d.More() {
		key, e := d.Token()
		if e != nil {
			return nil, true, errorString("invalid result metadata")
		}
		name, ok := key.(string)
		if !ok || seen[name] {
			return nil, true, errorString("invalid result metadata")
		}
		seen[name] = true
		var raw json.RawMessage
		if d.Decode(&raw) != nil {
			return nil, true, errorString("invalid result metadata")
		}
		if name == "configAck" {
			rawAck = raw
		}
	}
	if end, e := d.Token(); e != nil || end != json.Delim('}') {
		return nil, true, errorString("invalid result metadata")
	} else {
		var trailing any
		if d.Decode(&trailing) != io.EOF {
			return nil, true, errorString("trailing result metadata")
		}
	}
	if rawAck == nil {
		return nil, false, nil
	}
	// 严格两字段：domain（试点域=runtime_window）+ version（正整数，非伪 0）。
	ad := json.NewDecoder(strings.NewReader(string(rawAck)))
	if start, e := ad.Token(); e != nil || start != json.Delim('{') {
		return nil, true, errorString("configAck must be an object")
	}
	c := &ConfigAckClaim{}
	aseen := map[string]bool{}
	for ad.More() {
		key, e := ad.Token()
		if e != nil {
			return nil, true, errorString("invalid configAck object")
		}
		name, ok := key.(string)
		if !ok || aseen[name] {
			return nil, true, errorString("duplicate configAck key")
		}
		aseen[name] = true
		var raw json.RawMessage
		if ad.Decode(&raw) != nil {
			return nil, true, errorString("invalid configAck value")
		}
		switch name {
		case "domain":
			if json.Unmarshal(raw, &c.Domain) != nil {
				return nil, true, errorString("invalid configAck domain")
			}
		case "version":
			var v float64
			if json.Unmarshal(raw, &v) != nil || v != float64(int64(v)) {
				return nil, true, errorString("invalid configAck version")
			}
			c.Version = int64(v)
		default:
			return nil, true, errorString("unsupported configAck field")
		}
	}
	if end, e := ad.Token(); e != nil || end != json.Delim('}') {
		return nil, true, errorString("invalid configAck object")
	}
	var atrailing any
	if ad.Decode(&atrailing) != io.EOF {
		return nil, true, errorString("trailing configAck data")
	}
	if c.Domain != DeviceRuntimeWindowDomain || c.Version < 1 {
		return nil, true, errorString("invalid configAck claim")
	}
	return c, true, nil
}

// ConfigVersionsSnapshot 从 301 环境快照 item 顶层解析 configVersions 块
// （docs/17 §4.4「设备域回报②」：端侧 SessionRuntime 会话建立自动上报，键 =
// 域短名 → 该域运行中生效版本）。返回 nil = 未携带（旧端设备，无回报能力）。
// 试点期严格单键 runtime_window 且为正整数；其他键/形态 = error（fail-closed，
// 服务端不猜不忽略）。
func ConfigVersionsSnapshot(item json.RawMessage) (map[string]int64, error) {
	var probe struct {
		ConfigVersions json.RawMessage `json:"configVersions"`
	}
	if err := json.Unmarshal(item, &probe); err != nil {
		return nil, nil // 301 载荷解析失败按既有路径处理，不属本块职责
	}
	if len(probe.ConfigVersions) == 0 {
		return nil, nil
	}
	d := json.NewDecoder(strings.NewReader(string(probe.ConfigVersions)))
	if start, e := d.Token(); e != nil || start != json.Delim('{') {
		return nil, errorString("configVersions must be an object")
	}
	out := map[string]int64{}
	seen := map[string]bool{}
	for d.More() {
		key, e := d.Token()
		if e != nil {
			return nil, errorString("invalid configVersions object")
		}
		name, ok := key.(string)
		if !ok || seen[name] {
			return nil, errorString("duplicate configVersions key")
		}
		seen[name] = true
		var raw json.RawMessage
		if d.Decode(&raw) != nil {
			return nil, errorString("invalid configVersions value")
		}
		var v float64
		if json.Unmarshal(raw, &v) != nil || v != float64(int64(v)) {
			return nil, errorString("invalid configVersions version")
		}
		if name != DeviceRuntimeWindowDomain {
			return nil, errorString("unknown configVersions domain (pilot: runtime_window only)")
		}
		out[name] = int64(v)
	}
	if end, e := d.Token(); e != nil || end != json.Delim('}') {
		return nil, errorString("invalid configVersions object")
	}
	var trailing any
	if d.Decode(&trailing) != io.EOF {
		return nil, errorString("trailing configVersions data")
	}
	return out, nil
}
