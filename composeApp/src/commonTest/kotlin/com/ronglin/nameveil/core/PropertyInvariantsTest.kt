package com.ronglin.nameveil.core

import com.ronglin.nameveil.AppController
import com.ronglin.nameveil.RunSettings
import kotlinx.coroutines.delay
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class PropertyInvariantsTest {
    @Test
    fun p1_arbitraryDirectoryTreeTransformAndRestoreIsBijection() = runTest {
        val rng = Random(20261207_01)
        repeat(120) { trial ->
            val caseSensitive = trial % 2 == 0
            val storage = PropertyMemoryStorage(caseSensitive)
            val crypto = DeterministicCrypto(trial)
            populateRandomTree(storage, rng, maxDepth = 3, maxChildrenPerDir = 5)
            val expectedSnapshot = storage.snapshotFiles()
            val expectedNonEmptyDirs = storage.nonEmptyDirectories()
            val recursive = rng.nextBoolean()
            val preserveExt = rng.nextBoolean()
            val workers = rng.nextInt(1, 9)
            val pw = randomPassword(rng)

            val engine = RenameEngine(storage, crypto, workers)
            if (expectedNonEmptyDirs.isEmpty() || (!recursive && storage.filesIn("/root").isEmpty())) {
                assertFailsWith<PlanException> {
                    engine.createPlan(storage.location, OperationMode.Transform, pw, recursive, preserveExt)
                }
                assertEquals(expectedSnapshot, storage.snapshotFiles())
                return@repeat
            }

            val transformPlan = engine.createPlan(storage.location, OperationMode.Transform, pw, recursive, preserveExt)
            assertEquals(0, crypto.encryptions)
            assertTrue(engine.execute(transformPlan).isSuccess)

            val restorePlan = engine.createPlan(storage.location, OperationMode.Restore, pw, recursive, preserveExt)
            assertTrue(engine.execute(restorePlan).isSuccess)
            assertEquals(expectedSnapshot, storage.snapshotFiles())
            assertTrue(storage.allConfigIds().isEmpty())
        }
    }

    @Test
    fun p2_counterexamplesCaseInsensitiveAndDirectoryCollisionsAreBlockedInPreview() = runTest {
        val rng = Random(20261207_02)
        val crypto = DeterministicCrypto(99)
        repeat(120) { trial ->
            val storage = PropertyMemoryStorage(caseSensitive = false)
            val engine = RenameEngine(storage, crypto, rng.nextInt(1, 5))
            when (trial % 4) {
                0 -> {
                    // C1a: case-variant config file blocks transform.
                    storage.addFile("/root", "photo.jpg", "data")
                    val variant = listOf("nameveil", "NameVeil", "nameveil.pending", "NAMEVEIL.Pending")[trial % 4]
                    storage.addFile("/root", variant, "junk")
                    val snap = storage.snapshotFiles()
                    assertFailsWith<PlanException> {
                        engine.createPlan(storage.location, OperationMode.Transform, "pw", false, false)
                    }
                    assertEquals(snap, storage.snapshotFiles())
                }
                1 -> {
                    // C1b: subdirectory named NAMEVEIL blocks transform.
                    storage.addFile("/root", "photo.jpg", "data")
                    storage.addDir("/root", if (trial % 2 == 0) "nameveil" else "NAMEVEIL.pending")
                    val snap = storage.snapshotFiles()
                    assertFailsWith<PlanException> {
                        engine.createPlan(storage.location, OperationMode.Transform, "pw", false, false)
                    }
                    assertEquals(snap, storage.snapshotFiles())
                }
                2 -> {
                    // C2: subdirectory occupies restore target name (case-insensitive).
                    storage.addFile("/root", "maskedName", "img")
                    storage.addDir("/root", "PHOTO.JPG")
                    val cfg = NameVeilConfigCodec.encrypt(
                        NameVeilConfigPayload(0, listOf(StoredNameMapping("maskedName", "photo.jpg"))),
                        "pw",
                        crypto,
                    )
                    storage.addBytes("/root", CONFIG_FILE_NAME, cfg)
                    val snap = storage.snapshotFiles()
                    assertFailsWith<PlanException> {
                        engine.createPlan(storage.location, OperationMode.Restore, "pw", false, false)
                    }
                    assertEquals(snap, storage.snapshotFiles())
                }
                else -> {
                    // C3: untracked file differing only in case occupies restore target.
                    storage.addFile("/root", "maskedName", "img")
                    storage.addFile("/root", "Photo.JPG", "untracked")
                    val cfg = NameVeilConfigCodec.encrypt(
                        NameVeilConfigPayload(0, listOf(StoredNameMapping("maskedName", "photo.jpg"))),
                        "pw",
                        crypto,
                    )
                    storage.addBytes("/root", CONFIG_FILE_NAME, cfg)
                    val snap = storage.snapshotFiles()
                    assertFailsWith<PlanException> {
                        engine.createPlan(storage.location, OperationMode.Restore, "pw", false, false)
                    }
                    assertEquals(snap, storage.snapshotFiles())
                }
            }
        }
    }

    @Test
    fun p3_configsWhoseCurrentNamesOverlapOriginalsAreRejectedUntouched() = runTest {
        val rng = Random(20261207_03)
        repeat(100) { trial ->
            val storage = PropertyMemoryStorage(caseSensitive = trial % 2 == 0)
            val crypto = DeterministicCrypto(trial)
            val names = (0 until rng.nextInt(2, 10)).map { "node_$it.dat" }
            names.forEach { storage.addFile("/root", it, it) }
            // Every permutation (cycles, fixed points, case flips) reuses some current name as an original.
            val targets = names.shuffled(rng).map { if (rng.nextBoolean()) it.uppercase() else it }
            val entries = names.zip(targets) { cur, orig -> StoredNameMapping(cur, orig) }
            storage.addBytes("/root", CONFIG_FILE_NAME, NameVeilConfigCodec.encrypt(NameVeilConfigPayload(0, entries), "pw", crypto))
            val snapshot = storage.snapshotFiles()
            assertFailsWith<PlanException> { RenameEngine(storage, crypto, rng.nextInt(1, 9)).createPlan(storage.location, OperationMode.Restore, "", false, false) }
            assertEquals(snapshot, storage.snapshotFiles())
        }
    }

    @Test
    fun p4_faultInjectionAtAnyStepRollsBackAtomically() = runTest {
        val rng = Random(20261207_04)
        repeat(50) { trial ->
            val crypto = DeterministicCrypto(trial)
            // Transform fault sweep across every failure point.
            val fileCount = rng.nextInt(2, 8)
            val baseStorage = PropertyMemoryStorage(caseSensitive = false)
            repeat(fileCount) { i -> baseStorage.addFile("/root", "Doc_$i.txt", "val-$i") }
            val initialSnapshot = baseStorage.snapshotFiles()

            for (failAt in 1..(fileCount + 1)) {
                val storage = baseStorage.copy()
                storage.failRenameAt = failAt
                val engine = RenameEngine(storage, crypto, rng.nextInt(1, 5))
                val plan = engine.createPlan(storage.location, OperationMode.Transform, "pw", false, false)
                assertFalse(engine.execute(plan).isSuccess)
                assertEquals(initialSnapshot, storage.snapshotFiles())
                assertTrue(storage.allConfigIds().isEmpty())
            }

            // Restore fault sweep across every failure point.
            val restoreBase = PropertyMemoryStorage(caseSensitive = false)
            val entries = (0 until fileCount).map { i ->
                restoreBase.addFile("/root", "f$i", "p-$i")
                StoredNameMapping("f$i", "orig-$i.txt")
            }
            restoreBase.addBytes("/root", CONFIG_FILE_NAME, NameVeilConfigCodec.encrypt(NameVeilConfigPayload(0, entries), "pw", crypto))
            val restoreSnapshot = restoreBase.snapshotFiles()
            val totalMoves = fileCount
            for (failAt in 1..totalMoves) {
                val storage = restoreBase.copy()
                storage.failRenameAt = failAt
                val engine = RenameEngine(storage, crypto, rng.nextInt(1, 5))
                val plan = engine.createPlan(storage.location, OperationMode.Restore, "pw", false, false)
                assertFalse(engine.execute(plan).isSuccess)
                assertEquals(restoreSnapshot, storage.snapshotFiles())
            }
        }
    }

    @Test
    fun p5_pendingConfigCrashSubsetsConvergeToOriginalState() = runTest {
        val rng = Random(20261207_05)
        repeat(100) { trial ->
            val storage = PropertyMemoryStorage(caseSensitive = false)
            val crypto = DeterministicCrypto(trial)
            val count = rng.nextInt(1, 10)
            repeat(count) { i -> storage.addFile("/root", "file_$i.jpg", "bytes-$i") }
            val initialSnapshot = storage.snapshotFiles()

            val engine = RenameEngine(storage, crypto, rng.nextInt(1, 5))
            val transformPlan = engine.createPlan(storage.location, OperationMode.Transform, "pw", false, false)
            val dirPlan = transformPlan.directories.single()
            storage.createFile(dirPlan.directoryId, PENDING_CONFIG_FILE_NAME, "application/octet-stream", dirPlan.buildPendingConfig!!.invoke())

            // Simulate crash after transforming a random subset of mappings.
            dirPlan.mappings.forEach { m ->
                if (rng.nextBoolean()) storage.rename(m.itemId, m.toName)
            }

            val restorePlan = engine.createPlan(storage.location, OperationMode.Restore, "pw", false, false)
            assertTrue(engine.execute(restorePlan).isSuccess)
            assertEquals(initialSnapshot, storage.snapshotFiles())
            assertTrue(storage.allConfigIds().isEmpty())
        }
    }

    @Test
    fun p6_appControllerPermissionStateMachineInvariantsHold() = runTest {
        val rng = Random(20261207_06)
        val gw = StateMachineGateway()
        val controller = AppController(gw)

        repeat(250) {
            when (rng.nextInt(6)) {
                0 -> {
                    gw.granted = rng.nextBoolean()
                    val prev = controller.isDirectFileAccessActive
                    controller.refreshAllFilesAccess()
                    if (prev != controller.isDirectFileAccessActive) assertNull(controller.plan)
                }
                1 -> {
                    controller.updateDirectFileAccess(true)
                    assertTrue(controller.settings.directFileAccess)
                }
                2 -> {
                    controller.updateDirectFileAccess(false)
                    assertFalse(controller.settings.directFileAccess)
                    assertFalse(controller.isDirectFileAccessActive)
                }
                3 -> {
                    controller.updateMode(OperationMode.Transform)
                    controller.updatePassword("pw")
                    controller.chooseDirectory(this).join()
                    controller.createPreview(this).join()
                    assertNotNull(controller.plan)
                }
                4 -> {
                    controller.promptInitialPermissionGuide()
                    assertTrue(controller.showPermissionGuide)
                    if (rng.nextBoolean()) controller.confirmPermissionGuide() else controller.dismissPermissionGuide()
                    assertFalse(controller.showPermissionGuide)
                }
                else -> {
                    controller.updateIncludeSubdirectories(rng.nextBoolean())
                }
            }
            assertEquals(controller.settings.directFileAccess && controller.hasAllFilesAccess, controller.isDirectFileAccessActive)
            assertEquals(controller.isDirectFileAccessActive, gw.directEnabled)
        }
    }

    @Test
    fun p9_rememberLastDirectoryPersistsValidLocationsAndClearsWhenDisabled() = runTest {
        val rng = Random(20261207_10)
        val gw = PersistingStateGateway()
        var persisted = RunSettings()
        var controller = AppController(gw, persisted) { persisted = it }
        assertTrue(controller.settings.rememberLastDirectory)

        repeat(200) { step ->
            when (rng.nextInt(5)) {
                0 -> {
                    val useUri = rng.nextBoolean()
                    val candidate = if (useUri) "content://com.android.externalstorage.documents/tree/primary%3APic$step/document/primary%3APic$step"
                    else "/storage/emulated/0/Pictures/Dir$step"
                    gw.validRoots += candidate
                    gw.nextPick = StorageLocation(candidate, "Dir$step", "内部存储 / Pictures / Dir$step")
                    controller.chooseDirectory(this).join()
                    assertEquals(gw.nextPick, controller.location)
                    if (controller.settings.rememberLastDirectory) assertEquals(gw.nextPick, persisted.savedLocation)
                }
                1 -> controller.updateRememberLastDirectory(rng.nextBoolean())
                2 -> {
                    val target = gw.validRoots.firstOrNull()
                    if (target != null) gw.validRoots.remove(target)
                }
                3 -> {
                    gw.granted = rng.nextBoolean()
                    controller.refreshAllFilesAccess()
                }
                else -> {
                    // Simulate cold restart.
                    controller = AppController(gw, persisted) { persisted = it }
                }
            }

            if (!controller.settings.rememberLastDirectory) {
                assertNull(persisted.savedLocation)
                val restarted = AppController(gw, persisted) { persisted = it }
                assertNull(restarted.location)
            } else {
                val expected = persisted.savedLocation?.let { gw.validateSavedLocation(it) }
                val restarted = AppController(gw, persisted) { persisted = it }
                assertEquals(expected, restarted.location)
            }
        }
    }

    @Test
    fun p10_caseSensitiveDirectoryWithCaseOnlyDuplicatesRoundTrips() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = true)
        storage.addFile("/root", "a.txt", "lower"); storage.addFile("/root", "A.txt", "upper")
        val snapshot = storage.snapshotFiles()
        val engine = RenameEngine(storage, DeterministicCrypto(10), 2)
        assertTrue(engine.execute(engine.createPlan(storage.location, OperationMode.Transform, "pw", false, false)).isSuccess)
        // Interrupt half way: a restored "a.txt" must not block its case-variant sibling "A.txt".
        val first = engine.createPlan(storage.location, OperationMode.Restore, "", false, false).mappings.first()
        storage.rename(first.itemId, first.toName)
        assertTrue(engine.execute(engine.createPlan(storage.location, OperationMode.Restore, "", false, false)).isSuccess)
        assertEquals(snapshot, storage.snapshotFiles())
    }

    @Test
    fun p11_unreadablePendingConfigIsCleanedOnlyWhenNoFileWasRenamed() = runTest {
        for (renamed in listOf(false, true)) {
            val storage = PropertyMemoryStorage(caseSensitive = false)
            storage.addFile("/root", "photo.jpg", "img")
            if (renamed) storage.addFile("/root", "Ab3dE5gH7jK9mN1pQ3sT", "already hidden")
            storage.addBytes("/root", PENDING_CONFIG_FILE_NAME, "{\"format\":\"nameveil-con".encodeToByteArray())
            val engine = RenameEngine(storage, DeterministicCrypto(11), 1)
            if (renamed) {
                assertFailsWith<PlanException> { engine.createPlan(storage.location, OperationMode.Restore, "", false, false) }
                assertEquals(1, storage.allConfigIds().size)
            } else {
                val plan = engine.createPlan(storage.location, OperationMode.Restore, "", false, false)
                assertTrue(plan.mappings.isEmpty())
                assertTrue(engine.execute(plan).isSuccess)
                assertTrue(storage.allConfigIds().isEmpty())
                assertEquals(mapOf("/root/photo.jpg" to "img"), storage.snapshotFiles())
            }
        }
    }

    @Test
    fun p12_progressIsMonotonicAndBadDirectoriesAreSkippedNotFatal() = runTest {
        val rng = Random(20261207_12)
        repeat(40) { trial ->
            val storage = PropertyMemoryStorage(caseSensitive = false)
            val dirs = (0 until rng.nextInt(2, 6)).map { storage.addDir("/root", "d$it") }
            dirs.forEach { d -> repeat(rng.nextInt(1, 5)) { storage.addFile(d, "f$it.jpg", "$d-$it") } }
            storage.addFile(dirs.last(), CONFIG_FILE_NAME, "stale") // this directory cannot be hidden again
            val engine = RenameEngine(storage, DeterministicCrypto(trial), rng.nextInt(1, 4))
            val plan = engine.createPlan(storage.location, OperationMode.Transform, "pw", true, false)
            assertEquals(dirs.size - 1, plan.directories.size)
            assertEquals(1, plan.skipped.size)
            storage.failRenameAt = rng.nextInt(1, plan.mappings.size + 2)
            val seen = mutableListOf<Int>()
            engine.execute(plan) { seen += it.completedFiles }
            assertEquals(seen.sorted(), seen)
            assertEquals(plan.mappings.size, seen.last())
        }
    }

    @Test
    fun p13_directoriesRunInParallelUpToWorkerLimit() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = false)
        repeat(6) { d -> val dir = storage.addDir("/root", "d$d"); repeat(3) { storage.addFile(dir, "f$it", "x") } }
        var active = 0; var peak = 0
        val slow = object : StorageGateway by storage {
            override suspend fun rename(itemId: String, newName: String): String {
                active++; peak = maxOf(peak, active); delay(10); active--
                return storage.rename(itemId, newName)
            }
        }
        for (workers in listOf(1, 3, 8)) {
            peak = 0
            val engine = RenameEngine(slow, DeterministicCrypto(workers), workers)
            assertTrue(engine.execute(engine.createPlan(storage.location, OperationMode.Transform, "pw", true, false)).isSuccess)
            assertEquals(minOf(workers, 6), peak)
            assertTrue(engine.execute(engine.createPlan(storage.location, OperationMode.Restore, "", true, false)).isSuccess)
        }
    }

    @Test
    fun p14_preservedExtensionsNeverPushNamesPast255Bytes() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = false)
        listOf("a." + "中".repeat(80), "b.jpeg", "c.tar.gz", "d.").forEach { storage.addFile("/root", it, it) }
        val plan = RenameEngine(storage, DeterministicCrypto(14), 1).createPlan(storage.location, OperationMode.Transform, "pw", false, true)
        assertTrue(plan.mappings.all { it.toName.encodeToByteArray().size <= 255 })
        assertEquals(setOf("", ".jpeg", ".gz"), plan.mappings.mapTo(mutableSetOf()) { it.toName.drop(20) })
    }

    @Test
    fun p15_restoreAutofillsPasswordAndRememberedPasswordSurvivesRestart() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = false)
        storage.addFile("/root", "photo.jpg", "img")
        val crypto = DeterministicCrypto(15)
        RenameEngine(storage, crypto, 1).let { it.execute(it.createPlan(storage.location, OperationMode.Transform, "old-pw", false, false)) }
        val gateway = object : PlatformGateway, StorageGateway by storage, CryptoSupport by crypto {}
        var persisted = RunSettings()
        val controller = AppController(gateway, persisted) { persisted = it }
        controller.chooseDirectory(this).join()
        controller.createPreview(this).join()
        assertEquals("old-pw", controller.password)
        assertEquals("old-pw", persisted.savedPassword)
        controller.execute(this)!!.join()
        assertTrue(controller.report!!.isSuccess)
        // A cold start pre-fills the remembered password, so hiding again needs no typing.
        val restarted = AppController(gateway, persisted) { persisted = it }
        assertEquals("old-pw", restarted.password)
        restarted.updateRememberPassword(false)
        assertNull(persisted.savedPassword)
    }

    @Test
    fun p16_planCannotBeInvalidatedWhileExecuting() = runTest {
        val controller = AppController(StateMachineGateway())
        controller.updateMode(OperationMode.Transform); controller.updatePassword("pw")
        controller.chooseDirectory(this).join(); controller.createPreview(this).join()
        val job = controller.execute(this)!!
        controller.updatePassword("other"); controller.updateMode(OperationMode.Restore)
        assertEquals("pw", controller.password)
        assertFalse(controller.canClose()) // the desktop window refuses to close mid-run
        job.join()
        assertFalse(controller.isBusy)
        assertNotNull(controller.report)
        assertTrue(controller.canClose())
    }

    @Test
    fun p19_unreadableSubdirectoryIsSkippedInsteadOfFailingThePreview() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = false)
        storage.addFile("/root", "a.jpg", "a")
        val locked = storage.addDir("/root", "Android"); storage.addFile(locked, "x", "x")
        val gateway = object : StorageGateway by storage {
            override suspend fun listChildren(directoryId: String) = if (directoryId == locked) throw IllegalStateException("Permission denied") else storage.listChildren(directoryId)
        }
        val plan = RenameEngine(gateway, DeterministicCrypto(19), 2).createPlan(storage.location, OperationMode.Transform, "pw", true, false)
        assertEquals(listOf("/root"), plan.directories.map { it.directoryId })
        assertTrue(plan.skipped.single().startsWith("root/Android"))
    }

    @Test
    fun p20_restoreWhoseNamesDoNotMatchOnDiskFailsAndKeepsTheConfig() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = false)
        storage.addFile("/root", "photo.jpg", "img")
        val crypto = DeterministicCrypto(20)
        RenameEngine(storage, crypto, 1).let { it.execute(it.createPlan(storage.location, OperationMode.Transform, "pw", false, false)) }
        // Like SAF's buildUniqueFile: the provider silently stores a different name.
        val renaming = object : StorageGateway by storage {
            override suspend fun rename(itemId: String, newName: String) = storage.rename(itemId, newName.replace(".jpg", " (1).jpg"))
        }
        val engine = RenameEngine(renaming, crypto, 1)
        val report = engine.execute(engine.createPlan(storage.location, OperationMode.Restore, "", false, false))
        assertFalse(report.isSuccess)
        assertEquals(1, storage.allConfigIds().size)
    }

    @Test
    fun p21_pendingConfigFromNewerVersionIsNeverCleanedAsCorrupt() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = false)
        storage.addFile("/root", "photo.jpg", "img")
        storage.addFile("/root", PENDING_CONFIG_FILE_NAME, """{"format":"nameveil-config","version":2,"futureField":true}""")
        assertFailsWith<PlanException> { RenameEngine(storage, DeterministicCrypto(21), 1).createPlan(storage.location, OperationMode.Restore, "", false, false) }
        assertEquals(1, storage.allConfigIds().size)
    }

    @Test
    fun p22_caseOnlyDuplicateOriginalsAreRejectedOnCaseInsensitivePlatforms() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = true)
        storage.addFile("/root", "a.txt", "lower"); storage.addFile("/root", "A.txt", "upper")
        val crypto = DeterministicCrypto(22)
        RenameEngine(storage, crypto, 1).let { it.execute(it.createPlan(storage.location, OperationMode.Transform, "pw", false, false)) }
        val windowsLike = object : StorageGateway by storage { override val caseInsensitiveNames = true }
        val snapshot = storage.snapshotFiles()
        assertFailsWith<PlanException> { RenameEngine(windowsLike, crypto, 1).createPlan(storage.location, OperationMode.Restore, "", false, false) }
        assertEquals(snapshot, storage.snapshotFiles())
    }

    @Test
    fun p23_passwordFieldFollowsTheNumberOfStoredPasswords() = runTest {
        val storage = PropertyMemoryStorage(caseSensitive = false)
        val crypto = DeterministicCrypto(23)
        val gateway = object : PlatformGateway, StorageGateway by storage, CryptoSupport by crypto {}
        // Only a corrupt pending config: no password to read, so neither a warning nor a change.
        storage.addFile("/root", "photo.jpg", "img"); storage.addFile("/root", PENDING_CONFIG_FILE_NAME, "{broken")
        val controller = AppController(gateway, RunSettings(savedPassword = "kept"))
        controller.chooseDirectory(this).join(); controller.createPreview(this).join()
        assertNotNull(controller.plan); assertNull(controller.infoMessage); assertEquals("kept", controller.password)
        controller.execute(this)!!.join()
        // Two directories hidden with different passwords: the stale password must not linger.
        for ((dir, pw) in listOf("one" to "p1", "two" to "p2")) {
            val d = storage.addDir("/root", dir); storage.addFile(d, "f.jpg", dir)
            val e = RenameEngine(storage, crypto, 1)
            e.execute(e.createPlan(StorageLocation(d, dir, d), OperationMode.Transform, pw, false, false))
        }
        controller.createPreview(this).join()
        assertEquals("", controller.password)
        assertNotNull(controller.infoMessage)
    }

    private fun populateRandomTree(storage: PropertyMemoryStorage, rng: Random, maxDepth: Int, maxChildrenPerDir: Int) {
        val samples = listOf("旅行照片.jpg", "report final.pdf", "a.b.c.tar.gz", "noext", "123", "文档🔐.txt")
        fun populate(dirId: String, depth: Int) {
            val nFiles = rng.nextInt(0, maxChildrenPerDir)
            repeat(nFiles) { idx ->
                val base = samples[rng.nextInt(samples.size)]
                val name = "${depth}_${idx}_$base"
                if (!storage.exists(dirId, name)) storage.addFile(dirId, name, "payload-$depth-$idx-${rng.nextInt()}")
            }
            if (depth < maxDepth) {
                val nDirs = rng.nextInt(0, 3)
                repeat(nDirs) { idx ->
                    val name = "sub_${depth}_$idx"
                    if (!storage.exists(dirId, name)) {
                        val subId = storage.addDir(dirId, name)
                        populate(subId, depth + 1)
                    }
                }
            }
        }
        populate("/root", 0)
    }

    private fun randomPassword(rng: Random): String = buildString {
        val chars = "abcABC123中文🔐!@#"
        repeat(rng.nextInt(1, 12)) { append(chars[rng.nextInt(chars.length)]) }
    }
}

