package com.avoqado.pos.reservations.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * La cola de reservas de las versiones anteriores. D6 · A (founder, 7-dic, como Square): ya no se escribe ni se manda; sus
 * filas esperan a una persona en «Operaciones por revisar» y sólo se borran cuando ella las descarta.
 */
@Dao
interface PendingReservationActionDao {
    @Insert
    suspend fun insert(action: PendingReservationActionEntity): Long

    @Query("SELECT * FROM pending_reservation_action ORDER BY createdAt ASC")
    suspend fun all(): List<PendingReservationActionEntity>

    @Query("SELECT COUNT(*) FROM pending_reservation_action")
    fun pendingCount(): Flow<Int>

    @Query("DELETE FROM pending_reservation_action WHERE rowId = :rowId")
    suspend fun delete(rowId: Long)
}
