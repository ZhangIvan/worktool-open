// /readyz 暴露保留面 owner 毒化（2026-11-23 事故：毒化后实时结果被拒且无管理面信号）。
package api

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"net/http"
	"testing"
	"time"

	"cn.worktool.open/server/internal/store/sqlite"
)

func TestReadyzExposesPoisonedRetentionOwner(t *testing.T) {
	f := newOpenAPIFixture(t)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	q, err := f.db.OpenSyntheticQueryRetention(ctx, sqlite.QueryRetentionOptions{
		CohortStart: time.Now().UTC(),
		Digest:      func(b []byte) (string, error) { h := sha256.Sum256(b); return hex.EncodeToString(h[:]), nil },
	})
	if err != nil {
		t.Fatal(err)
	}
	f.api.QueryRetention = q
	worker, err := NewOutboxWorker(f.db, OutboxConfig{PollInterval: 20 * time.Millisecond, CallbackSecret: "readyz-poison"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	f.api.Outbox = worker
	go func() { _ = f.api.Hub.RunDispatchPump(ctx, 20*time.Millisecond) }()
	go func() { _ = worker.Run(ctx) }()
	go func() { _ = f.api.Pipeline.RunCronScheduler(ctx, 20*time.Millisecond) }()

	// 未毒化：ready，query_retention 探针 ok。
	st, body := waitReadyz(t, f, http.StatusOK)
	if st != http.StatusOK {
		t.Fatalf("循环启动后应 200，got %d %v", st, body)
	}
	checks, _ := body["checks"].(map[string]any)
	if c, _ := checks["query_retention"].(map[string]any); c == nil || c["ok"] != true {
		t.Fatalf("未毒化时 query_retention 探针应 ok：%v", checks["query_retention"])
	}

	// 毒化：readiness=not_ready（须 reopen），liveness 仍 alive。
	q.MarkCommitUncertain()
	st, body = waitReadyz(t, f, http.StatusServiceUnavailable)
	if st != http.StatusServiceUnavailable {
		t.Fatalf("毒化后应 503，got %d %v", st, body)
	}
	if body["liveness"] != "alive" || body["readiness"] != "not_ready" {
		t.Fatalf("毒化语义应为 alive/not_ready：%v", body)
	}
	checks, _ = body["checks"].(map[string]any)
	c, _ := checks["query_retention"].(map[string]any)
	if c == nil || c["ok"] != false {
		t.Fatalf("毒化后 query_retention 探针应 not ok：%v", checks["query_retention"])
	}
}
