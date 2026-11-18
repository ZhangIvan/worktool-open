package api

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"path/filepath"
	"strconv"
	"testing"
	"time"
)

// Unlike newReceiver, this test never calls Go Sign or VerifySign to decide
// validity. Python stdlib HMAC consumes exact bytes captured over loopback HTTP.
func TestOutboxPythonIndependentSignature(t *testing.T) {
	var python string
	for _, name := range []string{"python3", "python"} {
		path, err := exec.LookPath(name)
		probeCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		probeErr := err
		if err == nil {
			probeErr = exec.CommandContext(probeCtx, path, "-I", "-c", "import sys; sys.exit(0 if sys.version_info.major == 3 else 1)").Run()
		}
		cancel()
		if probeErr == nil {
			python = path
			break
		}
	}
	if python == "" {
		t.Skip("Runnable Python 3 required for independent callback verification")
	}
	for _, aliases := range []bool{false, true} {
		t.Run(map[bool]string{false: "raw", true: "compat"}[aliases], func(t *testing.T) {
			db := newOutboxDB(t)
			ctx := context.Background()
			const secret = "synthetic-independent-callback-only"
			now := time.UnixMilli(1800000000123).UTC()
			captured := make(chan map[string]string, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				body, e := io.ReadAll(r.Body)
				if e != nil {
					w.WriteHeader(400)
					return
				}
				captured <- map[string]string{"bodyBase64": base64.StdEncoding.EncodeToString(body), "timestamp": r.Header.Get("X-WT-Timestamp"), "signature": r.Header.Get("X-WT-Signature"), "secret": secret}
				w.WriteHeader(200)
			}))
			defer srv.Close()
			payload := map[string]any{"commandId": "synthetic-cross-language", "commandType": 507, "errorCode": 0, "type": "exec_result", "note": "synthetic unicode \u2603 <&> \n only", "at": now.UnixMilli()}
			if e := db.EnqueueOutbox(ctx, nil, "exec_result", "synthetic-cross-language", payload, now); e != nil {
				t.Fatal(e)
			}
			worker, e := NewOutboxWorker(db, OutboxConfig{CallbackURL: srv.URL, CallbackSecret: secret, CompatAliases: &aliases, Now: func() time.Time { return now }}, testLogger{t})
			if e != nil {
				t.Fatal(e)
			}
			if e = worker.DeliverDue(ctx); e != nil {
				t.Fatal(e)
			}
			var capture map[string]string
			select {
			case capture = <-captured:
			default:
				t.Fatal("production outbox made no HTTP delivery")
			}
			if capture["timestamp"] != strconv.FormatInt(now.UnixMilli(), 10) {
				t.Fatal("unexpected wire timestamp")
			}
			body, e := base64.StdEncoding.DecodeString(capture["bodyBase64"])
			if e != nil {
				t.Fatal(e)
			}
			var decoded map[string]any
			if e = json.Unmarshal(body, &decoded); e != nil {
				t.Fatal(e)
			}
			_, projected := decoded["messageId"]
			if projected != aliases {
				t.Fatal("wrong payload projection path", string(body))
			}
			input, e := json.Marshal(capture)
			if e != nil {
				t.Fatal(e)
			}
			verifyCtx, cancel := context.WithTimeout(ctx, 15*time.Second)
			defer cancel()
			cmd := exec.CommandContext(verifyCtx, python, "-I", filepath.Join("testdata", "callback_hmac_verify.py"))
			cmd.Stdin = bytes.NewReader(input)
			output, e := cmd.CombinedOutput()
			if e != nil {
				t.Fatalf("independent verifier failed: %v %s", e, output)
			}
			rows, e := db.OutboxByStatus(ctx, "delivered")
			if e != nil || len(rows) != 1 || rows[0].Attempts != 1 {
				t.Fatalf("delivery state: %v %v", rows, e)
			}
			t.Logf("synthetic wire capture: %s", input)
			t.Logf("Python verification: %s", output)
		})
	}
}
