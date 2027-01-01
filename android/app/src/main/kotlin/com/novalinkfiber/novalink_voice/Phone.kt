package com.novalinkfiber.novalink_voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import java.util.concurrent.Executor
import androidx.annotation.RequiresApi
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.linphone.core.Account
import org.linphone.core.AudioDevice
import org.linphone.core.AVPFMode
import org.linphone.core.Call
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.MediaEncryption
import org.linphone.core.Reason
import org.linphone.core.RegistrationState
import org.linphone.core.LogLevel
import org.linphone.core.TransportType

/**
 * Process-wide Linphone Core. Lives in the Application (not the Activity) so the
 * Core can come up when FCM wakes a killed app in the background. Holds the call
 * engine, drives the incoming-call notification, and bridges state to Flutter
 * (when the UI is attached) via [onEvent].
 *
 * Signalling: the app registers to the Flexisip push gateway on voice-01
 * (TLS 5062). Flexisip passes REGISTER/INVITE to FusionPBX, which authenticates
 * with the extension's own SIP password, and wakes us with an FCM push when a
 * call arrives while we're asleep. Media goes straight to FreeSWITCH (no relay).
 */
object Phone {
    private const val SECURE_PREFS = "novalink_secure"
    private const val LEGACY_PREFS = "novalink"            // phase-1 plaintext prefs, wiped on upgrade
    private const val CH_INCOMING = "nl_incoming_call_v2"   // channel carries a ringtone sound
    private const val NOTIF_INCOMING = 42
    private const val TELECOM_ACCOUNT_ID = "novalink_voice"

    @Volatile var core: Core? = null; private set
    @Volatile var currentCall: Call? = null
    /** Set by MainActivity while its Flutter engine is alive; null when detached. */
    @Volatile var onEvent: ((Map<String, Any?>) -> Unit)? = null

    private lateinit var appCtx: Context
    private var lastRegState: String = "None"
    private var lastRegMessage: String = ""
    private var incomingCaller: String = ""
    private var incomingName: String = ""
    private var phoneAccountHandle: PhoneAccountHandle? = null

    // Audio route as Telecom reports it (CallAudioState.ROUTE_*); null = no Telecom call.
    @Volatile private var telecomRoute: Int? = null
    @Volatile private var telecomRouteMask: Int = 0
    // What the user picked (e.g. Speaker while the call was still ringing); applied once media runs,
    // for the non-Telecom fallback path where Telecom isn't driving the route.
    @Volatile private var desiredRoute: Int? = null
    // Outgoing call waiting for Telecom to hand us a Connection.
    @Volatile private var pendingOutgoing: String? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    fun mainExecutor(): Executor = Executor { main.post(it) }

    private val listener = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(
            core: Core, account: Account, state: RegistrationState?, message: String
        ) {
            lastRegState = state?.name ?: "None"
            lastRegMessage = message
            emit(mapOf("type" to "registration", "state" to lastRegState, "message" to message))
        }

        override fun onCallStateChanged(
            core: Core, call: Call, state: Call.State?, message: String
        ) {
            val ended = state == Call.State.End || state == Call.State.Released ||
                state == Call.State.Error
            currentCall = if (ended) core.currentCall ?: core.calls.firstOrNull { it != call } else call
            when (state) {
                Call.State.IncomingReceived -> {
                    core.reloadSoundDevices()   // pick up a headset/car/earbuds connected since startup
                    incomingCaller = userPart(call.remoteAddress.asStringUriOnly())
                    incomingName = call.remoteAddress.displayName ?: ""
                    // Hand the call to Telecom so the OS grants mic/audio when we answer
                    // even from a push-woken background state. Telecom calls back into
                    // onShowIncomingCallUi() -> we post the ringing notification.
                    if (!startTelecomIncoming()) showIncomingCallUi()   // fallback if Telecom unavailable
                }
                Call.State.OutgoingInit -> { core.reloadSoundDevices(); CallService.start(appCtx) }
                Call.State.Connected, Call.State.StreamsRunning -> {
                    cancelIncomingNotification()
                    CallService.start(appCtx)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        NovaLinkConnection.current?.setActive()
                    // Streams are (re)built on answer, re-INVITE and resume: point them at
                    // the route Telecom chose, or they fall back to the earpiece.
                    if (state == Call.State.StreamsRunning) applyRoute(call)
                }
                Call.State.End, Call.State.Released, Call.State.Error -> {
                    cancelIncomingNotification()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                        NovaLinkConnection.current?.finish(android.telecom.DisconnectCause.REMOTE)
                    if (core.callsNb == 0) { CallService.stop(appCtx); telecomRoute = null; desiredRoute = null }
                }
                else -> {}
            }
            emit(callEvent(call, state, message))
            main.post { onCallsChanged?.invoke() }
        }

