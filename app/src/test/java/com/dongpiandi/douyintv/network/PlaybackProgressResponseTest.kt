package com.dongpiandi.douyintv.network

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackProgressResponseTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun acceptsOnlyExplicitStatusCodes() {
        assertEquals(0, progressWriteStatus(json, """{"status_code":0}"""))
        assertEquals(8, progressWriteStatus(json, """{"status_code":8}"""))
        assertNull(progressWriteStatus(json, ""))
        assertNull(progressWriteStatus(json, "not-json"))
        assertNull(progressWriteStatus(json, """{"message":"ok"}"""))
    }
}
