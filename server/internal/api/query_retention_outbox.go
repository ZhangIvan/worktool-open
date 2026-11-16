package api

import (
	"bytes"
	"cn.worktool.open/server/internal/store/sqlite"
	"context"
	"database/sql"
	"errors"
	"net/http"
	"strconv"
	"time"
)

// The D2 managed outbox uses the existing receiver lookup, signing and HTTP
// client. Ordinary runtime requires explicit activation and trusted enrollment.
func (w *OutboxWorker) deliverRetainedQueries(ctx context.Context, now time.Time) error {
	ids, err := w.QueryRetention.PendingCommands(ctx, now, 32)
	if err != nil {
		return err
	}
	for _, id := range ids {
		permit, ok, err := w.QueryRetention.AcquireRecipientPermit(ctx, id, w.now().UTC(), func(tx *sql.Tx, robot string) (string, error) {
			if url, handled, e := w.QueryRetention.Query239RecipientTx(ctx, tx, id); handled || e != nil {
				return url, e
			}
			var target string
			if robot == "" {
				return w.QueryRetention.Runtime503RecipientTx(ctx, tx, id)
			}
			err := tx.QueryRowContext(ctx, `SELECT callback_url FROM openapi_callbacks WHERE robot_id=? AND type=11 LIMIT 1`, robot).Scan(&target)
			if errors.Is(err, sql.ErrNoRows) {
				err = nil
			}
			if err == nil && target == "" {
				// 505 retains its existing fallback; 503 additionally requires a frozen runtime grant.
				// The permit transaction has already checked frozen robot/pair ownership.
				var typ int
				if e := tx.QueryRowContext(ctx, `SELECT type FROM query_retention_enrollment_v1 WHERE command_id=?`, id).Scan(&typ); e != nil {
					return "", e
				}
				if typ == 505 {
					return w.cfg.CallbackURL, nil
				}
				if typ == 503 {
					return w.QueryRetention.Runtime503RecipientTx(ctx, tx, id)
				}
			}
			return target, err
		})
		if err != nil {
			return err
		}
		if !ok {
			continue
		}
		if e := w.deliverQueryPermit(ctx, permit); e != nil {
			return e
		}
	}
	keys, e := w.QueryRetention.PendingMultiItems(ctx, w.now().UTC(), 32)
	if e != nil {
		return e
	}
	for _, key := range keys {
		permit, ok, e := w.QueryRetention.AcquireMultiPermit(ctx, key, w.now().UTC())
		if e != nil {
			return e
		}
		if ok {
			if e = w.deliverQueryPermit(ctx, permit); e != nil {
				return e
			}
		}
	}
	observations, e := w.QueryRetention.PendingCapture(ctx, w.now().UTC())
	if e != nil {
		return e
	}
	for _, key := range observations {
		permit, ok, e := w.QueryRetention.AcquireCapture(ctx, key.Target, key.Event, w.now().UTC())
		if e != nil {
			return e
		}
		if ok {
			if e = w.deliverQueryPermit(ctx, permit); e != nil {
				return e
			}
		}
	}
	return nil
}

func (w *OutboxWorker) deliverQueryPermit(ctx context.Context, permit sqlite.QuerySendPermit) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, permit.RecipientURL, bytes.NewReader(permit.Body))
	status := 0
	if err == nil {
		ts := w.now().UnixMilli()
		req.Header.Set("Content-Type", "application/json")
		if permit.CaptureEventID != "" {
			req.Header.Set("X-WT-Observation-Event", permit.CaptureEventID)
		}
		req.Header.Set("X-WT-Timestamp", strconv.FormatInt(ts, 10))
		req.Header.Set("X-WT-Signature", Sign(w.cfg.CallbackSecret, ts, permit.Body))
		req.Header.Set("X-WT-Delivery-Attempt", strconv.FormatInt(permit.Sequence, 10))
		client := w.client
		if permit.CaptureSingleAttempt {
			// The reserved attempt must not replay the body through a redirect or transport retry.
			req.GetBody = nil
			single := *client
			single.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
			client = &single
		}
		var resp *http.Response
		resp, err = client.Do(req)
		if resp != nil {
			status = resp.StatusCode
			resp.Body.Close()
		}
	}
	done := w.now().UTC()
	retry := (err != nil || status < 200 || status >= 300) && permit.Sequence <= int64(len(w.cfg.RetryDelays))
	next := done
	if retry {
		next = done.Add(w.cfg.RetryDelays[permit.Sequence-1])
	}
	if e := w.QueryRetention.CompletePermitScheduled(ctx, permit, status, retry, done, next); e != nil {
		return e
	}
	return nil
}