        override fun onAudioDevicesListUpdated(core: Core) {
            // A headset / car / earbuds just (dis)connected: re-point the live call at the
            // right device (the reload may be what finally made a Bluetooth device appear)
            // and refresh the UI's route options.
            core.calls.forEach { applyRoute(it) }
            currentCall?.let { emit(callEvent(it, it.state)) }
        }
    }

    private fun userPart(uri: String) = uri.replaceFirst(Regex("^sips?:"), "").substringBefore('@')

    private fun callEvent(call: Call, state: Call.State?, message: String = "") = mapOf(
        "type" to "call",
        "state" to (state?.name ?: ""),
        "message" to message,
        "incoming" to (call.dir == Call.Dir.Incoming),
        "remote" to userPart(call.remoteAddress.asStringUriOnly()),
        "name" to (call.remoteAddress.displayName ?: ""),
        "duration" to call.duration,
        "muted" to !(core?.isMicEnabled ?: true),
        "route" to currentRouteId(call),
        "routes" to audioRoutes(),
        "speaker" to (currentType(call) == "speaker"),
        "bluetooth" to (currentType(call) == "bluetooth"),
        "paused" to (state == Call.State.Paused || state == Call.State.Pausing),
    )

    /** Where the call's audio is going now, as a short name the UI understands. */
    private fun currentRouteName(call: Call?): String {
        telecomRoute?.let {
            return when (it) {
                CallAudioState.ROUTE_SPEAKER -> "speaker"
                CallAudioState.ROUTE_BLUETOOTH -> "bluetooth"
                CallAudioState.ROUTE_WIRED_HEADSET -> "wired"
                else -> "earpiece"
            }
        }
        return when (call?.outputAudioDevice?.type) {
            AudioDevice.Type.Speaker -> "speaker"
            AudioDevice.Type.Bluetooth, AudioDevice.Type.HearingAid -> "bluetooth"
            AudioDevice.Type.Headset, AudioDevice.Type.Headphones -> "wired"
            else -> "earpiece"
        }
    }

    /** The routes the user can pick right now — from Telecom when it's driving, else from Linphone. */
    private fun availableRoutes(): List<String> {
        val mask = telecomRouteMask
        if (telecomRoute != null && mask != 0) {
            val out = mutableListOf<String>()
            if (mask and CallAudioState.ROUTE_EARPIECE != 0) out += "earpiece"
            if (mask and CallAudioState.ROUTE_SPEAKER != 0) out += "speaker"
            if (mask and CallAudioState.ROUTE_BLUETOOTH != 0) out += "bluetooth"
            if (mask and CallAudioState.ROUTE_WIRED_HEADSET != 0) out += "wired"
            return out
        }
        val devices = core?.audioDevices ?: return emptyList()
        fun has(vararg t: AudioDevice.Type) =
            devices.any { d -> d.type in t && d.hasCapability(AudioDevice.Capabilities.CapabilityPlay) }
        val out = mutableListOf<String>()
        if (has(AudioDevice.Type.Earpiece)) out += "earpiece"
        if (has(AudioDevice.Type.Speaker)) out += "speaker"
        if (has(AudioDevice.Type.Bluetooth, AudioDevice.Type.HearingAid)) out += "bluetooth"
        if (has(AudioDevice.Type.Headset, AudioDevice.Type.Headphones)) out += "wired"
        return out
    }

    private fun routeLabel(type: String) = when (type) {
        "speaker" -> "Speaker"
        "bluetooth" -> "Bluetooth"
        "wired" -> "Headset"
        else -> "Phone"
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun endpointTypeName(type: Int) = when (type) {
        CallEndpoint.TYPE_SPEAKER -> "speaker"
        CallEndpoint.TYPE_BLUETOOTH -> "bluetooth"
        CallEndpoint.TYPE_WIRED_HEADSET -> "wired"
        CallEndpoint.TYPE_EARPIECE -> "earpiece"
        else -> "unknown"
    }

    /**
     * The selectable audio devices for the UI picker. On Android 14+ Telecom hands us one entry
     * per physical device — so two Bluetooth devices (the car and the earbuds) show up separately,
     * each with its own name and stable id. Older Android (or before Telecom is driving) falls back
     * to one entry per route category.
     */
    private fun audioRoutes(): List<Map<String, String>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val eps = NovaLinkConnection.current?.availableEndpoints().orEmpty()
            val order = audioOptions().associate { it.id to it.kind.ordinal }
            if (eps.isNotEmpty()) return eps.sortedBy { order[it.identifier.toString()] ?: 9 }.map {
                mapOf("id" to it.identifier.toString(),
                      "type" to endpointTypeName(it.endpointType),
                      "name" to it.endpointName.toString())
            }
        }
        return availableRoutes().map { mapOf("id" to it, "type" to it, "name" to routeLabel(it)) }
    }

    /** Id of the device the call audio is on now (a specific endpoint id on 14+, else a route name). */
    private fun currentRouteId(call: Call?): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            NovaLinkConnection.current?.activeEndpoint()?.let { return it.identifier.toString() }
        return currentRouteName(call)
    }

    /** Category of the current device, for the speaker/bluetooth flags. */
    private fun currentType(call: Call?): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            NovaLinkConnection.current?.activeEndpoint()?.let { return endpointTypeName(it.endpointType) }
        return currentRouteName(call)
    }

    /** Name of the active Telecom endpoint (14+) so Linphone opens that same device's mic/speaker. */
    private fun activeEndpointName(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return NovaLinkConnection.current?.activeEndpoint()?.endpointName?.toString()
    }

    // ---- which device a call starts on: headphones, car, phone. Watch and speaker only by hand. ----
    val audioPicker = AudioPicker()

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun audioOptions(): List<AudioOption> = NovaLinkConnection.current?.availableEndpoints().orEmpty().mapNotNull {
        val kind = when (it.endpointType) {
            CallEndpoint.TYPE_WIRED_HEADSET -> AudioKind.HEADPHONES
            CallEndpoint.TYPE_BLUETOOTH -> it.endpointName.toString().let { n -> AudioPicker.bluetoothKind(n, bluetoothClass(n)) }
            CallEndpoint.TYPE_EARPIECE -> AudioKind.PHONE
            CallEndpoint.TYPE_SPEAKER -> AudioKind.SPEAKER
            else -> return@mapNotNull null
        }
        AudioOption(it.identifier.toString(), kind)
    }

    /** What the paired device with this name says it is. Null without the Bluetooth permission. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun bluetoothClass(name: String): Int? = try {
        (appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter?.bondedDevices
            ?.firstOrNull { (it.alias ?: it.name).equals(name, true) || it.name.equals(name, true) }?.bluetoothClass?.deviceClass
    } catch (e: Exception) { null }

    /** Move the call to the right device if Android chose another one (Android 14+). */
    private fun preferAudio() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || desiredRoute != null) return
        val conn = NovaLinkConnection.current ?: return
        val to = audioPicker.next(audioOptions(), conn.activeEndpoint()?.identifier?.toString(),
            android.os.SystemClock.elapsedRealtime()) ?: return
        conn.requestEndpointId(to)
    }

    /** They answered on the watch or car itself: leave the sound there. */
    fun keepCurrentAudio() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            NovaLinkConnection.current?.activeEndpoint()?.let { audioPicker.userPicked(it.identifier.toString()) }
    }

    /** Telecom's endpoints (or the active one) changed: realign Linphone's device and refresh the UI. */
    fun onEndpointsChanged() {
        main.post {
            preferAudio()
            core?.calls?.forEach { applyRoute(it) }
            currentCall?.let { emit(callEvent(it, it.state)) }
        }
    }

    private fun emit(m: Map<String, Any?>) { onEvent?.invoke(m) }

    /** Re-send current state so a freshly-attached UI catches an in-flight call. */
    fun pushCurrentState() {
        emit(mapOf("type" to "registration", "state" to lastRegState, "message" to lastRegMessage))
        currentCall?.let { emit(callEvent(it, it.state)) }
    }

    // ---- credentials (Android Keystore-backed) ----

    private fun prefs(ctx: Context): SharedPreferences = try {
        openPrefs(ctx)
    } catch (e: Exception) {
        // Encrypted with a key this install doesn't have, such as a copy restored from an
        // older backup. It can never be read, and this runs at startup, so an exception here
        // would crash the app on every launch. Start clean: they just sign in again.
        android.util.Log.w("NLV-CALL", "saved login unreadable, clearing it", e)
        ctx.deleteSharedPreferences(SECURE_PREFS)
        openPrefs(ctx)
    }

    private fun openPrefs(ctx: Context): SharedPreferences {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            ctx, SECURE_PREFS, key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private fun instanceId(context: Context): String {
        val prefs = context.getSharedPreferences("sip_instance", Context.MODE_PRIVATE)
        prefs.getString("uuid", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        prefs.edit().putString("uuid", id).commit()
        return id
    }

    fun ensureCore(context: Context): Core {
        core?.let { return it }
        appCtx = context.applicationContext
        // The May prototype kept a test SIP password in plain prefs; drop it.
        appCtx.deleteSharedPreferences(LEGACY_PREFS)
        Factory.instance().enableLogcatLogs(true)
        if (BuildConfig.DEBUG) Factory.instance().loggingService.setLogLevel(LogLevel.Debug)
        // Same SIP instance-id (+sip.instance / GRUU) on every launch. With no saved config the SDK
        // made a new one per process, so a push-woken app registered as a different device and the
        // waiting call, addressed to the old id, never reached it. Only the id is saved here: a
        // config file on disk would also hold the SIP password.
        val config = Factory.instance().createConfigFromString("[misc]\nuuid=${instanceId(appCtx)}\n")
        val c = Factory.instance().createCoreWithConfig(config, appCtx)
        c.setUserAgent("NovaLink Voice Android", BuildConfig.VERSION_NAME)
        // Verify the server: Let's Encrypt roots shipped in assets (the SDK's own
        // CA bundle predates the current LE chain).
        appCtx.assets.open("le-roots.pem").bufferedReader().use { c.setRootCaData(it.readText()) }
        c.verifyServerCertificates(true)
        c.verifyServerCn(true)
        // Audio profile tuned live (echo limiter + balanced gains).
        c.isEchoCancellationEnabled = true
        c.isEchoLimiterEnabled = true
        c.isGenericComfortNoiseEnabled = false
        c.isAgcEnabled = false
        c.isAdaptiveRateControlEnabled = true
        c.micGainDb = -1.0f
        c.playbackGainDb = 1.0f
        // No ICE/STUN/TURN: FreeSWITCH latches to our real RTP source (symmetric
        // RTP / auto-adjust), which handles CG-NAT and 464XLAT mobile networks.
        val nat = c.createNatPolicy()
        nat.isStunEnabled = false
        nat.isTurnEnabled = false
        nat.isIceEnabled = false
        nat.isUpnpEnabled = false
        c.natPolicy = nat
        // Plain RTP/AVP, no AVPF — matches FusionPBX/Flowroute.
        c.setMediaEncryption(MediaEncryption.None)
        c.avpfMode = AVPFMode.Disabled
        // Push: SDK fetches the FCM token and stamps push params into REGISTER.
        c.isPushNotificationEnabled = true
        c.addListener(listener)
        c.start()
        c.isAutoIterateEnabled = true
        core = c
        createIncomingChannel()
        registerPhoneAccount()
        return c
    }

    // ---- Telecom (self-managed) so a push-woken call gets mic/audio ----

    private fun registerPhoneAccount() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val handle = PhoneAccountHandle(
                ComponentName(appCtx, NovaLinkConnectionService::class.java), TELECOM_ACCOUNT_ID
            )
            val account = PhoneAccount.builder(handle, "NovaLink Voice")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)   // so placeCall() accepts our calls
                .build()
            tm.registerPhoneAccount(account)
            phoneAccountHandle = handle
        } catch (e: Exception) {
            phoneAccountHandle = null   // fall back to plain notification path
        }
    }

    /** @return true if Telecom accepted the incoming call (it will call back onShowIncomingCallUi). */
    private fun startTelecomIncoming(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val handle = phoneAccountHandle ?: return false
        return try {
            val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val callExtras = Bundle().apply {
                putString(NovaLinkConnectionService.KEY_CALLER, incomingName.ifEmpty { incomingCaller })
            }
            val extras = Bundle().apply {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts("sip", incomingCaller, null))
                putBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS, callExtras)
            }
            tm.addNewIncomingCall(handle, extras)
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---- account ----

    /**
     * Register [username]@[domain] through [proxy] (the Flexisip push gateway),
     * authenticating to FusionPBX with the extension's SIP password.
     */
    fun login(context: Context, domain: String, username: String, password: String,
              proxy: String, displayName: String?, persist: Boolean = true) {
        val c = ensureCore(context)
        c.clearAccounts(); c.clearAllAuthInfo()
        val auth = Factory.instance().createAuthInfo(username, null, password, null, null, domain, null)
        c.addAuthInfo(auth)
        val params = c.createAccountParams()
        val identity = Factory.instance().createAddress("sip:$username@$domain")
        if (!displayName.isNullOrBlank()) identity?.setDisplayName(displayName)
        params.identityAddress = identity
        val server = Factory.instance().createAddress(proxy)
        server?.transport = TransportType.Tls
        params.serverAddress = server
        params.isRegisterEnabled = true
        params.pushNotificationAllowed = true
        params.remotePushNotificationAllowed = true
        val account = c.createAccount(params)
        c.addAccount(account)
        c.defaultAccount = account
        if (persist) {
            prefs(appCtx).edit()
                .putString("domain", domain).putString("user", username).putString("pass", password)
                .putString("proxy", proxy).putString("name", displayName ?: "")
                .apply()
        }
    }

    fun logout(context: Context) {
        val c = ensureCore(context)
        c.terminateAllCalls()
        // Send an explicit un-REGISTER (Expires: 0) and let it actually go out BEFORE we wipe the
        // account — otherwise the binding lingers on Flexisip and keeps catching forked calls.
        c.accountList.forEach { a ->
            val p = a.params.clone(); p.isRegisterEnabled = false; a.params = p
        }
        c.refreshRegisters()
        prefs(appCtx).edit().clear().apply()
        lastRegState = "None"
        emit(mapOf("type" to "registration", "state" to "None", "message" to ""))
        // Give the un-REGISTER ~1.5 s to be sent/acked, then tear the account fully down.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            c.clearAccounts(); c.clearAllAuthInfo(); c.clearCallLogs()
        }, 1500)
    }

    /** What the UI uses on startup to decide login screen vs app. */
    fun savedIdentity(context: Context): Map<String, Any?> {
        ensureCore(context)
        val p = prefs(appCtx)
        val u = p.getString("user", null)
        val d = p.getString("domain", null)
        return mapOf("loggedIn" to (u != null && d != null), "user" to u, "domain" to d,
            "name" to p.getString("name", ""), "registration" to lastRegState)
    }

    /** Called from Application.onCreate so any process start brings up + registers the Core. */
    fun autoLoginIfSaved(context: Context) {
        ensureCore(context)
        val p = prefs(appCtx)
        val d = p.getString("domain", null) ?: return
        val u = p.getString("user", null) ?: return
        val pw = p.getString("pass", null) ?: return
        val proxy = p.getString("proxy", null) ?: return
        login(context, d, u, pw, proxy, p.getString("name", null), persist = false)
    }

    fun refreshRegistration() { core?.refreshRegisters() }

    fun hasCalls() = (core?.callsNb ?: 0) > 0

    /** Set by MainActivity: a call started or ended, so it can leave or join the lock screen. */
    var onCallsChanged: (() -> Unit)? = null

    // ---- calls ----

    // ---- emergency calls ----
    // 911 from a cell phone must NOT go out as VoIP: the 911 centre would get the
    // registered business address, not where the phone is. Hand it to the phone's own
    // dialer so it goes over the cellular network, which delivers the real location
    // (carrier E911 + Android Emergency Location Service). 9911 = "dial 9 first" habit.
    private val EMERGENCY = setOf("911", "112", "9911")

    fun isEmergency(target: String): Boolean =
        !target.trim().startsWith("sip:") && target.filter { it.isDigit() } in EMERGENCY

    /** Opens the system dialer pre-filled with 911. False if the device has no cellular
     *  radio (Wi-Fi tablet) — the caller then falls back to the VoIP 911 path. */
    fun openEmergencyDialer(): Boolean {
        if (!appCtx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return false
        return try {
            appCtx.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:911"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) { false }
    }

    /** @return "emergency_native" if handed to the phone's dialer, else "voip". */
    fun placeCall(target: String): String {
        if (isEmergency(target) && openEmergencyDialer()) return "emergency_native"
        placeVoipCall(target)
        return "voip"
    }

    /**
     * Outgoing calls go through Telecom like incoming ones, so Telecom owns the audio
     * route (car Bluetooth, speaker) for every call. Telecom answers with
     * onCreateOutgoingConnection -> [onTelecomOutgoingReady], which sends the INVITE.
     * If Telecom is unavailable, refuses, or doesn't answer in 3 s, call directly.
     */
    private fun placeVoipCall(target: String) {
        val domain = prefs(appCtx).getString("domain", null) ?: return
        val clean = target.trim()
        val uri = if (clean.startsWith("sip:")) clean else "sip:${clean.filter { it.isDigit() || it in "*#+" }}@$domain"
        val handle = phoneAccountHandle
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || handle == null) { invite(uri); return }
        pendingOutgoing = uri
        try {
            val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            tm.placeCall(Uri.fromParts("sip", uri.removePrefix("sip:"), null),
                Bundle().apply { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle) })
            main.postDelayed({ takePendingOutgoing()?.let { invite(it) } }, 3000)
        } catch (e: Exception) {
            android.util.Log.w("NLV-CALL", "Telecom placeCall failed, calling directly", e)
            takePendingOutgoing()?.let { invite(it) }
        }
    }

    @Synchronized private fun takePendingOutgoing(): String? = pendingOutgoing.also { pendingOutgoing = null }

    fun onTelecomOutgoingReady(@Suppress("UNUSED_PARAMETER") target: String) {
        main.post {
            val uri = takePendingOutgoing()
            if (uri != null) invite(uri)
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // The 3 s fallback already placed the call; adopt it, or drop the stray connection.
                val call = currentCall
                if (call == null) NovaLinkConnection.current?.finish(android.telecom.DisconnectCause.ERROR)
                else if (call.state == Call.State.StreamsRunning) NovaLinkConnection.current?.setActive()
            }
        }
    }

    fun onTelecomOutgoingFailed(@Suppress("UNUSED_PARAMETER") target: String) {
        main.post { takePendingOutgoing()?.let { invite(it) } }
    }

    private fun invite(uri: String) {
        val c = ensureCore(appCtx)
        val addr = c.interpretUrl(uri, false)
        val cp = c.createCallParams(null)
        if (addr == null || cp == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                NovaLinkConnection.current?.finish(android.telecom.DisconnectCause.ERROR)
            return
        }
        cp.isVideoEnabled = false
        currentCall = c.inviteAddressWithParams(addr, cp)
        if (currentCall == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            NovaLinkConnection.current?.finish(android.telecom.DisconnectCause.ERROR)
    }

    fun answer() {
        // Activate the Telecom call first so the OS grants mic/audio before
        // mediastreamer opens the microphone.
        audioPicker.answered(android.os.SystemClock.elapsedRealtime())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) NovaLinkConnection.current?.setActive()
        currentCall?.accept()
    }

    fun decline() {
        val call = currentCall ?: return
        // 486 Busy (not 603 Decline) so FusionPBX's call-forward-busy sends the caller to voicemail.
        if (call.state == Call.State.IncomingReceived || call.state == Call.State.IncomingEarlyMedia)
            call.decline(Reason.Busy) else call.terminate()
    }

    fun hangup() {   // connection.finish() follows on the End callback
        if (BuildConfig.DEBUG) android.util.Log.i("NLV-CALL", "hangup: currentCall=${currentCall?.state} calls=${core?.calls?.map { it.state }}")
        val r = currentCall?.terminate()
        if (BuildConfig.DEBUG) android.util.Log.i("NLV-CALL", "hangup: terminate returned $r")
    }

    fun setMuted(muted: Boolean) {
        core?.isMicEnabled = !muted
        currentCall?.let { emit(callEvent(it, it.state)) }
    }

    /**
     * Speaker on, or off = back to the car/headset if one is connected, else the earpiece.
     * With a Telecom call, Telecom makes the switch and [onTelecomRoute] applies it; changing
     * only Linphone's device left Telecom routing elsewhere and the call went silent.
     */
    /** Speaker on, or off = back to the car/headset if one is connected, else the earpiece. */
    fun setSpeaker(on: Boolean) {
        if (on) { setAudioRoute("speaker"); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val best = audioPicker.best(audioOptions())
            if (best != null) {
                audioPicker.userCleared(android.os.SystemClock.elapsedRealtime())
                if (NovaLinkConnection.current?.requestEndpointId(best.id) == true) return
            }
        }
        val routes = availableRoutes()
        setAudioRoute(when {
            "bluetooth" in routes -> "bluetooth"
            "wired" in routes -> "wired"
            else -> "earpiece"
        })
    }

    /**
     * Pick a specific audio device by id. On Android 14+ this targets an exact Telecom endpoint,
     * so "earbuds" means those earbuds, not whichever Bluetooth device happens to be first. If no
     * endpoint matches (older Android, or the id is a plain route category), fall back to
     * [setAudioRoute], which routes by category.
     */
    fun setAudioEndpoint(id: String) {
        if (currentCall == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val conn = NovaLinkConnection.current
            if (conn != null && conn.requestEndpointId(id)) { audioPicker.userPicked(id); return }   // Telecom confirms via onCallEndpointChanged
        }
        setAudioRoute(id)
    }

    /**
     * Pick a specific route (earpiece | speaker | bluetooth | wired). With a Telecom call, Telecom
     * makes the switch and [onTelecomRoute] applies it to the media — changing only Linphone's device
     * would leave Telecom routing elsewhere and the call goes silent. Without Telecom, steer Linphone.
     * The choice is remembered so picking it while the call is still ringing takes effect on connect.
     */
    fun setAudioRoute(name: String) {
        val call = currentCall ?: return
        val route = when (name) {
            "speaker" -> CallAudioState.ROUTE_SPEAKER
            "bluetooth" -> CallAudioState.ROUTE_BLUETOOTH
            "wired" -> CallAudioState.ROUTE_WIRED_HEADSET
            else -> CallAudioState.ROUTE_EARPIECE
        }
        val conn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) NovaLinkConnection.current else null
        if (conn != null && telecomRoute != null) { notePick(route); conn.requestRoute(route); return }
        // Telecom isn't driving yet (still dialing, or unavailable): steer Linphone now and
        // remember the choice so it's honoured the moment Telecom/media comes up.
        desiredRoute = route
        applyRoute(call, route)
        emit(callEvent(call, call.state))
    }

    /** Remember a route chosen by category, so the automatic choice doesn't undo it. */
    private fun notePick(route: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val type = when (route) {
            CallAudioState.ROUTE_SPEAKER -> CallEndpoint.TYPE_SPEAKER
            CallAudioState.ROUTE_BLUETOOTH -> CallEndpoint.TYPE_BLUETOOTH
            CallAudioState.ROUTE_WIRED_HEADSET -> CallEndpoint.TYPE_WIRED_HEADSET
            else -> CallEndpoint.TYPE_EARPIECE
        }
        NovaLinkConnection.current?.availableEndpoints()?.firstOrNull { it.endpointType == type }
            ?.let { audioPicker.userPicked(it.identifier.toString()) }
    }

    /** Telecom changed (or confirmed) the route. */
    fun onTelecomRoute(route: Int, supportedMask: Int) {
        main.post {
            telecomRoute = route
            telecomRouteMask = supportedMask
            core?.reloadSoundDevices()   // a route to BT means a BT device exists — make sure Linphone has it
            val want = desiredRoute       // a route the user picked before Telecom was ready
            if (want != null) {
                desiredRoute = null       // honour it once, then let Telecom own the route
                notePick(want)
                if (want != route && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    NovaLinkConnection.current?.requestRoute(want)
            }
            core?.calls?.forEach { applyRoute(it) }
            currentCall?.let { emit(callEvent(it, it.state)) }
        }
    }

    /**
     * Point the call's audio at [route] (default: Telecom's route; with no Telecom call,
     * Bluetooth if connected, else the earpiece). Only the output is set: Linphone then
     * picks the matching mic itself (car mic for the car, back mic for the speaker).
     */
    private fun applyRoute(call: Call, route: Int? = telecomRoute ?: desiredRoute,
                           preferName: String? = activeEndpointName()) {
        val devices = core?.audioDevices ?: return
        fun pick(cap: AudioDevice.Capabilities, vararg t: AudioDevice.Type) = t.firstNotNullOfOrNull { type ->
            devices.firstOrNull { it.type == type && it.hasCapability(cap) }
        }
        // Prefer the device whose name matches the chosen Telecom endpoint, so picking the car vs the
        // earbuds opens that exact device; otherwise fall back to the first device of the type.
        fun pickPref(cap: AudioDevice.Capabilities, vararg t: AudioDevice.Type): AudioDevice? {
            if (preferName != null) devices.firstOrNull {
                it.type in t && it.hasCapability(cap) && it.deviceName.equals(preferName, ignoreCase = true)
            }?.let { return it }
            return pick(cap, *t)
        }
        val P = AudioDevice.Capabilities.CapabilityPlay
        val R = AudioDevice.Capabilities.CapabilityRecord
        val out: AudioDevice?
        var inp: AudioDevice? = null       // only overridden for routes with their own mic (BT/wired)
        when (route) {
            CallAudioState.ROUTE_SPEAKER -> out = pick(P, AudioDevice.Type.Speaker)
            CallAudioState.ROUTE_BLUETOOTH -> {
                out = pickPref(P, AudioDevice.Type.Bluetooth, AudioDevice.Type.HearingAid)
                inp = pickPref(R, AudioDevice.Type.Bluetooth)             // use the car/earbud mic
            }
            CallAudioState.ROUTE_WIRED_HEADSET -> {
                out = pickPref(P, AudioDevice.Type.Headset, AudioDevice.Type.Headphones)
                inp = pickPref(R, AudioDevice.Type.Headset)
            }
            CallAudioState.ROUTE_EARPIECE -> out = pick(P, AudioDevice.Type.Earpiece)
            else -> out = pick(P, AudioDevice.Type.Bluetooth, AudioDevice.Type.Headset,
                AudioDevice.Type.Headphones, AudioDevice.Type.Earpiece)
        }
        if (out != null && call.outputAudioDevice?.id != out.id) call.outputAudioDevice = out
        if (inp != null && call.inputAudioDevice?.id != inp.id) call.inputAudioDevice = inp
    }

    fun setHold(hold: Boolean) {
        val call = currentCall ?: return
        if (hold) call.pause() else call.resume()
    }

    fun sendDtmf(digit: String) { digit.firstOrNull()?.let { currentCall?.sendDtmf(it) } }

    /** Blind transfer the current call to an extension or number. */
    fun transfer(target: String) {
        val c = core ?: return
        val call = currentCall ?: return
        val domain = prefs(appCtx).getString("domain", null) ?: return
        val addr = c.interpretUrl("sip:${target.filter { it.isDigit() || it in "*#+" }}@$domain", false) ?: return
        call.transferTo(addr)
    }

    fun callLogs(): List<Map<String, Any?>> {
        val c = core ?: return emptyList()
        return c.callLogs.take(200).map { l ->
            mapOf(
                "remote" to userPart(l.remoteAddress.asStringUriOnly()),
                "name" to (l.remoteAddress.displayName ?: ""),
                "incoming" to (l.dir == Call.Dir.Incoming),
                "status" to l.status.name,      // Success | Missed | Declined | Aborted | ...
                "start" to l.startDate,         // epoch seconds
                "duration" to l.duration,
            )
        }
    }

    fun clearCallLogs() { core?.clearCallLogs() }

    // ---- incoming-call notification (rings/wakes a killed or locked phone) ----

    private fun nm() = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun createIncomingChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CH_INCOMING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH)
            ch.description = "NovaLink Voice incoming calls"
            ch.enableVibration(true)
            ch.setBypassDnd(true)
            // Ring with the system ringtone — the NotificationManager plays this even
            // when the app was woken from the background (immune to the audio-playback
            // restriction that silenced the SDK's own ringer).
            val ring = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ch.setSound(ring, attrs)
            nm().createNotificationChannel(ch)
        }
    }

    /** Posts the ringing full-screen notification. Public: Telecom calls this via the connection. */
    fun showIncomingCallUi() {
        val caller = incomingName.ifEmpty { incomingCaller }.ifEmpty { "NovaLink Voice" }
        val fullScreen = Intent(appCtx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("incoming_call", true)
        }
        val pi = PendingIntent.getActivity(
            appCtx, 0, fullScreen,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(appCtx, CH_INCOMING) else
            @Suppress("DEPRECATION") Notification.Builder(appCtx)
        val n = builder
            .setContentTitle("Incoming call")
            .setContentText(caller)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setColor(0xFF7200BC.toInt())
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setAutoCancel(true)
            .setFullScreenIntent(pi, true)   // pops the call screen over the lock screen
            .setContentIntent(pi)
            .build()
        nm().notify(NOTIF_INCOMING, n)
    }

    private fun cancelIncomingNotification() { nm().cancel(NOTIF_INCOMING) }
}
