package ir.wificall.app

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal newline-delimited local signaling transport.
 * Messages are plaintext and intended only for the current trusted Wi-Fi Direct test network.
 */
class LocalSignaling(
    private val onStatus: (String) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onConnected: () -> Unit = {}
) {
    companion object {
        const val PORT = 8988
        private const val CONNECT_TIMEOUT_MS = 10_000
    }

    private val executor = Executors.newCachedThreadPool()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val active = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var writer: BufferedWriter? = null
    val isConnected: Boolean get() = active.get() && socket?.let { it.isConnected && !it.isClosed } == true && writer != null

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
                        "سرور تماس آماده است. گوشی دوم به همین هات‌اسپات وصل شود و این نشانی را وارد کند: " + localAddresses.joinToString() + ":" + PORT
                    else "کانال محلی آماده است؛ منتظر گوشی دوم روی درگاه " + PORT
                )
                val client = server.accept()
                socket = client
                prepareConnection(client)
            } catch (error: Exception) {
                if (active.get()) onStatus("راه‌اندازی کانال محلی ناموفق بود: " + (error.message ?: "خطای شبکه"))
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
                prepareConnection(client)
            } catch (error: Exception) {
                if (active.get()) onStatus("اتصال کانال محلی ناموفق بود: " + (error.message ?: "خطای شبکه"))
                close()
            }
        }
    }

    private fun prepareConnection(client: Socket) {
        client.tcpNoDelay = true
        writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))
        send("WIFICALL/1 READY")
        onStatus("کانال پیام دوطرفه محلی برقرار شد")
        onConnected()
        executor.execute {
            try {
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                while (active.get()) {
                    val line = reader.readLine() ?: break
                    if (line != "WIFICALL/1 READY") onMessage(line)
                }
                if (active.get()) onStatus("ارتباط پیام محلی قطع شد")
            } catch (error: Exception) {
                if (active.get()) onStatus("خطا در دریافت پیام: " + (error.message ?: "خطای شبکه"))
            } finally {
                close()
            }
        }
    }

    fun send(message: String) {
        if (message.isBlank()) return
        val output = writer ?: run {
            onStatus("هنوز کانال پیام برقرار نشده است")
            return
        }
        val sendingSocket = socket
        sendExecutor.execute {
            try {
                if (!active.get() || sendingSocket == null || socket !== sendingSocket || writer !== output || sendingSocket.isClosed) return@execute
                synchronized(output) {
                    output.write(message.replace("\n", " ").replace("\r", " "))
                    output.newLine()
                    output.flush()
                }
                onStatus("پیام از طریق شبکه محلی ارسال شد")
            } catch (error: Exception) {
                onStatus("ارسال پیام ناموفق بود: " + (error.message ?: "خطای شبکه"))
            }
        }
    }

    fun close() {
        active.set(false)
        try { socket?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        socket = null
        serverSocket = null
        writer = null
    }

    /** Permanently release worker threads when the owning Activity is destroyed. */
    fun dispose() {
        close()
        executor.shutdownNow()
        sendExecutor.shutdownNow()
    }
}
