package io.github.sammeeeeeeee.p1ll.domain

import io.github.sammeeeeeeee.p1ll.data.Dose
import io.github.sammeeeeeeee.p1ll.data.DoseStatus
import io.github.sammeeeeeeee.p1ll.data.PastRegimen
import io.github.sammeeeeeeee.p1ll.data.Pill
import io.github.sammeeeeeeee.p1ll.data.ScheduleType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Slots this long before a pill was created still count on its first day: you may be about to take it. */
const val CREATION_GRACE_MIN = 90

enum class SlotStatus { PENDING, TAKEN, SKIPPED }

data class Slot(
    val pillId: Long,
    val day: Long,
    val minute: Int,
    val status: SlotStatus,
    val doseId: Long? = null,
    val at: Long? = null,
)

/** pillId → epoch day → doses logged that day. */
typealias DoseIndex = Map<Long, Map<Long, List<Dose>>>

fun indexDoses(doses: List<Dose>): DoseIndex =
    doses.groupBy { it.pillId }.mapValues { (_, list) -> list.groupBy { it.day } }

fun DoseIndex.on(pillId: Long, day: Long): List<Dose> = this[pillId]?.get(day).orEmpty()

/** Monday = 0 … Sunday = 6. */
fun weekdayIndex(day: Long): Int = LocalDate.ofEpochDay(day).dayOfWeek.value - 1

/**
 * The pill as it stood on [day]: an edit applies from the day it was made, so earlier days keep
 * the regimen they had. For showing a day; plan with the pill itself.
 */
fun Pill.asOf(day: Long): Pill = history.firstOrNull { day < it.until }?.let { withRegimen(it.regimen) } ?: this

/**
 * [edited] saved over this pill at [now]. A changed regimen takes over from today and the old one
 * is kept for the days before; one that hasn't run a full day yet is simply replaced.
 */
fun Pill.revise(edited: Pill, now: ZonedDateTime): Pill {
    val kept = edited.copy(history = history)
    val today = now.toLocalDate().toEpochDay()
    val since = maxOf(history.lastOrNull()?.until ?: startDay, edited.startDay)
    if (edited.regimen == regimen || since >= today) return kept
    return kept.copy(history = history + PastRegimen(regimen, today, now.toInstant().toEpochMilli()))
}

private fun Pill.inCourse(day: Long) = day >= startDay && (endDay == null || day <= endDay)

/** Whether this pill's own schedule falls on [day], ignoring its history and course. */
private fun Pill.fallsOn(day: Long): Boolean = when (schedule) {
    ScheduleType.DAILY, ScheduleType.AS_NEEDED -> true
    ScheduleType.WEEKDAYS -> weekdays and (1 shl weekdayIndex(day)) != 0
    ScheduleType.INTERVAL -> (day - startDay) % intervalDays.coerceAtLeast(1) == 0L
}

fun Pill.isActiveOn(day: Long): Boolean = inCourse(day) && asOf(day).fallsOn(day)

private fun Pill.ownSlots(day: Long): List<Int> = if (asNeeded || !fallsOn(day)) emptyList() else times

/**
 * Scheduled minutes for [day], from the regimen in force that day. On the day a pill is added, or
 * its regimen changed, slots that had long passed by then keep to what came before: nothing for a
 * new pill, the old regimen for an edit. A backdated pill counts every slot.
 */
fun Pill.slotsOn(day: Long, zone: ZoneId): List<Int> {
    if (!inCourse(day)) return emptyList()
    val k = history.indexOfFirst { day < it.until }.takeIf { it >= 0 } ?: history.size
    val own = (if (k < history.size) withRegimen(history[k].regimen) else this).ownSlots(day)
    val (from, setAt) = if (k == 0) startDay to createdAt else history[k - 1].until to history[k - 1].at
    val set = Instant.ofEpochMilli(setAt).atZone(zone)
    if (from != day || set.toLocalDate().toEpochDay() != day) return own
    val cutoff = set.hour * 60 + set.minute - CREATION_GRACE_MIN
    if (k == 0) return own.filter { it >= cutoff }
    val before = withRegimen(history[k - 1].regimen).ownSlots(day)
    // As many doses as before: they moved, so each keeps its old time if that had passed, and isn't owed twice.
    if (before.size == own.size) return before.zip(own) { old, new -> if (old < cutoff) old else new }.distinct().sorted()
    return (before.filter { it < cutoff } + own.filter { it >= cutoff }).sorted()
}

