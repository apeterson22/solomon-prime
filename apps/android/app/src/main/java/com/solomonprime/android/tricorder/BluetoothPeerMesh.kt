package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
data class PeerMeshTelemetryPacket(
  val nodeLabel: String,
  val model: String,
  val timestampMs: Long,
  val azimuthDeg: Float? = null,
  val pitchDeg: Float? = null,
  val rollDeg: Float? = null,
  val cameraFacing: String = "REAR",
  val opticalWavelengthNm: Float? = null,
  val opticalLuma: Float? = null,
  val acousticDbSpl: Float? = null,
  val acousticPeakHz: Float? = null,
  val acousticWavelengthM: Float? = null,
  val rttDistanceMeters: Double? = null,
  val rttStdDevMeters: Double? = null,
  val relativeAltitudeMeters: Float? = null,
  val emfUt: Float = 0f,
  val batteryPct: Int = 0,
)

data class BluetoothMeshPeerInfo(
  val address: String,
  val name: String,
  val connected: Boolean,
  val lastPacket: PeerMeshTelemetryPacket? = null,
)

data class BluetoothPeerMeshState(
  val serverActive: Boolean = false,
  val statusText: String = "IDLE (TAP ENABLE BT MESH TO LINK PHONES)",
  val pairedCandidates: List<BluetoothMeshPeerInfo> = emptyList(),
  val connectedPeers: List<BluetoothMeshPeerInfo> = emptyList(),
)

/**
 * API 24–36 Bluetooth RFCOMM Peer-to-Peer Mesh linking SolomonPrime phones
 * (e.g., Flip 5 <-> ASUS <-> Galaxy S6) to exchange live camera/bearing/acoustic/RTT telemetry
 * for multi-phone triangulation without requiring cloud servers.
 */
class BluetoothPeerMesh(private val appContext: Context) {
  companion object {
    val MESH_SERVICE_UUID: UUID = UUID.fromString("7a4b91e0-4c2e-4f10-9a7d-5c3e1b2f8d01")
    const val MESH_SERVICE_NAME = "SolomonPrimeTricorderMesh"
    private val wireJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encodePacket(packet: PeerMeshTelemetryPacket): String = wireJson.encodeToString(packet)

    fun decodePacket(line: String): PeerMeshTelemetryPacket? =
      runCatching { wireJson.decodeFromString<PeerMeshTelemetryPacket>(line.trim()) }.getOrNull()
  }

  private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
  private val _state = MutableStateFlow(BluetoothPeerMeshState())
  val state: StateFlow<BluetoothPeerMeshState> = _state.asStateFlow()

  private val running = AtomicBoolean(false)
  private var serverSocket: BluetoothServerSocket? = null
  private var acceptThread: Thread? = null
  private val activeSockets = ConcurrentHashMap<String, BluetoothSocket>()
  private val activeWriters = ConcurrentHashMap<String, BufferedWriter>()
  private val peerPackets = ConcurrentHashMap<String, PeerMeshTelemetryPacket>()
  private val peerNames = ConcurrentHashMap<String, String>()

  fun hasConnectPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  private fun adapterOrNull(): BluetoothAdapter? = btManager?.adapter

  @SuppressLint("MissingPermission")
  fun refreshPairedCandidates() {
    if (!hasConnectPermission()) {
      _state.value = _state.value.copy(statusText = "BLUETOOTH_CONNECT PERMISSION REQUIRED")
      return
    }
    val adapter = adapterOrNull()
    if (adapter == null || !adapter.isEnabled) {
      _state.value = _state.value.copy(statusText = "BLUETOOTH ADAPTER DISABLED", pairedCandidates = emptyList())
      return
    }
    val bonded =
      runCatching {
        adapter.bondedDevices.orEmpty().map { dev ->
          val addr = dev.address.orEmpty()
          val name = dev.name?.takeIf { it.isNotBlank() } ?: "BT-${addr.takeLast(5)}"
          peerNames.putIfAbsent(addr, name)
          BluetoothMeshPeerInfo(
            address = addr,
            name = name,
            connected = activeSockets.containsKey(addr),
            lastPacket = peerPackets[addr],
          )
        }.sortedByDescending { it.connected }
      }.getOrDefault(emptyList())
    _state.value = _state.value.copy(
      pairedCandidates = bonded,
      statusText = if (bonded.isEmpty()) "NO PAIRED BT PEERS (PAIR PHONES IN ANDROID BT SETTINGS)" else "FOUND ${bonded.size} PAIRED BT PEER(S)",
    )
    publishConnected()
  }

