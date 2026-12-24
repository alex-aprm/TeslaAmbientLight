package io.github.alexaprm.tal

import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The Bluetooth protocol of the modules, the counterpart of BleConfig.cpp in
 * the firmware. Nothing in this file touches Android, so it runs in unit tests.
 */
object Protocol {
    val SERVICE: UUID = UUID.fromString("7a1e0001-5c3b-4f6a-9d2e-4b8c1f0a7e55")
    val COMMAND: UUID = UUID.fromString("7a1e0002-5c3b-4f6a-9d2e-4b8c1f0a7e55")
    val RESPONSE: UUID = UUID.fromString("7a1e0003-5c3b-4f6a-9d2e-4b8c1f0a7e55")
    val DATA: UUID = UUID.fromString("7a1e0004-5c3b-4f6a-9d2e-4b8c1f0a7e55")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val VERSION = 1
    const val DEFAULT_PASSWORD = "12345678"

    const val OP_INFO = 0x01
    const val OP_AUTH = 0x02
    const val OP_GET_CONFIG = 0x03
    const val OP_SET_CONFIG = 0x04
    const val OP_SET_ROLE = 0x05
    const val OP_SET_WIFI = 0x06
    const val OP_SET_PASSWORD = 0x07
    const val OP_REBOOT = 0x08
    const val OP_IDENTIFY = 0x09
    const val OP_STATE = 0x0A
    const val OP_REPLAY_WELCOME = 0x0B
    const val OP_FACTORY_RESET = 0x0C
    const val OP_SET_BOARD = 0x0D
    const val OP_BLINK_ALL = 0x13
    const val OP_TEST = 0x14
    const val OP_OTA_BEGIN = 0x10
    const val OP_OTA_END = 0x11
    const val OP_OTA_ABORT = 0x12
    const val OP_OTA_ACK = 0x90

    const val ST_OK = 0
    const val ST_UNAUTHORIZED = 1
    const val ST_BAD_ARGUMENT = 2
    const val ST_NOT_SUPPORTED = 3
    const val ST_FAILED = 4
    const val ST_BUSY = 5

    fun statusText(status: Int) = when (status) {
        ST_OK -> "OK"
        ST_UNAUTHORIZED -> "wrong password"
        ST_BAD_ARGUMENT -> "the module rejected the value"
        ST_NOT_SUPPORTED -> "not supported by this module"
        ST_FAILED -> "the module reported a failure"
        ST_BUSY -> "the module is busy"
        else -> "error $status"
    }

    fun request(op: Int, seq: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        byteArrayOf(op.toByte(), seq.toByte()) + payload

    fun hmac(password: String, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message)
    }

    /** Proof of knowing the password, without sending it. */
    fun authProof(password: String, nonce: ByteArray): ByteArray = hmac(password, nonce + 'A'.code.toByte())

    /**
     * Wi-Fi and module passwords are XORed with a key stream derived from the
     * current password, the connection's nonce and the request itself.
     */
    fun encrypt(password: String, nonce: ByteArray, op: Int, seq: Int, data: ByteArray): ByteArray {
        val out = data.copyOf()
        var block = ByteArray(0)
        for (i in out.indices) {
            if (i % 32 == 0)
                block = hmac(password, nonce + byteArrayOf('E'.code.toByte(), op.toByte(), seq.toByte(), (i / 32).toByte()))
            out[i] = (out[i].toInt() xor block[i % 32].toInt()).toByte()
        }
        return out
    }

    fun wifiPayload(ssid: String, wifiPassword: String): ByteArray {
        val s = ssid.toByteArray(Charsets.UTF_8)
        val p = wifiPassword.toByteArray(Charsets.UTF_8)
        require(s.size in 1..32) { "The network name must be 1 to 32 bytes long" }
        require(p.size in 8..63) { "The Wi-Fi password must be 8 to 63 characters long" }
        return byteArrayOf(s.size.toByte()) + s + byteArrayOf(p.size.toByte()) + p
    }

    fun passwordPayload(password: String): ByteArray {
        val p = password.toByteArray(Charsets.UTF_8)
        require(p.size in 8..63) { "The password must be 8 to 63 characters long" }
        return byteArrayOf(p.size.toByte()) + p
    }

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)

    fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
    fun u32(b: ByteArray, i: Int): Long =
        u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)

    fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
}