/**
 * Pairs logged doses with scheduled slots: exact minute first, then in order. Doses keep their
 * original minute when reminder times are edited, so this keeps old history readable.
 */
fun matchSlots(pillId: Long, day: Long, minutes: List<Int>, doses: List<Dose>): List<Slot> {
    val remaining = doses.sortedBy { it.minute }.toMutableList()
    val matched = arrayOfNulls<Dose>(minutes.size)
    minutes.forEachIndexed { i, m ->
        remaining.firstOrNull { it.minute == m }?.let { matched[i] = it; remaining.remove(it) }
    }
    for (i in minutes.indices) {
        if (matched[i] == null && remaining.isNotEmpty()) matched[i] = remaining.removeAt(0)
    }
    return minutes.mapIndexed { i, m ->
        val d = matched[i]
        if (d == null) Slot(pillId, day, m, SlotStatus.PENDING)
        else Slot(pillId, day, m, d.status.toSlot(), d.id, d.at)
    }
}

fun DoseStatus.toSlot() = when (this) {
    DoseStatus.TAKEN -> SlotStatus.TAKEN
    DoseStatus.SKIPPED -> SlotStatus.SKIPPED
}

fun Pill.plan(day: Long, zone: ZoneId, index: DoseIndex): List<Slot> =
    matchSlots(id, day, slotsOn(day, zone), index.on(id, day))

/**
 * Once its day is over, a dose nobody took or skipped shows as skipped. Nothing is stored, so a
 * reminder still open after midnight keeps working and the dose can still be marked taken.
 */
fun List<Slot>.settled(today: Long): List<Slot> =
    map { if (it.status == SlotStatus.PENDING && it.day < today) it.copy(status = SlotStatus.SKIPPED) else it }

fun slotTime(day: Long, minute: Int, zone: ZoneId): ZonedDateTime =
    LocalDate.ofEpochDay(day).atTime(minute / 60, minute % 60).atZone(zone)

/** The next time [minute] is due for this pill after [now] that hasn't been handled already. */
fun Pill.nextOccurrence(
    minute: Int,
    now: ZonedDateTime,
    handled: (day: Long, minute: Int) -> Boolean,
): ZonedDateTime? {
    val zone = now.zone
    val today = now.toLocalDate().toEpochDay()
    for (day in today..today + 400) {
        if (endDay != null && day > endDay) return null
        if (minute !in slotsOn(day, zone)) continue
        val t = slotTime(day, minute, zone)
        if (!t.isAfter(now) || handled(day, minute)) continue
        return t
    }
    return null
}

/** Every dose from [Pill.startDay] up to [now] as taken at its scheduled time, skipping [logged] (day to minute). */
fun Pill.pastDoses(now: ZonedDateTime, logged: Set<Pair<Long, Int>>): List<Dose> {
    val zone = now.zone
    return (startDay..now.toLocalDate().toEpochDay()).flatMap { day ->
        slotsOn(day, zone)
            .filter { (day to it) !in logged && slotTime(day, it, zone).isBefore(now) }
            .map { Dose(pillId = id, day = day, minute = it, status = DoseStatus.TAKEN, at = slotTime(day, it, zone).toInstant().toEpochMilli()) }
    }
}

/** The next unhandled dose of this pill after [now], across all its slots. */
fun Pill.nextDose(now: ZonedDateTime, index: DoseIndex): ZonedDateTime? {
    if (asNeeded) return null
    val handled = handledLookup(this, now.zone, index)
    return times.mapNotNull { nextOccurrence(it, now, handled) }.minOrNull()
}

fun handledLookup(pill: Pill, zone: ZoneId, index: DoseIndex): (Long, Int) -> Boolean = { day, minute ->
    pill.plan(day, zone, index).any { it.minute == minute && it.status != SlotStatus.PENDING }
}

// ── Chart ────────────────────────────────────────────────────────────────────────────────────

/** One square of the history chart: the day's required doses in time order. */
data class DayCell(val day: Long, val slots: List<SlotStatus>) {
    val complete get() = slots.isNotEmpty() && slots.all { it == SlotStatus.TAKEN }
}

fun buildCells(
    pills: List<Pill>,
    index: DoseIndex,
    from: Long,
    to: Long,
    today: Long,
    zone: ZoneId,
    includeOptional: Boolean = false,
): List<DayCell> {
    return (from..to).map { day ->
        val slots = pills
            .filter { p -> p.asOf(day).let { !it.asNeeded && (includeOptional || !it.optional) } }
            .flatMap { it.plan(day, zone, index).settled(today) }
            .sortedBy { it.minute }
            .map { it.status }
        DayCell(day, slots)
    }
}

