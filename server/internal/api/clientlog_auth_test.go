package api

import (
	"bytes"
	"cn.worktool.open/server/internal/gateway"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestClientLogAuthRejectsAnonymousBeforeWrite(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	_ = mw.WriteField("robotId", "synthetic-victim")
	p, _ := mw.CreateFormFile("file", "synthetic.zip")
	_, _ = p.Write([]byte("synthetic zip data"))
	_ = mw.Close()
	r := httptest.NewRequest("POST", "/robot/clientLog/upload?robotId=synthetic-victim", &body)
	r.Header.Set("Content-Type", mw.FormDataContentType())
	r.RemoteAddr = "192.0.2.1:12345"
	w := httptest.NewRecorder()
	f.api.HandleClientLogUpload(w, r)
	entries, _ := os.ReadDir(f.api.FileDir)
	rows, _ := f.db.QueryDump(context.Background(), "SELECT count(*) FROM clientlog_uploads")
	if w.Code != 401 || len(entries) != 0 || len(rows) != 1 || rows[0][0] != "0" {
		t.Fatalf("anonymous status=%d directoryEntries=%d rows=%v", w.Code, len(entries), rows)
	}
}

// These credentials exist only in temporary test databases and memory.
func clientlogTestDevice(t *testing.T, f *openapiFixture, device, robot string) string {
	t.Helper()
	sum := sha256.Sum256([]byte("synthetic-token:" + device))
	token := hex.EncodeToString(sum[:])
	err := f.db.UpsertDevice(context.Background(), sqlite.Device{DeviceID: device, RobotID: robot,
		DeviceName: "synthetic", Ed25519PublicKey: "synthetic-key:" + device, DeviceX25519Public: strings.Repeat("1", 64),
		TokenHash: sha256Hex(token), TokenVersion: 1, Status: "active", PairedAt: *f.now, UpdatedAt: *f.now})
	if err != nil {
		t.Fatal(err)
	}
	f.api.Hub.PutCred(&gateway.LiveCred{DeviceID: device, TokenHex: token, TokenVersion: 1})
	return token
}
func clientlogAuthRequest(f *openapiFixture, device, token, claim, peer string, data []byte) *httptest.ResponseRecorder {
	var b bytes.Buffer
	mw := multipart.NewWriter(&b)
	if claim != "" {
		_ = mw.WriteField("robotId", claim)
	}
	p, _ := mw.CreateFormFile("file", "../../synthetic.zip")
	_, _ = p.Write(data)
	_ = mw.Close()
	r := httptest.NewRequest("POST", "/robot/clientLog/upload", &b)
	r.Header.Set("Content-Type", mw.FormDataContentType())
	r.Header.Set("X-Device-ID", device)
	r.Header.Set("Authorization", "Bearer "+token)
	r.Header.Set("X-Forwarded-For", peer)
	r.Header.Set("Forwarded", "for="+peer)
	r.RemoteAddr = peer
	w := httptest.NewRecorder()
	f.api.HandleClientLogUpload(w, r)
	return w
}
func TestClientLogAuthCredentialsAndOwnership(t *testing.T) {
	for _, tc := range []string{"wrong", "other-device", "revoked", "deleted", "lost-live", "rotated", "unbound", "claim-other", "valid", "paused"} {
		t.Run(tc, func(t *testing.T) {
			f := newOpenAPIFixture(t)
			f.api.FileDir = t.TempDir()
			token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
			other := clientlogTestDevice(t, f, "synthetic-device-b", "synthetic-robot-b")
			claim := ""
			want := 401
			switch tc {
			case "wrong":
				token = strings.Repeat("0", 64)
			case "other-device":
				token = other
			case "revoked":
				_, _ = f.db.Exec(context.Background(), "UPDATE devices SET status='revoked' WHERE device_id='synthetic-device-a'")
			case "deleted":
				_, _ = f.db.DeleteDevice(context.Background(), "synthetic-device-a")
			case "lost-live":
				f.api.Hub.DropCred("synthetic-device-a")
			case "rotated":
				f.api.Hub.PutCred(&gateway.LiveCred{DeviceID: "synthetic-device-a", TokenHex: strings.Repeat("f", 64), TokenVersion: 2})
			case "unbound":
				_, _ = f.db.Exec(context.Background(), "UPDATE devices SET robot_id=NULL WHERE device_id='synthetic-device-a'")
				want = 403
			case "claim-other":
				claim = "synthetic-robot-b"
				want = 403
			case "valid":
				want = 200
			case "paused":
				_, _ = f.db.Exec(context.Background(), "UPDATE devices SET status='paused' WHERE device_id='synthetic-device-a'")
				want = 200
			}
			w := clientlogAuthRequest(f, "synthetic-device-a", token, claim, "192.0.2.1:1", []byte("synthetic zip"))
			if w.Code != want {
				t.Fatalf("status=%d want=%d body=%s", w.Code, want, w.Body)
			}
			entries, _ := os.ReadDir(f.api.FileDir)
			rows, _ := f.db.QueryDump(context.Background(), "SELECT robot_id FROM clientlog_uploads")
			if want != 200 && (len(entries) != 0 || len(rows) != 0) {
				t.Fatalf("rejected upload wrote files or rows: %d %v", len(entries), rows)
			}
			if want == 200 && (len(rows) != 1 || rows[0][0] != "synthetic-robot-a") {
				t.Fatalf("wrong principal: %v", rows)
			}
		})
	}
}
func TestClientLogAuthStablePeerLimit(t *testing.T) {
	for _, host := range []string{"192.0.2.8", "[2001:db8::8]"} {
		t.Run(host, func(t *testing.T) {
			f := newOpenAPIFixture(t)
			f.api.FileDir = t.TempDir()
			f.api.SetOpenAPIConfig(OpenAPIConfig{RateLimitPerMinute: 2})
			for i := 1; i <= 3; i++ {
				// No valid token: IP limit must still aggregate changing source ports.
				w := clientlogAuthRequest(f, "missing", "bad", "", fmt.Sprintf("%s:%d", host, i), []byte("synthetic"))
				want := 401
				if i == 3 {
					want = 429
				}
				if w.Code != want {
					t.Fatalf("request %d status=%d want=%d", i, w.Code, want)
				}
			}
		})
	}
}
func TestClientLogAuthQuotaConcurrent(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
	old := clientlogQuotaPerRobotPerDay
	clientlogQuotaPerRobotPerDay = 48
	defer func() { clientlogQuotaPerRobotPerDay = old }()
	var wg sync.WaitGroup
	statuses := make(chan int, 8)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			statuses <- clientlogAuthRequest(f, "synthetic-device-a", token, "", fmt.Sprintf("192.0.2.1:%d", i+1), []byte(strings.Repeat("x", 20))).Code
		}(i)
	}
	wg.Wait()
	close(statuses)
	count := 0
	for st := range statuses {
		if st == 200 {
			count++
		} else if st != 429 {
			t.Fatalf("status=%d", st)
		}
	}
	if count != 2 {
		t.Fatalf("successful uploads=%d want=2", count)
	}
	rows, _ := f.db.QueryDump(context.Background(), "SELECT sum(size) FROM clientlog_uploads")
	if len(rows) != 1 || rows[0][0] != "40" {
		t.Fatalf("quota overrun: %v", rows)
	}
}
func TestClientLogAuthDoesNotPublishDownload(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
	w := clientlogAuthRequest(f, "synthetic-device-a", token, "", "192.0.2.1:1", []byte("synthetic"))
	if w.Code != 200 {
		t.Fatal(w.Code)
	}
	rows, _ := f.db.QueryDump(context.Background(), "SELECT file_id FROM clientlog_uploads")
	for _, path := range []string{"/files/" + rows[0][0], "/clientlogs/" + rows[0][0] + ".zip", "/files/clientlogs/" + rows[0][0] + ".zip"} {
		resp, err := http.Get(f.srv.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != 404 {
			t.Fatalf("%s status=%d", path, resp.StatusCode)
		}
	}
}

type clientlogMutatingBody struct {
	io.Reader
	once   sync.Once
	mutate func()
}

func (b *clientlogMutatingBody) Read(p []byte) (int, error) {
	b.once.Do(b.mutate)
	return b.Reader.Read(p)
}
func (b *clientlogMutatingBody) Close() error { return nil }
func TestClientLogAuthRechecksAfterBody(t *testing.T) {
	for _, change := range []string{"binding", "revocation", "rotation", "live-loss"} {
		t.Run(change, func(t *testing.T) {
			f := newOpenAPIFixture(t)
			f.api.FileDir = t.TempDir()
			token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
			var body bytes.Buffer
			mw := multipart.NewWriter(&body)
			p, _ := mw.CreateFormFile("file", "synthetic.zip")
			_, _ = p.Write([]byte("synthetic"))
			_ = mw.Close()
			r := httptest.NewRequest("POST", "/robot/clientLog/upload", nil)
			r.Body = &clientlogMutatingBody{Reader: &body, mutate: func() {
				switch change {
				case "binding":
					_, _ = f.db.Exec(context.Background(), "UPDATE devices SET robot_id='synthetic-robot-b' WHERE device_id='synthetic-device-a'")
				case "revocation":
					_, _ = f.db.Exec(context.Background(), "UPDATE devices SET status='revoked' WHERE device_id='synthetic-device-a'")
				case "rotation":
					_, _ = f.db.Exec(context.Background(), "UPDATE devices SET token_version=2 WHERE device_id='synthetic-device-a'")
				case "live-loss":
					f.api.Hub.DropCred("synthetic-device-a")
				}
			}}
			r.Header.Set("Content-Type", mw.FormDataContentType())
			r.Header.Set("X-Device-ID", "synthetic-device-a")
			r.Header.Set("Authorization", "Bearer "+token)
			w := httptest.NewRecorder()
			f.api.HandleClientLogUpload(w, r)
			entries, _ := os.ReadDir(f.api.FileDir)
			if w.Code != 401 || len(entries) != 0 {
				t.Fatalf("status=%d files=%d", w.Code, len(entries))
			}
		})
	}
}
func TestClientLogAuthRejectsQueryClaimAndOpenAPIToken(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
	for _, tc := range []struct {
		token, path string
		want        int
	}{{token, "/robot/clientLog/upload?robotId=synthetic-other", 403}, {f.token, "/robot/clientLog/upload", 401}} {
		r := httptest.NewRequest("POST", tc.path, strings.NewReader("not parsed"))
		r.Header.Set("X-Device-ID", "synthetic-device-a")
		r.Header.Set("Authorization", "Bearer "+tc.token)
		w := httptest.NewRecorder()
		f.api.HandleClientLogUpload(w, r)
		if w.Code != tc.want {
			t.Fatalf("status=%d want=%d", w.Code, tc.want)
		}
	}
	entries, _ := os.ReadDir(f.api.FileDir)
	if len(entries) != 0 {
		t.Fatal("rejected request wrote files")
	}
}
func TestClientLogAuthRotationAndBindingUseCurrentPrincipal(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	old := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
	token := strings.Repeat("b", 64)
	_, err := f.db.Exec(context.Background(), "UPDATE devices SET token_hash=?, token_version=2, robot_id='synthetic-robot-b' WHERE device_id='synthetic-device-a'", sha256Hex(token))
	if err != nil {
		t.Fatal(err)
	}
	f.api.Hub.PutCred(&gateway.LiveCred{DeviceID: "synthetic-device-a", TokenHex: token, TokenVersion: 2})
	for _, tok := range []string{old, token} {
		w := clientlogAuthRequest(f, "synthetic-device-a", tok, "", "192.0.2.1:1", []byte("synthetic"))
		want := 200
		if tok == old {
			want = 401
		}
		if w.Code != want {
			t.Fatalf("status=%d want=%d", w.Code, want)
		}
	}
	rows, _ := f.db.QueryDump(context.Background(), "SELECT robot_id FROM clientlog_uploads")
	if len(rows) != 1 || rows[0][0] != "synthetic-robot-b" {
		t.Fatalf("principal=%v", rows)
	}
}
func TestClientLogAuthDeviceLimitAcrossPeers(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	f.api.SetOpenAPIConfig(OpenAPIConfig{RateLimitPerMinute: 2})
	token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
	for i := 1; i <= 3; i++ {
		w := clientlogAuthRequest(f, "synthetic-device-a", token, "", fmt.Sprintf("192.0.2.%d:1234", i), []byte("synthetic"))
		want := 200
		if i == 3 {
			want = 429
		}
		if w.Code != want {
			t.Fatalf("status=%d want=%d", w.Code, want)
		}
	}
}

func TestClientLogAuthOversizeRejectedWithoutWrite(t *testing.T) {
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
	w := clientlogAuthRequest(f, "synthetic-device-a", token, "", "192.0.2.1:1", bytes.Repeat([]byte("x"), openapiUploadMaxBytes+1))
	entries, _ := os.ReadDir(f.api.FileDir)
	rows, _ := f.db.QueryDump(context.Background(), "SELECT count(*) FROM clientlog_uploads")
	if w.Code != 400 || len(entries) != 0 || rows[0][0] != "0" {
		t.Fatalf("status=%d files=%d rows=%v", w.Code, len(entries), rows)
	}
}

func TestClientLogAuthConditionalInsertRejectsLateIdentityChange(t *testing.T) {
	for _, change := range []string{"binding", "revocation", "rotation"} {
		t.Run(change, func(t *testing.T) {
			f := newOpenAPIFixture(t)
			f.api.FileDir = t.TempDir()
			token := clientlogTestDevice(t, f, "synthetic-device-a", "synthetic-robot-a")
			changed := false
			// The existing clock seam is called after the synthetic file write, just
			// before the final conditional INSERT. No production-only test hook needed.
			f.api.Now = func() time.Time {
				files, _ := os.ReadDir(filepath.Join(f.api.FileDir, "clientlogs"))
				if !changed && len(files) > 0 {
					changed = true
					var err error
					switch change {
					case "binding":
						_, err = f.db.Exec(context.Background(), "UPDATE devices SET robot_id='synthetic-robot-b' WHERE device_id='synthetic-device-a'")
					case "revocation":
						_, err = f.db.Exec(context.Background(), "UPDATE devices SET status='revoked' WHERE device_id='synthetic-device-a'")
					case "rotation":
						_, err = f.db.Exec(context.Background(), "UPDATE devices SET token_hash=?, token_version=2 WHERE device_id='synthetic-device-a'", sha256Hex(strings.Repeat("c", 64)))
					}
					if err != nil {
						t.Fatal(err)
					}
				}
				return *f.now
			}
			w := clientlogAuthRequest(f, "synthetic-device-a", token, "", "192.0.2.1:1", []byte("synthetic"))
			files, _ := os.ReadDir(filepath.Join(f.api.FileDir, "clientlogs"))
			rows, _ := f.db.QueryDump(context.Background(), "SELECT count(*) FROM clientlog_uploads")
			if !changed || w.Code != 401 || len(files) != 0 || rows[0][0] != "0" {
				t.Fatalf("changed=%v status=%d remainingFiles=%d metadata=%v", changed, w.Code, len(files), rows)
			}
		})
	}
}
