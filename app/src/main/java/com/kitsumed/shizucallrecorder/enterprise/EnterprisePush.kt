package com.kitsumed.shizucallrecorder.enterprise

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Firebase settings of the paired CRM. Each company has its own, so none are built into the app. */
internal data class PushConfig(val projectId: String, val senderId: String, val appId: String, val apiKey: String)

/** Lets the CRM wake QCaller for a new lead. Without it (no Google Play services, or not set up) the 15-minute check still runs. */
internal object EnterprisePush {
    /** Also needed at every process start: a push can be what starts the app. */
    @Synchronized
    fun start(context: Context): Boolean {
        val app = context.applicationContext
        val config = EnterpriseSession.get(app).pushConfig ?: return false
        val current = FirebaseApp.getApps(app).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
        if (current != null) {
            if (current.options.applicationId == config.appId) return true
            current.delete() // Paired with another company's CRM since.
        }
        FirebaseApp.initializeApp(app, FirebaseOptions.Builder()
            .setProjectId(config.projectId)
            .setGcmSenderId(config.senderId)
            .setApplicationId(config.appId)
            .setApiKey(config.apiKey)
            .build())
        return true
    }

    /** Gives the CRM this phone's push address when it is new. Call off the main thread. */
    suspend fun register(context: Context, api: EnterpriseApi) {
        if (!start(context)) return
        val session = EnterpriseSession.get(context)
        val address = Tasks.await(FirebaseMessaging.getInstance().token, 20, TimeUnit.SECONDS)
        if (address == session.pushAddress) return
        api.registerPush(address)
        if (session.isPaired) session.pushAddress = address
    }
}

/** The push carries no lead details; it only means "check the CRM now". */
class EnterprisePushService : FirebaseMessagingService() {
    // Runs on Firebase's own thread, and Android keeps the app awake for about 20 seconds.
    override fun onMessageReceived(message: RemoteMessage) {
        runCatching { runBlocking { withTimeout(15_000) { EnterprisePollWorker.check(applicationContext) } } }
            .onFailure { Enterprise.pollNow(applicationContext) }
    }

    override fun onNewToken(token: String) {
        if (Enterprise.isPaired(this)) Enterprise.pollNow(applicationContext)
    }
}
