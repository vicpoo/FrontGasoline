package org.vicpoo.gasolineproject.data.reservations

import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.vicpoo.gasolineproject.domain.common.AppClock
import org.vicpoo.gasolineproject.domain.common.AppError
import org.vicpoo.gasolineproject.domain.common.AppResult
import org.vicpoo.gasolineproject.data.local.LocalDocumentCache
import org.vicpoo.gasolineproject.domain.reservations.RequestOutcome
import org.vicpoo.gasolineproject.domain.reservations.RequestedVehicle
import org.vicpoo.gasolineproject.testing.TestReservationStorage
import org.vicpoo.gasolineproject.data.reservations.local.ReservationOutbox
import org.vicpoo.gasolineproject.data.reservations.local.ReservationOutboxSnapshot
import org.vicpoo.gasolineproject.data.reservations.remote.KtorReservationApi
import org.vicpoo.gasolineproject.data.reservations.sync.ReservationOutboxSyncer
import org.vicpoo.gasolineproject.domain.reservations.ReservationStatus
import org.vicpoo.gasolineproject.testing.FakeApiServer
import org.vicpoo.gasolineproject.testing.FakeSessionReader
import org.vicpoo.gasolineproject.testing.RecordingSyncScheduler
import org.vicpoo.gasolineproject.testing.TestStorage
import org.vicpoo.gasolineproject.testing.noConnection
import org.vicpoo.gasolineproject.testing.respondJson
import org.vicpoo.gasolineproject.testing.respondProblem
import org.vicpoo.gasolineproject.testing.testJson
import org.vicpoo.gasolineproject.testing.testSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** "Solicitar vehículo" sin conexión: se guarda en cola y se envía sola al volver la red. */
class ReservationOutboxTest {

    private val api = FakeApiServer()
    private val storage = TestStorage()
    private val scheduler = RecordingSyncScheduler()
    private val session = FakeSessionReader(testSession())

    private fun <T : Any> cache(name: String, serializer: kotlinx.serialization.KSerializer<T>, empty: T) =
        LocalDocumentCache(storage.database, storage.fileSystem, storage.directories, name, serializer, testJson, empty)

    private val reservations = TestReservationStorage(storage)
    private val outbox = ReservationOutbox(cache("outbox.json", ReservationOutboxSnapshot.serializer(), ReservationOutboxSnapshot()))

    private val clock = object : AppClock {
        override fun nowMillis(): Long = 0
        override fun toLocalIso(epochMillis: Long): String = "2026-10-27T10:00:00-06:00"
    }

    private val repository = ReservationRepositoryImpl(
        api = KtorReservationApi(api.client),
        sessionReader = session,
        mine = reservations.mine,
        company = reservations.company,
        updates = reservations.updates,
        outbox = outbox,
        clock = clock,
        scheduler = scheduler,
    )

    private var refreshesAfterSend = 0
    private val syncer = ReservationOutboxSyncer(
        outbox = outbox,
        api = KtorReservationApi(api.client),
        sessionReader = session,
        scheduler = scheduler,
        onSent = { refreshesAfterSend++ },
    )

    private val vocho = RequestedVehicle(serverId = "car-1", title = "Volkswagen Sedán", plates = "ABC-123")

    @Test
    fun sinRed_quedaEnCola_yApareceComoPorEnviar() = runTest {
        api.handler = { noConnection() }

        val result = repository.requestVehicle(vocho, "Visita a cliente")

        assertEquals(AppResult.Success(RequestOutcome.QUEUED), result)
        val mine = repository.observeMine().first()
        assertEquals(1, mine.size)
        assertEquals(ReservationStatus.NOT_SENT, mine.single().status)
        assertEquals("Volkswagen Sedán", mine.single().vehicleTitle)
        assertEquals("Visita a cliente", mine.single().requestReason)
        assertEquals(1, scheduler.whenOnlineCalls)
    }

    @Test
    fun sinRed_dosVecesElMismoCarro_soloQuedaUna() = runTest {
        api.handler = { noConnection() }

        repository.requestVehicle(vocho, "Primera")
        repository.requestVehicle(vocho, "Segunda")

        val pending = outbox.all()
        assertEquals(1, pending.size)
        assertEquals("Segunda", pending.single().reason)
    }

