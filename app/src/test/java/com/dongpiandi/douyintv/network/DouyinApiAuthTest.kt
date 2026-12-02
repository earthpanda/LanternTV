package com.dongpiandi.douyintv.network

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinApiAuthTest {
    @Test
    fun selfProfileExpiresSessionOnlyForExplicitLoginFailures() {
        assertTrue(isSelfProfileSessionExpired(8, null))
        assertTrue(isSelfProfileSessionExpired(401, null))
        assertTrue(isSelfProfileSessionExpired(4, "登录状态已失效，请重新登录"))
        assertFalse(isSelfProfileSessionExpired(403, "访问需要安全验证"))
        assertFalse(isSelfProfileSessionExpired(500, "服务暂不可用"))
        assertFalse(isSelfProfileSessionExpired(0, null))
    }

    @Test
    fun progressUidUsesLowercaseMd5() {
        val expected = MessageDigest.getInstance("MD5")
            .digest("123456789".toByteArray())
            .joinToString("") { byte -> "%02x".format(byte) }

        assertEquals(expected, accountUidParam("123456789"))
    }
}
