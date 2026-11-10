// 三处 dodDeferred 回调缺口闭环回归（S1/S2/S3，2026-11-10 回调车道）：
//   - S1 type 5/6 上线/下线：HandleSessionEvent（gateway SessionEventHook 的
//     api 半边）触发/开关/注册门/HTTP 投递+签名；
//   - S2 type=0 群二维码：504 通道结构化推送 → group_qrcode 行 → type=0 绑定
//     投递（正例/载荷缺字段/开关关/关联失配/type=0 未注册）；
//   - S3 文件上传结果：/fileUpload/upload 成功与失败终态 → QA callbackUrl 投递
//     （成功全字段；失败含 errorCode/errorReason；未注册/开关关不推）。
// 装配与 events_test.go 同型：真 SQLite + loopback httptest 接收器（HMAC 验签），
// 按真实落库与真实 HTTP 投递断言。
package api

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

// seedDevice 落一条设备行（S1：deviceId→robot 解析；robotID 空 = 不绑定）。
func seedDevice(t *testing.T, db *sqlite.DB, deviceID, robotID string) {
	t.Helper()
	now := time.Now().UTC().UnixMilli()
	var err error
	if robotID == "" {
		_, err = db.Exec(context.Background(),
			`INSERT INTO devices(device_id, paired_at, updated_at) VALUES (?,?,?)`, deviceID, now, now)
	} else {
		_, err = db.Exec(context.Background(),
			`INSERT INTO devices(device_id, robot_id, paired_at, updated_at) VALUES (?,?,?,?)`, deviceID, robotID, now, now)
	}
	if err != nil {
		t.Fatal(err)
	}
}

// ---- S1：type 5/6 上线/下线回调 ----

// TestSessionEventCallbackOnlineOffline：上线/下线各 enqueue 一行 → per-robot
// type=5/6 绑定投递（HMAC 验签通过，body {robotId,type,timestamp} 逐字段断言）。
func TestSessionEventCallbackOnlineOffline(t *testing.T) {
	s, db := newEventsServer(t)
	const secret = "s1-secret"
	rcv := newReceiver(t, secret, 0)
	bindRobotCallback(t, db, "robot-s1", openapiCallbackTypeOnline, rcv.srv.URL+"/callback")
	bindRobotCallback(t, db, "robot-s1", openapiCallbackTypeOffline, rcv.srv.URL+"/callback")
	seedDevice(t, db, "dev-s1", "robot-s1")
	w, err := NewOutboxWorker(db, OutboxConfig{CallbackSecret: secret}, testLogger{t})
	if err != nil {
		t.Fatal(err)
	}

	s.HandleSessionEvent(context.Background(), "dev-s1", true)
	rows := outboxRowsByKind(t, db, outboxKindSessionEvent)
	if len(rows) != 1 || rows[0].CommandID != "dev-s1" {
		t.Fatalf("上线应落 1 行 session_event（CommandID=目标键 dev-s1）: %+v", rows)
	}
	s.HandleSessionEvent(context.Background(), "dev-s1", false)
	if rows = outboxRowsByKind(t, db, outboxKindSessionEvent); len(rows) != 2 {
		t.Fatalf("下线应累计 2 行: %d", len(rows))
	}

	deliverAll(t, w)
	if rcv.attempts() != 2 || rcv.badSignSeen {
		t.Fatalf("上线+下线应各投递一次且验签通过: attempts=%d badSign=%v", rcv.attempts(), rcv.badSignSeen)
	}
	// body 逐字段断言（键序无关）：{robotId, type, timestamp}——不发明字段。
	for i, wantType := range []int{openapiCallbackTypeOnline, openapiCallbackTypeOffline} {
		var got map[string]any
		if err := json.Unmarshal([]byte(rcv.gotBodies[i]), &got); err != nil {
			t.Fatalf("body[%d] 非法 JSON: %v", i, err)
		}
		if len(got) != 3 || got["robotId"] != "robot-s1" || got["type"] != float64(wantType) {
			t.Fatalf("body[%d] 契约漂移（{{robotId,type,timestamp}} 且不发明字段）: %s", i, rcv.gotBodies[i])
		}
		if ts, ok := got["timestamp"].(float64); !ok || ts <= 0 {
			t.Fatalf("body[%d] timestamp 须为正毫秒: %s", i, rcv.gotBodies[i])
		}
	}
	delivered, _ := db.OutboxByStatus(context.Background(), "delivered")
	if len(delivered) != 2 {
		t.Fatalf("两行应 delivered: %d", len(delivered))
	}
}

