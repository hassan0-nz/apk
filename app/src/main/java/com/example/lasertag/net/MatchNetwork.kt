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

/**
 * Phone-to-phone multiplayer over Google Nearby Connections (P2P_CLUSTER: many-to-many).
 * Nearby picks the best transport itself: BLE for discovery, then Wi-Fi LAN / Wi-Fi Direct / hotspot /
 * Bluetooth for data. No server, no internet needed. Needs Google Play services on every phone.
 * All callbacks arrive on the main thread.
 *
 * Wire format (big-endian, tiny):
 *   POSE    [1][frame b][a d][b d][heading f][accuracy f][health b]
 *   CLAIM   [2][claimId i][estDistM f (NaN = unknown)][damage b]
 *   CONFIRM [3][claimId i][damage b (0 = rejected)][killed b]
 */
class MatchNetwork(context: Context, private val listener: Listener) {

    interface Listener {
        fun onStatus(msg: String)
        fun onPeerJoined(id: String, name: String)
        fun onPeerLeft(id: String)
        fun onPose(id: String, frame: Int, a: Double, b: Double, heading: Float, accuracyM: Float, health: Int)
        fun onClaim(id: String, claimId: Int, estDistM: Float, damage: Int)
        fun onConfirm(id: String, claimId: Int, damage: Int, killed: Boolean)
    }

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context)
    private val localName = "P" + Integer.toHexString((Math.random() * 0xFFFFFF).toInt()).padStart(6, '0')
    private val names = HashMap<String, String>()
    private val connected = ArrayList<String>()
    private val pendingConnections = HashSet<String>()
    private var running = false

    val peerCount: Int get() = connected.size

    fun start() {
        if (running) return
        running = true
        try {
            client.startAdvertising(
                localName, SERVICE_ID, lifecycle,
                AdvertisingOptions.Builder().setStrategy(STRATEGY).build()
            ).addOnFailureListener { listener.onStatus("Advertising failed: ${it.message}") }
            client.startDiscovery(
                SERVICE_ID, discovery,
                DiscoveryOptions.Builder().setStrategy(STRATEGY).build()
            ).addOnFailureListener { listener.onStatus("Discovery failed: ${it.message}") }
            listener.onStatus("Looking for players nearby...")
        } catch (e: SecurityException) {
            running = false
            listener.onStatus("Nearby/Bluetooth permission denied: ${e.message}")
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

    /** frame 0 = (a,b) are lat/lon degrees (outdoor); frame 1 = (a,b) are room-frame east/north metres (indoor). */
    fun sendPose(frame: Int, a: Double, b2: Double, heading: Float, accuracyM: Float, health: Int) {
        val b = ByteBuffer.allocate(27)
        b.put(T_POSE).put(frame.toByte()).putDouble(a).putDouble(b2).putFloat(heading).putFloat(accuracyM).put(health.coerceIn(0, 100).toByte())
        broadcast(b.array())
    }

    fun sendClaim(toId: String, claimId: Int, estDistM: Float, damage: Int) {
        val b = ByteBuffer.allocate(10)
        b.put(T_CLAIM).putInt(claimId).putFloat(estDistM).put(damage.toByte())
        client.sendPayload(toId, Payload.fromBytes(b.array()))
    }

    fun sendConfirm(toId: String, claimId: Int, damage: Int, killed: Boolean) {
        val b = ByteBuffer.allocate(7)
        b.put(T_CONFIRM).putInt(claimId).put(damage.toByte()).put(if (killed) 1 else 0)
        client.sendPayload(toId, Payload.fromBytes(b.array()))
    }

    private fun broadcast(bytes: ByteArray) {
        if (connected.isEmpty()) return
        client.sendPayload(ArrayList(connected), Payload.fromBytes(bytes))
    }

    // ---- discovery: both sides advertise AND discover; the lexicographically smaller name initiates ----
    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (connected.contains(id) || pendingConnections.contains(id)) return
            if (localName < info.endpointName) {
                pendingConnections.add(id)
                client.requestConnection(localName, id, lifecycle)
                    .addOnFailureListener {
                        pendingConnections.remove(id)
                        listener.onStatus("Connect failed: ${it.message}")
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
            client.acceptConnection(id, payloads)          // open lobby: auto-accept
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
                        if (!estDist.isInfinite() && (estDist.isNaN() || estDist >= 0f)) {
                            listener.onClaim(id, claimId, estDist, dmg)
                        }
                    }
                    T_CONFIRM -> listener.onConfirm(id, b.int, b.get().toInt(), b.get().toInt() != 0)
                }
            } catch (_: java.nio.BufferUnderflowException) { /* malformed packet: ignore */ }
        }
        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) = Unit
    }

    private companion object {
        const val SERVICE_ID = "com.example.lasertag.match"
        val STRATEGY: Strategy = Strategy.P2P_CLUSTER
        const val T_POSE: Byte = 1
        const val T_CLAIM: Byte = 2
        const val T_CONFIRM: Byte = 3
    }
}