private class DeterministicCrypto(seed: Int) : CryptoSupport {
    var encryptions = 0
    private val rng = Random(seed)

    override fun secureRandomBytes(size: Int) = ByteArray(size).also { rng.nextBytes(it) }
    private fun key(pw: String, salt: ByteArray, nonce: ByteArray, aad: ByteArray) =
        (pw.encodeToByteArray() + salt + nonce + aad).foldIndexed(ByteArray(16)) { i, acc, b ->
            acc.also { it[i % 16] = (it[i % 16].toInt() xor (b.toInt() + i * 17)).toByte() }
        }

    override fun encryptAesGcm(plaintext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray): ByteArray {
        encryptions++
        val k = key(password, salt, nonce, associatedData)
        return k.copyOfRange(0, 8) + ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor k[i % k.size].toInt()).toByte() }
    }

    override fun decryptAesGcm(ciphertext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray): ByteArray {
        val k = key(password, salt, nonce, associatedData)
        check(ciphertext.copyOfRange(0, 8).contentEquals(k.copyOfRange(0, 8)))
        return ByteArray(ciphertext.size - 8) { i -> (ciphertext[i + 8].toInt() xor k[i % k.size].toInt()).toByte() }
    }

    override fun currentTimeMillis() = 1_700_000_000_000L
}

