package com.isekaicast.scrcpy.adb

import android.content.Context
import dadb.AdbKeyPair
import java.io.File

/**
 * 在电视本地私有目录持久化 ADB RSA 密钥对。
 * 手机首次弹窗勾选“一律允许”后，后续重连完全免授权。
 */
object AdbKeyStore {
    private const val PRIVATE_KEY_NAME = "isekaicast_adbkey"
    private const val PUBLIC_KEY_NAME = "isekaicast_adbkey.pub"

    @Synchronized
    fun loadOrCreate(context: Context): AdbKeyPair {
        val dir = File(context.filesDir, "adb_keys").apply { mkdirs() }
        val privateKey = File(dir, PRIVATE_KEY_NAME)
        val publicKey = File(dir, PUBLIC_KEY_NAME)
        if (!privateKey.exists() || !publicKey.exists()) {
            AdbKeyPair.generate(privateKey, publicKey)
        }
        return AdbKeyPair.read(privateKey, publicKey)
    }
}