// TestSessionEventCallbackNegative：总门关/设备未绑 robot/该 type 未注册 → 不落行。
func TestSessionEventCallbackNegative(t *testing.T) {
	t.Run("总门关不落行", func(t *testing.T) {
		s, db := newEventsServer(t)
		setEventSwitches(t, db, false, false)
		bindRobotCallback(t, db, "robot-g", openapiCallbackTypeOnline, "http://127.0.0.1:9/callback")
		seedDevice(t, db, "dev-g", "robot-g")
		s.HandleSessionEvent(context.Background(), "dev-g", true)
		if rows := outboxRowsByKind(t, db, outboxKindSessionEvent); len(rows) != 0 {
			t.Fatalf("pushEventCallback=false 不应落行: %d", len(rows))
		}
	})
	t.Run("设备未绑robot不落行", func(t *testing.T) {
		s, db := newEventsServer(t)
		bindRobotCallback(t, db, "robot-x", openapiCallbackTypeOnline, "http://127.0.0.1:9/callback")
		seedDevice(t, db, "dev-norobot", "")
		s.HandleSessionEvent(context.Background(), "dev-norobot", true)
		if rows := outboxRowsByKind(t, db, outboxKindSessionEvent); len(rows) != 0 {
			t.Fatalf("无 robot 绑定不应落行（不虚构 robotId）: %d", len(rows))
		}
		// 设备行缺失（未知 deviceId）同样不落行。
		s.HandleSessionEvent(context.Background(), "dev-unknown", true)
		if rows := outboxRowsByKind(t, db, outboxKindSessionEvent); len(rows) != 0 {
			t.Fatalf("未知设备不应落行: %d", len(rows))
		}
	})
	t.Run("该type未注册不落行", func(t *testing.T) {
		s, db := newEventsServer(t)
		bindRobotCallback(t, db, "robot-half", openapiCallbackTypeOffline, "http://127.0.0.1:9/callback")
		seedDevice(t, db, "dev-half", "robot-half")
		s.HandleSessionEvent(context.Background(), "dev-half", true) // 仅注册 type=6
		if rows := outboxRowsByKind(t, db, outboxKindSessionEvent); len(rows) != 0 {
			t.Fatalf("type=5 未注册不应落上线行（不注册不推）: %d", len(rows))
		}
		s.HandleSessionEvent(context.Background(), "dev-half", false)
		if rows := outboxRowsByKind(t, db, outboxKindSessionEvent); len(rows) != 1 {
			t.Fatalf("type=6 已注册应落下线行: %d", len(rows))
		}
	})
}

// ---- S2：type=0 群二维码回调（504 通道） ----

// seedCommand504 播种一条 type=504 指令行（seedCommand 建行后改型；源关联校验
// 要求 cmd.CommandType==504，投递路由经 commands.target 反查）。
func seedCommand504(t *testing.T, db *sqlite.DB, commandID, target string) {
	t.Helper()
	seedCommand(t, db, commandID, target)
	if _, err := db.Exec(context.Background(),
		`UPDATE commands SET command_type = 504 WHERE command_id = ?`, commandID); err != nil {
		t.Fatal(err)
	}
}

