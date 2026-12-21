package zeppbridge.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Base64
import kotlin.math.max
import kotlin.math.min

/**
 * Encodes one day into the "data_json" format that Zepp Life (formerly Mi Fit) uploads to
 * /v1/data/band_data.json.
 *
 * What is known, and where it comes from (all public, reverse-engineered by others):
 * - The day object shape and summary keys: step-changing scripts that post this format
 *   (fenglizi38/Zepp-Steps-Automation, weihuiyong-coder/Zepp-Life-Steps) and readers of it
 *   (bentasker/zepp_to_influxdb, rounakdatta/zepp-life-mcp, micw/hacking-mifit-api).
 * - data_hr: 1440 bytes, one per minute, 0xFE/0xFF meaning "no reading" (bentasker, zepp-life-mcp).
 * - data[0].value: 1440 * 3 bytes, per minute [kind, intensity, steps]. The 5760-char base64
 *   templates in the scripts above are exactly that size; sample minutes such as 0x01 0x45 0x25
 *   (kind 1, intensity 69, 37 steps) match it.
 * - summary.slp.stage[].mode: 4 light, 5 deep, 7 awake, 8 REM; start/stop are minutes of the
 *   day, stop inclusive (bentasker, zepp-life-mcp, micw).
 * - data[0].tz is in quarter hours (32 = UTC+8 in the Chinese templates); summary.tz is seconds.
 *
 * Checked against real band data read back from a Zepp Life account (Dec 2026):
 * - summary.slp.stage[].start/stop count minutes from midnight of the day BEFORE the row's date,
 *   so a night filed under 2023-05-11 that started 22:22 on the 10th has start 1342, and minutes
 *   after midnight run past 1440.
 * - Per-minute kind bytes seen: 0x50 idle daytime, 0x60 walking (with steps; also in the uploaded
 *   templates), 0x78 asleep, 0x73 not worn, 0x76 charging, 0x7E no data yet. These match
 *   Gadgetbridge's HuamiExtendedSampleProvider (120 sleep, 115 not worn, 118 charging).
 *   Deep/light/REM is not in the minute bytes; it comes from summary.slp.stage.
 */
object BandDataCodec {
    const val SOURCE = 24

    // Per-minute kind bytes.
    const val KIND_ACTIVITY: Int = 0x60 // walking minutes, with steps in the third byte
    const val KIND_IDLE: Int = 0x50 // daytime minutes without steps
    const val KIND_FUTURE: Int = 0x7E // the not-yet-happened end of the day
    const val KIND_SLEEP: Int = 0x78 // asleep (any stage)

    const val HR_NONE: Int = 0xFE

    /** Per-minute sleep type for this day, or null where the person was not asleep. */
    fun sleepTypePerMinute(day: DayInput): Array<SleepStageType?> {
        val out = arrayOfNulls<SleepStageType>(DayInput.MINUTES_PER_DAY)
        for (session in day.sleepSessions) {
            val stages = session.stages.ifEmpty {
                listOf(SleepStage(session.startSec, session.endSec, SleepStageType.LIGHT))
            }
            for (stage in stages) {
                val from = max(0L, (stage.startSec - day.midnightEpochSec) / 60).toInt()
                val to = min(
                    DayInput.MINUTES_PER_DAY.toLong(),
                    ceilDiv(stage.endSec - day.midnightEpochSec, 60),
                ).toInt()
                for (m in from until to) out[m] = stage.type
            }
        }
        return out
    }

