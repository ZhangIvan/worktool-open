package api

import "context"

// Enabled history authorization must not resolve today's mutable device binding.
func (s *Server) commandHistoryTarget(ctx context.Context, robotID string) (string, *apiError) {
	if s.DB.ImmutableRobotOwnershipEnabled() {
		return "", nil
	}
	return s.resolveTarget(ctx, robotID)
}

// Exact tenant equality includes the empty tenant; it is never a wildcard.
// Original device equality detects an inconsistent command target fail-closed.
func (s *Server) commandHistoryPredicate(robotID, tenant, target string) (string, []any) {
	if s.DB.ImmutableRobotOwnershipEnabled() {
		return " WHERE EXISTS (SELECT 1 FROM command_robot_owner_candidate own WHERE own.command_id=c.command_id AND own.device_id=c.target AND own.robot_id=? AND own.tenant=?)", []any{robotID, tenant}
	}
	return " WHERE c.target = ?", []any{target}
}
