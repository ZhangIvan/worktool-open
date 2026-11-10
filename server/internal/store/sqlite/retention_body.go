package sqlite

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"strings"
)

// ValidateRetentionBody follows current Android flat 503/messageList/corpList/nameList
// shapes. It does not treat a nonempty body as execution success.
func ValidateRetentionBody(item json.RawMessage) error {
	if len(item) > 128<<10 {
		return errors.New("query body exceeds candidate limit")
	}
	dec := json.NewDecoder(bytes.NewReader(item))
	if err := retentionUniqueJSON(dec); err != nil {
		return err
	}
	if _, err := dec.Token(); err != io.EOF {
		return errors.New("trailing query JSON")
	}
	var m map[string]json.RawMessage
	if json.Unmarshal(item, &m) != nil || m == nil {
		return errors.New("query body must be object")
	}
	var typ int
	if json.Unmarshal(m["type"], &typ) != nil {
		return errors.New("query type required")
	}
	allowed := map[string]bool{"type": true, "messageId": true}
	fields := []string{}
	switch typ {
	case 508:
		var marker struct {
			Type    int `json:"type"`
			Version int `json:"queryResultVersion"`
		}
		if json.Unmarshal(item, &marker) != nil || marker.Type != 508 || marker.Version != 1 || len(m) != 2 {
			return errors.New("invalid multi-query parent marker")
		}
		return nil
	case 514:
		return ValidateLog514Body(item)
	case 504:
		fields = []string{"groupName", "qrcode", "extraText"}
	case 503:
		fields = []string{"name", "corporation", "alias", "gender", "job", "phone", "showName", "sumInfo", "workSign"}
	case 505:
		fields = []string{"messageList"}
	case 506:
		fields = []string{"corpList"}
	case 507:
		fields = []string{"nameList"}
	default:
		return errors.New("unsupported retained query type")
	}
	for _, k := range fields {
		allowed[k] = true
		raw, ok := m[k]
		if !ok || string(raw) == "null" {
			return errors.New("query shape missing field")
		}
		if typ == 503 || typ == 504 {
			var s string
			if bytes.Equal(bytes.TrimSpace(raw), []byte("null")) || json.Unmarshal(raw, &s) != nil || len(s) > 16384 || (typ == 504 && (strings.TrimSpace(s) == "" || (k == "extraText" && s != "239"))) || (typ == 503 && len(s) > 1024) {
				return errors.New("invalid query string")
			}
		} else {
			var ss []json.RawMessage
			if json.Unmarshal(raw, &ss) != nil || ss == nil || len(ss) > 1000 {
				return errors.New("invalid query list")
			}
			for _, raw := range ss {
				var s string
				if bytes.Equal(bytes.TrimSpace(raw), []byte("null")) || json.Unmarshal(raw, &s) != nil {
					return errors.New("invalid query list string")
				}
				if len(s) > 1024 {
					return errors.New("query list string exceeds limit")
				}
			}
		}
	}
	for k := range m {
		if !allowed[k] {
			return errors.New("unsupported query body field")
		}
	}
	if raw, ok := m["messageId"]; ok {
		var s string
		if bytes.Equal(bytes.TrimSpace(raw), []byte("null")) || json.Unmarshal(raw, &s) != nil || len(s) > 1024 {
			return errors.New("invalid query messageId")
		}
	}
	return nil
}

func retentionUniqueJSON(d *json.Decoder) error {
	t, e := d.Token()
	if e != nil {
		return e
	}
	delim, ok := t.(json.Delim)
	if !ok {
		return nil
	}
	switch delim {
	case '{':
		seen := map[string]bool{}
		for d.More() {
			k, e := d.Token()
			if e != nil {
				return e
			}
			key, ok := k.(string)
			if !ok || seen[key] {
				return errors.New("duplicate query JSON key")
			}
			seen[key] = true
			if e = retentionUniqueJSON(d); e != nil {
				return e
			}
		}
		_, e = d.Token()
		return e
	case '[':
		for d.More() {
			if e = retentionUniqueJSON(d); e != nil {
				return e
			}
		}
		_, e = d.Token()
		return e
	default:
		return errors.New("invalid query JSON delimiter")
	}
}
