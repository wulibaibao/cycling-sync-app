package com.wulibaibao.cyclicsync.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 行者 session 自动重登测试。
 *
 * ★ 核心事实（2026-12-06 实测）：
 * 行者的 sessionid 是 **cookie，没有 refresh token** —— 过期是必然的，
 * 不像 IGPSPORT 能提前刷新。过期时接口返回：
 *
 *     HTTP 400: {"code":400,"data":{},"msg":"not allowed"}
 *
 * 修复前：登录探测失败 → 直接 `return "行者登录已失效"` → 整次同步 Fatal，
 * 用户每次都要手动进配置页重新登录。
 *
 * 修复后：探测失败 → 用存着的账号密码自动重登 → 拿到新 sessionid 继续。
 * 只有密码也失效（改过密码）才让用户重新登录。
 */
class XingzheReloginTest {

    private fun isSessionErr(msg: String?) = SyncEngine.isXingzheSessionErrorMessage(msg)

    @Test
    fun `实测的 not allowed 400 识别为 session 失效`() {
        // 用户 2026-12-06 截图里的原文
        assertTrue(
            isSessionErr("HTTP 400: {\"code\":400,\"data\":{},\"msg\":\"not allowed\"}"),
        )
    }

    @Test
    fun `401 403 识别为 session 失效`() {
        assertTrue(isSessionErr("HTTP 401: unauthorized"))
        assertTrue(isSessionErr("HTTP 403: forbidden"))
    }

    @Test
    fun `客户端自己抛的 登录已过期 也算 session 失效`() {
        assertTrue(isSessionErr("登录已过期，请重新登录"))
    }

    @Test
    fun `网络类错误不该触发重登`() {
        // 重登也救不了网络问题 —— 重试只是白打一轮请求
        assertFalse(isSessionErr("下载 FIT 失败: timeout"))
        assertFalse(isSessionErr("上传失败: 连接被重置"))
        assertFalse(isSessionErr("连接超时"))
    }

    @Test
    fun `空消息和 null 不触发重登`() {
        assertFalse(isSessionErr(null))
        assertFalse(isSessionErr(""))
        assertFalse(isSessionErr("   "))
    }

    @Test
    fun `业务错误不该触发重登`() {
        // 行者返回的重复上传 / 参数错误，重登没用
        assertFalse(isSessionErr("上传失败 (code=9006): 已上传"))
        assertFalse(isSessionErr("取 FIT key 失败"))
    }
}
