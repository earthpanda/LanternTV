package com.dongpiandi.douyintv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProgressKeyTest {
    @Test
    fun separatesGuestAndDifferentSessions() {
        val guest = progressKey("video-1", null)
        val first = progressKey("video-1", "sessionid=first-secret")
        val second = progressKey("video-1", "sessionid=second-secret")
        assertNotEquals(guest, first)
        assertNotEquals(first, second)
        assertFalse(first.contains("first-secret"))
    }

    @Test
    fun runtimeCookiesDoNotChangeProgressNamespace() {
        val before = progressKey("video-1", "sessionid=secret; ttwid=old")
        val after = progressKey("video-1", "ttwid=new; sessionid=secret")
        assertEquals(before, after)
        assertNotEquals(after, progressKey("video-2", "sessionid=secret"))
    }
}
