package wire

import "context"

type authenticatedPayloadEncryptionKey struct{}

// WithAuthenticatedPayloadEncryption records transport verification, never a
// JSON claim. The gateway sets this only after HMAC and (when present) GCM
// verification, for every frame so an inherited marker cannot authorize plaintext.
func WithAuthenticatedPayloadEncryption(ctx context.Context, encrypted bool) context.Context {
	return context.WithValue(ctx, authenticatedPayloadEncryptionKey{}, encrypted)
}
func AuthenticatedPayloadEncrypted(ctx context.Context) bool {
	encrypted, _ := ctx.Value(authenticatedPayloadEncryptionKey{}).(bool)
	return encrypted
}
