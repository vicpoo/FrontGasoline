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
import org.vicpoo.gasolineproject.data.network.asUuidOrNull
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
import org.vicpoo.gasolineproject.domain.triprecording.TripRecordingSync
import kotlin.math.round

/** Paso 4: crea, corrige o borra en la API las recargas de combustible del viaje (con la foto del recibo). */
internal class FuelLoadUploader(
    private val store: TripRecordingLocalStore,
    private val api: TripRecordingApi,
) {

    suspend fun sync(entity: FuelEntity, tripServerId: String): Step = when {
        entity.state == FuelSyncState.PENDING_DELETE -> deleteFuel(entity)
        entity.serverId == null -> createFuel(entity, tripServerId)
        else -> updateFuel(entity, entity.serverId)
    }

    private suspend fun createFuel(entity: FuelEntity, tripServerId: String): Step {
        val receipt = receiptOf(entity)
            ?: return markFuelError(entity.localId, MISSING_RECEIPT, SyncRejection.LOCAL_INVALID)
        // El UUID de la recarga es el del teléfono: si se pierde la respuesta y se reenvía, la API
        // regresa la misma carga en lugar de duplicarla o responder "ya existe una carga en esa fecha"
        val form = entity.toForm(
            viajeId = tripServerId,
            motivo = null,
            receipt = receipt,
            cargaCombustibleId = entity.localId.asUuidOrNull(),
        )
        val result = safeApiCall { api.createFuelLoad(form) }
        return when (result) {
            is AppResult.Success -> {
                val serverId = result.data.cargaCombustibleId
                val saved = store.updateFuel(entity.localId) {
                    if (it.sameContentAs(entity)) {
                        it.copy(
                            serverId = serverId,
                            receiptUrl = result.data.fotoComprobanteUrl,
                            receiptChanged = false,
                            state = FuelSyncState.SYNCED,
                            syncErrorMessage = null,
                            syncErrorCode = null,
                        )
                    } else {
                        // FR-11: el usuario la corrigió (o la borró) mientras se mandaba: se liga a la carga creada
                        // y el cambio nuevo se manda en la siguiente vuelta, con la foto si la cambió
                        it.copy(
                            serverId = serverId,
                            receiptUrl = result.data.fotoComprobanteUrl,
                            receiptChanged = it.receiptPath != entity.receiptPath,
                            state = if (it.state == FuelSyncState.PENDING_DELETE) FuelSyncState.PENDING_DELETE else FuelSyncState.PENDING_UPDATE,
                            syncErrorMessage = null,
                            syncErrorCode = null,
                        )
                    }
                }
                if (saved == null) {
                    // La borraron del teléfono mientras se creaba: ya existe en la API, así que se borra allá también
                    store.update { snapshot ->
                        snapshot.copy(fuel = snapshot.fuel + entity.copy(serverId = serverId, state = FuelSyncState.PENDING_DELETE))
                    }
                }
                Step.Done
            }
            is AppResult.Failure -> handleFuelFailure(entity.localId, result.error)
        }
    }

    private suspend fun updateFuel(entity: FuelEntity, serverId: String): Step {
        val receipt = if (entity.receiptChanged) receiptOf(entity) else null
        val form = entity.toForm(viajeId = null, motivo = CORRECTION_REASON, receipt = receipt)
        return when (val result = safeApiCall { api.updateFuelLoad(serverId, form) }) {
            is AppResult.Success -> {
                store.updateFuel(entity.localId) {
                    if (it.sameContentAs(entity)) {
                        it.copy(
                            receiptUrl = result.data.fotoComprobanteUrl ?: it.receiptUrl,
                            receiptChanged = false,
                            state = FuelSyncState.SYNCED,
                            syncErrorMessage = null,
                            syncErrorCode = null,
                        )
                    } else {
                        // FR-11: llegó otra corrección (o un borrado) mientras se mandaba esta: sigue pendiente
                        it.copy(
                            receiptUrl = result.data.fotoComprobanteUrl ?: it.receiptUrl,
                            receiptChanged = it.receiptChanged && it.receiptPath != entity.receiptPath,
                            syncErrorMessage = null,
                            syncErrorCode = null,
                        )
                    }
                }
                Step.Done
            }
            is AppResult.Failure -> handleFuelFailure(entity.localId, result.error)
        }
    }

    private suspend fun deleteFuel(entity: FuelEntity): Step {
        val serverId = entity.serverId
        if (serverId != null) {
            val result = safeApiCall { api.deleteFuelLoad(serverId, DELETE_REASON) }
            // 404 = ya no existe en la API: igual se borra en el teléfono
            if (result is AppResult.Failure && result.error != AppError.NotFound) {
                if (result.error.stopsSync()) return Step.Stop(result.error)
                // FR-10: un error temporal (5xx, 408, 429, 409 MODIFICADO_POR_OTRO) NO la restaura: sigue
                // esperando a borrarse y se reintenta en la siguiente vuelta
                if (!result.error.isPermanentRejection()) return Step.Deferred(result.error)
                // La API no lo dejó borrar: vuelve a aparecer en la lista con el mensaje
                store.updateFuel(entity.localId) {
                    it.copy(
                        state = FuelSyncState.SYNCED,
                        syncErrorMessage = result.error.messageOrDefault(),
                        syncErrorCode = result.error.httpCode(),
                    )
                }
                return Step.Rejected
            }
        }
        store.update { snapshot -> snapshot.copy(fuel = snapshot.fuel.filterNot { it.localId == entity.localId }) }
        store.deleteFile(entity.receiptPath)
        return Step.Done
    }

    /** Los mismos datos que se leyeron para mandarla (sin contar el estado de la sincronización). */
    private fun FuelEntity.sameContentAs(sent: FuelEntity): Boolean =
        copy(state = sent.state, syncErrorMessage = sent.syncErrorMessage, syncErrorCode = sent.syncErrorCode) == sent

    private suspend fun receiptOf(entity: FuelEntity): ReceiptUpload? {
        val path = entity.receiptPath ?: return null
        val bytes = store.readReceipt(path) ?: return null
        val mime = entity.receiptMimeType ?: "image/jpeg"
        val extension = path.substringAfterLast('.', "jpg")
        return ReceiptUpload(bytes = bytes, fileName = "recibo-${entity.number}.$extension", mimeType = mime)
    }

    private suspend fun handleFuelFailure(localId: String, error: AppError): Step {
        if (error.stopsSync()) return Step.Stop(error)
        // 409 MODIFICADO_POR_OTRO: chocó con otra corrección al mismo tiempo; no es culpa del dato, se reintenta
        if (error.hasProblemCode(ProblemCodes.MODIFIED_BY_OTHER)) return Step.Deferred(error)
        return markFuelError(localId, error.messageOrDefault(), error.httpCode())
    }

    private suspend fun markFuelError(localId: String, message: String, code: Int?): Step {
        store.updateFuel(localId) { it.copy(syncErrorMessage = message, syncErrorCode = code) }
        return Step.Rejected
    }

    private companion object {
        const val CORRECTION_REASON = "Corrección desde la app móvil por el operador del viaje."
        const val DELETE_REASON = "Eliminada desde la app móvil por el operador del viaje."
        const val MISSING_RECEIPT = "Falta la foto del recibo. Edita la recarga y vuelve a subirla."
    }
}
