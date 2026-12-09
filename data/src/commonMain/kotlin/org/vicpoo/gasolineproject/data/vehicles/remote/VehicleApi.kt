package org.vicpoo.gasolineproject.data.vehicles.remote

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import org.vicpoo.gasolineproject.data.network.API_MAX_PAGE_SIZE
import org.vicpoo.gasolineproject.data.network.ApiRoutes
import org.vicpoo.gasolineproject.data.network.PageDto
import org.vicpoo.gasolineproject.data.network.toPage
import org.vicpoo.gasolineproject.data.network.singleFileMultipart

/** CarroDto de APIGasoline (GET /api/carros). Ids Guid -> String; decimal -> Double; enums en camelCase. */
@Serializable
data class CarroDto(
    val carroId: String,
    val empresaId: String,
    val marca: String,
    val modelo: String,
    val anio: Int? = null,
    val color: String? = null,
    val placas: String,
    val fotoVehiculoUrl: String? = null,
    val capacidadTanque: Double? = null,
    val kilometrajeActual: Double = 0.0,
    /** "disponible" | "ocupado" | "enMantenimiento" */
    val estado: String? = null,
    /** "carro" | "moto" | "camioneta" | "camion" (null si la API aún no tiene la columna) */
    val tipoVehiculo: String? = null,
    val dadoDeBaja: Boolean = false,
)

/** CreateCarroRequest / UpdateCarroRequest (Update ignora "estado"). */
@Serializable
data class CarroRequestDto(
    val empresaId: String,
    val marca: String,
    val modelo: String,
    val anio: Int?,
    val color: String?,
    val placas: String,
    val capacidadTanque: Double?,
    val kilometrajeActual: Double,
    /** "carro" | "moto" | "camioneta" | "camion" */
    val tipoVehiculo: String,
    /**
     * Cuándo se hizo el cambio en el teléfono (hora local con zona). La API solo lo aplica si es más
     * reciente que el último cambio guardado del carro; si no, responde 409 CAMBIO_MAS_RECIENTE.
     */
    val fechaEdicion: String? = null,
    /**
     * Solo al crear (FR-08): el UUID que generó el teléfono. Si la respuesta se pierde y se reenvía, la API
     * regresa el mismo carro en lugar de responder "ya existe un carro con esas placas". Null = no se manda.
     */
    val carroId: String? = null,
)

/** Fuente remota de vehículos (CarrosController). */
interface VehicleApi {
    suspend fun getAll(companyId: String?): List<CarroDto>
    suspend fun get(id: String): CarroDto
    suspend fun create(request: CarroRequestDto): CarroDto
    suspend fun update(id: String, request: CarroRequestDto): CarroDto
    suspend fun delete(id: String)
    suspend fun uploadPhoto(id: String, bytes: ByteArray, fileName: String, mimeType: String): CarroDto
    suspend fun deletePhoto(id: String)
}

class KtorVehicleApi(private val client: HttpClient) : VehicleApi {

    /**
     * Los empleados solo ven los carros de su empresa (?empresaId=...).
     * La API pagina (50 por defecto): la flota es un catálogo que se busca y se ordena en el teléfono,
     * así que se piden TODAS las páginas (de 200 en 200) para que no falte ningún carro.
     */
    override suspend fun getAll(companyId: String?): List<CarroDto> {
        val all = mutableListOf<CarroDto>()
        var page = 1
        while (true) {
            val result: PageDto<CarroDto> = client.get(ApiRoutes.VEHICLES) {
                if (companyId != null) parameter("empresaId", companyId)
                parameter("pagina", page)
                parameter("tamanoPagina", API_MAX_PAGE_SIZE)
            }.toPage()
            all += result.items
            val total = result.total
            val done = if (total != null) all.size >= total else result.items.size < API_MAX_PAGE_SIZE
            if (done || result.items.isEmpty()) return all
            page++
        }
    }

    override suspend fun get(id: String): CarroDto = client.get(ApiRoutes.vehicle(id)).body()

    override suspend fun create(request: CarroRequestDto): CarroDto =
        client.post(ApiRoutes.VEHICLES) {
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body()

    override suspend fun update(id: String, request: CarroRequestDto): CarroDto =
        client.put(ApiRoutes.vehicle(id)) {
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body()

    override suspend fun delete(id: String) {
        client.delete(ApiRoutes.vehicle(id))
    }

    /** PUT /api/carros/{id}/foto (multipart, campo "archivo": jpg, png o webp, máx. 5 MB). */
    override suspend fun uploadPhoto(id: String, bytes: ByteArray, fileName: String, mimeType: String): CarroDto =
        client.put(ApiRoutes.vehiclePhoto(id)) {
            setBody(singleFileMultipart(bytes, fileName, mimeType))
        }.body()

    override suspend fun deletePhoto(id: String) {
        client.delete(ApiRoutes.vehiclePhoto(id))
    }
}
