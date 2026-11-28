package com.novalinkfiber.novalink_voice

import android.os.Handler
import android.os.Looper
import com.google.firebase.messaging.RemoteMessage
import org.linphone.core.tools.firebase.FirebaseMessaging

/**
 * Android cuts the network of a cached app, so a push could wake the process but the Core
 * couldn't reach the gateway to fetch the call. Linphone's answer is its own PushService, a
 * dataSync foreground service we don't declare. Our phoneCall service lifts the block too,
 * and a high-priority FCM message is allowed to start it.
 */
class NovaLinkFirebaseMessaging : FirebaseMessaging() {
    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        try {
            CallService.start(this)
            val app = applicationContext
            Handler(Looper.getMainLooper()).postDelayed({
                if (!Phone.hasCalls()) CallService.stop(app)
            }, NO_CALL_STOP_MS)
        } catch (e: IllegalStateException) {
            android.util.Log.w("NLV-CALL", "couldn't start call service from push", e)
        }
        super.onMessageReceived(remoteMessage)
    }

    private companion object {
        const val NO_CALL_STOP_MS = 45_000L   // longer than the gateway's 40 s hold
    }
}
