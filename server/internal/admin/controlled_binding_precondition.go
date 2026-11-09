package admin

import (
	"encoding/json"
	"io"
	"net/http"

	"cn.worktool.open/server/internal/store/sqlite"
)

// Decoded names are checked once each, including escaped duplicate spellings.
// DELETE deliberately requires a body: old unconditional clients fail closed.
func controlledBindingBody(w http.ResponseWriter, r *http.Request, unbind bool) (device string, expected sqlite.BindingPrecondition, err error) {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096))
	start, e := d.Token()
	if e == io.EOF {
		return "", expected, sqlite.ErrBindingPreconditionRequired
	}
	if e != nil || start != json.Delim('{') {
		return "", expected, sqlite.ErrBindingPreconditionInvalid
	}
	fields := map[string]string{}
	for d.More() {
		key, e := d.Token()
		name, ok := key.(string)
		if e != nil || !ok {
			return "", expected, sqlite.ErrBindingPreconditionInvalid
		}
		if _, duplicate := fields[name]; duplicate {
			return "", expected, sqlite.ErrBindingPreconditionInvalid
		}
		if name != "expectedDeviceId" && name != "expectedRevision" && !(name == "deviceId" && !unbind) {
			return "", expected, sqlite.ErrBindingPreconditionInvalid
		}
		value, e := d.Token()
		text, ok := value.(string)
		if e != nil || !ok {
			return "", expected, sqlite.ErrBindingPreconditionInvalid
		}
		fields[name] = text
	}
	end, e := d.Token()
	if e != nil || end != json.Delim('}') {
		return "", expected, sqlite.ErrBindingPreconditionInvalid
	}
	if _, e = d.Token(); e != io.EOF {
		return "", expected, sqlite.ErrBindingPreconditionInvalid
	}
	prior, hasDevice := fields["expectedDeviceId"]
	revision, hasRevision := fields["expectedRevision"]
	if !hasDevice || !hasRevision {
		return "", expected, sqlite.ErrBindingPreconditionRequired
	}
	if !sqlite.ValidBindingRevision(revision) {
		return "", expected, sqlite.ErrBindingPreconditionInvalid
	}
	device, hasTarget := fields["deviceId"]
	if !unbind && (!hasTarget || device == "") {
		return "", expected, sqlite.ErrBindingPreconditionInvalid
	}
	return device, sqlite.BindingPrecondition{DeviceID: prior, Revision: revision}, nil
}
