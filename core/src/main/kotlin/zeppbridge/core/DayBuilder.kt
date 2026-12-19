package zeppbridge.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min

/** A count over a time span, in epoch seconds [startSec, endSec). */
data class Interval(val startSec: Long, val endSec: Long, val value: Double)

/** A single reading at a moment. */
data class Sample(val timeSec: Long, val value: Int)

/** Turns plain records (as read from Health Connect) into one [DayInput]. */
object DayBuilder {

    fun build(
        date: LocalDate,
        zone: ZoneId,
        steps: List<Interval>,
        distanceMeters: List<Interval>,
        activeCaloriesKcal: List<Interval>,
        heartRate: List<Sample>,
        restingHeartRate: List<Sample>,
        sleep: List<SleepSession>,
        now: Instant = Instant.now(),
    ): DayInput {
        val midnight = date.atStartOfDay(zone).toEpochSecond()
        val nextMidnight = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val offset = zone.rules.getOffset(Instant.ofEpochSecond(midnight + 43_200)).totalSeconds

        val stepsPerMinute = spreadPerMinute(steps, midnight)
        val hr = averagePerMinute(heartRate, midnight)
        val resting = restingHeartRate.filter { it.timeSec in midnight until nextMidnight }.maxByOrNull { it.timeSec }?.value ?: 0
        val nowSec = now.epochSecond
        val firstFuture = when {
            nowSec >= nextMidnight -> DayInput.MINUTES_PER_DAY
            nowSec <= midnight -> 0
            else -> ((nowSec - midnight) / 60 + 1).toInt()
        }

        return DayInput(
            date = date,
            zoneOffsetSec = offset,
            midnightEpochSec = midnight,
            stepsPerMinute = stepsPerMinute,
            heartRatePerMinute = hr,
            distanceMeters = sumWithin(distanceMeters, midnight, nextMidnight).toInt(),
            activeCaloriesKcal = sumWithin(activeCaloriesKcal, midnight, nextMidnight).toInt(),
            restingHeartRate = resting,
            sleepSessions = sleep.filter { it.endSec > midnight && it.startSec < nextMidnight },
            firstFutureMinute = firstFuture,
        )
    }

    /** Spreads each interval's count over the minutes it covers, in proportion to the overlap. */
    fun spreadPerMinute(intervals: List<Interval>, midnightSec: Long): IntArray {
        val exact = DoubleArray(DayInput.MINUTES_PER_DAY)
        val dayEnd = midnightSec + DayInput.SECONDS_PER_DAY
        for (iv in intervals) {
            if (iv.value <= 0) continue
            val length = max(1L, iv.endSec - iv.startSec)
            val from = max(iv.startSec, midnightSec)
            val to = min(max(iv.endSec, iv.startSec + 1), dayEnd)
            if (to <= from) continue
            var t = from
            while (t < to) {
                val minute = ((t - midnightSec) / 60).toInt()
                val minuteEnd = midnightSec + (minute + 1) * 60L
                val segEnd = min(minuteEnd, to)
                exact[minute] += iv.value * (segEnd - t) / length
                t = segEnd
            }
        }
        // Round while keeping the day total, and keep each minute within one byte.
        val out = IntArray(DayInput.MINUTES_PER_DAY)
        var carry = 0.0
        for (m in 0 until DayInput.MINUTES_PER_DAY) {
            val wanted = exact[m] + carry
            var whole = Math.round(wanted).toInt().coerceAtLeast(0)
            if (whole > 255) whole = 255
            carry = wanted - whole
            out[m] = whole
        }
        // Whatever is still left over (very rare) goes to the last minutes with room.
        var left = Math.round(carry).toInt()
        var m = DayInput.MINUTES_PER_DAY - 1
        while (left > 0 && m >= 0) {
            val room = 255 - out[m]
            val add = min(room, left)
            out[m] += add
            left -= add
            m--
        }
        return out
    }

    fun averagePerMinute(samples: List<Sample>, midnightSec: Long): IntArray {
        val sum = IntArray(DayInput.MINUTES_PER_DAY)
        val count = IntArray(DayInput.MINUTES_PER_DAY)
        for (s in samples) {
            val minute = Math.floorDiv(s.timeSec - midnightSec, 60L)
            if (minute < 0 || minute >= DayInput.MINUTES_PER_DAY) continue
            sum[minute.toInt()] += s.value
            count[minute.toInt()]++
        }
        return IntArray(DayInput.MINUTES_PER_DAY) { if (count[it] == 0) 0 else Math.round(sum[it].toDouble() / count[it]).toInt() }
    }

    /** Sums the part of each interval that falls inside [fromSec, toSec). */
    fun sumWithin(intervals: List<Interval>, fromSec: Long, toSec: Long): Double {
        var total = 0.0
        for (iv in intervals) {
            val length = max(1L, iv.endSec - iv.startSec)
            val overlap = min(iv.endSec, toSec) - max(iv.startSec, fromSec)
            if (iv.endSec == iv.startSec && iv.startSec in fromSec until toSec) {
                total += iv.value
            } else if (overlap > 0) {
                total += iv.value * overlap / length
            }
        }
        return total
    }
}
