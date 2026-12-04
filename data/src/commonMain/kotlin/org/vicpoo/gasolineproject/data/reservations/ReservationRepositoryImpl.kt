package org.vicpoo.gasolineproject.data.reservations

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.vicpoo.gasolineproject.domain.common.AppClock
import org.vicpoo.gasolineproject.domain.common.AppError
import org.vicpoo.gasolineproject.domain.common.AppResult
import org.vicpoo.gasolineproject.data.local.LocalDocumentCache
import org.vicpoo.gasolineproject.data.local.LocalPagedList
import org.vicpoo.gasolineproject.data.local.LocalPagedList.ListState
import org.vicpoo.gasolineproject.data.network.LIST_PAGE_SIZE
import org.vicpoo.gasolineproject.data.network.hasMoreAfter
import org.vicpoo.gasolineproject.data.network.refreshSize
import org.vicpoo.gasolineproject.data.network.safeApiCall
import org.vicpoo.gasolineproject.domain.session.SessionReader
import org.vicpoo.gasolineproject.domain.sync.BackgroundSyncScheduler
import org.vicpoo.gasolineproject.domain.sync.SyncRejection
import org.vicpoo.gasolineproject.domain.reservations.RequestOutcome
import org.vicpoo.gasolineproject.domain.reservations.RequestedVehicle
import org.vicpoo.gasolineproject.data.reservations.local.MyReservationsSnapshot
import org.vicpoo.gasolineproject.data.reservations.local.OUTBOX_ID_PREFIX
import org.vicpoo.gasolineproject.data.reservations.local.OutgoingRequestEntity
import org.vicpoo.gasolineproject.data.reservations.local.ReservationOutbox
import org.vicpoo.gasolineproject.data.reservations.local.ReservationRequestEntity
import org.vicpoo.gasolineproject.data.reservations.remote.ApproveReservationRequestDto
import org.vicpoo.gasolineproject.data.reservations.remote.CreateReservationRequestDto
import org.vicpoo.gasolineproject.data.reservations.remote.RejectReservationRequestDto
import org.vicpoo.gasolineproject.data.reservations.remote.ReservationApi
import org.vicpoo.gasolineproject.data.reservations.remote.ReservationCarDto
import org.vicpoo.gasolineproject.data.reservations.remote.ReservationDetailDto
import org.vicpoo.gasolineproject.data.reservations.remote.ReservationRequestDto
import org.vicpoo.gasolineproject.domain.reservations.ReservationDetail
import org.vicpoo.gasolineproject.domain.reservations.ReservationRepository
import org.vicpoo.gasolineproject.domain.reservations.ReservationRequest
import org.vicpoo.gasolineproject.domain.reservations.ReservationStatus

/**
 * Solicitudes de reserva:
 * - Enviar una solicitud con su motivo. Sin red se guarda en [outbox] y se envía sola después
 *   (ReservationOutboxSyncer); mientras tanto aparece en "Mis solicitudes" como "Por enviar".
 * - "Mis solicitudes" (campana) y "Solicitudes de la empresa" (llave) offline-first: se guardan
 *   en el teléfono con el solicitante y el carro (la API ya los manda en cada solicitud), una por
 *   fila, y se recorren de 10 en 10 por llave ([LocalPagedList]; punto 1.6).
 * - Detalle, aceptar y rechazar requieren conexión; al decidir se vuelve a leer la lista porque
 *   aceptar rechaza solas las demás pendientes del mismo carro.
 */
