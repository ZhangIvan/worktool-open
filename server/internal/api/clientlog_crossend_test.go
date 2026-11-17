package api

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

// TestClientLogUploadConsumesKotlinProducedBytes（WP-8 2026-11-17）：510 双端真字节
// 闭环的 Go 消费侧。testdata/clientlog-kotlin-actual.multipart 是 Android
// DevicePortImpls.LogUpload（真实 OkHttp 生产者，JVM 合成环境）一次实际请求的
// 原字节（含该次 boundary；provenance 见 testdata/clientlog-crossend-provenance.txt）。
// 本测试把原字节 + 原 Content-Type 经完整鉴权链送入生产 handler，断言 200、
// 审计与落盘 zip 字节与请求内 file part 逐字节一致；响应原字节以日志行输出，
// 供 Kotlin 回放 fixture 生成（R0 recovery 同款导出纪律，不写测试外路径）。
func TestClientLogUploadConsumesKotlinProducedBytes(t *testing.T) {
	raw, err := os.ReadFile("testdata/clientlog-kotlin-actual.multipart")
	if err != nil {
		t.Fatalf("读 Kotlin 实产 multipart 失败: %v", err)
	}
	sum := sha256.Sum256(raw)
	if got := hex.EncodeToString(sum[:]); got != "0bfa1861d2d7413a0bf3919a86983870d27169882165f29d471a4e55c9e4a667" {
		t.Fatalf("Kotlin multipart 摘要漂移: %s", got)
	}
	contentType := strings.TrimSpace(string(mustRead(t, "testdata/clientlog-kotlin-actual.contenttype")))
	if !strings.HasPrefix(contentType, "multipart/form-data; boundary=") {
		t.Fatalf("Content-Type 形状异常: %q", contentType)
	}
	// 从原字节解析 file part 内容（与 handler 同标准的 multipart 解析）。
	zipBytes := extractFilePart(t, raw, contentType)

	f := newOpenAPIFixture(t)
	f.api.FileDir = t.TempDir()
	const device = "synthetic-device-e2e"
	token := clientlogTestDevice(t, f, device, f.robot)

	req, err := http.NewRequest(http.MethodPost, f.srv.URL+"/robot/clientLog/upload", strings.NewReader(string(raw)))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", contentType)
	req.Header.Set("X-Device-ID", device)
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Idempotency-Key", "clog-crossend-1")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	bodyBytes, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	rec := httptest.NewRecorder()
	rec.Code = resp.StatusCode
	rec.Body.Write(bodyBytes)
	if rec.Code != http.StatusOK {
		t.Fatalf("Kotlin 实产字节上传 = %d body=%s", rec.Code, rec.Body.String())
	}
	var envelope struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    struct {
			FileID string `json:"fileId"`
			Size   int    `json:"size"`
		} `json:"data"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &envelope); err != nil || envelope.Code != 0 {
		t.Fatalf("响应信封异常: %v %s", err, rec.Body.String())
	}
	if envelope.Data.Size != len(zipBytes) {
		t.Fatalf("落盘 size=%d, file part=%d", envelope.Data.Size, len(zipBytes))
	}
	// fileId 必须是纯 UUID 形态（防路径拼接注入），再读落盘 zip 比对。
	if !regexp.MustCompile(`^[0-9a-f-]{36}$`).MatchString(envelope.Data.FileID) {
		t.Fatalf("fileId 形状异常: %q", envelope.Data.FileID)
	}
	stored, err := os.ReadFile(filepath.Join(f.api.FileDir, "clientlogs", envelope.Data.FileID+".zip"))
	if err != nil {
		t.Fatalf("读落盘 zip: %v", err)
	}
	if string(stored) != string(zipBytes) {
		t.Fatal("落盘 zip 与 Kotlin file part 字节不一致")
	}
	rows, _ := f.db.QueryDump(context.Background(), `SELECT COUNT(*) FROM audit_log WHERE kind='clientlog_upload'`)
	if len(rows) != 1 || rows[0][0] != "1" {
		t.Fatalf("审计行缺失: %v", rows)
	}
	// 响应原字节以日志行输出（供 Kotlin 回放 fixture 生成；不写测试外路径）。
	t.Logf("GO_RESPONSE_BYTES=%s", rec.Body.Bytes())
}

func mustRead(t *testing.T, path string) []byte {
	t.Helper()
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func extractFilePart(t *testing.T, raw []byte, contentType string) []byte {
	t.Helper()
	boundary := strings.TrimPrefix(contentType, "multipart/form-data; boundary=")
	parts := strings.Split(string(raw), "--"+boundary)
	for _, part := range parts {
		if !strings.Contains(part, `name="file"`) {
			continue
		}
		seg := strings.SplitN(part, "\r\n\r\n", 2)
		if len(seg) != 2 {
			t.Fatal("file part 无正文分隔")
		}
		return []byte(strings.TrimSuffix(seg[1], "\r\n"))
	}
	t.Fatal("原字节中未找到 file part")
	return nil
}
