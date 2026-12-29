package com.solomonprime.android.tricorder

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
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
  val latitude: Double? = null,
  val longitude: Double? = null,
  val gpsAccuracyMeters: Float? = null,
  val emfUt: Float = 0f,
  val batteryPct: Int = 0,
)

@Serializable
data class LanMeshEnvelope(
  val magic: String = BluetoothPeerMesh.LAN_MESH_MAGIC,
  val nodeId: String,
  val packet: PeerMeshTelemetryPacket,
)

data class BluetoothMeshPeerInfo(
  val address: String,
  val name: String,
  val connected: Boolean,
  val lastPacket: PeerMeshTelemetryPacket? = null,
  val transport: String = "BT_RFCOMM",
  val bonded: Boolean = true,
)

data class BluetoothPeerMeshState(
  val serverActive: Boolean = false,
  val lanMeshActive: Boolean = false,
  val btDiscovering: Boolean = false,
  val statusText: String = "IDLE (TAP START MESH TO AUTO-LINK PHONES)",
  val pairedCandidates: List<BluetoothMeshPeerInfo> = emptyList(),
  val nearbyUnpairedDevices: List<BluetoothMeshPeerInfo> = emptyList(),
  val connectedPeers: List<BluetoothMeshPeerInfo> = emptyList(),
)

/**
 * Dual-transport Zero-Touch Peer Mesh linking SolomonPrime phones (Flip 5 <-> ASUS <-> Galaxy S6):
 * 1. Automatic Wi-Fi LAN UDP Discovery & Telemetry Mesh (port 47821, subnet broadcast + 255.255.255.255)
 *    — works across rooms without OS Bluetooth pairing!
 * 2. Classic Bluetooth RFCOMM Peer-to-Peer Mesh + Live Unpaired Nearby BT Discovery + Pair & Connect
 *    — works off-LAN or alongside Wi-Fi LAN mesh.
 */
class BluetoothPeerMesh(private val appContext: Context) {
  companion object {
    val MESH_SERVICE_UUID: UUID = UUID.fromString("7a4b91e0-4c2e-4f10-9a7d-5c3e1b2f8d01")
    const val MESH_SERVICE_NAME = "SolomonPrimeTricorderMesh"
    const val LAN_MESH_PORT = 47821
    const val LAN_MESH_MAGIC = "SOLOMON_MESH_V1"
    const val LAN_PEER_TTL_MS = 20_000L
    private val wireJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encodePacket(packet: PeerMeshTelemetryPacket): String = wireJson.encodeToString(packet)

    fun decodePacket(line: String): PeerMeshTelemetryPacket? =
      runCatching { wireJson.decodeFromString<PeerMeshTelemetryPacket>(line.trim()) }.getOrNull()

    fun encodeLanEnvelope(nodeId: String, packet: PeerMeshTelemetryPacket): String =
      wireJson.encodeToString(LanMeshEnvelope(magic = LAN_MESH_MAGIC, nodeId = nodeId, packet = packet))

    fun decodeLanEnvelope(raw: String): LanMeshEnvelope? =
      runCatching {
        val env = wireJson.decodeFromString<LanMeshEnvelope>(raw.trim())
        env.takeIf { it.magic == LAN_MESH_MAGIC && it.nodeId.isNotBlank() }
      }.getOrNull()

    fun isLikelyPhonePeer(name: String): Boolean {
      val low = name.lowercase()
      return listOf("solomon", "galaxy", "flip", "asus", "z01r", "pixel", "s6", "phone", "sm-").any { low.contains(it) }
    }
  }

  private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
  private val _state = MutableStateFlow(BluetoothPeerMeshState())
  val state: StateFlow<BluetoothPeerMeshState> = _state.asStateFlow()

  private val localNodeId: String = "${Build.MODEL}-${UUID.randomUUID().toString().take(8)}"
  private val running = AtomicBoolean(false)
  private val lanRunning = AtomicBoolean(false)
  private val receiverRegistered = AtomicBoolean(false)

  private var serverSocket: BluetoothServerSocket? = null
  private var acceptThread: Thread? = null
  private var lanSocket: DatagramSocket? = null
  private var lanThread: Thread? = null

