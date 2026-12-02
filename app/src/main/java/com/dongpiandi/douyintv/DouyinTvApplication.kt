package com.dongpiandi.douyintv

import android.app.Application
import android.webkit.CookieManager
import com.dongpiandi.douyintv.data.DeviceIdentityStore
import com.dongpiandi.douyintv.data.PlaybackProgressStore
import com.dongpiandi.douyintv.data.SessionStore
import com.dongpiandi.douyintv.network.AbogusSigner
import com.dongpiandi.douyintv.network.DouyinApi
import com.dongpiandi.douyintv.network.DouyinQrLogin
import com.dongpiandi.douyintv.network.DouyinWebTransport
import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.data.ExistingDouyinContentGateway

class DouyinTvApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CookieManager.getInstance().setAcceptCookie(true)
        container = AppContainer(this)
    }
}

class AppContainer(application: Application) {
    val content: DouyinContentGateway by lazy { ExistingDouyinContentGateway(this) }
    val signer = AbogusSigner()
    val identityStore = DeviceIdentityStore(application, signer)
    val sessionStore = SessionStore(application)
    val progressStore = PlaybackProgressStore(application)
    val webTransport = DouyinWebTransport(application, sessionStore)
    val api = DouyinApi(
        identityStore = identityStore,
        sessionStore = sessionStore,
        signer = signer,
        webTransport = webTransport,
    )
    internal val qrLogin = DouyinQrLogin(sessionStore, identityStore, signer, api::ttwidForQrLogin)
}
