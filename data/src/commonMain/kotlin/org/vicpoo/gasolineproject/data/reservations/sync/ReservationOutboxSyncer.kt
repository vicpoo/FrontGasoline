package org.vicpoo.gasolineproject.data.reservations.sync

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.vicpoo.gasolineproject.domain.common.AppError
import org.vicpoo.gasolineproject.domain.common.AppResult
import org.vicpoo.gasolineproject.domain.common.httpCode
import org.vicpoo.gasolineproject.domain.common.serverMessage
import org.vicpoo.gasolineproject.data.network.ProblemCodes
import org.vicpoo.gasolineproject.data.network.hasProblemCode
import org.vicpoo.gasolineproject.data.network.asUuidOrNull
import org.vicpoo.gasolineproject.data.network.safeApiCall
import org.vicpoo.gasolineproject.data.reservations.local.OUTBOX_ID_PREFIX
import org.vicpoo.gasolineproject.domain.session.SessionReader
import org.vicpoo.gasolineproject.domain.sync.BackgroundSyncScheduler
import org.vicpoo.gasolineproject.domain.sync.PendingSyncKind
import org.vicpoo.gasolineproject.domain.sync.PendingSyncTask
import org.vicpoo.gasolineproject.domain.sync.SyncRejection
import org.vicpoo.gasolineproject.domain.sync.stopsSync
import org.vicpoo.gasolineproject.data.reservations.local.ReservationOutbox
import org.vicpoo.gasolineproject.data.reservations.remote.CreateReservationRequestDto
import org.vicpoo.gasolineproject.data.reservations.remote.ReservationApi

/**
 * Envía las solicitudes que se hicieron sin conexión.
 * - Sin red / sesión vencida: se detiene y quedan en cola (pide reintentar al volver la red).
 * - Cada solicitud viaja con su UUID (FR-08): si la respuesta se perdió, el reenvío regresa la misma
 *   solicitud y sale de la cola.
 * - 409 SOLICITUD_PENDIENTE: el empleado ya tiene una solicitud pendiente para ese carro (la hizo desde
 *   otro teléfono o una versión anterior de la app sin UUID). Lo que pidió ya existe: sale de la cola.
 * - Otro rechazo (ej. el carro ya no está disponible): se guarda el mensaje en esa solicitud
 *   ("No se pudo enviar") y no se reenvía sola.
 * - Error temporal (5xx): se reintenta en la siguiente vuelta.
 * - Si se envió alguna, se vuelve a leer "Mis solicitudes" ([onSent]) para que aparezca ya con su estado real.
 */
class ReservationOutboxSyncer(
    private val outbox: ReservationOutbox,
    private val api: ReservationApi,
    private val sessionReader: SessionReader,
    private val scheduler: BackgroundSyncScheduler,
    private val onSent: suspend () -> Unit,
) : PendingSyncTask {

    private val mutex = Mutex()

    override val kind = PendingSyncKind.RESERVATIONS

    /** Las solicitudes salen de la cola en cuanto la API las acepta: lo que quede está pendiente. */
    override suspend fun pendingCount(): Int = outbox.all().size

    override suspend fun syncPending(): AppResult<Unit> = mutex.withLock {
        val session = sessionReader.current() ?: return@withLock AppResult.Success(Unit)
        val employeeId = session.employeeId ?: return@withLock AppResult.Success(Unit)
        val companyId = session.companyId ?: return@withLock AppResult.Success(Unit)

        var sentAny = false
        try {
            for (item in outbox.all().filterNot { SyncRejection.isPermanent(it.errorCode) }) {
                val request = CreateReservationRequestDto(
                    empresaId = companyId,
                    carroId = item.vehicleServerId,
                    empleadoSolicitanteId = employeeId,
                    motivo = item.reason,
                    solicitudReservaId = item.localId.removePrefix(OUTBOX_ID_PREFIX).asUuidOrNull(),
                )
                when (val result = safeApiCall { api.create(request) }) {
                    is AppResult.Success -> {
                        outbox.remove(item.localId)
                        sentAny = true
                    }
                    is AppResult.Failure -> {
                        if (result.error.stopsSync()) {
                            if (result.error == AppError.NoConnection) scheduler.requestWhenOnline()
                            return@withLock result
                        }
                        if (result.error.hasProblemCode(ProblemCodes.PENDING_REQUEST)) {
                            outbox.remove(item.localId)
                            sentAny = true
                        } else if (!result.error.hasProblemCode(ProblemCodes.MODIFIED_BY_OTHER)) {
                            // El código decide si se reintenta sola (5xx, 429) o espera al usuario (4xx)
                            outbox.markError(item.localId, result.error.httpCode() ?: -1, result.error.serverMessage())
                        }
                        // 409 MODIFICADO_POR_OTRO: chocó con otra petición; se queda en cola sin error y se reintenta
                    }
                }
            }
        } finally {
            if (sentAny) onSent()
        }
        AppResult.Success(Unit)
    }
}
