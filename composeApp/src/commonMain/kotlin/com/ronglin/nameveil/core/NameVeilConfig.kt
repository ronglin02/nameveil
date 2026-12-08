package com.ronglin.nameveil.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

const val CONFIG_FILE_NAME = "NAMEVEIL"
const val PENDING_CONFIG_FILE_NAME = "NAMEVEIL.pending"
const val CONFIG_KDF_ITERATIONS = 100_000
private const val CONFIG_ASSOCIATED_DATA = "nameveil-config-v1"

/** A well-formed config this build cannot read (newer version or algorithm). Never treated as corruption. */
class UnsupportedConfigException(message: String) : IllegalArgumentException(message)

@Serializable
data class StoredNameMapping(val currentName: String, val originalName: String)

/** 外层固定格式。recoveryPassword 是刻意保留的“君子模式”找回字段。 */
@Serializable
data class NameVeilConfigEnvelope(
    val format: String = "nameveil-config",
    val version: Int = 1,
    val recoveryPassword: String,
    val kdf: String = "PBKDF2-HMAC-SHA256",
    val iterations: Int,
    val salt: String,
    val cipher: String = "AES-256-GCM",
    val nonce: String,
    val ciphertext: String,
)

@Serializable
data class NameVeilConfigPayload(val createdAtEpochMs: Long, val entries: List<StoredNameMapping>)

@OptIn(ExperimentalStdlibApi::class)
object NameVeilConfigCodec {
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }

    fun encrypt(payload: NameVeilConfigPayload, password: String, crypto: CryptoSupport, salt: ByteArray = crypto.secureRandomBytes(16)): ByteArray {
        val nonce = crypto.secureRandomBytes(12)
        val plaintext = json.encodeToString(payload).encodeToByteArray()
        val ciphertext = crypto.encryptAesGcm(plaintext, password, salt, nonce, CONFIG_KDF_ITERATIONS, CONFIG_ASSOCIATED_DATA.encodeToByteArray())
        plaintext.fill(0)
        return json.encodeToString(
            NameVeilConfigEnvelope(recoveryPassword = password, iterations = CONFIG_KDF_ITERATIONS, salt = salt.toHexString(), nonce = nonce.toHexString(), ciphertext = ciphertext.toHexString()),
        ).encodeToByteArray()
    }

    fun decrypt(bytes: ByteArray, password: String, crypto: CryptoSupport): NameVeilConfigPayload {
        val env = decodeEnvelope(bytes)
        val plaintext = try {
            crypto.decryptAesGcm(env.ciphertext.hexToByteArray(), password, env.salt.hexToByteArray(), env.nonce.hexToByteArray(), env.iterations, CONFIG_ASSOCIATED_DATA.encodeToByteArray())
        } catch (_: Exception) {
            throw IllegalArgumentException("密码错误或配置文件已损坏")
        }
        return try { json.decodeFromString<NameVeilConfigPayload>(plaintext.decodeToString()) } finally { plaintext.fill(0) }
    }

    fun recoverPassword(bytes: ByteArray) = decodeEnvelope(bytes).recoveryPassword

    /** Format and version are checked before strict decoding, so a newer config with extra fields is "unsupported", not "corrupt". */
    private fun decodeEnvelope(bytes: ByteArray): NameVeilConfigEnvelope {
        val corrupt = { IllegalArgumentException("配置文件已损坏或不是 NameVeil 配置") }
        val obj = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrElse { throw corrupt() }
        fun field(name: String) = (obj[name] as? JsonPrimitive)?.contentOrNull
        if (field("format") != "nameveil-config" || field("version") != "1") throw UnsupportedConfigException("不支持的 NameVeil 配置格式或版本")
        return runCatching { json.decodeFromJsonElement<NameVeilConfigEnvelope>(obj) }.getOrElse { throw corrupt() }.apply {
            if (kdf != "PBKDF2-HMAC-SHA256" || cipher != "AES-256-GCM") throw UnsupportedConfigException("不支持的配置加密算法")
            if (iterations !in 100_000..2_000_000) throw UnsupportedConfigException("配置 KDF 参数超出支持范围")
            require(recoveryPassword.isNotEmpty()) { "配置中没有可找回的密码" }
        }
    }
}
