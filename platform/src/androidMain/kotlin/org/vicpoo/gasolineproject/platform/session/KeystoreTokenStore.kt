package org.vicpoo.gasolineproject.platform.session

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.vicpoo.gasolineproject.domain.common.AppLog
import org.vicpoo.gasolineproject.domain.common.KeyValueStore
import org.vicpoo.gasolineproject.domain.session.AuthTokens
import org.vicpoo.gasolineproject.domain.session.TokenStore
import org.vicpoo.gasolineproject.domain.session.TokenStoreUnavailableException
import org.vicpoo.gasolineproject.platform.security.KeystoreErrors

/**
 * Android: los tokens se cifran con AES-256-GCM usando una llave que vive en el Android Keystore
 * (hardware seguro cuando el teléfono lo tiene; la llave nunca sale del Keystore).
 * En el DataStore (a través de [KeyValueStore], que pone data) solo queda el texto cifrado
 * (IV + datos + etiqueta GCM) en Base64. Misma clave, llave y formato que cuando vivía en data:
 * al actualizar la app la sesión sigue abierta.
 *
 * No se usa EncryptedSharedPreferences (androidx.security-crypto está deprecado).
 *
 * Al leer se distingue por qué no se pudo descifrar (FR-07, ver [KeystoreErrors]):
 * - Perdidos para siempre (respaldo restaurado en otro teléfono, llave invalidada, dato dañado): se borran,
 *   se avisa con [onTokensLost] para cerrar la sesión local (la app regresa al login y conserva los datos
 *   del teléfono) y se regresa null. Antes la sesión se quedaba abierta sin tokens ("zombi").
 * - Error temporal del Keystore: se reintenta [READ_ATTEMPTS] veces; si sigue, se lanza
 *   [TokenStoreUnavailableException] SIN borrar nada (antes se borraban los tokens por un fallo pasajero).
 */
class KeystoreTokenStore(
    private val store: KeyValueStore,
    private val json: Json,
    /** Los tokens se perdieron para siempre: cierra la sesión local (no borra los datos del teléfono). */
    private val onTokensLost: suspend () -> Unit = {},
) : TokenStore {

    private val encryptedKey = "auth_tokens_enc"

    override suspend fun read(): AuthTokens? = withContext(Dispatchers.IO) {
        val encoded = store.get(encryptedKey) ?: return@withContext null
        var lastError: Exception? = null
        for (attempt in 0 until READ_ATTEMPTS) {
            if (attempt > 0) delay(RETRY_DELAY_MS * attempt)
            try {
                return@withContext json.decodeFromString(AuthTokens.serializer(), decrypt(encoded))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (KeystoreErrors.isPermanent(e)) {
                    AppLog.e(LOG_TAG, "Los tokens de la sesión ya no se pueden descifrar; se pide iniciar sesión", e)
                    store.remove(encryptedKey)
                    onTokensLost()
                    return@withContext null
                }
                lastError = e
            }
        }
        AppLog.w(LOG_TAG, "El Keystore no respondió al leer los tokens; se conservan y se reintenta después", lastError)
        throw TokenStoreUnavailableException(lastError)
    }

    override suspend fun write(tokens: AuthTokens) = withContext(Dispatchers.IO) {
        val encrypted = encrypt(json.encodeToString(AuthTokens.serializer(), tokens))
        store.put(encryptedKey, encrypted)
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        store.remove(encryptedKey)
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plainText.encodeToByteArray())
        return Base64.encodeToString(iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        require(data.size > IV_SIZE) { "Token cifrado inválido" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_SIZE_BITS, data, 0, IV_SIZE))
        return cipher.doFinal(data, IV_SIZE, data.size - IV_SIZE).decodeToString()
    }

    /**
     * La llave del Keystore (la crea la primera vez). Con candado: una lectura y una escritura al mismo
     * tiempo en una instalación sin llave podían crear dos llaves y dejar los tokens cifrados con la que se
     * reemplazó (FR-07).
     */
    private fun secretKey(): SecretKey = synchronized(KEY_LOCK) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .build(),
        )
        generator.generateKey()
    }

    private companion object {
        const val LOG_TAG = "Sesion"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "gasoline_auth_tokens_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_SIZE_BITS = 256
        const val IV_SIZE = 12
        const val TAG_SIZE_BITS = 128
        const val READ_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 150L
        val KEY_LOCK = Any()
    }
}
