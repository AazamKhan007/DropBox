package net.pitlane.transfer

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Locale
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.json.JSONObject
import org.json.JSONTokener

/** Blocking transfer work. Call from a worker thread and keep the app open. */
class TransferEngine(
    private val onPhase: (String) -> Unit,
    private val onProgress: (Long, Long) -> Unit
) {
    @Volatile private var cancelled = false
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var listener: ServerSocket? = null

    fun cancel() {
        cancelled = true
        try { activeSocket?.close() } catch (_: IOException) {}
        try { listener?.close() } catch (_: IOException) {}
    }

    fun send(file: File, invitation: String) {
        checkRunning()
        val invite = parseInvitation(invitation)
        validateName(file.name)
        require(file.isFile) { "Choose a regular file." }
        val size = file.length()
        val modified = file.lastModified()
        onPhase("Preparing file…")
        val digest = hashFile(file)
        require(file.length() == size && file.lastModified() == modified) {
            "The selected file changed. Choose it again."
        }
        val verifier = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client authentication is not used.")
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty() || !MessageDigest.isEqual(sha256(chain[0].encoded), invite.pin)) {
                    throw CertificateException("Receiver identity does not match the invitation.")
                }
            }
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(verifier), SecureRandom())
        onPhase("Connecting…")
        val raw = Socket()
        activeSocket = raw
        try {
            checkRunning()
            raw.connect(InetSocketAddress(invite.host, invite.port), 10_000)
            val tls = context.socketFactory.createSocket(raw, "dropbox.local", invite.port, true) as SSLSocket
            activeSocket = tls
            tls.use { socket ->
                configure(socket)
                socket.startHandshake()
                val input = DataInputStream(BufferedInputStream(socket.inputStream))
                val output = DataOutputStream(BufferedOutputStream(socket.outputStream))
                output.write(MAGIC)
                output.write(invite.token)
                output.flush()
                require(input.readUnsignedByte() == 1) { "The invitation was rejected." }
                writeFrame(output, JSONObject().put("name", file.name).put("bytes", size)
                    .put("sha256", hex(digest)).toString())
                val response = readFrame(input)
                if (response == "Stored") {
                    onProgress(size, size)
                    return
                }
                val offset = when (response) {
                    is JSONObject -> {
                        if (response.has("Rejected")) throw IOException("Receiver rejected the file.")
                        response.getLong("Offset")
                    }
                    else -> throw IOException("Unexpected receiver response.")
                }
                require(offset in 0..size) { "Invalid resume position." }
                onPhase(if (offset > 0) "Resuming transfer…" else "Sending…")
                onProgress(offset, size)
                RandomAccessFile(file, "r").use { source ->
                    source.seek(offset)
                    var position = offset
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (position < size) {
                        checkRunning()
                        val count = source.read(buffer, 0, minOf(buffer.size.toLong(), size - position).toInt())
                        if (count < 0) throw IOException("The selected file changed.")
                        output.write(buffer, 0, count)
                        position += count
                        onProgress(position, size)
                    }
                    output.flush()
                }
                onPhase("Verifying delivery…")
                require(readFrame(input) == "Stored") { "Receiver could not verify the file." }
            }
        } finally {
            try { raw.close() } catch (_: IOException) {}
            activeSocket = null
        }
    }

    fun receive(directory: File, bindIp: String, onInvitation: (String) -> Unit): File {
        checkRunning()
        require(directory.isDirectory || directory.mkdirs()) { "Could not open the receive folder." }
        val address = InetAddress.getByName(bindIp)
        require(!address.isAnyLocalAddress && !address.isMulticastAddress) { "Select a local address." }
        val (context, certificate) = receiverIdentity()
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val server = context.serverSocketFactory.createServerSocket() as SSLServerSocket
        listener = server
        try {
            server.enabledProtocols = arrayOf("TLSv1.3")
            server.bind(InetSocketAddress(address, 0))
            val host = if (bindIp.contains(':')) "[$bindIp]" else bindIp
            onInvitation("dropbox-v1://$host:${server.localPort}/${hex(sha256(certificate.encoded))}/${hex(token)}")
            onPhase("Waiting for sender…")
            while (true) {
                checkRunning()
                val socket = server.accept() as SSLSocket
                activeSocket = socket
                try {
                    socket.use {
                        configure(it)
                        it.startHandshake()
                        val input = DataInputStream(BufferedInputStream(it.inputStream))
                        val output = DataOutputStream(BufferedOutputStream(it.outputStream))
                        val intro = ByteArray(MAGIC.size + token.size)
                        input.readFully(intro)
                        require(MessageDigest.isEqual(intro.copyOfRange(0, MAGIC.size), MAGIC)
                            && MessageDigest.isEqual(intro.copyOfRange(MAGIC.size, intro.size), token)) {
                            "The sender invitation was rejected."
                        }
                        output.writeByte(1)
                        output.flush()
                        try {
                            return receiveFile(directory, input, output)
                        } catch (error: Exception) {
                            try { writeFrame(output, JSONObject().put("Rejected", "Transfer could not be completed.").toString()) }
                            catch (_: Exception) {}
                            throw error
                        }
                    }
                } catch (error: Exception) {
                    checkRunning()
                    // Keep the listener alive so an interrupted sender can resume, but
                    // surface the actual failure instead of appearing to wait forever.
                    val reason = error.message?.replace(Regex("[\r\n]+"), " ")?.take(160)
                        ?: "Connection interrupted"
                    onPhase("Transfer interrupted: $reason. Sender can retry with this code.")
                } finally {
                    activeSocket = null
                }
            }
        } finally {
            try { server.close() } catch (_: IOException) {}
            listener = null
        }
    }

    private fun receiveFile(directory: File, input: DataInputStream, output: DataOutputStream): File {
        // A private directory can be shared by more than one app activity. Hold
        // the lock while checking destinations, writing partials and publishing.
        RandomAccessFile(File(directory, RECEIVE_LOCK), "rw").use { lockFile ->
            val lock = lockFile.channel.tryLock() ?: throw IOException("Another receive is in progress.")
            lock.use { return receiveLocked(directory, input, output) }
        }
    }

    private fun receiveLocked(directory: File, input: DataInputStream, output: DataOutputStream): File {
        val offer = readFrame(input) as? JSONObject ?: throw IOException("Invalid file offer.")
        require(offer.length() == 3) { "Invalid file offer." }
        val name = offer.getString("name")
        validateName(name)
        val size = offer.getLong("bytes")
        require(size >= 0) { "Invalid file size." }
        val expected = unhex(offer.getString("sha256"))
        val destination = File(directory, name)
        require(destination.canonicalFile.parentFile == directory.canonicalFile) { "Invalid destination." }
        if (Files.exists(destination.toPath())) {
            require(!Files.isSymbolicLink(destination.toPath()) && destination.isFile
                && destination.length() == size && MessageDigest.isEqual(hashFile(destination), expected)) {
                "A different file with this name already exists."
            }
            onProgress(size, size)
            writeFrame(output, "\"Stored\"")
            return destination
        }
        val stage = File(directory, ".dropbox-partials")
        require(!Files.isSymbolicLink(stage.toPath()) && (stage.isDirectory || stage.mkdir())) {
            "Could not prepare the receive folder."
        }
        val identity = MessageDigest.getInstance("SHA-256")
        identity.update(expected)
        identity.update(ByteBuffer.allocate(8).putLong(size).array())
        identity.update(name.toByteArray(Charsets.UTF_8))
        val partial = File(stage, hex(identity.digest()) + ".part")
        require(!Files.isSymbolicLink(partial.toPath())) { "Invalid retained transfer." }
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(partial, "rw").use { file ->
            val offset = file.length()
            require(offset <= size) { "Saved progress exceeds the file size." }
            val buffer = ByteArray(BUFFER_SIZE)
            var remaining = offset
            while (remaining > 0) {
                checkRunning()
                val count = file.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw EOFException("Saved progress could not be read.")
                digest.update(buffer, 0, count)
                remaining -= count
            }
            writeFrame(output, JSONObject().put("Offset", offset).toString())
            onPhase(if (offset > 0) "Resuming transfer…" else "Receiving…")
            onProgress(offset, size)
            var position = offset
            try {
                while (position < size) {
                    checkRunning()
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - position).toInt())
                    if (count < 0) throw EOFException("Sender disconnected.")
                    file.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    position += count
                    onProgress(position, size)
                }
                onPhase("Verifying file…")
                if (!MessageDigest.isEqual(digest.digest(), expected)) {
                    file.setLength(0)
                    throw IOException("File verification failed. Please send again.")
                }
            } finally {
                file.fd.sync()
            }
        }
        // An Android app can rename files in private storage. Creating another
        // hard link is restricted on some Android versions and devices.
        Files.move(partial.toPath(), destination.toPath())
        writeFrame(output, "\"Stored\"")
        return destination
    }

    private fun configure(socket: SSLSocket) {
        socket.enabledProtocols = arrayOf("TLSv1.3")
        socket.soTimeout = 120_000
        socket.tcpNoDelay = true
        checkRunning()
    }

    private fun hashFile(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(BUFFER_SIZE).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                checkRunning()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private fun checkRunning() {
        if (cancelled) throw IOException("Transfer cancelled.")
    }

    private data class Invite(val host: String, val port: Int, val pin: ByteArray, val token: ByteArray)

    private fun parseInvitation(value: String): Invite {
        val input = value.trim()
        require(input.length <= 256 && input.startsWith("dropbox-v1://")) { "Paste a complete invitation." }
        val parts = input.removePrefix("dropbox-v1://").split('/')
        require(parts.size == 3) { "Invalid invitation." }
        val authority = parts[0]
        val host: String
        val port: Int
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            require(end > 0 && authority.getOrNull(end + 1) == ':') { "Invalid receiver address." }
            host = authority.substring(1, end)
            port = authority.substring(end + 2).toInt()
            require(host.contains(':') && host.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' }) {
                "Invalid receiver address."
            }
        } else {
            val fields = authority.split(':')
            require(fields.size == 2) { "Invalid receiver address." }
            host = fields[0]
            require(host.split('.').let { octets ->
                octets.size == 4 && octets.all {
                    val number = it.toIntOrNull()
                    it.isNotEmpty() && it.all(Char::isDigit) && number != null && number in 0..255
                }
            }) { "Use the numeric receiver address from its invitation." }
            port = fields[1].toInt()
        }
        val address = InetAddress.getByName(host)
        require(port in 1..65535 && !address.isAnyLocalAddress && !address.isMulticastAddress
            && host != "255.255.255.255") { "Invalid receiver address." }
        return Invite(host, port, unhex(parts[1]), unhex(parts[2]))
    }

    companion object {
        private val MAGIC = byteArrayOf(68, 82, 79, 80, 66, 79, 88, 1)
        private const val BUFFER_SIZE = 256 * 1024
        private const val RECEIVE_LOCK = ".pitlane-receive.lock"

        fun connections(): List<Pair<String, String>> {
            val result = mutableListOf<Pair<String, String>>()
            for (network in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp || network.isLoopback) continue
                val name = network.name.lowercase(Locale.ROOT)
                if (listOf("rmnet", "ccmni", "pdp", "v4-", "tun", "dummy", "sit", "ip6tnl")
                        .any { name.startsWith(it) }) continue
                for (address in Collections.list(network.inetAddresses)) {
                    if (address.address.size == 4 && !address.isLoopbackAddress
                        && !address.isAnyLocalAddress && !address.isMulticastAddress) {
                        address.hostAddress?.let { result.add(it to name) }
                    }
                }
            }
            return result.sortedWith(compareBy<Pair<String, String>> {
                if (it.second.startsWith("wlan") || it.second.startsWith("eth")) 0 else 1
            }.thenBy { it.first }).distinctBy { it.first }
        }
        fun addresses(): List<String> = connections().map { it.first }

        private fun validateName(name: String) {
            require(name.isNotEmpty() && name.toByteArray(Charsets.UTF_8).size <= 240
                && !name.startsWith(' ') && !name.endsWith(' ') && !name.endsWith('.')
                && !name.equals(".dropbox-partials", ignoreCase = true)
                && !name.equals(RECEIVE_LOCK, ignoreCase = true)
                && name.none { it.isISOControl() || it in "/\\:*?\"<>|"
                    || it == '\u061c' || it in '\u200e'..'\u200f'
                    || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' }) {
                "This filename is not supported. Rename it and try again."
            }
            val stem = name.substringBefore('.').trimEnd(' ').uppercase(Locale.ROOT)
            require(stem !in setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$")
                && !Regex("^(COM|LPT)[0-9¹²³]$").matches(stem)) { "This filename is reserved." }
        }

        private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
        private fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun unhex(text: String): ByteArray {
            require(Regex("^[a-fA-F0-9]{64}$").matches(text)) { "Invalid invitation or file hash." }
            return ByteArray(32) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        private fun writeFrame(output: DataOutputStream, json: String) {
            val data = json.toByteArray(Charsets.UTF_8)
            require(data.size in 1..4096) { "Control message is too large." }
            output.writeInt(data.size)
            output.write(data)
            output.flush()
        }

        private fun readFrame(input: DataInputStream): Any {
            val size = input.readInt()
            require(size in 1..4096) { "Invalid control message." }
            val bytes = ByteArray(size)
            input.readFully(bytes)
            return JSONTokener(bytes.toString(Charsets.UTF_8)).nextValue()
        }

        private fun receiverIdentity(): Pair<SSLContext, X509Certificate> {
            val provider = BouncyCastleProvider()
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val key = generator.generateKeyPair()
            val subject = X500Name("CN=dropbox.local")
            val now = System.currentTimeMillis()
            val builder = JcaX509v3CertificateBuilder(
                subject, BigInteger(128, SecureRandom()).abs().add(BigInteger.ONE),
                Date(now - 60_000), Date(now + 24 * 60 * 60 * 1000), subject, key.public
            )
            val signer = JcaContentSignerBuilder("SHA256withECDSA").setProvider(provider).build(key.private)
            val certificate = JcaX509CertificateConverter().setProvider(provider).getCertificate(builder.build(signer))
            val store = KeyStore.getInstance(KeyStore.getDefaultType())
            val password = CharArray(32) { ('a'.code + SecureRandom().nextInt(26)).toChar() }
            store.load(null, password)
            store.setKeyEntry("receiver", key.private, password, arrayOf(certificate))
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            managers.init(store, password)
            val context = SSLContext.getInstance("TLS")
            context.init(managers.keyManagers, null, SecureRandom())
            password.fill('\u0000')
            return context to certificate
        }
    }
}
