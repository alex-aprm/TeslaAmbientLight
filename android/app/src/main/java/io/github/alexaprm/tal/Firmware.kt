package io.github.alexaprm.tal

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * A firmware release: one image per chip. [chips] says which chips it has an
 * image for; a module with another chip is never offered this firmware.
 */
class FirmwareSet(val version: Version?, val source: String, val chips: Set<Chip>, private val load: suspend (Chip) -> FirmwareImage?) {
    private val cache = mutableMapOf<Chip, FirmwareImage?>()

    /**
     * The image for [chip], or null if there is none. The header of the image
     * is checked as well: a file that is named for one chip but built for
     * another is not handed out.
     */
    suspend fun imageFor(chip: Chip): FirmwareImage? {
        if (chip == Chip.OTHER || chip !in chips) return null
        return cache.getOrPut(chip) { load(chip) }?.takeIf { it.chip == chip }
    }
}

/**
 * Where firmware comes from: the images bundled with the app, the latest
 * GitHub release, or a .bin file the user picks.
 */
class FirmwareRepository(private val context: Context) {
    companion object {
        const val RELEASES_API = "https://api.github.com/repos/alex-aprm/TeslaAmbientLight/releases/latest"
        fun assetName(chip: Chip) = "TeslaAmbientLight-${chip.asset}.bin"

        /** The chips a list of image file names covers. */
        fun chipsOf(names: Collection<String>): Set<Chip> =
            names.mapNotNull { Regex("""TeslaAmbientLight-(\w+)\.bin""").matchEntire(it)?.let { m -> Chip.ofAsset(m.groupValues[1]) } }.toSet()
    }

    /** Images packed into the APK by tools/build-firmware.sh or by CI, if any. */
    fun bundled(): FirmwareSet? = try {
        val manifest = JSONObject(context.assets.open("firmware/manifest.json").use { it.readBytes().toString(Charsets.UTF_8) })
        val version = Version.parse(manifest.getString("version"))
        val files = manifest.getJSONArray("files").let { a -> (0 until a.length()).map { a.getString(it) } }
        FirmwareSet(version, "bundled with the app", chipsOf(files)) { chip ->
            try {
                FirmwareImage(context.assets.open("firmware/${assetName(chip)}").use { it.readBytes() }, version, "bundled")
            } catch (e: Exception) {
                null
            }
        }
    } catch (e: Exception) {
        null
    }

    /** The latest release on GitHub. Needs an internet connection; throws without one. */
    suspend fun latestRelease(): FirmwareSet = withContext(Dispatchers.IO) {
        val release = JSONObject(String(download(RELEASES_API), Charsets.UTF_8))
        val tag = release.getString("tag_name")
        val version = Version.parse(tag)
        val urls = mutableMapOf<String, String>()
        val assets = release.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            urls[a.getString("name")] = a.getString("browser_download_url")
        }
        val dir = File(context.cacheDir, "firmware/$tag").apply { mkdirs() }
        FirmwareSet(version, "GitHub release $tag", chipsOf(urls.keys)) { chip ->
            val name = assetName(chip)
            val url = urls[name] ?: return@FirmwareSet null
            withContext(Dispatchers.IO) {
                val file = File(dir, name)
                if (!file.exists()) {
                    val tmp = File(dir, "$name.part")
                    tmp.writeBytes(download(url))
                    tmp.renameTo(file)
                }
                FirmwareImage(file.readBytes(), version, "GitHub $tag")
            }
        }
    }

    /** A file picked by the user. It fits only the chip it was built for. */
    suspend fun fromFile(uri: Uri): FirmwareSet = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw ModuleException("Could not read the file")
        val image = FirmwareImage(bytes, null, "file")
        if (!image.valid) throw ModuleException("This is not a firmware image for a supported ESP32 chip")
        FirmwareSet(null, "file", setOf(image.chip)) { chip -> image.takeIf { it.chip == chip } }
    }

    private fun download(address: String): ByteArray {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream")
        connection.setRequestProperty("User-Agent", "TeslaAmbientLight-Android")
        try {
            if (connection.responseCode == 404) throw ModuleException("No release has been published yet")
            if (connection.responseCode != 200) throw ModuleException("Download failed: HTTP ${connection.responseCode}")
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }
}
