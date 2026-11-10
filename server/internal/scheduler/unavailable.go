package scheduler

// These reserved types have no confirmed callable contract. Approval, dry run,
// cron and compatibility aliases must not invent an implementation for them.
func CommandUnavailable(typ int) bool {
	switch typ {
	case 215, 216, 217, 231, 232, 241, 242:
		return true
	}
	return false
}