private class PropertyMemoryStorage(private val caseSensitive: Boolean) : StorageGateway {
    val location = StorageLocation("/root", "root", "/root")
    var failRenameAt: Int? = null
    private var renames = 0
    private val nodes = linkedMapOf("/root" to Node("/root", "root", "", true, ByteArray(0)))

    data class Node(var id: String, var name: String, val parentId: String, val isDirectory: Boolean, val content: ByteArray)

    fun copy(): PropertyMemoryStorage = PropertyMemoryStorage(caseSensitive).also { c ->
        c.nodes.clear()
        nodes.forEach { (k, v) -> c.nodes[k] = v.copy(content = v.content.copyOf()) }
    }

    private fun key(id: String) = if (caseSensitive) id else id.lowercase()
    private fun findByKey(id: String) = nodes.entries.firstOrNull { key(it.key) == key(id) }
    fun exists(parentId: String, name: String) = findByKey("$parentId/$name") != null
    fun addDir(parentId: String, name: String): String = "$parentId/$name".also { nodes[it] = Node(it, name, parentId, true, ByteArray(0)) }
    fun addFile(parentId: String, name: String, text: String) = addBytes(parentId, name, text.encodeToByteArray())
    fun addBytes(parentId: String, name: String, bytes: ByteArray) { "$parentId/$name".let { nodes[it] = Node(it, name, parentId, false, bytes) } }
    fun filesIn(dirId: String) = nodes.values.filter { !it.isDirectory && it.parentId == dirId }
    fun nonEmptyDirectories() = nodes.values.filter { !it.isDirectory }.mapTo(mutableSetOf()) { it.parentId }
    fun allConfigIds() = nodes.values.filter { !it.isDirectory && it.name.lowercase() in setOf("nameveil", "nameveil.pending") }.map { it.id }
    fun snapshotFiles(): Map<String, String> = nodes.values.filter { !it.isDirectory }.associate { it.id to it.content.decodeToString() }

