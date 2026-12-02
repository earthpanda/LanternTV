package com.dongpiandi.douyintv.network

import android.util.Base64
import com.dongpiandi.douyintv.data.RegisteredDeviceTicket
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import org.json.JSONObject

internal fun RegisteredDeviceTicket.requestHeaders(path: String, registrationCookie: String?): Map<String, String> {
    val publicKey = publicKey ?: run {
        val cookie = requireNotNull(registrationCookie)
        val registration = URLDecoder.decode(cookie.replace("+", "%2B"), Charsets.UTF_8.name())
        JSONObject(String(Base64.decode(registration, Base64.DEFAULT), Charsets.UTF_8))
            .getString("bd-ticket-guard-ree-public-key")
    }
    val ticket = serverData.getString("ticket")
    val timestampSignature = serverData.getString("ts_sign")
    require(ticket.isNotBlank() && timestampSignature.isNotBlank() && publicKey.isNotBlank())

    val timestamp = System.currentTimeMillis() / 1000
    val signedContent = "ticket=$ticket&path=$path&timestamp=$timestamp"
    val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privateKey))
    val signature = Signature.getInstance("SHA256withECDSA").apply {
        initSign(key)
        update(signedContent.toByteArray(Charsets.UTF_8))
    }.sign()
    val clientData = JSONObject()
        .put("ts_sign", timestampSignature)
        .put("req_content", "ticket,path,timestamp")
        .put("req_sign", Base64.encodeToString(signature, Base64.NO_WRAP))
        .put("timestamp", timestamp)
    return mapOf(
        "bd-ticket-guard-ree-public-key" to publicKey,
        "bd-ticket-guard-version" to "2",
        "bd-ticket-guard-iteration-version" to "1",
        "bd-ticket-guard-web-version" to if (timestampSignature.startsWith("ts.1")) "1" else "2",
        "bd-ticket-guard-web-sign-type" to "0",
        "bd-ticket-guard-client-data" to Base64.encodeToString(clientData.toString().toByteArray(), Base64.NO_WRAP),
    )
}
