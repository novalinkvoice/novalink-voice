package com.novalinkfiber.novalink_voice

import android.os.Build
import android.os.Bundle
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

/**
 * Thin Flutter host. The Linphone Core lives in [Phone] (process-scoped, owned by
 * the Application) so it survives the Activity being gone. This Activity just wires
 * the method/event channels to it and renders the call screen — including over the
 * lock screen when launched by an incoming-call full-screen intent.
 */
class MainActivity : FlutterFragmentActivity()   /* the fingerprint prompt needs a FragmentActivity */ {
    private val methodCh = "novalink/linphone"
    private val eventCh = "novalink/linphone/events"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        callsChanged = { syncLockScreen() }
        Phone.onCallsChanged = callsChanged
        syncLockScreen()
    }

    private var callsChanged: (() -> Unit)? = null

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        syncLockScreen()
    }

    override fun onDestroy() {
        if (Phone.onCallsChanged === callsChanged) Phone.onCallsChanged = null
        super.onDestroy()
    }

    /** Over the lock screen only while there is a call. Otherwise anyone holding the phone
     *  could open the dialpad and make calls. */
    private fun syncLockScreen() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
        setShowWhenLocked(Phone.hasCalls())
        setTurnScreenOn(Phone.hasCalls())
    }

    /** Runs [go] now, or after the person unlocks the phone. [no] if they don't. */
    private fun whenUnlocked(no: () -> Unit, go: () -> Unit) {
        val km = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
        if (!km.isDeviceLocked) { go(); return }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) { no(); return }
        km.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = go()
            override fun onDismissCancelled() = no()
            override fun onDismissError() = no()
        })
    }

    override fun onResume() {
        super.onResume()
        Phone.refreshRegistration()   // re-register promptly when the user opens the app
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        Phone.ensureCore(applicationContext)

        EventChannel(flutterEngine.dartExecutor.binaryMessenger, eventCh)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(args: Any?, sink: EventChannel.EventSink?) {
                    Phone.onEvent = { m -> runOnUiThread { sink?.success(m) } }
                    Phone.pushCurrentState()   // catch an already-ringing/woken call
                }
                override fun onCancel(args: Any?) { Phone.onEvent = null }
            })

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, methodCh)
            .setMethodCallHandler { call, result ->
                fun s(k: String) = call.argument<String>(k)
                try {
                    when (call.method) {
                        "login" -> {
                            Phone.login(applicationContext, s("domain")!!, s("username")!!,
                                s("password")!!, s("proxy")!!, s("displayName"))
                            result.success(true)
                        }
                        "logout" -> { Phone.logout(applicationContext); result.success(true) }
                        "status" -> result.success(Phone.savedIdentity(applicationContext))
                        "call" -> {
                            val to = s("target")!!
                            if (Phone.isEmergency(to)) result.success(Phone.placeCall(to))
                            else whenUnlocked({ result.success("locked") }) { result.success(Phone.placeCall(to)) }
                        }
                        "answer" -> { Phone.answer(); result.success(true) }
                        "decline" -> { Phone.decline(); result.success(true) }
                        "hangup" -> { Phone.hangup(); result.success(true) }
                        "mute" -> { Phone.setMuted(call.argument<Boolean>("on") == true); result.success(true) }
                        "speaker" -> { Phone.setSpeaker(call.argument<Boolean>("on") == true); result.success(true) }
                        "audioRoute" -> { Phone.setAudioEndpoint(s("route") ?: "earpiece"); result.success(true) }
                        "hold" -> { Phone.setHold(call.argument<Boolean>("on") == true); result.success(true) }
                        "dtmf" -> { Phone.sendDtmf(s("digit") ?: ""); result.success(true) }
                        "transfer" -> {
                            val to = s("target")!!
                            whenUnlocked({ result.success(false) }) { Phone.transfer(to); result.success(true) }
                        }
                        "callLogs" -> result.success(Phone.callLogs())
                        "clearCallLogs" -> { Phone.clearCallLogs(); result.success(true) }
                        "refresh" -> { Phone.refreshRegistration(); result.success(true) }
                        else -> result.notImplemented()
                    }
                } catch (e: Exception) {
                    result.error("phone", e.message, null)
                }
            }
    }
}
