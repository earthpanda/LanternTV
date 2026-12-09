package com.dongpiandi.douyintv

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException

internal enum class HomeShortcut(val section: HomeSection, val actionId: String, val title: Int) {
    RECOMMEND(HomeSection.RECOMMEND, "recommend", R.string.home_shortcut_recommend),
    HISTORY(HomeSection.HISTORY, "history", R.string.home_shortcut_history),
    LIVE(HomeSection.LIVE, "live", R.string.home_shortcut_live);

    companion object {
        const val ACTION_EXTRA = "com.gentv.tv.home.ACTION_ID"
    }
}

/** Publishes public content and actions over the home content protocol. */
class LanternHomeContentService : Service() {
    private val launcher by lazy { ComponentName(this, LanternActivity::class.java) }
    private val content by lazy { (application as DouyinTvApplication).container.homeContent }
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::reply))

    override fun onBind(intent: Intent) = messenger.binder.takeIf { intent.action == BIND_ACTION }

    private fun reply(request: Message): Boolean {
        val caller = request.replyTo ?: return true
        if (request.what != REQUEST ||
            request.data.getInt("protocolMajor") != 1 ||
            !request.data.getBoolean("mediaGrid") ||
            request.data.getString("component")?.let(ComponentName::unflattenFromString) != launcher
        ) return true

        try {
            caller.send(Message.obtain(null, SNAPSHOT).apply {
                arg1 = request.arg1
                data = Bundle().apply { putString("snapshot", content.snapshot(launcher)) }
            })
        } catch (_: RemoteException) {
            // The host may have left the active content session.
        } catch (_: SecurityException) {
            return true
        }
        content.refresh()
        return true
    }

    private companion object {
        const val BIND_ACTION = "com.gentv.tv.home.BIND_CONTENT"
        const val REQUEST = 1
        const val SNAPSHOT = 2
    }
}
