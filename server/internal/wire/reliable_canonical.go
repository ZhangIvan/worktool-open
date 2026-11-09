package wire

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"strconv"
	"strings"
	"unicode/utf8"
)

// ReliableCanonical is a deliberately restricted new profile, not a change to
// legacy JCS: safe integer literals only, unique keys, and no replacement rune.
// The latter also rejects invalid UTF-8/lone surrogate decoding rather than
// allowing legacy canonicalization to truncate a string at U+FFFD.
func ReliableCanonical(raw []byte) ([]byte, error) {
	if !utf8.Valid(raw) {
		return nil, errors.New("invalid reliable UTF-8")
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.UseNumber()
	var walk func(int) error
	walk = func(depth int) error {
		if depth > 32 {
			return errors.New("reliable JSON depth exceeded")
		}
		token, err := d.Token()
		if err != nil {
			return err
		}
		switch v := token.(type) {
		case string:
			if strings.ContainsRune(v, utf8.RuneError) {
				return errors.New("replacement rune unsupported in reliable JSON")
			}
		case json.Number:
			n, err := strconv.ParseInt(string(v), 10, 64)
			if err != nil || n > 9007199254740991 || n < -9007199254740991 || strings.ContainsAny(string(v), ".eE") {
				return errors.New("reliable JSON numbers require safe integer literals")
			}
		case json.Delim:
			if v == '{' {
				seen := map[string]bool{}
				for d.More() {
					k, err := d.Token()
					if err != nil {
						return err
					}
					key, ok := k.(string)
					if !ok || seen[key] || strings.ContainsRune(key, utf8.RuneError) {
						return errors.New("invalid/duplicate reliable key")
					}
					seen[key] = true
					if err = walk(depth + 1); err != nil {
						return err
					}
				}
				end, err := d.Token()
				if err != nil || end != json.Delim('}') {
					return errors.New("invalid reliable object")
				}
			} else if v == '[' {
				for d.More() {
					if err := walk(depth + 1); err != nil {
						return err
					}
				}
				end, err := d.Token()
				if err != nil || end != json.Delim(']') {
					return errors.New("invalid reliable array")
				}
			} else {
				return errors.New("invalid reliable delimiter")
			}
		}
		return nil
	}
	if err := walk(0); err != nil {
		return nil, err
	}
	if _, err := d.Token(); err != io.EOF {
		return nil, errors.New("trailing reliable JSON")
	}
	return Canonical(raw)
}
