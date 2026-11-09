package config

import "testing"

func TestOrdinaryQueryRetentionConfig(t *testing.T) {
	cfg, err := Load(nil, nil)
	if err != nil || cfg.EnableQueryRetention || cfg.Query503GlobalDevice != "" {
		t.Fatal("not default off")
	}
	base := []string{"-enable-query-retention", "-callback-url=http://127.0.0.1:8464/cb", "-callback-secret=local-fixture", "-query-503-global-device=lab-5e2abbae427894be"}
	if _, err = Load(base, nil); err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{"-enable-query-retention=false", "-query-503-global-device=other-device", "-callback-url=", "-enable-v1-compat", "-enable-robot-registry", "-controlled-query-retention-synthetic"} {
		if _, err = Load(append(append([]string{}, base...), bad), nil); err == nil {
			t.Fatalf("accepted conflicting option %s", bad)
		}
	}
}
