package io.github.sammeeeeeeee.p1ll.data

import android.content.Context
import io.github.sammeeeeeeee.p1ll.domain.DayCell
import io.github.sammeeeeeeee.p1ll.domain.Slot
import io.github.sammeeeeeeee.p1ll.domain.SlotStatus
import io.github.sammeeeeeeee.p1ll.domain.buildCells
import io.github.sammeeeeeeee.p1ll.domain.indexDoses
import io.github.sammeeeeeeee.p1ll.domain.matchSlots
import io.github.sammeeeeeeee.p1ll.domain.pastDoses
import io.github.sammeeeeeeee.p1ll.domain.revise
import io.github.sammeeeeeeee.p1ll.domain.slotTime
import io.github.sammeeeeeeee.p1ll.domain.slotsOn
import io.github.sammeeeeeeee.p1ll.reminders.Notifications
import io.github.sammeeeeeeee.p1ll.reminders.Reminders
import kotlinx.coroutines.flow.Flow
import java.time.ZoneId
import java.time.ZonedDateTime

/** What Take on a reminder did to [TakeOutcome.doseId]'s day; [newly] is false if it was taken already. */
data class TakeOutcome(
    val pill: Pill,
    val doseId: Long,
    val at: Long,
    val newly: Boolean,
    val before: DayCell,
    val after: DayCell,
    val takenOnDay: Int,
) {
    val completes: Boolean get() = !before.complete && after.complete
}

/** Every write goes through here so reminders and supply stay in step with the data. */
class Store(private val context: Context, val db: P1llDb, val settings: SettingsStore) {
    val pills: Flow<List<Pill>> = db.pills().observeAll()
    val doses: Flow<List<Dose>> = db.doses().observeAll()

    /**
     * An edit to what's due applies from today; earlier days keep what they had (see [revise]).
     * [backfill] marks every dose between a backdated start and now as taken.
     */
    suspend fun save(edited: Pill, backfill: Boolean = false): Long {
        val pill = if (edited.id == 0L) edited else db.pills().get(edited.id)?.revise(edited, ZonedDateTime.now()) ?: edited
        val id = if (pill.id == 0L) db.pills().insert(pill) else pill.id.also { db.pills().update(pill) }
        if (backfill) fillHistory(pill.copy(id = id))
        Reminders.sync(context)
        return id
    }

    private suspend fun fillHistory(pill: Pill) {
        val now = ZonedDateTime.now()
        val logged = db.doses().between(pill.startDay, now.toLocalDate().toEpochDay())
            .filter { it.pillId == pill.id }.map { it.day to it.minute }.toSet()
        val doses = pill.pastDoses(now, logged)
        if (doses.isNotEmpty()) db.doses().insertAll(doses)
    }

    suspend fun delete(pill: Pill) {
        pill.times.forEach { Notifications.cancel(context, pill.id, it) }
        db.pills().delete(pill)
        Reminders.sync(context)
    }

    /** Ends the course today if something was logged today, otherwise yesterday. */
    suspend fun finish(pill: Pill) {
        val today = ZonedDateTime.now().toLocalDate().toEpochDay()
        val loggedToday = db.doses().forPillDay(pill.id, today).isNotEmpty()
        save(pill.copy(endDay = if (loggedToday) today else today - 1))
    }

    suspend fun refill(pill: Pill, amount: Int) {
        db.pills().setStock(pill.id, (pill.stock ?: 0.0) + amount)
    }

    suspend fun take(slot: Slot): Long = setStatus(slot, DoseStatus.TAKEN)

    suspend fun skip(slot: Slot): Long = setStatus(slot, DoseStatus.SKIPPED)

    /** Used by notification actions, which only know the pill, day and slot minute. */
    suspend fun takeAt(pillId: Long, day: Long, minute: Int): Long? {
        val slot = resolve(pillId, day, minute) ?: return null
        if (slot.status == SlotStatus.TAKEN) return slot.doseId
        return take(slot)
    }

    /**
     * Take on a reminder. Recorded before its sheet shows anything, so closing the sheet at once still
     * counts. Returns what the sheet plays out, or null if the pill is gone.
     */
    suspend fun takeFromReminder(pillId: Long, day: Long, minute: Int): TakeOutcome? {
        val zone = ZoneId.systemDefault()
        val pill = db.pills().get(pillId) ?: return null
        val slot = resolve(pillId, day, minute) ?: return null
        val pills = db.pills().all()
        val before = dayCell(pills, day, zone)
        val doseId = if (slot.status == SlotStatus.TAKEN) {
            // Taken meanwhile, in the app: nothing to store, but the reminder still has to go.
            Notifications.cancel(context, pillId, minute)
            slot.doseId ?: return null
        } else {
            take(slot)
        }
        val dose = db.doses().get(doseId) ?: return null
        val doses = db.doses().between(day, day)
        return TakeOutcome(
            pill = pill,
            doseId = doseId,
            at = dose.at,
            newly = slot.status != SlotStatus.TAKEN,
            before = before,
            after = buildCells(pills, indexDoses(doses), day, day, today(zone), zone).first(),
            takenOnDay = doses.count { it.status == DoseStatus.TAKEN },
        )
    }

