package com.avoqado.pos.timeclock.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** Lo que se puede checar. El nombre es el que espera el SERVIDOR (`time-clock/registrar`). */
enum class TipoDeChecada { ENTRADA, SALIDA, FIN_DESCANSO }

/** `PENDIENTE`: sube sola. `REVISION`: el SERVIDOR no la aceptó y no se arregla sola; la decide una persona. */
object EstadoDeChecada {
    const val PENDIENTE = "PENDIENTE"
    const val REVISION = "REVISION"
}

/**
 * Una checada del reloj del POS guardada en el aparato (hz:45c542ef:D4). Se escribe ANTES de tocar la red y sale de aquí sólo cuando el
 * SERVIDOR la confirma o cuando una persona la descarta. La [llave] (UUID) hace que un reenvío no la registre dos veces, y la [firma] dice
 * de quién es: sube con cualquier sesión abierta, o con ninguna, siempre a su [venueId].
 */
@Entity(tableName = "checadas_pendientes", indices = [Index(value = ["llave"], unique = true)])
data class ChecadaPendienteEntity(
    /** El orden en que se tocó: así suben las de una misma persona, aunque alguien mueva el reloj. */
    @PrimaryKey(autoGenerate = true) val orden: Long = 0,
    val llave: String,
    val venueId: String,
    val staffId: String,
    val nombre: String,
    /** Un [TipoDeChecada]. */
    val tipo: String,
    /** La hora del toque en el reloj del aparato (ms). */
    val ocurrioAt: Long,
    /** El toque en el reloj que nadie mueve a mano: de qué arranque y a los cuántos ms ([edadDeLaChecada]). */
    val arranque: String? = null,
    val instanteMs: Long? = null,
    val firma: String,
    /**
     * De qué Entrada habla: su id, o la [llave] de la que todavía está en esta fila. Sin ninguno, el SERVIDOR busca la de su turno.
     * En una ENTRADA, [timeEntryId] sólo dice que su turno ya terminó ([ChecadasPendientesSql.YA_ACABO]).
     */
    val timeEntryId: String? = null,
    val llaveEntrada: String? = null,
    /** En el fin de un descanso, cuál veía la persona (su id): para lo que enseña la hoja ([turnoConLoGuardado]) y para el que acaba de empezar. */
    val descanso: String? = null,
    val nota: String? = null,
    /** La selfie (JPEG). Las lecturas de la cola la traen en null: se pide aparte al mandarla ([ChecadasPendientesDao.foto]). */
    val foto: ByteArray? = null,
    val estado: String = EstadoDeChecada.PENDIENTE,
    val intentos: Int = 0,
    val proximoIntentoEn: Long = 0,
    /** Cuándo la rechazó el SERVIDOR por primera vez; null si todavía no contesta. */
    val primerChoqueEn: Long? = null,
    val ultimoCodigo: String? = null,
    val ultimoMensaje: String? = null,
)

