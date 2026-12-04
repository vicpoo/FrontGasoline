package org.vicpoo.gasolineproject.domain.session

import kotlinx.coroutines.test.runTest
import org.vicpoo.gasolineproject.testing.FlakyTokenStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** FR-07: un fallo temporal del Keystore no se queda guardado en memoria como "sin tokens". */
class CachedTokenStoreTest {

    private val tokens = AuthTokens(
        accessToken = "jwt",
        accessExpiresAtUtc = "2026-11-06T12:15:00Z",
        refreshToken = "refresh",
        refreshExpiresAtUtc = "2026-12-06T12:00:00Z",
    )

    @Test
    fun siElAlmacenNoResponde_laSiguienteLecturaVuelveAIntentar() = runTest {
        val flaky = FlakyTokenStore(tokens, failures = 1)
        val cached = CachedTokenStore(flaky)

        assertFailsWith<TokenStoreUnavailableException> { cached.read() }

        assertEquals(tokens, cached.read())
        assertEquals(tokens, cached.read())
        assertEquals(2, flaky.reads, "Después de leer bien, ya se usa la copia en memoria")
    }
}
