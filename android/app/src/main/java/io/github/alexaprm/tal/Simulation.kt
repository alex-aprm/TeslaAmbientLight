package io.github.alexaprm.tal

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * A module simulated in software. It answers the protocol the way
 * BleConfig.cpp does, so the app's logic can be tested without a car, and the
 * app can be shown in demo mode.
 */
class FakeModule(
    val address: String,
    var role: Role,
    var version: Version,
    val chip: Chip,
    var password: String = Protocol.DEFAULT_PASSWORD,
    val otaMax: Int = 0x140000,
) {
    var ssid = "T3LIGHT"
    var wifiPassword = "12345678"
    var config = CarConfig()
    var board = 0
    var nonce = ByteArray(16)
    var authed = false
    var rebootPending = false
    var identified = 0
    var welcomeReplays = 0
    private var failures = 0

    private var otaOn = false
    private var otaSize = 0
    private var otaMd5 = ByteArray(0)
    private var otaExpect = 0
    private var otaImage = ByteArray(0)
    private var otaWindow = ByteArray(0)
    private val acks = ArrayDeque<ByteArray>()

    val name get() = "TAL-${role.short}-$version-${chip.code}-${address.takeLast(5).replace(":", "")}"

    fun connect() {
        nonce = Random.nextBytes(16)
        authed = false
        failures = 0
        otaOn = false
    }

    fun takeAck(): ByteArray? = acks.removeFirstOrNull()

    private fun answer(request: ByteArray, status: Int, payload: ByteArray = ByteArray(0)) =
        byteArrayOf(request[0], request[1], status.toByte()) + payload

    fun command(request: ByteArray): ByteArray {
        val op = Protocol.u8(request, 0)
        val seq = Protocol.u8(request, 1)
        val p = request.copyOfRange(2, request.size)
        if (op == Protocol.OP_INFO) return answer(request, Protocol.ST_OK, infoBytes())
        if (op == Protocol.OP_AUTH) {
            return if (p.contentEquals(Protocol.authProof(password, nonce))) {
                authed = true
                answer(request, Protocol.ST_OK)
            } else {
                failures++
                answer(request, Protocol.ST_UNAUTHORIZED)
            }
        }
        if (!authed) return answer(request, Protocol.ST_UNAUTHORIZED)
        val master = role == Role.MASTER
        return when (op) {
            Protocol.OP_GET_CONFIG -> answer(request, Protocol.ST_OK, config.encode())
            Protocol.OP_SET_CONFIG -> when {
                !master -> answer(request, Protocol.ST_NOT_SUPPORTED)
                p.size < 11 -> answer(request, Protocol.ST_BAD_ARGUMENT)
                else -> {
                    config = CarConfig.parse(p.copyOfRange(1, p.size))
                    answer(request, Protocol.ST_OK)
                }
            }
            Protocol.OP_SET_ROLE ->
                if (p.isEmpty() || Protocol.u8(p, 0) > 4) answer(request, Protocol.ST_BAD_ARGUMENT)
                else {
                    role = Role.of(Protocol.u8(p, 0))
                    answer(request, Protocol.ST_OK)
                }
            Protocol.OP_SET_WIFI -> {
                val d = Protocol.encrypt(password, nonce, op, seq, p)
                val ssidLen = if (d.isNotEmpty()) Protocol.u8(d, 0) else 0
                if (d.size < 2 || ssidLen !in 1..32 || ssidLen + 2 > d.size) return answer(request, Protocol.ST_BAD_ARGUMENT)
                val passLen = Protocol.u8(d, 1 + ssidLen)
                if (ssidLen + passLen + 2 != d.size || passLen !in 8..63) return answer(request, Protocol.ST_BAD_ARGUMENT)
                ssid = String(d, 1, ssidLen)
                wifiPassword = String(d, 2 + ssidLen, passLen)
                answer(request, Protocol.ST_OK)
            }
            Protocol.OP_SET_PASSWORD -> {
                val d = Protocol.encrypt(password, nonce, op, seq, p)
                if (d.size < 2 || Protocol.u8(d, 0) !in 8..63 || Protocol.u8(d, 0) + 1 != d.size) return answer(request, Protocol.ST_BAD_ARGUMENT)
                password = String(d, 1, d.size - 1)
                answer(request, Protocol.ST_OK)
            }
            Protocol.OP_SET_BOARD ->
                if (p.isEmpty() || Protocol.u8(p, 0) > 1) answer(request, Protocol.ST_BAD_ARGUMENT)
                else {
                    board = Protocol.u8(p, 0)
                    answer(request, Protocol.ST_OK)
                }
            Protocol.OP_REBOOT -> {
                rebootPending = true
                answer(request, Protocol.ST_OK)
            }
            Protocol.OP_IDENTIFY -> {
                identified++
                answer(request, Protocol.ST_OK)
            }
            Protocol.OP_STATE -> answer(request, Protocol.ST_OK, stateBytes())
            Protocol.OP_TEST ->
                if (!master) answer(request, Protocol.ST_NOT_SUPPORTED)
                else answer(request, Protocol.ST_OK)
            Protocol.OP_BLINK_ALL ->
                if (!master) answer(request, Protocol.ST_NOT_SUPPORTED)
                else answer(request, Protocol.ST_OK)
            Protocol.OP_REPLAY_WELCOME ->
                if (!master) answer(request, Protocol.ST_NOT_SUPPORTED)
                else {
                    welcomeReplays++
                    answer(request, Protocol.ST_OK)
                }
            Protocol.OP_FACTORY_RESET -> {
                role = Role.UNASSIGNED
                password = Protocol.DEFAULT_PASSWORD
                config = CarConfig()
                rebootPending = true
                answer(request, Protocol.ST_OK)
            }
            Protocol.OP_OTA_BEGIN -> {
                if (p.size < 20) return answer(request, Protocol.ST_BAD_ARGUMENT)
                val size = Protocol.u32(p, 0).toInt()
                if (size < 1024 || size > otaMax) return answer(request, Protocol.ST_FAILED, byteArrayOf(4))
                otaSize = size
                otaMd5 = p.copyOfRange(4, 20)
                otaImage = ByteArray(0)
                otaWindow = ByteArray(0)
                otaExpect = minOf(size, WINDOW)
                otaOn = true
                acks.clear()
                answer(request, Protocol.ST_OK, byteArrayOf(WINDOW.toByte(), (WINDOW shr 8).toByte()))
            }
            Protocol.OP_OTA_END -> {
                val complete = otaOn && otaImage.size == otaSize
                otaOn = false
                if (!complete) return answer(request, Protocol.ST_BAD_ARGUMENT)
                if (!Protocol.md5(otaImage).contentEquals(otaMd5)) return answer(request, Protocol.ST_FAILED, byteArrayOf(7))
                versionOf(otaImage)?.let { version = it }
                rebootPending = true
                answer(request, Protocol.ST_OK)
            }
            Protocol.OP_OTA_ABORT -> {
                otaOn = false
                answer(request, Protocol.ST_OK)
            }
            else -> answer(request, Protocol.ST_NOT_SUPPORTED)
        }
    }

    /** A packet on the data characteristic. */
    fun data(chunk: ByteArray) {
        if (!otaOn) return
        if (otaWindow.size + chunk.size > otaExpect) return otaFail()
        otaWindow += chunk
        if (otaWindow.size < otaExpect) return
        if (otaImage.isEmpty() && (Protocol.u8(otaWindow, 0) != 0xE9 || Protocol.u16(otaWindow, 12) != chip.imageChipId)) return otaFail()
        otaImage += otaWindow
        otaWindow = ByteArray(0)
        otaExpect = minOf(otaSize - otaImage.size, WINDOW)
        acks += byteArrayOf(Protocol.OP_OTA_ACK.toByte(), 0, Protocol.ST_OK.toByte()) + Protocol.le32(otaImage.size)
    }

    private fun otaFail() {
        otaOn = false
        acks += byteArrayOf(Protocol.OP_OTA_ACK.toByte(), 0, Protocol.ST_FAILED.toByte()) + Protocol.le32(otaImage.size)
    }

    private fun infoBytes(): ByteArray {
        val b = ByteArray(ModuleInfo.SIZE)
        val master = role == Role.MASTER
        b[0] = Protocol.VERSION.toByte()
        b[1] = role.id.toByte()
        b[2] = chip.id.toByte()
        b[3] = ((if (authed) 1 else 0) or 2 or (if (password == Protocol.DEFAULT_PASSWORD) 4 else 0) or (if (otaOn) 8 else 0)).toByte()
        b[4] = version.major.toByte(); b[5] = version.minor.toByte(); b[6] = version.patch.toByte()
        b[7] = 1
        Protocol.le32(4321).copyInto(b, 8)
        Protocol.le32(148_000).copyInto(b, 12)
        Protocol.le32(121_000).copyInto(b, 16)
        if (master) b[22] = 4 else {
            b[20] = (-58).toByte()
            b[21] = 1
        }
        b[23] = board.toByte()
        byteArrayOf(192.toByte(), 168.toByte(), 4, (if (master) 1 else 10 + role.id).toByte()).copyInto(b, 24)
        address.split(":").map { it.toInt(16).toByte() }.toByteArray().copyInto(b, 28)
        nonce.copyInto(b, 34)
        Protocol.le32(otaMax).copyInto(b, 50)
        Protocol.le32(12).copyInto(b, 54)
        Protocol.le32(98_765).copyInto(b, 58)
        return b
    }

    private fun stateBytes(): ByteArray {
        val master = role == Role.MASTER
        val b = ByteArray(if (master) 30 else 8)
        b[0] = 200.toByte()
        for (i in 1..4) b[i] = 4
        b[5] = 3; b[6] = 1; b[7] = if (master) 1 else 0
        if (master) {
            b[8] = 0b1000_0011.toByte(); b[9] = 0b0000_1100
            b[10] = 1; b[11] = 180.toByte()
            Protocol.le32(51_234).copyInto(b, 14)
            Protocol.le32(20_456).copyInto(b, 18)
            Protocol.le32(8).copyInto(b, 22)
            Protocol.le32(15).copyInto(b, 26)
        }
        return b
    }

    companion object {
        const val WINDOW = 8192
        private const val MARKER = "TALVER:"

        /** A stand-in firmware image: a valid header for [chip], the version in clear text, then noise. */
        fun image(chip: Chip, version: Version, size: Int = 300_000): ByteArray {
            val b = Random(version.hashCode() + chip.id).nextBytes(size)
            b[0] = 0xE9.toByte()
            b[12] = chip.imageChipId.toByte()
            b[13] = 0
            "$MARKER$version\u0000".toByteArray().copyInto(b, 32)
            return b
        }

        fun versionOf(image: ByteArray): Version? {
            val text = String(image, 32, 24, Charsets.ISO_8859_1)
            if (!text.startsWith(MARKER)) return null
            return Version.parse(text.removePrefix(MARKER).substringBefore('\u0000'))
        }
    }
}

