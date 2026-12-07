package com.ronglin.nameveil

import java.nio.file.Files
import java.nio.file.Paths
import java.util.Comparator
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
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
                resolveDocumentPath(
                    authority = "com.android.externalstorage.documents",
                    docId = "primary:Pictures/Album",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                    storageRoot = storage,
                ),
            )

            assertEquals(
                primary.normalize(),
                resolveDocumentPath(
                    authority = "com.android.externalstorage.documents",
                    docId = "primary:",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                    storageRoot = storage,
                ),
            )

            assertEquals(
                documents.resolve("Notes").normalize(),
                resolveDocumentPath(
                    authority = "com.android.externalstorage.documents",
                    docId = "home:Notes",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                    storageRoot = storage,
                ),
            )

            assertEquals(
                sdCard.resolve("DCIM/Camera").normalize(),
                resolveDocumentPath(
                    authority = "com.android.externalstorage.documents",
                    docId = "ABCD-1234:DCIM/Camera",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                    storageRoot = storage,
                    volumeRoots = mapOf("abcd-1234" to sdCard),
                ),
            )

            assertEquals(
                storage.resolve("ABCD-1234/DCIM").normalize(),
                resolveDocumentPath(
                    authority = "com.android.externalstorage.documents",
                    docId = "ABCD-1234:DCIM",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                    storageRoot = storage,
                ),
            )

            assertNull(
                resolveDocumentPath(
                    authority = "com.android.externalstorage.documents",
                    docId = "primary:../../escape",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                    storageRoot = storage,
                ),
            )
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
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

            assertEquals(
                downloads.normalize(),
                resolveDocumentPath(
                    authority = "com.android.providers.downloads.documents",
                    docId = "downloads",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                ),
            )

            assertEquals(
                rawTarget.toAbsolutePath().normalize(),
                resolveDocumentPath(
                    authority = "com.android.providers.downloads.documents",
                    docId = "raw:$rawTarget",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                ),
            )

            assertNull(
                resolveDocumentPath(
                    authority = "com.android.providers.downloads.documents",
                    docId = "msd:42",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                ),
            )

            assertNull(
                resolveDocumentPath(
                    authority = "com.google.android.apps.docs.storage",
                    docId = "doc-1",
                    primaryRoot = primary,
                    documentsRoot = documents,
                    downloadsRoot = downloads,
                ),
            )

            assertTrue(Paths.get(rawTarget.toString()).isAbsolute)
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }
}