/**
 * [streak] counts days in a row with every dose taken; a skip breaks it like a miss, and today
 * counts once it's complete. [week] and [month] are the share of doses taken over the 7 and 30
 * days before today (skipped and missed alike count against it), or null when none were due.
 */
data class Stats(val streak: Int, val week: Int?, val month: Int?, val taken: Int)

fun stats(cells: List<DayCell>, today: Long, taken: Int): Stats {
    val byDay = cells.associateBy { it.day }
    var streak = 0
    if (byDay[today]?.complete == true) streak++
    var day = today - 1
    while (true) {
        val cell = byDay[day] ?: break
        if (cell.slots.isEmpty()) { day--; continue }
        if (!cell.complete) break
        streak++
        day--
    }
    fun share(days: Int): Int? {
        val window = cells.filter { it.day in (today - days) until today }.flatMap { it.slots }
        return if (window.isEmpty()) null else (window.count { it == SlotStatus.TAKEN } * 100f / window.size).toInt()
    }
    return Stats(streak, share(7), share(30), taken)
}

/**
 * An earlier day as it stands now: every pill that was due, with anything not taken settled as
 * skipped, and still open to be marked taken. As-needed pills carry what was logged that day.
 */
fun buildPastDay(pills: List<Pill>, index: DoseIndex, day: Long, zone: ZoneId): List<PillToday> =
    pills.filter { it.isActiveOn(day) }.mapNotNull { current ->
        val pill = current.asOf(day)
        val taken = index.on(pill.id, day).filter { it.status == DoseStatus.TAKEN }
        val last = taken.maxOfOrNull { it.at }
        if (pill.asNeeded) return@mapNotNull PillToday(pill, emptyList(), Phase.AS_NEEDED, null, null, taken.size, last)
        val slots = current.plan(day, zone, index).settled(day + 1)
        if (slots.isEmpty()) return@mapNotNull null
        val target = slots.firstOrNull { it.status != SlotStatus.TAKEN }
        PillToday(pill, slots, if (target == null) Phase.DONE else Phase.DUE, target, null, taken.size, last)
    }.sortedWith(compareBy<PillToday> { it.phase.ordinal }.thenBy { it.pill.name.lowercase() })

// ── Today ────────────────────────────────────────────────────────────────────────────────────

enum class Phase { DUE, LATER, AS_NEEDED, DONE, NOT_TODAY, FINISHED }

data class PillToday(
    val pill: Pill,
    val slots: List<Slot>,
    val phase: Phase,
    /** The slot the main button acts on: the earliest one still pending. */
    val target: Slot?,
    val next: ZonedDateTime?,
    val takenToday: Int,
    val lastTakenAt: Long?,
)

fun buildToday(pills: List<Pill>, index: DoseIndex, now: ZonedDateTime): List<PillToday> {
    val zone = now.zone
    val today = now.toLocalDate().toEpochDay()
    val nowMinute = now.hour * 60 + now.minute
    return pills.map { pill ->
        val slots = pill.plan(today, zone, index)
        val todayDoses = index.on(pill.id, today)
        val takenToday = todayDoses.count { it.status == DoseStatus.TAKEN }
        val lastTaken = index[pill.id]?.values?.flatten()
            ?.filter { it.status == DoseStatus.TAKEN }?.maxOfOrNull { it.at }
        val target = slots.firstOrNull { it.status == SlotStatus.PENDING }
        val phase = when {
            pill.endDay != null && pill.endDay < today -> Phase.FINISHED
            pill.asNeeded -> if (pill.isActiveOn(today)) Phase.AS_NEEDED else Phase.NOT_TODAY
            slots.isEmpty() -> Phase.NOT_TODAY
            target == null -> Phase.DONE
            target.minute <= nowMinute -> Phase.DUE
            else -> Phase.LATER
        }
        val next = if (phase == Phase.FINISHED) null else pill.nextDose(now, index)
        PillToday(pill, slots, phase, target, next, takenToday, lastTaken)
    }.sortedWith(
        compareBy<PillToday> { it.phase.ordinal }
            .thenBy { it.target?.minute ?: Int.MAX_VALUE }
            .thenBy { it.next?.toEpochSecond() ?: Long.MAX_VALUE }
            .thenBy { it.pill.name.lowercase() },
    )
}
