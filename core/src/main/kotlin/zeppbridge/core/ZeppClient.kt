package zeppbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.LocalDate
import java.util.UUID

/**
 * Ways to turn a Xiaomi sign-in into a Zepp session. Zepp allows one sign-in per app, so signing in
 * as Zepp Life signs the Zepp Life app out. The other two stand for the Zepp (Amazfit) app instead,
 * to test whether Zepp Life then stays signed in.
 */
enum class XiaomiClient(
    val label: String,
    val clientId: String,
    val redirect: String,
    val appName: String,
    val appVersion: String,
    val source: String,
    val thirdName: String,
) {
    /** Zepp Life's own Xiaomi client (as MiFit-Hack-API uses). */
    ZEPP_LIFE(
        "Zepp Lifeとして", "428135909242707968", "https://api-mifit-cn.huami.com/huami.health.loginview.do_not",
        ZeppSession.ZEPP_LIFE_APP, "6.12.0", "com.xiaomi.hm.health:6.12.0:50818", "xiaomi-hm-mifit",
    ),

    /** Same Xiaomi page, but the Zepp session is requested for the Zepp app. */
    ZEPP_LIFE_CODE_AS_ZEPP(
        "Zeppアプリとして(Zepp Lifeの入口)", "428135909242707968", "https://api-mifit-cn.huami.com/huami.health.loginview.do_not",
        ZeppSession.ZEPP_APP, "9.12.5", "com.huami.watch.hmwatchmanager:9.12.5:151689", "xiaomi-hm-mifit",
    ),

    /** The Zepp app's own Xiaomi client (as huami-token used until Nov 2025). */
    ZEPP_APP(
        "Zeppアプリとして(Zeppの入口)", "2882303761517383915", "https://hm.xiaomi.com/watch.do",
        ZeppSession.ZEPP_APP, "9.12.5", "com.huami.watch.hmwatchmanager:9.12.5:151689", "mi-watch",
    );

    val authorizeUrl: String
        get() = "https://account.xiaomi.com/oauth2/authorize?skip_confirm=false&client_id=$clientId&pt=" +
            (if (this == ZEPP_APP) "0" else "1") +
            "&scope=1+6000+16001+20000&redirect_uri=${java.net.URLEncoder.encode(redirect, "UTF-8")}&_locale=ja_JP&response_type=code"
}

/** What the app keeps after a sign-in. Never contains the password. */
data class ZeppSession(
    val appToken: String,
    val userId: String,
    /** Data host, for example api-mifit.huami.com. */
    val host: String = DEFAULT_HOST,
    /** Longer-lived token used to get a new [appToken] when it runs out. */
    val loginToken: String? = null,
    /**
     * True when the token came from Zepp's web page (cookie) rather than an app-style sign-in.
     * Zepp keeps one app sign-in per account, so an app-style sign-in here signs Zepp Life out;
     * the web sign-in is how other tools read the account while the app stays signed in.
     */
    val web: Boolean = false,
    /** The app this sign-in stands for. Zepp keeps one sign-in per app, so this decides which app is signed out. */
    val appName: String = ZEPP_LIFE_APP,
) {
    companion object {
        const val DEFAULT_HOST = "api-mifit.huami.com"
        const val ZEPP_LIFE_APP = "com.xiaomi.hm.health"
        const val ZEPP_APP = "com.huami.midong"
    }
}

class ZeppException(message: String, val httpStatus: Int = 0, val tokenExpired: Boolean = false) :
    IOException(message)

/**
 * Unofficial client for the Zepp Life (Mi Fit) cloud, as used by the Zepp Life app.
 * Endpoints and parameters come from public reverse-engineering projects; Zepp can change
 * them at any time.
 */
