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

    /** The main sleep that ends on this day, which Zepp files under this date. */
    val mainSleep: SleepSession?
        get() {
            val dayStart = midnightEpochSec
            val dayEnd = midnightEpochSec + SECONDS_PER_DAY
            return sleepSessions
                .filter { it.endSec in dayStart until dayEnd }
                .maxByOrNull { it.durationSec }
        }

    companion object {
        const val MINUTES_PER_DAY = 1440
        const val SECONDS_PER_DAY = 86_400L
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
