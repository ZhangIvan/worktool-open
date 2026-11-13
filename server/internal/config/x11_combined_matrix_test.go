package config

import (
	"strings"
	"testing"
)

// X11（PROVISIONAL，2026-11-13）：部署模式组合 × 启动门禁矩阵。
// 互斥 guard 不删除——D2 × registry 未声明组合旗标依旧启动即拒；
// 显式声明组合仅放行启动，消费端兼容性由 api 层行为矩阵测试覆盖。
func TestX11DeploymentModeStartupMatrix(t *testing.T) {
	base := func(mod func(*Config)) Config {
		c := Config{Listen: DefaultListen, DBPath: "worktool.db"}
		if mod != nil {
			mod(&c)
		}
		return c
	}
	legacy := func(c *Config) {}
	d2 := func(c *Config) { c.EnableQueryRetention = true }
	d2Full := func(c *Config) {
		c.EnableQueryRetention = true
		c.EnableQuery239 = true
		c.EnableQuery508 = true
		c.EnableQuery514 = true
		c.EnableMessageCapture = true
		c.MessageCapturePolicy = "incoming-text-snapshot-24h-v1"
		c.CallbackSecret = "synthetic-secret"
	}
	registry := func(c *Config) { c.EnableRobotRegistry = true }
	combined := func(c *Config) { d2(c); registry(c); c.EnableCombinedD2Registry = true }
	combinedFull := func(c *Config) { d2Full(c); registry(c); c.EnableCombinedD2Registry = true }

	cases := []struct {
		name    string
		cfg     Config
		wantErr string // 空 = 启动放行
	}{
		{name: "M0-legacy", cfg: base(legacy)},
		{name: "M1-d2", cfg: base(d2)},
		{name: "M1-d2-full-239-508-514-capture", cfg: base(d2Full)},
		{name: "M2-registry", cfg: base(registry)},
		{name: "X11-d2+registry-undeclared-rejected", cfg: base(func(c *Config) { d2(c); registry(c) }),
			wantErr: "cannot yet be combined with immutable robot registry"},
		{name: "X11-d2-full+registry-undeclared-rejected", cfg: base(func(c *Config) { d2Full(c); registry(c) }),
			wantErr: "cannot yet be combined with immutable robot registry"},
		{name: "M3-combined-declared", cfg: base(combined)},
		{name: "M3-combined-full-declared", cfg: base(combinedFull)},
		{name: "X11-combined-flag-without-registry-rejected", cfg: base(func(c *Config) { d2(c); c.EnableCombinedD2Registry = true }),
			wantErr: "requires both -enable-query-retention and -enable-robot-registry"},
		{name: "X11-combined-flag-without-d2-rejected", cfg: base(func(c *Config) { registry(c); c.EnableCombinedD2Registry = true }),
			wantErr: "requires both -enable-query-retention and -enable-robot-registry"},
		{name: "X11-combined-flag-alone-rejected", cfg: base(func(c *Config) { c.EnableCombinedD2Registry = true }),
			wantErr: "requires both -enable-query-retention and -enable-robot-registry"},
		{name: "d2-subordinate-without-d2-rejected", cfg: base(func(c *Config) { c.EnableQuery239 = true }),
			wantErr: "query239/query508/query514 requires query retention"},
		{name: "capture-without-d2-rejected", cfg: base(func(c *Config) {
			c.EnableMessageCapture = true
			c.MessageCapturePolicy = "incoming-text-snapshot-24h-v1"
			c.CallbackSecret = "s"
		}),
			wantErr: "message observations require D2"},
		{name: "d2+v1compat-rejected", cfg: base(func(c *Config) { d2(c); c.EnableV1Compat = true }),
			wantErr: "synthetic or v1 compatibility mode"},
		{name: "registry+v1compat-rejected", cfg: base(func(c *Config) { registry(c); c.EnableV1Compat = true }),
			wantErr: "robot registry requires authenticated v2"},
		{name: "combined+v1compat-rejected", cfg: base(func(c *Config) { combined(c); c.EnableV1Compat = true }),
			wantErr: "v1 compatibility mode"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := tc.cfg.Validate()
			if tc.wantErr == "" {
				if err != nil {
					t.Fatalf("期望放行，实际拒绝: %v", err)
				}
				return
			}
			if err == nil || !strings.Contains(err.Error(), tc.wantErr) {
				t.Fatalf("期望错误含 %q，实际: %v", tc.wantErr, err)
			}
		})
	}
}

// 组合旗标经 Load 全链（flag 与 env）装载一致性。
func TestX11CombinedFlagLoad(t *testing.T) {
	for _, tc := range []struct {
		name    string
		argv    []string
		environ []string
		want    bool
		wantErr bool
	}{
		{name: "flag-true", argv: []string{
			"-enable-query-retention", "-enable-robot-registry", "-enable-combined-d2-registry", "-db", "x.db",
		}, want: true},
		{name: "flag-false-explicit", argv: []string{
			"-enable-query-retention", "-enable-robot-registry", "-enable-combined-d2-registry=false", "-db", "x.db",
		}, wantErr: true},
		{name: "env-true", argv: []string{"-enable-query-retention", "-enable-robot-registry", "-db", "x.db"},
			environ: []string{"WT_ENABLE_COMBINED_D2_REGISTRY=true"}, want: true},
		{name: "env-invalid-boolean", argv: []string{"-enable-query-retention", "-enable-robot-registry", "-db", "x.db"},
			environ: []string{"WT_ENABLE_COMBINED_D2_REGISTRY=maybe"}, wantErr: true},
		{name: "flag-beats-env", argv: []string{
			"-enable-query-retention", "-enable-robot-registry", "-enable-combined-d2-registry=false", "-db", "x.db",
		}, environ: []string{"WT_ENABLE_COMBINED_D2_REGISTRY=true"}, wantErr: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			cfg, err := Load(tc.argv, tc.environ)
			if tc.wantErr {
				if err == nil {
					t.Fatal("期望 Load 拒绝，实际放行")
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if cfg.EnableCombinedD2Registry != tc.want {
				t.Fatalf("EnableCombinedD2Registry=%v want %v", cfg.EnableCombinedD2Registry, tc.want)
			}
		})
	}
}