    override suspend fun pickDirectory() = location
    override suspend fun listChildren(directoryId: String) = nodes.values.filter { it.parentId == directoryId }.map { StorageItem(it.id, it.name, it.isDirectory) }
    override suspend fun readBytes(fileId: String) = findByKey(fileId)!!.value.content
    override suspend fun createFile(directoryId: String, name: String, mimeType: String, content: ByteArray): String {
        val id = "$directoryId/$name"
        check(findByKey(id) == null) { "已存在：$name" }
        nodes[id] = Node(id, name, directoryId, false, content)
        return id
    }

    override suspend fun rename(itemId: String, newName: String): String {
        renames++
        if (failRenameAt == renames) error("injected failure at $renames")
        val entry = findByKey(itemId) ?: error("missing $itemId")
        val node = entry.value
        val newId = "${node.parentId}/$newName"
        val existing = findByKey(newId)
        check(existing == null || existing.key == entry.key) { "collision $newName" }
        nodes.remove(entry.key)
        node.id = newId; node.name = newName
        nodes[newId] = node
        return newId
    }

    override suspend fun delete(fileId: String) {
        val entry = findByKey(fileId) ?: error("missing $fileId")
        nodes.remove(entry.key)
    }
}

private class StateMachineGateway : PlatformGateway {
    var granted = false
    var directEnabled = false
    override val supportsAllFilesAccessControl = true
    override fun hasAllFilesAccess() = granted
    override fun requestAllFilesAccess() = true
    override fun setDirectFileAccessEnabled(enabled: Boolean) { directEnabled = enabled }
    override suspend fun pickDirectory() = StorageLocation("/root", "root", "/root")
    override suspend fun listChildren(directoryId: String) = listOf(StorageItem("/root/a.jpg", "a.jpg", false))
    override suspend fun readBytes(fileId: String) = ByteArray(0)
    override suspend fun createFile(directoryId: String, name: String, mimeType: String, content: ByteArray) = "$directoryId/$name"
    override suspend fun rename(itemId: String, newName: String) = "/root/$newName"
    override suspend fun delete(fileId: String) {}
    override fun secureRandomBytes(size: Int) = ByteArray(size) { 1 }
    override fun encryptAesGcm(plaintext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray) = plaintext
    override fun decryptAesGcm(ciphertext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray) = ciphertext
    override fun currentTimeMillis() = 0L
}

