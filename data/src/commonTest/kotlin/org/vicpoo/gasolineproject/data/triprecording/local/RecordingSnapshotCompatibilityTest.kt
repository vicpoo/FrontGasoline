package org.vicpoo.gasolineproject.data.triprecording.local

import org.vicpoo.gasolineproject.testing.testJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * FR-06: el registro de viajes guardado en el teléfono debe poder leerse después de actualizar la app.
 * Si este documento deja de leerse, un campo nuevo quedó obligatorio: dale un valor por omisión.
 * (Si de todos modos no se puede leer, LocalDocumentCache lo guarda aparte en lugar de pisarlo.)
 *
 * El JSON es el formato de la versión 1 del documento con SOLO los campos obligatorios, más un campo que
 * una versión más nueva podría agregar (se ignora).
 */
class RecordingSnapshotCompatibilityTest {

    private val versionOne = """
        {
          "trips": [
            {
              "localId": "3f2b8c1e-9d4a-4e6b-8f1a-2c7d5e9b0a11",
              "companyId": "company-1",
              "employeeId": "emp-1",
              "vehicle": { "reservationId": "res-1", "vehicleId": "car-1", "brand": "Nissan", "model": "Versa", "plates": "ABC-123" },
              "startedAt": "2026-10-20T08:00:00-06:00",
              "startedAtMillis": 1792562400000,
              "initialMileage": 1000.0,
              "pauses": [ { "localId": "p-1", "startedAt": "2026-10-20T08:10:00-06:00", "startedAtMillis": 1792563000000 } ],
              "campoDeUnaVersionNueva": true
            }
          ],
          "fuel": [
            {
              "localId": "8d1e5a0b-3c2f-4a6e-9b7d-1f0c2e4a6b8d",
              "tripLocalId": "3f2b8c1e-9d4a-4e6b-8f1a-2c7d5e9b0a11",
              "number": 1,
              "liters": 30.5,
              "loadedAt": "2026-10-20T08:30:00-06:00",
              "state": "pendingCreate"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun documentoDeLaVersion1_seLeeConLosValoresPorOmision() {
        val snapshot = testJson.decodeFromString(RecordingSnapshot.serializer(), versionOne)

        val trip = snapshot.trips.single()
        assertEquals("ABC-123", trip.vehicle.plates)
        assertTrue(trip.running)
        assertEquals(0, trip.pointsSent)
        assertEquals(false, trip.pauses.single().startSent)
        assertEquals(FuelSyncState.PENDING_CREATE, snapshot.fuel.single().state)
    }
}
