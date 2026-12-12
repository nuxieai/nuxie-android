package ai.nuxie.sdk.primer

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * The person's wall clock in [timeZone] for `nux_machine_clock` (`next HH:MM`).
 * Finds the first instant strictly after `afterMillis` at which the local wall
 * clock shows `hour:minute:00.000`, resolving DST spring-forward gaps to the
 * first valid instant after the gap (matching iOS `PrimerClock` / `.nextTime`).
 */
internal data class PrimerClock(
    val timeZone: TimeZone = TimeZone.getDefault(),
) {
    /**
     * Returns the first Unix epoch millisecond strictly greater than [afterMillis]
     * at which the clock in [timeZone] shows [hour]:[minute], or `null` if inputs
     * are out of range.
     */
    fun next(afterMillis: Long, hour: Int, minute: Int): Long? {
        if (hour !in 0..23 || minute !in 0..59) return null

        val base = GregorianCalendar(timeZone).apply {
            timeInMillis = afterMillis
        }
        val baseYear = base.get(Calendar.YEAR)
        val baseMonth = base.get(Calendar.MONTH)
        val baseDay = base.get(Calendar.DAY_OF_MONTH)

        // Check today first, then up to 4 days ahead (handles any calendar/DST edge).
        for (dayOffset in 0..4) {
            val day = GregorianCalendar(timeZone).apply {
                clear()
                set(baseYear, baseMonth, baseDay, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_MONTH, dayOffset)
            }
            val year = day.get(Calendar.YEAR)
            val month = day.get(Calendar.MONTH)
            val dayOfMonth = day.get(Calendar.DAY_OF_MONTH)

            val candidate = resolveWallTimeOnDate(year, month, dayOfMonth, hour, minute, afterMillis)
            if (candidate != null && candidate > afterMillis) {
                return candidate
            }
        }
        return null
    }

    private fun resolveWallTimeOnDate(
        year: Int,
        month: Int,
        dayOfMonth: Int,
        hour: Int,
        minute: Int,
        afterMillis: Long,
    ): Long? {
        val cal = GregorianCalendar(timeZone).apply {
            clear()
            set(year, month, dayOfMonth, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val resolvedMillis = cal.timeInMillis
        val resolvedHour = cal.get(Calendar.HOUR_OF_DAY)
        val resolvedMinute = cal.get(Calendar.MINUTE)
        val resolvedYear = cal.get(Calendar.YEAR)
        val resolvedMonth = cal.get(Calendar.MONTH)
        val resolvedDay = cal.get(Calendar.DAY_OF_MONTH)

        if (resolvedYear == year &&
            resolvedMonth == month &&
            resolvedDay == dayOfMonth &&
            resolvedHour == hour &&
            resolvedMinute == minute
        ) {
            // Valid wall-clock time. Check for a DST fall-back repeated hour:
            // if an earlier instant also displays the exact same local date &
            // HH:MM and is strictly after afterMillis, pick the earlier one;
            // if resolvedMillis <= afterMillis, check whether a later repeated
            // hour (resolvedMillis + dstSavings) displays the exact same time!
            val dstShift = timeZone.dstSavings.toLong().takeIf { it > 0L } ?: 3_600_000L
            val earlier = resolvedMillis - dstShift
            if (earlier > afterMillis && matchesWallTime(earlier, year, month, dayOfMonth, hour, minute)) {
                return earlier
            }
            if (resolvedMillis > afterMillis) {
                return resolvedMillis
            }
            val later = resolvedMillis + dstShift
            if (later > afterMillis && matchesWallTime(later, year, month, dayOfMonth, hour, minute)) {
                return later
            }
            return null
        }

        // Spring-forward DST gap: requested HH:MM does not exist on this date.
        // Binary-search for the exact transition instant — the first millisecond
        // whose local wall time on (or after) this date is >= requested HH:MM.
        val probe = GregorianCalendar(timeZone)
        var lo = resolvedMillis - 3L * 3_600_000L
        var hi = resolvedMillis
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2L
            probe.timeInMillis = mid
            val cmp = compareWallDateTime(probe, year, month, dayOfMonth, hour, minute)
            if (cmp < 0) {
                lo = mid + 1L
            } else {
                hi = mid
            }
        }
        return if (lo > afterMillis) lo else null
    }

    private fun matchesWallTime(
        millis: Long,
        year: Int,
        month: Int,
        dayOfMonth: Int,
        hour: Int,
        minute: Int,
    ): Boolean {
        val probe = GregorianCalendar(timeZone).apply { timeInMillis = millis }
        return probe.get(Calendar.YEAR) == year &&
            probe.get(Calendar.MONTH) == month &&
            probe.get(Calendar.DAY_OF_MONTH) == dayOfMonth &&
            probe.get(Calendar.HOUR_OF_DAY) == hour &&
            probe.get(Calendar.MINUTE) == minute &&
            probe.get(Calendar.SECOND) == 0 &&
            probe.get(Calendar.MILLISECOND) == 0
    }

    private fun compareWallDateTime(
        cal: GregorianCalendar,
        year: Int,
        month: Int,
        dayOfMonth: Int,
        hour: Int,
        minute: Int,
    ): Int {
        cal.get(Calendar.YEAR).compareTo(year).let { if (it != 0) return it }
        cal.get(Calendar.MONTH).compareTo(month).let { if (it != 0) return it }
        cal.get(Calendar.DAY_OF_MONTH).compareTo(dayOfMonth).let { if (it != 0) return it }
        cal.get(Calendar.HOUR_OF_DAY).compareTo(hour).let { if (it != 0) return it }
        cal.get(Calendar.MINUTE).compareTo(minute).let { if (it != 0) return it }
        cal.get(Calendar.SECOND).compareTo(0).let { if (it != 0) return it }
        return cal.get(Calendar.MILLISECOND).compareTo(0)
    }
}
