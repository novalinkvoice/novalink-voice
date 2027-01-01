package com.novalinkfiber.novalink_voice

import android.os.Build
import android.os.OutcomeReceiver
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.annotation.RequiresApi

/**
 * Self-managed Telecom ConnectionService. Every call, incoming and outgoing, is handed
 * to Telecom. That grants mic + audio focus when a push woke a killed app, and it makes
 * Telecom the single owner of the audio route (earpiece / speaker / car Bluetooth):
 * the app asks Telecom to change route and then follows whatever Telecom reports.
 * Telecom does NOT post UI or ring for self-managed calls — the app does that
 * (see Phone.showIncomingCallUi).
 */
@RequiresApi(Build.VERSION_CODES.O)
class NovaLinkConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        val caller = request?.extras?.getString(KEY_CALLER) ?: "NovaLink Voice"
        val conn = NovaLinkConnection().apply {
            setCallerDisplayName(caller, TelecomManager.PRESENTATION_ALLOWED)
            setRinging()
        }
        Phone.audioPicker.newCall()
        NovaLinkConnection.current = conn
        return conn
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        val target = request?.address?.schemeSpecificPart ?: ""
        val conn = NovaLinkConnection().apply {
            setAddress(request?.address, TelecomManager.PRESENTATION_ALLOWED)
            setDialing()
        }
        Phone.audioPicker.newCall()
        NovaLinkConnection.current = conn
        Phone.onTelecomOutgoingReady(target)
        return conn
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ) {
        // Telecom refused (e.g. a cellular call is up): place the call without it.
        Phone.onTelecomOutgoingFailed(request?.address?.schemeSpecificPart ?: "")
    }

    companion object { const val KEY_CALLER = "caller" }
}

@RequiresApi(Build.VERSION_CODES.O)
class NovaLinkConnection : Connection() {
    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        audioModeIsVoip = true
    }

    /** Endpoints Telecom offers right now, and the active one (Android 14+). */
    @Volatile private var endpoints: List<CallEndpoint> = emptyList()
    @Volatile private var currentEndpoint: CallEndpoint? = null

    /** Telecom tells us we may show our incoming-call UI now. */
    override fun onShowIncomingCallUi() { Phone.showIncomingCallUi() }

    /** Answered from outside the app: a watch, car or headset button. */
    override fun onAnswer() { Phone.keepCurrentAudio(); Phone.answer() }   // setActive() follows on StreamsRunning
    override fun onReject() { Phone.decline(); finish(DisconnectCause.REJECTED) }
    override fun onDisconnect() { Phone.hangup(); finish(DisconnectCause.LOCAL) }
    override fun onAbort() { Phone.hangup(); finish(DisconnectCause.CANCELED) }

    // ---- audio route: Telecom decides, the app follows ----

    @Deprecated("Still delivered on every Android version; CallEndpoint is 14+ only")
    override fun onCallAudioStateChanged(state: CallAudioState) {
        Phone.onTelecomRoute(state.route, state.supportedRouteMask)
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) {
        endpoints = availableEndpoints
        Phone.onEndpointsChanged()
    }

    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        currentEndpoint = callEndpoint
        Phone.onEndpointsChanged()
    }

    /** The audio devices Telecom offers for this call, and the active one (Android 14+). */
    fun availableEndpoints(): List<CallEndpoint> = endpoints
    fun activeEndpoint(): CallEndpoint? = currentEndpoint

    /** Route to one specific endpoint by its id. Returns false if no endpoint has that id. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun requestEndpointId(id: String): Boolean {
        val ep = endpoints.firstOrNull { it.identifier.toString() == id } ?: return false
        requestCallEndpointChange(ep, Phone.mainExecutor(),
            object : OutcomeReceiver<Void, CallEndpointException> {
                override fun onResult(result: Void?) {}
                override fun onError(error: CallEndpointException) {
                    android.util.Log.w("NLV-CALL", "endpoint change refused: ${error.code}")
                }
            })
        return true
    }

    /** Ask Telecom for a route (a CallAudioState.ROUTE_* value). onCallAudioStateChanged confirms it. */
    fun requestRoute(route: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = when (route) {
                CallAudioState.ROUTE_SPEAKER -> CallEndpoint.TYPE_SPEAKER
                CallAudioState.ROUTE_BLUETOOTH -> CallEndpoint.TYPE_BLUETOOTH
                CallAudioState.ROUTE_WIRED_HEADSET -> CallEndpoint.TYPE_WIRED_HEADSET
                else -> CallEndpoint.TYPE_EARPIECE
            }
            val ep = endpoints.firstOrNull { it.endpointType == type }
            if (ep != null) {
                requestCallEndpointChange(ep, Phone.mainExecutor(),
                    object : OutcomeReceiver<Void, CallEndpointException> {
                        override fun onResult(result: Void?) {}
                        override fun onError(error: CallEndpointException) {
                            android.util.Log.w("NLV-CALL", "route change refused: ${error.code}")
                        }
                    })
                return
            }
        }
        @Suppress("DEPRECATION") setAudioRoute(route)
    }

    fun finish(cause: Int) {
        setDisconnected(DisconnectCause(cause))
        destroy()
        if (current === this) current = null
    }

    companion object {
        @Volatile var current: NovaLinkConnection? = null
    }
}
