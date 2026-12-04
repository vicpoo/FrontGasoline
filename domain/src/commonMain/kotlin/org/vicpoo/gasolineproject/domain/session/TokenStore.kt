package org.vicpoo.gasolineproject.domain.session

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Almacenamiento SEGURO de los tokens (cada plataforma pone el suyo en el platformModule):
 * - Android: [AuthTokens] cifrados con AES-256-GCM con una llave del Android Keystore (no se puede extraer).
 * - iOS: Keychain, solo en este dispositivo (no viaja en respaldos de iCloud).
 *
 * [read] distingue dos fallos (FR-07):
 * - Los tokens se perdieron para siempre (llave perdida tras restaurar un respaldo, datos dañados):
 *   regresa null y la app pide iniciar sesión.
 * - El almacén no respondió AHORA (Keystore ocupado o reiniciándose): lanza [TokenStoreUnavailableException].
 *   Los tokens se conservan y la operación se reintenta después; NO se cierra la sesión.
 */
interface TokenStore {
    suspend fun read(): AuthTokens?
    suspend fun write(tokens: AuthTokens)
    suspend fun clear()
}

/** El almacén de tokens no respondió ahora (error temporal): los tokens siguen guardados, se reintenta después. */
class TokenStoreUnavailableException(cause: Throwable? = null) :
    Exception("No se pudieron leer los tokens de la sesión en este momento", cause)

/**
 * Guarda en memoria lo último leído o escrito: el cliente HTTP pide el token en CADA petición
 * y así no se descifra (Keystore / Keychain) cada vez.
 * Si la lectura lanza [TokenStoreUnavailableException] no se guarda nada: la siguiente lectura vuelve a
 * intentar (antes se guardaba el null y la app quedaba sin token hasta reiniciarla, FR-07).
 */
class CachedTokenStore(private val delegate: TokenStore) : TokenStore {
    private val mutex = Mutex()
    private var loaded = false
    private var cached: AuthTokens? = null

    override suspend fun read(): AuthTokens? = mutex.withLock {
        if (!loaded) {
            cached = delegate.read()
            loaded = true
        }
        cached
    }

    override suspend fun write(tokens: AuthTokens) = mutex.withLock {
        delegate.write(tokens)
        cached = tokens
        loaded = true
    }

    override suspend fun clear() = mutex.withLock {
        delegate.clear()
        cached = null
        loaded = true
    }
}

/** En memoria (pruebas). */
class InMemoryTokenStore(initial: AuthTokens? = null) : TokenStore {
    var tokens: AuthTokens? = initial
        private set

    override suspend fun read(): AuthTokens? = tokens
    override suspend fun write(tokens: AuthTokens) { this.tokens = tokens }
    override suspend fun clear() { tokens = null }
}