// TestGroupQRCodeCallbackDispatch：504 结构化推送 → group_qrcode 行 → type=0
// 绑定投递（body {type:0, groupName, qrCode, messageId}；HMAC 验签通过）。
func TestGroupQRCodeCallbackDispatch(t *testing.T) {
	s, db := newEventsServer(t)
	const secret = "s2-secret"
	rcv := newReceiver(t, secret, 0)
	bindRobotCallback(t, db, "robot-qr", openapiCallbackTypeGroupQRCode, rcv.srv.URL+"/callback")
	seedDevice(t, db, "dev-qr", "robot-qr")
	seedCommand504(t, db, "cmd-qr-1", "dev-qr")
	w, err := NewOutboxWorker(db, OutboxConfig{CallbackSecret: secret}, testLogger{t})
	if err != nil {
		t.Fatal(err)
	}

	frame := `[{"type":504,"groupName":"交付群","qrcode":"https://qr.example/g","extraText":"504"}]`
	n, err := s.HandleEventFrameItems(context.Background(), "dev-qr", "cmd-qr-1", json.RawMessage(frame))
	if err != nil || n != 1 {
		t.Fatalf("504 推送应 enqueue 1 行: n=%d err=%v", n, err)
	}
	rows := outboxRowsByKind(t, db, outboxKindGroupQRCode)
	if len(rows) != 1 || rows[0].CommandID != "cmd-qr-1" {
		t.Fatalf("group_qrcode 行路由键应为指令号: %+v", rows)
	}
	deliverAll(t, w)
	if rcv.attempts() != 1 || rcv.badSignSeen {
		t.Fatalf("应投递 type=0 绑定一次且验签通过: attempts=%d badSign=%v", rcv.attempts(), rcv.badSignSeen)
	}
	var got map[string]any
	if err := json.Unmarshal([]byte(rcv.gotBodies[0]), &got); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{
		"type": float64(openapiCallbackTypeGroupQRCode), "groupName": "交付群",
		"qrCode": "https://qr.example/g", "messageId": "cmd-qr-1",
	}
	if len(got) != len(want) {
		t.Fatalf("body 字段集漂移: %s", rcv.gotBodies[0])
	}
	for k, v := range want {
		if got[k] != v {
			t.Fatalf("字段 %s = %v, want %v（body=%s）", k, got[k], v, rcv.gotBodies[0])
		}
	}
}

