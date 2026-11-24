package com.kitsumed.shizucallrecorder.transcription

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.kitsumed.shizucallrecorder.system.storage.RecordingStorage
import com.kitsumed.shizucallrecorder.system.storage.SavedRecording
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

internal data class TranscriptionKeys(val gemini: List<String> = emptyList(), val groq: String? = null)
internal data class MaskedTranscriptionKey(val id: String, val suffix: String)

internal class TranscriptionKeyStore(context: Context) {
    private val legacyFile = File(context.noBackupFilesDir, "gemini-key")
    private val file = File(context.noBackupFilesDir, "transcription-keys")

    fun read(): TranscriptionKeys = synchronized(lock) { readKeys() }

    fun addGemini(value: String): Boolean = synchronized(lock) {
        val current = readKeys()
        if (value in current.gemini) return@synchronized false
        writeKeys(current.copy(gemini = current.gemini + value))
        true
    }

    fun removeGemini(id: String) = synchronized(lock) {
        val current = readKeys()
        writeKeys(current.copy(gemini = current.gemini.filterNot { keyId(it) == id }))
    }

    fun setGroq(value: String?) = synchronized(lock) {
        writeKeys(readKeys().copy(groq = value))
    }

    private fun readKeys(): TranscriptionKeys {
        val json = decrypt(file)?.let(::JSONObject)
            ?: return TranscriptionKeys(gemini = listOfNotNull(decrypt(legacyFile)))
        val gemini = json.getJSONArray("gemini")
        return TranscriptionKeys(
            gemini = List(gemini.length()) { gemini.getString(it) },
            groq = json.opt("groq") as? String
        )
    }

    private fun writeKeys(keys: TranscriptionKeys) {
        val value = JSONObject().put("gemini", JSONArray(keys.gemini)).put("groq", keys.groq).toString()
        val cipher = Cipher.getInstance(CIPHER)
        val keyStore = keyStore()
        val key = keyStore.getKey(ALIAS, null) as? SecretKey ?: generateKey()
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        writePrivateFile(file, byteArrayOf(iv.size.toByte()) + iv + encrypted)
        AtomicFile(legacyFile).delete()
    }

    private fun decrypt(source: File): String? {
        if (!source.isFile) return null
        val payload = AtomicFile(source).readFully()
        val ivSize = payload.first().toInt()
        require(ivSize in 12..16 && payload.size > ivSize + 16)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(
            Cipher.DECRYPT_MODE,
            keyStore().getKey(ALIAS, null),
            GCMParameterSpec(128, payload, 1, ivSize)
        )
        return cipher.doFinal(payload, 1 + ivSize, payload.size - 1 - ivSize).toString(Charsets.UTF_8)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun generateKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }

    companion object {
        private val lock = Any()
        private const val ALIAS = "qcaller-gemini-key"
        private const val CIPHER = "AES/GCM/NoPadding"

        fun masked(key: String): MaskedTranscriptionKey = MaskedTranscriptionKey(keyId(key), key.takeLast(4))

        private fun keyId(key: String): String = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

internal enum class SummaryLanguage(val fileSuffix: String) {
    English("summary-en"),
    Spoken("summary-spoken")
}

internal class TranscriptStore(context: Context) {
    private val directory = File(context.noBackupFilesDir, "transcripts")

    fun exists(recording: SavedRecording): Boolean = fileFor(recording).isFile

    fun read(recording: SavedRecording): String? = readText(fileFor(recording))

    fun save(recording: SavedRecording, text: String) {
        writePrivateFile(fileFor(recording), text.toByteArray(Charsets.UTF_8))
    }

    fun readSummary(recording: SavedRecording, language: SummaryLanguage): String? =
        readText(fileFor(recording, ".${language.fileSuffix}"))

    fun saveSummary(recording: SavedRecording, language: SummaryLanguage, text: String) {
        writePrivateFile(fileFor(recording, ".${language.fileSuffix}"), text.toByteArray(Charsets.UTF_8))
    }

    private fun readText(file: File): String? =
        file.takeIf { it.isFile }?.let { AtomicFile(it).readFully().toString(Charsets.UTF_8) }

    fun readPart(recording: SavedRecording, part: String): String? =
        readText(fileFor(recording, ".part.$part"))

    fun savePart(recording: SavedRecording, part: String, text: String) =
        writePrivateFile(fileFor(recording, ".part.$part"), text.toByteArray(Charsets.UTF_8))

    fun clearParts(recording: SavedRecording) {
        val prefix = "${id(recording)}.part."
        directory.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    private fun fileFor(recording: SavedRecording, suffix: String = ""): File =
        File(directory, "${id(recording)}$suffix.txt")

    companion object {
        private val validId = Regex("[0-9a-f]{64}")

        fun isId(value: String): Boolean = validId.matches(value)

        fun id(recording: SavedRecording): String {
            val identity = "${RecordingStorage.identity(recording.uri)}\n${recording.modified}"
            return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

private fun writePrivateFile(file: File, bytes: ByteArray) {
    val atomic = AtomicFile(file)
    val output = atomic.startWrite()
    try {
        output.write(bytes)
        output.fd.sync()
        atomic.finishWrite(output)
    } catch (error: Exception) {
        atomic.failWrite(output)
        throw error
    }
}
