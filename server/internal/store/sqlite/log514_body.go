package sqlite

import (
	"bytes"
	"compress/gzip"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"unicode/utf8"
)

// Log contents stay compressed in protected retention. Decode only to validate bounds.
func ValidateLog514Body(item json.RawMessage) error {
	var m map[string]json.RawMessage
	if json.Unmarshal(item, &m) != nil {
		return errors.New("invalid514 retained body")
	}
	allowed := map[string]bool{"type": true, "errorCode": true, "log": true, "metaJson": true, "timeCost": true, "runTime": true, "messageId": true}
	for k := range m {
		if !allowed[k] {
			return errors.New("unknown514 retained field")
		}
	}
	var code *int
	if json.Unmarshal(m["errorCode"], &code) != nil || code == nil || *code != 0 {
		return errors.New("514 retained log requires actual success")
	}
	for _, key := range []string{"runTime", "messageId"} {
		if raw, ok := m[key]; ok {
			var value string
			if bytes.Equal(bytes.TrimSpace(raw), []byte("null")) || json.Unmarshal(raw, &value) != nil || len(value) > 1024 {
				return errors.New("invalid514 receipt text")
			}
		}
	}
	var log, meta string
	var cost int64
	if json.Unmarshal(m["log"], &log) != nil || log == "" || json.Unmarshal(m["metaJson"], &meta) != nil || meta == "" || bytes.Equal(m["timeCost"], []byte("null")) || json.Unmarshal(m["timeCost"], &cost) != nil || cost < 0 {
		return errors.New("invalid514 log metadata")
	}
	compressed, e := base64.StdEncoding.Strict().DecodeString(log)
	if e != nil || len(compressed) > 96<<10 {
		return errors.New("invalid514 compressed log")
	}
	reader := bytes.NewReader(compressed)
	gz, e := gzip.NewReader(reader)
	if e != nil {
		return errors.New("invalid514 gzip")
	}
	gz.Multistream(false)
	plain, e := io.ReadAll(io.LimitReader(gz, (256<<10)+1))
	ce := gz.Close()
	if e != nil || ce != nil || len(plain) > 256<<10 || !utf8.Valid(plain) || reader.Len() != 0 {
		return errors.New("invalid514 decompressed log")
	}
	dec := json.NewDecoder(bytes.NewBufferString(meta))
	if e = retentionUniqueJSON(dec); e != nil {
		return e
	}
	if _, e = dec.Token(); e != io.EOF {
		return errors.New("trailing514 metadata")
	}
	var data map[string]json.RawMessage
	if json.Unmarshal([]byte(meta), &data) != nil || data == nil {
		return errors.New("invalid514 metadata object")
	}
	permitted := map[string]bool{"compression": true, "encoding": true, "charset": true, "originalBytes": true, "compressedBytes": true, "payloadBytes": true, "truncated": true, "excludedSensitiveLines": true, "targetMessageId": true, "mode": true, "startTime": true, "endTime": true, "actualStartTime": true, "actualEndTime": true}
	for k, v := range data {
		if !permitted[k] {
			return errors.New("private or unknown514 metadata field")
		}
		if k == "originalBytes" || k == "compressedBytes" || k == "payloadBytes" || k == "excludedSensitiveLines" {
			var n int64
			if bytes.Equal(bytes.TrimSpace(v), []byte("null")) || json.Unmarshal(v, &n) != nil || n < 0 {
				return errors.New("invalid514 byte metadata")
			}
		} else if k != "truncated" {
			var value string
			if bytes.Equal(bytes.TrimSpace(v), []byte("null")) || json.Unmarshal(v, &value) != nil || len(value) > 1024 {
				return errors.New("invalid514 textual metadata")
			}
		}
	}
	for k, want := range map[string]string{"compression": "gzip", "encoding": "base64", "charset": "utf-8"} {
		var got string
		if json.Unmarshal(data[k], &got) != nil || got != want {
			return errors.New("unsupported514 encoding")
		}
	}
	var truncated *bool
	if json.Unmarshal(data["truncated"], &truncated) != nil || truncated == nil || *truncated {
		return errors.New("truncated514 cannot confirm log")
	}
	for k, want := range map[string]int{"originalBytes": len(plain), "compressedBytes": len(compressed), "payloadBytes": len(log)} {
		var n int
		if json.Unmarshal(data[k], &n) != nil || n != want {
			return errors.New("514 size metadata mismatch")
		}
	}
	return nil
}

func Validate514RawReceiptJSON(item json.RawMessage) error {
	if len(item) > 128<<10 {
		return errors.New("514 receipt exceeds body limit")
	}
	d := json.NewDecoder(bytes.NewReader(item))
	if e := retentionUniqueJSON(d); e != nil {
		return e
	}
	if _, e := d.Token(); e != io.EOF {
		return errors.New("trailing514 receipt")
	}
	return nil
}
