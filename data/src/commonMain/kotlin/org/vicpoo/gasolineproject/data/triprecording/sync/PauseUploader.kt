package org.vicpoo.gasolineproject.data.triprecording.sync

import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.vicpoo.gasolineproject.domain.common.AppError
import org.vicpoo.gasolineproject.domain.common.AppResult
import org.vicpoo.gasolineproject.domain.common.httpCode
import org.vicpoo.gasolineproject.domain.common.serverMessage
import org.vicpoo.gasolineproject.domain.common.AppScope
import org.vicpoo.gasolineproject.data.network.ProblemCodes
import org.vicpoo.gasolineproject.data.network.hasProblemCode
import org.vicpoo.gasolineproject.data.network.isPermanentRejection
import org.vicpoo.gasolineproject.data.network.safeApiCall
import org.vicpoo.gasolineproject.domain.sync.BackgroundSyncScheduler
import org.vicpoo.gasolineproject.domain.sync.PendingSyncTask
import org.vicpoo.gasolineproject.domain.sync.SyncRejection
import org.vicpoo.gasolineproject.domain.sync.stopsSync
import org.vicpoo.gasolineproject.data.triprecording.local.FuelEntity
import org.vicpoo.gasolineproject.data.triprecording.local.FuelSyncState
import org.vicpoo.gasolineproject.data.triprecording.local.PauseEntity
import org.vicpoo.gasolineproject.data.triprecording.local.TrackPointEntity
import org.vicpoo.gasolineproject.data.triprecording.local.TripEntity
import org.vicpoo.gasolineproject.data.triprecording.local.TripRecordingLocalStore
import org.vicpoo.gasolineproject.data.triprecording.remote.CargaFormData
import org.vicpoo.gasolineproject.data.triprecording.remote.FinalizarViajeRequestDto
import org.vicpoo.gasolineproject.data.triprecording.remote.IniciarViajeRequestDto
import org.vicpoo.gasolineproject.data.triprecording.remote.PausaSincronizadaDto
import org.vicpoo.gasolineproject.data.triprecording.remote.PausarViajeRequestDto
import org.vicpoo.gasolineproject.data.triprecording.remote.ReanudarViajeRequestDto
import org.vicpoo.gasolineproject.data.triprecording.remote.PuntoRutaRequestDto
import org.vicpoo.gasolineproject.data.triprecording.remote.ReceiptUpload
import org.vicpoo.gasolineproject.data.triprecording.remote.SincronizarViajeRequestDto
import org.vicpoo.gasolineproject.data.triprecording.remote.TripRecordingApi
import org.vicpoo.gasolineproject.domain.triprecording.SyncLogResult
import org.vicpoo.gasolineproject.domain.triprecording.TripRecordingSync
import kotlin.math.round

/**
 * Paso 3: manda las pausas y reanudaciones en orden, con la hora del teléfono.
 *
 * Con la API idempotente (H-05), reenviar la MISMA pausa o reanudación responde 200. Lo demás se decide
 * por el código del error, no por el texto:
 * - 409 YA_EN_PAUSA / NO_EN_PAUSA: la llamada anterior sí llegó (o ya estaba así): se marca como enviada.
 * - 409 VIAJE_NO_EN_CURSO: alguien cerró el viaje en el servidor; la pausa ya no se puede registrar.
 *   Se marca como enviada (si no, el viaje quedaría atorado) y se anota en la bitácora.
 * - Otro rechazo definitivo (400 por fechas, 403, 404): reenviarlo daría lo mismo. Igual que antes se marca
 *   como enviada para no bloquear el viaje, pero ahora queda anotado en la bitácora con el motivo (FR-03).
 * - Error temporal (5xx, 408, 429, 409 MODIFICADO_POR_OTRO): se detiene aquí y se reintenta en la siguiente
 *   sincronización, para no perder la pausa.
 */
internal class PauseUploader(
    private val store: TripRecordingLocalStore,
    private val api: TripRecordingApi,
    /** Bitácora de "Envíos pendientes": aquí se anota la pausa que la API ya no aceptó. */
    private val log: TripSyncLog? = null,
) {

    suspend fun send(trip: TripEntity, serverId: String): Step {
        for (pause in trip.pauses) {
            if (!pause.startSent) {
                val request = PausarViajeRequestDto(
                    fecha = pause.startedAt,
                    motivo = pause.reason,
                    ubicacionLat = pause.lat?.round7(),
                    ubicacionLng = pause.lng?.round7(),
                )
                when (val result = safeApiCall { api.pauseTrip(serverId, request) }) {
                    is AppResult.Success -> markPause(trip.localId, pause.localId) { it.copy(startSent = true) }
                    is AppResult.Failure -> {
                        if (result.error.stopsSync()) return Step.Stop(result.error)
                        if (!result.error.isPermanentRejection()) return Step.Deferred(result.error)
                        if (!result.error.hasProblemCode(ProblemCodes.ALREADY_PAUSED)) {
                            log?.record(STEP_PAUSE, SyncLogResult.REJECTED, NOT_RECORDED + result.error.messageOrDefault(), result.error.httpCode())
                        }
                        markPause(trip.localId, pause.localId) { it.copy(startSent = true) }
                    }
                }
            }
            if (pause.endedAt != null && !pause.endSent) {
                when (val result = safeApiCall { api.resumeTrip(serverId, ReanudarViajeRequestDto(fecha = pause.endedAt)) }) {
                    is AppResult.Success -> markPause(trip.localId, pause.localId) { it.copy(endSent = true) }
                    is AppResult.Failure -> {
                        if (result.error.stopsSync()) return Step.Stop(result.error)
                        if (!result.error.isPermanentRejection()) return Step.Deferred(result.error)
                        if (!result.error.hasProblemCode(ProblemCodes.NOT_PAUSED)) {
                            log?.record(STEP_RESUME, SyncLogResult.REJECTED, NOT_RECORDED + result.error.messageOrDefault(), result.error.httpCode())
                        }
                        markPause(trip.localId, pause.localId) { it.copy(endSent = true) }
                    }
                }
            }
        }
        return Step.Done
    }

    private suspend fun markPause(tripLocalId: String, pauseLocalId: String, transform: (PauseEntity) -> PauseEntity) {
        store.updateTrip(tripLocalId) { entity ->
            entity.copy(pauses = entity.pauses.map { if (it.localId == pauseLocalId) transform(it) else it })
        }
    }

    private companion object {
        const val STEP_PAUSE = "Pausa del viaje"
        const val STEP_RESUME = "Reanudación del viaje"
        const val NOT_RECORDED = "El servidor no la registró y ya no se reintenta: "
    }
}
