package ir.wificall.app

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.crypto.Mac

/**
 * Authenticated, encrypted local signaling transport.
 * Both devices must enter the same six-digit pairing code.
 */
class LocalSignaling(
    private val onStatus: (String) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onConnected: () -> Unit = {},
    private val pairingCode: () -> String
) {
    companion object {
        const val PORT = 8988
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val PBKDF2_ITERATIONS = 120_000
    }

    private val executor = Executors.newCachedThreadPool()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val active = AtomicBoolean(false)
    private val random = SecureRandom()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var encryptionKey: ByteArray? = null
    @Volatile private var authenticated = false
    val isConnected: Boolean get() = active.get() && authenticated &&
        socket?.let { it.isConnected && !it.isClosed } == true && writer != null

    fun startServer(localAddresses: List<String> = emptyList()) {
        if (!active.compareAndSet(false, true)) return
        executor.execute {
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(PORT))
                serverSocket = server
                onStatus(
                    if (localAddresses.isNotEmpty())
                        "سرور امن آماده است؛ گوشی دوم به همین هات‌اسپات وصل شود. نشانی: " + localAddresses.joinToString() + ":" + PORT
                    else "سرور امن محلی آماده است؛ منتظر گوشی دوم روی درگاه $PORT"
                )
                val client = server.accept()
                socket = client
                prepareConnection(client, isServer = true)
            } catch (error: Exception) {
                if (active.get()) onStatus("اتصال امن برقرار نشد: " + (error.message ?: "خطای شبکه یا کد جفت‌سازی"))
                close()
            }
        }
    }

    fun connect(hostAddress: String) {
        if (!active.compareAndSet(false, true)) return
        executor.execute {
            try {
                val client = Socket()
                client.connect(InetSocketAddress(hostAddress, PORT), CONNECT_TIMEOUT_MS)
                socket = client
                prepareConnection(client, isServer = false)
            } catch (error: Exception) {
                if (active.get()) onStatus("اتصال امن برقرار نشد: " + (error.message ?: "خطای شبکه یا کد جفت‌سازی"))
                close()
            }
        }
    }

    private fun prepareConnection(client: Socket, isServer: Boolean) {
        client.tcpNoDelay = true
        client.soTimeout = 15_000
        val input = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
        val output = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))
        val code = pairingCode()
        require(code.matches(Regex("[0-9]{6}"))) { "کد جفت‌سازی باید شش رقم باشد" }

        val serverNonce: ByteArray
        val clientNonce: ByteArray
        if (isServer) {
            serverNonce = ByteArray(32).also(random::nextBytes)
            output.write("WIFICALL/2 HELLO " + Base64.getEncoder().encodeToString(serverNonce))
            output.newLine()
            output.flush()
            clientNonce = decodeHello(input.readLine())
        } else {
            serverNonce = decodeHello(input.readLine())
            clientNonce = ByteArray(32).also(random::nextBytes)
            output.write("WIFICALL/2 HELLO " + Base64.getEncoder().encodeToString(clientNonce))
            output.newLine()
            output.flush()
        }

        val salt = serverNonce + clientNonce
        val spec = PBEKeySpec(code.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
        val rootKey = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        val aesKey = MessageDigest.getInstance("SHA-256").digest(rootKey + "WIFICALL AES".toByteArray())
        val authKey = MessageDigest.getInstance("SHA-256").digest(rootKey + "WIFICALL AUTH".toByteArray())
        rootKey.fill(0)
        val expectedRole = if (isServer) "client" else "server"
        val localRole = if (isServer) "server" else "client"

        val localProof = authenticationProof(authKey, localRole, serverNonce, clientNonce)
        output.write("WIFICALL/2 AUTH " + Base64.getEncoder().encodeToString(localProof))
        output.newLine()
        output.flush()

        val remoteLine = input.readLine() ?: throw IllegalStateException("پاسخ احراز هویت دریافت نشد")
        val prefix = "WIFICALL/2 AUTH "
        require(remoteLine.startsWith(prefix)) { "پروتکل جفت‌سازی معتبر نیست" }
        val remoteProof = Base64.getDecoder().decode(remoteLine.removePrefix(prefix))
        val expectedProof = authenticationProof(authKey, expectedRole, serverNonce, clientNonce)
        require(MessageDigest.isEqual(remoteProof, expectedProof)) { "کد جفت‌سازی اشتباه است یا دستگاه معتبر نیست" }

        encryptionKey = aesKey
        authenticated = true
        client.soTimeout = 0
        writer = output
        send("WIFICALL/2 SECURE")
        onStatus("اتصال امن و رمزنگاری‌شده برقرار شد")
        onConnected()

        try {
            while (active.get()) {
                val line = input.readLine() ?: break
                val plaintext = decryptLine(line, aesKey)
                if (plaintext != "WIFICALL/2 SECURE") onMessage(plaintext)
            }
            if (active.get()) onStatus("ارتباط امن محلی قطع شد")
        } finally {
            close()
        }
    }

    private fun decodeHello(line: String?): ByteArray {
        val prefix = "WIFICALL/2 HELLO "
        require(line != null && line.startsWith(prefix)) { "پیام آغاز جفت‌سازی معتبر نیست" }
        return Base64.getDecoder().decode(line.removePrefix(prefix)).also {
            require(it.size == 32) { "داده جفت‌سازی نامعتبر است" }
        }
    }

    private fun authenticationProof(key: ByteArray, role: String, serverNonce: ByteArray, clientNonce: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update("WIFICALL/2|$role|".toByteArray())
        mac.update(serverNonce)
        mac.update(clientNonce)
        return mac.doFinal()
    }

    private fun encryptLine(message: String, key: ByteArray): String {
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(message.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + encrypted)
    }

    private fun decryptLine(line: String, key: ByteArray): String {
        val packet = Base64.getDecoder().decode(line)
        require(packet.size > 28) { "بسته رمزنگاری‌شده نامعتبر است" }
        val iv = packet.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(packet.copyOfRange(12, packet.size)), Charsets.UTF_8)
    }

    fun send(message: String) {
        if (message.isBlank()) return
        val output = writer
        val key = encryptionKey
        val sendingSocket = socket
        if (!isConnected || output == null || key == null) {
            onStatus("ابتدا اتصال امن را برقرار کنید")
            return
        }
        sendExecutor.execute {
            try {
                if (!isConnected || socket !== sendingSocket || writer !== output) return@execute
                synchronized(output) {
                    output.write(encryptLine(message.replace("\n", " ").replace("\r", " "), key))
                    output.newLine()
                    output.flush()
                }
            } catch (error: Exception) {
                onStatus("ارسال امن پیام ناموفق بود: " + (error.message ?: "خطای شبکه"))
                close()
            }
        }
    }

    fun close() {
        active.set(false)
        authenticated = false
        encryptionKey?.fill(0)
        encryptionKey = null
        try { socket?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        socket = null
        serverSocket = null
        writer = null
    }

    fun dispose() {
        close()
        executor.shutdownNow()
        sendExecutor.shutdownNow()
    }
}
