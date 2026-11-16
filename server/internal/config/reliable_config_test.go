package config

import (
	"strings"
	"testing"
)

// W11 Q2（可靠执行面）：-enable-reliable 装配校验规则。
// 测试只经 Load(argv) 驱动、不直接构造带 EnableReliable 的 Config 字面量——
// 保证在实现缺失（flag 未注册）的基线上也能以断言级红证运行，而非仅编译失败。

// testRealm 为库内 recovery_authority.realm 的形状（crypto/rand 32 字节小写
// hex）；这里是合成常量，不对应任何真实库。
const testRealm = "3f2b1c0d5e4a69788796a5b4c3d2e1f0aa0b2d4e6f8a0c2e5c1f9a7b3e2d4c6f"

func TestLoadEnableReliableDefaultOff(t *testing.T) {
	cfg, err := Load([]string{"-listen", "127.0.0.1:0"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if cfg.EnableReliable != "" {
		t.Fatalf("默认必须关闭（零装配零行为），实际 %q", cfg.EnableReliable)
	}
}

func TestLoadEnableReliableRequiresQueryRetention(t *testing.T) {
	_, err := Load([]string{"-enable-reliable=" + testRealm}, nil)
	if err == nil || !strings.Contains(err.Error(), "-enable-query-retention") {
		t.Fatalf("未挂靠 query retention 即放行: %v", err)
	}
}

func TestLoadEnableReliableRealmShape(t *testing.T) {
	bad := map[string]string{
		"uppercase": strings.ToUpper(testRealm),
		"short":     testRealm[:63],
		"long":      testRealm + "a",
		"nonhex":    strings.Replace(testRealm, "a", "z", 1),
		"label":     "worktool-prod-v1",
	}
	for name, value := range bad {
		_, err := Load([]string{"-enable-reliable=" + value, "-enable-query-retention"}, nil)
		if err == nil || !strings.Contains(err.Error(), "64") {
			t.Fatalf("%s: 应按 realm 形状（64 位小写 hex）拒启: %v", name, err)
		}
	}
	cfg, err := Load([]string{"-enable-reliable=" + testRealm, "-enable-query-retention"}, nil)
	if err != nil {
		t.Fatalf("合法 realm 被拒: %v", err)
	}
	if cfg.EnableReliable != testRealm {
		t.Fatalf("flag 值未保留: %q", cfg.EnableReliable)
	}
}

func TestLoadEnableReliableInheritsX11Rules(t *testing.T) {
	// reliable ⇒ query-retention ⇒ 既有 X11 互斥 guard 传递生效（不新增例外）。
	_, err := Load([]string{"-enable-reliable=" + testRealm, "-enable-query-retention", "-enable-robot-registry"}, nil)
	if err == nil || !strings.Contains(err.Error(), "combined") {
		t.Fatalf("X11 互斥 guard 被绕过: %v", err)
	}
	if _, err := Load([]string{"-enable-reliable=" + testRealm, "-enable-query-retention", "-enable-robot-registry", "-enable-combined-d2-registry"}, nil); err != nil {
		t.Fatalf("显式声明的 X11 组合被拒: %v", err)
	}
	// 合成隔离模式与生产 flag 互斥（经由既有 synthetic×retention 规则传递拒绝）。
	if _, err := Load([]string{"-enable-reliable=" + testRealm, "-controlled-query-retention-synthetic", "-db=:memory:", "-listen=127.0.0.1:0", "-admin-ui=x"}, nil); err == nil {
		t.Fatal("合成隔离模式接受了生产 reliable flag")
	}
}
