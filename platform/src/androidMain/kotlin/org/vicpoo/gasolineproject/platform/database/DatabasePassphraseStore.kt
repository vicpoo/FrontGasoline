package org.vicpoo.gasolineproject.platform.database

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.vicpoo.gasolineproject.platform.security.KeystoreErrors
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Resultado de leer la contraseña de la base local (FR-05: no es lo mismo "perdida" que "no se pudo leer ahora"). */
internal sealed interface PassphraseRead {
    /** No hay archivo de llave (primera vez que se abre la app, o se borró). */
    data object Missing : PassphraseRead

    data class Found(val passphrase: ByteArray) : PassphraseRead {
        override fun equals(other: Any?) = other is Found && passphrase.contentEquals(other.passphrase)
        override fun hashCode() = passphrase.contentHashCode()
    }

    /**
     * Ya no se puede descifrar NUNCA: la llave del Keystore no existe o se invalidó, o el archivo está dañado.
     * (Si la llave se invalidó, [DatabasePassphraseStore.createNew] la cambia por una nueva.)
     */
    data class Lost(val cause: Throwable) : PassphraseRead

    /** El Keystore o el archivo no respondieron ahora (error temporal): se reintenta, no se borra nada. */
    data class Unavailable(val cause: Throwable) : PassphraseRead
}

/**
 * Contraseña de la base local (32 bytes al azar), guardada en [file] cifrada con AES-256-GCM usando
 * una llave del Android Keystore ([keyAlias]). La llave nunca sale del Keystore; en el archivo solo
 * queda IV + texto cifrado + etiqueta GCM.
 *
 * El archivo va en noBackupFilesDir: si alguien copia la base a otro teléfono, sin esta llave no abre.
 */
internal class DatabasePassphraseStore(
    val file: File,
    private val keyAlias: String = KEY_ALIAS,
) {
    fun exists(): Boolean = file.exists()

    /** La contraseña guardada, distinguiendo si se perdió para siempre o solo no se pudo leer ahora. */
    fun load(): PassphraseRead {
        if (!file.exists()) return PassphraseRead.Missing
        val data = try {
            file.readBytes()
        } catch (error: Exception) {
            return PassphraseRead.Unavailable(error)
        }
        if (data.size <= IV_SIZE) return PassphraseRead.Lost(IllegalStateException("Archivo de llave inválido"))
        return try {
            val key = existingKey() ?: return PassphraseRead.Lost(IllegalStateException("La llave del Keystore ya no existe"))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_SIZE_BITS, data, 0, IV_SIZE))
            PassphraseRead.Found(cipher.doFinal(data, IV_SIZE, data.size - IV_SIZE))
        } catch (error: Exception) {
            if (KeystoreErrors.isPermanent(error)) PassphraseRead.Lost(error) else PassphraseRead.Unavailable(error)
        }
    }

    /** La contraseña guardada, o null si no hay o no se pudo leer (pruebas y diagnóstico). */
    fun read(): ByteArray? = (load() as? PassphraseRead.Found)?.passphrase

    /**
     * Genera una contraseña nueva, la guarda cifrada (escritura atómica) y la regresa. Reusa la llave del
     * Keystore si existe (así una base apartada con [moveFileTo] todavía se puede abrir con su archivo de
     * llave); si esa llave ya no sirve para cifrar, la cambia por una nueva.
     */
    fun createNew(): ByteArray {
        val passphrase = ByteArray(PASSPHRASE_SIZE).also { SecureRandom().nextBytes(it) }
        val encrypted = try {
            encrypt(passphrase, existingKey() ?: generateKey())
        } catch (error: Exception) {
            if (!KeystoreErrors.isPermanent(error)) throw error
            deleteKey()
            encrypt(passphrase, generateKey())
        }

        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeBytes(encrypted)
        if (!temp.renameTo(file)) {
            file.delete()
            check(temp.renameTo(file)) { "No se pudo guardar la llave de la base local" }
        }
        return passphrase
    }

    /** Aparta el archivo de llave (junto a una base apartada) sin tocar la llave del Keystore. */
    fun moveFileTo(target: File): Boolean = !file.exists() || file.renameTo(target)

    /** Borra el archivo y la llave del Keystore (la siguiente contraseña usa una llave nueva). */
    fun delete() {
        file.delete()
        File(file.path + ".tmp").delete()
        deleteKey()
    }

    /** Borra solo la llave del Keystore (cuando se invalidó). */
    fun deleteKey() {
        runCatching { keyStore().deleteEntry(keyAlias) }
    }

    private fun encrypt(passphrase: ByteArray, key: SecretKey): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(passphrase)
    }

    private fun existingKey(): SecretKey? =
        (keyStore().getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.secretKey

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .build(),
        )
        return generator.generateKey()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        const val KEY_ALIAS = "gasoline_local_db_v1"
        const val PASSPHRASE_SIZE = 32
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val IV_SIZE = 12
        private const val TAG_SIZE_BITS = 128
    }
}