private class PersistingStateGateway : PlatformGateway {
    var granted = true
    var directEnabled = true
    val validRoots = linkedSetOf<String>()
    var nextPick: StorageLocation = StorageLocation("/storage/emulated/0/Pictures/Default", "Default", "内部存储 / Pictures / Default")

    override val supportsAllFilesAccessControl = true
    override fun hasAllFilesAccess() = granted
    override fun requestAllFilesAccess() = true
    override fun setDirectFileAccessEnabled(enabled: Boolean) { directEnabled = enabled }
    override fun validateSavedLocation(location: StorageLocation): StorageLocation? {
        if (location.rootId !in validRoots) return null
        if (!location.rootId.startsWith("content://") && !directEnabled) return null
        return location
    }

    override suspend fun pickDirectory(): StorageLocation {
        validRoots += nextPick.rootId
        return nextPick
    }

    override suspend fun listChildren(directoryId: String) = emptyList<StorageItem>()
    override suspend fun readBytes(fileId: String) = ByteArray(0)
    override suspend fun createFile(directoryId: String, name: String, mimeType: String, content: ByteArray) = "$directoryId/$name"
    override suspend fun rename(itemId: String, newName: String) = "$itemId/$newName"
    override suspend fun delete(fileId: String) {}
    override fun secureRandomBytes(size: Int) = ByteArray(size) { 1 }
    override fun encryptAesGcm(plaintext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray) = plaintext
    override fun decryptAesGcm(ciphertext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray) = ciphertext
    override fun currentTimeMillis() = 0L
}
