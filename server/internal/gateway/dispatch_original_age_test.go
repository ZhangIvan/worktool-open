package gateway_test

import (
	"cn.worktool.open/server/internal/scheduler"
	"context"
	"encoding/json"
	"testing"
	"time"
)

// Actual signed dispatch, not a helper fixture: original age must survive a fresh session signature.
func TestOrdinaryDispatchPreservesOriginalAge(t *testing.T) {
	for _, max := range []int{0, 2} {
		t.Run(map[int]string{0: "signed", 2: "encrypted"}[max], func(t *testing.T) {
			a := newTestApp(t)
			m := a.pairDevice(t)
			ctx := context.Background()
			created := time.Now().UTC().Add(-3 * time.Hour).Truncate(time.Millisecond)
			a.pipeline.Now = func() time.Time { return created }
			r, e := a.pipeline.Submit(ctx, scheduler.SubmitRequest{Target: m.deviceID, CommandType: 502, Payload: `{"type":502,"ts":9999999999999,"originalCreatedAt":9999999999999}`})
			if e != nil {
				t.Fatal(e)
			}
			a.pipeline.Now = time.Now
			c, sid := openV2Session(t, a, m, max, 0, 0, 1)
			frame := c.readFrame()
			meta, e := frame.V2Meta()
			if e != nil || meta.CommandID != r.CommandID {
				t.Fatal("wrong command", e)
			}
			plain := c.verifyServerFrame(frame, sid)
			var items []map[string]json.RawMessage
			if e = json.Unmarshal(plain, &items); e != nil || len(items) != 1 {
				t.Fatal("invalid dispatched body", e)
			}
			for _, key := range []string{"ts", "originalCreatedAt"} {
				var got int64
				if e = json.Unmarshal(items[0][key], &got); e != nil || got != created.UnixMilli() {
					t.Fatalf("%s did not preserve trusted creation time: %d error=%v", key, got, e)
				}
			}
			if time.Now().UnixMilli()-meta.Ts > 30000 {
				t.Fatal("transport timestamp must stay fresh")
			}
			// Original TTL=2h consumer can reject; server's 24h dispatch window still permits this command.
			var original int64
			_ = json.Unmarshal(items[0]["ts"], &original)
			if time.Now().UnixMilli()-original <= int64((2*time.Hour)/time.Millisecond) {
				t.Fatal("client expiry silently reset")
			}
		})
	}
}