  private val activeSockets = ConcurrentHashMap<String, BluetoothSocket>()
  private val activeWriters = ConcurrentHashMap<String, BufferedWriter>()
  private val peerPackets = ConcurrentHashMap<String, PeerMeshTelemetryPacket>()
  private val peerNames = ConcurrentHashMap<String, String>()

  private data class LanPeerEntry(
    val address: String,
    val name: String,
    val packet: PeerMeshTelemetryPacket,
    val lastSeenMs: Long,
  )

  private val lanPeers = ConcurrentHashMap<String, LanPeerEntry>()
  private val nearbyDiscovered = ConcurrentHashMap<String, BluetoothMeshPeerInfo>()
  @Volatile private var pendingBondAddress: String? = null

  private val btDiscoveryReceiver = object : BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context?, intent: Intent?) {
      when (intent?.action) {
        BluetoothDevice.ACTION_FOUND -> {
          val dev: BluetoothDevice? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
              @Suppress("DEPRECATION")
              intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
          val addr = runCatching { dev?.address }.getOrNull().orEmpty()
          if (addr.isBlank()) return
          val bonded = runCatching { dev?.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
          val rawName = runCatching { dev?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "BT-${addr.takeLast(5)}"
          if (!bonded) {
            nearbyDiscovered[addr] =
              BluetoothMeshPeerInfo(
                address = addr,
                name = rawName,
                connected = activeSockets.containsKey(addr),
                transport = "BT_NEARBY",
                bonded = false,
              )
            publishConnected()
          }
        }
        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
          _state.value = _state.value.copy(btDiscovering = false)
          publishConnected()
        }
        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
          val dev: BluetoothDevice? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
              intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
              @Suppress("DEPRECATION")
              intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
          val stateInt = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
          val addr = runCatching { dev?.address }.getOrNull().orEmpty()
          val name = runCatching { dev?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: addr.takeLast(5)
          if (stateInt == BluetoothDevice.BOND_BONDED && addr.isNotBlank()) {
            nearbyDiscovered.remove(addr)
            refreshPairedCandidates()
            if (pendingBondAddress.equals(addr, ignoreCase = true)) {
              pendingBondAddress = null
              connectToPeer(addr, name)
            }
          }
        }
      }
    }
  }

  fun hasConnectPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  fun hasScanPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    } else {
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
  }

  private fun adapterOrNull(): BluetoothAdapter? = btManager?.adapter

  private fun ensureReceiverRegistered() {
    if (!receiverRegistered.compareAndSet(false, true)) return
    val filter = IntentFilter().apply {
      addAction(BluetoothDevice.ACTION_FOUND)
      addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
      addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
    }
    runCatching {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        appContext.registerReceiver(btDiscoveryReceiver, filter, Context.RECEIVER_EXPORTED)
      } else {
        appContext.registerReceiver(btDiscoveryReceiver, filter)
      }
    }.onFailure {
      receiverRegistered.set(false)
    }
  }

  @SuppressLint("MissingPermission")
  fun refreshPairedCandidates() {
    val adapter = adapterOrNull()
    val bonded =
      if (hasConnectPermission() && adapter != null && adapter.isEnabled) {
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
              transport = "BT_RFCOMM",
              bonded = true,
            )
          }.sortedWith(
            compareByDescending<BluetoothMeshPeerInfo> { it.connected }
              .thenByDescending { isLikelyPhonePeer(it.name) }
              .thenBy { it.name.lowercase() },
          )
        }.getOrDefault(emptyList())
      } else {
        emptyList()
      }
    _state.value = _state.value.copy(pairedCandidates = bonded)
    publishConnected()
  }

  @SuppressLint("MissingPermission")
  fun startNearbyDiscovery(): Boolean {
    if (!hasScanPermission()) {
      _state.value = _state.value.copy(
        statusText = if (lanRunning.get()) {
          "LAN AUTO-MESH ACTIVE · GRANT BT SCAN/LOCATION FOR NEARBY BT"
        } else {
          "GRANT BLUETOOTH SCAN / LOCATION PERMISSION TO DISCOVER UNPAIRED DEVICES"
        },
      )
      return false
    }
    val adapter = adapterOrNull()
    if (adapter == null || !adapter.isEnabled) {
      return false
    }
    ensureReceiverRegistered()
    return runCatching {
      if (adapter.isDiscovering) {
        adapter.cancelDiscovery()
      }
      val started = adapter.startDiscovery()
      _state.value = _state.value.copy(
        btDiscovering = started,
        statusText = if (started) "SCANNING NEARBY BT + AUTO-LINKING WI-FI LAN MESH..." else _state.value.statusText,
      )
      started
    }.getOrDefault(false)
  }

  private fun startLanUdpMesh(): Boolean {
    if (!lanRunning.compareAndSet(false, true)) return true
    lanThread = Thread({
      var sock: DatagramSocket? = null
      try {
        sock = DatagramSocket(null).apply {
          reuseAddress = true
          broadcast = true
          soTimeout = 3000
          bind(InetSocketAddress(LAN_MESH_PORT))
        }
        lanSocket = sock
        _state.value = _state.value.copy(lanMeshActive = true)
        publishConnected()
        val buf = ByteArray(8192)
        while (lanRunning.get()) {
          try {
            val dgram = DatagramPacket(buf, buf.size)
            sock.receive(dgram)
            val raw = String(dgram.data, dgram.offset, dgram.length, Charsets.UTF_8)
            val env = decodeLanEnvelope(raw) ?: continue
            if (env.nodeId == localNodeId) continue
            val srcIp = dgram.address?.hostAddress.orEmpty().ifBlank { env.nodeId }
            val key = "lan:$srcIp"
            val label = env.packet.nodeLabel.ifBlank { env.packet.model }.ifBlank { srcIp }
            lanPeers[key] = LanPeerEntry(
              address = key,
              name = label,
              packet = env.packet,
              lastSeenMs = System.currentTimeMillis(),
            )
            publishConnected()
          } catch (_: java.net.SocketTimeoutException) {
            pruneStaleLanPeers()
          }
        }
      } catch (t: Throwable) {
        if (lanRunning.get()) {
          _state.value = _state.value.copy(
            lanMeshActive = false,
            statusText = "LAN MESH STOPPED: ${t.javaClass.simpleName}",
          )
        }
      } finally {
        runCatching { sock?.close() }
        lanSocket = null
        lanRunning.set(false)
        _state.value = _state.value.copy(lanMeshActive = false)
      }
    }, "sp-lan-mesh-rx").apply {
      isDaemon = true
      start()
    }
    return true
  }

  private fun pruneStaleLanPeers() {
    val cutoff = System.currentTimeMillis() - LAN_PEER_TTL_MS
    var changed = false
    for ((k, v) in lanPeers.entries.toList()) {
      if (v.lastSeenMs < cutoff) {
        lanPeers.remove(k)
        changed = true
      }
    }
    if (changed) publishConnected()
  }

  private fun computeBroadcastAddresses(): List<InetAddress> {
    val targets = linkedSetOf<InetAddress>()
    runCatching {
      val ifaces = NetworkInterface.getNetworkInterfaces()
      while (ifaces != null && ifaces.hasMoreElements()) {
        val iface = ifaces.nextElement()
        if (!iface.isUp || iface.isLoopback) continue
        for (ia in iface.interfaceAddresses) {
          val addr = ia.address
          val bcast = ia.broadcast
          if (addr is Inet4Address && bcast is Inet4Address) {
            targets.add(bcast)
          }
        }
      }
    }
    runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
    return targets.toList()
  }

  @SuppressLint("MissingPermission")
  fun startMeshServer(): Boolean {
    // 1. Always start zero-touch Wi-Fi LAN UDP auto-mesh so phones across rooms auto-link immediately!
    startLanUdpMesh()
    refreshPairedCandidates()
    startNearbyDiscovery()

    // 2. Also start Classic BT RFCOMM listener when BT adapter + permission are available
    val adapter = adapterOrNull()
    if (hasConnectPermission() && adapter != null && adapter.isEnabled) {
      if (running.compareAndSet(false, true)) {
        acceptThread = Thread({
          var srv: BluetoothServerSocket? = null
          try {
            srv = adapter.listenUsingInsecureRfcommWithServiceRecord(MESH_SERVICE_NAME, MESH_SERVICE_UUID)
            serverSocket = srv
            publishConnected()
            while (running.get()) {
              val sock = srv.accept() ?: break
              attachSocket(sock)
            }
          } catch (_: Throwable) {
            // LAN auto-mesh continues even if BT RFCOMM stops
          } finally {
            runCatching { srv?.close() }
            serverSocket = null
            running.set(false)
            publishConnected()
          }
        }, "sp-bt-mesh-accept").apply {
          isDaemon = true
          start()
        }
      }
    }
    _state.value = _state.value.copy(serverActive = true)
    publishConnected()
    return true
  }

  @SuppressLint("MissingPermission")
  fun pairAndConnectPeer(address: String, displayName: String? = null) {
    if (address.startsWith("lan:")) {
      _state.value = _state.value.copy(statusText = "LAN PEER ${displayName ?: address} ALREADY AUTO-LINKED")
      return
    }
    if (!hasConnectPermission()) {
      _state.value = _state.value.copy(statusText = "BLUETOOTH_CONNECT PERMISSION REQUIRED")
      return
    }
    val adapter = adapterOrNull()
    if (adapter == null || !adapter.isEnabled) {
      _state.value = _state.value.copy(statusText = "ENABLE BLUETOOTH TO PAIR/CONNECT")
      return
    }
    ensureReceiverRegistered()
    runCatching {
      if (adapter.isDiscovering) adapter.cancelDiscovery()
      val dev = adapter.getRemoteDevice(address)
      if (dev.bondState != BluetoothDevice.BOND_BONDED) {
        pendingBondAddress = address
        val started = dev.createBond()
        _state.value = _state.value.copy(
          statusText = if (started) {
            "PAIRING WITH ${displayName ?: address.takeLast(5)} — ACCEPT PROMPT ON PHONES"
          } else {
            "PAIR REQUEST FAILED (${displayName ?: address.takeLast(5)})"
          },
        )
      } else {
        connectToPeer(address, displayName)
      }
    }.onFailure { t ->
      _state.value = _state.value.copy(
        statusText = "PAIR/CONNECT ERROR: ${t.message?.take(48) ?: t.javaClass.simpleName}",
      )
    }
  }

  @SuppressLint("MissingPermission")
  fun connectToPeer(address: String, displayName: String? = null) {
    if (address.startsWith("lan:")) {
      _state.value = _state.value.copy(statusText = "LAN PEER ${displayName ?: address} AUTO-LINKED OVER WI-FI")
      return
    }
    if (!hasConnectPermission()) {
      _state.value = _state.value.copy(statusText = "BLUETOOTH_CONNECT PERMISSION REQUIRED")
      return
    }
    val adapter = adapterOrNull() ?: return
    if (activeSockets.containsKey(address)) {
      _state.value = _state.value.copy(statusText = "ALREADY CONNECTED TO ${displayName ?: address.takeLast(5)}")
      return
    }
    _state.value = _state.value.copy(statusText = "CONNECTING BT TO ${displayName ?: address.takeLast(5)}...")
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
          statusText = "BT CONNECT FAILED (${displayName ?: address.takeLast(5)}): ${t.message?.take(48) ?: t.javaClass.simpleName}",
        )
      }
    }, "sp-bt-mesh-connect").apply {
      isDaemon = true
      start()
    }
  }

  fun disconnectPeer(address: String) {
    if (address.startsWith("lan:")) {
      lanPeers.remove(address)
    } else {
      activeWriters.remove(address)
      runCatching { activeSockets.remove(address)?.close() }
    }
    publishConnected()
  }

  @SuppressLint("MissingPermission")
  private fun attachSocket(socket: BluetoothSocket) {
    val addr = runCatching { socket.remoteDevice?.address }.getOrNull().orEmpty().ifBlank { "peer-${System.nanoTime()}" }
    val name = peerNames[addr] ?: runCatching { socket.remoteDevice?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Peer-${addr.takeLast(5)}"
    peerNames[addr] = name
    activeSockets[addr] = socket
    val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
    activeWriters[addr] = writer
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
    // 1. Always broadcast over Wi-Fi LAN UDP when LAN mesh is active so phones auto-discover & sync across rooms
    if (lanRunning.get()) {
      val payload = encodeLanEnvelope(localNodeId, packet).toByteArray(Charsets.UTF_8)
      Thread({
        runCatching {
          DatagramSocket().use { tx ->
            tx.broadcast = true
            for (addr in computeBroadcastAddresses()) {
              runCatching {
                tx.send(DatagramPacket(payload, payload.size, addr, LAN_MESH_PORT))
              }
            }
          }
        }
      }, "sp-lan-mesh-tx").apply {
        isDaemon = true
        start()
      }
    }

    // 2. Also stream to all linked Bluetooth RFCOMM sockets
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

  @SuppressLint("MissingPermission")
  fun stopAll() {
    running.set(false)
    lanRunning.set(false)
    runCatching { serverSocket?.close() }
    serverSocket = null
    runCatching { lanSocket?.close() }
    lanSocket = null
    acceptThread?.interrupt()
    acceptThread = null
    lanThread?.interrupt()
    lanThread = null
    if (receiverRegistered.compareAndSet(true, false)) {
      runCatching { appContext.unregisterReceiver(btDiscoveryReceiver) }
    }
    runCatching {
      val adapter = adapterOrNull()
      if (hasScanPermission() && adapter?.isDiscovering == true) adapter.cancelDiscovery()
    }
    for ((_, sock) in activeSockets.entries.toList()) {
      runCatching { sock.close() }
    }
    activeSockets.clear()
    activeWriters.clear()
    lanPeers.clear()
    _state.value = _state.value.copy(
      serverActive = false,
      lanMeshActive = false,
      btDiscovering = false,
      connectedPeers = emptyList(),
      statusText = "MESH STOPPED",
    )
    refreshPairedCandidates()
  }

  private fun publishConnected() {
    val btPeers =
      activeSockets.keys.map { addr ->
        BluetoothMeshPeerInfo(
          address = addr,
          name = peerNames[addr] ?: "Peer-${addr.takeLast(5)}",
          connected = true,
          lastPacket = peerPackets[addr],
          transport = "BT_RFCOMM",
          bonded = true,
        )
      }
    val wifiPeers =
      lanPeers.values.map { lp ->
        BluetoothMeshPeerInfo(
          address = lp.address,
          name = lp.name,
          connected = true,
          lastPacket = lp.packet,
          transport = "WIFI_LAN",
          bonded = true,
        )
      }.sortedBy { it.name.lowercase() }
    val allConnected = wifiPeers + btPeers
    val updatedPaired =
      _state.value.pairedCandidates.map { cand ->
        cand.copy(
          connected = activeSockets.containsKey(cand.address),
          lastPacket = peerPackets[cand.address],
        )
      }
    val nearby = nearbyDiscovered.values
      .sortedWith(
        compareByDescending<BluetoothMeshPeerInfo> { isLikelyPhonePeer(it.name) }
          .thenBy { it.name.lowercase() },
      )
    val summary = when {
      allConnected.isNotEmpty() ->
        "MESH AUTO-LINKED: ${allConnected.size} PEER PHONE(S) (${wifiPeers.size} WI-FI LAN · ${btPeers.size} BT)"
      lanRunning.get() || running.get() ->
        "MESH ACTIVE (WI-FI LAN + BT LISTENING · ${nearby.size} UNPAIRED NEARBY)"
      else -> _state.value.statusText
    }
    _state.value = _state.value.copy(
      serverActive = lanRunning.get() || running.get(),
      lanMeshActive = lanRunning.get(),
      connectedPeers = allConnected,
      pairedCandidates = updatedPaired,
      nearbyUnpairedDevices = nearby,
      statusText = summary,
    )
  }
}
