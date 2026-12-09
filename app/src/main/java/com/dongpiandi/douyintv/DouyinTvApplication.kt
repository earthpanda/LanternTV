package com.dongpiandi.douyintv

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.webkit.CookieManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.dongpiandi.douyintv.data.DeviceIdentityStore
import com.dongpiandi.douyintv.data.PlaybackProgressStore
import com.dongpiandi.douyintv.data.SessionStore
import com.dongpiandi.douyintv.network.AbogusSigner
import com.dongpiandi.douyintv.network.DouyinApi
import com.dongpiandi.douyintv.network.DouyinQrLogin
import com.dongpiandi.douyintv.network.DouyinWebTransport
import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.data.ExistingDouyinContentGateway
import com.example.appupdater.AppUpdater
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
        AppUpdater.cleanupInstalled(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var startedActivities = 0
            private var checkOnResume = true

            override fun onActivityStarted(activity: Activity) {
                startedActivities++
            }

            override fun onActivityStopped(activity: Activity) {
                if (--startedActivities == 0 && !activity.isChangingConfigurations) checkOnResume = true
            }

            override fun onActivityResumed(activity: Activity) {
                if (!checkOnResume || activity !is ComponentActivity) return
                checkOnResume = false
                AppUpdater.checkAndPrompt(activity, activity.lifecycleScope, AppUpdateSettings.REPOSITORY, interactive = false)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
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