class ReservationRepositoryImpl(
    private val api: ReservationApi,
    private val sessionReader: SessionReader,
    private val mine: LocalPagedList<ReservationRequestEntity>,
    private val company: LocalPagedList<ReservationRequestEntity>,
    /** Solo el número del badge de la campana. */
    private val updates: LocalDocumentCache<MyReservationsSnapshot>,
    private val outbox: ReservationOutbox,
    private val clock: AppClock,
    private val scheduler: BackgroundSyncScheduler,
) : ReservationRepository {

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun requestVehicle(vehicle: RequestedVehicle, reason: String): AppResult<RequestOutcome> {
        val vehicleServerId = vehicle.serverId ?: return AppResult.Failure(AppError.NotFound)
        val session = sessionReader.current() ?: return AppResult.Failure(AppError.Unauthorized)
        val employeeId = session.employeeId ?: return AppResult.Failure(AppError.NoCompany)
        val companyId = session.companyId ?: return AppResult.Failure(AppError.NoCompany)
        // FR-08: el mismo UUID en el envío directo y, si no hay red, en la cola ("out-<uuid>")
        val requestId = Uuid.random().toString()
        val result = safeApiCall {
            api.create(
                CreateReservationRequestDto(
                    empresaId = companyId,
                    carroId = vehicleServerId,
                    empleadoSolicitanteId = employeeId,
                    motivo = reason,
                    solicitudReservaId = requestId,
                ),
            )
        }
        return when (result) {
            is AppResult.Success -> AppResult.Success(RequestOutcome.SENT)
            is AppResult.Failure -> {
                if (result.error != AppError.NoConnection) return result
                // Sin red: se guarda y se envía sola en cuanto vuelva la conexión
                outbox.enqueue(
                    OutgoingRequestEntity(
                        localId = "$OUTBOX_ID_PREFIX$requestId",
                        vehicleServerId = vehicleServerId,
                        vehicleTitle = vehicle.title,
                        plates = vehicle.plates,
                        photoUrl = vehicle.photoUrl,
                        reason = reason,
                        createdAt = clock.nowLocalIso(),
                    ),
                )
                scheduler.requestWhenOnline()
                AppResult.Success(RequestOutcome.QUEUED)
            }
        }
    }

    // ---------------- Mis solicitudes (campana) ----------------

    override fun observeMine(): Flow<List<ReservationRequest>> =
        combine(mine.observe(), outbox.items) { saved, pending ->
            // Las que esperan la red van primero: son las más recientes. Las guardadas ya vienen
            // ordenadas por fecha (más recientes primero) desde SQL.
            pending.sortedByDescending { it.createdAt }.map { it.toDomain() } + saved.map { it.toDomain() }
        }

    /** Vuelve a pedir las que ya se veían (las 10 más recientes, o más si el usuario ya había bajado). */
    override suspend fun refreshMine(): AppResult<Unit> {
        val employeeId = sessionReader.current()?.employeeId
            ?: return AppResult.Failure(AppError.NoCompany)

        val size = refreshSize(mine.state().loadedPages)
        val page = when (val result = safeApiCall { api.getByEmployee(employeeId, page = 1, pageSize = size) }) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.data
        }

        val previous = mine.all().associateBy { it.id }
        val cars = loadMissingCars(page.items)
        val entities = page.items.map { dto -> dto.toEntity(cars[dto.carroId], previous[dto.solicitudReservaId]) }
        mine.replaceAll(
            entities,
            ListState(loadedPages = size / LIST_PAGE_SIZE, hasMore = hasMoreAfter(size, page.items.size, size, page.total)),
        )
        return AppResult.Success(Unit)
    }

    override fun observeMineHasMore(): Flow<Boolean> = mine.observeHasMore()

    /**
     * El usuario llegó al final: primero se muestran las 10 siguientes ya guardadas (por llave, sin red);
     * si ya se ven todas, se piden las 10 siguientes a la API y se agregan.
     */
    override suspend fun loadMoreMine(): AppResult<Unit> {
        if (mine.showNextLocalPage()) return AppResult.Success(Unit)
        val employeeId = sessionReader.current()?.employeeId ?: return AppResult.Success(Unit)
        val before = mine.state()
        if (!before.hasMore) return AppResult.Success(Unit)
        val nextPage = before.loadedPages + 1

        val page = when (val result = safeApiCall { api.getByEmployee(employeeId, page = nextPage, pageSize = LIST_PAGE_SIZE) }) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.data
        }
        val cars = loadMissingCars(page.items)
        val known = mine.all().map { it.id }.toSet()
        val added = page.items.filter { it.solicitudReservaId !in known }.map { it.toEntity(cars[it.carroId], null) }
        mine.append(
            added,
            ListState(loadedPages = nextPage, hasMore = hasMoreAfter(nextPage * LIST_PAGE_SIZE, page.items.size, LIST_PAGE_SIZE, page.total)),
        )
        mine.showNextLocalPage()
        return AppResult.Success(Unit)
    }

    override fun observeUnseenUpdates(): Flow<Int> =
        updates.data.map { it.unseenUpdates }.distinctUntilChanged()

    override suspend fun refreshUnseenUpdates(): AppResult<Unit> {
        val employeeId = sessionReader.current()?.employeeId ?: return AppResult.Success(Unit)
        val unread = when (val result = safeApiCall { api.getUnreadReservationResults(employeeId) }) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.data
        }
        updates.save(updates.current().copy(unseenUpdates = unread.count { !it.leida }))
        return AppResult.Success(Unit)
    }

    override suspend fun markUpdatesSeen(): AppResult<Unit> {
        val employeeId = sessionReader.current()?.employeeId ?: return AppResult.Success(Unit)
        val unread = when (val result = safeApiCall { api.getUnreadReservationResults(employeeId) }) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.data
        }
        // Una por una: así solo se marcan las respuestas a solicitudes (no otras notificaciones)
        coroutineScope {
            unread.filter { !it.leida }
                .map { async { safeApiCall { api.markNotificationRead(it.notificacionId) } } }
                .awaitAll()
        }
        updates.save(updates.current().copy(unseenUpdates = 0))
        return AppResult.Success(Unit)
    }

    // ---------------- Solicitudes de la empresa (pestaña llave) ----------------

    /** Ya ordenadas por fecha (más recientes primero) desde SQL. */
    override fun observeCompany(): Flow<List<ReservationRequest>> =
        company.observe().map { list -> list.map { it.toDomain() } }

    /** La busca en las de la empresa y, si no está, en las propias (el detalle se abre desde ambas listas). */
    override fun observeCompanyRequest(reservationId: String): Flow<ReservationRequest?> =
        combine(company.observeById(reservationId), mine.observeById(reservationId)) { fromCompany, fromMine ->
            (fromCompany ?: fromMine)?.toDomain()
        }

    /**
     * Las 10 más recientes (o las que ya se veían si el usuario había bajado) y además TODAS las pendientes:
     * así ninguna solicitud por decidir se queda fuera aunque sea vieja.
     */
    override suspend fun refreshCompany(): AppResult<Unit> {
        val size = refreshSize(company.state().loadedPages)
        val (pageResult, pendingResult) = coroutineScope {
            val page = async { safeApiCall { api.getCompany(page = 1, pageSize = size) } }
            val pending = async { safeApiCall { api.getCompanyPending() } }
            page.await() to pending.await()
        }
        val page = when (pageResult) {
            is AppResult.Failure -> return pageResult
            is AppResult.Success -> pageResult.data
        }
        val pending = when (pendingResult) {
            is AppResult.Failure -> return pendingResult
            is AppResult.Success -> pendingResult.data
        }
        val requests = (page.items + pending).distinctBy { it.solicitudReservaId }
        val previous = company.all().associateBy { it.id }
        val cars = loadMissingCars(requests)
        val entities = requests.map { dto -> dto.toEntity(cars[dto.carroId], previous[dto.solicitudReservaId]) }
        company.replaceAll(
            entities,
            ListState(loadedPages = size / LIST_PAGE_SIZE, hasMore = hasMoreAfter(size, page.items.size, size, page.total)),
        )
        return AppResult.Success(Unit)
    }

    override fun observeCompanyHasMore(): Flow<Boolean> = company.observeHasMore()

    /** Al final: primero las 10 siguientes ya guardadas (por llave); si ya se ven todas, las 10 siguientes de la API. */
    override suspend fun loadMoreCompany(): AppResult<Unit> {
        if (company.showNextLocalPage()) return AppResult.Success(Unit)
        val before = company.state()
        if (!before.hasMore) return AppResult.Success(Unit)
        val nextPage = before.loadedPages + 1

        val page = when (val result = safeApiCall { api.getCompany(page = nextPage, pageSize = LIST_PAGE_SIZE) }) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.data
        }
        val cars = loadMissingCars(page.items)
        val known = company.all().map { it.id }.toSet()
        val added = page.items.filter { it.solicitudReservaId !in known }.map { it.toEntity(cars[it.carroId], null) }
        company.append(
            added,
            ListState(loadedPages = nextPage, hasMore = hasMoreAfter(nextPage * LIST_PAGE_SIZE, page.items.size, LIST_PAGE_SIZE, page.total)),
        )
        company.showNextLocalPage()
        return AppResult.Success(Unit)
    }

    override suspend fun getDetail(reservationId: String): AppResult<ReservationDetail> =
        when (val result = safeApiCall { api.getDetail(reservationId) }) {
            is AppResult.Failure -> result
            is AppResult.Success -> AppResult.Success(result.data.toDomain())
        }

    override suspend fun approve(reservationId: String): AppResult<Unit> {
        // Solo un empleado puede aprobar (la API toma al confirmador del token)
        sessionReader.current()?.employeeId ?: return AppResult.Failure(AppError.NoCompany)
        val result = safeApiCall { api.approve(reservationId, ApproveReservationRequestDto()) }
        // Aceptar rechaza solas las demás pendientes del mismo carro: se vuelve a leer toda la lista
        if (result is AppResult.Success) refreshCompany()
        return result
    }

    override suspend fun reject(reservationId: String, reason: String): AppResult<Unit> {
        sessionReader.current()?.employeeId ?: return AppResult.Failure(AppError.NoCompany)
        val result = safeApiCall { api.reject(reservationId, RejectReservationRequestDto(motivo = reason)) }
        if (result is AppResult.Success) refreshCompany()
        return result
    }

    override suspend fun clear() {
        mine.clear()
        company.clear()
        updates.clear()
        outbox.clear()
    }

    /**
     * La API ya manda el carro en cada solicitud. Solo si alguna viene sin él (API vieja) se pide
     * aparte, una vez por carro y en paralelo; si falla queda null y se usa lo guardado.
     */
    private suspend fun loadMissingCars(requests: List<ReservationRequestDto>): Map<String, ReservationCarDto?> = coroutineScope {
        requests.filter { it.carro == null }.map { it.carroId }.distinct()
            .map { id -> async { id to (safeApiCall { api.getVehicle(id) } as? AppResult.Success)?.data } }
            .awaitAll()
            .toMap()
    }
}