  @SuppressLint("MissingPermission")
  fun startMeshServer(): Boolean {
    if (!hasConnectPermission()) {
      _state.value = _state.value.copy(serverActive = false, statusText = "BLUETOOTH_CONNECT PERMISSION REQUIRED")
      return false
    }
    val adapter = adapterOrNull()
    if (adapter == null || !adapter.isEnabled) {
      _state.value = _state.value.copy(serverActive = false, statusText = "ENABLE BLUETOOTH TO START PHONE MESH")
      return false
    }
    if (!running.compareAndSet(false, true)) return true
    refreshPairedCandidates()
    acceptThread = Thread({
      var srv: BluetoothServerSocket? = null
      try {
        srv = adapter.listenUsingInsecureRfcommWithServiceRecord(MESH_SERVICE_NAME, MESH_SERVICE_UUID)
        serverSocket = srv
        _state.value = _state.value.copy(serverActive = true, statusText = "MESH SERVER LISTENING (READY FOR PEER PHONES)")
        while (running.get()) {
          val sock = srv.accept() ?: break
          attachSocket(sock)
        }
      } catch (t: Throwable) {
        if (running.get()) {
          _state.value = _state.value.copy(serverActive = false, statusText = "MESH LISTENER STOPPED: ${t.javaClass.simpleName}")
        }
      } finally {
        runCatching { srv?.close() }
        serverSocket = null
        running.set(false)
        _state.value = _state.value.copy(serverActive = false)
      }
    }, "sp-bt-mesh-accept").apply {
      isDaemon = true
      start()
    }
    return true
  }

  @SuppressLint("MissingPermission")
  fun connectToPeer(address: String, displayName: String? = null) {
    if (!hasConnectPermission()) {
      _state.value = _state.value.copy(statusText = "BLUETOOTH_CONNECT PERMISSION REQUIRED")
      return
    }
    val adapter = adapterOrNull() ?: return
    if (activeSockets.containsKey(address)) {
      _state.value = _state.value.copy(statusText = "ALREADY CONNECTED TO ${displayName ?: address.takeLast(5)}")
      return
    }
    _state.value = _state.value.copy(statusText = "CONNECTING TO ${displayName ?: address.takeLast(5)}...")
    Thread({
      try {
        val device: BluetoothDevice = adapter.getRemoteDevice(address)
        val socket = device.createInsecureRfcommSocketToServiceRecord(MESH_SERVICE_UUID)
        runCatching { adapter.cancelDiscovery() }
        socket.connect()
        if (!displayName.isNullOrBlank()) peerNames[address] = displayName
        attachSocket(socket)
      } catch (t: Throwable) {
        _state.value = _state.value.copy(
          statusText = "CONNECT FAILED (${displayName ?: address.takeLast(5)}): ${t.message?.take(48) ?: t.javaClass.simpleName}",
        )
      }
    }, "sp-bt-mesh-connect").apply {
      isDaemon = true
      start()
    }
  }

  @SuppressLint("MissingPermission")
  private fun attachSocket(socket: BluetoothSocket) {
    val addr = runCatching { socket.remoteDevice?.address }.getOrNull().orEmpty().ifBlank { "peer-${System.nanoTime()}" }
    val name = peerNames[addr] ?: runCatching { socket.remoteDevice?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Peer-${addr.takeLast(5)}"
    peerNames[addr] = name
    activeSockets[addr] = socket
    val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
    activeWriters[addr] = writer
    _state.value = _state.value.copy(statusText = "MESH LINKED: ${activeSockets.size} PEER PHONE(S)")
    publishConnected()

    Thread({
      try {
        val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
        while (true) {
          val line = reader.readLine() ?: break
          val pkt = decodePacket(line) ?: continue
          peerPackets[addr] = pkt
          if (pkt.nodeLabel.isNotBlank()) peerNames[addr] = pkt.nodeLabel
          publishConnected()
        }
      } catch (_: Throwable) {
      } finally {
        activeSockets.remove(addr)
        activeWriters.remove(addr)
        runCatching { socket.close() }
        publishConnected()
      }
    }, "sp-bt-mesh-rx-${addr.takeLast(4)}").apply {
      isDaemon = true
      start()
    }
  }

  fun broadcastPacket(packet: PeerMeshTelemetryPacket) {
    if (activeWriters.isEmpty()) return
    val line = encodePacket(packet)
    Thread({
      for ((addr, writer) in activeWriters.entries.toList()) {
        try {
          synchronized(writer) {
            writer.write(line)
            writer.newLine()
            writer.flush()
          }
        } catch (_: Throwable) {
          activeWriters.remove(addr)
          runCatching { activeSockets.remove(addr)?.close() }
          publishConnected()
        }
      }
    }, "sp-bt-mesh-tx").apply {
      isDaemon = true
      start()
    }
  }

  fun stopAll() {
    running.set(false)
    runCatching { serverSocket?.close() }
    serverSocket = null
    acceptThread?.interrupt()
    acceptThread = null
    for ((_, sock) in activeSockets.entries.toList()) {
      runCatching { sock.close() }
    }
    activeSockets.clear()
    activeWriters.clear()
    publishConnected()
    _state.value = _state.value.copy(serverActive = false, statusText = "BT MESH STOPPED")
  }

  private fun publishConnected() {
    val peers =
      activeSockets.keys.map { addr ->
        BluetoothMeshPeerInfo(
          address = addr,
          name = peerNames[addr] ?: "Peer-${addr.takeLast(5)}",
          connected = true,
          lastPacket = peerPackets[addr],
        )
      }
    val updatedPaired =
      _state.value.pairedCandidates.map { cand ->
        cand.copy(
          connected = activeSockets.containsKey(cand.address),
          lastPacket = peerPackets[cand.address],
        )
      }
    _state.value = _state.value.copy(connectedPeers = peers, pairedCandidates = updatedPaired)
  }
}
