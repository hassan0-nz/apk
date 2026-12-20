package com.example.lasertag.net

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Phone-to-phone Bluetooth / Wi-Fi Direct multiplayer over Google Nearby Connections (P2P_CLUSTER).
 * No server or internet required. Automatically links nearby players and exchanges:
 *  - Player profiles (callsign, neon color, 48-byte clothing color signature, <=7.6 KB photo avatar)
 *  - Real-time poses (indoor PDR or outdoor GPS)
 *  - Synchronized match start / rematch / leave control
 *  - Verified hit claims & confirmations with explicit rejection reasons (never silent failure)
 *
 * Wire format (big-endian):
 *   POSE    [1][frame b][a d][b d][heading f][accuracy f][health b]
 *   CLAIM   [2][claimId i][estDistM f][damage b][hitKind b][sigScore f]
 *   CONFIRM [3][claimId i][damage b][killed b][reason b]
 *   PROFILE [4][colorIdx b][nameLen b][name utf8][sigLen b][sig bytes][photoLen s][photo bytes]
 *   CTRL    [5][action b][countdownMs i]
 */
class MatchNetwork(context: Context, private val listener: Listener) {

    interface Listener {
        fun onStatus(msg: String)
        fun onPeerJoined(id: String, name: String)
        fun onPeerLeft(id: String)
        fun onProfile(id: String, name: String, colorIndex: Int, signature: ByteArray?, photoBytes: ByteArray?)
        fun onMatchControl(id: String, action: Int, countdownMs: Int)
        fun onPose(id: String, frame: Int, a: Double, b: Double, heading: Float, accuracyM: Float, health: Int)
        fun onClaim(id: String, claimId: Int, estDistM: Float, damage: Int, hitKind: Int, sigScore: Float)
        fun onConfirm(id: String, claimId: Int, damage: Int, killed: Boolean, reason: Int)
    }

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val localEndpointName = "LW-" + Integer.toHexString((Math.random() * 0xFFFFFF).toInt()).uppercase().padStart(6, '0')
    private val names = HashMap<String, String>()
    private val connected = ArrayList<String>()
    private val pendingConnections = HashSet<String>()
    private var running = false

    val isRunning: Boolean get() = running
    val peerCount: Int get() = connected.size

    fun start() {
        if (running) return
        running = true
        try {
            client.startAdvertising(
                localEndpointName, SERVICE_ID, lifecycle,
                AdvertisingOptions.Builder().setStrategy(STRATEGY).build()
            ).addOnFailureListener { listener.onStatus("Bluetooth advertising failed: ${it.message}") }
            client.startDiscovery(
                SERVICE_ID, discovery,
                DiscoveryOptions.Builder().setStrategy(STRATEGY).build()
            ).addOnFailureListener { listener.onStatus("Bluetooth discovery failed: ${it.message}") }
            listener.onStatus("Scanning nearby via Bluetooth...")
        } catch (e: SecurityException) {
            running = false
            listener.onStatus("Bluetooth/Nearby permission denied: ${e.message}")
        }
    }

    fun stop() {
        if (!running) return
        running = false
        try {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        } catch (_: Exception) { }
        connected.clear()
        pendingConnections.clear()
        names.clear()
    }

    fun sendProfile(
        toId: String?,
        name: String,
        colorIndex: Int,
        signature: ByteArray?,
        photoBytes: ByteArray?
    ) {
        val nameBytes = name.trim().take(12).toByteArray(StandardCharsets.UTF_8)
        val sig = signature?.takeIf { it.size <= 64 } ?: ByteArray(0)
        val photo = photoBytes?.takeIf { it.size <= 8192 } ?: ByteArray(0)
        val total = 1 + 1 + 1 + nameBytes.size + 1 + sig.size + 2 + photo.size
        val b = ByteBuffer.allocate(total)
        b.put(T_PROFILE)
        b.put(colorIndex.toByte())
        b.put(nameBytes.size.toByte())
        b.put(nameBytes)
        b.put(sig.size.toByte())
        if (sig.isNotEmpty()) b.put(sig)
        b.putShort(photo.size.toShort())
        if (photo.isNotEmpty()) b.put(photo)
        val arr = b.array()
        if (toId != null) {
            client.sendPayload(toId, Payload.fromBytes(arr))
        } else {
            broadcast(arr)
        }
    }

    fun sendMatchControl(action: Int, countdownMs: Int = 3000) {
        val b = ByteBuffer.allocate(6)
        b.put(T_CTRL).put(action.toByte()).putInt(countdownMs)
        broadcast(b.array())
    }

    /** frame 0 = lat/lon (outdoor); frame 1 = room-frame east/north metres (indoor). */
    fun sendPose(frame: Int, a: Double, b2: Double, heading: Float, accuracyM: Float, health: Int) {
        val b = ByteBuffer.allocate(27)
        b.put(T_POSE)
            .put(frame.toByte())
            .putDouble(a)
            .putDouble(b2)
            .putFloat(heading)
            .putFloat(accuracyM)
            .put(health.coerceIn(0, 100).toByte())
        broadcast(b.array())
    }

    fun sendClaim(toId: String, claimId: Int, estDistM: Float, damage: Int, hitKind: Int, sigScore: Float) {
        val b = ByteBuffer.allocate(15)
        b.put(T_CLAIM)
            .putInt(claimId)
            .putFloat(estDistM)
            .put(damage.toByte())
            .put(hitKind.toByte())
            .putFloat(sigScore)
        client.sendPayload(toId, Payload.fromBytes(b.array()))
    }

