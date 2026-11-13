package scheduler

import (
	"testing"
	"time"
)

func TestIndependentCronDST(t *testing.T) {
	cases := []struct{ name, zone, expr, after, want string }{
		{"apia_skipped_day", "Pacific/Apia", "0 12 30 12 *", "2011-12-30T09:00:00Z", "2011-12-30T10:00:00Z"},
		{"utc_strict", "UTC", "30 2 * * *", "2026-10-25T02:30:00Z", "2026-10-26T02:30:00Z"},
		{"berlin_first_consumed", "Europe/Berlin", "30 2 * * *", "2026-10-25T00:30:00Z", "2026-10-26T01:30:00Z"},
		{"lord_howe_first", "Australia/Lord_Howe", "45 1 * * *", "2026-04-04T13:00:00Z", "2026-04-04T14:45:00Z"},
		{"lord_howe_first_consumed", "Australia/Lord_Howe", "45 1 * * *", "2026-04-04T14:45:00Z", "2026-04-05T15:15:00Z"},
		{"lord_howe_gap", "Australia/Lord_Howe", "15 2 * * *", "2026-10-03T15:00:00Z", "2026-10-03T15:30:00Z"},
		{"new_york_gap", "America/New_York", "30 2 * * *", "2026-03-08T06:45:00Z", "2026-03-08T07:00:00Z"},
		{"berlin_gap_consumed", "Europe/Berlin", "30 2 * * *", "2026-03-29T01:00:00Z", "2026-03-30T00:30:00Z"},
	}
	for _, tt := range cases {
		t.Run(tt.name, func(t *testing.T) {
			loc, err := time.LoadLocation(tt.zone)
			if err != nil {
				t.Fatal(err)
			}
			c, err := ParseCron(tt.expr)
			if err != nil {
				t.Fatal(err)
			}
			after, _ := time.Parse(time.RFC3339, tt.after)
			want, _ := time.Parse(time.RFC3339, tt.want)
			got, _, ok := c.NextWithDST(after.In(loc))
			if !ok || !got.Equal(want) {
				t.Fatalf("got %v ok=%v want %v", got, ok, want)
			}
		})
	}
}
