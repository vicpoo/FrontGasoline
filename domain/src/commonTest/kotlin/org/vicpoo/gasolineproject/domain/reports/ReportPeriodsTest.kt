package org.vicpoo.gasolineproject.domain.reports

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Rangos de fechas de cada periodo del reporte. */
class ReportPeriodsTest {

    private val today = "2026-10-28T12:30:15-06:00"

    @Test
    fun esteMes_vaDelDiaPrimeroAHoy() =
        assertEquals(DateRange("2026-10-01", "2026-10-28"), ReportPeriods.rangeOf(ReportPeriod.THIS_MONTH, today))

    @Test
    fun mesPasado_esElMesCompleto() =
        assertEquals(DateRange("2026-09-01", "2026-09-30"), ReportPeriods.rangeOf(ReportPeriod.LAST_MONTH, today))

    @Test
    fun mesPasado_enEnero_esDiciembreDelAnoAnterior() =
        assertEquals(
            DateRange("2025-12-01", "2025-12-31"),
            ReportPeriods.rangeOf(ReportPeriod.LAST_MONTH, "2026-01-15T08:00:00-06:00"),
        )

    @Test
    fun mesPasado_febreroBisiesto() =
        assertEquals(
            DateRange("2028-02-01", "2028-02-29"),
            ReportPeriods.rangeOf(ReportPeriod.LAST_MONTH, "2028-03-10T08:00:00Z"),
        )

    @Test
    fun ultimosTresMeses_incluyeElMesActual() {
        assertEquals(DateRange("2026-08-01", "2026-10-28"), ReportPeriods.rangeOf(ReportPeriod.LAST_3_MONTHS, today))
        assertEquals(
            DateRange("2025-12-01", "2026-02-05"),
            ReportPeriods.rangeOf(ReportPeriod.LAST_3_MONTHS, "2026-02-05T08:00:00Z"),
        )
    }

    @Test
    fun esteAno_vaDelPrimeroDeEnero() =
        assertEquals(DateRange("2026-01-01", "2026-10-28"), ReportPeriods.rangeOf(ReportPeriod.THIS_YEAR, today))

    @Test
    fun ultimos12Meses_elMesActualYLos11Anteriores() =
        assertEquals(DateRange("2025-11-01", "2026-10-28"), ReportPeriods.rangeOf(ReportPeriod.LAST_12_MONTHS, today))

    @Test
    fun ultimos12Meses_nuncaPasaDe366Dias() {
        // El peor caso: hoy es el último día de un mes (12 meses completos)
        val range = assertNotNull(ReportPeriods.rangeOf(ReportPeriod.LAST_12_MONTHS, "2028-02-29T08:00:00Z"))
        assertEquals(DateRange("2027-03-01", "2028-02-29"), range)
        val days = (ReportPeriods.utcMillisOf(range.to)!! - ReportPeriods.utcMillisOf(range.from)!!) / 86_400_000L + 1
        assertTrue(days <= 366, "$days días")
    }

    @Test
    fun personalizado_usaLasFechasElegidas() = assertEquals(
        DateRange("2026-09-05", "2026-10-02"),
        ReportPeriods.rangeOf(ReportFilters(ReportPeriod.CUSTOM, customFrom = "2026-09-05", customTo = "2026-10-02"), today),
    )

    @Test
    fun personalizado_alReves_seOrdena() = assertEquals(
        DateRange("2026-09-05", "2026-10-02"),
        ReportPeriods.rangeOf(ReportFilters(ReportPeriod.CUSTOM, customFrom = "2026-10-02", customTo = "2026-09-05"), today),
    )

    @Test
    fun personalizado_unSoloDia() = assertEquals(
        DateRange("2026-10-02", "2026-10-02"),
        ReportPeriods.rangeOf(ReportFilters(ReportPeriod.CUSTOM, customFrom = "2026-10-02"), today),
    )

    @Test
    fun calendario_milisegundosUtc_ida_y_vuelta() {
        // 2026-10-28T00:00:00Z
        assertEquals(1_793_145_600_000L, ReportPeriods.utcMillisOf("2026-10-28"))
        assertEquals("2026-10-28", ReportPeriods.dateFromUtcMillis(1_793_145_600_000L))
        assertEquals("2024-02-29", ReportPeriods.dateFromUtcMillis(ReportPeriods.utcMillisOf("2024-02-29")!!))
        assertEquals("1970-01-01", ReportPeriods.dateFromUtcMillis(0L))
    }
}
