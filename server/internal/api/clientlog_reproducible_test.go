package api

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"testing"
)

// Opt-in cross-runtime fixture consumer. Inputs are emitted afresh by the current
// production Kotlin writer/upload body, not the historical checked-in sample.
func TestClientLogCurrentProducerBytesPersistAndExportResponse(t *testing.T) {
	dir := os.Getenv("WT_CLIENTLOG_EXPORT_DIR")
	if dir == "" {
		t.Skip("requires fresh Kotlin producer export directory")
	}
	read := func(name string) []byte {
		b, e := os.ReadFile(filepath.Join(dir, name))
		if e != nil {
			t.Fatal(e)
		}
		return b
	}
	raw, expected := read("request.multipart"), read("expected.zip")
	ct := string(read("request.contenttype"))
	media, params, e := mime.ParseMediaType(ct)
	if e != nil || media != "multipart/form-data" {
		t.Fatal("bad producer content type", ct, e)
	}
	mr := multipart.NewReader(bytes.NewReader(raw), params["boundary"])
	var names []string
	var file []byte
	for {
		p, e := mr.NextPart()
		if e == io.EOF {
			break
		}
		if e != nil {
			t.Fatal(e)
		}
		b, e := io.ReadAll(p)
		if e != nil {
			t.Fatal(e)
		}
		names = append(names, p.FormName())
		if p.FormName() == "file" {
			if p.FileName() != "synthetic-current.zip" {
				t.Fatal("filename drift")
			}
			file = b
		}
	}
	if len(names) != 3 || names[0] != "clientVersion" || names[1] != "deviceInfo" || names[2] != "file" || !bytes.Equal(file, expected) {
		t.Fatal("production multipart contract or exact file bytes changed", names)
	}
	zr, e := zip.NewReader(bytes.NewReader(expected), int64(len(expected)))
	if e != nil || len(zr.File) == 0 {
		t.Fatal("not a production ZIP", e)
	}
	rc, e := zr.File[0].Open()
	if e != nil {
		t.Fatal(e)
	}
	log, e := io.ReadAll(rc)
	rc.Close()
	if e != nil || !bytes.Equal(log, read("expected-log.txt")) {
		t.Fatal("writer-to-ZIP content drift", e)
	}
	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	const device = "synthetic-device-e2e"
	token := clientlogTestDevice(t, f, device, f.robot)
	req, e := http.NewRequest(http.MethodPost, f.srv.URL+"/robot/clientLog/upload", bytes.NewReader(raw))
	if e != nil {
		t.Fatal(e)
	}
	req.Header.Set("Content-Type", ct)
	req.Header.Set("X-Device-ID", device)
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Idempotency-Key", "synthetic-fresh-export")
	resp, e := http.DefaultClient.Do(req)
	if e != nil {
		t.Fatal(e)
	}
	body, e := io.ReadAll(resp.Body)
	resp.Body.Close()
	if e != nil || resp.StatusCode != 200 {
		t.Fatalf("actual upload failed: status=%d body=%s error=%v", resp.StatusCode, body, e)
	}
	var envelope struct {
		Code int `json:"code"`
		Data struct {
			FileID string `json:"fileId"`
			Size   int    `json:"size"`
		} `json:"data"`
	}
	if e = json.Unmarshal(body, &envelope); e != nil || envelope.Code != 0 || envelope.Data.Size != len(expected) || !regexp.MustCompile(`^[0-9a-f-]{36}$`).MatchString(envelope.Data.FileID) {
		t.Fatalf("invalid actual response: %s %v", body, e)
	}
	stored, e := os.ReadFile(filepath.Join(f.api.FileDir, "clientlogs", envelope.Data.FileID+".zip"))
	if e != nil || !bytes.Equal(stored, expected) {
		t.Fatal("stored ZIP differs from current producer bytes", e)
	}
	rows, e := f.db.QueryDump(context.Background(), `SELECT COUNT(*) FROM audit_log WHERE kind='clientlog_upload'`)
	if e != nil || len(rows) != 1 || rows[0][0] != "1" {
		t.Fatal("missing upload audit", rows, e)
	}
	write := func(name string, b []byte) {
		f, e := os.OpenFile(filepath.Join(dir, name), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if e != nil {
			t.Fatal(e)
		}
		_, e = f.Write(b)
		ce := f.Close()
		if e != nil || ce != nil {
			t.Fatal(e, ce)
		}
	}
	write("clientlog-response-go-actual.json", body)
	write("stored.zip", stored)
	sum := sha256.Sum256(stored)
	write("stored.sha256", []byte(hex.EncodeToString(sum[:])+"  stored.zip\n"))
}