    /**
     * Per-minute [kind, intensity, steps]. Intensities follow what a real band wrote on the user's
     * own nights (Dec 2026 analysis): asleep minutes are mostly 0 with an occasional small
     * movement in light sleep, awake minutes at night and idle daytime minutes vary around 10-30.
     * A flat value all night was not shown as sleep by Zepp Life.
     */
    fun encodeMinuteData(day: DayInput, options: EncodeOptions): ByteArray {
        val bytes = ByteArray(DayInput.MINUTES_PER_DAY * 3)
        val sleep = if (options.sleepInMinuteData) sleepTypePerMinute(day) else arrayOfNulls(DayInput.MINUTES_PER_DAY)
        for (m in 0 until DayInput.MINUTES_PER_DAY) {
            val steps = day.stepsPerMinute[m].coerceIn(0, 255)
            val wobble = (m * 37 + day.date.dayOfYear * 11) % 97 // fixed pseudo-random 0..96
            val (kind, intensity) = when {
                steps > 0 -> KIND_ACTIVITY to min(255, 30 + steps)
                sleep[m] == SleepStageType.DEEP -> KIND_SLEEP to 0
                sleep[m] == SleepStageType.REM -> KIND_SLEEP to (if (wobble < 4) 3 + wobble else 0)
                sleep[m] == SleepStageType.LIGHT -> KIND_SLEEP to (if (wobble < 14) 4 + wobble else 0)
                sleep[m] == SleepStageType.AWAKE -> KIND_IDLE to 8 + wobble % 25
                m >= day.firstFutureMinute -> KIND_FUTURE to 0
                else -> KIND_IDLE to (if (wobble < 25) 0 else 5 + wobble % 26)
            }
            bytes[m * 3] = kind.toByte()
            bytes[m * 3 + 1] = intensity.toByte()
            bytes[m * 3 + 2] = steps.toByte()
        }
        return bytes
    }

    fun encodeHeartRate(day: DayInput, options: EncodeOptions = EncodeOptions()): ByteArray {
        val hr = if (options.fillSleepHeartRate) sleepFilledHeartRate(day) else day.heartRatePerMinute
        val bytes = ByteArray(DayInput.MINUTES_PER_DAY)
        for (m in 0 until DayInput.MINUTES_PER_DAY) {
            val bpm = hr[m]
            bytes[m] = (if (bpm in 25..250) bpm else HR_NONE).toByte()
        }
        return bytes
    }

    /**
     * Heart rate with gaps inside sleep filled: straight line between the readings on either side
     * when both are within [maxGap] minutes, otherwise the nearer reading if within [maxGap].
     */
    fun sleepFilledHeartRate(day: DayInput, maxGap: Int = 60): IntArray {
        val src = day.heartRatePerMinute
        val out = src.copyOf()
        val sleep = sleepTypePerMinute(day)
        for (m in 0 until DayInput.MINUTES_PER_DAY) {
            if (sleep[m] == null || src[m] > 0) continue
            var p = m - 1
            while (p >= 0 && m - p <= maxGap && src[p] <= 0) p--
            var n = m + 1
            while (n < DayInput.MINUTES_PER_DAY && n - m <= maxGap && src[n] <= 0) n++
            val hasP = p >= 0 && m - p <= maxGap && src[p] > 0
            val hasN = n < DayInput.MINUTES_PER_DAY && n - m <= maxGap && src[n] > 0
            out[m] = when {
                hasP && hasN -> Math.round(src[p] + (src[n] - src[p]) * (m - p).toDouble() / (n - p)).toInt()
                hasP -> src[p]
                hasN -> src[n]
                else -> 0
            }
        }
        return out
    }

