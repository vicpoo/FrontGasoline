package org.vicpoo.gasolineproject.platform.security

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException

/**
 * Distingue por qué no se pudo descifrar algo protegido con una llave del Android Keystore (FR-05, FR-07):
 *
 * - PERMANENTE: el dato ya no se va a poder leer nunca. La llave se invalidó o no se puede recuperar,
 *   el texto cifrado no corresponde a la llave (dato dañado, o un respaldo restaurado en otro teléfono)
 *   o el contenido no tiene el formato esperado. Solo en estos casos se descarta el dato.
 * - TEMPORAL: cualquier otra cosa (KeyStoreException, ProviderException, el servicio del Keystore ocupado
 *   o reiniciándose, un error de E/S...). El dato se conserva y se vuelve a intentar.
 *
 * Ante la duda, TEMPORAL: un error temporal tratado como permanente borra datos; al revés solo se reintenta.
 */
internal object KeystoreErrors {

    fun isPermanent(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(MAX_CAUSES).any { cause ->
            cause is KeyPermanentlyInvalidatedException ||
                cause is UnrecoverableKeyException ||
                // GCM no pudo comprobar la etiqueta: el dato está dañado o se cifró con otra llave
                cause is AEADBadTagException ||
                // Base64 inválido, tamaño imposible o JSON que no es el esperado (SerializationException también lo es)
                cause is IllegalArgumentException
        }

    private const val MAX_CAUSES = 8
}