enum class Role(val id: Int, val short: String, val title: String) {
    MASTER(0, "M", "Master"),
    FRONT_RIGHT(1, "FR", "Front right door"),
    FRONT_LEFT(2, "FL", "Front left door"),
    REAR_RIGHT(3, "RR", "Rear right door"),
    REAR_LEFT(4, "RL", "Rear left door"),
    UNASSIGNED(255, "NEW", "New module");

    companion object {
        fun of(id: Int) = entries.firstOrNull { it.id == id } ?: UNASSIGNED
        fun ofShort(short: String) = entries.firstOrNull { it.short == short } ?: UNASSIGNED
        val assignable = listOf(MASTER, FRONT_LEFT, FRONT_RIGHT, REAR_LEFT, REAR_RIGHT)
    }
}

/**
 * The chip of a module. Firmware is built per chip and an image for one does
 * not run on another: [asset] names the image file, [imageChipId] is what its
 * header says, [code] is how a module names its chip when advertising.
 */
enum class Chip(val id: Int, val title: String, val asset: String, val imageChipId: Int, val code: String) {
    ESP32(0, "ESP32 (WROOM)", "esp32", 0, "32"),
    ESP32S3(1, "ESP32-S3", "esp32s3", 9, "S3"),
    ESP32C3(2, "ESP32-C3", "esp32c3", 5, "C3"),
    OTHER(255, "unknown chip", "", -1, "XX");

    companion object {
        fun of(id: Int) = entries.firstOrNull { it.id == id } ?: OTHER
        fun ofCode(code: String) = entries.firstOrNull { it.code == code } ?: OTHER
        fun ofAsset(asset: String) = entries.firstOrNull { it.asset == asset && it != OTHER }
    }
}

data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
    override fun compareTo(other: Version) =
        compareValuesBy(this, other, Version::major, Version::minor, Version::patch)

    override fun toString() = "$major.$minor.$patch"

    companion object {
        /** Accepts "2.0.1" and "v2.0.1". */
        fun parse(text: String): Version? {
            val m = Regex("""v?(\d+)\.(\d+)\.(\d+)""").matchEntire(text.trim()) ?: return null
            return Version(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        }
    }
}

/** What a module says about itself in its Bluetooth name: TAL-FR-2.0.0-S3-A1B2. */
data class Advertised(val role: Role, val version: Version, val chip: Chip, val id: String) {
    companion object {
        private val pattern = Regex("""TAL-(M|FR|FL|RR|RL|NEW)-(\d+)\.(\d+)\.(\d+)-(32|S3|C3|XX)-([0-9A-F]{4})""")
        fun parse(name: String?): Advertised? {
            val m = pattern.matchEntire(name ?: return null) ?: return null
            val g = m.groupValues
            return Advertised(Role.ofShort(g[1]), Version(g[2].toInt(), g[3].toInt(), g[4].toInt()), Chip.ofCode(g[5]), g[6])
        }
    }
}

data class ModuleInfo(
    val protocol: Int,
    val role: Role,
    val chip: Chip,
    val authed: Boolean,
    val wifiUp: Boolean,
    val defaultPassword: Boolean,
    val otaActive: Boolean,
    val version: Version,
    val resetReason: Int,
    val uptimeSeconds: Long,
    val freeHeap: Long,
    val minFreeHeap: Long,
    val rssi: Int,
    val wifiChannel: Int,
    val stations: Int,
    val boardType: Int,
    val ip: String,
    val mac: String,
    val nonce: ByteArray,
    val otaMaxSize: Long,
    /** Milliseconds since the last light packet was sent or received, null if never. */
    val lastPacketAgeMs: Long?,
    val packets: Long,
) {
    val resetReasonText: String
        get() = when (resetReason) {
            1 -> "power on"
            2 -> "external reset"
            3 -> "restart by software"
            4 -> "crash (panic)"
            5, 6, 7 -> "watchdog"
            8 -> "wake from deep sleep"
            9 -> "brownout (supply voltage dropped)"
            10 -> "SDIO"
            else -> "unknown ($resetReason)"
        }

    companion object {
        const val SIZE = 62
        fun parse(b: ByteArray): ModuleInfo {
            require(b.size >= SIZE) { "Module info too short: ${b.size} bytes" }
            val flags = Protocol.u8(b, 3)
            val age = Protocol.u32(b, 54)
            return ModuleInfo(
                protocol = Protocol.u8(b, 0),
                role = Role.of(Protocol.u8(b, 1)),
                chip = Chip.of(Protocol.u8(b, 2)),
                authed = flags and 1 != 0,
                wifiUp = flags and 2 != 0,
                defaultPassword = flags and 4 != 0,
                otaActive = flags and 8 != 0,
                version = Version(Protocol.u8(b, 4), Protocol.u8(b, 5), Protocol.u8(b, 6)),
                resetReason = Protocol.u8(b, 7),
                uptimeSeconds = Protocol.u32(b, 8),
                freeHeap = Protocol.u32(b, 12),
                minFreeHeap = Protocol.u32(b, 16),
                rssi = b[20].toInt(),
                wifiChannel = Protocol.u8(b, 21),
                stations = Protocol.u8(b, 22),
                boardType = Protocol.u8(b, 23),
                ip = (24..27).joinToString(".") { Protocol.u8(b, it).toString() },
                mac = (28..33).joinToString(":") { "%02X".format(Protocol.u8(b, it)) },
                nonce = b.copyOfRange(34, 50),
                otaMaxSize = Protocol.u32(b, 50),
                lastPacketAgeMs = if (age == 0xFFFFFFFFL) null else age,
                packets = Protocol.u32(b, 58),
            )
        }
    }
}