// TestGroupQRCodeCallbackNegative：缺码/开关关/源关联失配/type=0 未注册。
func TestGroupQRCodeCallbackNegative(t *testing.T) {
	item := func(fields string) json.RawMessage {
		return json.RawMessage(`[{"type":504,` + fields + `}]`)
	}
	t.Run("缺qrcode审计不落行", func(t *testing.T) {
		s, db := newEventsServer(t)
		seedDevice(t, db, "dev-qr-n1", "robot-qr-n")
		seedCommand504(t, db, "cmd-qr-n1", "dev-qr-n1")
		n, err := s.HandleEventFrameItems(context.Background(), "dev-qr-n1", "cmd-qr-n1",
			item(`"groupName":"交付群"`))
		if err != nil || n != 0 {
			t.Fatalf("缺码不推送: n=%d err=%v", n, err)
		}
		if rows := outboxRowsByKind(t, db, outboxKindGroupQRCode); len(rows) != 0 {
			t.Fatalf("缺码不应落行: %d", len(rows))
		}
		audits, _ := db.QueryDump(context.Background(),
			`SELECT COUNT(*) FROM audit_log WHERE kind='event_callback_invalid'`)
		if audits[0][0] == "0" {
			t.Fatal("缺码应留 event_callback_invalid 审计")
		}
	})
	t.Run("总门关不落行", func(t *testing.T) {
		s, db := newEventsServer(t)
		setEventSwitches(t, db, false, false)
		seedDevice(t, db, "dev-qr-n2", "robot-qr-n2")
		seedCommand504(t, db, "cmd-qr-n2", "dev-qr-n2")
		n, err := s.HandleEventFrameItems(context.Background(), "dev-qr-n2", "cmd-qr-n2",
			item(`"groupName":"交付群","qrcode":"https://qr.example/x"`))
		if err != nil || n != 0 {
			t.Fatalf("开关关不推送: n=%d err=%v", n, err)
		}
		if rows := outboxRowsByKind(t, db, outboxKindGroupQRCode); len(rows) != 0 {
			t.Fatalf("开关关不应落行: %d", len(rows))
		}
	})
	t.Run("源关联失配审计不落行", func(t *testing.T) {
		s, db := newEventsServer(t)
		seedDevice(t, db, "dev-qr-n3", "robot-qr-n3")
		seedCommand(t, db, "cmd-other-dev", "dev-other") // 指令属其他设备
		if _, err := db.Exec(context.Background(),
			`UPDATE commands SET command_type = 504 WHERE command_id = 'cmd-other-dev'`); err != nil {
			t.Fatal(err)
		}
		n, err := s.HandleEventFrameItems(context.Background(), "dev-qr-n3", "cmd-other-dev",
			item(`"groupName":"交付群","qrcode":"https://qr.example/y"`))
		if err != nil || n != 0 {
			t.Fatalf("源关联失配不推送: n=%d err=%v", n, err)
		}
		if rows := outboxRowsByKind(t, db, outboxKindGroupQRCode); len(rows) != 0 {
			t.Fatalf("关联失配不应落行: %d", len(rows))
		}
	})
	t.Run("type0未注册行转skipped", func(t *testing.T) {
		s, db := newEventsServer(t)
		seedDevice(t, db, "dev-qr-n4", "robot-qr-n4")
		seedCommand504(t, db, "cmd-qr-n4", "dev-qr-n4")
		bindRobotCallback(t, db, "robot-qr-n4", openapiCallbackTypeNewMessage, "http://127.0.0.1:9/callback") // 仅 type=11
		w, err := NewOutboxWorker(db, OutboxConfig{CallbackSecret: "s"}, testLogger{t})                         // 无全局 URL
		if err != nil {
			t.Fatal(err)
		}
		if n, err := s.HandleEventFrameItems(context.Background(), "dev-qr-n4", "cmd-qr-n4",
			item(`"groupName":"交付群","qrcode":"https://qr.example/z"`)); err != nil || n != 1 {
			t.Fatalf("应落行（绑定判定在投递侧）: n=%d err=%v", n, err)
		}
		if err := w.DeliverDue(context.Background()); err != nil {
			t.Fatal(err)
		}
		skipped, _ := db.OutboxByStatus(context.Background(), "skipped")
		if len(skipped) != 1 {
			t.Fatalf("type=0 未注册且无全局 URL → 行应转 skipped 终态（不积压）: %+v", skipped)
		}
	})
}

// ---- S3：文件上传结果回调 ----

// seedRobotSettings 直写 QA 面设置（robotInfo/update 等价落库；回调车道测试 shortcut）。
func seedRobotSettings(t *testing.T, f *openapiFixture, robotID string, openCallback int, callbackURL string) {
	t.Helper()
	if _, err := f.db.Exec(context.Background(), `
INSERT INTO openapi_robot_settings(robot_id, open_callback, reply_all, callback_url, updated_ms)
VALUES (?,?,?,?,?)
ON CONFLICT(robot_id) DO UPDATE SET open_callback=excluded.open_callback,
 callback_url=excluded.callback_url, updated_ms=excluded.updated_ms`,
		robotID, openCallback, "N", callbackURL, time.Now().UTC().UnixMilli()); err != nil {
		t.Fatal(err)
	}
}

