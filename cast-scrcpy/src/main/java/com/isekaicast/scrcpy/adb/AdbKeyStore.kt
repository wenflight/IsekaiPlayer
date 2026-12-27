package com.isekaicast.scrcpy.adb

import android.content.Context
import dadb.AdbKeyPair
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher

/**
 * 复用既有 dadb RSA 密钥对文件（手机无需重新授权），
 * 同时供 FastAdbClient 直接进行 ADB_AUTH 签名与公钥发送。
 */
data class AdbRsaCredentials(
    val privateKey: PrivateKey,
    val publicKeyWithNull: ByteArray
) {
    fun signToken(token: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        cipher.update(SIGNATURE_PADDING)
        return cipher.doFinal(token)
    }

    companion object {
        // 标准 PKCS#1 v1.5 SHA-1 DigestInfo 填充（236 字节，与 dadb.AdbKeyPair 逐字节一致）
        private val SIGNATURE_PADDING: ByteArray = ByteArray(236).apply {
            this[0] = 0x00
            this[1] = 0x01
            for (i in 2 until 220) {
                this[i] = 0xFF.toByte()
            }
            this[220] = 0x00
            val digestInfo = byteArrayOf(
                0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E,
                0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14
            )
            System.arraycopy(digestInfo, 0, this, 221, digestInfo.size)
        }
    }
}

/**
 * 在电视本地私有目录持久化 ADB RSA 密钥对。
 * 手机首次弹窗勾选“一律允许”后，后续重连完全免授权。
 */
object AdbKeyStore {
    private const val PRIVATE_KEY_NAME = "isekaicast_adbkey"
    private const val PUBLIC_KEY_NAME = "isekaicast_adbkey.pub"
    private const val PKCS8_PREFIX = "-----BEGIN PRIVATE KEY-----"
    private const val PKCS8_SUFFIX = "-----END PRIVATE KEY-----"

    @Synchronized
    fun loadOrCreate(context: Context): AdbKeyPair {
        val (privateKey, publicKey) = ensureKeyFiles(context)
        return AdbKeyPair.read(privateKey, publicKey)
    }

    @Synchronized
    fun loadCredentials(context: Context): AdbRsaCredentials {
        val (privateKeyFile, publicKeyFile) = ensureKeyFiles(context)
        val privateKey = parsePkcs8PrivateKey(privateKeyFile.readBytes())
        val rawPub = publicKeyFile.readBytes()
        val pubWithNull = rawPub.copyOf(rawPub.size + 1)
        return AdbRsaCredentials(privateKey = privateKey, publicKeyWithNull = pubWithNull)
    }

    private fun parsePkcs8PrivateKey(pemBytes: ByteArray): PrivateKey {
        val pem = String(pemBytes, StandardCharsets.UTF_8)
        val base64Body = pem
            .replace(PKCS8_PREFIX, "")
            .replace(PKCS8_SUFFIX, "")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
        val derBytes = Base64.getDecoder().decode(base64Body)
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(derBytes))
    }

    private fun ensureKeyFiles(context: Context): Pair<File, File> {
        val dir = File(context.filesDir, "adb_keys").apply { mkdirs() }
        val privateKey = File(dir, PRIVATE_KEY_NAME)
        val publicKey = File(dir, PUBLIC_KEY_NAME)
        if (!privateKey.exists() || !publicKey.exists()) {
            AdbKeyPair.generate(privateKey, publicKey)
        }
        return privateKey to publicKey
    }
}