class ZeppClient(
    private val http: HttpTransport = UrlConnectionTransport(),
    private val log: (String) -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun sessionHeaders(session: ZeppSession): Map<String, String> =
        appHeaders + mapOf("apptoken" to session.appToken, "app_name" to session.appName) +
            (if (session.web) mapOf("appplatform" to "web") else emptyMap())

    private val appHeaders = mapOf(
        "user-agent" to "MiFit/6.12.0 (MCE16; Android 16; Density/1.5)",
        "app_name" to "com.xiaomi.hm.health",
    )

    /**
     * Signs in with a Zepp Life account (email, or phone number with +country code) and password.
     * The password goes only to Huami's sign-in server and is not kept.
     * Accounts that sign in with a Xiaomi account need [ZeppSession] from the web sign-in instead.
     */
    fun login(account: String, password: String, countryCode: String = "JP", deviceId: String = SHARED_DEVICE_ID): ZeppSession {
        val acct = account.trim()
        val isPhone = Regex("^\\+?\\d{6,}$").matches(acct)
        val name = if (isPhone && !acct.startsWith("+")) "+$acct" else acct

        val step1 = http.request(
            method = "POST",
            url = "https://api-user.huami.com/registrations/${enc(name)}/tokens",
            headers = appHeaders + ("content-type" to FORM),
            body = form(
                "client_id" to "HuaMi",
                "country_code" to countryCode,
                "json_response" to "true",
                "name" to name,
                "password" to password,
                "redirect_uri" to "https://s3-us-west-2.amazonaws.com/hm-registration/successsignin.html",
                "state" to "REDIRECTION",
                "token" to "access",
            ),
            followRedirects = false,
        )
        if (step1.status == 429) throw ZeppException("サインインの回数が多すぎます。しばらく待ってからもう一度試してください。", 429)
        var access: String? = null
        var country = countryCode
        val location = step1.headers["location"]
        if (location != null) {
            val q = queryParams(location)
            access = q["access"]
            q["country_code"]?.let { country = it }
            if (access == null && q["error"] != null) throw ZeppException("サインインできませんでした(${q["error"]})。アカウントかパスワードを確認してください。", step1.status)
        } else if (step1.status == 200) {
            val obj = parseObject(step1.body)
            access = obj?.str("access")
            obj?.str("country_code")?.let { country = it }
        }
        if (access == null) throw ZeppException("サインインできませんでした(HTTP ${step1.status})。アカウントかパスワードを確認してください。", step1.status)

        // "email" is what current scripts use for email accounts; older ones used "huami".
        val thirdNames = if (isPhone) listOf("huami_phone") else listOf("email", "huami")
        var lastError = ""
        for (third in thirdNames) {
            val step2 = http.request(
                method = "POST",
                url = "https://account.huami.com/v2/client/login",
                headers = appHeaders + ("content-type" to FORM),
                body = form(
                    "app_name" to "com.xiaomi.hm.health",
                    "app_version" to "6.12.0",
                    "code" to access,
                    "country_code" to country,
                    "device_id" to deviceId,
                    "device_model" to "android_phone",
                    "dn" to "account.huami.com,api-user.huami.com,api-watch.huami.com,api-analytics.huami.com,app-analytics.huami.com,api-mifit.huami.com",
                    "grant_type" to "access_token",
                    "allow_registration" to "false",
                    "source" to "com.xiaomi.hm.health",
                    "third_name" to third,
                ),
            )
            val obj = parseObject(step2.body)
            val tokenInfo = obj?.get("token_info") as? JsonObject
            if (step2.status == 200 && tokenInfo != null) {
                val userId = tokenInfo.str("user_id") ?: throw ZeppException("ユーザーIDが返ってきませんでした。")
                val appToken = tokenInfo.str("app_token") ?: fetchAppToken(tokenInfo.str("login_token"))
                val host = pickHost(obj)
                log("サインイン成功 (third_name=$third, host=$host)")
                return ZeppSession(appToken = appToken, userId = userId, host = host, loginToken = tokenInfo.str("login_token"))
            }
            lastError = "HTTP ${step2.status} ${obj?.str("error_code") ?: ""}".trim()
            log("サインイン手順2が失敗: $lastError (third_name=$third)")
        }
        throw ZeppException("サインインの2段目で失敗しました($lastError)。")
    }

    /**
     * Finishes a Xiaomi-account sign-in. [code] comes from Xiaomi's OAuth page (see [XIAOMI_AUTHORIZE_URL]),
     * which sends the browser to [XIAOMI_REDIRECT] with ?code=... . This is how the Zepp Life (Mi Fit)
     * app itself signs in with a Xiaomi account (third_name xiaomi-hm-mifit, grant request_token).
     */
    fun loginWithXiaomiCode(
        code: String,
        countryCode: String = "JP",
        client: XiaomiClient = XiaomiClient.ZEPP_LIFE,
        deviceId: String = SHARED_DEVICE_ID,
    ): ZeppSession {
        val res = http.request(
            method = "POST",
            url = "https://account.huami.com/v2/client/login",
            headers = appHeaders + mapOf("content-type" to FORM, "app_name" to client.appName),
            body = form(
                "app_name" to client.appName,
                "app_version" to client.appVersion,
                "code" to code,
                "country_code" to countryCode,
                "device_id" to deviceId,
                "device_model" to "android_phone",
                "dn" to "account.huami.com,api-user.huami.com,api-watch.huami.com,api-analytics.huami.com,app-analytics.huami.com,api-mifit.huami.com",
                "grant_type" to "request_token",
                "allow_registration" to "false",
                "source" to client.source,
                "third_name" to client.thirdName,
                "lang" to "ja",
            ),
        )
        if (res.status == 429) throw ZeppException("サインインの回数が多すぎます。しばらく待ってからもう一度試してください。", 429)
        val obj = parseObject(res.body)
        val tokenInfo = obj?.get("token_info") as? JsonObject
        if (res.status != 200 || tokenInfo == null) {
            val err = obj?.str("error_code") ?: "HTTP ${res.status}"
            val hint = when (err) {
                "0106" -> "Xiaomiのコードが使えませんでした(期限切れか使用済み)。もう一度サインインしてください。"
                "0111", "0113" -> "このXiaomiアカウントはZepp Lifeのアカウントとつながっていないようです。"
                else -> "XiaomiアカウントでのZeppサインインに失敗しました($err)。"
            }
            log("Xiaomiサインイン失敗: $err ${res.body.take(200)}")
            throw ZeppException(hint, res.status)
        }
        val userId = tokenInfo.str("user_id") ?: throw ZeppException("ユーザーIDが返ってきませんでした。")
        val appToken = tokenInfo.str("app_token") ?: fetchAppToken(tokenInfo.str("login_token"), client.appName)
        val host = pickHost(obj)
        log("Xiaomiでサインイン成功 (${client.label}, host=$host, 端末ID ${if (deviceId == SHARED_DEVICE_ID) "共通" else "専用"})")
        return ZeppSession(appToken = appToken, userId = userId, host = host, loginToken = tokenInfo.str("login_token"), appName = client.appName)
    }

    /**
     * Asks Xiaomi for a new sign-in code without showing a page, using the Xiaomi sign-in that the
     * phone's web view already keeps. [cookiesFor] gives the web view's cookies for a URL.
     * Only https Xiaomi hosts are ever contacted; the cookies go nowhere else.
     * Returns the code, or null with the reason logged (for example Xiaomi wants the page shown).
     */
    fun xiaomiCodeSilently(client: XiaomiClient, cookiesFor: (String) -> String?): String? {
        val jar = CookieJar()
        var url = client.authorizeUrl.replace("skip_confirm=false", "skip_confirm=true")
        repeat(12) {
            if (url.startsWith(client.redirect)) {
                val q = queryParams(url)
                val code = q["code"]
                if (code.isNullOrBlank()) log("Xiaomiの自動サインイン: コードがありません(${q["error"] ?: "理由不明"})")
                return code
            }
            if (!isXiaomiHost(url)) {
                log("Xiaomiの自動サインイン: Xiaomi以外へ進もうとしたので止めました(${hostOf(url)})")
                return null
            }
            val cookie = jar.headerFor(url, cookiesFor(url))
            val res = http.request(
                method = "GET",
                url = url,
                headers = mapOf("user-agent" to BROWSER_UA) + (if (cookie.isBlank()) emptyMap() else mapOf("cookie" to cookie)),
                followRedirects = false,
            )
            res.headers["set-cookie"]?.split("\n")?.forEach { jar.add(url, it) }
            val location = res.headers["location"]
            if (res.status in 300..399 && location != null) {
                url = java.net.URI(url).resolve(location).toString()
            } else {
                val path = runCatching { java.net.URI(url).path }.getOrNull() ?: "?"
                log("Xiaomiの自動サインイン: 画面での操作が必要でした(HTTP ${res.status}、${hostOf(url)}$path)")
                return null
            }
        }
        log("Xiaomiの自動サインイン: 転送が多すぎました")
        return null
    }

    /** Gets a new app token with the session's login token. Returns null when that is not possible. */
    fun refresh(session: ZeppSession): ZeppSession? {
        val lt = session.loginToken ?: return null
        return try {
            session.copy(appToken = fetchAppToken(lt, session.appName)).also { log("Zeppのトークンを更新しました。") }
        } catch (e: ZeppException) {
            log("トークンの更新に失敗: ${e.message}")
            null
        }
    }

    private fun fetchAppToken(loginToken: String?, appName: String = ZeppSession.ZEPP_LIFE_APP): String {
        if (loginToken == null) throw ZeppException("ログイントークンが返ってきませんでした。")
        for (host in listOf("account.huami.com", "account-cn.huami.com")) {
            val res = http.request(
                method = "GET",
                url = "https://$host/v1/client/app_tokens?app_name=${enc(appName)}&login_token=${enc(loginToken)}",
                headers = appHeaders + ("app_name" to appName),
            )
            val token = (parseObject(res.body)?.get("token_info") as? JsonObject)?.str("app_token")
            if (res.status == 200 && token != null) return token
            log("app_tokens ($host): HTTP ${res.status} ${res.body.take(120)}")
        }
        throw ZeppException("アプリ用トークンを取得できませんでした。")
    }

    /** The login answer can list region hosts; use the one that stands for api-mifit.huami.com. */
    private fun pickHost(loginAnswer: JsonObject): String {
        val domains = loginAnswer["domains"] as? JsonArray ?: return ZeppSession.DEFAULT_HOST
        for (d in domains) {
            val o = d as? JsonObject ?: continue
            val host = o.str("host") ?: continue
            val cnames = (o["cnames"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            if ("api-mifit.huami.com" in cnames || host.startsWith("api-mifit")) return host
        }
        return ZeppSession.DEFAULT_HOST
    }

    /** Reads days from the cloud. queryType "detail" includes per-minute data, "summary" does not. */
    fun readBandData(session: ZeppSession, from: LocalDate, to: LocalDate, queryType: String = "detail"): JsonArray {
        val url = "https://${session.host}/v1/data/band_data.json?query_type=$queryType&device_type=android_phone" +
            "&userid=${enc(session.userId)}&from_date=$from&to_date=$to"
        val res = http.request("GET", url, sessionHeaders(session))
        checkAuth(res)
        val obj = parseObject(res.body) ?: throw ZeppException("読み取りの応答が読めませんでした(HTTP ${res.status})。", res.status)
        val data = obj["data"] ?: return JsonArray(emptyList())
        return when (data) {
            is JsonArray -> data
            is JsonPrimitive -> {
                // Some hosts send the list base64-encoded.
                val decoded = String(java.util.Base64.getDecoder().decode(data.content))
                json.parseToJsonElement(decoded).jsonArray
            }
            else -> JsonArray(emptyList())
        }
    }

    /** Weight records (newest first), as (epoch second, kg). Read only, to show what the account holds. */
    fun readWeights(session: ZeppSession, fromSec: Long, toSec: Long): List<Pair<Long, Double>> =
        readWeightRecords(session, fromSec, toSec).mapNotNull { o ->
            val t = (o["generatedTime"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return@mapNotNull null
            val w = ((o["summary"] as? JsonObject)?.get("weight") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: return@mapNotNull null
            t to w
        }

    /** Weight records as Zepp stores them, newest first. */
    fun readWeightRecords(session: ZeppSession, fromSec: Long, toSec: Long): List<JsonObject> {
        val url = "https://${session.host}/users/${enc(session.userId)}/members/-1/weightRecords" +
            "?fromTime=$fromSec&toTime=$toSec&limit=200&isForward=0"
        val res = http.request("GET", url, sessionHeaders(session))
        checkAuth(res)
        return Weights.items(parseObject(res.body))
    }

    /** Adds weighings to Zepp Life's weight records. */
    fun addWeights(session: ZeppSession, entries: List<WeightEntry>, source: WeightSource): String {
        if (entries.isEmpty()) return ""
        val res = http.request(
            method = "POST",
            url = "https://${session.host}/users/${enc(session.userId)}/members/-1/weightRecords",
            headers = sessionHeaders(session) + ("content-type" to "application/json"),
            body = Weights.body(session.userId, entries, source),
        )
        checkAuth(res)
        if (res.status != 200) throw ZeppException("Zeppが体重を受け付けませんでした(HTTP ${res.status}: ${res.body.take(200)})", res.status)
        return res.body.take(200)
    }

    /** Uploads one day. Returns the server's answer as text. */
    fun uploadDay(session: ZeppSession, dataJson: String, deviceId: String): String {
        val nowSec = System.currentTimeMillis() / 1000
        val res = http.request(
            method = "POST",
            url = "https://${session.host}/v1/data/band_data.json?t=${System.currentTimeMillis()}",
            headers = sessionHeaders(session) + ("content-type" to FORM),
            body = form(
                "userid" to session.userId,
                "last_sync_data_time" to nowSec.toString(),
                "device_type" to "0",
                "last_deviceid" to deviceId,
                "data_json" to dataJson,
            ),
        )
        checkAuth(res)
        if (res.status == 429) throw ZeppException("送信が多すぎると言われました。しばらく待ってください。", 429)
        val obj = parseObject(res.body)
        val code = (obj?.get("code") as? JsonPrimitive)?.intOrNull
        val message = obj?.str("message")
        if (res.status != 200 || !(code == 1 || message == "success")) {
            throw ZeppException("Zeppが受け付けませんでした(HTTP ${res.status}: ${res.body.take(200)})", res.status)
        }
        return res.body.take(200)
    }

    /** Finds the user id from day records when only an app token is known (web sign-in). */
    fun discoverUserId(appToken: String, host: String = ZeppSession.DEFAULT_HOST): String? {
        val today = LocalDate.now()
        val url = "https://$host/v1/data/band_data.json?query_type=summary&device_type=android_phone" +
            "&from_date=${today.minusDays(60)}&to_date=$today"
        val res = http.request("GET", url, appHeaders + ("apptoken" to appToken))
        checkAuth(res)
        val obj = parseObject(res.body) ?: return null
        val data = obj["data"] as? JsonArray ?: return null
        for (d in data) {
            val uid = (d as? JsonObject)?.str("uid") ?: continue
            if (uid.all { it.isDigit() }) return uid
        }
        return null
    }

    private fun checkAuth(res: HttpResponse) {
        if (res.status == 401 || res.status == 403) {
            throw ZeppException(
                "Zeppのサインインが切れました(HTTP ${res.status}: ${res.body.take(160).ifBlank { "本文なし" }})。" +
                    "Zepp Lifeでサインインすると、こちらのサインインは切れます。",
                res.status,
                tokenExpired = true,
            )
        }
    }

    private fun parseObject(body: String): JsonObject? =
        try { json.parseToJsonElement(body) as? JsonObject } catch (e: Exception) { null }

    companion object {
        const val FORM = "application/x-www-form-urlencoded; charset=UTF-8"

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        fun form(vararg pairs: Pair<String, String>): String =
            pairs.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

        fun queryParams(url: String): Map<String, String> {
            val q = url.substringAfter('?', "").substringBefore('#')
            if (q.isEmpty()) return emptyMap()
            return q.split('&').filter { it.isNotEmpty() }.associate {
                val k = it.substringBefore('=')
                val v = it.substringAfter('=', "")
                URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
            }
        }

        /** Zepp Life's (Mi Fit's) own Xiaomi OAuth client, as used by the app and by MiFit-Hack-API. */
        const val XIAOMI_REDIRECT = "https://api-mifit-cn.huami.com/huami.health.loginview.do_not"
        const val XIAOMI_AUTHORIZE_URL =
            "https://account.xiaomi.com/oauth2/authorize?skip_confirm=false&client_id=428135909242707968&pt=1" +
                "&scope=1+6000+16001+20000&redirect_uri=https%3A%2F%2Fapi-mifit-cn.huami.com%2Fhuami.health.loginview.do_not" +
                "&_locale=ja_JP&response_type=code"

        /** A random 16-hex-digit device id for this install. */
        /** What Android reports as a Wi-Fi address to every app; Zepp Life on the same phone sends it too. */
        const val SHARED_DEVICE_ID = "02:00:00:00:00:00"
        const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

        /** A device address of our own, so this app's sign-in is not the same "device" as Zepp Life's. */
        fun newLoginDeviceId(): String {
            val r = java.security.SecureRandom()
            val bytes = ByteArray(6).also { r.nextBytes(it) }
            bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte() // locally administered, unicast
            if (bytes.drop(1).all { it.toInt() == 0 }) bytes[5] = 1
            return bytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
        }

        fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull() ?: "?"

        fun isXiaomiHost(url: String): Boolean {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            val host = uri.host ?: return false
            return uri.scheme == "https" && (host == "xiaomi.com" || host.endsWith(".xiaomi.com") || host == "mi.com" || host.endsWith(".mi.com"))
        }

        fun newDeviceId(): String = UUID.randomUUID().toString().replace("-", "").take(16).uppercase()
    }
}

internal fun JsonObject.str(key: String): String? {
    val e: JsonElement = this[key] ?: return null
    return (e as? JsonPrimitive)?.contentOrNull
}

/** Cookies picked up along a redirect chain, kept per host (or domain when the cookie names one). */
internal class CookieJar {
    private data class Entry(val domain: String, val hostOnly: Boolean, val name: String, val value: String)
    private val entries = mutableListOf<Entry>()

    fun add(url: String, setCookie: String) {
        val host = ZeppClient.hostOf(url).lowercase()
        val parts = setCookie.split(";").map { it.trim() }
        val nv = parts.firstOrNull() ?: return
        val eq = nv.indexOf('=')
        if (eq <= 0) return
        val name = nv.substring(0, eq).trim()
        val value = nv.substring(eq + 1).trim()
        val domainAttr = parts.drop(1).firstOrNull { it.lowercase().startsWith("domain=") }
            ?.substringAfter('=')?.trim()?.trimStart('.')?.lowercase()
        val domain = if (domainAttr != null && (host == domainAttr || host.endsWith(".$domainAttr"))) domainAttr else host
        entries.removeAll { it.domain == domain && it.name == name }
        val expired = parts.drop(1).any { it.lowercase() == "max-age=0" } || value.isEmpty() || value == "EXPIRED"
        if (!expired) entries += Entry(domain, domainAttr == null, name, value)
    }

    /** Cookie header for [url]: the web view's cookies, with newer ones from this chain on top. */
    fun headerFor(url: String, base: String?): String {
        val host = ZeppClient.hostOf(url).lowercase()
        val map = linkedMapOf<String, String>()
        base?.split(";")?.forEach { c ->
            val i = c.indexOf('=')
            if (i > 0) map[c.substring(0, i).trim()] = c.substring(i + 1).trim()
        }
        entries.filter { if (it.hostOnly) host == it.domain else host == it.domain || host.endsWith(".${it.domain}") }
            .forEach { map[it.name] = it.value }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}

data class HttpResponse(val status: Int, val headers: Map<String, String>, val body: String)

interface HttpTransport {
    fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String? = null,
        followRedirects: Boolean = true,
    ): HttpResponse
}

class UrlConnectionTransport(private val timeoutMs: Int = 30_000) : HttpTransport {
    override fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        followRedirects: Boolean,
    ): HttpResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.instanceFollowRedirects = followRedirects
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            val outHeaders = conn.headerFields
                .filterKeys { it != null }
                .mapKeys { it.key.lowercase() }
                .mapValues { (k, v) -> v.joinToString(if (k == "set-cookie") "\n" else ",") }
            return HttpResponse(status, outHeaders, text)
        } finally {
            conn.disconnect()
        }
    }
}
