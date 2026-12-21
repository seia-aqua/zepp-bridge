package zeppbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CodecTest {
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val date = LocalDate.of(2026, 12, 18)
    private val midnight = date.atStartOfDay(tokyo).toEpochSecond()

    private fun sampleDay(): DayInput {
        val sleep = SleepSession(
            startSec = midnight - 3600, // 23:00 the day before
            endSec = midnight + 7 * 3600, // 07:00
            stages = listOf(
                SleepStage(midnight - 3600, midnight + 3600, SleepStageType.LIGHT),
                SleepStage(midnight + 3600, midnight + 3 * 3600, SleepStageType.DEEP),
                SleepStage(midnight + 3 * 3600, midnight + 3 * 3600 + 600, SleepStageType.AWAKE),
                SleepStage(midnight + 3 * 3600 + 600, midnight + 5 * 3600, SleepStageType.REM),
                SleepStage(midnight + 5 * 3600, midnight + 7 * 3600, SleepStageType.LIGHT),
            ),
        )
        return DayBuilder.build(
            date = date,
            zone = tokyo,
            steps = listOf(Interval(midnight + 8 * 3600, midnight + 9 * 3600, 1000.0), Interval(midnight + 12 * 3600, midnight + 12 * 3600 + 900, 1500.0)),
            distanceMeters = listOf(Interval(midnight + 8 * 3600, midnight + 9 * 3600, 800.0)),
            activeCaloriesKcal = listOf(Interval(midnight, midnight + 86400, 250.0)),
            heartRate = listOf(Sample(midnight + 8 * 3600 + 5, 70), Sample(midnight + 8 * 3600 + 30, 74), Sample(midnight + 10 * 3600, 90)),
            restingHeartRate = listOf(Sample(midnight + 6 * 3600, 55)),
            sleep = listOf(sleep),
            now = Instant.ofEpochSecond(midnight + 2 * 86400),
        )
    }

    @Test
    fun stepsKeepTheirTotal() {
        val day = sampleDay()
        assertEquals(2500, day.totalSteps)
        assertEquals(800, day.distanceMeters)
        assertEquals(250, day.activeCaloriesKcal)
        assertEquals(55, day.restingHeartRate)
        assertEquals(36, day.zoneOffsetSec / 900)
        // 1000 steps over 60 minutes is 16 or 17 a minute.
        assertTrue(day.stepsPerMinute.slice(480 until 540).all { it in 16..17 })
        assertEquals(72, day.heartRatePerMinute[480])
    }

    @Test
    fun payloadHasTheShapeTheScriptsUse() {
        val day = sampleDay()
        val text = BandDataCodec.dataJson(day, EncodeOptions(deviceId = "ABCDEF0123456789"))
        val arr = Json.parseToJsonElement(text).jsonArray
        assertEquals(1, arr.size)
        val obj = arr[0].jsonObject
        assertEquals(setOf("data_hr", "date", "data", "summary", "source", "type"), obj.keys)
        assertEquals("2026-12-18", obj["date"]!!.jsonPrimitive.content)

        val hrB64 = obj["data_hr"]!!.jsonPrimitive.content
        assertEquals(1920, hrB64.length) // 1440 bytes, same length as the "\/v7+" * 480 template
        val minute = obj["data"]!!.jsonArray[0].jsonObject
        val valueB64 = minute["value"]!!.jsonPrimitive.content
        assertEquals(5760, valueB64.length) // same length as the "A" * 5760 template
        assertEquals(36, minute["tz"]!!.jsonPrimitive.int)
        assertEquals(24, minute["src"]!!.jsonPrimitive.int)

        val bytes = Base64.getDecoder().decode(valueB64)
        // steps sit in the third byte of each minute
        var steps = 0
        for (m in 0 until 1440) steps += bytes[m * 3 + 2].toInt() and 0xFF
        assertEquals(2500, steps)
        assertEquals(BandDataCodec.KIND_ACTIVITY, bytes[480 * 3].toInt() and 0xFF)
        assertEquals(BandDataCodec.KIND_SLEEP, bytes[90 * 3].toInt() and 0xFF)
        assertEquals(BandDataCodec.KIND_SLEEP, bytes[30 * 3].toInt() and 0xFF)
        assertEquals(BandDataCodec.KIND_IDLE, bytes[185 * 3].toInt() and 0xFF) // awake 03:00-03:10
        assertEquals(BandDataCodec.KIND_IDLE, bytes[1000 * 3].toInt() and 0xFF)

        val summary = Json.parseToJsonElement(obj["summary"]!!.jsonPrimitive.content).jsonObject
        assertEquals("32400", summary["tz"]!!.jsonPrimitive.content)
        val stp = summary["stp"]!!.jsonObject
        assertEquals(2500, stp["ttl"]!!.jsonPrimitive.int)
        val slp = summary["slp"]!!.jsonObject
        assertEquals(120, slp["dp"]!!.jsonPrimitive.int)
        assertEquals(240, slp["lt"]!!.jsonPrimitive.int)
        assertEquals(110, slp["dt"]!!.jsonPrimitive.int)
        assertEquals(10, slp["wk"]!!.jsonPrimitive.int)
        assertEquals(1, slp["wc"]!!.jsonPrimitive.int)
        assertEquals(55, slp["rhr"]!!.jsonPrimitive.int)
        val stages = slp["stage"]!!.jsonArray.map { it.jsonObject }
        // Like real band data: 23:00 the evening before is minute 1380, 01:00 is 1500.
        assertEquals(1380, stages[0]["start"]!!.jsonPrimitive.int)
        assertEquals(1499, stages[0]["stop"]!!.jsonPrimitive.int)
        assertEquals(listOf(4, 5, 7, 8, 4), stages.map { it["mode"]!!.jsonPrimitive.int })
    }

    @Test
    fun noSleepGivesTheEmptyTemplate() {
        val day = DayBuilder.build(date, tokyo, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), Instant.ofEpochSecond(midnight + 3600))
        val slp = BandDataCodec.sleepSummary(day)
        assertEquals(0, slp["st"]!!.jsonPrimitive.int)
        assertEquals(-1440, slp["usrSt"]!!.jsonPrimitive.int)
        val bytes = BandDataCodec.encodeMinuteData(day, EncodeOptions())
        assertEquals(BandDataCodec.KIND_FUTURE, bytes[200 * 3].toInt() and 0xFF)
        assertEquals(BandDataCodec.KIND_IDLE, bytes[10 * 3].toInt() and 0xFF)
    }

    @Test
    fun analysisReadsBackWhatWeWrite() {
        val day = sampleDay()
        val obj = Json.parseToJsonElement(BandDataCodec.dataJson(day, EncodeOptions())).jsonArray[0].jsonObject
        val summary = obj["summary"]!!.jsonPrimitive.content
        val value = obj["data"]!!.jsonArray[0].jsonObject["value"]!!.jsonPrimitive.content
        // The read API sends summary base64-encoded and the minute data as a base64 string.
        val readBack = buildJsonArray {
            addJsonObject {
                put("date_time", "2026-12-18")
                put("uid", "12345")
                put("summary", Base64.getEncoder().encodeToString(summary.toByteArray()))
                put("data", value)
                put("data_hr", obj["data_hr"]!!.jsonPrimitive.content)
            }
        }
        val report = Analysis.report(readBack).single()
        assertEquals(2500, report.steps)
        assertEquals(2, report.heartRateMinutes)
        assertEquals(5, report.sleepStages.size)
        assertNotNull(report.kindsBySleepMode[5])
        assertTrue(Analysis.format(listOf(report)).contains("2026-12-18"))
    }

    @Test
    fun loginFollowsTheTwoSteps() {
        val calls = mutableListOf<String>()
        val fake = object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean): HttpResponse {
                calls += "$method $url"
                return when {
                    url.contains("/registrations/") -> HttpResponse(
                        303,
                        mapOf("location" to "https://s3-us-west-2.amazonaws.com/hm-registration/successsignin.html?region=jp&access=ACC123&country_code=JP&expiration=1"),
                        "",
                    )
                    url.contains("/v2/client/login") -> {
                        val form = body!!.split("&").associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }
                        assertEquals("ACC123", form["code"])
                        assertEquals("JP", form["country_code"])
                        HttpResponse(200, emptyMap(), """{"token_info":{"login_token":"L","app_token":"APP","user_id":"9876"},"domains":[{"host":"api-mifit-us2.huami.com","cnames":["api-mifit.huami.com"]}]}""")
                    }
                    url.contains("band_data.json") && method == "POST" -> HttpResponse(200, emptyMap(), """{"code":1,"message":"success"}""")
                    else -> HttpResponse(404, emptyMap(), "")
                }
            }
        }
        val client = ZeppClient(fake)
        val session = client.login("someone@example.com", "pw")
        assertEquals(ZeppSession("APP", "9876", "api-mifit-us2.huami.com", "L"), session)
        client.uploadDay(session, BandDataCodec.dataJson(sampleDay(), EncodeOptions()), "0000000000000000")
        assertTrue(calls.last().startsWith("POST https://api-mifit-us2.huami.com/v1/data/band_data.json"))
    }

    @Test
    fun xiaomiCodeIsExchangedLikeZeppLifeDoes() {
        var form: Map<String, String> = emptyMap()
        val fake = object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean): HttpResponse {
                form = body!!.split("&").associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }
                return HttpResponse(200, emptyMap(), """{"token_info":{"login_token":"L","app_token":"APP2","user_id":"555"}}""")
            }
        }
        val session = ZeppClient(fake).loginWithXiaomiCode("CODE9")
        assertEquals(ZeppSession("APP2", "555", ZeppSession.DEFAULT_HOST, "L"), session)
        assertEquals(ZeppClient.XIAOMI_AUTHORIZE_URL, XiaomiClient.ZEPP_LIFE.authorizeUrl.replace("_locale=ja_JP", "_locale=ja_JP"))
        assertEquals("xiaomi-hm-mifit", form["third_name"])
        assertEquals("request_token", form["grant_type"])
        assertEquals("CODE9", form["code"])
        assertEquals("com.xiaomi.hm.health", form["app_name"])
        val q = ZeppClient.queryParams(ZeppClient.XIAOMI_REDIRECT + "?code=abc%2Bd&state=x")
        assertEquals("abc+d", q["code"])
    }

    @Test
    fun stageMinutesMatchARealBandNight() {
        // Read back from a real Zepp Life account: the night filed under 2023-05-11 starts at
        // epoch 1683724920 (22:22 JST on the 10th) and its first stage starts at minute 1342.
        val d = LocalDate.of(2023, 5, 11)
        val st = 1683724920L
        val ed = 1683738840L
        val day = DayBuilder.build(d, tokyo, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            listOf(SleepSession(st, ed, listOf(SleepStage(st, st + 13 * 60, SleepStageType.LIGHT), SleepStage(st + 13 * 60, ed, SleepStageType.DEEP)))),
            Instant.ofEpochSecond(ed + 86400))
        val stages = BandDataCodec.sleepSummary(day)["stage"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1342, stages[0]["start"]!!.jsonPrimitive.int)
        assertEquals(1354, stages[0]["stop"]!!.jsonPrimitive.int)
        assertEquals(1355, stages[1]["start"]!!.jsonPrimitive.int)
    }

    @Test
    fun expiredTokenIsRefreshedWithTheLoginToken() {
        val fake = object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean): HttpResponse =
                if (url.contains("/v1/client/app_tokens") && url.contains("login_token=LT")) {
                    HttpResponse(200, emptyMap(), """{"token_info":{"app_token":"NEW"}}""")
                } else HttpResponse(404, emptyMap(), "")
        }
        val s = ZeppClient(fake).refresh(ZeppSession("OLD", "1", ZeppSession.DEFAULT_HOST, "LT"))
        assertEquals("NEW", s?.appToken)
        assertEquals(null, ZeppClient(fake).refresh(ZeppSession("OLD", "1")))
    }

    @Test
    fun xiaomiCodeComesBackSilentlyAndStaysOnXiaomi() {
        val seen = mutableListOf<Pair<String, String?>>()
        val client = XiaomiClient.ZEPP_APP
        val fake = object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean): HttpResponse {
                seen += url to headers["cookie"]
                return if (url.contains("/oauth2/authorize")) {
                    assertTrue(url.contains("skip_confirm=true"))
                    HttpResponse(302, mapOf("location" to "/fe/service/oauth2/sts?x=1", "set-cookie" to "sts=S1; Path=/; Domain=.xiaomi.com\nold=; Max-Age=0"), "")
                } else {
                    HttpResponse(302, mapOf("location" to client.redirect + "?code=C42&state=s"), "")
                }
            }
        }
        val code = ZeppClient(fake).xiaomiCodeSilently(client) { if (it.contains("account.xiaomi.com")) "passToken=P; userId=1" else null }
        assertEquals("C42", code)
        assertEquals(2, seen.size)
        assertEquals("passToken=P; userId=1", seen[0].second)
        assertEquals("passToken=P; userId=1; sts=S1", seen[1].second)
        assertTrue(seen.all { ZeppClient.isXiaomiHost(it.first) })

        val evil = object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean): HttpResponse =
                HttpResponse(302, mapOf("location" to "https://example.com/steal"), "")
        }
        val calls = mutableListOf<String>()
        val guarded = object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean): HttpResponse {
                calls += url
                return evil.request(method, url, headers, body, followRedirects)
            }
        }
        assertEquals(null, ZeppClient(guarded).xiaomiCodeSilently(client) { "passToken=P" })
        assertEquals(1, calls.size)
        assertEquals(null, ZeppClient(object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean) =
                HttpResponse(200, emptyMap(), "<html>login</html>")
        }).xiaomiCodeSilently(client) { null })
    }

    @Test
    fun loginDeviceIdIsOurOwn() {
        val id = ZeppClient.newLoginDeviceId()
        assertTrue(Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$").matches(id), id)
        assertTrue(id != ZeppClient.SHARED_DEVICE_ID)
        assertEquals(2, id.substring(0, 2).toInt(16) and 0x03)
    }

    @Test
    fun sleepMinutesLookLikeARealBandNight() {
        val d = LocalDate.of(2026, 12, 19)
        val mid = d.atStartOfDay(tokyo).toEpochSecond()
        val hr = IntArray(1440)
        hr[60] = 60; hr[90] = 70 // readings at 01:00 and 01:30 only
        val day = DayInput(d, 32400, mid, heartRatePerMinute = hr,
            sleepSessions = listOf(SleepSession(mid, mid + 4 * 3600, listOf(
                SleepStage(mid, mid + 2 * 3600, SleepStageType.LIGHT),
                SleepStage(mid + 2 * 3600, mid + 3 * 3600, SleepStageType.DEEP),
                SleepStage(mid + 3 * 3600, mid + 4 * 3600, SleepStageType.AWAKE)))))
        val bytes = BandDataCodec.encodeMinuteData(day, EncodeOptions())
        val lightInt = (0 until 120).map { bytes[it * 3 + 1].toInt() and 0xFF }
        assertTrue(lightInt.count { it == 0 } > 90, "light sleep mostly still")
        assertTrue(lightInt.any { it > 0 }, "light sleep moves now and then")
        assertTrue((120 until 180).all { bytes[it * 3 + 1].toInt() == 0 && (bytes[it * 3].toInt() and 0xFF) == 0x78 })
        val awake = (180 until 240).map { bytes[it * 3 + 1].toInt() and 0xFF }
        assertTrue(awake.toSet().size > 5 && awake.all { it in 8..32 })
        val filled = BandDataCodec.sleepFilledHeartRate(day)
        assertEquals(65, filled[75])
        assertEquals(60, filled[20])
        assertEquals(70, filled[140])
        assertEquals(0, filled[200], "no reading within an hour")
        assertEquals(0, filled[300], "not asleep")
        val noFill = BandDataCodec.encodeHeartRate(day, EncodeOptions(fillSleepHeartRate = false))
        assertEquals(0xFE, noFill[75].toInt() and 0xFF)
        val slp = BandDataCodec.sleepSummary(day)
        assertEquals("true", slp["supRem"]!!.jsonPrimitive.content)
    }

    @Test
    fun aNightSplitInTwoIsSentAsOne() {
        val d = LocalDate.of(2026, 12, 21)
        val mid = d.atStartOfDay(tokyo).toEpochSecond()
        val first = SleepSession(mid - 9 * 60, mid + 3 * 3600 + 48 * 60, listOf(SleepStage(mid - 9 * 60, mid + 3 * 3600 + 48 * 60, SleepStageType.LIGHT)))
        val second = SleepSession(mid + 5 * 3600, mid + 8 * 3600, listOf(SleepStage(mid + 5 * 3600, mid + 8 * 3600, SleepStageType.DEEP)))
        val nap = SleepSession(mid + 15 * 3600, mid + 15 * 3600 + 1800, emptyList())
        val day = DayInput(d, 32400, mid, sleepSessions = listOf(second, nap, first))
        val night = day.mainSleep!!
        assertEquals(first.startSec, night.startSec)
        assertEquals(second.endSec, night.endSec)
        val slp = BandDataCodec.sleepSummary(day)
        assertEquals(237, slp["lt"]!!.jsonPrimitive.int)
        assertEquals(180, slp["dp"]!!.jsonPrimitive.int)
        assertEquals(0, slp["wk"]!!.jsonPrimitive.int)
        assertEquals(null, slp["ss"])
    }
}
