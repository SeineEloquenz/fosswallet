package nz.eloque.foss_wallet.persistence.loader

import android.graphics.BitmapFactory
import android.util.Log
import nz.eloque.foss_wallet.model.IMAGE_NAMES
import nz.eloque.foss_wallet.model.OriginalPass
import nz.eloque.foss_wallet.model.PassImages
import nz.eloque.foss_wallet.model.PassLocalization
import nz.eloque.foss_wallet.model.PassWithLocalization
import nz.eloque.foss_wallet.model.decodeBitmap
import nz.eloque.foss_wallet.parsing.LocalizationParser
import nz.eloque.foss_wallet.parsing.PassParser
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipInputStream

data class PassLoadResult(
    val pass: PassWithLocalization,
    val images: PassImages,
    val originalPass: OriginalPass,
)

class PassLoader(
    private val passParser: PassParser,
) {
    fun load(
        bytes: ByteArray,
        resultingId: String? = null,
        addedAt: Instant = Instant.now(),
        deviceId: UUID = UUID.randomUUID(),
        limits: PassLoadLimits? = null,
    ): PassLoadResult {
        try {
            return loadPass(bytes, resultingId, addedAt, deviceId, limits)
        } catch (e: InvalidPassException) {
            throw e
        } catch (e: Exception) {
            throw InvalidPassException(e)
        }
    }

    private fun loadPass(
        bytes: ByteArray,
        resultingId: String? = null,
        addedAt: Instant,
        deviceId: UUID,
        limits: PassLoadLimits?,
    ): PassLoadResult {
        if (limits != null && bytes.size.toLong() > limits.maxArchiveBytes) {
            throw InvalidPassException()
        }
        val expectedEntries = if (limits != null) validateArchiveStructure(bytes) else null
        val localizations: MutableSet<PassLocalization> = HashSet()
        var passJson: JSONObject? = null
        val images: MutableMap<String, MutableMap<String, ByteArray>> = HashMap()
        val pixels: MutableMap<Pair<String, String>, Long> = HashMap()
        var entryCount = 0
        var expandedBytes = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entryCount++
                if (limits != null && entryCount > limits.maxEntries) {
                    throw InvalidPassException()
                }
                val isDirectory = entry.isDirectory
                if (!isDirectory) Log.d(TAG, "Found file: ${entry.name}")
                val buffer = ByteArray(8192)
                var bytesRead: Int
                val baos = if (isDirectory) null else ByteArrayOutputStream()

                while (zip.read(buffer).also { bytesRead = it } != -1) {
                    if (bytesRead == 0) continue
                    expandedBytes += bytesRead
                    if (limits != null && expandedBytes > limits.maxExpandedBytes) {
                        throw InvalidPassException()
                    }
                    baos?.write(buffer, 0, bytesRead)
                }
                if (baos != null) {
                    val passBytes = baos.toByteArray()
                    when (entry.name) {
                        "pass.json" -> {
                            if (passJson != null && limits != null) throw InvalidPassException()
                            passJson = JsonLoader.load(TextDecoder.decode(passBytes))
                        }

                        in IMAGE_REGEX -> {
                            val (rawLanguage, name) = IMAGE_REGEX.matchEntire(entry.name)!!.destructured
                            val language = rawLanguage.replace('_', '-')
                            val size =
                                if (limits == null) {
                                    passBytes.decodeBitmap()?.let { it.width.toLong() * it.height.toLong() }
                                } else {
                                    passBytes.imagePixelArea()?.also { area ->
                                        if (area > MAX_IMAGE_PIXELS) throw InvalidPassException()
                                    }
                                }
                            if (size == null) {
                                Log.w(TAG, "Failed parsing image ${entry.name}")
                            } else if (size >= (pixels[language to name] ?: 0L)) {
                                pixels[language to name] = size
                                images.getOrPut(language) { HashMap() }[name] = passBytes
                            }
                        }

                        in LOCALIZATION_FILE_REGEX -> {
                            try {
                                localizations.addAll(parseLocalization(entry.name.substringBefore(".lproj"), baos))
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to parse localization ${entry.name}, skipping", e)
                            }
                        }
                    }
                }
                entry = zip.nextEntry
            }
        }
        if (expectedEntries != null && entryCount != expectedEntries) {
            throw InvalidPassException()
        }
        val passImages = PassImages(images.remove("").orEmpty(), images)
        // TODO check signature before returning
        if (passJson != null) {
            val pass = passParser.parse(passJson, resultingId, passImages, addedAt = addedAt, deviceId = deviceId)
            return PassLoadResult(PassWithLocalization(pass, localizations.toList()), passImages, OriginalPass(bytes))
        } else {
            throw InvalidPassException()
        }
    }

    private fun validateArchiveStructure(bytes: ByteArray): Int {
        val eocd = findEndOfCentralDirectory(bytes) ?: throw InvalidPassException()
        val totalEntries = readUInt16(bytes, eocd + 10)
        val centralDirectorySize = readUInt32(bytes, eocd + 12)
        val centralDirectoryOffset = readUInt32(bytes, eocd + 16)
        if (
            totalEntries == 0 ||
            totalEntries == 0xFFFF ||
            centralDirectorySize < MIN_CENTRAL_DIRECTORY_SIZE ||
            centralDirectorySize == 0xFFFFFFFFL ||
            centralDirectoryOffset == 0xFFFFFFFFL
        ) {
            throw InvalidPassException()
        }
        if (centralDirectoryOffset + centralDirectorySize > eocd.toLong()) {
            throw InvalidPassException()
        }
        if (centralDirectoryOffset + 4 > bytes.size.toLong()) {
            throw InvalidPassException()
        }
        if (readUInt32(bytes, centralDirectoryOffset.toInt()) != CENTRAL_DIRECTORY_SIGNATURE) {
            throw InvalidPassException()
        }
        return totalEntries
    }

    private fun findEndOfCentralDirectory(bytes: ByteArray): Int? {
        if (bytes.size < EOCD_MIN_SIZE) return null
        val earliest = maxOf(0, bytes.size - EOCD_MIN_SIZE - MAX_COMMENT_SIZE)
        for (offset in bytes.size - EOCD_MIN_SIZE downTo earliest) {
            if (readUInt32(bytes, offset) == EOCD_SIGNATURE) {
                val commentLength = readUInt16(bytes, offset + 20)
                if (offset + EOCD_MIN_SIZE + commentLength == bytes.size) return offset
            }
        }
        return null
    }

    private fun readUInt16(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readUInt32(
        bytes: ByteArray,
        offset: Int,
    ): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    private fun ByteArray.imagePixelArea(): Long? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(this, 0, size, options)
        val width = options.outWidth
        val height = options.outHeight
        if (width <= 0 || height <= 0) return null
        return width.toLong() * height.toLong()
    }

    operator fun Regex.contains(text: CharSequence): Boolean = this.matches(text)

    private fun parseLocalization(
        lang: String,
        baos: ByteArrayOutputStream,
    ): Set<PassLocalization> = LocalizationParser.parseStrings(lang, TextDecoder.decode(baos.toByteArray()))

    companion object {
        private const val TAG = "PassLoader"
        private const val MAX_IMAGE_PIXELS = 16_000_000L
        private const val EOCD_MIN_SIZE = 22
        private const val MAX_COMMENT_SIZE = 0xFFFF
        private const val MIN_CENTRAL_DIRECTORY_SIZE = 46L
        private const val EOCD_SIGNATURE = 0x06054b50L
        private const val CENTRAL_DIRECTORY_SIGNATURE = 0x02014b50L

        // The language becomes a directory name on disk, so it must never admit path separators or dots.
        private const val LANGUAGE = "[A-Za-z]{2,3}(?:[-_][A-Za-z0-9]{2,8})*"
        private val LOCALIZATION_FILE_REGEX = Regex("^$LANGUAGE\\.lproj/pass\\.strings$")
        private val IMAGE_REGEX =
            Regex("^(?:($LANGUAGE)\\.lproj/)?(${IMAGE_NAMES.joinToString("|")})(?:@[^/]*)?\\.png$")
    }
}
