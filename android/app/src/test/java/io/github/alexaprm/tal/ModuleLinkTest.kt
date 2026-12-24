package io.github.alexaprm.tal

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The app's side of the protocol against a simulated module. */
class ModuleLinkTest {
    private fun door(password: String = Protocol.DEFAULT_PASSWORD) =
        FakeModule("C4:DE:E2:10:5B:12", Role.FRONT_LEFT, Version(2, 0, 0), Chip.ESP32C3, password)

    private fun master() = FakeModule("C4:DE:E2:10:4A:01", Role.MASTER, Version(2, 0, 0), Chip.ESP32S3)

    private suspend fun signedIn(module: FakeModule, password: String = module.password) =
        FakeLink(module).also {
            it.connect()
            assertTrue(it.authenticate(password))
        }

    private suspend fun failure(block: suspend () -> Unit): ModuleException {
        try {
            block()
        } catch (e: ModuleException) {
            return e
        }
        fail("Expected a ModuleException")
        throw IllegalStateException()
    }

    @Test
    fun wrongPasswordIsRefusedAndNothingWorksWithoutSigningIn() = runBlocking {
        val module = door("correct horse")
        val link = FakeLink(module)
        link.connect()
        assertFalse(link.authenticate("12345678"))
        assertEquals(Protocol.ST_UNAUTHORIZED, failure { link.request(Protocol.OP_REBOOT) }.status)
        assertEquals(Protocol.ST_UNAUTHORIZED, link.exchange(Protocol.OP_OTA_BEGIN, ByteArray(20)).status)
        assertTrue(link.authenticate("correct horse"))
        assertTrue(link.readInfo().authed)
    }

    @Test
    fun wifiAndPasswordArriveIntact() = runBlocking {
        val module = door("old password")
        val link = signedIn(module)
        link.setWifi("My Tesla", "wifi password, long enough to need a second key block")
        assertEquals("My Tesla", module.ssid)
        assertEquals("wifi password, long enough to need a second key block", module.wifiPassword)
        link.setPassword("new password")
        assertEquals("new password", module.password)
        // Still signed in, and the next secret is encrypted with the new password.
        link.setWifi("Other", "another one")
        assertEquals("Other", module.ssid)
        // A new connection needs the new password.
        val again = FakeLink(module)
        again.connect()
        assertFalse(again.authenticate("old password"))
        assertTrue(again.authenticate("new password"))
    }

    @Test
    fun carSettingsGoToTheMasterOnly() = runBlocking {
        val config = CarConfig(welcome = 7, brightnessScale = 90, colorStart = Rgb(255, 90, 0), colorEnd = Rgb(255, 0, 140))
            .with(Feature.NIGHT_LIGHT, false)
        val m = master()
        val link = signedIn(m)
        link.request(Protocol.OP_SET_CONFIG, byteArrayOf(1) + config.encode())
        assertEquals(config, m.config)
        assertEquals(config, CarConfig.parse(link.request(Protocol.OP_GET_CONFIG)))
        assertEquals(Protocol.ST_NOT_SUPPORTED, signedIn(door()).exchange(Protocol.OP_SET_CONFIG, byteArrayOf(1) + config.encode()).status)
    }

    @Test
    fun firmwareUpdateDeliversTheWholeImage() = runBlocking {
        val module = door()
        val link = signedIn(module)
        // Not a multiple of the window or of the packet size.
        val image = FakeModule.image(Chip.ESP32C3, Version(2, 1, 0), size = 3 * FakeModule.WINDOW + 1234)
        val progress = mutableListOf<Float>()
        link.sendFirmware(image) { progress += it }
        assertEquals(Version(2, 1, 0), module.version)
        assertEquals(4, progress.size)
        assertEquals(1f, progress.last())
        assertFalse("the module restarts after an update", link.isConnected)
    }

    @Test
    fun imageForAnotherChipIsRefusedBeforeAnythingIsWritten() = runBlocking {
        val module = door()
        val link = signedIn(module)
        val e = failure { link.sendFirmware(FakeModule.image(Chip.ESP32S3, Version(2, 1, 0), size = 50_000)) {} }
        assertTrue(e.message!!.contains("not built for its chip"))
        assertEquals(Version(2, 0, 0), module.version)
    }

