package com.dongpiandi.douyintv.network

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileRecommendationFeedTest {
    @Test fun readsVideoAndAuthorFromFeed() {
        val address = text(2, "https://example.test/video")
        val video = bytes(1, address) + number(3, 1080) + number(4, 1920) + number(12, 24000)
        val author = text(1, "123") + text(3, "author") + text(191, "MS4wLjAB-example")
        val item = text(1, "1234567890123456789") + text(2, "title") + bytes(4, author) + bytes(7, video)
        val result = decodeMobileRecommendations(number(1, 0) + bytes(5, item)).single()
        assertEquals("1234567890123456789", result.id)
        assertEquals("title", result.description)
        assertEquals("author", result.authorName)
        assertEquals("MS4wLjAB-example", result.authorSecUid)
        assertEquals(listOf("https://example.test/video"), result.playUrls)
        assertEquals(24000L, result.durationMs)
    }

    @Test fun rejectsTruncatedResponse() {
        assertThrows(IOException::class.java) { decodeMobileRecommendations(byteArrayOf(42, 5, 1)) }
    }

    private fun text(field: Int, value: String) = bytes(field, value.toByteArray())
    private fun bytes(field: Int, value: ByteArray) = varint((field * 8 + 2).toLong()) + varint(value.size.toLong()) + value
    private fun number(field: Int, value: Long) = varint((field * 8).toLong()) + varint(value)
    private fun varint(value: Long): ByteArray {
        var rest = value
        val result = mutableListOf<Byte>()
        do {
            val next = (rest and 127).toInt()
            rest = rest ushr 7
            result += (next or if (rest != 0L) 128 else 0).toByte()
        } while (rest != 0L)
        return result.toByteArray()
    }
}
