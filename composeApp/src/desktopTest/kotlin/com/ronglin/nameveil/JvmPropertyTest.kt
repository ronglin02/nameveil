package com.ronglin.nameveil

import com.ronglin.nameveil.core.NameVeilConfigCodec
import com.ronglin.nameveil.core.NameVeilConfigPayload
import com.ronglin.nameveil.core.StoredNameMapping
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmPropertyTest {
    private val gateway = DesktopStorageGateway()

    @Test
    fun p17_settingsFileCanBeMovedAndDeletedWithoutLeftovers() = withTempDir { root ->
        val home = root.resolve("appdata/NameVeil")
        DesktopSettings(home).save(RunSettings(manualWorkers = 7))
        val custom = Files.createDirectories(root.resolve("custom"))
        Files.writeString(custom.resolve("user-notes.txt"), "keep me")

        val settings = DesktopSettings(home)
        val moved = Path.of(settings.moveTo(custom.toString(), settings.load()))
        assertFalse(Files.exists(home.resolve("settings.json")))
        assertEquals(7, DesktopSettings(home).load().manualWorkers) // the pointer survives a restart

        // The confirmation dialog lists exactly what delete() removes.
        assertEquals(listOf(moved.toString(), home.resolve("location").toString(), "$home（NameVeil 文件夹，已为空）"), settings.deletionTargets())
        settings.delete()
        assertFalse(Files.exists(moved))
        assertFalse(Files.exists(home)) // our own folder (with its pointer) is gone
        assertTrue(Files.exists(root.resolve("appdata"))) // the parent config home is untouched
        assertEquals(listOf("user-notes.txt"), names(custom)) // a folder chosen by the user is kept, with its content
        assertNull(settings.path)
        settings.save(RunSettings()) // no-op after deletion
        assertFalse(Files.exists(home))
    }

    @Test
    fun p18_deleteRefusesForeignFilesAndKeepsNonEmptyFolders() = withTempDir { root ->
        val home = root.resolve("NameVeil")
        // A foreign file sitting where a custom settings file would be, plus a pointer aimed at it.
        val foreign = Files.createDirectories(root.resolve("other")).resolve("NameVeil-settings.json")
        Files.writeString(foreign, """{"something":"else"}""")
        Files.createDirectories(home); Files.writeString(home.resolve("location"), foreign.toString())
        assertFailsWith<IllegalStateException> { DesktopSettings(home).deletionTargets() }
        assertFailsWith<IllegalStateException> { DesktopSettings(home).delete() }
        assertTrue(Files.exists(foreign))

        // A pointer to a file with any other name is ignored, so it can never become a deletion target.
        Files.writeString(home.resolve("location"), root.resolve("other/important.doc").toString())
        assertEquals(home.resolve("settings.json").toString(), DesktopSettings(home).path)

        // Our folder is only removed once empty: a user file inside keeps it (and the file) alive.
        Files.writeString(home.resolve("mine.txt"), "user data")
        DesktopSettings(home).apply {
            save(RunSettings())
            assertEquals(listOf(home.resolve("settings.json").toString(), home.resolve("location").toString()), deletionTargets())
            delete()
        }
        assertEquals(listOf("mine.txt"), names(home))

        // Moving onto a foreign file with our name is refused instead of overwriting it.
        assertFailsWith<IllegalStateException> { DesktopSettings(home).moveTo(foreign.parent.toString(), RunSettings()) }
        assertEquals("""{"something":"else"}""", Files.readString(foreign))
    }

    private fun names(dir: Path) = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }.sorted()
    private fun withTempDir(block: (Path) -> Unit) {
        val root = createTempDirectory("nv-settings-")
        try { block(root) } finally { Files.walk(root).use { p -> p.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }

    @Test
    fun p7_tamperedCiphertextNonceOrSaltIsAlwaysRejected() {
        val rng = Random(20261207_08)
        val encoded = NameVeilConfigCodec.encrypt(
            NameVeilConfigPayload(123L, listOf(StoredNameMapping("masked", "secret.jpg"))),
            "pw",
            gateway,
        ).decodeToString()

        repeat(100) {
            val field = listOf("ciphertext", "nonce", "salt")[rng.nextInt(3)]
            val regex = """"$field":"([0-9a-f]+)"""".toRegex()
            val match = regex.find(encoded)!!
            val hex = match.groupValues[1].toCharArray()
            val pos = rng.nextInt(hex.size)
            hex[pos] = if (hex[pos] == '0') '1' else '0'
            val tampered = encoded.replaceRange(match.groups[1]!!.range, String(hex))

            assertFailsWith<IllegalArgumentException> {
                NameVeilConfigCodec.decrypt(tampered.encodeToByteArray(), "pw", gateway)
            }
        }
    }
}
