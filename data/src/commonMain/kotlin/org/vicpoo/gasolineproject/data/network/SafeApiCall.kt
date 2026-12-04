package org.vicpoo.gasolineproject.data.network

import io.ktor.client.plugins.ResponseException
import io.ktor.serialization.ContentConvertException
import kotlinx.io.IOException
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.vicpoo.gasolineproject.domain.common.AppError
import org.vicpoo.gasolineproject.domain.common.AppLog
import org.vicpoo.gasolineproject.domain.common.AppResult
import org.vicpoo.gasolineproject.domain.sync.isTemporaryHttpStatus
import org.vicpoo.gasolineproject.domain.sync.recordTemporarySyncFailure

/**
 * ProblemDetails de APIGasoline (RespuestaProblema): { status, title, detail, codigo } en TODOS los errores
 * (ver [ProblemCodes]) y, en algunos 409, datos para decidir qué hacer, como { viajeId, empleadoOperadorId,
 * fechaInicio } de VIAJE_EN_CURSO o { estado } de VIAJE_YA_CERRADO.
 */
private class ParsedProblem(val message: String?, val code: String?, val data: Map<String, String>)

/** Campos estándar del ProblemDetails: todo lo demás se guarda en [ParsedProblem.data]. */
private val STANDARD_PROBLEM_KEYS = setOf("type", "title", "status", "detail", "instance", "message", "codigo", "traceId", "errors")

private fun parseProblem(body: String): ParsedProblem {
    val obj = errorJson.parseToJsonElement(body).jsonObject
    fun text(key: String): String? = (obj[key] as? JsonPrimitive)?.contentOrNull
    val data = obj
        .filterKeys { it !in STANDARD_PROBLEM_KEYS }
        .mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }
        .toMap()
    return ParsedProblem(
        message = text("detail") ?: text("message") ?: text("title"),
        code = text("codigo"),
        data = data,
    )
}

private val errorJson = Json { ignoreUnknownKeys = true; isLenient = true }

/**
 * Ejecuta una llamada a la API y convierte cualquier excepción en AppResult.Failure.
 * Así los repositorios y ViewModels nunca manejan excepciones de Ktor.
 */
suspend fun <T> safeApiCall(block: suspend () -> T): AppResult<T> =
    try {
        AppResult.Success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: ResponseException) {
        val status = e.response.status.value
        // Solo método, ruta y código: sin parámetros, encabezados ni cuerpo (pueden traer datos personales)
        val request = e.response.call.request
        AppLog.w(LOG_TAG, "HTTP $status ${request.method.value} ${request.url.encodedPath}")
        // Si es una vuelta de sincronización en segundo plano, se vuelve a programar con backoff
        if (isTemporaryHttpStatus(status)) recordTemporarySyncFailure(e.response.retryAfterMillis())
        val problem = runCatching { parseProblem(e.response.bodyAsText()) }.getOrNull()
        val serverMessage = problem?.message
        AppResult.Failure(
            when (status) {
                401 -> AppError.Unauthorized
                403 -> AppError.Forbidden(serverMessage)
                404 -> AppError.NotFound
                else -> AppError.Server(status, serverMessage, problem?.code, problem?.data.orEmpty())
            },
        )
    } catch (e: SerializationException) {
        logApiError(e)
        AppResult.Failure(AppError.Unknown(e))
    } catch (e: ContentConvertException) {
        // La respuesta llegó pero no se pudo leer (el JSON no coincide con el DTO): NO es falta de red
        logApiError(e)
        AppResult.Failure(AppError.Unknown(e))
    } catch (e: IOException) {
        // Timeout, sin red, DNS, conexión rechazada o cortada...
        logApiError(e)
        AppResult.Failure(AppError.NoConnection)
    } catch (e: Exception) {
        // Cualquier otro error del lado de la app: antes se mostraba como "sin conexión" y confundía
        logApiError(e)
        AppResult.Failure(AppError.Unknown(e))
    }

/**
 * "codigo" del ProblemDetails de una respuesta de error, para quien maneja la [ResponseException] sin
 * pasar por [safeApiCall] (la renovación de la sesión). null si no lo trae o el cuerpo no se puede leer.
 */
internal suspend fun ResponseException.problemCode(): String? =
    try {
        parseProblem(response.bodyAsText()).code
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

/** Deja la causa real en la bitácora (Logcat: filtra por "Gasoline/API") para poder diagnosticar. */
private fun logApiError(e: Throwable) {
    AppLog.w(LOG_TAG, "${e::class.simpleName}: ${e.message}")
}

private const val LOG_TAG = "API"

/** Retry-After en segundos ("120"). La forma con fecha HTTP no se usa en la API, se ignora. */
internal fun HttpResponse.retryAfterMillis(): Long? =
    headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.takeIf { it >= 0 }?.times(1_000)