/** A [ModuleLink] to a [FakeModule]. */
class FakeLink(private val module: FakeModule, private val pace: Long = 0, private val onReboot: (FakeModule) -> Unit = {}) : ModuleLink() {
    override var isConnected = false
        private set

    /** Test hook: return false to lose a data packet on the way. */
    var deliver: (ByteArray) -> Boolean = { true }

    override suspend fun connect() {
        if (pace > 0) delay(pace * 20)
        module.connect()
        isConnected = true
    }

    override fun close() {
        isConnected = false
    }

    override suspend fun transact(op: Int, seq: Int, request: ByteArray, timeoutMs: Long): ByteArray {
        if (!isConnected) throw ModuleException("Not connected")
        if (pace > 0) delay(pace * 2)
        val answer = module.command(request)
        if (module.rebootPending) {
            module.rebootPending = false
            isConnected = false
            onReboot(module)
        }
        return answer
    }

    override val chunkSize = 244

    override suspend fun sendData(chunk: ByteArray) {
        if (!isConnected) throw ModuleException("Bluetooth connection lost")
        if (pace > 0 && Random.nextInt(8) == 0) delay(pace)
        if (deliver(chunk)) module.data(chunk)
    }

    override fun discardAcks() {
        while (module.takeAck() != null) Unit
    }