/** A colour of the strip, as sent to the LEDs. */
data class Rgb(val r: Int, val g: Int, val b: Int)

/** Car-wide settings kept on the master. */
data class CarConfig(
    val welcome: Int = Welcome.RANDOM,
    val features: Int = Feature.DEFAULT,
    val brightnessScale: Int = 255,
    val colorStart: Rgb = Rgb(255, 0, 255),
    val colorEnd: Rgb = Rgb(0, 230, 255),
    /** LED count per strip, indexed like the first six [Strip]s: doors FR, FL, RR, RL, mirrors R, L. */
    val leds: List<Int> = DEFAULT_LEDS,
    /** Brightness correction in percent per strip, indexed like [Strip]. */
    val trim: List<Int> = List(Strip.entries.size) { 100 },
) {
    fun has(feature: Feature) = features and feature.bit != 0
    fun with(feature: Feature, on: Boolean) =
        copy(features = if (on) features or feature.bit else features and feature.bit.inv())

    fun encode(): ByteArray = byteArrayOf(
        welcome.toByte(), features.toByte(), (features shr 8).toByte(), brightnessScale.toByte(),
        colorStart.r.toByte(), colorStart.g.toByte(), colorStart.b.toByte(),
        colorEnd.r.toByte(), colorEnd.g.toByte(), colorEnd.b.toByte(),
    ) + ByteArray(leds.size) { leds[it].toByte() } + ByteArray(trim.size) { trim[it].toByte() }

    companion object {
        const val SIZE = 24
        const val OLD_SIZE = 10  // firmware 2.0: no LED counts and corrections
        val DEFAULT_LEDS = listOf(136, 136, 100, 100, 15, 15)
        const val MAX_TRIM = 200

        /** Largest LED count the firmware accepts for strip [i]. */
        fun maxLeds(i: Int) = if (i < 4) 200 else 60
        fun parse(b: ByteArray): CarConfig {
            require(b.size >= OLD_SIZE) { "Configuration too short: ${b.size} bytes" }
            val base = parseBase(b)
            if (b.size < SIZE) return base
            return base.copy(
                leds = (0 until 6).map { Protocol.u8(b, 10 + it) },
                trim = (0 until Strip.entries.size).map { Protocol.u8(b, 16 + it) },
            )
        }

        private fun parseBase(b: ByteArray): CarConfig {
            return CarConfig(
                welcome = Protocol.u8(b, 0),
                features = Protocol.u16(b, 1),
                brightnessScale = Protocol.u8(b, 3),
                colorStart = Rgb(Protocol.u8(b, 4), Protocol.u8(b, 5), Protocol.u8(b, 6)),
                colorEnd = Rgb(Protocol.u8(b, 7), Protocol.u8(b, 8), Protocol.u8(b, 9)),
            )
        }
    }
}

/**
 * A made-up car situation for test mode: the master shows it instead of what
 * the car says, until test mode is switched off or the app disconnects.
 * Doors are indexed like the firmware: front right, front left, rear right, rear left.
 */
