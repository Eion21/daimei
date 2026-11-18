package eu.kanade.tachiyomi.extension.novel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Explicit, non-exported Android callback endpoint; decoding never executes an APK or grants trust. */
class NovelInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val callback = NovelAndroidInstallBridge.decodeCallback(context, intent) ?: return
        NovelInteractiveInstallRuntime.get(context).onCallback(callback)
        NovelInstallNotifications.notifyChanged(callback.operationId)
    }
}

/** An invalidation hint, not an installer verdict: consumers must re-read their own operation. */
internal object NovelInstallNotifications {
    private val events = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val changed = events.asSharedFlow()

    fun notifyChanged(operationId: String) {
        events.tryEmit(operationId)
    }
}
