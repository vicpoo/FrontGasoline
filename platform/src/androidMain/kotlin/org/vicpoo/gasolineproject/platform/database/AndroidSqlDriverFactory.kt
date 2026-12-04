package org.vicpoo.gasolineproject.platform.database

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.vicpoo.gasolineproject.domain.common.AppLogger
import org.vicpoo.gasolineproject.domain.common.e
import org.vicpoo.gasolineproject.domain.common.w
import org.vicpoo.gasolineproject.domain.database.SqlDriverFactory
import java.io.File

/**
 * Android: la base local se cifra completa con SQLCipher (AES-256). La contraseña la guarda
 * [DatabasePassphraseStore], cifrada con una llave del Android Keystore.
 *
 * La base guarda lo que todavía no llega al servidor (viajes, ruta GPS, recargas, cola de solicitudes),
 * así que NUNCA se borra por un error que se puede recuperar (FR-05):
 * - El Keystore no responde (error temporal): se reintenta [MAX_ATTEMPTS] veces. Si sigue fallando, la app
 *   no arranca esta vez, pero los datos quedan intactos para la siguiente.
 * - La llave se perdió para siempre, o el archivo de la base está dañado: se APARTA (se renombra a
 *   "<base>.apartada-<hora>", junto con su archivo de llave) y se crea una base vacía. Queda un ERROR en la
 *   bitácora. Se guardan las [MAX_ASIDE_COPIES] copias más recientes.
 * - La base no abre por otra causa (una migración que falla, disco lleno, base bloqueada): se reintenta y,
 *   si sigue, se aparta igual para que la app se pueda usar.
 */