data class TestState(
    val displayOn: Boolean = true,
    val turnLeft: Boolean = false,
    val turnRight: Boolean = false,
    val blindSpotLeft: Boolean = false,
    val blindSpotRight: Boolean = false,
    /** 0 none, 1 hands on required, 2 warning, 3 alert. */
    val handsOn: Int = 0,
    /** 1 Park, 2 Reverse, 3 Neutral, 4 Drive. */
    val gear: Int = 1,
    val brightness: Int = 128,
    val doorOpen: List<Boolean> = List(4) { false },
    val beltUnbuckled: List<Boolean> = List(4) { false },
) {
    fun encode(): ByteArray {
        fun bits(v: List<Boolean>) = v.foldIndexed(0) { i, acc, on -> if (on) acc or (1 shl i) else acc }
        val flags = (if (displayOn) 1 else 0) or (if (turnLeft) 2 else 0) or (if (turnRight) 4 else 0) or
            (if (blindSpotLeft) 8 else 0) or (if (blindSpotRight) 16 else 0)
        return byteArrayOf(flags.toByte(), handsOn.toByte(), gear.toByte(), brightness.toByte(), bits(doorOpen).toByte(), bits(beltUnbuckled).toByte())
    }
}

/** The strips whose brightness can be corrected, in the firmware's order. */
enum class Strip(val title: String) {
    DOOR_FR("Front right door"),
    DOOR_FL("Front left door"),
    DOOR_RR("Rear right door"),
    DOOR_RL("Rear left door"),
    MIRROR_R("Right mirror"),
    MIRROR_L("Left mirror"),
    FOOT_L("Left footwell"),
    FOOT_R("Right footwell"),
}

object Welcome {
    const val RANDOM = 255
    val names = listOf(
        255 to "Random — a different one every time",
        0 to "Stock comet",
        1 to "Wipe",
        2 to "Bloom",
        3 to "Collide",
        4 to "Sparkle",
        5 to "Rainbow",
        6 to "Breathe",
        7 to "Scanner",
        8 to "Stack",
        9 to "Heartbeat",
        10 to "Meteor",
    )

    fun name(id: Int) = names.firstOrNull { it.first == id }?.second ?: "Effect $id"
}

enum class Feature(val bit: Int, val title: String, val description: String) {
    TURN_SIGNALS(1 shl 0, "Turn signals", "Amber wipe at the front of the door, in time with the indicator"),
    BLIND_SPOT(1 shl 1, "Blind spot warning", "Door and mirror light up when a car is in the blind spot"),
    AUTOPILOT_ALERTS(1 shl 2, "Autopilot alerts", "\"Hands on the wheel\" stages in the mirrors"),
    BELT_ALERT(1 shl 3, "Seat belt alert", "The door blinks red while its seat is unbuckled in Drive"),
    DOOR_OPEN(1 shl 4, "Open door warning", "An open door turns red, the others dim red"),
    DARK_IN_REVERSE(1 shl 5, "Dark in Reverse", "Everything goes off while reversing"),
    FOOTWELL(1 shl 6, "Footwell lights", "On in Park, off while driving"),
    POCKET_LIGHTS(1 shl 7, "Door pocket lights", ""),
    MIRROR_LIGHTS(1 shl 8, "Mirror indicators", ""),
    NIGHT_LIGHT(1 shl 9, "Night light", "One plain colour from your palette at the lowest display brightness"),
    CAR_AMBIENT_SETTING(1 shl 10, "Follow the car's Ambient Light switch", "Turn off for cars without that setting"),
    RIGHT_HAND_DRIVE(1 shl 11, "Right-hand drive", "The driver sits on the right"),
    PARK_BOOST(1 shl 12, "Brighter when parked", "Raises a low brightness in Park and with a door open");

    companion object {
        const val DEFAULT = 0x1FFF and (1 shl 11).inv()
    }
}

val doorStateNames = listOf(
    "Off (car asleep)", "Door open", "Other door open", "Welcome", "Idle", "Turn signal (lit)", "Turn signal (dark)",
    "Blind spot", "Turn + blind spot (lit)", "Turn + blind spot (dark)", "Hands on required", "Hands on warning",
    "Hands on alert", "Belt alert (lit)", "Belt alert (dark)", "Dark (Reverse)",
)

