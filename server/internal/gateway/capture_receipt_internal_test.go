package gateway

import (
	"strings"
	"testing"

	"cn.worktool.open/server/internal/store/sqlite"
)

// A closed session deterministically fails the marker send; the helper must
// tolerate it (log-only) without panicking or inventing a negative response.
// The admission itself is already committed before the send is attempted (see
// v2.go ordering), so this failure can never undo or gate the durable write.
func TestCaptureReceiptMarkerSendFailureTolerated(t *testing.T) {
	h := New(nil, nil, nil, nil)
	s := &v2Session{closed: true}
	h.sendCaptureReceiptMarker(s, &sqlite.CaptureAdmissionReceipt{EventID: "local-event", PayloadDigest: strings.Repeat("a", 64), DataState: "observed"}, "")
	// Incomplete receipts are never framed.
	h.sendCaptureReceiptMarker(s, &sqlite.CaptureAdmissionReceipt{EventID: "", PayloadDigest: strings.Repeat("a", 64), DataState: "observed"}, "")
	h.sendCaptureReceiptMarker(s, nil, "")
}
