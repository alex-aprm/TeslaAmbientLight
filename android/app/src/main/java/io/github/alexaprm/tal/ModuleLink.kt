package io.github.alexaprm.tal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ModuleException(message: String, val status: Int = -1) : Exception(message)

class Response(val status: Int, val payload: ByteArray)

/**
 * A connection to one module, independent of the transport underneath:
 * [TalConnection] is the Bluetooth one. This class holds everything that is
 * protocol rather than radio: sign-in, encrypted values, the update transfer.
 */
abstract class ModuleLink {
    abstract val isConnected: Boolean
    abstract suspend fun connect()
    abstract fun close()

    /** Sends [request] on the command characteristic and returns the matching answer `[op][seq][status][payload]`. */
    protected abstract suspend fun transact(op: Int, seq: Int, request: ByteArray, timeoutMs: Long): ByteArray

    /** Largest firmware packet the transport takes. */
    protected abstract val chunkSize: Int
    protected abstract suspend fun sendData(chunk: ByteArray)
    protected abstract fun discardAcks()

    /** The next OTA acknowledgement `[op][0][status][offset u32]`, null on timeout. */
    protected abstract suspend fun receiveAck(timeoutMs: Long): ByteArray?

    private val lock = Mutex()
    private var seq = 0

    /** Set by [readInfo]; its nonce is needed to sign in and to encrypt passwords. */
    var info: ModuleInfo? = null
        private set

    /** The password this connection signed in with. */
    var password: String = Protocol.DEFAULT_PASSWORD
        private set

    /** Sends a command and returns the module's answer, whatever its status. */
    suspend fun exchange(op: Int, payload: ByteArray = ByteArray(0), timeoutMs: Long = 6_000, encrypted: Boolean = false): Response =
        lock.withLock {
            val s = (seq++) and 0xFF
            val body = if (encrypted) {
                val nonce = info?.nonce ?: throw ModuleException("Not signed in to the module")
                Protocol.encrypt(password, nonce, op, s, payload)
            } else payload
            val answer = transact(op, s, Protocol.request(op, s, body), timeoutMs)
            Response(Protocol.u8(answer, 2), answer.copyOfRange(3, answer.size))
        }

    /** Like [exchange], but anything other than OK is an error. */
    suspend fun request(op: Int, payload: ByteArray = ByteArray(0), timeoutMs: Long = 6_000, encrypted: Boolean = false): ByteArray {
        val r = exchange(op, payload, timeoutMs, encrypted)
        if (r.status != Protocol.ST_OK) throw ModuleException(Protocol.statusText(r.status).replaceFirstChar { it.uppercase() }, r.status)
        return r.payload
    }

    suspend fun readInfo(): ModuleInfo = ModuleInfo.parse(request(Protocol.OP_INFO)).also { info = it }

    /** Returns false if the password is wrong. */
    suspend fun authenticate(password: String): Boolean {
        val i = readInfo()
        if (i.protocol != Protocol.VERSION) throw ModuleException("The module speaks protocol ${i.protocol}; update the app")
        val r = exchange(Protocol.OP_AUTH, Protocol.authProof(password, i.nonce))
        if (r.status == Protocol.ST_UNAUTHORIZED) return false
        if (r.status != Protocol.ST_OK) throw ModuleException(Protocol.statusText(r.status), r.status)
        this.password = password
        return true
    }

    suspend fun setWifi(ssid: String, wifiPassword: String) {
        request(Protocol.OP_SET_WIFI, Protocol.wifiPayload(ssid, wifiPassword), encrypted = true)
    }

    suspend fun setPassword(newPassword: String) {
        request(Protocol.OP_SET_PASSWORD, Protocol.passwordPayload(newPassword), encrypted = true)
        password = newPassword
    }

    /**
     * Sends a firmware image. The module acknowledges every window; nothing is
     * sent ahead of an acknowledgement, so no byte can be lost unnoticed.
     */
    suspend fun sendFirmware(image: ByteArray, onProgress: (Float) -> Unit) {
        val begin = exchange(Protocol.OP_OTA_BEGIN, Protocol.le32(image.size) + Protocol.md5(image), timeoutMs = 20_000)
        if (begin.status != Protocol.ST_OK)
            throw ModuleException(
                if (begin.status == Protocol.ST_FAILED) "The module could not start the update: the image does not fit its flash"
                else Protocol.statusText(begin.status).replaceFirstChar { it.uppercase() },
                begin.status,
            )
        val window = if (begin.payload.size >= 2) Protocol.u16(begin.payload, 0) else 4096
        lock.withLock {
            discardAcks()
            var sent = 0
            while (sent < image.size) {
                val end = minOf(sent + window, image.size)
                while (sent < end) {
                    val n = minOf(chunkSize, end - sent)
                    sendData(image.copyOfRange(sent, sent + n))
                    sent += n
                }
                val ack = receiveAck(20_000)
                    ?: throw ModuleException("The module stopped acknowledging the update at ${sent * 100L / image.size} %")
                val offset = if (ack.size >= 7) Protocol.u32(ack, 3).toInt() else -1
                if (Protocol.u8(ack, 2) != Protocol.ST_OK)
                    throw ModuleException(
                        if (offset == 0) "The module refused the image: it is not built for its chip"
                        else "The module could not write the update to flash"
                    )
                if (offset != sent) throw ModuleException("Update out of step: sent $sent bytes, the module has $offset")
                onProgress(sent.toFloat() / image.size)
            }
        }
        val end = exchange(Protocol.OP_OTA_END, timeoutMs = 30_000)
        if (end.status != Protocol.ST_OK)
            throw ModuleException("The module rejected the update: checksum or image verification failed")
    }
}
