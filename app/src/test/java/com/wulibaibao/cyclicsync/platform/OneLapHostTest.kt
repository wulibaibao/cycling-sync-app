package com.wulibaibao.cyclicsync.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 顽鹿登录入口的 host 约束（2026-12-15）。
 *
 * www.onelap.cn/api/login 也会返回 200 + token，但那个 token 打数据 API 一律
 * 403 "Authorization fail!"；必须用 u.onelap.cn/api/login 拿到的 token。
 */
class OneLapHostTest {
    @Test
    fun `login must go through u onelap`() {
        assertEquals("https://u.onelap.cn/api/login", OneLapClient.LOGIN_API)
    }

    @Test
    fun `data api stays on www onelap`() {
        assertTrue(OneLapClient.LIST_API.startsWith("https://www.onelap.cn/"))
        assertTrue(OneLapClient.UPLOAD_API.startsWith("https://www.onelap.cn/"))
    }
}