// ---------- Mapeos ----------

private fun ReservationRequestDto.toEntity(fallbackCar: ReservationCarDto?, previous: ReservationRequestEntity?): ReservationRequestEntity {
    val car = carro ?: fallbackCar
    return ReservationRequestEntity(
        id = solicitudReservaId,
        vehicleId = carroId,
        vehicleTitle = car?.let { "${it.marca} ${it.modelo}".trim() } ?: previous?.vehicleTitle,
        plates = car?.placas ?: previous?.plates,
        photoUrl = car?.fotoVehiculoUrl ?: previous?.photoUrl,
        status = estado,
        requestedAt = fechaSolicitud,
        resolvedAt = fechaResolucion,
        resolutionReason = motivoResolucion,
        requestReason = motivoSolicitud,
        requesterId = empleadoSolicitanteId,
        requesterName = solicitante?.nombreCompleto ?: previous?.requesterName,
        requesterPhotoUrl = solicitante?.fotoPerfilUrl ?: previous?.requesterPhotoUrl,
    )
}

private fun statusFromApi(status: String): ReservationStatus = when (status.lowercase()) {
    "pendiente" -> ReservationStatus.PENDING
    "aprobada" -> ReservationStatus.APPROVED
    "rechazada" -> ReservationStatus.REJECTED
    "cancelada" -> ReservationStatus.CANCELLED
    "finalizada" -> ReservationStatus.FINISHED
    else -> ReservationStatus.UNKNOWN
}

