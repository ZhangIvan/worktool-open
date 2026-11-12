package sqlite

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

const multiParentBody = `{"type":508,"queryResultVersion":1}`

type MultiQueryItem struct {
	Index         int             `json:"resultItemIndex"`
	DataState     string          `json:"dataState"`
	DeliveryState string          `json:"deliveryState"`
	Outcome       string          `json:"itemOutcome"`
	BodyAvailable bool            `json:"bodyAvailable"`
	BodyBytes     int             `json:"bodyBytes"`
	FirstAdmit    int64           `json:"firstAdmit"`
	BodyExpires   int64           `json:"bodyExpires"`
	Body          json.RawMessage `json:"body,omitempty"`
}
type MultiQueryPage struct {
	CommandID string           `json:"commandId"`
	Target    string           `json:"target"`
	Type      int              `json:"type"`
	Version   int              `json:"queryResultVersion"`
	Expected  *int             `json:"expectedItems"`
	Received  int              `json:"receivedItems"`
	Complete  bool             `json:"transportComplete"`
	Coverage  string           `json:"coverage"`
	// Missing = 丢页诊断（P2）：已见索引范围内的缺口序号（有界前 100）；
	// 空数组=当前证据下无缺口记录，不证明清单完整（coverage=unverified 不变）。
	Missing []int            `json:"missingIndexes"`
	Items   []MultiQueryItem `json:"items"`
	Next    *int             `json:"nextOffset"`
}

