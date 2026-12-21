package zeppbridge.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import zeppbridge.core.EncodeOptions
import zeppbridge.core.ZeppClient
import zeppbridge.core.ZeppSession
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * App settings. The Zepp token is encrypted with a key kept in the Android Keystore.
 * The password is never stored.
 */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("zepp_bridge", Context.MODE_PRIVATE)

    var session: ZeppSession?
        get() {
            val token = prefs.getString("token", null)?.let { decrypt(it) } ?: return null
            val uid = prefs.getString("user_id", null) ?: return null
            val host = hostOverride.ifBlank { prefs.getString("host", null) ?: ZeppSession.DEFAULT_HOST }
            val lt = prefs.getString("login_token", null)?.let { decrypt(it) }
            return ZeppSession(token, uid, host, lt, prefs.getBoolean("web", false), prefs.getString("app_name", null) ?: ZeppSession.ZEPP_LIFE_APP)
        }
        set(value) {
            val e = prefs.edit()
            if (value == null) {
                e.remove("token").remove("user_id").remove("host").remove("login_token").remove("web").remove("app_name")
            } else {
                e.putString("token", encrypt(value.appToken))
                    .putString("user_id", value.userId)
                    .putString("host", value.host)
                e.putBoolean("web", value.web).putString("app_name", value.appName)
                val lt = value.loginToken
                if (lt != null) e.putString("login_token", encrypt(lt)) else e.remove("login_token")
            }
            e.apply()
        }

    var hostOverride: String
        get() = prefs.getString("host_override", "") ?: ""
        set(v) = prefs.edit().putString("host_override", v.trim()).apply()

    /** Health Connect data origin to read from. Health Sync by default. */
    var originPackage: String
        get() = prefs.getString("origin", HEALTH_SYNC) ?: HEALTH_SYNC
        set(v) = prefs.edit().putString("origin", v.trim()).apply()

    var daysBack: Int
        get() = prefs.getInt("days_back", 3)
        set(v) = prefs.edit().putInt("days_back", v.coerceIn(1, 7)).apply()

    var stepGoal: Int
        get() = prefs.getInt("goal", 8000)
        set(v) = prefs.edit().putInt("goal", v.coerceIn(1000, 100000)).apply()

    /** Stride in cm. 0 = use the distance from Health Connect; otherwise distance = steps × stride. */
    var strideCm: Int
        get() = prefs.getInt("stride_cm", 0)
        set(v) = prefs.edit().putInt("stride_cm", if (v <= 0) 0 else v.coerceIn(30, 150)).apply()

    var sleepInMinuteData: Boolean
        get() = prefs.getBoolean("sleep_minutes", true)
        set(v) = prefs.edit().putBoolean("sleep_minutes", v).apply()

    var autoSync: Boolean
        get() = prefs.getBoolean("auto_sync", false)
        set(v) = prefs.edit().putBoolean("auto_sync", v).apply()

    /** Set once a manual test send has worked; automatic sync stays off until then. */
    var testPassed: Boolean
        get() = prefs.getBoolean("test_passed", false)
        set(v) = prefs.edit().putBoolean("test_passed", v).apply()

    /** Which sign-in route made the current session, for the status line and results. */
    var loginRoute: String
        get() = prefs.getString("login_route", "") ?: ""
        set(v) = prefs.edit().putString("login_route", v).apply()

    /** The Xiaomi client of the last Xiaomi sign-in, so the app can sign in again by itself. Empty otherwise. */
    var loginClient: String
        get() = prefs.getString("login_client", "") ?: ""
        set(v) = prefs.edit().putString("login_client", v).apply()

    /** This app's own device address for Zepp sign-ins, so it is not the same "device" as Zepp Life. */
    val loginDeviceId: String
        get() {
            prefs.getString("login_device_id", null)?.let { return it }
            val id = ZeppClient.newLoginDeviceId()
            prefs.edit().putString("login_device_id", id).apply()
            return id
        }

    /** Send weighings from Health Connect (openScale) to Zepp Life's weight records. */
    var sendWeights: Boolean
        get() = prefs.getBoolean("send_weights", true)
        set(v) = prefs.edit().putBoolean("send_weights", v).apply()

    var lastStatus: String
        get() = prefs.getString("last_status", "") ?: ""
        set(v) = prefs.edit().putString("last_status", v).apply()

    val deviceId: String
        get() {
            prefs.getString("device_id", null)?.let { return it }
            val id = ZeppClient.newDeviceId()
            prefs.edit().putString("device_id", id).apply()
            return id
        }

    fun encodeOptions() = EncodeOptions(
        sleepInMinuteData = sleepInMinuteData,
        stepGoal = stepGoal,
        deviceId = deviceId,
    )

    fun sentFingerprint(date: String): Int? =
        if (prefs.contains("fp_$date")) prefs.getInt("fp_$date", 0) else null

    fun setSentFingerprint(date: String, fp: Int) = prefs.edit().putInt("fp_$date", fp).apply()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(text: String): String? = try {
        val all = Base64.decode(text, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all, 0, 12))
        String(cipher.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }

    companion object {
        const val HEALTH_SYNC = "nl.appyhapps.healthsync"
        private const val KEY_ALIAS = "zepp_bridge_token"
    }
}