private fun ReservationRequestEntity.toDomain() = ReservationRequest(
    id = id,
    vehicleId = vehicleId,
    vehicleTitle = vehicleTitle,
    plates = plates,
    photoUrl = photoUrl,
    status = statusFromApi(status),
    requestedAt = requestedAt,
    resolvedAt = resolvedAt,
    resolutionReason = resolutionReason,
    requestReason = requestReason,
    requesterId = requesterId,
    requesterName = requesterName,
    requesterPhotoUrl = requesterPhotoUrl,
)

/** Solicitud en cola: "Por enviar", o "No se pudo enviar" (con el mensaje de la API) si la rechazó. */
private fun OutgoingRequestEntity.toDomain() = ReservationRequest(
    id = localId,
    vehicleId = vehicleServerId,
    vehicleTitle = vehicleTitle,
    plates = plates,
    photoUrl = photoUrl,
    status = if (SyncRejection.isPermanent(errorCode)) ReservationStatus.SEND_FAILED else ReservationStatus.NOT_SENT,
    requestedAt = createdAt,
    resolvedAt = null,
    resolutionReason = errorMessage,
    requestReason = reason,
)

private fun ReservationDetailDto.toDomain(): ReservationDetail {
    val car = carro
    val requester = solicitante
    return ReservationDetail(
        request = ReservationRequest(
            id = solicitudReservaId,
            vehicleId = carroId,
            vehicleTitle = car?.let { "${it.marca} ${it.modelo}".trim() },
            plates = car?.placas,
            photoUrl = car?.fotoVehiculoUrl,
            status = statusFromApi(estado),
            requestedAt = fechaSolicitud,
            resolvedAt = fechaResolucion,
            resolutionReason = motivoResolucion,
            requestReason = motivoSolicitud,
            requesterId = empleadoSolicitanteId,
            requesterName = requester?.nombreCompleto,
            requesterPhotoUrl = requester?.fotoPerfilUrl,
        ),
        requesterHasLicense = requester?.tieneLicencia == true,
        requesterLicenseUrl = requester?.fotoLicenciaUrl,
        requesterLicenseUploadedAt = requester?.fechaCargaLicencia,
        vehicleYear = car?.anio,
        vehicleColor = car?.color,
        vehicleMileageKm = car?.kilometrajeActual,
        vehicleState = car?.estado,
        confirmerName = confirmador?.nombreCompleto,
        confirmerPhotoUrl = confirmador?.fotoPerfilUrl,
    )
}