// TestUploadResultCallbackSuccessAndFailure：成功终态推全字段（fileId/fileName/
// size/sha256/url/success=true）；失败终态（空文件 400）也推（含 errorCode/
// errorReason）；均 HMAC 验签通过。
func TestUploadResultCallbackSuccessAndFailure(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	const secret = "s3-secret"
	rcv := newReceiver(t, secret, 0)
	seedRobotSettings(t, f, f.robot, 1, rcv.srv.URL+"/callback")
	w, err := NewOutboxWorker(f.db, OutboxConfig{CallbackSecret: secret}, testLogger{t})
	if err != nil {
		t.Fatal(err)
	}

	// 成功上传（20B）。
	st, env := fileUpload(t, f, f.robot, []byte("01234567890123456789"))
	if st != http.StatusOK {
		t.Fatalf("上传应 200，got %d %v", st, env)
	}
	// 失败上传（空文件 400）——失败也推。
	st, env = fileUpload(t, f, f.robot, []byte{})
	if st != http.StatusBadRequest {
		t.Fatalf("空文件应 400，got %d %v", st, env)
	}
	rows := outboxRowsByKind(t, f.db, outboxKindUploadResult)
	if len(rows) != 2 {
		t.Fatalf("成功+失败应各落 1 行 upload_result: %d", len(rows))
	}
	deliverAll(t, w)
	if rcv.attempts() != 2 || rcv.badSignSeen {
		t.Fatalf("成功与失败应各投递一次且验签通过: attempts=%d badSign=%v", rcv.attempts(), rcv.badSignSeen)
	}

	var okBody, failBody map[string]any
	if err := json.Unmarshal([]byte(rcv.gotBodies[0]), &okBody); err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal([]byte(rcv.gotBodies[1]), &failBody); err != nil {
		t.Fatal(err)
	}
	if okBody["type"] != outboxKindUploadResult || okBody["robotId"] != f.robot || okBody["success"] != true {
		t.Fatalf("成功 body 基础字段漂移: %s", rcv.gotBodies[0])
	}
	if okBody["fileName"] != "shot.png" || okBody["size"] != float64(20) ||
		okBody["fileId"] == nil || okBody["sha256"] == nil || !strings.Contains(okBody["url"].(string), "/files/") {
		t.Fatalf("成功 body 应含上传结果全字段: %s", rcv.gotBodies[0])
	}
	if failBody["success"] != false || failBody["errorCode"] != float64(openapiUpstreamIllegalData) ||
		!strings.Contains(failBody["errorReason"].(string), "文件为空") {
		t.Fatalf("失败 body 应含错误信息（errorCode/errorReason）: %s", rcv.gotBodies[1])
	}
	if _, has := failBody["url"]; has {
		t.Fatalf("失败 body 不应虚构 url: %s", rcv.gotBodies[1])
	}
}

// TestUploadResultCallbackNegative：openCallback=0 / 未登记 / 总门关 → 不落行。
func TestUploadResultCallbackNegative(t *testing.T) {
	uploadOnce := func(t *testing.T, f *openapiFixture) {
		t.Helper()
		f.api.FileDir = t.TempDir()
		st, env := fileUpload(t, f, f.robot, []byte("payload"))
		if st != http.StatusOK {
			t.Fatalf("上传应 200，got %d %v", st, env)
		}
	}
	t.Run("openCallback关不落行", func(t *testing.T) {
		f := newOpenAPIFixture(t)
		seedRobotSettings(t, f, f.robot, 0, "http://127.0.0.1:9/callback")
		uploadOnce(t, f)
		if rows := outboxRowsByKind(t, f.db, outboxKindUploadResult); len(rows) != 0 {
			t.Fatalf("openCallback=0 不应落行: %d", len(rows))
		}
	})
	t.Run("未登记不落行", func(t *testing.T) {
		f := newOpenAPIFixture(t)
		uploadOnce(t, f) // 无 openapi_robot_settings 行
		if rows := outboxRowsByKind(t, f.db, outboxKindUploadResult); len(rows) != 0 {
			t.Fatalf("未登记 callbackUrl 不应落行（不注册不推）: %d", len(rows))
		}
	})
	t.Run("总门关不落行", func(t *testing.T) {
		f := newOpenAPIFixture(t)
		// openapiFixture 不建 admin_settings（newEventsServer 才建）——开关 KV 表
		// 幂等共建（DDL 镜像同源）。
		if _, err := f.db.Exec(context.Background(), `CREATE TABLE IF NOT EXISTS admin_settings (
		  key TEXT PRIMARY KEY, value TEXT NOT NULL, updated_ms INTEGER NOT NULL)`); err != nil {
			t.Fatal(err)
		}
		setEventSwitches(t, f.db, false, false)
		seedRobotSettings(t, f, f.robot, 1, "http://127.0.0.1:9/callback")
		uploadOnce(t, f)
		if rows := outboxRowsByKind(t, f.db, outboxKindUploadResult); len(rows) != 0 {
			t.Fatalf("pushEventCallback=false 不应落行: %d", len(rows))
		}
	})
}