/** El SQL de la cola, en constantes: las pruebas corren éste mismo sobre SQLite. */
object ChecadasPendientesSql {
    /** 🔴 La de la v29, congelada (la corre `MIGRATION_28_29`): una columna nueva va en su propia migración, no aquí. */
    const val CREAR_TABLA =
        "CREATE TABLE IF NOT EXISTS `checadas_pendientes` (`orden` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `llave` TEXT NOT NULL, " +
            "`venueId` TEXT NOT NULL, `staffId` TEXT NOT NULL, `nombre` TEXT NOT NULL, `tipo` TEXT NOT NULL, `ocurrioAt` INTEGER NOT NULL, " +
            "`arranque` TEXT, `instanteMs` INTEGER, `firma` TEXT NOT NULL, `timeEntryId` TEXT, `llaveEntrada` TEXT, `descanso` TEXT, `nota` TEXT, " +
            "`foto` BLOB, `estado` TEXT NOT NULL, `intentos` INTEGER NOT NULL, `proximoIntentoEn` INTEGER NOT NULL, `primerChoqueEn` INTEGER, " +
            "`ultimoCodigo` TEXT, `ultimoMensaje` TEXT)"
    const val CREAR_INDICE =
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_checadas_pendientes_llave` ON `checadas_pendientes` (`llave`)"

    private const val SIN_FOTO =
        "SELECT orden, llave, venueId, staffId, nombre, tipo, ocurrioAt, arranque, instanteMs, firma, timeEntryId, llaveEntrada, descanso, " +
            "nota, NULL AS foto, estado, intentos, proximoIntentoEn, primerChoqueEn, ultimoCodigo, ultimoMensaje FROM checadas_pendientes "
    const val PENDIENTES_DE = SIN_FOTO + "WHERE staffId = :staffId AND estado = 'PENDIENTE' ORDER BY orden"
    const val EN_REVISION = SIN_FOTO + "WHERE venueId = :venueId AND estado = 'REVISION' ORDER BY orden"
    const val POR_LLAVE = SIN_FOTO + "WHERE llave = :llave"
    const val PERSONAS = "SELECT DISTINCT staffId FROM checadas_pendientes WHERE estado = 'PENDIENTE'"
    const val FOTO = "SELECT foto FROM checadas_pendientes WHERE llave = :llave"
    const val BORRAR = "DELETE FROM checadas_pendientes WHERE llave = :llave"
    const val APLAZAR =
        "UPDATE checadas_pendientes SET intentos = intentos + 1, proximoIntentoEn = :proximoIntentoEn, primerChoqueEn = :primerChoqueEn, " +
            "ultimoCodigo = :codigo, ultimoMensaje = :mensaje WHERE llave = :llave"
    const val MARCAR_EN_REVISION =
        "UPDATE checadas_pendientes SET estado = 'REVISION', ultimoCodigo = :codigo, ultimoMensaje = :mensaje WHERE llave = :llave"

    /** Las que hablaban de esa Entrada suben sin nombrarla: el SERVIDOR busca la del turno. */
    const val SOLTAR_ENTRADA = "UPDATE checadas_pendientes SET llaveEntrada = NULL WHERE llaveEntrada = :llave"

    /** La Entrada o Salida que esa persona tocó aquí justo antes, aunque ya esté en revisión. */
    private const val LA_DE_ANTES =
        "(SELECT e.llave FROM checadas_pendientes e WHERE e.tipo <> 'FIN_DESCANSO' AND e.staffId = checadas_pendientes.staffId AND " +
            "e.venueId = checadas_pendientes.venueId AND e.orden < checadas_pendientes.orden ORDER BY e.orden DESC LIMIT 1)"

    /**
     * El SERVIDOR por fin aceptó esa Entrada, que chocaba: la Salida que su persona tocó enseguida aquí es de ella, aunque la hoja le enseñara el
     * turno anterior, y sale ya. La de más adelante no: es de otro turno.
     */
    const val ES_DE_ELLA =
        "UPDATE checadas_pendientes SET timeEntryId = :timeEntryId, llaveEntrada = NULL, proximoIntentoEn = 0, primerChoqueEn = NULL " +
            "WHERE tipo = 'SALIDA' AND estado = 'PENDIENTE' AND :entrada = " + LA_DE_ANTES

    /** ¿Esa Salida va justo detrás de una Entrada que sigue por subir? */
    const val SIGUE_A_UNA_ENTRADA =
        "SELECT EXISTS(SELECT 1 FROM checadas_pendientes WHERE llave = :salida AND " + LA_DE_ANTES +
            " IN (SELECT k.llave FROM checadas_pendientes k WHERE k.tipo = 'ENTRADA' AND k.estado = 'PENDIENTE'))"

    /** El SERVIDOR ya tiene esa Entrada y su turno terminó. Se queda para subir su foto, pero ya no pone a trabajar a nadie. */
    const val YA_ACABO = "UPDATE checadas_pendientes SET timeEntryId = :timeEntryId WHERE llave = :llave AND tipo = 'ENTRADA'"

    const val SOLTAR_ESPERAS = "UPDATE checadas_pendientes SET proximoIntentoEn = 0 WHERE estado = 'PENDIENTE'"
    const val SOLTAR_ESPERAS_DE = "UPDATE checadas_pendientes SET proximoIntentoEn = 0 WHERE estado = 'PENDIENTE' AND staffId = :staffId"

    /** `primerChoqueEn = 0`: ya la vio una persona. Si el SERVIDOR la rechaza otra vez, regresa a revisión en ese momento, sin otras 48 h. */
    const val REINTENTAR =
        "UPDATE checadas_pendientes SET estado = 'PENDIENTE', intentos = 0, proximoIntentoEn = 0, primerChoqueEn = 0 " +
            "WHERE llave = :llave AND estado = 'REVISION'"
}

@Dao
interface ChecadasPendientesDao {
    @Insert
    suspend fun guardar(fila: ChecadaPendienteEntity): Long

    @Query(ChecadasPendientesSql.PENDIENTES_DE)
    suspend fun pendientesDe(staffId: String): List<ChecadaPendienteEntity>

    @Query(ChecadasPendientesSql.PERSONAS)
    suspend fun personasConPendientes(): List<String>

    @Query(ChecadasPendientesSql.POR_LLAVE)
    suspend fun porLlave(llave: String): ChecadaPendienteEntity?

    @Query(ChecadasPendientesSql.FOTO)
    suspend fun foto(llave: String): ByteArray?

    @Query(ChecadasPendientesSql.BORRAR)
    suspend fun borrar(llave: String): Int

    @Query(ChecadasPendientesSql.APLAZAR)
    suspend fun aplazar(llave: String, proximoIntentoEn: Long, primerChoqueEn: Long?, codigo: String?, mensaje: String?): Int

    @Query(ChecadasPendientesSql.MARCAR_EN_REVISION)
    suspend fun marcarEnRevision(llave: String, codigo: String?, mensaje: String?): Int

    @Query(ChecadasPendientesSql.SOLTAR_ENTRADA)
    suspend fun soltarEntrada(llave: String): Int

    @Query(ChecadasPendientesSql.ES_DE_ELLA)
    suspend fun esDeElla(entrada: String, timeEntryId: String): Int

    @Query(ChecadasPendientesSql.YA_ACABO)
    suspend fun yaAcabo(llave: String, timeEntryId: String): Int

    @Query(ChecadasPendientesSql.SIGUE_A_UNA_ENTRADA)
    suspend fun sigueAUnaEntrada(salida: String): Boolean

    @Query(ChecadasPendientesSql.SOLTAR_ESPERAS)
    suspend fun soltarEsperas(): Int

    @Query(ChecadasPendientesSql.SOLTAR_ESPERAS_DE)
    suspend fun soltarEsperasDe(staffId: String): Int

    @Query(ChecadasPendientesSql.REINTENTAR)
    suspend fun reintentar(llave: String): Int

    @Query(ChecadasPendientesSql.EN_REVISION)
    fun enRevision(venueId: String): Flow<List<ChecadaPendienteEntity>>

    @Transaction
    suspend fun aRevision(llave: String, codigo: String?, mensaje: String?) {
        marcarEnRevision(llave, codigo, mensaje)
        soltarEntrada(llave)
    }

    @Transaction
    suspend fun quitar(llave: String) {
        borrar(llave)
        soltarEntrada(llave)
    }
}

/** «Entrada de Ana», en «Operaciones por revisar». */
internal fun tituloDeChecada(f: ChecadaPendienteEntity): String = when (TipoDeChecada.valueOf(f.tipo)) {
    TipoDeChecada.ENTRADA -> "Entrada de ${f.nombre}"
    TipoDeChecada.SALIDA -> "Salida de ${f.nombre}"
    TipoDeChecada.FIN_DESCANSO -> "Fin de descanso de ${f.nombre}"
}

/** Por qué no entró, dicho a quien la revisa: el mensaje del SERVIDOR le habla a quien checó («Ya tienes…»). */
internal fun motivoDeChecada(codigo: String?, mensaje: String?): String = when (codigo) {
    "YA_TIENE_ENTRADA" -> "Ya tenía una entrada abierta."
    "ENTRADA_NO_ENCONTRADA" -> "No se encontró su entrada."
    "ENTRADA_SE_ENCIMA" -> "Ya tiene otro turno a esa hora o después: revisa sus checadas en Asistencia."
    "SALIDA_SE_ENCIMA" -> "Se encima con otro turno suyo."
    "YA_TIENE_SALIDA" -> "Ese turno ya tenía su salida."
    "SALIDA_ANTES_DE_ENTRADA" -> "Es de antes de su entrada."
    "DESCANSO_NO_ENCONTRADO" -> "No se encontró el inicio de ese descanso."
    "DESCANSO_POR_REVISAR" -> "Empezó un descanso casi a la misma hora: revisa sus descansos en Asistencia."
    "PERSONA_DADA_DE_BAJA" -> "A esa hora ya no trabajaba en esta sucursal."
    else -> mensaje ?: "El servidor no la aceptó."
}
