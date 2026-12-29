package net.pitlane.transfer

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections
import kotlin.concurrent.thread

/** Discovery advertises device presence only. The invitation QR remains the pairing secret. */
class PeerDiscovery {
    private val port = 43211
    private val probe = "PITLANE_DISCOVER_V1".toByteArray(Charsets.US_ASCII)
    private val reply = "PITLANE_PEER_V1:android".toByteArray(Charsets.US_ASCII)
    private val listener = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(port))
        soTimeout = 1000
    }
    @Volatile private var running = true

    init {
        thread(name = "pitlane-discovery", isDaemon = true) {
            val buffer = ByteArray(128)
            while (running) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    listener.receive(packet)
                    if (packet.length == probe.size && buffer.copyOf(packet.length).contentEquals(probe)) {
                        listener.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                    }
                } catch (_: SocketTimeoutException) {
                    // Check whether the activity is still open.
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    fun find(callback: (List<String>) -> Unit) {
        thread(name = "pitlane-scan", isDaemon = true) {
            val found = linkedMapOf<String, String>()
            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 1800
                    val own = mutableSetOf<String>()
                    val targets = mutableSetOf("255.255.255.255")
                    for (network in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                        if (!network.isUp || network.isLoopback) continue
                        for (address in network.interfaceAddresses) {
                            address.address?.hostAddress?.let { own.add(it) }
                            address.broadcast?.hostAddress?.let { targets.add(it) }
                        }
                    }
                    for (target in targets) {
                        try {
                            socket.send(DatagramPacket(probe, probe.size, InetAddress.getByName(target), port))
                        } catch (_: Exception) { /* Another adapter may still work. */ }
                    }
                    val until = System.currentTimeMillis() + 1800
                    while (System.currentTimeMillis() < until) {
                        try {
                            val buffer = ByteArray(128)
                            val packet = DatagramPacket(buffer, buffer.size)
                            socket.receive(packet)
                            val label = String(packet.data, 0, packet.length, Charsets.US_ASCII)
                            if (packet.address.hostAddress !in own && label.startsWith("PITLANE_PEER_V1:")) {
                                found[packet.address.hostAddress] = when (label) {
                                    "PITLANE_PEER_V1:desktop" -> "Computer"
                                    "PITLANE_PEER_V1:android" -> "Android phone"
                                    else -> continue
                                }
                            }
                        } catch (_: SocketTimeoutException) { break }
                    }
                }
            } catch (_: Exception) { /* QR pairing is available without discovery. */ }
            callback(found.values.toList())
        }
    }

    fun close() { running = false; listener.close() }
}
