package com.hoathinh3d.donghua.core

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bộ đồng bộ nội bộ qua Wi-Fi LAN (không cần máy chủ ngoài, 0 thư viện phụ thuộc).
 * Cho phép Điện thoại mở cổng HTTP tạm trên mạng Wi-Fi gia đình + phát UDP discovery
 * để Android TV tự tìm thấy thiết bị mà không cần gõ IP bằng remote.
 */
object LanSyncManager {
    private const val START_PORT = 8765
    private const val END_PORT = 8775
    private const val DISCOVERY_UDP_PORT = 8776
    private const val SESSION_TTL_MS = 10 * 60_000L
    private const val MAX_FAILED_PIN_ATTEMPTS = 5
    private const val LOCKOUT_MS = 30_000L

    data class LanHostSession(
        val url: String,
        val pin: String,
        val port: Int
    )

    data class LanDiscoveredPeer(
        val deviceName: String,
        val ip: String,
        val port: Int
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()
    private val connectionSlots = Semaphore(8)
    private val discoveryLock = Any()
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var beaconJob: Job? = null
    private var expiryJob: Job? = null
    private var cachedBackupBytes: ByteArray = ByteArray(0)
    private val failedPinAttempts = AtomicInteger(0)
    @Volatile
    private var lockoutUntilMs: Long = 0L
    @Volatile
    private var currentSession: LanHostSession? = null

    private fun isPrivateSiteLocalIp(ip: String): Boolean {
        if (ip.startsWith("192.168.") || ip.startsWith("10.")) return true
        if (ip.startsWith("172.")) {
            val second = ip.removePrefix("172.").substringBefore('.').toIntOrNull() ?: return false
            return second in 16..31
        }
        return false
    }

    fun resolveLocalLanIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallbackSiteLocal: String? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val ifaceLow = iface.name.orEmpty().lowercase()
                if (ifaceLow.startsWith("tun") || ifaceLow.startsWith("tap") ||
                    ifaceLow.startsWith("ppp") || ifaceLow.startsWith("wg") ||
                    ifaceLow.contains("tailscale")
                ) {
                    continue
                }
                val addrs = iface.inetAddresses
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isPrivateSiteLocalIp(ip)) {
                            return ip
                        }
                        if (addr.isSiteLocalAddress && fallbackSiteLocal == null) {
                            fallbackSiteLocal = ip
                        }
                    }
                }
            }
            fallbackSiteLocal
        } catch (_: Exception) {
            null
        }
    }

    fun startLanSyncServer(): LanHostSession? {
        synchronized(sessionLock) {
            stopLanSyncServerLocked()
            val ip = resolveLocalLanIpv4() ?: return null
            val pin = ((1000..9999).random()).toString()
            cachedBackupBytes = PrefsStore.exportFullBackup().toByteArray(Charsets.UTF_8)
            failedPinAttempts.set(0)
            lockoutUntilMs = 0L

            var boundSocket: ServerSocket? = null
            var boundPort = START_PORT
            for (port in START_PORT..END_PORT) {
                val s = runCatching { ServerSocket(port) }.getOrNull()
                if (s != null) {
                    boundSocket = s
                    boundPort = port
                    break
                }
            }
            val srv = boundSocket ?: return null
            serverSocket = srv
            val session = LanHostSession(
                url = "http://$ip:$boundPort/sync?pin=$pin",
                pin = pin,
                port = boundPort
            )
            currentSession = session

            serverJob = scope.launch {
                while (isActive && !srv.isClosed) {
                    val client = runCatching { srv.accept() }.getOrNull() ?: break
                    if (!connectionSlots.tryAcquire()) {
                        runCatching { client.close() }
                        continue
                    }
                    launch {
                        try {
                            handleClient(client, pin, cachedBackupBytes)
                        } finally {
                            connectionSlots.release()
                        }
                    }
                }
            }
            startDiscoveryBeaconLocked(ip, boundPort)
            expiryJob = scope.launch {
                delay(SESSION_TTL_MS)
                stopLanSyncServer()
            }
            AppDiagnostics.log("LAN", "Mở máy chủ đồng bộ tại $ip:$boundPort (tự tắt sau 10 phút)")
            return session
        }
    }

    private fun startDiscoveryBeaconLocked(ip: String, port: Int) {
        beaconJob?.cancel()
        val devName = runCatching { Build.MODEL?.takeIf { it.isNotBlank() } }.getOrNull() ?: "HoatHinh3D"
        val payload = JSONObject().apply {
            put("app", "HH3D")
            put("device", devName)
            put("ip", ip)
            put("port", port)
        }.toString().toByteArray(Charsets.UTF_8)

        beaconJob = scope.launch {
            runCatching {
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    val bcastGlobal = InetAddress.getByName("255.255.255.255")
                    val subnetBcast = runCatching {
                        val parts = ip.split('.')
                        if (parts.size == 4) {
                            InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255")
                        } else null
                    }.getOrNull()

                    while (isActive && currentSession != null) {
                        runCatching {
                            sock.send(DatagramPacket(payload, payload.size, bcastGlobal, DISCOVERY_UDP_PORT))
                        }
                        if (subnetBcast != null) {
                            runCatching {
                                sock.send(DatagramPacket(payload, payload.size, subnetBcast, DISCOVERY_UDP_PORT))
                            }
                        }
                        delay(1100L)
                    }
                }
            }
        }
    }

    fun parseDiscoveryPacket(raw: String): LanDiscoveredPeer? {
        return try {
            val obj = JSONObject(raw.trim())
            if (obj.optString("app") != "HH3D") return null
            val ip = obj.optString("ip").trim()
            val port = obj.optInt("port", -1)
            if (ip.isBlank() || port !in 1..65535) return null
            val device = obj.optString("device", "Thiết bị HH3D").ifBlank { "Thiết bị HH3D" }
            LanDiscoveredPeer(deviceName = device, ip = ip, port = port)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun discoverLanPeers(timeoutMs: Long = 2200L): List<LanDiscoveredPeer> = withContext(Dispatchers.IO) {
        synchronized(discoveryLock) {
            val found = LinkedHashMap<String, LanDiscoveredPeer>()
            val deadline = System.currentTimeMillis() + timeoutMs
            runCatching {
                DatagramSocket(null).use { sock ->
                    sock.reuseAddress = true
                    sock.broadcast = true
                    sock.bind(InetSocketAddress(DISCOVERY_UDP_PORT))
                    val buf = ByteArray(1024)
                    while (kotlin.coroutines.coroutineContext.isActive && System.currentTimeMillis() < deadline) {
                        val remaining = (deadline - System.currentTimeMillis()).toInt().coerceIn(80, 600)
                        sock.soTimeout = remaining
                        val packet = DatagramPacket(buf, buf.size)
                        val got = runCatching { sock.receive(packet); true }.getOrDefault(false)
                        if (!got) continue
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        parseDiscoveryPacket(raw)?.let { peer ->
                            found["${peer.ip}:${peer.port}"] = peer
                        }
                    }
                }
            }
            found.values.toList()
        }
    }

    private fun extractPinParam(requestLine: String): String {
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val query = target.substringAfter('?', "")
        if (query.isEmpty()) return ""
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == "pin") {
                return pair.substring(eq + 1).trim()
            }
        }
        return ""
    }

    private fun handleClient(socket: Socket, expectedPin: String, payloadBytes: ByteArray) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 4000
                val out = sock.getOutputStream()
                val now = System.currentTimeMillis()
                if (now < lockoutUntilMs) {
                    val body = "{\"error\":\"Quá nhiều lần nhập sai PIN, thử lại sau\"}".toByteArray(Charsets.UTF_8)
                    val resp = "HTTP/1.1 429 Too Many Requests\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.write(body)
                    out.flush()
                    return
                }
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine().orEmpty()
                while (true) {
                    val hdrLine = reader.readLine() ?: break
                    if (hdrLine.isEmpty()) break
                }
                val providedPin = extractPinParam(requestLine)
                if (providedPin != expectedPin) {
                    val fails = failedPinAttempts.incrementAndGet()
                    if (fails >= MAX_FAILED_PIN_ATTEMPTS) {
                        lockoutUntilMs = now + LOCKOUT_MS
                        failedPinAttempts.set(0)
                    }
                    val body = "{\"error\":\"PIN không hợp lệ\"}".toByteArray(Charsets.UTF_8)
                    val resp = "HTTP/1.1 403 Forbidden\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                    out.write(body)
                    out.flush()
                    runCatching { sock.shutdownOutput() }
                    return
                }
                failedPinAttempts.set(0)
                val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${payloadBytes.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.toByteArray(Charsets.UTF_8))
                out.write(payloadBytes)
                out.flush()
                runCatching { sock.shutdownOutput() }
            }
        }
    }

    private fun stopLanSyncServerLocked() {
        currentSession = null
        expiryJob?.cancel()
        expiryJob = null
        beaconJob?.cancel()
        beaconJob = null
        serverJob?.cancel()
        serverJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        cachedBackupBytes = ByteArray(0)
    }

    fun stopLanSyncServer() {
        synchronized(sessionLock) {
            stopLanSyncServerLocked()
        }
    }

    fun normalizeLanSyncUrl(rawInput: String, pinInput: String): String {
        val trimmed = rawInput.trim()
        val pin = pinInput.trim()
        if (trimmed.isBlank()) return ""
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            val hostPort = if (trimmed.contains(":")) trimmed else "$trimmed:$START_PORT"
            "http://$hostPort"
        }
        return when {
            withScheme.contains("/sync") && withScheme.contains("pin=") -> withScheme
            withScheme.contains("/sync") -> if (pin.isNotEmpty()) "$withScheme?pin=$pin" else withScheme
            else -> {
                val base = withScheme.trimEnd('/')
                if (pin.isNotEmpty()) "$base/sync?pin=$pin" else "$base/sync"
            }
        }
    }

    suspend fun pullAndImportFromLan(rawHostOrUrl: String, pin: String = ""): Boolean = withContext(Dispatchers.IO) {
        val url = normalizeLanSyncUrl(rawHostOrUrl, pin)
        if (url.isBlank()) return@withContext false
        return@withContext try {
            val json = HttpClientProvider.getText(url, timeoutMs = 5000L)
            PrefsStore.importFullBackup(json)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }
}