class AndroidSqlDriverFactory internal constructor(
    private val context: Context,
    private val logger: AppLogger,
    private val passphrases: DatabasePassphraseStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = Thread::sleep,
) : SqlDriverFactory {

    constructor(context: Context, logger: AppLogger) : this(
        context = context,
        logger = logger,
        passphrases = DatabasePassphraseStore(File(context.noBackupFilesDir, KEY_FILE_NAME)),
    )

    override fun create(name: String, schema: SqlSchema<QueryResult.Value<Unit>>): SqlDriver {
        loadSqlCipher()
        var lastError: Throwable? = null
        var keystoreUnavailable = false

        for (attempt in 0 until MAX_ATTEMPTS) {
            if (attempt > 0) {
                logger.w(TAG, "La base local no abrió (intento $attempt de $MAX_ATTEMPTS); se reintenta", lastError)
                sleep(RETRY_DELAYS_MS[attempt - 1])
            }
            when (val stored = passphrases.load()) {
                PassphraseRead.Missing -> {
                    // Primera vez. Una base sin su archivo de llave no se puede abrir: se aparta (no se borra)
                    if (databaseFile(name).exists()) setAside(name, "La base local no tiene su archivo de llave", null)
                    return openNew(name, schema)
                }
                is PassphraseRead.Lost -> {
                    setAside(name, "La llave de la base local ya no se puede descifrar", stored.cause)
                    return openNew(name, schema)
                }
                is PassphraseRead.Unavailable -> {
                    keystoreUnavailable = true
                    lastError = stored.cause
                }
                is PassphraseRead.Found -> try {
                    return open(name, schema, stored.passphrase)
                } catch (error: Exception) {
                    if (error.isNotADatabase()) {
                        // La llave sí se leyó: el archivo de la base es el que está dañado. Se conserva la llave
                        // (la copia apartada sigue abriendo con ella) y se crea la base nueva con la misma.
                        setAside(name, "La base local no abre con su llave (archivo dañado)", error, moveKey = false)
                        return open(name, schema, stored.passphrase)
                    }
                    keystoreUnavailable = false
                    lastError = error
                }
            }
        }

        if (keystoreUnavailable) {
            // Sin llave no se puede abrir NI crear una base; borrar o apartar aquí perdería datos sin necesidad
            logger.e(TAG, "El Keystore no respondió después de $MAX_ATTEMPTS intentos; la base se conserva", lastError)
            throw IllegalStateException("No se pudo leer la llave de la base local", lastError)
        }
        setAside(name, "La base local no abrió después de $MAX_ATTEMPTS intentos", lastError)
        return openNew(name, schema)
    }

    private fun openNew(name: String, schema: SqlSchema<QueryResult.Value<Unit>>): SqlDriver =
        open(name, schema, passphrases.createNew())

    /** Abre de verdad (AndroidSqliteDriver abre hasta la primera consulta) para detectar aquí una llave incorrecta. */
    private fun open(name: String, schema: SqlSchema<QueryResult.Value<Unit>>, passphrase: ByteArray): SqlDriver {
        val driver = AndroidSqliteDriver(
            schema = schema,
            context = context,
            name = name,
            factory = SupportOpenHelperFactory(rawKey(passphrase)),
        )
        try {
            driver.executeQuery(null, "SELECT count(*) FROM sqlite_master", { QueryResult.Value(it.next().value) }, 0)
            return driver
        } catch (error: Exception) {
            driver.close()
            throw error
        }
    }

    private fun databaseFile(name: String): File = context.getDatabasePath(name)

    /**
     * Aparta la base (y sus archivos -wal, -shm, -journal) renombrándola a "<base>.apartada-<hora>". Con
     * [moveKey] también aparta su archivo de llave, que la sigue abriendo mientras exista la llave del Keystore.
     * Si renombrar falla (casi imposible), se borra como último recurso: sin eso la app no podría abrir.
     */
    private fun setAside(name: String, reason: String, cause: Throwable?, moveKey: Boolean = true) {
        val suffix = "$ASIDE_MARK${nowMillis()}"
        val database = databaseFile(name)
        val moved = DATABASE_FILE_SUFFIXES
            .map { File(database.path + it) }
            .filter { it.exists() }
            .map { it.renameTo(File(it.path + suffix)) }
            .all { it }
        if (!moved) context.deleteDatabase(name)
        if (moveKey && !passphrases.moveFileTo(File(passphrases.file.path + suffix))) passphrases.file.delete()

        val where = if (moved) "se apartó como ${database.name}$suffix" else "no se pudo apartar y se borró"
        logger.e(TAG, "$reason: $where y se crea una base vacía", cause)

        removeOldAsideCopies(database.parentFile, database.name)
        removeOldAsideCopies(passphrases.file.parentFile, passphrases.file.name)
    }

    /** Deja solo las [MAX_ASIDE_COPIES] copias apartadas más recientes (no llenar el teléfono). */
    private fun removeOldAsideCopies(directory: File?, baseName: String) {
        val copies = directory?.listFiles { file -> file.name.startsWith(baseName) && ASIDE_MARK in file.name }.orEmpty()
        val keep = copies.mapNotNull { it.asideStamp() }.distinct().sortedDescending().take(MAX_ASIDE_COPIES).toSet()
        copies.filter { it.asideStamp() !in keep }.forEach { it.delete() }
    }

    private fun File.asideStamp(): Long? = name.substringAfterLast(ASIDE_MARK).toLongOrNull()

    /** SQLCipher con una llave que no corresponde, o un archivo que no es una base: "file is not a database". */
    private fun Throwable.isNotADatabase(): Boolean =
        generateSequence(this) { it.cause }.take(MAX_CAUSES).any {
            it is SQLiteDatabaseCorruptException || it.message?.contains("not a database", ignoreCase = true) == true
        }

    internal companion object {
        const val KEY_FILE_NAME = "local_db.key"
        const val ASIDE_MARK = ".apartada-"
        const val MAX_ASIDE_COPIES = 2
        private const val TAG = "BaseLocal"
        private const val MAX_ATTEMPTS = 3
        private val RETRY_DELAYS_MS = longArrayOf(150, 400)
        private const val MAX_CAUSES = 8
        private val DATABASE_FILE_SUFFIXES = listOf("", "-wal", "-shm", "-journal")

        @Volatile
        private var sqlCipherLoaded = false

        private fun loadSqlCipher() {
            if (sqlCipherLoaded) return
            synchronized(this) {
                if (!sqlCipherLoaded) {
                    System.loadLibrary("sqlcipher")
                    sqlCipherLoaded = true
                }
            }
        }

        /**
         * Llave "cruda" para SQLCipher: x'<64 hex>'. Con este formato SQLCipher usa los 32 bytes tal
         * cual y se salta la derivación PBKDF2 (≈ 256 000 vueltas): la contraseña ya es aleatoria,
         * así que derivarla no agrega seguridad y abrir la base tardaría mucho más.
         */
        fun rawKey(passphrase: ByteArray): ByteArray =
            ("x'" + passphrase.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } + "'").encodeToByteArray()
    }
}
