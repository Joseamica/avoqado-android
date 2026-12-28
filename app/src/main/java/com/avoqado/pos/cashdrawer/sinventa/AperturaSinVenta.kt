package com.avoqado.pos.cashdrawer.sinventa

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

/** Lo que el aparato sabe de la orden. Los nombres son los que espera el SERVIDOR (`cash-drawer/no-sale-opens`). */
enum class ResultadoDelCajon { SENT, FAILED, UNKNOWN }

/**
 * Una vez que alguien tocó «Abrir cajón» sin una venta (hz:e255fb63:D1). Se escribe ANTES de mandar la orden y se borra cuando el SERVIDOR la
 * confirma. Aparte de la cola de cobros a propósito: no detiene cobros, cierres ni «Cambiar usuario».
 */
@Entity(tableName = "aperturas_sin_venta")
data class AperturaSinVentaEntity(
    /** UUID: un reenvío no la registra dos veces, y ata el PIN del gerente a esta apertura. */
    @PrimaryKey val localId: String,
    val venueId: String,
    val staffId: String,
    /** La hora del toque en el reloj del aparato (ms). */
    val ocurrioAt: Long,
    /** El proceso que mandó la orden: si ya es otro y no hay [resultado], la app se cerró a media orden. */
    val proceso: String,
    /** Un [ResultadoDelCajon]; null mientras la orden va en camino. */
    val resultado: String? = null,
)

/** El SQL en constantes: las pruebas corren éste mismo sobre SQLite. */
object AperturasSinVentaSql {
    /** 🔴 La de la v31, congelada (la corre `MIGRATION_30_31`): una columna nueva va en su propia migración, no aquí. */
    const val CREAR_TABLA =
        "CREATE TABLE IF NOT EXISTS `aperturas_sin_venta` (`localId` TEXT NOT NULL, `venueId` TEXT NOT NULL, `staffId` TEXT NOT NULL, " +
            "`ocurrioAt` INTEGER NOT NULL, `proceso` TEXT NOT NULL, `resultado` TEXT, PRIMARY KEY(`localId`))"

    /** Las de esa sucursal que ya se pueden subir: con resultado, o de un proceso que ya murió. */
    const val POR_SUBIR =
        "SELECT * FROM aperturas_sin_venta WHERE venueId = :venueId AND (resultado IS NOT NULL OR proceso != :proceso) ORDER BY ocurrioAt"
}

@Dao
interface AperturasSinVentaDao {
    @Insert
    suspend fun guardar(fila: AperturaSinVentaEntity)

    @Query("UPDATE aperturas_sin_venta SET resultado = :resultado WHERE localId = :localId")
    suspend fun anotar(localId: String, resultado: String)

    @Query(AperturasSinVentaSql.POR_SUBIR)
    suspend fun porSubir(venueId: String, proceso: String): List<AperturaSinVentaEntity>

    @Query("DELETE FROM aperturas_sin_venta WHERE localId = :localId")
    suspend fun borrar(localId: String)
}
