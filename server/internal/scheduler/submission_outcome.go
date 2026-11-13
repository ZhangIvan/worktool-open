package scheduler

import "errors"

// IsDefiniteSubmissionRejection distinguishes completed business rejections
// from storage/commit uncertainty. It does not grant permission to resend.
func IsDefiniteSubmissionRejection(err error) bool {
	var rejected *submitRejection
	var guard *GuardError
	return errors.As(err, &rejected) || errors.As(err, &guard) || errors.Is(err, ErrIdempotencyConflict)
}
