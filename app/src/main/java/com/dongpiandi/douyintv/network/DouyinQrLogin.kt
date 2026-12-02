package com.dongpiandi.douyintv.network

import android.webkit.CookieManager
import android.util.Base64
import android.util.Log
import com.dongpiandi.douyintv.BuildConfig
import com.dongpiandi.douyintv.data.DeviceIdentityStore
import com.dongpiandi.douyintv.data.SessionCookie
import com.dongpiandi.douyintv.data.SessionStore
import java.io.IOException
import java.net.URLEncoder
import java.net.URLDecoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal class DouyinQrLogin(
    private val sessionStore: SessionStore,
    private val identityStore: DeviceIdentityStore,
    private val signer: AbogusSigner,
    private val ttwidForQrLogin: suspend () -> String?,
) {
    class Code(val image: String, val token: String, val seconds: Long)
    enum class Status { Waiting, Scanned, SignedIn, Expired, Limited, Blocked, Verification }
    class Poll(val status: Status, val needsSms: Boolean = false)

    fun attempt() = Attempt()

    fun signOut() {
        sessionStore.clear()
        val manager = CookieManager.getInstance()
        for (name in ACCOUNT_COOKIES) {
            val expired = "$name=; Max-Age=0; Path=/; Secure"
            manager.setCookie(origin.toString(), expired)
            manager.setCookie(origin.toString(), "$expired; Domain=douyin.com")
        }
        manager.flush()
    }

    inner class Attempt {
        private val requestMutex = Mutex()
        private val storedCookies = mutableListOf<Cookie>()
        private val traceId = UUID.randomUUID().toString().take(8)
        private var msToken: String? = null
        private lateinit var deviceKey: KeyPair
        private lateinit var devicePublicKey: String
        private var serverTicket: String? = null
        private var sms: SmsChallenge? = null
        private var verificationTicket: String? = null
        private val client = transport.newBuilder().cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                for (cookie in cookies) {
                    storedCookies.removeAll {
                        it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
                    }
                    if (cookie.expiresAt > System.currentTimeMillis()) storedCookies.add(cookie)
                }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                storedCookies.filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }
        }).build()

        suspend fun create(): Code = withContext(Dispatchers.IO) {
            bootstrapSession()
            ensureActive()
            prepareLogin()
            ensureActive()
            val response = execute(passportRequest("/passport/web/get_qrcode/", qrParams).build())
            val token = response.data.optString("token")
            val image = response.data.optString("qrcode")
            if (token.isBlank() || image.isBlank()) throw IOException("二维码不可用")
            val expiry = response.data.optLong("expire_time", 60)
            val now = System.currentTimeMillis()
            val remaining = when {
                expiry > 100_000_000_000 -> (expiry - now) / 1000
                expiry > 1_000_000_000 -> expiry - now / 1000
                else -> expiry
            }
            Code(image, token, remaining.coerceIn(1, 120))
        }

        private suspend fun bootstrapSession() {
            identityStore.ttwid()?.takeIf { it.isNotBlank() }?.let { setCookie("ttwid", it) }
            try {
                val call = client.newCall(homepageRequest())
                call.timeout().timeout(3, TimeUnit.SECONDS)
                call.execute().use { response ->
                    captureMsToken(response)
                    if (BuildConfig.DEBUG) Log.d("LanternQrLogin", "Homepage bootstrap HTTP ${response.code}")
                }
            } catch (_: IOException) {
                if (BuildConfig.DEBUG) Log.d("LanternQrLogin", "Homepage bootstrap unavailable")
            }
            if (storedCookies.none { it.name == "ttwid" && it.matches(origin) && it.expiresAt > System.currentTimeMillis() }) {
                ttwidForQrLogin()?.let { setCookie("ttwid", it) }
            }
        }

        private fun prepareLogin() {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            deviceKey = generator.generateKeyPair()
            val publicKey = deviceKey.public as ECPublicKey
            val publicPoint = ByteArray(65)
            publicPoint[0] = 4
            listOf(publicKey.w.affineX, publicKey.w.affineY).forEachIndexed { index, coordinate ->
                val bytes = coordinate.toByteArray()
                val size = minOf(32, bytes.size)
                bytes.copyInto(publicPoint, 33 + index * 32 - size, bytes.size - size)
            }
            devicePublicKey = Base64.encodeToString(publicPoint, Base64.NO_WRAP)
            val ticketMetadata = JSONObject()
                .put("bd-ticket-guard-version", 2)
                .put("bd-ticket-guard-iteration-version", 1)
                .put("bd-ticket-guard-ree-public-key", devicePublicKey)
                .put("bd-ticket-guard-web-version", 2)
            val ticketCookie = Base64.encodeToString(ticketMetadata.toString().toByteArray(), Base64.NO_WRAP)
            setCookie("bd_ticket_guard_client_data", URLEncoder.encode(ticketCookie, "UTF-8"))
            setCookie("bd_ticket_guard_client_web_domain", "2")
            setCookie("biz_trace_id", traceId)
            setCookie("s_v_web_id", identityStore.verifyFp)
            try {
                val strategy = passportRequest("/passport/general/login_guiding_strategy/", emptyMap())
                    .removeHeader("web-sdk-version").build()
                client.newCall(strategy).execute().use(::captureSessionMetadata)
            } catch (_: IOException) {
                // This request supplies optional session metadata for the QR request.
            }
        }

        private fun setCookie(name: String, value: String) {
            storedCookies.removeAll { it.name == name && it.domain == origin.host && it.path == "/" }
            storedCookies.add(Cookie.Builder().name(name).value(value).hostOnlyDomain(origin.host).secure().build())
        }

        suspend fun poll(code: Code): Poll = requestMutex.withLock {
            withContext(Dispatchers.IO) {
                val result = check(code)
                val header = result.sessionHeader ?: return@withContext result.poll
                ensureActive()
                val ticket = result.serverTicket
                if (!sessionStore.saveLoginSession(header, ticket, deviceKey.private.encoded, devicePublicKey)) {
                    throw IOException("无法保存登录会话")
                }
                if (BuildConfig.DEBUG) Log.d("LanternQrLogin", "Login saved deviceTicket=${ticket != null}")
                result.poll
            }
        }

        suspend fun sendSmsCode() = requestMutex.withLock {
            withContext(Dispatchers.IO) {
                submitSms("/passport/web/send_code/", null)
                Unit
            }
        }

        suspend fun verifySmsCode(code: String) = requestMutex.withLock {
            val token = withContext(Dispatchers.IO) {
                val response = submitSms("/passport/web/validate_code/", code)
                response.field("ticket").ifBlank {
                    response.data.optJSONObject("data")?.optString("ticket").orEmpty()
                }
            }
            if (token.isBlank()) throw IOException("验证服务未返回票据")
            verificationTicket = token
            sms = null
        }

        private fun submitSms(path: String, code: String?): PassportResponse {
            val challenge = sms ?: throw IOException("短信验证已失效")
            val fields = challenge.parameters.toMutableMap()
            fields["encrypt_uid"] = challenge.account
            fields["verify_ticket"] = challenge.ticket
            fields["type"] = encodeSmsField(challenge.actionType)
            fields["aid"] = "6383"
            fields["std_verify_way"] = SMS_METHOD
            fields["new_authn_sdk_version"] = SMS_SDK_VERSION
            fields["mix_mode"] = "1"
            if (code != null) fields["code"] = encodeSmsField(code)
            val body = FormBody.Builder()
            fields.forEach(body::add)
            val request = passportRequest(path, emptyMap(), body.build(), smsRequest = true)
            val response = execute(request.build())
            if (response.field("error_code").toIntOrNull()?.let { it != 0 } == true ||
                response.root.optString("message") == "error"
            ) throw IOException("短信验证请求失败")
            return response
        }

        private fun smsChallenge(response: PassportResponse): SmsChallenge? {
            val ways = response.data.optJSONArray("verify_ways") ?: return null
            val method = (0 until ways.length()).asSequence().mapNotNull(ways::optJSONObject)
                .firstOrNull { it.optString("verify_way") == SMS_METHOD } ?: return null
            val account = response.field("encrypt_uid")
            val ticket = response.field("verify_ticket")
            if (account.isBlank() || ticket.isBlank()) return null
            val common = response.data.optJSONObject("common_params")
            val params = common?.keys()?.asSequence()?.associateWith(common::optString).orEmpty()
            return SmsChallenge(account, ticket, method.optString("act_type").ifBlank { "22" }, params)
        }

        private fun check(code: Code): PollResult {
            val body = FormBody.Builder().add("token", code.token).add("is_frontier", "false")
            qrParams.forEach(body::add)
            verificationTicket?.let { body.add("verify_ticket", it).add("std_verify_way", SMS_METHOD) }
            val response = execute(passportRequest("/passport/web/check_qrconnect/", emptyMap(), body.build()).build())
            val state = response.field("status").ifBlank { response.field("status_code") }.lowercase()
            val errorCode = response.field("error_code").toIntOrNull() ?: 0
            val redirect = response.redirect ?: sequenceOf("redirect_url", "redirect_uri", "login_url")
                .map(response::field)
                .firstOrNull { it.startsWith("/") || it.startsWith("https://") }
            if (BuildConfig.DEBUG && errorCode != 0) {
                Log.w("LanternQrLogin", "Passport returned error code $errorCode")
            }
            if (redirect != null || state in setOf("3", "confirmed", "confirm") ||
                SessionCookie.hasSession(sessionHeader())) {
                val header = complete(redirect)
                return PollResult(Poll(Status.SignedIn), header, serverTicket)
            }
            if (errorCode == 2046) {
                verificationTicket = null
                sms = smsChallenge(response)
                return PollResult(Poll(Status.Verification, needsSms = sms != null))
            }
            val status = when {
                errorCode == 4031 -> Status.Blocked
                errorCode == 7 -> Status.Limited
                errorCode != 0 -> throw IOException("扫码状态不可用")
                state in setOf("2", "scan", "scanned") -> Status.Scanned
                state in setOf("4", "5", "expired", "refused") -> Status.Expired
                else -> Status.Waiting
            }
            return PollResult(Poll(status))
        }

        private fun complete(redirect: String?): String {
            followLoginRedirects(redirect)
            if (msToken.isNullOrBlank() || serverTicket == null || !SessionCookie.hasSession(sessionHeader())) {
                try {
                    val landingRedirect = client.newCall(homepageRequest()).execute().use(::captureLandingResponse)
                    followLoginRedirects(landingRedirect)
                } catch (_: IOException) {
                    // A redirect may already have supplied the account session.
                }
            }
            val header = sessionHeader()
            if (!SessionCookie.hasSession(header)) throw IOException("未收到登录会话")
            return header
        }

        private fun followLoginRedirects(redirect: String?) {
            var location = redirect
            var base = origin
            for (hop in 0 until 6) {
                val target = location ?: break
                val next = base.resolve(target) ?: throw IOException("登录跳转地址无效")
                if (!next.isHttps || !LOGIN_DOMAINS.any { next.host == it || next.host.endsWith(".$it") }) {
                    throw IOException("登录跳转地址无效")
                }
                base = next
                val follow = request(next).header("Accept", "text/html,application/xhtml+xml").build()
                location = client.newCall(follow).execute().use(::captureLandingResponse)
            }
        }

        private fun captureLandingResponse(response: okhttp3.Response): String? {
            captureSessionMetadata(response)
            return response.header("Location").takeIf { response.isRedirect }
        }

        private fun sessionHeader(): String {
            val now = System.currentTimeMillis()
            return storedCookies.filter { it.expiresAt > now && it.matches(origin) }
                .joinToString("; ") { "${it.name}=${it.value}" }
        }

        private fun captureMsToken(response: okhttp3.Response) {
            response.header("X-Ms-Token")?.takeIf { it.isNotBlank() }?.let {
                msToken = it
                setCookie("msToken", it)
            }
        }

        private fun captureSessionMetadata(response: okhttp3.Response) {
            captureMsToken(response)
            val url = response.request.url
            if (!url.isHttps || (url.host != "douyin.com" && !url.host.endsWith(".douyin.com"))) return
            val now = System.currentTimeMillis()
            val headerTicket = response.headers("bd-ticket-guard-server-data").asReversed()
                .firstNotNullOfOrNull(::readServerTicket)
            val cookieTicket = if (headerTicket == null) {
                storedCookies.asReversed().firstNotNullOfOrNull { cookie ->
                    if (cookie.name == "bd_ticket_guard_server_data" && cookie.expiresAt > now &&
                        (cookie.matches(url) || cookie.matches(origin))
                    ) readServerTicket(cookie.value) else null
                }
            } else null
            (headerTicket ?: cookieTicket)?.let { serverTicket = it }
        }

        private fun passportRequest(
            path: String,
            parameters: Map<String, String>,
            body: FormBody? = null,
            smsRequest: Boolean = false,
        ): Request.Builder {
            val params = SignedParams()
                .add("aid", "6383")
                .add("passport_jssdk_version", if (smsRequest) "5.1.2" else "3.4.13")
                .add("passport_jssdk_type", if (smsRequest) "lite" else "normal")
                .add("is_from_ttaccountsdk", "1")
                .add("account_app_language", "zh-CN")
                .add("language", "zh")
            if (smsRequest) {
                params.add("new_authn_sdk_version", SMS_SDK_VERSION)
            } else {
                params.add("account_sdk_source", "web")
                    .add("biz_trace_id", traceId)
                    .add("device_platform", "web_app")
                if (path.startsWith("/passport/web/")) {
                    params.add("is_from_iesaccountsaas", "1")
                        .add("fp", identityStore.verifyFp)
                        .add("verifyFp", identityStore.verifyFp)
                }
                msToken?.let { params.add("msToken", it) }
            }
            parameters.forEach(params::add)
            val bodyText = body?.let { form ->
                (0 until form.size).joinToString("&") {
                    "${form.encodedName(it)}=${form.encodedValue(it)}"
                }
            }.orEmpty()
            val query = if (smsRequest) params.encoded() else params.sign(signer, bodyText)
            val url = origin.newBuilder().encodedPath(path).encodedQuery(query).build()
            return request(url)
                .apply {
                    if (!smsRequest) {
                        header("web-sdk-version", "1")
                        header("x-tt-passport-trace-id", traceId)
                    }
                    val csrf = storedCookies.firstOrNull { it.name == "passport_csrf_token" && it.matches(url) }
                        ?: storedCookies.firstOrNull { it.name == "passport_csrf_token_default" && it.matches(url) }
                    csrf?.let { header("x-tt-passport-csrf-token", it.value) }
                    if (body != null) post(body)
                }
        }

        private fun execute(request: Request): PassportResponse = client.newCall(request).execute().use { response ->
            captureSessionMetadata(response)
            if (response.isRedirect) {
                return@use PassportResponse(JSONObject(), response.header("Location"))
            }
            if (!response.isSuccessful) throw IOException("抖音登录请求失败")
            val root = JSONObject(response.body?.string().orEmpty())
            PassportResponse(root.optJSONObject("data") ?: root, root = root)
        }
    }

    private class PassportResponse(val data: JSONObject, val redirect: String? = null, val root: JSONObject = data) {
        fun field(key: String): String = data.optString(key).ifBlank { root.optString(key) }
    }
    private class PollResult(val poll: Poll, val sessionHeader: String? = null, val serverTicket: String? = null)
    private class SmsChallenge(
        val account: String,
        val ticket: String,
        val actionType: String,
        val parameters: Map<String, String>,
    )

    private companion object {
        val origin = "https://www.douyin.com/".toHttpUrl()
        const val SMS_METHOD = "mobile_sms_verify"
        const val SMS_SDK_VERSION = "1.0.0.413"
        val LOGIN_DOMAINS = setOf("douyin.com", "snssdk.com")
        val qrParams = mapOf(
            "need_logo" to "false",
            "is_new_login" to "1",
            "need_short_url" to "true",
            "next" to "https://www.douyin.com",
        )
        val transport = OkHttpClient.Builder()
            .followRedirects(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
        val ACCOUNT_COOKIES = listOf(
            "sessionid", "sessionid_ss", "sid_tt", "sid_guard", "sid_ucp_v1", "ssid_ucp_v1",
            "uid_tt", "uid_tt_ss", "passport_auth_status", "passport_auth_status_ss",
        )

        fun request(url: HttpUrl): Request.Builder = Request.Builder().url(url)
            .header("User-Agent", DouyinApi.USER_AGENT)
            .header("Accept", "application/json, text/javascript")
            .header("Origin", "https://www.douyin.com")
            .header("Referer", origin.toString())

        fun homepageRequest(): Request =
            request(origin).header("Accept", "text/html,application/xhtml+xml").build()

        fun encodeSmsField(value: String): String = value.toByteArray(Charsets.UTF_8).joinToString("") {
            ((it.toInt() xor 5) and 0xff).toString(16).padStart(2, '0')
        }

        fun readServerTicket(value: String): String? = runCatching {
            val encoded = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
                .replace('-', '+').replace('_', '/')
            val data = JSONObject(String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8))
            data.toString().takeIf { data.optString("ticket").isNotBlank() && data.optString("ts_sign").isNotBlank() }
        }.getOrNull()
    }
}