    @Test
    fun imageTooLargeForThePartitionIsRefused() = runBlocking {
        val module = door()
        val link = signedIn(module)
        val e = failure { link.sendFirmware(FakeModule.image(Chip.ESP32C3, Version(2, 1, 0), size = module.otaMax + 1)) {} }
        assertTrue(e.message!!.contains("does not fit"))
    }

    @Test
    fun lostPacketStopsTheUpdate() = runBlocking {
        val module = door()
        val link = signedIn(module)
        var packets = 0
        link.deliver = { ++packets != 40 }
        val e = failure { link.sendFirmware(FakeModule.image(Chip.ESP32C3, Version(2, 1, 0), size = 60_000)) {} }
        assertTrue(e.message!!.contains("stopped acknowledging"))
        assertEquals(Version(2, 0, 0), module.version)
    }

    @Test
    fun corruptedPacketFailsTheChecksum() = runBlocking {
        val module = door()
        var packets = 0
        val link = signedIn(module)
        val image = FakeModule.image(Chip.ESP32C3, Version(2, 1, 0), size = 60_000)
        link.deliver = { chunk ->
            if (++packets == 40) chunk[5] = (chunk[5] + 1).toByte()
            true
        }
        val e = failure { link.sendFirmware(image) {} }
        assertTrue(e.message!!.contains("checksum"))
        assertEquals(Version(2, 0, 0), module.version)
    }
}

/** Picking the image that matches the board. */
class FirmwareSetTest {
    private val v = Version(2, 1, 0)

    @Test
    fun chipsComeFromTheImageFileNames() {
        val names = listOf("TeslaAmbientLight-esp32.bin", "TeslaAmbientLight-esp32s3.bin", "TeslaAmbientLight.apk", "notes.txt")
        assertEquals(setOf(Chip.ESP32, Chip.ESP32S3), FirmwareRepository.chipsOf(names))
    }

    @Test
    fun eachBoardGetsItsOwnImage() = runBlocking {
        val set = FirmwareSet(v, "test", setOf(Chip.ESP32, Chip.ESP32S3)) { chip -> FirmwareImage(FakeModule.image(chip, v, 4096), v, "test") }
        assertEquals(Chip.ESP32, set.imageFor(Chip.ESP32)!!.chip)
        assertEquals(Chip.ESP32S3, set.imageFor(Chip.ESP32S3)!!.chip)
        assertEquals(null, set.imageFor(Chip.ESP32C3))
        assertEquals(null, set.imageFor(Chip.OTHER))
    }

    @Test
    fun misnamedImageIsNotHandedOut() = runBlocking {
        // The file called "esp32" actually holds an S3 build.
        val set = FirmwareSet(v, "test", setOf(Chip.ESP32, Chip.ESP32S3)) { FirmwareImage(FakeModule.image(Chip.ESP32S3, v, 4096), v, "test") }
        assertEquals(null, set.imageFor(Chip.ESP32))
        assertEquals(Chip.ESP32S3, set.imageFor(Chip.ESP32S3)!!.chip)
    }

    @Test
    fun wroomAndS3ModulesTakeOnlyTheirOwnImage() = runBlocking {
        val wroom = FakeModule("C4:DE:E2:10:6C:23", Role.FRONT_RIGHT, Version(2, 0, 0), Chip.ESP32, otaMax = 0x1E0000)
        val s3 = FakeModule("C4:DE:E2:10:5B:12", Role.FRONT_LEFT, Version(2, 0, 0), Chip.ESP32S3)
        for ((module, wrong) in listOf(wroom to Chip.ESP32S3, s3 to Chip.ESP32)) {
            val link = FakeLink(module).also { it.connect(); it.authenticate(module.password) }
            try {
                link.sendFirmware(FakeModule.image(wrong, v, 50_000)) {}
                fail("An image for $wrong was accepted by a ${module.chip} module")
            } catch (e: ModuleException) {
                assertTrue(e.message!!.contains("not built for its chip"))
            }
            assertEquals(Version(2, 0, 0), module.version)
            val again = FakeLink(module).also { it.connect(); it.authenticate(module.password) }
            again.sendFirmware(FakeModule.image(module.chip, v, 50_000)) {}
            assertEquals(v, module.version)
        }
    }
}
