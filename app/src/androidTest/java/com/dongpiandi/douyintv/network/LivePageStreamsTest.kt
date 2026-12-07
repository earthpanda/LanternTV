package com.dongpiandi.douyintv.network

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LivePageStreamsTest {
    @Test fun onlyUsesTheRequestedRoomAndRejectsMissingStreams() {
        val hydration = """5:["${'$'}","div",null,{"state":{"room":{"id_str":"12345","stream_url":{"hls_pull_url":"http://media.example/test.m3u8"}}}}]"""
        val longChunk = JSONObject.quote("x".repeat(200_000))
        val html = "<script>self.__pace_f.push([1,$longChunk])</script>" +
            "<script>self.__pace_f.push([1,${JSONObject.quote(hydration)}])</script>"
        assertEquals("https://media.example/test.m3u8", livePageStream(html, "12345"))
        assertNull(livePageStream(html, "54321"))
        assertNull(livePageStream(html, "../12345"))
        assertNull(livePageStream("<html></html>", "12345"))
    }
}
