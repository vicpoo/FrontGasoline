package org.vicpoo.gasolineproject.data.network

private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/**
 * Offline-first: el registro viaja a la API con el UUID que generó el teléfono (viajeId, cargaCombustibleId,
 * carroId, solicitudReservaId). Si la respuesta se pierde y se reenvía, la API regresa el mismo registro en
 * lugar de duplicarlo o responder un conflicto.
 *
 * El id local como UUID para la API. Si por algo no es un UUID válido no se manda (la API genera uno propio).
 */
internal fun String.asUuidOrNull(): String? =
    takeIf { UUID_REGEX.matches(it) && it != "00000000-0000-0000-0000-000000000000" }
