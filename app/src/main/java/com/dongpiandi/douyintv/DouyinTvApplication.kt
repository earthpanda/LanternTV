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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DouyinTvApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        CookieManager.getInstance().setAcceptCookie(true)
        container = AppContainer(this)
        if (resources.getBoolean(R.bool.lantern_search_enabled)) {
            CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    container.api.prepareSearchInBackground()
                    delay(15 * 60_000L)
                }
            }
        }
    }
}

class AppContainer(application: Application) {
    val content: DouyinContentGateway by lazy { ExistingDouyinContentGateway(this) }
    internal val homeContent by lazy { PublicHomeContent(application, api) }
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
