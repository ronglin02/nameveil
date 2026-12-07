package com.ronglin.nameveil

import java.nio.file.Files
import java.nio.file.Paths
import java.util.Comparator
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidDirectPathTest {
    @Test
    fun resolvesExternalStoragePrimaryHomeAndCustomVolumes() {
        val root = createTempDirectory("nv-android-paths-")
        try {
            val primary = root.resolve("primary")
            val documents = root.resolve("primary/Documents")
            val downloads = root.resolve("primary/Download")
            val storage = root.resolve("storage")
            val sdCard = root.resolve("mnt/sdcard")

            assertEquals(
                primary.resolve("Pictures/Album").normalize(),
                resolveDocumentPath("com.android.externalstorage.documents", "primary:Pictures/Album", primary, documents, downloads, storage),
            )
            assertEquals(
                primary.normalize(),
                resolveDocumentPath("com.android.externalstorage.documents", "primary:", primary, documents, downloads, storage),
            )
            assertEquals(
                documents.resolve("Notes").normalize(),
                resolveDocumentPath("com.android.externalstorage.documents", "home:Notes", primary, documents, downloads, storage),
            )
            assertEquals(
                sdCard.resolve("DCIM/Camera").normalize(),
                resolveDocumentPath("com.android.externalstorage.documents", "ABCD-1234:DCIM/Camera", primary, documents, downloads, storage, mapOf("abcd-1234" to sdCard)),
            )
            assertNull(resolveDocumentPath("com.android.externalstorage.documents", "primary:../../escape", primary, documents, downloads, storage))
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun resolvesDownloadsAndRejectsUnsupportedAuthorities() {
        val root = createTempDirectory("nv-android-dl-")
        try {
            val primary = root.resolve("primary")
            val documents = root.resolve("primary/Documents")
            val downloads = root.resolve("primary/Download")
            val rawTarget = root.resolve("raw/folder")

            assertEquals(downloads.normalize(), resolveDocumentPath("com.android.providers.downloads.documents", "downloads", primary, documents, downloads))
            assertEquals(rawTarget.toAbsolutePath().normalize(), resolveDocumentPath("com.android.providers.downloads.documents", "raw:$rawTarget", primary, documents, downloads))
            assertNull(resolveDocumentPath("com.android.providers.downloads.documents", "msd:42", primary, documents, downloads))
            assertNull(resolveDocumentPath("com.google.android.apps.docs.storage", "doc-1", primary, documents, downloads))
            assertTrue(Paths.get(rawTarget.toString()).isAbsolute)
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun p8_pathResolutionNeverEscapesVolumeRootAndFormatIsClean() {
        val root = createTempDirectory("nv-android-prop-")
        try {
            val primary = root.resolve("emulated/0").toAbsolutePath().normalize()
            val docs = primary.resolve("Documents").normalize()
            val dl = primary.resolve("Download").normalize()
            val storage = root.resolve("storage").toAbsolutePath().normalize()
            val sd = root.resolve("mnt/sd1").toAbsolutePath().normalize()
            val rng = Random(20261207_09)
            val segments = listOf("..", ".", "Pictures", "sub", "中文", "a b", "")

            repeat(200) {
                val vol = listOf("primary", "home", "SD1", "bad")[rng.nextInt(4)]
                val rel = (0..rng.nextInt(0, 5)).joinToString("/") { segments[rng.nextInt(segments.size)] }
                val resolved = resolveDocumentPath(
                    "com.android.externalstorage.documents", "$vol:$rel", primary, docs, dl, storage, mapOf("sd1" to sd),
                )
                if (resolved != null) {
                    val expectedRoot = when (vol) {
                        "primary" -> primary
                        "home" -> docs
                        "SD1" -> sd
                        else -> storage.resolve(vol)
                    }
                    assertTrue(resolved.startsWith(expectedRoot), "Escaped root: $resolved not under $expectedRoot")
                    val formatted = formatAndroidDisplayPath(resolved, primary, storage)
                    assertFalse("//" in formatted, "Double slash in $formatted")
                    assertFalse("Android / /" in formatted, "Awkward prefix in $formatted")
                }
            }
            assertEquals("内部存储", formatAndroidDisplayPath(primary, primary, storage))
            assertEquals("内部存储 / Pictures / Album", formatAndroidDisplayPath(primary.resolve("Pictures/Album"), primary, storage))
            assertEquals("存储卡 (ABCD-1234) / DCIM", formatAndroidDisplayPath(storage.resolve("ABCD-1234/DCIM"), primary, storage))
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
