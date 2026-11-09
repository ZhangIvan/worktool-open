package gateway

import (
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"crypto/subtle"
)

// AuthenticateDeviceToken authenticates the existing live v2 credential and its
// persisted registration. It does not infer robot ownership from a device ID.
// Device tokens have no wall-clock expiry; rotation, revocation, deletion and
// loss of the live credential invalidate them.
func (h *Hub) AuthenticateDeviceToken(ctx context.Context, deviceID, token string) (sqlite.Device, bool, error) {
	if h == nil || len(token) != 64 || deviceID == "" {
		return sqlite.Device{}, false, nil
	}
	c := h.getCred(deviceID)
	if c == nil || subtle.ConstantTimeCompare([]byte(c.TokenHex), []byte(token)) != 1 {
		return sqlite.Device{}, false, nil
	}
	d, found, err := h.DB.GetDevice(ctx, deviceID)
	if err != nil {
		return sqlite.Device{}, false, err
	}
	if !found || (d.Status != "active" && d.Status != "paused") || d.TokenVersion != c.TokenVersion ||
		subtle.ConstantTimeCompare([]byte(d.TokenHash), []byte(sha256Hex(token))) != 1 {
		return sqlite.Device{}, false, nil
	}
	return d, true, nil
}
