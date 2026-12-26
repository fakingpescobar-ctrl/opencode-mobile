package org.opencode.mobile.tts.silero

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SileroPackInstallerTest {
    private val packJson =
        """
        {"format": 2, "id": "ru", "title": "тест", "license": "CC BY-NC-SA 4.0",
        "symbols": "_~|!+,-.:;?абвгдежзийклмнопрстуфхцчшщъыьэюяё–… ",
        "symbol_to_id": {"_": 0, "~": 1, "|": 2, "!": 3, "а": 11, " ": 46},
        "sos": "|", "eos": "~", "alphabet": "абвгдежзийклмнопрстуфхцчшщъыьэюяё+",
        "types": true, "speakers": {"aidar": 0}}
        """.trimIndent()

    private fun tmpDir(name: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "silero-test-$name-${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }

    private fun writeZip(
        file: File,
        entries: Map<String, ByteArray>,
    ) {
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    @Test
    fun unpackExtractsOnlyKnownFilesAndReplacesOldPack() {
        val root = tmpDir("ok")
        val archive = File(root, "pack.zip")
        val bytes = mapOf(
            SileroPackFiles.PACK_JSON to packJson.toByteArray(),
            SileroPackFiles.TTS_MEL to ByteArray(16) { 1 },
            SileroPackFiles.BACKBONE to ByteArray(24) { 2 },
            SileroPackFiles.HEAD to ByteArray(8) { 3 },
        )
        writeZip(archive, bytes + ("junk.bin" to ByteArray(5)))
        val dest = File(root, "silero-v5_5-ru")
        val expected = bytes.mapValues { it.value.size.toLong() }
        SileroPackInstaller.unpack(archive, dest, expected, bytes.keys.toList())
        assertEquals(bytes.keys.toSet(), dest.list()?.toSet())
        assertFalse(File(dest, "junk.bin").exists())
        assertEquals(bytes.keys.toList(), SileroPackFiles.REQUIRED_FILES)
        assertEquals("ru", SileroEngine(dest).manifest().id)
        // старый мусор в каталоге пака не переживает переустановку, .tmp-* подчищается
        File(dest, "old.txt").writeText("old")
        File(root, ".tmp-leftover").mkdirs()
        SileroPackInstaller.unpack(archive, dest, expected, bytes.keys.toList())
        assertFalse(File(dest, "old.txt").exists())
        assertFalse(File(root, ".tmp-leftover").exists())
        root.deleteRecursively()
    }

    @Test
    fun unpackRejectsMissingOrTruncatedEntriesAndKeepsDestIntact() {
        val root = tmpDir("bad")
        val dest = File(root, "pack").apply { mkdirs() }
        File(dest, "keep.txt").writeText("keep")
        val archive = File(root, "pack.zip")
        writeZip(archive, mapOf(SileroPackFiles.PACK_JSON to packJson.toByteArray()))
        val names = listOf(SileroPackFiles.PACK_JSON, SileroPackFiles.TTS_MEL)
        val expected = mapOf(SileroPackFiles.PACK_JSON to packJson.toByteArray().size.toLong(), SileroPackFiles.TTS_MEL to 10L)
        assertThrows(IOException::class.java) {
            SileroPackInstaller.unpack(archive, dest, expected, names)
        }
        assertTrue(File(dest, "keep.txt").isFile)
        // Размер не сошёлся — тоже отказ, временный каталог убран.
        val archive2 = File(root, "pack2.zip")
        writeZip(archive2, mapOf(SileroPackFiles.PACK_JSON to packJson.toByteArray(), SileroPackFiles.TTS_MEL to ByteArray(4)))
        assertThrows(IOException::class.java) {
            SileroPackInstaller.unpack(archive2, dest, expected, names)
        }
        assertTrue(File(dest, "keep.txt").isFile)
        assertEquals(0, root.listFiles()?.count { it.name.startsWith(".tmp-") })
        root.deleteRecursively()
    }
}