    override suspend fun receiveAck(timeoutMs: Long): ByteArray? = module.takeAck()
}

/** Where the modules in range come from: a Bluetooth scan, or the demo. */
interface ModuleSource {
    val modules: StateFlow<Map<String, FoundModule>>
    val error: StateFlow<String?>
    val bluetoothOn: Boolean
    fun start()
    fun stop()
    fun prune(maxAgeMs: Long, keep: Set<String>)
}

/** Demo mode: a simulated car, so the app can be explored without one. */
class DemoSource : ModuleSource {
    private val scope = CoroutineScope(Dispatchers.Main)
    val fakes = listOf(
        FakeModule("C4:DE:E2:10:4A:01", Role.MASTER, Version(2, 0, 0), Chip.ESP32S3, otaMax = 0x1E0000),
        FakeModule("C4:DE:E2:10:5B:12", Role.FRONT_LEFT, Version(2, 0, 0), Chip.ESP32S3),
        FakeModule("C4:DE:E2:10:6C:23", Role.FRONT_RIGHT, Version(2, 0, 0), Chip.ESP32, otaMax = 0x1E0000),
        FakeModule("C4:DE:E2:10:7D:34", Role.REAR_LEFT, Version(2, 1, 0), Chip.ESP32, otaMax = 0x1E0000),
        FakeModule("C4:DE:E2:10:8E:45", Role.UNASSIGNED, Version(2, 0, 0), Chip.ESP32C3),
    ).associateBy { it.address }

    private val _modules = MutableStateFlow(fakes.values.associate { it.address to found(it) })
    override val modules: StateFlow<Map<String, FoundModule>> = _modules
    override val error = MutableStateFlow<String?>(null)
    override val bluetoothOn = true

    // No ESP32-C3 image, like a real release: the C3 module is left alone.
    val firmware = FirmwareSet(Version(2, 1, 0), "demo", setOf(Chip.ESP32, Chip.ESP32S3)) { chip ->
        if (chip == Chip.ESP32C3) null else FirmwareImage(FakeModule.image(chip, Version(2, 1, 0)), Version(2, 1, 0), "demo")
    }

    private fun found(m: FakeModule) =
        FoundModule(m.address, null, m.name, Advertised.parse(m.name), -52 - m.role.id.coerceAtMost(5) * 6, SystemClock.elapsedRealtime())

    fun link(address: String): ModuleLink = FakeLink(fakes.getValue(address), pace = 15) { module ->
        // A restarting module is gone for a moment, then advertises again.
        scope.launch {
            delay(3_500)
            _modules.value = _modules.value + (module.address to found(module))
        }
    }

    override fun start() = Unit
    override fun stop() = Unit
    override fun prune(maxAgeMs: Long, keep: Set<String>) = Unit
}
