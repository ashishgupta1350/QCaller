package com.kitsumed.shizucallrecorder.enterprise

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal data class StageOption(val id: String, val label: String)

internal data class EnterpriseSettings(
    val companyName: String?,
    val policy: UploadPolicy,
    val repsSeeScores: Boolean,
    /** A marketing agency reads the buyer fields as its client's budget, services and business. */
    val agency: Boolean,
    val stages: List<StageOption>
) {
    fun stageLabel(id: String?): String? = id?.let { stage -> stages.firstOrNull { it.id == stage }?.label ?: stage }

    companion object {
        fun parse(me: JSONObject): EnterpriseSettings {
            val settings = me.optJSONObject("settings")
            val stages = settings?.optJSONArray("stages")
            return EnterpriseSettings(
                companyName = me.optJSONObject("company")?.optString("name")?.takeIf(String::isNotBlank),
                policy = UploadPolicy.parse(settings?.optString("upload_policy")),
                repsSeeScores = settings?.optBoolean("reps_see_scores", false) == true,
                agency = settings?.optString("business_type") == "agency",
                stages = List(stages?.length() ?: 0) { stages!!.getJSONObject(it) }.mapNotNull { stage ->
                    val id = stage.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
                    StageOption(id, stage.optString("label").ifBlank { stage.optString("default_label").ifBlank { id } })
                }
            )
        }
    }
}

/** What QCaller shows about the pairing. The token itself never leaves [EnterpriseTokenStore]. */
internal data class EnterpriseAccount(
    val server: String,
    val userName: String,
    val role: String,
    val settings: EnterpriseSettings?
) {
    val isRep: Boolean get() = role == "rep"
}

