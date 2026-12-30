package app.grapheneos.camera.backup

import android.accounts.Account
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.ExecutionException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class Provider { NONE, DRIVE, WEBDAV }

class BackupSettings(private val context: Context) : DriveTarget.FolderStore {
    private val prefs = context.getSharedPreferences("backup", Context.MODE_PRIVATE)

    var provider: Provider
        get() = Provider.entries.find { it.name == prefs.getString("provider", null) } ?: Provider.NONE
        private set(value) = prefs.edit { putString("provider", value.name) }

    /** Off by default: getting footage off the phone while recording is the point. */
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifi_only", false)
        set(value) = prefs.edit { putBoolean("wifi_only", value) }

    override fun getFolder(name: String): String? = prefs.getString(FOLDERS + name, null)
    override fun setFolder(name: String, id: String) = prefs.edit { putString(FOLDERS + name, id) }
    override fun forgetFolders() = prefs.edit {
        prefs.all.keys.filter { it.startsWith(FOLDERS) }.forEach(::remove)
    }

    /** Why backups are stuck until the user does something. */
    var problem: String?
        get() = prefs.getString("problem", null)
        set(value) = prefs.edit { putString("problem", value) }

    val account: String? get() = prefs.getString("drive_account", null)
    val webDavUrl: String? get() = prefs.getString("webdav_url", null)
    val webDavUser: String? get() = prefs.getString("webdav_user", null)

    fun useDrive(account: String) {
        if (account != this.account) forgetFolders()
        prefs.edit { putString("drive_account", account) }
        problem = null
        provider = Provider.DRIVE
    }

    fun useWebDav(url: String, user: String, password: String) {
        prefs.edit {
            putString("webdav_url", url)
            putString("webdav_user", user)
            putString("webdav_password", encrypt(password))
        }
        problem = null
        provider = Provider.WEBDAV
    }

    fun turnOff() {
        prefs.edit { remove("webdav_password") }
        problem = null
        provider = Provider.NONE
    }

    fun target(): CloudTarget? = when (provider) {
        Provider.NONE -> null
        Provider.DRIVE -> DriveTarget(DriveTokens(context, account.orEmpty()), this)
        Provider.WEBDAV -> WebDavTarget(
            webDavUrl.orEmpty(), webDavUser.orEmpty(), decrypt(prefs.getString("webdav_password", "")!!)
        )
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY, null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    private fun encrypt(text: String): String = Cipher.getInstance(CIPHER).run {
        init(Cipher.ENCRYPT_MODE, key())
        Base64.encodeToString(iv + doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(text: String): String = try {
        val data = Base64.decode(text, Base64.NO_WRAP)
        Cipher.getInstance(CIPHER).run {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
            doFinal(data, 12, data.size - 12).decodeToString()
        }
    } catch (e: Exception) {
        throw NeedsAttention("Enter the WebDAV password again")
    }

    companion object {
        private const val FOLDERS = "drive_folder"
        private const val KEY = "backup"
        private const val CIPHER = "AES/GCM/NoPadding"

        fun driveRequest(account: String): AuthorizationRequest = AuthorizationRequest.Builder()
            .setRequestedScopes(listOf(Scope(DriveTarget.SCOPE)))
            .setAccount(Account(account, "com.google"))
            .build()
    }
}

/** Access tokens from Play services, which keeps them fresh without the user being involved. */
class DriveTokens(private val context: Context, private val account: String) : DriveTarget.Tokens {
    private val client = Identity.getAuthorizationClient(context)

    override fun get(): String {
        val result = try {
            Tasks.await(client.authorize(BackupSettings.driveRequest(account)))
        } catch (e: ExecutionException) {
            throw IOException("unable to get a Drive token", e)
        }
        if (result.hasResolution()) throw NeedsAttention("Google Drive needs you to sign in again")
        return result.accessToken ?: throw IOException("Play services returned no token")
    }

    override fun invalidate(token: String) {
        runCatching { Tasks.await(client.clearToken(ClearTokenRequest.builder().setToken(token).build())) }
    }
}
