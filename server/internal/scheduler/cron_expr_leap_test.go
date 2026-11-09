package scheduler

import (
	"testing"
	"time"
)

func TestCronNextLeapDayCalendarHorizon(t *testing.T) {
	cases := []struct {
		name, after, want string
	}{
		{"exact_fire", "2028-02-29 00:00:00", "2032-02-29 00:00:00"},
		{"just_after_fire", "2028-02-29 00:00:01", "2032-02-29 00:00:00"},
		{"late_on_leap_day", "2028-02-29 23:59:59", "2032-02-29 00:00:00"},
		{"before_fire", "2028-02-28 23:59:59", "2028-02-29 00:00:00"},
		{"non_leap_century", "2096-02-29 00:00:01", "2104-02-29 00:00:00"},
		{"non_leap_century_exact_fire", "2096-02-29 00:00:00", "2104-02-29 00:00:00"},
		{"leap_century", "2396-02-29 00:00:01", "2400-02-29 00:00:00"},
	}
	expr, err := ParseCron("0 0 29 2 *")
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, ok := expr.Next(at(t, tc.after))
			if !ok || !got.Equal(at(t, tc.want)) {
				t.Fatalf("Next(%s) = %s, %v; want %s, true", tc.after, got, ok, tc.want)
			}
		})
	}
}

func TestCronNextLeapDaySequence(t *testing.T) {
	expr, err := ParseCron("0 0 29 2 *")
	if err != nil {
		t.Fatal(err)
	}
	after := at(t, "2092-03-01 00:00:00")
	for _, year := range []int{2096, 2104, 2108, 2112, 2116} {
		got, ok := expr.Next(after)
		want := time.Date(year, time.February, 29, 0, 0, 0, 0, time.UTC)
		if !ok || !got.Equal(want) {
			t.Fatalf("Next(%s) = %s, %v; want %s, true", after, got, ok, want)
		}
		after = got
	}
}

func TestCronNextCalendarBoundarySemantics(t *testing.T) {
	cases := []struct {
		expr, after, want string
	}{
		{"* * * * *", "2028-02-29 23:59:59", "2028-03-01 00:00:00"},
		{"0 0 31 * *", "2028-04-30 23:59:59", "2028-05-31 00:00:00"},
		{"0 0 29 2 1", "2100-02-01 00:00:00", "2100-02-08 00:00:00"},
		{"0 0 1 1 *", "2099-12-31 23:59:59", "2100-01-01 00:00:00"},
	}
	for _, tc := range cases {
		t.Run(tc.expr+"/"+tc.after, func(t *testing.T) {
			expr, err := ParseCron(tc.expr)
			if err != nil {
				t.Fatal(err)
			}
			got, ok := expr.Next(at(t, tc.after))
			if !ok || !got.Equal(at(t, tc.want)) {
				t.Fatalf("Next(%s) = %s, %v; want %s, true", tc.after, got, ok, tc.want)
			}
		})
	}
	for _, raw := range []string{"0 0 30 2 *", "0 0 31 4 *", "0 0 31 2,4,6,9,11 *"} {
		expr, err := ParseCron(raw)
		if err != nil {
			t.Fatal(err)
		}
		if got, ok := expr.Next(at(t, "2096-02-29 00:00:01")); ok {
			t.Errorf("impossible calendar expression %q unexpectedly fires at %s", raw, got)
		}
	}
}

func TestCronNextLeapDaysAcrossGregorianCycle(t *testing.T) {
	expr, err := ParseCron("0 0 29 2 *")
	if err != nil {
		t.Fatal(err)
	}
	after := at(t, "2000-02-29 00:00:00")
	for year := 2001; year <= 2400; year++ {
		if year%4 != 0 || (year%100 == 0 && year%400 != 0) {
			continue
		}
		want := time.Date(year, time.February, 29, 0, 0, 0, 0, time.UTC)
		got, ok := expr.Next(after)
		if !ok || !got.Equal(want) {
			t.Fatalf("Next(%s) = %s, %v; want %s, true", after, got, ok, want)
		}
		after = got
	}
}

func BenchmarkCronNextImpossibleCalendar(b *testing.B) {
	expr, err := ParseCron("* * 30 2 *")
	if err != nil {
		b.Fatal(err)
	}
	after := time.Date(2096, time.February, 29, 0, 0, 1, 0, time.UTC)
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, ok := expr.Next(after); ok {
			b.Fatal("impossible date matched")
		}
	}
}
