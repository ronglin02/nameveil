package com.ronglin.nameveil

import com.ronglin.nameveil.core.*
import java.io.File
import java.nio.file.*
import java.security.SecureRandom
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

// The platform PBKDF2 is native on Android (Conscrypt) and measurably faster than a hand-written HMAC loop.
internal fun derivePbkdf2Sha256(password: String, salt: ByteArray, iterations: Int): ByteArray {
    // Match the original UTF-8 encoding even for malformed surrogate pairs.
    val chars = password.encodeToByteArray().decodeToString().toCharArray()
    val spec = PBEKeySpec(chars, salt, iterations, 256)
    chars.fill('\u0000')
    return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
}

private data class KeyCacheKey(val password: String, val saltHex: String, val iterations: Int)

private object Pbkdf2KeyCache {
    private val entries = object : LinkedHashMap<KeyCacheKey, ByteArray>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<KeyCacheKey, ByteArray>) =
            (size > 16).also { if (it) eldest.value.fill(0) }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun getOrDerive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val key = KeyCacheKey(password, salt.toHexString(), iterations)
        synchronized(entries) { entries[key]?.let { return it.copyOf() } }
        val derived = derivePbkdf2Sha256(password, salt, iterations)
        synchronized(entries) {
            entries[key]?.let { derived.fill(0); return it.copyOf() }
            entries[key] = derived.copyOf()
        }
        return derived
    }
}

abstract class JvmPlatformGateway : PlatformGateway {
    private val secureRandom = SecureRandom()

    override fun secureRandomBytes(size: Int) = ByteArray(size).also(secureRandom::nextBytes)
    override fun prewarmKey(password: String, salt: ByteArray, iterations: Int) {
        Pbkdf2KeyCache.getOrDerive(password, salt, iterations).fill(0)
    }
    override fun encryptAesGcm(plaintext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray) =
        aesGcm(Cipher.ENCRYPT_MODE, plaintext, password, salt, nonce, iterations, associatedData)
    override fun decryptAesGcm(ciphertext: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray) =
        aesGcm(Cipher.DECRYPT_MODE, ciphertext, password, salt, nonce, iterations, associatedData)
    override fun currentTimeMillis() = System.currentTimeMillis()

    private fun aesGcm(mode: Int, input: ByteArray, password: String, salt: ByteArray, nonce: ByteArray, iterations: Int, associatedData: ByteArray): ByteArray {
        val keyBytes = Pbkdf2KeyCache.getOrDerive(password, salt, iterations)
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(associatedData)
                doFinal(input)
            }
        } finally {
            keyBytes.fill(0)
        }
    }
}

internal object NioStorage {
    private fun validateName(name: String) {
        require('/' !in name && (File.separatorChar == '/' || '\\' !in name)) { "文件名不能包含路径分隔符" }
    }

    fun listChildren(directory: Path): List<StorageItem> {
        require(Files.isDirectory(directory)) { "目录不存在或无法读取：$directory" }
        return Files.newDirectoryStream(directory).use { stream ->
            stream.map { child ->
                StorageItem(child.toAbsolutePath().normalize().toString(), child.fileName.toString(), Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS))
            }.toList()
        }
    }

    fun readBytes(file: Path): ByteArray = Files.readAllBytes(file)

    fun createFile(directory: Path, name: String, content: ByteArray): String {
        validateName(name)
        val dir = directory.toAbsolutePath().normalize()
        val target = dir.resolve(name).normalize()
        require(target.parent == dir) { "文件名无效：$name" }
        try {
            FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) ch.write(buffer)
                ch.force(true)
            }
        } catch (error: Exception) {
            if (error !is FileAlreadyExistsException) runCatching { Files.deleteIfExists(target) } // never delete someone else's file
            throw error
        }
        // Make the new entry durable before any rename depends on it. Windows cannot open directories (NTFS journals it anyway).
        runCatching { FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) } }
        return target.toString()
    }

    fun rename(source: Path, newName: String): String {
        validateName(newName)
        val parent = requireNotNull(source.parent) { "无法定位目标目录：$source" }.toAbsolutePath().normalize()
        val target = parent.resolve(newName).normalize()
        require(target.parent == parent) { "文件名无效：$newName" }
        Files.move(source, target)
        return target.toString()
    }

    fun delete(file: Path) = Files.delete(file)
}
