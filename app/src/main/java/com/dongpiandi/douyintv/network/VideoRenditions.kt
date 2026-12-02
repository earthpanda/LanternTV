package com.dongpiandi.douyintv.network

import com.dongpiandi.douyintv.model.VideoRendition
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull

internal fun VideoDto.renditions(json: Json, normalizeUrl: (String) -> String): List<VideoRendition> {
    fun address(value: JsonElement?): UrlListDto? {
        if (value !is JsonObject) return null
        return try {
            json.decodeFromJsonElement<UrlListDto>(value)
        } catch (_: SerializationException) {
            null
        }
    }

    fun UrlListDto?.rendition(hevc: Boolean = false): VideoRendition? {
        val address = this ?: return null
        val width = (address.width as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return null
        val height = (address.height as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return null
        val urls = address.url_list.map(normalizeUrl).filter { it.startsWith("https://") }.distinct()
        return VideoRendition(width, height, hevc, urls).takeIf { urls.isNotEmpty() }
    }

    return buildList {
        for (entry in (bit_rate as? JsonArray).orEmpty()) {
            val rate = entry as? JsonObject ?: continue
            fun field(key: String) = (rate[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            fun enabled(key: String): Boolean {
                val value = rate[key] as? JsonPrimitive ?: return false
                return value.booleanOrNull ?: (value.intOrNull ?: 0) != 0
            }
            val gear = field("gear_name")
            val hdr = field("HDR_bit") == "10" || field("HDR_type") !in listOf("", "0") ||
                gear.contains("hdr", ignoreCase = true) || gear.contains("10bit", ignoreCase = true)
            if (hdr || field("format").equals("dash", ignoreCase = true)) continue
            address(rate["play_addr"]).rendition(enabled("is_h265") || enabled("is_bytevc1"))?.let(::add)
        }
        address(play_addr_h264).rendition()?.let(::add)
        address(play_addr_265).rendition(hevc = true)?.let(::add)
        address(play_addr_bytevc1).rendition(hevc = true)?.let(::add)
    }.distinct()
}
