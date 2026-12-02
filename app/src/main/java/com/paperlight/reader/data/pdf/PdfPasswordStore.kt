package com.paperlight.reader.data.pdf

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keeps job passwords encrypted across process death; the key never leaves Android Keystore. */
internal class PdfPasswordStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "pdf-passwords")

    private fun file(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9-]+")))
        return File(directory, id)
    }
    private val alias = "pdf-conversion-password-key"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        ).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun save(id: String, password: String) {
        if (password.isEmpty()) return
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
        val data = cipher.iv + cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        check(directory.isDirectory || directory.mkdirs()) { "Could not securely save the PDF password." }
        val destination = file(id)
        val temporary = File(directory, "$id.tmp")
        try {
            temporary.writeBytes(data)
            check(temporary.renameTo(destination)) { "Could not securely save the PDF password." }
        } finally { temporary.delete() }
    }

    fun read(id: String): String {
        val saved = file(id)
        if (!saved.isFile) return ""
        return try {
            val data = saved.readBytes()
            require(data.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(data.copyOfRange(12, data.size)), Charsets.UTF_8)
        } catch (failure: Exception) {
            throw IllegalStateException("The saved PDF credential is unavailable. Remove this job and convert the PDF again.", failure)
        }
    }

    fun remove(id: String) { file(id).delete() }
}
