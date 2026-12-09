package io.github.sammeeeeeeee.p1ll.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import org.json.JSONArray
import org.json.JSONObject

enum class ScheduleType { DAILY, WEEKDAYS, INTERVAL, AS_NEEDED }

/** What the medicine looks like: pills first, then other forms. Stored by name. */
enum class PillShape { ROUND, CAPSULE, OVAL, TABLET, DROP, SACHET, TUBE, BOTTLE, SPRAY, INHALER, SYRINGE, PATCH }

enum class DoseStatus { TAKEN, SKIPPED }

/** What a dose is measured in. A count takes its noun from the form: pills, drops, puffs, patches. */
enum class DoseUnit { COUNT, ML, G }

@Entity(tableName = "pills")
data class Pill(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** Free text, e.g. "50 mg". */
    val strength: String = "",
    /** Index into [io.github.sammeeeeeeee.p1ll.ui.theme.PillColors]. */
    val color: Int = 0,
    val shape: PillShape = PillShape.ROUND,
    val schedule: ScheduleType = ScheduleType.DAILY,
    /** Bit 0 = Monday … bit 6 = Sunday. Only read for [ScheduleType.WEEKDAYS]. */
    val weekdays: Int = ALL_WEEK,
    /** Only read for [ScheduleType.INTERVAL]; counted from [startDay]. */
    val intervalDays: Int = 2,
    /** Reminder times as minutes after midnight, sorted. Empty for [ScheduleType.AS_NEEDED]. */
    val times: List<Int> = listOf(8 * 60),
    val startDay: Long,
    /** Last day the pill is taken (inclusive), as an epoch day. Null = no end. */
    val endDay: Long? = null,
    /** Optional pills are reminded but never count as missed. */
    val optional: Boolean = false,
    val notes: String = "",
    /** Supply left in [unit]; null when it isn't tracked. */
    val stock: Double? = null,
    /** How much one dose is, in [unit]. */
    val amount: Double = 1.0,
    val unit: DoseUnit = DoseUnit.COUNT,
    val refillAt: Int? = null,
    val createdAt: Long,
    /** The regimens this pill had before its current one, oldest first. */
    val history: List<PastRegimen> = emptyList(),
) {
    val asNeeded get() = schedule == ScheduleType.AS_NEEDED

    val regimen get() = Regimen(schedule, weekdays, intervalDays, times, optional, amount, unit, strength)

    fun withRegimen(r: Regimen) = copy(
        schedule = r.schedule, weekdays = r.weekdays, intervalDays = r.intervalDays, times = r.times,
        optional = r.optional, amount = r.amount, unit = r.unit, strength = r.strength,
    )

    companion object {
        const val ALL_WEEK = 0b1111111
    }
}

/**
 * The parts of a pill that decide what's due and how much. Changing them starts a new regimen from
 * that day, so earlier days keep the one they had.
 */
data class Regimen(
    val schedule: ScheduleType,
    val weekdays: Int,
    val intervalDays: Int,
    val times: List<Int>,
    val optional: Boolean,
    val amount: Double,
    val unit: DoseUnit,
    val strength: String,
)

/** A regimen replaced on day [until] at [at] (epoch millis). It covers the days before [until]. */
data class PastRegimen(val regimen: Regimen, val until: Long, val at: Long) {
    fun toJson(): JSONObject = JSONObject()
        .put("until", until)
        .put("at", at)
        .put("schedule", regimen.schedule.name)
        .put("weekdays", regimen.weekdays)
        .put("intervalDays", regimen.intervalDays)
        .put("times", JSONArray(regimen.times))
        .put("optional", regimen.optional)
        .put("amount", regimen.amount)
        .put("unit", regimen.unit.name)
        .put("strength", regimen.strength)

    companion object {
        fun fromJson(o: JSONObject) = PastRegimen(
            Regimen(
                schedule = ScheduleType.valueOf(o.getString("schedule")),
                weekdays = o.getInt("weekdays"),
                intervalDays = o.getInt("intervalDays"),
                times = o.getJSONArray("times").let { a -> List(a.length()) { a.getInt(it) } },
                optional = o.getBoolean("optional"),
                amount = o.getDouble("amount"),
                unit = DoseUnit.valueOf(o.getString("unit")),
                strength = o.getString("strength"),
            ),
            until = o.getLong("until"),
            at = o.getLong("at"),
        )
    }
}

@Entity(
    tableName = "doses",
    indices = [Index("pillId", "day")],
    foreignKeys = [ForeignKey(Pill::class, ["id"], ["pillId"], onDelete = ForeignKey.CASCADE)],
)
data class Dose(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pillId: Long,
    val day: Long,
    /** The scheduled slot this dose answers (minutes after midnight), or the log time for as-needed pills. */
    val minute: Int,
    val status: DoseStatus,
    /** When it was logged, epoch millis. */
    val at: Long,
)

class Converters {
    @TypeConverter
    fun timesToString(times: List<Int>): String = times.joinToString(",")

    @TypeConverter
    fun stringToTimes(raw: String): List<Int> = raw.split(',').mapNotNull { it.trim().toIntOrNull() }

    @TypeConverter
    fun historyToString(history: List<PastRegimen>): String =
        if (history.isEmpty()) "" else JSONArray(history.map { it.toJson() }).toString()

    @TypeConverter
    fun stringToHistory(raw: String): List<PastRegimen> {
        if (raw.isBlank()) return emptyList()
        val array = JSONArray(raw)
        return List(array.length()) { PastRegimen.fromJson(array.getJSONObject(it)) }
    }
}