    /** Undo on Take's sheet: the dose is cleared and its reminder comes back, without alerting again. */
    suspend fun untake(doseId: Long) {
        val dose = db.doses().get(doseId) ?: return
        clear(doseId)
        val pill = db.pills().get(dose.pillId) ?: return
        Notifications.dose(context, pill, dose.day, dose.minute, silent = true)
    }

    private suspend fun dayCell(pills: List<Pill>, day: Long, zone: ZoneId): DayCell =
        buildCells(pills, indexDoses(db.doses().between(day, day)), day, day, today(zone), zone).first()

    private fun today(zone: ZoneId) = ZonedDateTime.now(zone).toLocalDate().toEpochDay()

    suspend fun clear(doseId: Long) {
        val dose = db.doses().get(doseId) ?: return
        db.doses().delete(doseId)
        val today = ZonedDateTime.now().toLocalDate().toEpochDay()
        if (dose.status == DoseStatus.TAKEN && dose.day == today) adjustStock(dose.pillId, +1)
        Reminders.sync(context)
    }

    /** A dose logged after the fact, at the time it was actually taken. */
    suspend fun logAt(pillId: Long, day: Long, minute: Int): Long {
        val zone = ZoneId.systemDefault()
        val id = db.doses().insert(
            Dose(pillId = pillId, day = day, minute = minute, status = DoseStatus.TAKEN, at = slotTime(day, minute, zone).toInstant().toEpochMilli()),
        )
        if (day == ZonedDateTime.now(zone).toLocalDate().toEpochDay()) adjustStock(pillId, -1)
        return id
    }

    suspend fun logAsNeeded(pillId: Long): Long {
        val now = ZonedDateTime.now()
        val id = db.doses().insert(
            Dose(
                pillId = pillId,
                day = now.toLocalDate().toEpochDay(),
                minute = now.hour * 60 + now.minute,
                status = DoseStatus.TAKEN,
                at = now.toInstant().toEpochMilli(),
            ),
        )
        adjustStock(pillId, -1)
        return id
    }

    /** Turns the reminder silent, or just clears it if the dose has been dealt with meanwhile. */
    suspend fun snooze(pillId: Long, day: Long, minute: Int) {
        if (resolve(pillId, day, minute)?.status != SlotStatus.PENDING) {
            Notifications.cancel(context, pillId, minute)
            return
        }
        Reminders.snooze(context, pillId, day, minute)
    }

    /** Clears the reminder until [at] (epoch millis), when it alerts again; or for good if the dose has been dealt with. */
    suspend fun remindAt(pillId: Long, day: Long, minute: Int, at: Long) {
        if (resolve(pillId, day, minute)?.status != SlotStatus.PENDING) {
            Notifications.cancel(context, pillId, minute)
            return
        }
        Reminders.remindAt(context, pillId, day, minute, at)
    }

    suspend fun updateSettings(transform: (Prefs) -> Prefs) {
        settings.update(transform)
        Reminders.sync(context)
    }

    private suspend fun resolve(pillId: Long, day: Long, minute: Int): Slot? {
        val pill = db.pills().get(pillId) ?: return null
        val minutes = pill.slotsOn(day, ZoneId.systemDefault()).ifEmpty { listOf(minute) }
        return matchSlots(pillId, day, minutes, db.doses().forPillDay(pillId, day))
            .firstOrNull { it.minute == minute }
            ?: Slot(pillId, day, minute, SlotStatus.PENDING)
    }

    private suspend fun setStatus(slot: Slot, status: DoseStatus): Long {
        val zone = ZoneId.systemDefault()
        val today = ZonedDateTime.now(zone).toLocalDate().toEpochDay()
        // Filling in an earlier day records the dose at its scheduled time and leaves today's supply alone.
        val past = slot.day < today
        val at = if (past) slotTime(slot.day, slot.minute, zone).toInstant().toEpochMilli() else System.currentTimeMillis()
        val existing = slot.doseId?.let { db.doses().get(it) }
        val id = if (existing != null) {
            db.doses().update(existing.copy(status = status, at = at))
            existing.id
        } else {
            db.doses().insert(Dose(pillId = slot.pillId, day = slot.day, minute = slot.minute, status = status, at = at))
        }
        val wasTaken = existing?.status == DoseStatus.TAKEN
        val isTaken = status == DoseStatus.TAKEN
        if (wasTaken != isTaken && !past) adjustStock(slot.pillId, if (isTaken) -1 else +1)
        Notifications.cancel(context, slot.pillId, slot.minute)
        Reminders.sync(context)
        return id
    }

    private suspend fun adjustStock(pillId: Long, direction: Int) {
        val pill = db.pills().get(pillId) ?: return
        val stock = pill.stock ?: return
        // Rounded to hundredths so doses like 1.2 ml don't leave 97.59999 behind.
        val next = (Math.round((stock + direction * pill.amount) * 100) / 100.0).coerceAtLeast(0.0)
        db.pills().setStock(pillId, next)
        val threshold = pill.refillAt ?: return
        if (direction < 0 && stock > threshold && next <= threshold) {
            Notifications.lowStock(context, pill.copy(stock = next))
        }
    }
}