    /** summary.slp for the sleep that ends on this day. */
    fun sleepSummary(day: DayInput): JsonObject {
        val sleep = day.mainSleep
        if (sleep == null) {
            return buildJsonObject {
                put("st", 0); put("ed", 0); put("dp", 0); put("lt", 0); put("wk", 0)
                put("usrSt", -1440); put("usrEd", -1440); put("wc", 0); put("is", 0)
                put("lb", 0); put("to", 0); put("dt", 0); put("rhr", day.restingHeartRate); put("ss", 0)
            }
        }
        val stages = mergeStages(
            sleep.stages.ifEmpty { listOf(SleepStage(sleep.startSec, sleep.endSec, SleepStageType.LIGHT)) },
        )
        var deep = 0; var light = 0; var rem = 0; var awake = 0; var wakeCount = 0
        val stageJson = buildJsonArray {
            for (s in stages) {
                // Minutes from midnight of the day before (Zepp files the night under the day it ends).
                val base = day.midnightEpochSec - DayInput.SECONDS_PER_DAY
                val start = Math.floorDiv(s.startSec - base, 60L).toInt()
                val stopExclusive = ceilDiv(s.endSec - base, 60).toInt()
                if (stopExclusive <= start) continue
                val minutes = stopExclusive - start
                when (s.type) {
                    SleepStageType.DEEP -> deep += minutes
                    SleepStageType.LIGHT -> light += minutes
                    SleepStageType.REM -> rem += minutes
                    SleepStageType.AWAKE -> { awake += minutes; wakeCount++ }
                }
                addJsonObject {
                    put("start", start)
                    put("stop", stopExclusive - 1)
                    put("mode", s.type.zeppMode)
                }
            }
        }
        return buildJsonObject {
            put("st", sleep.startSec)
            put("ed", sleep.endSec)
            put("dp", deep)
            put("lt", light)
            put("wk", awake)
            put("usrSt", -1440)
            put("usrEd", -1440)
            put("wc", wakeCount)
            put("is", 0)
            put("lb", 0)
            put("to", 0)
            put("dt", rem)
            put("rhr", day.restingHeartRate)
            // No "ss" (sleep score): Health Connect has none, and 0 showed as a score of 0.
            put("supNap", true)
            put("supRem", true)
            put("stage", stageJson)
        }
    }

    fun stepSummary(day: DayInput): JsonObject = buildJsonObject {
        put("ttl", day.totalSteps)
        put("dis", day.distanceMeters)
        put("cal", day.activeCaloriesKcal)
        put("wk", day.stepsPerMinute.count { it > 0 })
        put("rn", 0)
        put("runDist", 0)
        put("runCal", 0)
        putJsonArray("stage") {}
    }

    fun summary(day: DayInput, options: EncodeOptions): JsonObject = buildJsonObject {
        put("v", 6)
        put("slp", sleepSummary(day))
        put("stp", stepSummary(day))
        put("goal", options.stepGoal)
        put("tz", day.zoneOffsetSec.toString())
    }

    /** The JSON array for one day, exactly as sent in the data_json form field. */
    fun dataJson(day: DayInput, options: EncodeOptions): String {
        val b64 = Base64.getEncoder()
        val array = buildJsonArray {
            addJsonObject {
                put("data_hr", b64.encodeToString(encodeHeartRate(day, options)))
                put("date", day.date.toString())
                putJsonArray("data") {
                    addJsonObject {
                        put("start", 0)
                        put("stop", DayInput.MINUTES_PER_DAY - 1)
                        put("value", b64.encodeToString(encodeMinuteData(day, options)))
                        put("tz", day.zoneOffsetSec / 900)
                        put("did", options.deviceId)
                        put("src", SOURCE)
                    }
                }
                // The summary is itself a JSON string inside the JSON.
                put("summary", summary(day, options).toString())
                put("source", SOURCE)
                put("type", 0)
            }
        }
        return array.toString()
    }

    /** Joins neighbouring stages of the same type and drops empty ones. */
    fun mergeStages(stages: List<SleepStage>): List<SleepStage> {
        val sorted = stages.filter { it.endSec > it.startSec }.sortedBy { it.startSec }
        val out = ArrayList<SleepStage>()
        for (s in sorted) {
            val last = out.lastOrNull()
            if (last != null && last.type == s.type && s.startSec <= last.endSec + 60) {
                out[out.size - 1] = last.copy(endSec = max(last.endSec, s.endSec))
            } else {
                out += s
            }
        }
        return out
    }

    private fun ceilDiv(a: Long, b: Long): Long = -Math.floorDiv(-a, b)
}
