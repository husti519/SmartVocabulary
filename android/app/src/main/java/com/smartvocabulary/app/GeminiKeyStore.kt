package com.smartvocabulary.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal val GeminiKeyFormat = Regex("AIza[A-Za-z0-9_-]{20,508}")

internal class GeminiKeyStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "gemini-keys")

    @Synchronized
    fun hasKey(accountId: String): Boolean = file(accountAlias(accountId)).baseFile.exists()

    @Synchronized
    fun read(accountId: String): String? {
        val alias = accountAlias(accountId)
        val contents = file(alias).takeIf { it.baseFile.exists() }?.readFully() ?: return null
        require(contents.size > IV_BYTES + TAG_BYTES)
        val key = requireNotNull(openKeystore().getKey(alias, null) as? SecretKey)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, contents, 0, IV_BYTES))
        cipher.updateAAD(alias.encodeToByteArray())
        return cipher.doFinal(contents, IV_BYTES, contents.size - IV_BYTES).decodeToString()
    }

    @Synchronized
    fun write(accountId: String, apiKey: String) {
        require(GeminiKeyFormat.matches(apiKey))
        val alias = accountAlias(accountId)
        val key = openKeystore().getKey(alias, null) as? SecretKey ?: createKey(alias)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_BYTES)
        cipher.updateAAD(alias.encodeToByteArray())
        val ciphertext = cipher.doFinal(apiKey.encodeToByteArray())
        val storage = file(alias)
        val stream = storage.startWrite()
        try {
            stream.write(cipher.iv)
            stream.write(ciphertext)
            storage.finishWrite(stream)
        } catch (error: Exception) {
            storage.failWrite(stream)
            throw error
        }
    }

    @Synchronized
    fun remove(accountId: String) {
        val alias = accountAlias(accountId)
        openKeystore().deleteEntry(alias)
        val storage = file(alias)
        storage.delete()
        check(!storage.baseFile.exists())
    }

    private fun createKey(alias: String): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun accountAlias(accountId: String): String {
        val scope = (BuildConfig.SUPABASE_URL + "|" + accountId).encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(scope)
        return "smartvocabulary.gemini." + Base64.encodeToString(hash, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun file(alias: String) = AtomicFile(File(directory, "$alias.bin"))

    private fun openKeystore() = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
    }
}
