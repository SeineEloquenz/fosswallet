package nz.eloque.foss_wallet.persistence.loader

import nz.eloque.foss_wallet.parsing.PassParser
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PassLoaderTest {
    private val loader = PassLoader(PassParser())

    @Test
    fun `bytes that are not a pkpass are rejected`() {
        assertThrows(InvalidPassException::class.java) { loader.load("not a pkpass".toByteArray()) }
    }

    @Test
    fun `empty bytes are rejected`() {
        assertThrows(InvalidPassException::class.java) { loader.load(ByteArray(0)) }
    }

    @Test
    fun `truncated archives are rejected for updates`() {
        val valid = pkpass(mapOf("pass.json" to passJson().toByteArray()))

        assertThrows(InvalidPassException::class.java) {
            loader.load(valid.copyOf(valid.size / 2), limits = PassLoadLimits.UPDATE)
        }
        assertThrows(InvalidPassException::class.java) {
            loader.load(valid.copyOf(valid.size - 4), limits = PassLoadLimits.UPDATE)
        }
    }

    @Test
    fun `malformed archives are rejected for updates`() {
        val passBytes = passJson().toByteArray()
        assertThrows(InvalidPassException::class.java) {
            loader.load(pkpass(mapOf("pass.json" to passBytes)) + byteArrayOf(1, 2, 3), limits = PassLoadLimits.UPDATE)
        }

        val stored = storedPkpass(passBytes)
        val corrupt = stored.copyOf()
        val serialOffset = indexOf(stored, "boundary-serial".toByteArray())
        corrupt[serialOffset] = (corrupt[serialOffset].toInt() xor 1).toByte()
        assertThrows(InvalidPassException::class.java) {
            loader.load(corrupt, limits = PassLoadLimits.UPDATE)
        }
    }

    @Test
    fun `archive without end directory loads locally but is rejected for updates`() {
        val valid = pkpass(mapOf("pass.json" to passJson().toByteArray()))
        val withoutEndDirectory = valid.copyOf(valid.size - 22)

        val loaded = loader.load(withoutEndDirectory)

        assertEquals("boundary-serial", loaded.pass.pass.serialNumber)
        assertThrows(InvalidPassException::class.java) {
            loader.load(withoutEndDirectory, limits = PassLoadLimits.UPDATE)
        }
    }

    @Test
    fun `duplicate pass json is rejected for updates`() {
        val archive =
            rawZipEntries(
                listOf(
                    "pass.json" to passJson("first-serial").toByteArray(),
                    "pass.json" to passJson("second-serial").toByteArray(),
                ),
            )

        val loaded = loader.load(archive)
        assertEquals("second-serial", loaded.pass.pass.serialNumber)
        assertThrows(InvalidPassException::class.java) {
            loader.load(archive, limits = PassLoadLimits.UPDATE)
        }
    }

    @Test
    fun `zero sized and invalid zip64 central directory markers are rejected for updates`() {
        val valid = pkpass(mapOf("pass.json" to passJson().toByteArray()))
        val eocd = valid.size - 22

        val zeroCentralDirectory = valid.copyOf()
        writeLittleEndian(zeroCentralDirectory, eocd + 12, 0L, 4)
        assertThrows(InvalidPassException::class.java) {
            loader.load(zeroCentralDirectory, limits = PassLoadLimits.UPDATE)
        }

        for (fieldOffset in listOf(eocd + 10, eocd + 12, eocd + 16)) {
            val sentinel = valid.copyOf()
            if (fieldOffset == eocd + 10) {
                sentinel[fieldOffset] = 0xFF.toByte()
                sentinel[fieldOffset + 1] = 0xFF.toByte()
            } else {
                writeLittleEndian(sentinel, fieldOffset, 0xFFFFFFFFL, 4)
            }
            assertThrows(InvalidPassException::class.java) {
                loader.load(sentinel, limits = PassLoadLimits.UPDATE)
            }
        }
    }

    @Test
    fun `expanded size boundary counts skipped entries`() {
        val passBytes = passJson().toByteArray()
        val skipped = ByteArray(256) { it.toByte() }
        val total = passBytes.size.toLong() + skipped.size
        val archive = pkpass(mapOf("pass.json" to passBytes, "notes/ignored.bin" to skipped))

        val atLimit = loader.load(archive, limits = PassLoadLimits(maxExpandedBytes = total, maxEntries = 10))
        assertEquals("boundary-serial", atLimit.pass.pass.serialNumber)

        assertThrows(InvalidPassException::class.java) {
            loader.load(archive, limits = PassLoadLimits(maxExpandedBytes = total - 1, maxEntries = 10))
        }
    }

    @Test
    fun `entry count boundary includes skipped entries`() {
        val passBytes = passJson().toByteArray()
        val archive =
            pkpass(
                mapOf(
                    "pass.json" to passBytes,
                    "ignored-1.txt" to "one".toByteArray(),
                    "ignored-2.txt" to "two".toByteArray(),
                ),
            )

        val atLimit = loader.load(archive, limits = PassLoadLimits(maxExpandedBytes = 10_000, maxEntries = 3))
        assertEquals("boundary-serial", atLimit.pass.pass.serialNumber)

        assertThrows(InvalidPassException::class.java) {
            loader.load(archive, limits = PassLoadLimits(maxExpandedBytes = 10_000, maxEntries = 2))
        }
    }

    @Test
    fun `update limits also bound the compressed archive size`() {
        val archive = pkpass(mapOf("pass.json" to passJson().toByteArray()))

        assertThrows(InvalidPassException::class.java) {
            loader.load(
                archive,
                limits = PassLoadLimits(maxExpandedBytes = 10_000, maxEntries = 10, maxArchiveBytes = archive.size - 1L),
            )
        }
    }

    @Test
    fun `local loading without update limits keeps its existing behavior`() {
        val largeSkipped = ByteArray(2048)
        val archive =
            pkpass(
                mapOf(
                    "pass.json" to passJson().toByteArray(),
                    "ignored.bin" to largeSkipped,
                ) + (1..40).associate { "ignored-$it.txt" to byteArrayOf(it.toByte()) },
            )

        val loaded = loader.load(archive)

        assertEquals("boundary-serial", loaded.pass.pass.serialNumber)
        assertArrayEquals(archive, loaded.originalPass.bytes)
    }

    private fun passJson(serialNumber: String = "boundary-serial"): String =
        JSONObject()
            .put("formatVersion", 1)
            .put("description", "Example")
            .put("organizationName", "Org")
            .put("serialNumber", serialNumber)
            .put("passTypeIdentifier", "pass.type")
            .put("eventTicket", JSONObject())
            .toString()

    private fun pkpass(contents: Map<String, ByteArray>): ByteArray = pkpassEntries(*contents.map { it.key to it.value }.toTypedArray())

    private fun pkpassEntries(vararg contents: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            contents.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun rawZipEntries(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        val centralDirectory = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        entries.forEach { (name, data) ->
            offsets += out.size()
            val nameBytes = name.toByteArray()
            val crc = CRC32().apply { update(data) }.value
            out.writeU32(0x04034b50L)
            out.writeU16(20)
            out.writeU16(0)
            out.writeU16(0)
            out.writeU16(0)
            out.writeU16(0)
            out.writeU32(crc)
            out.writeU32(data.size.toLong())
            out.writeU32(data.size.toLong())
            out.writeU16(nameBytes.size)
            out.writeU16(0)
            out.write(nameBytes)
            out.write(data)
        }
        val centralDirectoryOffset = out.size()
        entries.forEachIndexed { index, (name, data) ->
            val nameBytes = name.toByteArray()
            val crc = CRC32().apply { update(data) }.value
            centralDirectory.writeU32(0x02014b50L)
            centralDirectory.writeU16(20)
            centralDirectory.writeU16(20)
            centralDirectory.writeU16(0)
            centralDirectory.writeU16(0)
            centralDirectory.writeU16(0)
            centralDirectory.writeU16(0)
            centralDirectory.writeU32(crc)
            centralDirectory.writeU32(data.size.toLong())
            centralDirectory.writeU32(data.size.toLong())
            centralDirectory.writeU16(nameBytes.size)
            centralDirectory.writeU16(0)
            centralDirectory.writeU16(0)
            centralDirectory.writeU16(0)
            centralDirectory.writeU16(0)
            centralDirectory.writeU32(0)
            centralDirectory.writeU32(offsets[index].toLong())
            centralDirectory.write(nameBytes)
        }
        val centralDirectoryBytes = centralDirectory.toByteArray()
        out.write(centralDirectoryBytes)
        out.writeU32(0x06054b50L)
        out.writeU16(0)
        out.writeU16(0)
        out.writeU16(entries.size)
        out.writeU16(entries.size)
        out.writeU32(centralDirectoryBytes.size.toLong())
        out.writeU32(centralDirectoryOffset.toLong())
        out.writeU16(0)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeU16(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU32(value: Long) {
        repeat(4) { index -> write(((value ushr (8 * index)) and 0xFF).toInt()) }
    }

    private fun writeLittleEndian(
        bytes: ByteArray,
        offset: Int,
        value: Long,
        count: Int,
    ) {
        for (index in 0 until count) {
            bytes[offset + index] = ((value ushr (8 * index)) and 0xFF).toByte()
        }
    }

    private fun indexOf(
        haystack: ByteArray,
        needle: ByteArray,
    ): Int {
        for (offset in 0..(haystack.size - needle.size)) {
            if (needle.indices.all { haystack[offset + it] == needle[it] }) return offset
        }
        error("needle not found")
    }

    private fun storedPkpass(content: ByteArray): ByteArray {
        val crc = CRC32().apply { update(content) }.value
        val entry =
            ZipEntry("pass.json").apply {
                method = ZipEntry.STORED
                size = content.size.toLong()
                compressedSize = content.size.toLong()
                this.crc = crc
            }
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(entry)
            zip.write(content)
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }
}