func validateMultiItem(raw json.RawMessage) (index int, outcome string, canonical []byte, err error) {
	if err = Validate514RawReceiptJSON(raw); err != nil {
		return
	}
	var m map[string]json.RawMessage
	if json.Unmarshal(raw, &m) != nil || m == nil {
		err = errors.New("invalid508 item")
		return
	}
	allowed := map[string]bool{"type": true, "queryResultVersion": true, "resultItemIndex": true, "groupName": true, "groupOwner": true, "groupAnnouncement": true, "nameList": true, "groupNumber": true, "groupRemark": true, "succeeded": true, "reason": true}
	for k := range m {
		if !allowed[k] {
			err = errors.New("unknown508 item field")
			return
		}
	}
	var typ, v int
	var ix *int
	if json.Unmarshal(m["type"], &typ) != nil || typ != 501 || json.Unmarshal(m["queryResultVersion"], &v) != nil || v != 1 || json.Unmarshal(m["resultItemIndex"], &ix) != nil || ix == nil || *ix < 0 || *ix >= 10000 {
		err = errors.New("invalid508 version or ordinal")
		return
	}
	index = *ix
	str := func(k string, required bool) bool {
		r, ok := m[k]
		if !ok {
			return !required
		}
		var s *string
		return json.Unmarshal(r, &s) == nil && s != nil && len(*s) <= 16384 && (k != "groupName" || strings.TrimSpace(*s) != "")
	}
	if !str("groupName", true) {
		err = errors.New("invalid508 observed group name")
		return
	}
	outcome = "observed"
	if raw, ok := m["succeeded"]; ok {
		var b *bool
		if json.Unmarshal(raw, &b) != nil || b == nil || *b {
			err = errors.New("invalid508 failed item flag")
			return
		}
		outcome = "failed"
	}
	if outcome == "failed" {
		if len(m) != 6 || !str("reason", true) {
			err = errors.New("invalid508 failure item")
			return
		}
	} else {
		if _, ok := m["reason"]; ok {
			err = errors.New("unexpected508 reason")
			return
		}
		for _, k := range []string{"groupOwner", "groupAnnouncement"} {
			if !str(k, true) {
				err = errors.New("invalid508 observed field")
				return
			}
		}
		if !str("groupRemark", false) {
			err = errors.New("invalid508 remark")
			return
		}
		var names []string
		if json.Unmarshal(m["nameList"], &names) != nil || names == nil || len(names) > 1000 {
			err = errors.New("invalid508 names")
			return
		}
		for _, n := range names {
			if len(n) > 1024 {
				err = errors.New("oversized508 name")
				return
			}
		}
		if raw, ok := m["groupNumber"]; ok {
			var n *int
			if json.Unmarshal(raw, &n) != nil || n == nil || *n < 0 {
				err = errors.New("invalid508 observed count")
				return
			}
		}
	}
	canonical, err = json.Marshal(m)
	return
}
func (q *QueryRetention) AdmitMultiItem(ctx context.Context, target, id string, raw json.RawMessage, now time.Time) error {
	index, outcome, body, e := validateMultiItem(raw)
	if e != nil {
		return e
	}
	if !q.options.Enable508 {
		return errors.New("508 disabled")
	}
	if e = q.Sweep(ctx, now); e != nil {
		return e
	}
	var rejected error
	e = q.transaction(ctx, func(tx *sql.Tx) error {
		cmd, e := q.enrolledCommandTx(ctx, tx, id)
		if e != nil {
			return e
		}
		if cmd.CommandType != 508 || cmd.Target != target {
			return errors.New("508 source mismatch")
		}
		if e = q.ValidateEventOwnerTx(ctx, tx, target, id); e != nil {
			return e
		}
		url, _, e := q.ExtendedResultsRecipientTx(ctx, tx, id)
		if e != nil {
			return e
		}
		if url == "" {
			return errors.New("508 grant unavailable")
		}
		parent, e := q.AdmitTx(ctx, tx, target, id, json.RawMessage(multiParentBody), now, now)
		if e != nil {
			return e
		}
		if parent.DataState != "provisional" && parent.DataState != "confirmed" {
			return errors.New("508 parent unavailable")
		}
		if parent.DeliveryState == "suppressed" {
			return errors.New("508 revoked")
		}
		var expected int
		e = tx.QueryRowContext(ctx, `SELECT expected_items FROM d2_extended_results_manifest_v1 WHERE command_id=?`, id).Scan(&expected)
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		if e == nil && index >= expected {
			return errors.New("508 ordinal exceeds actual manifest")
		}
		if parent.DataState == "confirmed" && outcome == "failed" {
			if e = q.conflictMultiTx(ctx, tx, id, now); e != nil {
				return e
			}
			rejected = ErrQueryRetentionConflict
			return nil
		}
		digest, e := q.options.Digest(append([]byte("query508-item-v1:"), body...))
		if e != nil {
			return e
		}
		var old string
		e = tx.QueryRowContext(ctx, `SELECT digest FROM d2_extended_results_items_v1 WHERE command_id=? AND item_index=?`, id, index).Scan(&old)
		if e == nil {
			if old == digest {
				return nil
			}
			if _, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET data_state='conflict',delivery_state='suppressed',body='' WHERE command_id=?`, id); e != nil {
				return e
			}
			if _, e = tx.ExecContext(ctx, `UPDATE d2_extended_results_items_v1 SET data_state='conflict',delivery_state='suppressed',body='' WHERE command_id=?`, id); e != nil {
				return e
			}
			rejected = ErrQueryRetentionConflict
			return nil
		}
		if !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		var rows, dr int
		var total, dt int64
		e = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(i.body AS BLOB))+length(i.digest)+length(i.command_id)+256),0),COALESCE(sum(CASE WHEN e.target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN e.target=? THEN length(CAST(i.body AS BLOB))+length(i.digest)+length(i.command_id)+256 ELSE 0 END),0) FROM d2_extended_results_items_v1 i JOIN query_retention_enrollment_v1 e ON e.command_id=i.command_id`, target, target).Scan(&rows, &total, &dr, &dt)
		if e != nil {
			return e
		}
		var pr, pdr int
		var pb, pdb int64
		if e = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(body AS BLOB))+length(digest)+length(command_id)+length(target)+256),0),COALESCE(sum(CASE WHEN target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN target=? THEN length(CAST(body AS BLOB))+length(digest)+length(command_id)+length(target)+256 ELSE 0 END),0) FROM query_retention_v1`, target, target).Scan(&pr, &pb, &pdr, &pdb); e != nil {
			return e
		}
		rows += pr
		total += pb
		dr += pdr
		dt += pdb
		if cr, cb, cdr, cdb, e := q.captureBudgetTx(ctx, tx, target); e != nil {
			return e
		} else {
			rows += cr
			total += cb
			dr += cdr
			dt += cdb
		}
		size := int64(len(body) + len(digest) + len(id) + 256)
		if rows >= q.options.MaxRows || dr >= q.options.MaxDeviceRows || total+size > q.options.MaxBytes || dt+size > q.options.MaxDeviceBytes || len(body) > q.options.MaxBodyBytes {
			return ErrQueryRetentionFull
		}
		_, e = tx.ExecContext(ctx, `INSERT INTO d2_extended_results_items_v1(command_id,item_index,body,digest,outcome,first_admit,body_expires,data_state,delivery_state)VALUES(?,?,?,?,?,?,?,?,?)`, id, index, string(body), digest, outcome, now.UnixMilli(), parent.BodyExpires, parent.DataState, "waiting")
		if e != nil {
			return e
		}
		return q.syncMultiItemsTx(ctx, tx, id, parent, now)
	})
	if e != nil {
		return e
	}
	return rejected
}
func (q *QueryRetention) syncMultiItemsTx(ctx context.Context, tx *sql.Tx, id string, p QueryRetentionRecord, now time.Time) error {
	if p.Type != 508 {
		return nil
	}
	url, _, err := q.ExtendedResultsRecipientTx(ctx, tx, id)
	if err != nil && !errors.Is(err, ErrQueryOwnerChanged) {
		return err
	}
	if url == "" {
		p.DeliveryState = "suppressed"
	}
	state := p.DataState
	clear := len(p.Body) == 0 || state == "conflict" || state == "terminal_conflict" || state == "rejected-terminal"
	_, e := tx.ExecContext(ctx, `UPDATE d2_extended_results_items_v1 SET data_state=?,body=CASE WHEN ? THEN '' ELSE body END,body_expires=?,delivery_state=CASE WHEN ? OR ?='suppressed' THEN CASE WHEN delivery_state='delivered' THEN delivery_state ELSE 'suppressed' END WHEN ?='confirmed' AND delivery_state='waiting' THEN 'pending' ELSE delivery_state END WHERE command_id=?`, state, clear, p.BodyExpires, clear, p.DeliveryState, state, id)
	return e
}
func (q *QueryRetention) CommitMultiResult(ctx context.Context, target, id, event, digest string, count int, success bool, now time.Time, apply func(*sql.Tx, Command) error) error {
	var rejected error
	err := q.transaction(ctx, func(tx *sql.Tx) error {
		cmd, e := q.enrolledCommandTx(ctx, tx, id)
		if e != nil {
			return e
		}
		if cmd.CommandType != 508 || cmd.Target != target || event == "" || digest == "" || count < -1 || count > 10000 {
			return errors.New("invalid508 result")
		}
		if e = q.ValidateEventOwnerTx(ctx, tx, target, id); e != nil {
			return e
		}
		var prior, marker string
		e = tx.QueryRowContext(ctx, `SELECT payload_digest,receipt FROM inbound_events WHERE device_id=? AND event_id=?`, target, event).Scan(&prior, &marker)
		if e == nil {
			if prior == digest && marker == "multi508-v1" {
				return nil
			}
			return errors.New("508 receipt identity conflict")
		}
		if !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		if count >= 0 {
			var old int
			e = tx.QueryRowContext(ctx, `SELECT expected_items FROM d2_extended_results_manifest_v1 WHERE command_id=?`, id).Scan(&old)
			if e != nil && !errors.Is(e, sql.ErrNoRows) {
				return e
			}
			if e == nil && old != count {
				if _, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET data_state='conflict',delivery_state='suppressed',body='' WHERE command_id=?`, id); e != nil {
					return e
				}
				if e = q.ReleaseTx(ctx, tx, id, now); e != nil {
					return e
				}
				rejected = ErrQueryRetentionConflict
				return nil
			}
			if errors.Is(e, sql.ErrNoRows) {
				if _, e = tx.ExecContext(ctx, `INSERT INTO d2_extended_results_manifest_v1(command_id,expected_items)VALUES(?,?)`, id, count); e != nil {
					return e
				}
			}
		}
		if q.options.Enable508 {
			url, _, e := q.ExtendedResultsRecipientTx(ctx, tx, id)
			if e != nil {
				return e
			}
			if url != "" {
				if _, e = q.AdmitTx(ctx, tx, target, id, json.RawMessage(multiParentBody), now, now); e != nil {
					return e
				}
			}
		}
		var failedItems int
		if success {
			if e = tx.QueryRowContext(ctx, `SELECT count(*) FROM d2_extended_results_items_v1 WHERE command_id=? AND outcome='failed'`, id).Scan(&failedItems); e != nil {
				return e
			}
		}
		if e = apply(tx, cmd); e != nil {
			return e
		}
		var outOfRange int
		if e = tx.QueryRowContext(ctx, `SELECT count(*) FROM d2_extended_results_items_v1 WHERE command_id=? AND item_index>=?`, id, count).Scan(&outOfRange); e != nil {
			return e
		}
		if (count >= 0 && outOfRange > 0) || failedItems > 0 {
			if _, e = tx.ExecContext(ctx, `UPDATE query_retention_v1 SET data_state='conflict',delivery_state='suppressed',body='' WHERE command_id=?`, id); e != nil {
				return e
			}
			if e = q.ReleaseTx(ctx, tx, id, now); e != nil {
				return e
			}
		}
		_, e = tx.ExecContext(ctx, `INSERT INTO inbound_events(device_id,event_id,payload_digest,receipt,at)VALUES(?,?,?,?,?)`, target, event, digest, "multi508-v1", now.UnixMilli())
		return e
	})
	if err != nil {
		return err
	}
	return rejected
}
func (q *QueryRetention) MultiItems(ctx context.Context, target, id string, offset, limit int, bodyIndex *int, now time.Time) (page MultiQueryPage, err error) {
	page = MultiQueryPage{CommandID: id, Target: target, Type: 508, Version: 1, Coverage: "unverified", Items: []MultiQueryItem{}}
	if offset < 0 || limit < 1 || limit > 100 {
		return page, errors.New("invalid508 page")
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		cmd, e := q.enrolledCommandTx(ctx, tx, id)
		if e != nil {
			return e
		}
		if cmd.CommandType != 508 || cmd.Target != target {
			return sql.ErrNoRows
		}
		p, e := q.GetTx(ctx, tx, id, now)
		if e != nil && !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		var count int
		e = tx.QueryRowContext(ctx, `SELECT expected_items FROM d2_extended_results_manifest_v1 WHERE command_id=?`, id).Scan(&count)
		if e == nil {
			page.Expected = &count
		} else if !errors.Is(e, sql.ErrNoRows) {
			return e
		}
		var bad, minix, maxix int
		if e = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(min(item_index),0),COALESCE(max(item_index),-1),COALESCE(sum(CASE WHEN data_state='confirmed' THEN 0 ELSE 1 END),0) FROM d2_extended_results_items_v1 WHERE command_id=?`, id).Scan(&page.Received, &minix, &maxix, &bad); e != nil {
			return e
		}
		// 丢页诊断（P2 分页车道）：在已见索引范围内计算缺口（0..max(已见最大值,
		// 声明数-1) 中无记录的序号），有界截取前 100 个。只描述观察缺口，
		// 不证明清单完整（coverage 仍为 unverified）。
		page.Missing = []int{}
		if page.Received > 0 && bodyIndex == nil {
			existing := map[int]bool{}
			indexRows, e := tx.QueryContext(ctx, `SELECT item_index FROM d2_extended_results_items_v1 WHERE command_id=?`, id)
			if e != nil {
				return e
			}
			for indexRows.Next() {
				var ix int
				if e = indexRows.Scan(&ix); e != nil {
					indexRows.Close()
					return e
				}
				existing[ix] = true
			}
			if e = indexRows.Err(); e != nil {
				indexRows.Close()
				return e
			}
			indexRows.Close()
			upper := maxix
			if page.Expected != nil && *page.Expected-1 > upper {
				upper = *page.Expected - 1
			}
			for ix := 0; ix <= upper && len(page.Missing) < 100; ix++ {
				if !existing[ix] {
					page.Missing = append(page.Missing, ix)
				}
			}
		}
		url, _, routeErr := q.ExtendedResultsRecipientTx(ctx, tx, id)
		if routeErr != nil {
			return routeErr
		}
		page.Complete = url != "" && page.Expected != nil && p.DataState == "confirmed" && len(p.Body) > 0 && p.DeliveryState != "suppressed" && bad == 0 && page.Received == count && (count == 0 || (minix == 0 && maxix == count-1))
		query := `SELECT item_index,data_state,delivery_state,outcome,body,first_admit,body_expires FROM d2_extended_results_items_v1 WHERE command_id=? ORDER BY item_index LIMIT ? OFFSET ?`
		args := []any{id, limit + 1, offset}
		if bodyIndex != nil {
			query = `SELECT item_index,data_state,delivery_state,outcome,body,first_admit,body_expires FROM d2_extended_results_items_v1 WHERE command_id=? AND item_index=?`
			args = []any{id, *bodyIndex}
		}
		rows, e := tx.QueryContext(ctx, query, args...)
		if e != nil {
			return e
		}
		defer rows.Close()
		for rows.Next() {
			var v MultiQueryItem
			var body string
			if e = rows.Scan(&v.Index, &v.DataState, &v.DeliveryState, &v.Outcome, &body, &v.FirstAdmit, &v.BodyExpires); e != nil {
				return e
			}
			v.BodyBytes = len(body)
			v.BodyAvailable = body != "" && (v.DataState == "provisional" || v.DataState == "confirmed")
			if bodyIndex != nil && v.BodyAvailable {
				v.Body = json.RawMessage(body)
			}
			page.Items = append(page.Items, v)
		}
		if e = rows.Err(); e != nil {
			return e
		}
		if len(page.Items) > limit {
			next := offset + limit
			page.Next = &next
			page.Items = page.Items[:limit]
		}
		return nil
	})
	return
}

type MultiQueryKey struct {
	CommandID string
	Index     int
}

func (q *QueryRetention) PendingMultiItems(ctx context.Context, now time.Time, limit int) (keys []MultiQueryKey, err error) {
	if !q.options.Enable508 {
		return nil, nil
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		if e := q.SweepTx(ctx, tx, now); e != nil {
			return e
		}
		rows, e := tx.QueryContext(ctx, `SELECT command_id,item_index FROM d2_extended_results_items_v1 WHERE delivery_state IN('pending','retry') AND next_attempt<=? ORDER BY first_admit,command_id,item_index LIMIT ?`, now.UnixMilli(), limit)
		if e != nil {
			return e
		}
		defer rows.Close()
		for rows.Next() {
			var k MultiQueryKey
			if e = rows.Scan(&k.CommandID, &k.Index); e != nil {
				return e
			}
			keys = append(keys, k)
		}
		return rows.Err()
	})
	return
}
func (q *QueryRetention) AcquireMultiPermit(ctx context.Context, key MultiQueryKey, now time.Time) (p QuerySendPermit, ok bool, err error) {
	if !q.options.Enable508 {
		return
	}
	err = q.transaction(ctx, func(tx *sql.Tx) error {
		parent, e := q.GetTx(ctx, tx, key.CommandID, now)
		if e != nil {
			return e
		}
		if parent.Type != 508 || parent.DataState != "confirmed" || len(parent.Body) == 0 || parent.DeliveryState == "suppressed" {
			return nil
		}
		c, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		if !c.Enabled {
			return nil
		}
		url, _, e := q.ExtendedResultsRecipientTx(ctx, tx, key.CommandID)
		if e != nil {
			return e
		}
		if url == "" {
			return nil
		}
		var body, state string
		var expiry, next, sequence int64
		e = tx.QueryRowContext(ctx, `SELECT body,delivery_state,body_expires,next_attempt,permit FROM d2_extended_results_items_v1 WHERE command_id=? AND item_index=?`, key.CommandID, key.Index).Scan(&body, &state, &expiry, &next, &sequence)
		if e != nil {
			return e
		}
		if body == "" || (state != "pending" && state != "retry") || expiry <= now.UnixMilli() || next > now.UnixMilli() {
			return nil
		}
		var v map[string]json.RawMessage
		if e = json.Unmarshal([]byte(body), &v); e != nil {
			return e
		}
		v["messageId"], _ = json.Marshal(key.CommandID)
		wireBody, e := json.Marshal(v)
		if e != nil {
			return e
		}
		_, e = tx.ExecContext(ctx, `UPDATE d2_extended_results_items_v1 SET delivery_state='inflight',permit=permit+1,permit_version=? WHERE command_id=? AND item_index=?`, c.Version, key.CommandID, key.Index)
		if e != nil {
			return e
		}
		index := key.Index
		p = QuerySendPermit{CommandID: key.CommandID, Target: parent.Target, RecipientURL: url, Body: wireBody, Version: c.Version, Sequence: sequence + 1, ItemIndex: &index}
		ok = true
		return nil
	})
	if err != nil {
		p = QuerySendPermit{}
		ok = false
	}
	return
}
func (q *QueryRetention) completeMultiPermit(ctx context.Context, p QuerySendPermit, status int, retry bool, now, next time.Time) error {
	if status < 0 || status > 599 || p.ItemIndex == nil || next.Before(now) {
		return errors.New("invalid508 permit completion")
	}
	return q.transaction(ctx, func(tx *sql.Tx) error {
		if e := q.ReleaseTx(ctx, tx, p.CommandID, now); e != nil {
			return e
		}
		var state string
		var seq, ver, expiry int64
		e := tx.QueryRowContext(ctx, `SELECT delivery_state,permit,permit_version,body_expires FROM d2_extended_results_items_v1 WHERE command_id=? AND item_index=?`, p.CommandID, *p.ItemIndex).Scan(&state, &seq, &ver, &expiry)
		if e != nil {
			return e
		}
		if state != "inflight" || seq != p.Sequence || ver != p.Version {
			return errors.New("stale508 permit")
		}
		c, e := q.configTx(ctx, tx)
		if e != nil {
			return e
		}
		url, _, e := q.ExtendedResultsRecipientTx(ctx, tx, p.CommandID)
		if e != nil {
			return e
		}
		state = "failed"
		if status >= 200 && status < 300 {
			state = "delivered"
		} else if !c.Enabled || c.LastDisabledVersion > p.Version || url != p.RecipientURL {
			state = "suppressed"
		} else if retry && now.UnixMilli() < expiry {
			state = "retry"
		}
		_, e = tx.ExecContext(ctx, `UPDATE d2_extended_results_items_v1 SET delivery_state=?,http_status=?,next_attempt=? WHERE command_id=? AND item_index=?`, state, status, next.UnixMilli(), p.CommandID, *p.ItemIndex)
		return e
	})
}
func (q *QueryRetention) multiBudgetTx(ctx context.Context, tx *sql.Tx, target string) (rows int, total int64, deviceRows int, deviceBytes int64, err error) {
	var exists int
	if err = tx.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE name='d2_extended_results_items_v1'`).Scan(&exists); err != nil || exists == 0 {
		return
	}
	err = tx.QueryRowContext(ctx, `SELECT count(*),COALESCE(sum(length(CAST(i.body AS BLOB))+length(i.digest)+length(i.command_id)+256),0),COALESCE(sum(CASE WHEN e.target=? THEN 1 ELSE 0 END),0),COALESCE(sum(CASE WHEN e.target=? THEN length(CAST(i.body AS BLOB))+length(i.digest)+length(i.command_id)+256 ELSE 0 END),0) FROM d2_extended_results_items_v1 i JOIN query_retention_enrollment_v1 e ON e.command_id=i.command_id`, target, target).Scan(&rows, &total, &deviceRows, &deviceBytes)
	return
}
func (q *QueryRetention) conflictMultiTx(ctx context.Context, tx *sql.Tx, id string, now time.Time) error {
	if _, e := tx.ExecContext(ctx, `UPDATE query_retention_v1 SET data_state='conflict',delivery_state='suppressed',body='' WHERE command_id=?`, id); e != nil {
		return e
	}
	return q.ReleaseTx(ctx, tx, id, now)
}