data class LightState(
    val brightness: Int,
    /** Indexed like the firmware: front right, front left, rear right, rear left. */
    val doorStates: List<Int>,
    val activeWelcome: Int,
    val footwellOn: Boolean,
    val car: CarState?,
) {
    companion object {
        fun parse(b: ByteArray): LightState {
            require(b.size >= 8) { "State too short: ${b.size} bytes" }
            return LightState(
                brightness = Protocol.u8(b, 0),
                doorStates = (1..4).map { Protocol.u8(b, it) },
                activeWelcome = Protocol.u8(b, 5),
                footwellOn = Protocol.u8(b, 6) != 0,
                car = if (Protocol.u8(b, 7) != 0 && b.size >= 30) CarState.parse(b) else null,
            )
        }
    }
}

data class CarState(
    val displayOn: Boolean,
    val ambientLight: Boolean,
    val turningLeft: Boolean,
    val turningRight: Boolean,
    val blindSpotLeft: Boolean,
    val blindSpotRight: Boolean,
    val autosteer: Boolean,
    val handsOn: Boolean,
    val handsOnRequired: Boolean,
    val frunkOpen: Boolean,
    val vehicleBusOk: Boolean,
    val chassisBusOk: Boolean,
    val gear: Int,
    val brightness: Int,
    val doorOpen: List<Boolean>,
    val beltUnbuckled: List<Boolean>,
    val vehicleFrames: Long,
    val chassisFrames: Long,
    val vehicleAgeMs: Long?,
    val chassisAgeMs: Long?,
    /** Input each frame is read from (0 vehicle, 1 chassis, 255 undecided), in [sourceIds] order. Empty before 2.1. */
    val sources: List<Int> = emptyList(),
) {
    val gearText get() = listOf("unknown", "Park", "Reverse", "Neutral", "Drive").getOrElse(gear) { "?" }

    companion object {
        /** Car::requiredIds in the firmware, with what each one carries. */
        val sourceIds = listOf(
            0x3F5 to "lights", 0x102 to "left doors", 0x103 to "right doors", 0x2E1 to "frunk", 0x118 to "gear",
            0x3A1 to "belt chimes", 0x3C2 to "left buckles", 0x3C3 to "right buckles", 0x273 to "ambient switch", 0x399 to "autopilot",
        )

        fun parse(b: ByteArray): CarState {
            val f = Protocol.u16(b, 8)
            fun age(i: Int) = Protocol.u32(b, i).let { if (it == 0xFFFFFFFFL) null else it }
            return CarState(
                displayOn = f and 0x001 != 0,
                ambientLight = f and 0x002 != 0,
                turningLeft = f and 0x004 != 0,
                turningRight = f and 0x008 != 0,
                blindSpotLeft = f and 0x010 != 0,
                blindSpotRight = f and 0x020 != 0,
                autosteer = f and 0x040 != 0,
                handsOn = f and 0x080 != 0,
                handsOnRequired = f and 0x100 != 0,
                frunkOpen = f and 0x200 != 0,
                vehicleBusOk = f and 0x400 != 0,
                chassisBusOk = f and 0x800 != 0,
                gear = Protocol.u8(b, 10),
                brightness = Protocol.u8(b, 11),
                doorOpen = (0..3).map { Protocol.u8(b, 12) and (1 shl it) != 0 },
                beltUnbuckled = (0..3).map { Protocol.u8(b, 13) and (1 shl it) != 0 },
                vehicleFrames = Protocol.u32(b, 14),
                chassisFrames = Protocol.u32(b, 18),
                vehicleAgeMs = age(22),
                chassisAgeMs = age(26),
                sources = if (b.size >= 30 + sourceIds.size) (0 until sourceIds.size).map { Protocol.u8(b, 30 + it) } else emptyList(),
            )
        }
    }
}

/** A firmware image and what its header says. */
class FirmwareImage(val bytes: ByteArray, val version: Version?, val source: String) {
    /** Chip the image was built for, read from the ESP image header. */
    val chip: Chip
        get() {
            if (bytes.size < 24 || Protocol.u8(bytes, 0) != 0xE9) return Chip.OTHER
            val id = Protocol.u16(bytes, 12)
            return Chip.entries.firstOrNull { it.imageChipId == id } ?: Chip.OTHER
        }
    val valid get() = chip != Chip.OTHER
}
