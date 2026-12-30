package cc.catsco.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import cc.catsco.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val SavedAccountLimit = 2

data class SavedAccount(val server: ServerAddress, val userId: String, val name: String) {
    fun matches(session: Session?) = session != null && session.server == server && session.userId == userId
}

internal fun Session.accountSummary() = SavedAccount(server, userId, name)

class KeystoreSessionStore(context: Context) : SessionStore {
    private companion object { val lock = Any() }
    private val prefs = context.getSharedPreferences("encrypted_session", Context.MODE_PRIVATE)
    private val alias = "catsco.session.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    internal fun hasSavedAccounts(): Boolean = prefs.contains("value")

    override fun read(): Session? = readAccounts().firstOrNull()

    internal fun readAccounts(): List<Session> = synchronized(lock) { readLocked() }

    private fun readLocked(): List<Session> {
        val raw = prefs.getString("value", null) ?: return emptyList()
        return try {
            val parts = raw.split(':')
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            val json = JSONObject(String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8))
            val accounts = json.optJSONArray("accounts")
            if (accounts == null) listOf(decodeSession(json)) // Pre-switching builds stored a single session.
            else List(accounts.length()) { decodeSession(accounts.getJSONObject(it)) }.take(SavedAccountLimit)
        } catch (_: Exception) {
            // Leave the ciphertext in place if Keystore or preference access is temporarily unavailable.
            emptyList()
        }
    }

    private fun decodeSession(json: JSONObject) = Session(ServerAddress.parse(json.getString("server")),
        json.getString("token"), json.getString("uid"), json.getString("name"), json.optString("avatar_url"))

    private fun seal(accounts: List<Session>): String {
        val entries = JSONArray()
        for (session in accounts) {
            entries.put(JSONObject().put("server", session.server.value).put("token", session.token)
                .put("uid", session.userId).put("name", session.name).put("avatar_url", session.avatarUrl))
        }
        val json = JSONObject().put("accounts", entries)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val encrypted = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }
    private fun writeLocked(accounts: List<Session>): List<Session> {
        val editor = prefs.edit()
        if (accounts.isEmpty()) editor.remove("value") else editor.putString("value", seal(accounts))
        check(editor.commit()) { "无法保存登录状态。" }
        return accounts
    }

    override fun write(session: Session) { activate(session) }

    internal fun activate(session: Session): List<Session> = synchronized(lock) {
        val other = readLocked().filterNot { session.accountSummary().matches(it) }
        require(other.size < SavedAccountLimit) { "本机最多保存两个账号，请先退出一个账号。" }
        writeLocked(listOf(session) + other)
    }

    internal fun updateActive(session: Session): List<Session> = synchronized(lock) {
        val accounts = readLocked()
        val current = accounts.firstOrNull()
        if (!session.accountSummary().matches(current) || current?.token != session.token) accounts
        else if (current == session) accounts else writeLocked(listOf(session) + accounts.drop(1))
    }

    internal fun remove(session: Session): List<Session> = synchronized(lock) {
        val accounts = readLocked()
        val remaining = accounts.filterNot { session.accountSummary().matches(it) && it.token == session.token }
        if (remaining == accounts) accounts else writeLocked(remaining)
    }

    override fun clear() { synchronized(lock) { writeLocked(emptyList()) } }
}
