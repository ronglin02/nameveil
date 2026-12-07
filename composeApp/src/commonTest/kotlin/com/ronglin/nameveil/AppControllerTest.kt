package com.ronglin.nameveil

import com.ronglin.nameveil.core.OperationMode
import com.ronglin.nameveil.core.PlatformGateway
import com.ronglin.nameveil.core.StorageItem
import com.ronglin.nameveil.core.StorageLocation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class AppControllerTest {
    @Test
    fun defaultSettingEnablesDirectAccessWhenPermissionGranted() {
        val gateway = FakePlatformGateway(granted = true)
        val controller = AppController(gateway)

        assertTrue(controller.settings.directFileAccess)
        assertTrue(controller.hasAllFilesAccess)
        assertTrue(controller.isDirectFileAccessActive)
        assertEquals(listOf(true), gateway.directAccessStates)
    }

    @Test
    fun missingPermissionShowsSwitchOffAndToggleRequestsPermission() {
        val gateway = FakePlatformGateway(granted = false, requestResult = true)
        val saved = mutableListOf<RunSettings>()
        val controller = AppController(gateway, saveSettings = { saved += it })

        assertTrue(controller.settings.directFileAccess)
        assertFalse(controller.hasAllFilesAccess)
        assertFalse(controller.isDirectFileAccessActive)
        assertEquals(listOf(false), gateway.directAccessStates)

        controller.updateDirectFileAccess(true)

        assertEquals(1, gateway.permissionRequests)
        assertFalse(controller.isDirectFileAccessActive)
        assertTrue(saved.last().directFileAccess)
        assertNull(controller.errorMessage)

        gateway.requestResult = false
        controller.updateDirectFileAccess(true)
        assertEquals(2, gateway.permissionRequests)
        assertNotNull(controller.errorMessage)
    }

    @Test
    fun refreshAllFilesAccessActivatesDirectModeAndInvalidatesStalePreview() = runTest {
        val gateway = FakePlatformGateway(granted = false)
        val controller = AppController(gateway)
        controller.updateMode(OperationMode.Transform)
        controller.updatePassword("pw")
        controller.chooseDirectory(this).join()
        controller.createPreview(this).join()
        assertNotNull(controller.plan)

        gateway.granted = true
        controller.refreshAllFilesAccess()

        assertTrue(controller.hasAllFilesAccess)
        assertTrue(controller.isDirectFileAccessActive)
        assertNull(controller.plan)
        assertEquals(true, gateway.directAccessStates.last())
    }

    @Test
    fun manualToggleOffAndOnUpdatesPreferenceAndPreview() = runTest {
        val gateway = FakePlatformGateway(granted = true)
        val saved = mutableListOf<RunSettings>()
        val controller = AppController(gateway, saveSettings = { saved += it })
        controller.updateMode(OperationMode.Transform)
        controller.updatePassword("pw")
        controller.chooseDirectory(this).join()
        controller.createPreview(this).join()
        assertNotNull(controller.plan)

        controller.updateDirectFileAccess(false)
        assertFalse(controller.settings.directFileAccess)
        assertFalse(controller.isDirectFileAccessActive)
        assertEquals(false, gateway.directAccessStates.last())
        assertEquals(false, saved.last().directFileAccess)
        assertNull(controller.plan)

        controller.updateDirectFileAccess(true)
        assertTrue(controller.settings.directFileAccess)
        assertTrue(controller.isDirectFileAccessActive)
        assertEquals(true, gateway.directAccessStates.last())
        assertEquals(0, gateway.permissionRequests)
    }
}

private class FakePlatformGateway(
    var granted: Boolean,
    var requestResult: Boolean = true,
) : PlatformGateway {
    val directAccessStates = mutableListOf<Boolean>()
    var permissionRequests = 0

    override val supportsAllFilesAccessControl: Boolean get() = true
    override fun hasAllFilesAccess(): Boolean = granted
    override fun requestAllFilesAccess(): Boolean {
        permissionRequests++
        return requestResult
    }

    override fun setDirectFileAccessEnabled(enabled: Boolean) {
        directAccessStates += enabled
    }

    override suspend fun pickDirectory(): StorageLocation = StorageLocation("/root", "root", "/root")

    override suspend fun listChildren(directoryId: String): List<StorageItem> = listOf(
        StorageItem("/root/photo.jpg", "photo.jpg", isDirectory = false),
    )

    override suspend fun readBytes(fileId: String): ByteArray = ByteArray(0)

    override suspend fun createFile(directoryId: String, name: String, mimeType: String, content: ByteArray): String =
        "$directoryId/$name"

    override suspend fun rename(itemId: String, newName: String): String = "/root/$newName"

    override suspend fun delete(fileId: String) {}

    override fun secureRandomBytes(size: Int): ByteArray = ByteArray(size) { 1 }

    override fun encryptAesGcm(
        plaintext: ByteArray,
        password: String,
        salt: ByteArray,
        nonce: ByteArray,
        iterations: Int,
        associatedData: ByteArray,
    ): ByteArray = plaintext

    override fun decryptAesGcm(
        ciphertext: ByteArray,
        password: String,
        salt: ByteArray,
        nonce: ByteArray,
        iterations: Int,
        associatedData: ByteArray,
    ): ByteArray = ciphertext

    override fun currentTimeMillis(): Long = 0L
}
