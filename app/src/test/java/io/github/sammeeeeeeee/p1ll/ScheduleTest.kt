package io.github.sammeeeeeeee.p1ll

import io.github.sammeeeeeeee.p1ll.data.Dose
import io.github.sammeeeeeeee.p1ll.data.DoseStatus
import io.github.sammeeeeeeee.p1ll.data.Pill
import io.github.sammeeeeeeee.p1ll.data.ScheduleType
import io.github.sammeeeeeeee.p1ll.domain.DayCell
import io.github.sammeeeeeeee.p1ll.domain.Phase
import io.github.sammeeeeeeee.p1ll.domain.asOf
import io.github.sammeeeeeeee.p1ll.domain.SlotStatus
import io.github.sammeeeeeeee.p1ll.domain.buildCells
import io.github.sammeeeeeeee.p1ll.domain.buildPastDay
import io.github.sammeeeeeeee.p1ll.domain.buildToday
import io.github.sammeeeeeeee.p1ll.domain.indexDoses
import io.github.sammeeeeeeee.p1ll.domain.isActiveOn
import io.github.sammeeeeeeee.p1ll.domain.matchSlots
import io.github.sammeeeeeeee.p1ll.domain.nextDose
import io.github.sammeeeeeeee.p1ll.domain.pastDoses
import io.github.sammeeeeeeee.p1ll.domain.revise
import io.github.sammeeeeeeee.p1ll.domain.slotsOn
import io.github.sammeeeeeeee.p1ll.domain.stats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleTest {
    private val zone = ZoneId.of("Europe/London")
    private val monday = LocalDate.of(2026, 10, 19).toEpochDay()
    private val longAgo = ZonedDateTime.of(2026, 1, 1, 9, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun pill(
        id: Long = 1,
        times: List<Int> = listOf(8 * 60, 20 * 60),
        schedule: ScheduleType = ScheduleType.DAILY,
        weekdays: Int = Pill.ALL_WEEK,
        interval: Int = 2,
        start: Long = monday - 30,
        end: Long? = null,
        optional: Boolean = false,
        createdAt: Long = longAgo,
    ) = Pill(
        id = id, name = "P$id", times = times, schedule = schedule, weekdays = weekdays,
        intervalDays = interval, startDay = start, endDay = end, optional = optional, createdAt = createdAt,
    )

    private fun dose(day: Long, minute: Int, status: DoseStatus = DoseStatus.TAKEN, pillId: Long = 1, id: Long = minute.toLong()) =
        Dose(id = id, pillId = pillId, day = day, minute = minute, status = status, at = 0)

    private fun at(day: Long, h: Int, m: Int = 0) = LocalDate.ofEpochDay(day).atTime(h, m).atZone(zone)

    @Test
    fun weekdaysScheduleOnlyOnChosenDays() {
        val p = pill(schedule = ScheduleType.WEEKDAYS, weekdays = 0b0010101) // Mon, Wed, Fri
        assertTrue(p.isActiveOn(monday))
        assertFalse(p.isActiveOn(monday + 1))
        assertTrue(p.isActiveOn(monday + 2))
        assertTrue(p.isActiveOn(monday + 4))
        assertFalse(p.isActiveOn(monday + 6))
    }

    @Test
    fun intervalCountsFromStartDay() {
        val p = pill(schedule = ScheduleType.INTERVAL, interval = 3, start = monday)
        assertTrue(p.isActiveOn(monday))
        assertFalse(p.isActiveOn(monday + 1))
        assertTrue(p.isActiveOn(monday + 3))
        assertFalse(p.isActiveOn(monday - 3))
    }

    @Test
    fun endDayIsInclusive() {
        val p = pill(end = monday)
        assertTrue(p.isActiveOn(monday))
        assertFalse(p.isActiveOn(monday + 1))
    }

    @Test
    fun firstDayDropsSlotsLongPast() {
        val created = at(monday, 23, 0).toInstant().toEpochMilli()
        val p = pill(times = listOf(8 * 60, 14 * 60, 22 * 60), start = monday, createdAt = created)
        assertEquals(listOf(22 * 60), p.slotsOn(monday, zone))
        assertEquals(3, p.slotsOn(monday + 1, zone).size)
    }

    @Test
    fun matchingKeepsHistoryWhenTimesMove() {
        // Logged at 08:00 and 20:00; times later edited to 09:00 and 21:00.
        val slots = matchSlots(1, monday, listOf(9 * 60, 21 * 60), listOf(dose(monday, 8 * 60), dose(monday, 20 * 60)))
        assertTrue(slots.all { it.status == SlotStatus.TAKEN })
    }

    @Test
    fun exactMinuteWinsOverOrder() {
        val slots = matchSlots(1, monday, listOf(8 * 60, 20 * 60), listOf(dose(monday, 20 * 60)))
        assertEquals(SlotStatus.PENDING, slots[0].status)
        assertEquals(SlotStatus.TAKEN, slots[1].status)
    }

    @Test
    fun cellsExcludeOptionalAndAsNeeded() {
        val pills = listOf(
            pill(1),
            pill(2, optional = true),
            pill(3, schedule = ScheduleType.AS_NEEDED, times = emptyList()),
        )
        val cells = buildCells(pills, indexDoses(listOf(dose(monday, 8 * 60))), monday, monday, monday, zone)
        assertEquals(listOf(SlotStatus.TAKEN, SlotStatus.PENDING), cells.single().slots)
    }

    @Test
    fun streakSkipsEmptyDaysAndCountsTodayOnlyWhenComplete() {
        val t = SlotStatus.TAKEN
        val p = SlotStatus.PENDING
        val cells = listOf(
            DayCell(monday - 4, listOf(p)),
            DayCell(monday - 3, listOf(t, t)),
            DayCell(monday - 2, emptyList()),
            DayCell(monday - 1, listOf(t)),
            DayCell(monday, listOf(t, p)),
        )
        assertEquals(2, stats(cells, monday, 0).streak)
        val done = cells.dropLast(1) + DayCell(monday, listOf(t, t))
        assertEquals(3, stats(done, monday, 0).streak)
        // A skip breaks it like a miss.
        val skipped = cells.dropLast(1) + DayCell(monday, listOf(t, SlotStatus.SKIPPED))
        assertEquals(2, stats(skipped, monday, 0).streak)
        assertEquals(0, stats(cells.take(3) + DayCell(monday - 1, listOf(SlotStatus.SKIPPED)), monday, 0).streak)
    }

    @Test
    fun openDosesSettleAsSkippedOnceTheirDayIsOver() {
        val p = pill(times = listOf(8 * 60, 20 * 60))
        val index = indexDoses(listOf(dose(monday - 1, 8 * 60), dose(monday, 8 * 60)))
        val cells = buildCells(listOf(p), index, monday - 1, monday, monday, zone)
        assertEquals(listOf(SlotStatus.TAKEN, SlotStatus.SKIPPED), cells[0].slots)
        // Today's evening dose is still to come.
        assertEquals(listOf(SlotStatus.TAKEN, SlotStatus.PENDING), cells[1].slots)
    }

    @Test
    fun weekAndMonthCountSkipsAsNotTaken() {
        val t = SlotStatus.TAKEN
        val cells = (monday - 30 until monday).map { d ->
            DayCell(d, if (d >= monday - 7) listOf(t, SlotStatus.SKIPPED) else listOf(t, t))
        } + DayCell(monday, listOf(SlotStatus.PENDING))
        val s = stats(cells, monday, 0)
        assertEquals(50, s.week)
        assertEquals(88, s.month) // 53 of 60
    }

    @Test
    fun nextDoseSkipsHandledSlots() {
        val p = pill()
        val now = at(monday, 7, 30)
        val taken = indexDoses(listOf(dose(monday, 8 * 60)))
        assertEquals(at(monday, 20), p.nextDose(now, taken))
        assertEquals(at(monday, 8), p.nextDose(now, emptyMap()))
    }

    @Test
    fun nextDoseStopsAtEnd() {
        val p = pill(end = monday)
        assertNull(p.nextDose(at(monday, 21), emptyMap()))
    }

    @Test
    fun todayPhases() {
        val now = at(monday, 12, 0)
        val pills = listOf(
            pill(1, times = listOf(8 * 60)),
            pill(2, times = listOf(18 * 60)),
            pill(3, times = listOf(9 * 60)),
            pill(4, schedule = ScheduleType.AS_NEEDED, times = emptyList()),
            pill(5, end = monday - 1),
            pill(6, schedule = ScheduleType.WEEKDAYS, weekdays = 0b0000010),
        )
        val index = indexDoses(listOf(dose(monday, 9 * 60, pillId = 3)))
        val phases = buildToday(pills, index, now).associate { it.pill.id to it.phase }
        assertEquals(Phase.DUE, phases[1])
        assertEquals(Phase.LATER, phases[2])
        assertEquals(Phase.DONE, phases[3])
        assertEquals(Phase.AS_NEEDED, phases[4])
        assertEquals(Phase.FINISHED, phases[5])
        assertEquals(Phase.NOT_TODAY, phases[6])
    }

    @Test
    fun backdatedPillCountsEverySlotOnTheDayItWasAdded() {
        val created = at(monday, 23, 0).toInstant().toEpochMilli()
        val p = pill(times = listOf(8 * 60, 20 * 60), start = monday - 3, createdAt = created)
        assertEquals(listOf(8 * 60, 20 * 60), p.slotsOn(monday, zone))
    }

    @Test
    fun pastDosesFillUpToNowAndSkipLogged() {
        val p = pill(times = listOf(8 * 60, 20 * 60), start = monday - 3)
        val doses = p.pastDoses(at(monday, 12, 0), setOf((monday - 1) to 20 * 60))
        // Three full days less one already logged, plus this morning.
        assertEquals(6, doses.size)
        assertTrue(doses.all { it.status == DoseStatus.TAKEN })
        assertEquals(at(monday, 8).toInstant().toEpochMilli(), doses.last().at)
    }

    @Test
    fun pastDayShowsWhatWasDueAndWhatWasMissed() {
        val day = monday - 2
        val daily = pill(id = 1, times = listOf(8 * 60, 20 * 60))
        val later = pill(id = 2, start = day + 1)
        val asNeeded = pill(id = 3, times = emptyList(), schedule = ScheduleType.AS_NEEDED)
        val index = indexDoses(
            listOf(
                dose(day, 8 * 60, pillId = 1, id = 1),
                Dose(id = 2, pillId = 3, day = day, minute = 600, status = DoseStatus.TAKEN, at = 5),
            ),
        )
        val cards = buildPastDay(listOf(daily, later, asNeeded), index, day, zone)
        // The pill that hadn't started yet isn't there; the missed evening dose shows as skipped, still open to mark taken.
        assertEquals(listOf(1L, 3L), cards.map { it.pill.id })
        assertEquals(Phase.DUE, cards[0].phase)
        assertEquals(listOf(SlotStatus.TAKEN, SlotStatus.SKIPPED), cards[0].slots.map { it.status })
        assertEquals(20 * 60, cards[0].target?.minute)
        assertEquals(Phase.AS_NEEDED, cards[1].phase)
        assertEquals(1, cards[1].takenToday)
    }

    // ── Edits apply from the day they're made ────────────────────────────────────────────────

    @Test
    fun addedTimeStartsTodayAndLeavesEarlierDaysAlone() {
        val old = pill(times = listOf(20 * 60))
        val p = old.revise(old.copy(times = listOf(8 * 60, 20 * 60)), at(monday, 12))
        assertEquals(listOf(20 * 60), p.slotsOn(monday - 1, zone))
        // 08:00 had long gone by noon, so today doesn't owe it.
        assertEquals(listOf(20 * 60), p.slotsOn(monday, zone))
        assertEquals(listOf(8 * 60, 20 * 60), p.slotsOn(monday + 1, zone))
        val index = indexDoses(listOf(dose(monday - 1, 20 * 60)))
        assertTrue(buildCells(listOf(p), index, monday - 1, monday - 1, monday, zone).single().complete)
    }

    @Test
    fun movedTimeKeepsEarlierDaysAtTheOldTime() {
        val old = pill(times = listOf(23 * 60))
        val p = old.revise(old.copy(times = listOf(22 * 60)), at(monday, 12))
        assertEquals(listOf(23 * 60), p.slotsOn(monday - 1, zone))
        assertEquals(listOf(22 * 60), p.slotsOn(monday, zone))
    }

    @Test
    fun theEditDayKeepsSlotsThatHadAlreadyPassed() {
        val old = pill(times = listOf(8 * 60, 20 * 60))
        val p = old.revise(old.copy(times = listOf(9 * 60, 21 * 60 + 30)), at(monday, 12))
        assertEquals(listOf(8 * 60, 21 * 60 + 30), p.slotsOn(monday, zone))
        // Both had long gone by 22:00, so the day stays as it was.
        val late = old.revise(old.copy(times = listOf(9 * 60, 21 * 60 + 30)), at(monday, 22))
        assertEquals(listOf(8 * 60, 20 * 60), late.slotsOn(monday, zone))
    }

    @Test
    fun movingADoseAlreadyTakenTodayDoesNotAskForItAgain() {
        val old = pill(times = listOf(7 * 60))
        val p = old.revise(old.copy(times = listOf(21 * 60)), at(monday, 12))
        assertEquals(listOf(7 * 60), p.slotsOn(monday, zone))
        assertEquals(listOf(21 * 60), p.slotsOn(monday + 1, zone))
        // Dropping the morning dose after taking it still leaves the evening one owed.
        val two = pill(times = listOf(8 * 60, 20 * 60))
        val one = two.revise(two.copy(times = listOf(20 * 60)), at(monday, 12))
        assertEquals(listOf(8 * 60, 20 * 60), one.slotsOn(monday, zone))
    }

    @Test
    fun optionalAmountAndStrengthHoldForTheDaysTheyApplied() {
        val old = pill(times = listOf(8 * 60)).copy(amount = 1.0, strength = "200 mg")
        val p = old.revise(old.copy(amount = 2.0, strength = "400 mg", optional = true), at(monday, 9))
        assertEquals(1.0, p.asOf(monday - 1).amount, 0.0)
        assertEquals("200 mg", p.asOf(monday - 1).strength)
        assertEquals(2.0, p.asOf(monday).amount, 0.0)
        // Missed while it was required: still counted.
        assertEquals(listOf(SlotStatus.SKIPPED), buildCells(listOf(p), emptyMap(), monday - 1, monday - 1, monday, zone).single().slots)
        assertTrue(buildCells(listOf(p), emptyMap(), monday, monday, monday, zone).single().slots.isEmpty())
        assertEquals(1.0, buildPastDay(listOf(p), emptyMap(), monday - 1, zone).single().pill.amount, 0.0)
    }

    @Test
    fun scheduleChangeKeepsEarlierDays() {
        val old = pill(times = listOf(8 * 60))
        val p = old.revise(old.copy(schedule = ScheduleType.WEEKDAYS, weekdays = 0b0000001), at(monday + 1, 7)) // Mondays only
        assertTrue(p.isActiveOn(monday))
        assertFalse(p.isActiveOn(monday + 2))
        assertTrue(p.isActiveOn(monday + 7))
    }

    @Test
    fun cosmeticEditsAndUnstartedPillsKeepNoHistory() {
        val old = pill(times = listOf(8 * 60))
        assertTrue(old.revise(old.copy(name = "Renamed", color = 3, notes = "with food"), at(monday, 12)).history.isEmpty())
        val fresh = pill(times = listOf(8 * 60), start = monday)
        assertTrue(fresh.revise(fresh.copy(times = listOf(9 * 60)), at(monday, 12)).history.isEmpty())
        val later = pill(times = listOf(8 * 60), start = monday + 3)
        assertTrue(later.revise(later.copy(times = listOf(9 * 60)), at(monday, 12)).history.isEmpty())
    }

    @Test
    fun editingAgainTheSameDayReplacesTheFirstEdit() {
        val old = pill(times = listOf(20 * 60))
        val once = old.revise(old.copy(times = listOf(21 * 60)), at(monday, 9))
        val twice = once.revise(once.copy(times = listOf(22 * 60)), at(monday, 15))
        assertEquals(1, twice.history.size)
        assertEquals(listOf(20 * 60), twice.slotsOn(monday - 1, zone))
        assertEquals(listOf(22 * 60), twice.slotsOn(monday, zone))
        // The editor sends a pill without history; saving keeps what's stored.
        assertEquals(twice.history, twice.revise(twice.copy(history = emptyList(), name = "x"), at(monday + 1, 9)).history)
    }
}
