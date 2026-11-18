package scheduler

import (
	"context"
	"encoding/json"
	"os"
	"testing"
)

// WP-5（2026-11-17）：904 journal outcome 词表合同。
// protocol/fixtures/journal-outcome-vocabulary.json 是端云唯一词表源；本测试逐值
// 断言 ReconcileJournal 的真实行为。设备明确报告的“未执行拒绝”类证据必须以各自
// 审计键留痕（不得落入通用 journal_ignored 被吞），且不得自动定性终态——仅持久
// 证据可定性（三原则不变）。
func journalOutcomeFixtureBytes(t *testing.T) []byte {
	t.Helper()
	raw, err := os.ReadFile("../../../protocol/fixtures/journal-outcome-vocabulary.json")
	if err != nil {
		t.Fatalf("读词表夹具失败: %v", err)
	}
	return raw
}

type journalOutcomeSpec struct {
	Outcomes []struct {
		Value         string `json:"value"`
		ServerAction  string `json:"serverAction"`
		NoTransition  bool   `json:"-"`
		AuditKind     string `json:"-"`
	} `json:"outcomes"`
}

func journalVocabulary(t *testing.T) map[string]string {
	t.Helper()
	var spec struct {
		Outcomes []struct {
			Value        string `json:"value"`
			ServerAction string `json:"serverAction"`
		} `json:"outcomes"`
	}
	if err := json.Unmarshal(journalOutcomeFixtureBytes(t), &spec); err != nil {
		t.Fatalf("词表夹具解析失败: %v", err)
	}
	if len(spec.Outcomes) == 0 {
		t.Fatal("词表夹具为空")
	}
	out := map[string]string{}
	for _, o := range spec.Outcomes {
		out[o.Value] = o.ServerAction
	}
	return out
}

// 设备明确报告的拒绝类 outcome（started=false，不迁移终态，只留专属审计）。
var refusalAuditKinds = map[string]string{
	"skipped_expired":               "journal_skipped_expired",
	"refused_queue_full":            "journal_refused_queue_full",
	"unsupported_query_receipt":     "journal_unsupported_query_receipt",
	"dropped_stopped":               "journal_dropped_stopped",
	"refused_connection_superseded": "journal_refused_connection_superseded",
	"device_dry_run":                "journal_device_dry_run",
}

func TestJournalRefusalOutcomesKeepEvidenceAndNeverFinalize(t *testing.T) {
	vocab := journalVocabulary(t)
	for value, auditKind := range refusalAuditKinds {
		if _, ok := vocab[value]; !ok {
			t.Fatalf("词表夹具缺少端侧 outcome %q", value)
		}
		f := newFixture(t)
		ctx := context.Background()
		id := f.seed(t, "dispatched")
		if err := f.svc.ReconcileJournal(ctx, testTarget, []JournalEntry{{CommandID: id, Epoch: 1, Started: false, Outcome: value, Source: "local"}}); err != nil {
			t.Fatalf("%s: %v", value, err)
		}
		if st := f.state(t, id); st != "dispatched" {
			t.Fatalf("%s: 拒绝类补报不得迁移状态，实际 %s", value, st)
		}
		rows, err := f.db.QueryDump(ctx, "SELECT COUNT(*) FROM audit_log WHERE kind='"+auditKind+"'")
		if err != nil || len(rows) != 1 || rows[0][0] != "1" {
			t.Fatalf("%s: 应留 %s 审计 1 行, got %v err %v", value, auditKind, rows, err)
		}
		ignored, _ := f.db.QueryDump(ctx, "SELECT COUNT(*) FROM audit_log WHERE kind='journal_ignored'")
		if len(ignored) == 1 && ignored[0][0] != "0" {
			t.Fatalf("%s: 明确拒绝证据不得落 journal_ignored（%s 行）", value, ignored[0][0])
		}
	}
}

func TestJournalResultPersistedAuditsAndAdvancesStart(t *testing.T) {
	if _, ok := journalVocabulary(t)["result_persisted"]; !ok {
		t.Fatal("词表夹具缺少 result_persisted")
	}
	f := newFixture(t)
	ctx := context.Background()
	id := f.seed(t, "acked")
	if err := f.svc.ReconcileJournal(ctx, testTarget, []JournalEntry{{CommandID: id, Epoch: 1, Started: true, Outcome: "result_persisted", Source: "durable_reliable_v1"}}); err != nil {
		t.Fatal(err)
	}
	if st := f.state(t, id); st != "running" {
		t.Fatalf("result_persisted 应照常推进 started 边，实际 %s", st)
	}
	rows, err := f.db.QueryDump(ctx, "SELECT COUNT(*) FROM audit_log WHERE kind='journal_result_persisted'")
	if err != nil || len(rows) != 1 || rows[0][0] != "1" {
		t.Fatalf("result_persisted 应留专属审计 1 行, got %v err %v", rows, err)
	}
}

func TestJournalUnknownOutcomeIsIgnoredWithExplicitReason(t *testing.T) {
	f := newFixture(t)
	ctx := context.Background()
	id := f.seed(t, "dispatched")
	if err := f.svc.ReconcileJournal(ctx, testTarget, []JournalEntry{{CommandID: id, Epoch: 1, Started: false, Outcome: "totally_unknown", Source: "local"}}); err != nil {
		t.Fatal(err)
	}
	if st := f.state(t, id); st != "dispatched" {
		t.Fatalf("未知 outcome 不得迁移状态，实际 %s", st)
	}
	rows, err := f.db.QueryDump(ctx, "SELECT detail FROM audit_log WHERE kind='journal_ignored'")
	if err != nil || len(rows) != 1 {
		t.Fatalf("未知 outcome 应落 journal_ignored 1 行, got %v err %v", rows, err)
	}
	if rows[0][0] == "无启动/结果字段的空条目" {
		t.Fatalf("未知 outcome 审计文案不得谎称空条目: %s", rows[0][0])
	}
}
