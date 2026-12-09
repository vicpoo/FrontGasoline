package org.vicpoo.gasolineproject.data.triprecording.sync

import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.vicpoo.gasolineproject.domain.common.AppError
import org.vicpoo.gasolineproject.domain.common.AppResult
import org.vicpoo.gasolineproject.domain.common.httpCode
import org.vicpoo.gasolineproject.domain.common.serverMessage
import org.vicpoo.gasolineproject.domain.common.AppScope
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
 * Paso 2: sube los puntos GPS en lotes. La API ignora duplicados, así que reenviar un lote es seguro.
 *
 * - La API acepta el lote parcialmente (H-03): guarda los puntos válidos y responde cuántos quedaron
 *   fuera del periodo del viaje ([LotePuntosRutaResultadoDto.fueraDeVentana]). Esos se cuentan en
 *   pointsDiscarded y se anotan en la bitácora.
 * - Un 400 ya solo significa "datos inválidos". Antes se descartaba el lote completo (un punto malo se
 *   llevaba 99 buenos); ahora el lote se parte en mitades hasta aislar los puntos que la API no acepta,
 *   y solo esos se descartan (FR-03).
 * - Otro rechazo definitivo (403, 404): reenviarlo daría lo mismo; se descarta el lote y queda anotado.
 * - Un error temporal (5xx, 408, 429, 409 MODIFICADO_POR_OTRO) deja el lote pendiente y devuelve [Step.Deferred].
 */
internal class RoutePointsUploader(
    private val store: TripRecordingLocalStore,
    private val api: TripRecordingApi,
    /** Bitácora de "Envíos pendientes": aquí se anotan los puntos que la API no guardó. */
    private val log: TripSyncLog? = null,
) {

    /** Resultado de mandar un grupo de puntos. */
    private sealed interface BatchOutcome {
        /** La API respondió por todos los puntos del grupo: ya no se reenvían. [discarded] = los que no guardó. */
        data class Sent(val discarded: Int = 0, val outOfWindow: Int = 0, val rejection: AppError? = null) : BatchOutcome

        /** Sin red, sesión terminada o error temporal: el grupo queda pendiente. */
        data class Halt(val step: Step) : BatchOutcome
    }

    suspend fun send(trip: TripEntity, serverId: String): Step {
        var sent = trip.pointsSent
        while (true) {
            val batch = store.readPoints(trip.localId, from = sent, limit = POINTS_BATCH)
            if (batch.isEmpty()) return Step.Done
            when (val outcome = sendPoints(trip.localId, serverId, batch)) {
                is BatchOutcome.Halt -> return outcome.step
                is BatchOutcome.Sent -> {
                    sent += batch.size
                    val total = sent
                    store.updateTrip(trip.localId) {
                        it.copy(pointsSent = total, pointsDiscarded = it.pointsDiscarded + outcome.discarded).clearUnknownFailures()
                    }
                    logDiscarded(outcome)
                }
            }
        }
    }

    /**
     * Manda [points]. Si la API rechaza el grupo con 400 y tiene más de un punto, lo parte en mitades
     * y manda cada una (los puntos que ya llegaron en un intento anterior la API los toma como duplicados).
     */
    private suspend fun sendPoints(localId: String, serverId: String, points: List<TrackPointEntity>): BatchOutcome {
        val result = safeApiCall { api.sendRoutePoints(serverId, points.map { it.toRequest() }) }
        if (result is AppResult.Success) {
            return BatchOutcome.Sent(discarded = result.data.fueraDeVentana, outOfWindow = result.data.fueraDeVentana)
        }
        val error = (result as AppResult.Failure).error
        if (error.stopsSync()) return BatchOutcome.Halt(Step.Stop(error))
        // FR-30: un error desconocido (ej. una respuesta que no se pudo leer) se reintenta, pero con tope
        if (error is AppError.Unknown) return BatchOutcome.Halt(store.noteUnknownFailure(localId, error))
        // Error temporal (ej. 503 con Retry-After cuando la API pierde un interbloqueo de SQL Server):
        // no se descarta nada y se reintenta en la próxima vuelta.
        if (!error.isPermanentRejection()) return BatchOutcome.Halt(Step.Deferred(error))

        if (error.httpCode() == HTTP_BAD_REQUEST && points.size > 1) {
            val half = points.size / 2
            val first = sendPoints(localId, serverId, points.subList(0, half))
            if (first is BatchOutcome.Halt) return first
            val second = sendPoints(localId, serverId, points.subList(half, points.size))
            if (second is BatchOutcome.Halt) return second
            first as BatchOutcome.Sent
            second as BatchOutcome.Sent
            return BatchOutcome.Sent(
                discarded = first.discarded + second.discarded,
                outOfWindow = first.outOfWindow + second.outOfWindow,
                rejection = second.rejection ?: first.rejection,
            )
        }
        // Un solo punto inválido, o 403 / 404 (el viaje no existe o no es accesible): se descarta
        return BatchOutcome.Sent(discarded = points.size, rejection = error)
    }

    private suspend fun logDiscarded(outcome: BatchOutcome.Sent) {
        val log = log ?: return
        if (outcome.outOfWindow > 0) {
            log.record(STEP_POINTS, SyncLogResult.REJECTED, "${outcome.outOfWindow}$OUT_OF_WINDOW")
        }
        val rejected = outcome.discarded - outcome.outOfWindow
        val rejection = outcome.rejection
        if (rejected > 0 && rejection != null) {
            log.record(STEP_POINTS, SyncLogResult.REJECTED, "$rejected$REJECTED_POINTS${rejection.messageOrDefault()}", rejection.httpCode())
        }
    }

    private companion object {
        // Lotes chicos (~12 KB): con señal débil cada uno alcanza a llegar y el avance se guarda lote por lote
        const val POINTS_BATCH = 100
        const val HTTP_BAD_REQUEST = 400

        const val STEP_POINTS = "Ruta GPS"
        const val OUT_OF_WINDOW = " punto(s) quedaron fuera del periodo del viaje y el servidor no los guardó " +
            "(la hora del teléfono no coincide o el viaje se cerró antes)."
        const val REJECTED_POINTS = " punto(s) que el servidor no aceptó se descartaron: "
    }
}
