package com.gorunjinian.metrovault.storage

import com.gorunjinian.metrovault.core.storage.DamagedFileException
import com.gorunjinian.metrovault.core.storage.PreferenceFiles
import com.gorunjinian.metrovault.core.storage.parsePreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * [PreferenceFiles], where Android's own answer isn't enough: it has an empty map for a file it
 * failed to load, and keeps to it. StorageOnDeviceTest repeats this with the real one.
 */
class PreferenceFilesTest {

    private val directory = Files.createTempDirectory("metrovault-preferences").toFile()
    private val context = RamContext(directory)
    private val files = PreferenceFiles(context)
    private val file = context.preferenceFile("old").apply { parentFile!!.mkdirs() }
    private val entries = mapOf("AbC+/=" to "Zm9v".repeat(500), "iv" to "a&b<c>\"d\" ü", "slot_version" to 2, "empty" to "")
    private val xml = RamContext.PREFERENCE_XML_HEADER + "<map>\n" +
        "    <string name=\"AbC+/=\">${"Zm9v".repeat(500)}</string>\n" +
        "    <string name=\"iv\">a&amp;b&lt;c&gt;&quot;d&quot; ü</string>\n" +
        "    <int name=\"slot_version\" value=\"2\" />\n" +
        "    <string name=\"empty\"></string>\n</map>\n"

    @After
    fun close() {
        directory.deleteRecursively()
    }

    @Test
    fun `what Android loaded is taken as it is`() {
        context.getSharedPreferences("old", 0).edit().putString("a", "b").putInt("c", 3).commit()
        assertTrue(files.exists("old"))
        assertEquals(mapOf("a" to "b", "c" to 3), files.read("old"))
        assertTrue(files.delete("old"))
        assertFalse(files.exists("old"))
    }

    @Test
    fun `a file that failed to load is read as soon as it can be`() {
        file.mkdir() // reading it fails
        repeat(2) {
            val failure = assertThrows(IOException::class.java) { files.read("old") }
            assertFalse("this can pass", failure is DamagedFileException)
        }
        file.delete()
        file.writeText(xml)
        assertEquals(entries, files.read("old"))
    }

    @Test
    fun `the version before an interrupted save is the one that counts`() {
        file.writeText(xml.take(100))
        val backup = File(file.path + ".bak").apply { writeText(xml) }
        assertEquals(entries, files.read("old"))
        file.delete()
        assertTrue(files.exists("old"))
        assertEquals(entries, files.read("old"))
        backup.delete()
        assertFalse(files.exists("old"))
        assertThrows(IOException::class.java) { files.read("old") }
    }

    @Test
    fun `an empty file is told from one that is cut short or something else`() {
        for (empty in listOf("<map />", "<map/>", "<map>\n</map>")) {
            assertEquals(emptyMap<String, Any>(), parsePreferences((RamContext.PREFERENCE_XML_HEADER + empty).toByteArray()))
        }
        assertEquals(entries, parsePreferences(xml.toByteArray()))
        val end = xml.indexOf("</map>") + "</map>".length
        val cuts = (0..200) + (end - 120 until end)
        for (cut in cuts) assertDamaged(xml.substring(0, cut).toByteArray())
        for (other in listOf("<list />", "<map><set name=\"a\" /></map>", "<map><int name=\"a\" value=\"b\" /></map>", "\u0000\u0000")) {
            assertDamaged(other.toByteArray())
        }
    }

    private fun assertDamaged(bytes: ByteArray) {
        assertThrows(String(bytes), DamagedFileException::class.java) { parsePreferences(bytes) }
    }
}