    @Test
    fun otroError_noSeGuardaEnCola() = runTest {
        api.handler = { respondProblem(HttpStatusCode.Conflict, "El carro no está disponible") }

        val result = repository.requestVehicle(vocho, "Visita")

        assertEquals(AppResult.Failure(AppError.Server(409, "El carro no está disponible")), result)
        assertTrue(outbox.all().isEmpty())
    }

    @Test
    fun alVolverLaRed_seEnvia_yRecargaMisSolicitudes() = runTest {
        api.handler = { noConnection() }
        repository.requestVehicle(vocho, "Visita")

        api.handler = { respondJson("{}", HttpStatusCode.Created) }
        val result = syncer.syncPending()

        assertEquals(AppResult.Success(Unit), result)
        assertTrue(outbox.all().isEmpty())
        assertEquals(1, refreshesAfterSend)
        assertEquals("POST solicitudes-reserva", api.requests.last())
    }

    @Test
    fun rechazo409_quedaComoNoSePudoEnviar_yNoSeReenviaSola() = runTest {
        api.handler = { noConnection() }
        repository.requestVehicle(vocho, "Visita")
        val requestsBefore = api.requests.size

        api.handler = { respondProblem(HttpStatusCode.Conflict, "Ya tienes una solicitud pendiente para este carro") }
        syncer.syncPending()
        syncer.syncPending()

        assertEquals(requestsBefore + 1, api.requests.size, "Un 4xx no se reenvía en automático")
        val mine = repository.observeMine().first().single()
        assertEquals(ReservationStatus.SEND_FAILED, mine.status)
        assertEquals("Ya tienes una solicitud pendiente para este carro", mine.resolutionReason)
        assertEquals(0, refreshesAfterSend)
    }

    @Test
    fun sinRedOtraVez_sigueEnCola_yPideReintentar() = runTest {
        api.handler = { noConnection() }
        repository.requestVehicle(vocho, "Visita")

        val result = syncer.syncPending()

        assertEquals(AppResult.Failure(AppError.NoConnection), result)
        assertEquals(1, outbox.all().size)
        assertEquals(2, scheduler.whenOnlineCalls)
    }

    /** solicitudReservaId que se mandó en cada POST, en orden. */
    private val sentIds = mutableListOf<String?>()

    private fun recordId(body: Any) {
        val text = (body as? TextContent)?.text ?: return
        sentIds += Regex("\"solicitudReservaId\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)
    }

    @Test
    fun laColaReenviaConElMismoUuidQueSeMandoAlPrincipio() = runTest {
        // FR-08: si la respuesta se perdió, la API reconoce el reenvío y regresa la misma solicitud
        api.handler = { request -> recordId(request.body); noConnection() }
        repository.requestVehicle(vocho, "Visita")

        api.handler = { request -> recordId(request.body); respondJson("{}", HttpStatusCode.Created) }
        syncer.syncPending()

        assertEquals(2, sentIds.size)
        val id = assertNotNull(sentIds.first())
        assertEquals(id, sentIds.last())
        assertTrue(outbox.all().isEmpty())
    }

    @Test
    fun solicitudPendiente409_loQuePidioYaExiste_saleDeLaCola() = runTest {
        api.handler = { noConnection() }
        repository.requestVehicle(vocho, "Visita")

        api.handler = {
            respondProblem(
                HttpStatusCode.Conflict,
                "Ya tienes una solicitud pendiente para este carro",
                "SOLICITUD_PENDIENTE",
                "solicitudReservaId" to "r-9",
            )
        }
        syncer.syncPending()

        assertTrue(outbox.all().isEmpty())
        assertEquals(1, refreshesAfterSend)
    }

    @Test
    fun modificadoPorOtro409_esTemporal_sigueEnColaSinError() = runTest {
        api.handler = { noConnection() }
        repository.requestVehicle(vocho, "Visita")

        api.handler = { respondProblem(HttpStatusCode.Conflict, "Otro usuario la modificó", "MODIFICADO_POR_OTRO") }
        syncer.syncPending()

        val pending = outbox.all().single()
        assertEquals(null, pending.errorCode)
        assertEquals(ReservationStatus.NOT_SENT, repository.observeMine().first().single().status)
    }
}
