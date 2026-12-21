package zeppbridge.core

import java.time.LocalDate

/** Sleep stage types as Zepp Life stores them in summary.slp.stage[].mode. */
enum class SleepStageType(val zeppMode: Int) {
    LIGHT(4),
    DEEP(5),
    AWAKE(7),
    REM(8),
}

/** One sleep stage, in epoch seconds [startSec, endSec). */
data class SleepStage(val startSec: Long, val endSec: Long, val type: SleepStageType)

/** One sleep session (for example last night), in epoch seconds [startSec, endSec). */
data class SleepSession(
    val startSec: Long,
    val endSec: Long,
    val stages: List<SleepStage>,
) {
    val durationSec: Long get() = endSec - startSec
}

/**
 * Everything we know about one local calendar day, read from Health Connect.
 *
 * Arrays are indexed by minute of the local day (0 = 00:00, 1439 = 23:59).
 */
data class DayInput(
    val date: LocalDate,
    /** Offset of the local time zone from UTC, in seconds (Japan: 32400). */
    val zoneOffsetSec: Int,
    /** Epoch second of local midnight that starts [date]. */
    val midnightEpochSec: Long,
    val stepsPerMinute: IntArray = IntArray(MINUTES_PER_DAY),
    /** Average heart rate per minute; 0 = no reading. */
    val heartRatePerMinute: IntArray = IntArray(MINUTES_PER_DAY),
    val distanceMeters: Int = 0,
    val activeCaloriesKcal: Int = 0,
    val restingHeartRate: Int = 0,
    /** All sleep sessions that overlap this day (used for the per-minute data). */
    val sleepSessions: List<SleepSession> = emptyList(),
    /** Minutes of this day at or after this index are in the future (0..1440). */
    val firstFutureMinute: Int = MINUTES_PER_DAY,
) {
    val totalSteps: Int get() = stepsPerMinute.sum()

    /**
     * The night that ends on this day, which Zepp files under this date. Huawei Health can split
     * one night into pieces when the person wakes for a while; pieces ending on this day that
     * follow each other within [NIGHT_GAP_SEC] are joined, with no stage over the gap.
     */
    val mainSleep: SleepSession?
        get() {
            val dayStart = midnightEpochSec
            val dayEnd = midnightEpochSec + SECONDS_PER_DAY
            val ending = sleepSessions.filter { it.endSec in dayStart until dayEnd }.sortedBy { it.startSec }
            val longest = ending.maxByOrNull { it.durationSec } ?: return null
            val i = ending.indexOf(longest)
            var from = i
            while (from > 0 && ending[from].startSec - ending[from - 1].endSec <= NIGHT_GAP_SEC) from--
            var to = i
            while (to < ending.size - 1 && ending[to + 1].startSec - ending[to].endSec <= NIGHT_GAP_SEC) to++
            if (from == to) return longest
            val parts = ending.subList(from, to + 1)
            return SleepSession(
                startSec = parts.first().startSec,
                endSec = parts.maxOf { it.endSec },
                stages = parts.flatMap { p -> p.stages.ifEmpty { listOf(SleepStage(p.startSec, p.endSec, SleepStageType.LIGHT)) } },
            )
        }

    companion object {
        const val MINUTES_PER_DAY = 1440
        const val SECONDS_PER_DAY = 86_400L
        /** Longest wake between two pieces of one night. */
        const val NIGHT_GAP_SEC = 3 * 3600L
    }
}

/** Options that change how a day is encoded. */
data class EncodeOptions(
    /** Mark sleep minutes in the per-minute data as well as the summary. */
    val sleepInMinuteData: Boolean = true,
    /** Daily step goal written into the summary. */
    val stepGoal: Int = 8000,
    /**
     * Fill heart-rate gaps during sleep from the nearest readings. A real band measures every
     * minute at night; Health Connect often has a reading only every few minutes.
     */
    val fillSleepHeartRate: Boolean = true,
    /** Pseudo device id (16 hex chars) this app uses as the data source. */
    val deviceId: String = "0000000000000000",
)