/** Pairing state for the CRM. Unpaired (null account), QCaller behaves exactly as before. */
internal class EnterpriseSession private constructor(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    // Pairing and unpairing clear the account preferences. Keep the user's switch independent.
    private val options = app.getSharedPreferences("crm_options", Context.MODE_PRIVATE)
    private val enabledState = MutableStateFlow(options.getBoolean("enabled", false))
    val enabled = enabledState.asStateFlow()
    fun acceptsCall(start: Long): Boolean = enabled.value && start >= options.getLong("enabled_since", 0L)
    private val tokens = EnterpriseTokenStore(app)
    private val accountState = MutableStateFlow(readAccount())
    private val unpairedState = MutableStateFlow(enabled.value && preferences.getBoolean(UNPAIRED_NOTICE, false))

    @Synchronized
    fun setEnabled(value: Boolean) {
        if (enabled.value == value) return
        options.edit().putBoolean("enabled", value).apply {
            if (value) putLong("enabled_since", System.currentTimeMillis())
        }.apply()
        enabledState.value = value
        accountState.value = readAccount()
        unpairedState.value = value && preferences.getBoolean(UNPAIRED_NOTICE, false)
        if (value) Enterprise.appOpened(app) else Enterprise.cancelBackgroundWork(app)
    }

    val account: StateFlow<EnterpriseAccount?> = accountState.asStateFlow()
    /** True after the server rejected the token, until the phone is paired again or the notice is dismissed. */
    val unpairedNotice: StateFlow<Boolean> = unpairedState.asStateFlow()

    val isPaired: Boolean get() = accountState.value != null

    fun token(): String? = if (isPaired) runCatching { tokens.read() }.getOrNull() else null

    @Synchronized
    fun paired(server: String, token: String, user: JSONObject) {
        tokens.write(token)
        preferences.edit()
            .clear()
            .putString(SERVER, server)
            .putString(USER_NAME, user.optString("name"))
            .putString(ROLE, user.optString("role", "rep"))
            .apply()
        unpairedState.value = false
        accountState.value = readAccount()
    }

    @Synchronized
    fun saveMe(me: JSONObject) {
        if (!isPaired) return
        val user = me.optJSONObject("user")
        preferences.edit().apply {
            putString(ME, me.toString())
            user?.optString("name")?.takeIf(String::isNotBlank)?.let { putString(USER_NAME, it) }
            user?.optString("role")?.takeIf(String::isNotBlank)?.let { putString(ROLE, it) }
        }.apply()
        accountState.value = readAccount()
    }

    var notificationsSince: Long
        get() = preferences.getLong(NOTIFICATIONS_SINCE, 0)
        set(value) = preferences.edit().putLong(NOTIFICATIONS_SINCE, value).apply()

    /** Where the CRM last heard it can push to; cleared with the pairing. */
    var pushAddress: String?
        get() = preferences.getString(PUSH_ADDRESS, null)
        set(value) = preferences.edit().putString(PUSH_ADDRESS, value).apply()

    val pushConfig: PushConfig?
        get() {
            if (!isPaired) return null
            val push = preferences.getString(ME, null)?.let { runCatching { JSONObject(it).optJSONObject("push") }.getOrNull() } ?: return null
            fun value(name: String) = push.optString(name).takeIf(String::isNotBlank)
            return PushConfig(value("project_id") ?: return null, value("sender_id") ?: return null,
                value("app_id") ?: return null, value("api_key") ?: return null)
        }

    /** Forgets the token and everything the CRM sent. [byServer] shows "This phone was unpaired". */
    @Synchronized
    fun forget(byServer: Boolean) {
        if (!isPaired && !byServer) return
        runCatching { tokens.delete() }
        preferences.edit().clear().putBoolean(UNPAIRED_NOTICE, byServer).apply()
        unpairedState.value = byServer
        accountState.value = null
    }

    fun dismissUnpairedNotice() {
        preferences.edit().remove(UNPAIRED_NOTICE).apply()
        unpairedState.value = false
    }

    private fun readAccount(): EnterpriseAccount? {
        if (!enabled.value) return null
        val server = preferences.getString(SERVER, null) ?: return null
        if (!tokens.exists()) return null
        val settings = preferences.getString(ME, null)?.let { runCatching { EnterpriseSettings.parse(JSONObject(it)) }.getOrNull() }
        return EnterpriseAccount(
            server = server,
            userName = preferences.getString(USER_NAME, null).orEmpty(),
            role = preferences.getString(ROLE, null) ?: "rep",
            settings = settings
        )
    }

    companion object {
        private const val PREFERENCES = "enterprise"
        private const val SERVER = "server"
        private const val USER_NAME = "user_name"
        private const val ROLE = "role"
        private const val ME = "me"
        private const val NOTIFICATIONS_SINCE = "notifications_since"
        private const val PUSH_ADDRESS = "push_address"
        private const val UNPAIRED_NOTICE = "unpaired_notice"

        @Volatile
        private var instance: EnterpriseSession? = null

        fun get(context: Context): EnterpriseSession = instance ?: synchronized(this) {
            instance ?: EnterpriseSession(context).also { instance = it }
        }
    }
}

/** The device token, encrypted with an Android Keystore key (same scheme as TranscriptionKeyStore). */
internal class EnterpriseTokenStore(context: Context) {
    private val file = File(context.noBackupFilesDir, "enterprise-token")

    fun exists(): Boolean = file.isFile

    fun read(): String? = synchronized(lock) {
        if (!file.isFile) return null
        val payload = AtomicFile(file).readFully()
        val ivSize = payload.first().toInt()
        require(ivSize in 12..16 && payload.size > ivSize + 16)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(ALIAS, null), GCMParameterSpec(128, payload, 1, ivSize))
        cipher.doFinal(payload, 1 + ivSize, payload.size - 1 - ivSize).toString(Charsets.UTF_8)
    }

    fun write(token: String) = synchronized(lock) {
        val cipher = Cipher.getInstance(CIPHER)
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: generateKey()
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(byteArrayOf(iv.size.toByte()) + iv + encrypted)
            output.fd.sync()
            atomic.finishWrite(output)
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
    }

    fun delete() = synchronized(lock) { AtomicFile(file).delete() }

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

    private companion object {
        val lock = Any()
        const val ALIAS = "qcaller-enterprise-token"
        const val CIPHER = "AES/GCM/NoPadding"
    }
}
