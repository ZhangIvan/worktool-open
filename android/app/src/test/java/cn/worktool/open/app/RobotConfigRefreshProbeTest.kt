package cn.worktool.open.app

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP-7（2026-11-17）：307 配置重拉跨端契约的端侧锁定。
 * 服务端已挂 GET /robot/robotInfo（api.HandleRobotInfoProbe，无鉴权零数据存活探测）。
 * 本测试锁定 App 端消费契约：请求恰好是 GET {base}/robot/robotInfo（无鉴权头、
 * 无 robotId），仅以 HTTP 成功与否判定；2xx→true（配置面可达，307 报告成功并保持
 * 既有配置），非 2xx→false（保持旧配置，失败上报，无自动重试帧）。
 * Go 侧行为在 api/robotinfo_probe_test.go。
 */
class RobotConfigRefreshProbeTest {
    private fun client(code: Int, seen: (Request) -> Unit = {}) =
        DevicePortImpls.PortHttpClients.appConfig.newBuilder().addInterceptor { chain ->
            seen(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                .message("synthetic").body("{\"code\":0,\"message\":\"success\",\"data\":{\"endpoint\":\"robotInfo\",\"reachable\":true}}".toResponseBody()).build()
        }.build()

    @Test fun probesExactUpstreamPathWithGetAndConsumesReachabilityOnly() {
        val probes = mutableListOf<Request>()
        val config = DevicePortImpls.AppConfig({ "https://synthetic.invalid/" }, client(200) { probes.add(it) })
        assertTrue(config.refreshRemoteConfig())
        assertEquals(1, probes.size)
        assertEquals("https://synthetic.invalid/robot/robotInfo", probes.single().url.toString())
        assertEquals("GET", probes.single().method)
        assertEquals(null, probes.single().header("Authorization"))
        assertEquals(null, probes.single().header("X-Device-ID"))
    }

    @Test fun nonSuccessKeepsOldConfigAndFailsClosed() {
        for (code in listOf(404, 405, 500, 503)) {
            val config = DevicePortImpls.AppConfig({ "https://synthetic.invalid/" }, client(code))
            assertFalse("HTTP $code 应判失败（保持旧配置）", config.refreshRemoteConfig())
        }
    }

    @Test fun trailingSlashBaseIsNormalized() {
        val probes = mutableListOf<Request>()
        val config = DevicePortImpls.AppConfig({ "https://synthetic.invalid///" }, client(200) { probes.add(it) })
        assertTrue(config.refreshRemoteConfig())
        assertEquals("https://synthetic.invalid/robot/robotInfo", probes.single().url.toString())
    }
}
