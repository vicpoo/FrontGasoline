package org.vicpoo.gasolineproject.data.network

import org.vicpoo.gasolineproject.domain.common.AppError
import org.vicpoo.gasolineproject.domain.common.httpCode
import org.vicpoo.gasolineproject.domain.sync.SyncRejection

/**
 * Códigos estables de la extensión "codigo" que trae TODO error de APIGasoline (ProblemDetails).
 * La app decide qué hacer con el código, nunca leyendo el texto del mensaje (puede cambiar).
 * En la API viven en CodigosError y CodigosConflicto; aquí solo los que la app interpreta.
 */
internal object ProblemCodes {
    /** 400: el cuerpo no pasó la validación automática (campo obligatorio, rango, JSON inválido...). */
    const val VALIDATION = "VALIDACION"

    /** 409: otra petición modificó el mismo registro al mismo tiempo. Es temporal: se reintenta. */
    const val MODIFIED_BY_OTHER = "MODIFICADO_POR_OTRO"

    /** 409 al registrar un viaje: el carro ya tiene otro viaje abierto (trae viajeId, empleadoOperadorId, fechaInicio). */
    const val TRIP_IN_PROGRESS = "VIAJE_EN_CURSO"

    /** 409 al finalizar o interrumpir: el viaje ya estaba cerrado de otra forma (trae estado). */
    const val TRIP_ALREADY_CLOSED = "VIAJE_YA_CERRADO"

    /** 409 al pausar o reanudar: el viaje ya no está en curso (lo cerró un supervisor). Trae estado. */
    const val TRIP_NOT_IN_PROGRESS = "VIAJE_NO_EN_CURSO"

    /** 409 al pausar: ya hay una pausa abierta (la llamada anterior sí llegó). */
    const val ALREADY_PAUSED = "YA_EN_PAUSA"

    /** 409 al reanudar: el viaje no está en pausa (ya se había reanudado). */
    const val NOT_PAUSED = "NO_EN_PAUSA"

    /** 409 al crear una solicitud: el empleado ya tiene una pendiente para ese carro (trae solicitudReservaId). */
    const val PENDING_REQUEST = "SOLICITUD_PENDIENTE"

    /** 409 al editar un carro: otro celular guardó un cambio más reciente. */
    const val NEWER_CHANGE = "CAMBIO_MAS_RECIENTE"

    /**
     * 401 de /auth/refresh: llegó el refresh token anterior dentro de la gracia, pero la API no pudo volver a
     * entregar el vigente. Solo se conserva la sesión si el teléfono ya tiene un refresh más reciente.
     */
    const val SESSION_ALREADY_RENEWED = "SESION_YA_RENOVADA"
}

/** Extensión "codigo" del error de la API (null si no es un error HTTP o no la trae). */
internal fun AppError.problemCode(): String? = (this as? AppError.Server)?.problemCode

internal fun AppError.hasProblemCode(code: String): Boolean = problemCode() == code

/**
 * Rechazo definitivo de un registro: un 4xx que daría lo mismo si se reenvía (ver [SyncRejection]).
 * Excepción: 409 MODIFICADO_POR_OTRO solo chocó con otra petición al mismo tiempo; se reintenta.
 */
internal fun AppError.isPermanentRejection(): Boolean =
    SyncRejection.isPermanent(httpCode()) && !hasProblemCode(ProblemCodes.MODIFIED_BY_OTHER)
