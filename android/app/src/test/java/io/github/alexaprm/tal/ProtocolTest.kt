package io.github.alexaprm.tal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun hmacMatchesRfc4231() {
        // RFC 4231 test case 2: what mbedtls computes on the module.
        val mac = Protocol.hmac("Jefe", "what do ya want for nothing?".toByteArray())
        assertArrayEquals(hex("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"), mac)
    }

    @Test
    fun encryptionIsItsOwnInverseAndDependsOnTheRequest() {
        val nonce = ByteArray(16) { it.toByte() }
        val plain = Protocol.wifiPayload("My car", "a long wifi password that spans more than one block")
        val sealed = Protocol.encrypt("secret-1", nonce, Protocol.OP_SET_WIFI, 7, plain)
        assertFalse(sealed.contentEquals(plain))
        assertArrayEquals(plain, Protocol.encrypt("secret-1", nonce, Protocol.OP_SET_WIFI, 7, sealed))
        assertFalse(sealed.contentEquals(Protocol.encrypt("secret-1", nonce, Protocol.OP_SET_WIFI, 8, plain)))
        assertFalse(sealed.contentEquals(Protocol.encrypt("secret-1", nonce, Protocol.OP_SET_PASSWORD, 7, plain)))
    }

    @Test
    fun wifiPayloadLayout() {
        val p = Protocol.wifiPayload("ab", "12345678")
        assertArrayEquals(byteArrayOf(2, 'a'.code.toByte(), 'b'.code.toByte(), 8) + "12345678".toByteArray(), p)
    }

    @Test(expected = IllegalArgumentException::class)
    fun shortWifiPasswordIsRejected() {
        Protocol.wifiPayload("ab", "1234567")
    }

    @Test
    fun advertisedName() {
        val a = Advertised.parse("TAL-FR-2.0.1-S3-A1B2")!!
        assertEquals(Role.FRONT_RIGHT, a.role)
        assertEquals(Version(2, 0, 1), a.version)
        assertEquals(Chip.ESP32S3, a.chip)
        assertEquals(Chip.ESP32, Advertised.parse("TAL-NEW-2.0.0-32-00FF")!!.chip)
        assertEquals(Role.UNASSIGNED, Advertised.parse("TAL-NEW-2.0.0-32-00FF")!!.role)
        assertEquals(Role.MASTER, Advertised.parse("TAL-M-10.2.33-S3-00FF")!!.role)
        assertNull(Advertised.parse("TAL-FR-2.0.1-A1B2"))
        assertNull(Advertised.parse("Some headphones"))
        assertNull(Advertised.parse(null))
    }

    @Test
    fun versionsCompare() {
        assertTrue(Version.parse("v2.0.10")!! > Version.parse("2.0.9")!!)
        assertTrue(Version(2, 1, 0) > Version(2, 0, 99))
        assertNull(Version.parse("latest"))
    }

    @Test
    fun moduleInfoLayout() {
        val b = ByteArray(ModuleInfo.SIZE)
        b[0] = 1; b[1] = 2; b[2] = 2; b[3] = 0b0111
        b[4] = 2; b[5] = 3; b[6] = 4; b[7] = 9
        Protocol.le32(3725).copyInto(b, 8)
        Protocol.le32(150_000).copyInto(b, 12)
        Protocol.le32(90_000).copyInto(b, 16)
        b[20] = (-67).toByte(); b[21] = 1; b[23] = 1
        byteArrayOf(192.toByte(), 168.toByte(), 4, 12).copyInto(b, 24)
        hex("a0b1c2d3e4f5").copyInto(b, 28)
        ByteArray(16) { (it + 1).toByte() }.copyInto(b, 34)
        Protocol.le32(0x1E0000).copyInto(b, 50)
        Protocol.le32(-1).copyInto(b, 54)
        Protocol.le32(42).copyInto(b, 58)
        val i = ModuleInfo.parse(b)
        assertEquals(Role.FRONT_LEFT, i.role)
        assertEquals(Chip.ESP32C3, i.chip)
        assertTrue(i.authed && i.wifiUp && i.defaultPassword && !i.otaActive)
        assertEquals(Version(2, 3, 4), i.version)
        assertEquals(9, i.resetReason)
        assertEquals(3725L, i.uptimeSeconds)
        assertEquals(-67, i.rssi)
        assertEquals("192.168.4.12", i.ip)
        assertEquals("A0:B1:C2:D3:E4:F5", i.mac)
        assertEquals(1, i.nonce[0].toInt())
        assertEquals(0x1E0000L, i.otaMaxSize)
        assertNull(i.lastPacketAgeMs)
        assertEquals(42L, i.packets)
    }

    @Test
    fun testStateLayout() {
        // Must match Car::applyTest() in the firmware.
        val b = TestState(
            displayOn = true, turnRight = true, blindSpotLeft = true, handsOn = 2, gear = 4, brightness = 200,
            doorOpen = listOf(false, true, false, false), beltUnbuckled = listOf(true, false, false, true),
        ).encode()
        assertEquals(listOf(1 or 4 or 8, 2, 4, 200, 2, 9), b.map { it.toInt() and 0xFF })
    }

    @Test
    fun carConfigRoundTripAndDefaults() {
        val c = CarConfig(
            welcome = 5, brightnessScale = 128, colorStart = Rgb(1, 2, 3), colorEnd = Rgb(250, 251, 252),
            leds = listOf(140, 138, 98, 101, 21, 60), trim = listOf(50, 100, 120, 200, 0, 99, 101, 150),
        )
            .with(Feature.RIGHT_HAND_DRIVE, true).with(Feature.BELT_ALERT, false)
        assertEquals(c, CarConfig.parse(c.encode()))
        assertEquals(CarConfig.SIZE, c.encode().size)
        // Firmware 2.0 answers without counts and corrections: defaults.
        val old = CarConfig.parse(c.encode().copyOf(CarConfig.OLD_SIZE))
        assertEquals(CarConfig.DEFAULT_LEDS, old.leds)
        assertEquals(List(8) { 100 }, old.trim)
        // The firmware's FEATURES_DEFAULT: everything except right-hand drive.
        assertEquals(0x17FF, Feature.DEFAULT)
        assertFalse(CarConfig().has(Feature.RIGHT_HAND_DRIVE))
        assertTrue(CarConfig().has(Feature.PARK_BOOST))
    }

    @Test
    fun masterStateLayout() {
        val b = ByteArray(30)
        b[0] = 200.toByte(); b[1] = 4; b[2] = 5; b[3] = 4; b[4] = 15; b[5] = 3; b[6] = 1; b[7] = 1
        b[8] = 0b0000_0111; b[9] = 0b0000_1100
        b[10] = 4; b[11] = 99; b[12] = 0b0101; b[13] = 0b0010
        Protocol.le32(1000).copyInto(b, 14)
        Protocol.le32(-1).copyInto(b, 26)
        val s = LightState.parse(b)
        assertEquals(listOf(4, 5, 4, 15), s.doorStates)
        val car = s.car!!
        assertTrue(car.displayOn && car.ambientLight && car.turningLeft && !car.turningRight)
        assertTrue(car.vehicleBusOk && car.chassisBusOk)
        assertEquals("Drive", car.gearText)
        assertEquals(listOf(true, false, true, false), car.doorOpen)
        assertEquals(listOf(false, true, false, false), car.beltUnbuckled)
        assertEquals(1000L, car.vehicleFrames)
        assertNull(car.chassisAgeMs)
        assertNull(LightState.parse(b.copyOf(8).also { it[7] = 0 }).car)
    }

    @Test
    fun firmwareImageChip() {
        val image = ByteArray(64)
        image[0] = 0xE9.toByte()
        image[12] = 5
        assertEquals(Chip.ESP32C3, FirmwareImage(image, null, "test").chip)
        image[12] = 9
        assertEquals(Chip.ESP32S3, FirmwareImage(image, null, "test").chip)
        image[0] = 0
        assertFalse(FirmwareImage(image, null, "test").valid)
    }
}
