package com.avoqado.pos.cashdrawer.sinventa

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * Una vez que alguien tocó «Abrir cajón» sin una venta (hz:e255fb63:D1). Se escribe ANTES de mandar la orden y se borra cuando el SERVIDOR la
 * confirma. Aparte de la cola de cobros a propósito: no detiene cobros, cierres ni «Cambiar usuario».
 * Guarda el toque, no lo que contestó la impresora (founder, 28-dic: «A», sólo quién y cuándo).
 */
@Entity(tableName = "aperturas_sin_venta")
data class AperturaSinVentaEntity(
    /** UUID: un reenvío no la registra dos veces, y ata el PIN del gerente a esta apertura. */
    @PrimaryKey val localId: String,
    val venueId: String,
    val staffId: String,
    /** La hora del toque en el reloj del aparato (ms). */
    val ocurrioAt: Long,
)

/** El SQL en constantes: las pruebas corren éste mismo sobre SQLite. */
object AperturasSinVentaSql {
    /** 🔴 La de la v31, congelada (la corre `MIGRATION_30_31`): una columna nueva va en su propia migración, no aquí. */
    const val CREAR_TABLA =
        "CREATE TABLE IF NOT EXISTS `aperturas_sin_venta` (`localId` TEXT NOT NULL, `venueId` TEXT NOT NULL, `staffId` TEXT NOT NULL, " +
            "`ocurrioAt` INTEGER NOT NULL, PRIMARY KEY(`localId`))"

    const val POR_SUBIR =
        "SELECT * FROM aperturas_sin_venta WHERE venueId = :venueId ORDER BY ocurrioAt"
}

@Dao
interface AperturasSinVentaDao {
    @Insert
    suspend fun guardar(fila: AperturaSinVentaEntity)

    @Query(AperturasSinVentaSql.POR_SUBIR)
    suspend fun porSubir(venueId: String): List<AperturaSinVentaEntity>

    @Query("DELETE FROM aperturas_sin_venta WHERE localId = :localId")
    suspend fun borrar(localId: String)
}
