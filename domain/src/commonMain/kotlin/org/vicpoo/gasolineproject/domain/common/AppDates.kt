package org.vicpoo.gasolineproject.domain.common

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Fechas de la API para mostrarlas y compararlas.
 *
 * Desde H-09 la app pide las fechas en UTC (encabezado X-Formato-Fecha: utc): "2026-09-24T16:32:15Z".
 * - Texto CON zona ("Z" u offset, de la API o del teléfono): se pasa a la hora local del teléfono.
 * - Texto SIN zona: se deja tal cual. Así llegaban las fechas de la API antes de H-09 (hora de México) y
 *   así pueden seguir guardadas en el teléfono; también los días que elige el usuario ("2026-09-24").
 * Todas las funciones aceptan los dos formatos.
 */
@OptIn(ExperimentalTime::class)
object AppDates {
    /** "Z", "+01:00" o "-06:00" al final de una fecha ISO. */
    private val OFFSET_SUFFIX = Regex("""(Z|[+-]\d{2}:\d{2})$""")

    private val ISO = Regex("""^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})""")

    private val MONTHS = listOf(
        "Enero", "Febrero", "Marzo", "Abril", "Mayo", "Junio",
        "Julio", "Agosto", "Septiembre", "Octubre", "Noviembre", "Diciembre",
    )

    private data class Parts(val year: Int, val month: Int, val day: Int, val hour: Int, val minute: Int)

    /**
     * La fecha en hora local del teléfono y sin zona: "2026-09-24T16:32:15Z" -> "2026-09-24T10:32:15" (en
     * México). Un texto sin zona se devuelve igual; uno que no se puede leer, también (null si es null).
     */
    fun local(iso: String?, zone: TimeZone = TimeZone.currentSystemDefault()): String? {
        val raw = iso?.trim() ?: return null
        if (!OFFSET_SUFFIX.containsMatchIn(raw)) return raw
        val instant = runCatching { Instant.parse(raw) }.getOrNull() ?: return raw
        val l = instant.toLocalDateTime(zone)
        return "${l.date}T${l.hour.pad()}:${l.minute.pad()}:${l.second.pad()}"
    }

    /**
     * Milisegundos UTC de la fecha, para restar o comparar fechas de distinto formato (null si no se puede
     * leer). Sin zona se toma como hora local del teléfono.
     */
    fun epochMillis(iso: String?, zone: TimeZone = TimeZone.currentSystemDefault()): Long? {
        val raw = iso?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val instant = if (OFFSET_SUFFIX.containsMatchIn(raw)) {
            runCatching { Instant.parse(raw) }.getOrNull()
        } else {
            runCatching { LocalDateTime.parse(raw).toInstant(zone) }.getOrNull()
        }
        return instant?.toEpochMilliseconds()
    }

    private fun parse(iso: String?, zone: TimeZone): Parts? {
        val match = local(iso, zone)?.let { ISO.find(it) } ?: return null
        val (y, mo, d, h, mi) = match.destructured
        return Parts(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt())
    }

    /** "24 de Septiembre del 2026" */
    fun longDate(iso: String?, zone: TimeZone = TimeZone.currentSystemDefault()): String {
        val p = parse(iso, zone) ?: return ""
        return "${p.day} de ${MONTHS[p.month - 1]} del ${p.year}"
    }

    /** "24/09/2026" */
    fun shortDate(iso: String?, zone: TimeZone = TimeZone.currentSystemDefault()): String {
        val p = parse(iso, zone) ?: return ""
        return "${p.day.pad()}/${p.month.pad()}/${p.year}"
    }

    /** "10:32 am" */
    fun time12(iso: String?, zone: TimeZone = TimeZone.currentSystemDefault()): String {
        val p = parse(iso, zone) ?: return ""
        val suffix = if (p.hour < 12) "am" else "pm"
        val hour12 = when (val h = p.hour % 12) {
            0 -> 12
            else -> h
        }
        return "$hour12:${p.minute.pad()} $suffix"
    }

    /** Minutos entre dos fechas de la API (null si falta alguna). Funciona aunque tengan distinto formato. */
    fun minutesBetween(startIso: String?, endIso: String?, zone: TimeZone = TimeZone.currentSystemDefault()): Long? {
        val start = epochMillis(startIso, zone) ?: return null
        val end = epochMillis(endIso, zone) ?: return null
        return ((end - start) / 60_000).coerceAtLeast(0)
    }

    /** 75 -> "1 h 15 min", 60 -> "1 h", 40 -> "40 min" */
    fun formatDuration(minutes: Long?): String {
        if (minutes == null) return "—"
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h == 0L -> "$m min"
            m == 0L -> "$h h"
            else -> "$h h $m min"
        }
    }

    /**
     * Para ordenar de más reciente a más antiguo: la hora local sin zona. Compara bien fechas con "Z", con
     * offset y sin zona, y es el mismo formato que las claves que ya estaban guardadas antes de H-09.
     */
    fun sortKey(iso: String?, zone: TimeZone = TimeZone.currentSystemDefault()): String = local(iso, zone).orEmpty()

    private fun Int.pad() = toString().padStart(2, '0')
}
