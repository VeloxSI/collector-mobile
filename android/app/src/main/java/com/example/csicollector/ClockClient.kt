package com.example.csicollector

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

internal data class ClockEstimate(
    val bootId: Long,
    val offsetUs: Long,
    val networkDelayUs: Long,
    val sampledAtPhoneUs: Long,
    val address: String
)

internal class ClockClient(context: Context, private val onStatus: (String) -> Unit,
                           private val onControl: (ClockProtocol.Control, ClockProtocol.CollectorStatus) -> Unit) {
    val estimate = AtomicReference<ClockEstimate?>()
    val stats = AtomicReference<ClockProtocol.CollectorStatus?>()

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val defaultApAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 4, 1))
    private val generation = AtomicInteger()
    private val commandSequence = AtomicInteger(java.util.UUID.randomUUID().hashCode())
    private val pendingControl = AtomicReference<ClockProtocol.Control?>()

    fun control(type: Int, bootId: Long, sessionGeneration: Long, name: String): Boolean {
        var commandId = commandSequence.incrementAndGet()
        if (commandId == 0) commandId = commandSequence.incrementAndGet()
        return pendingControl.compareAndSet(null,
            ClockProtocol.Control(type, bootId, commandId, sessionGeneration, name))
    }

    fun hasPendingControl(): Boolean = pendingControl.get() != null

    private fun acceptStatus(status: ClockProtocol.CollectorStatus) {
        stats.set(status)
        val command = pendingControl.get() ?: return
        val session = status.session ?: return
        if (session.commandId == command.id && session.result != ClockProtocol.PENDING &&
            pendingControl.compareAndSet(command, null)) onControl(command, status)
    }
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var manualIp: String? = null
    private var worker: Thread? = null
    private var lastStatus = ""
    private var sequence = 0

    fun start() {
        if (worker?.isAlive == true) return
        val id = generation.incrementAndGet()
        worker = Thread({ runLoop(id) }, "esp-clock-network").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        generation.incrementAndGet()
        socket?.close()
        worker?.interrupt()
        worker = null
        estimate.set(null)
        stats.set(null)
    }

    fun useAutomaticDiscovery() {
        manualIp = null
        estimate.set(null)
        stats.set(null)
        socket?.close()
    }

    fun useIp(ip: String): Boolean {
        if (parseIpv4(ip) == null) return false
        manualIp = ip
        estimate.set(null)
        stats.set(null)
        socket?.close()
        return true
    }

    private fun active(id: Int) = generation.get() == id

    private fun report(message: String) {
        if (message != lastStatus) {
            lastStatus = message
            onStatus(message)
        }
    }

    fun currentWifiNetwork(): Network? = wifiNetwork()

    private fun wifiNetwork(): Network? = connectivity.allNetworks.firstOrNull {
        connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun runLoop(id: Int) {
        while (active(id)) {
            val network = wifiNetwork()
            if (network == null) {
                report("Connect the phone to the ESP32's Wi-Fi network")
                pause(1000)
                continue
            }
            try {
                DatagramSocket(null).use { udp ->
                    udp.reuseAddress = true
                    udp.bind(InetSocketAddress(0))
                    network.bindSocket(udp)
                    udp.broadcast = true
                    socket = udp
                    var discovered: InetAddress? = null
                    var triedDefaultAp = false
                    var missedSinceUs = 0L
                    while (active(id) && wifiNetwork() == network && !udp.isClosed) {
                        if (manualIp == null && discovered == null && !triedDefaultAp) {
                            triedDefaultAp = true
                            val firstProbe = try {
                                probe(udp, defaultApAddress)
                            } catch (_: IOException) {
                                null
                            }
                            if (firstProbe != null) discovered = defaultApAddress
                        }
                        val target = manualIp?.let { parseIpv4(it) } ?: discovered
                        if (target == null) {
                            report("Finding ESP32 on Wi-Fi…")
                            discovered = discover(udp, network)
                            if (discovered == null) pause(500)
                            continue
                        }

                        pendingControl.get()?.let { command ->
                            queryControl(udp, target, command)?.let { acceptStatus(it) }
                        }
                        val samples = ArrayList<Sample>(8)
                        var batchBootId: Long? = null
                        val count = if (estimate.get() == null) 8 else 3
                        repeat(count) {
                            if (!active(id) || udp.isClosed) return@repeat
                            val sample = probe(udp, target)
                            if (sample != null) {
                                if (batchBootId != sample.bootId) {
                                    samples.clear()
                                    batchBootId = sample.bootId
                                }
                                samples.add(sample)
                            }
                            if (it < count - 1) pause(25)
                        }

                        if (samples.isNotEmpty()) {
                            samples.sortBy { it.networkDelayUs }
                            val best = samples.take(min(3, samples.size))
                            val offset = best.map { it.offsetUs }.sorted()[best.size / 2]
                            val bootId = batchBootId!!
                            val latestStats = queryStatus(udp, target)
                            val old = estimate.get()
                            if (old != null && old.bootId != bootId) {
                                estimate.set(null)
                            }
                            val delay = best.first().networkDelayUs
                            val ip = target.hostAddress ?: "ESP32"
                            estimate.set(ClockEstimate(bootId, offset, delay, nowUs(), ip))
                            if (latestStats != null) acceptStatus(latestStats)
                            report(String.format(Locale.US, "Connected • %s • network ±%.1f ms", ip,
                                delay / 2000.0))
                            missedSinceUs = 0L
                        } else {
                            queryStatus(udp, target)?.let { acceptStatus(it) }
                            if (missedSinceUs == 0L) missedSinceUs = nowUs()
                            if (nowUs() - missedSinceUs > 5_000_000L) {
                                discovered = null
                                triedDefaultAp = false
                                report("ESP32 stopped responding; searching…")
                            }
                        }
                        pause(900)
                    }
                }
            } catch (e: IOException) {
                if (active(id)) {
                    report("Wi-Fi socket error; retrying…")
                }
            } finally {
                if (active(id)) socket = null
            }
            pause(300)
        }
    }

    private data class Sample(val bootId: Long, val offsetUs: Long, val networkDelayUs: Long)

    private fun queryStatus(
        udp: DatagramSocket,
        target: InetAddress
    ): ClockProtocol.CollectorStatus? {
        val seq = ++sequence
        val request = ClockProtocol.request(ClockProtocol.STATUS, seq)
        udp.send(DatagramPacket(request, request.size, target, ClockProtocol.PORT))
        val deadline = nowUs() + 250_000L
        val buffer = ByteArray(ClockProtocol.STATUS_RESPONSE_SIZE + 1)
        val response = DatagramPacket(buffer, buffer.size)
        while (nowUs() < deadline) {
            udp.soTimeout = max(1, min(250, ((deadline - nowUs()) / 1000).toInt()))
            response.length = buffer.size
            try {
                udp.receive(response)
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (response.address != target || response.port != ClockProtocol.PORT) continue
            val parsed = ClockProtocol.parseStatus(buffer, response.length, seq, nowUs())
            if (parsed != null) return parsed
        }
        return null
    }

    private fun queryControl(udp: DatagramSocket, target: InetAddress,
                             control: ClockProtocol.Control): ClockProtocol.CollectorStatus? {
        val seq = ++sequence
        val request = ClockProtocol.controlRequest(control, seq)
        udp.send(DatagramPacket(request, request.size, target, ClockProtocol.PORT))
        val deadline = nowUs() + 400_000L
        val buffer = ByteArray(ClockProtocol.STATUS_RESPONSE_SIZE + 1)
        val response = DatagramPacket(buffer, buffer.size)
        while (nowUs() < deadline) {
            udp.soTimeout = max(1, min(400, ((deadline - nowUs()) / 1000).toInt()))
            response.length = buffer.size
            try { udp.receive(response) } catch (_: SocketTimeoutException) { return null }
            if (response.address != target || response.port != ClockProtocol.PORT) continue
            val status = ClockProtocol.parseStatus(buffer, response.length, seq, nowUs(), control.type or 0x80)
            if (status != null && status.session?.commandId == control.id) return status
        }
        return null
    }

    private fun probe(udp: DatagramSocket, target: InetAddress): Sample? {
        val seq = ++sequence
        val request = ClockProtocol.request(ClockProtocol.PROBE, seq)
        val send = DatagramPacket(request, request.size, target, ClockProtocol.PORT)
        val t1 = nowUs()
        udp.send(send)
        val deadline = t1 + 220_000L
        val buffer = ByteArray(ClockProtocol.STATUS_RESPONSE_SIZE + 1)
        val response = DatagramPacket(buffer, buffer.size)
        while (nowUs() < deadline) {
            udp.soTimeout = max(1, min(220, ((deadline - nowUs()) / 1000).toInt()))
            response.length = buffer.size
            try {
                udp.receive(response)
            } catch (_: SocketTimeoutException) {
                return null
            }
            val t4 = nowUs()
            val parsed = ClockProtocol.parse(buffer, response.length) ?: continue
            if (response.address != target || response.port != ClockProtocol.PORT || parsed.type != 0x81 || parsed.sequence != seq) continue
            val serverWork = parsed.sentUs - parsed.receivedUs
            val networkDelay = (t4 - t1) - serverWork
            if (networkDelay < 0 || networkDelay > 500_000) return null
            val offset = ((parsed.receivedUs - t1) + (parsed.sentUs - t4)) / 2
            return Sample(parsed.bootId, offset, networkDelay)
        }
        return null
    }

    private fun discover(udp: DatagramSocket, network: Network): InetAddress? {
        val seq = ++sequence
        val bytes = ClockProtocol.request(ClockProtocol.DISCOVER, seq)
        val addresses = ArrayList<InetAddress>()
        addresses.add(InetAddress.getByName("255.255.255.255"))
        connectivity.getLinkProperties(network)?.linkAddresses?.forEach { link ->
            directedBroadcast(link)?.let { if (!addresses.contains(it)) addresses.add(it) }
        }
        var sent = false
        addresses.forEach { address ->
            try {
                udp.send(DatagramPacket(bytes, bytes.size, address, ClockProtocol.PORT))
                sent = true
            } catch (_: IOException) {
                // Some phones reject the all-hosts address; the subnet broadcast may work.
            }
        }
        if (!sent) return null
        val deadline = nowUs() + 700_000L
        val buffer = ByteArray(ClockProtocol.STATUS_RESPONSE_SIZE + 1)
        val response = DatagramPacket(buffer, buffer.size)
        while (nowUs() < deadline) {
            udp.soTimeout = max(1, min(700, ((deadline - nowUs()) / 1000).toInt()))
            response.length = buffer.size
            try {
                udp.receive(response)
            } catch (_: SocketTimeoutException) {
                return null
            }
            val parsed = ClockProtocol.parse(buffer, response.length)
            if (parsed?.type == 0x82 && parsed.sequence == seq && response.address is Inet4Address && response.port == ClockProtocol.PORT) {
                return response.address
            }
        }
        return null
    }

    private fun directedBroadcast(link: LinkAddress): InetAddress? {
        val address = link.address as? Inet4Address ?: return null
        val prefix = link.prefixLength
        if (prefix !in 1..30) return null
        val bytes = address.address
        var ip = 0
        for (b in bytes) ip = (ip shl 8) or (b.toInt() and 0xff)
        val mask = -1 shl (32 - prefix)
        val broadcast = ip or mask.inv()
        return InetAddress.getByAddress(ByteArray(4) { i ->
            (broadcast ushr (24 - 8 * i)).toByte()
        })
    }

    private fun parseIpv4(value: String): InetAddress? {
        val pieces = value.trim().split('.')
        if (pieces.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val number = pieces[i].toIntOrNull() ?: return null
            if (number !in 0..255) return null
            bytes[i] = number.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    private fun nowUs() = SystemClock.elapsedRealtimeNanos() / 1000

    private fun pause(milliseconds: Long) {
        try {
            Thread.sleep(milliseconds)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
