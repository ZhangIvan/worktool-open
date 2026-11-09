package config

import "testing"

func TestRobotRegistryExplicitConfiguration(t *testing.T) {
	cases := []struct {
		args, env  []string
		want, fail bool
	}{
		{nil, nil, false, false},
		{[]string{"-enable-robot-registry"}, nil, true, false},
		{nil, []string{"WT_ENABLE_ROBOT_REGISTRY=true"}, true, false},
		{[]string{"-enable-robot-registry=false"}, []string{"WT_ENABLE_ROBOT_REGISTRY=1"}, false, false},
		{nil, []string{"WT_ENABLE_ROBOT_REGISTRY=typo"}, false, true},
		{[]string{"-enable-robot-registry", "-enable-v1-compat"}, nil, false, true},
	}
	for _, c := range cases {
		cfg, err := Load(c.args, c.env)
		if (err != nil) != c.fail || err == nil && cfg.EnableRobotRegistry != c.want {
			t.Fatalf("args=%v env=%v enabled=%v err=%v", c.args, c.env, cfg.EnableRobotRegistry, err)
		}
	}
}
