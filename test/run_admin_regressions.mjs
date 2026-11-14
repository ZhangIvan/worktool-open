/* Run the actual checkout's admin regressions, without shell or dependencies. */
import { spawnSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const suites = [
  "admin_home_pending.spec.mjs",
  "admin_devices_async.spec.mjs",
  "admin_device_detail_async.spec.mjs",
  "admin_device_wecom_version.spec.mjs",
  "admin_task_tracking_async.spec.mjs",
  "admin_ui_v3.spec.mjs",
  "admin_u2_batch1_admin_states.spec.mjs",
  "admin_callback_state_async.spec.mjs",
  "admin_cron_admission_async.spec.mjs",
  "admin_cron_create_async.spec.mjs",
  "admin_query_retention_async.spec.mjs",
  "admin_message_observations_async.spec.mjs",
  "admin_capture_approvals_async.spec.mjs",
  "admin_breaker_settings_async.spec.mjs",
  "admin_auth_presentation.spec.mjs",
  "admin_token_issue_async.spec.mjs",
  "admin_w3a_batch_config_token.spec.mjs",
  "admin_device_dry_run_claim.spec.mjs",
  "admin_query_pagination.spec.mjs",
  "admin_queue_clear_async.spec.mjs",
  "admin_consistency_matrix.spec.mjs",
  "admin_u02_states_completion.spec.mjs",
  "admin_w4l5b_m3_admin.spec.mjs", // W4 L5b（M3-2 时区 UI/预览/PUT 编辑 + M3-3 rotate/readonly 管理面）
  "admin_w5t1_batch_editor.spec.mjs", // W5 T1（M3-1 批量编辑器：就地校验态/重复行确认/提交门/行内编辑/删行 If-Match 两键面板/七桶/变参 409 确认面/断网恢复/队列 If-Match+batchId 联动）
  "admin_w5t2b_device_badges.spec.mjs", // W5 T2b（M3-4 设备域四态徽标：逐态断言/unreportable 不假绿/restartRestored info/重新下发收敛键/tokens 门禁/审计补全降级面）
];

// Individual suites may support overlays for diagnostics. Never silently accept
// such an override as verification of the delivered checkout.
if (Object.keys(process.env).some(key => key.toUpperCase() === "ADMIN_SOURCE")) {
  console.error("ADMIN_SOURCE must be unset for checkout regression acceptance. Run an individual suite for overlay diagnostics.");
  process.exitCode = 1;
} else if (process.argv.length !== 2) {
  console.error("Usage: node test/run_admin_regressions.mjs (no arguments)");
  process.exitCode = 1;
} else {
  console.log(`Admin source: ${path.join(root, "admin/index.html")}`);
  let failed = 0;
  for (const suite of suites) {
    console.log(`\n=== ${suite} ===`);
    const result = spawnSync(process.execPath, [path.join(root, "test", suite)], {
      cwd: root,
      env: process.env,
      shell: false,
      stdio: "inherit",
    });
    if (result.error || result.signal || result.status !== 0) {
      failed++;
      console.error(`FAIL ${suite}: ${result.error?.message || (result.signal ? `signal ${result.signal}` : `exit ${result.status}`)}`);
    } else {
      console.log(`PASS ${suite}`);
    }
  }
  console.log(`\nAdmin regression suites: ${suites.length - failed} passed, ${failed} failed, ${suites.length} total`);
  process.exitCode = failed ? 1 : 0;
}