    fun sendConfirm(toId: String, claimId: Int, damage: Int, killed: Boolean, reason: Int) {
        val b = ByteBuffer.allocate(8)
        b.put(T_CONFIRM)
            .putInt(claimId)
            .put(damage.toByte())
            .put(if (killed) 1 else 0)
            .put(reason.toByte())
        client.sendPayload(toId, Payload.fromBytes(b.array()))
    }

    private fun broadcast(bytes: ByteArray) {
        if (connected.isEmpty()) return
        client.sendPayload(ArrayList(connected), Payload.fromBytes(bytes))
    }

    // ---- discovery: both sides advertise & discover; lexicographically smaller endpoint initiates ----
    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (connected.contains(id) || pendingConnections.contains(id)) return
            if (localEndpointName < info.endpointName) {
                pendingConnections.add(id)
                client.requestConnection(localEndpointName, id, lifecycle)
                    .addOnFailureListener {
                        pendingConnections.remove(id)
                        listener.onStatus("Link failed: ${it.message}")
                    }
            }
        }
        override fun onEndpointLost(id: String) {
            pendingConnections.remove(id)
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            names[id] = info.endpointName
            pendingConnections.add(id)
            client.acceptConnection(id, payloads)
        }
        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            pendingConnections.remove(id)
            if (result.status.isSuccess) {
                if (!connected.contains(id)) connected.add(id)
                listener.onPeerJoined(id, names[id] ?: id)
            } else {
                listener.onStatus("Connection to ${names[id] ?: id} failed")
                names.remove(id)
            }
        }
        override fun onDisconnected(id: String) {
            pendingConnections.remove(id)
            connected.remove(id)
            names.remove(id)
            listener.onPeerLeft(id)
        }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            if (bytes.isEmpty()) return
            val b = ByteBuffer.wrap(bytes)
            try {
                when (b.get()) {
                    T_POSE -> {
                        val frame = b.get().toInt()
                        val a = b.double
                        val b2 = b.double
                        val heading = b.float
                        val acc = b.float
                        val hp = b.get().toInt().coerceIn(0, 100)
                        if ((frame == 0 || frame == 1) && a.isFinite() && b2.isFinite() && heading.isFinite() && acc.isFinite()) {
                            listener.onPose(id, frame, a, b2, heading, acc, hp)
                        }
                    }
                    T_CLAIM -> {
                        val claimId = b.int
                        val estDist = b.float
                        val dmg = b.get().toInt()
                        val kind = if (b.remaining() >= 1) b.get().toInt() else 0
                        val sigScore = if (b.remaining() >= 4) b.float else 0f
                        if (!estDist.isInfinite() && (estDist.isNaN() || estDist >= 0f)) {
                            listener.onClaim(id, claimId, estDist, dmg, kind, if (sigScore.isFinite()) sigScore else 0f)
                        }
                    }
                    T_CONFIRM -> {
                        val claimId = b.int
                        val dmg = b.get().toInt()
                        val killed = b.get().toInt() != 0
                        val reason = if (b.remaining() >= 1) b.get().toInt() else 0
                        listener.onConfirm(id, claimId, dmg, killed, reason)
                    }
                    T_PROFILE -> {
                        val colorIdx = b.get().toInt() and 0xFF
                        val nameLen = b.get().toInt() and 0xFF
                        if (nameLen > 32 || b.remaining() < nameLen + 1) return
                        val nameBuf = ByteArray(nameLen)
                        b.get(nameBuf)
                        val name = String(nameBuf, StandardCharsets.UTF_8).trim().ifEmpty { "Player" }
                        val sigLen = b.get().toInt() and 0xFF
                        if (sigLen > 64 || b.remaining() < sigLen + 2) return
                        val sig = if (sigLen > 0) ByteArray(sigLen).also { b.get(it) } else null
                        val photoLen = b.short.toInt() and 0xFFFF
                        if (photoLen > 12000 || b.remaining() < photoLen) return
                        val photo = if (photoLen > 0) ByteArray(photoLen).also { b.get(it) } else null
                        listener.onProfile(id, name, colorIdx, sig, photo)
                    }
                    T_CTRL -> {
                        val action = b.get().toInt()
                        val cdMs = b.int.coerceIn(0, 10_000)
                        listener.onMatchControl(id, action, cdMs)
                    }
                }
            } catch (_: java.nio.BufferUnderflowException) { /* malformed packet: ignore */ }
        }
        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) = Unit
    }

    companion object {
        private const val SERVICE_ID = "com.example.lightwar.match"
        private val STRATEGY: Strategy = Strategy.P2P_CLUSTER

        const val T_POSE: Byte = 1
        const val T_CLAIM: Byte = 2
        const val T_CONFIRM: Byte = 3
        const val T_PROFILE: Byte = 4
        const val T_CTRL: Byte = 5

        const val CTRL_START = 1
        const val CTRL_REMATCH = 2
        const val CTRL_ABORT = 3

        const val REASON_OK = 0
        const val REASON_NOT_IN_MATCH = 1
        const val REASON_DEAD = 2
        const val REASON_RATE_LIMIT = 3
        const val REASON_OFF_ANGLE = 4
    }
}
