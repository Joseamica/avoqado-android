package com.avoqado.pos.cashdrawer.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Update
import androidx.room.Query
import androidx.room.Transaction
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity

/**
 * El SQL que borra dinero de la pantalla, sacado a una constante por UNA razón: para
 * que un test pueda EJECUTARLO.
 *
 * 🔴 Las pruebas del cajón corren contra `FakeCashDrawerDao`, una réplica en memoria
 * escrita a mano. Es rápida y honesta, pero no es este SQL: si alguien afloja el
 * `WHERE` de aquí y no toca la réplica, la suite entera sigue verde y el cajón empieza
 * a borrar ventas en producción. `CashDrawerDeleteSqlTest` cierra ese hueco corriendo
 * esta cadena, tal cual, contra SQLite de verdad.
 *
 * `@Query` de Room acepta una constante compilada, así que la anotación y el test leen
 * exactamente el mismo texto — no una copia que pueda quedarse atrás.
 */
internal object CashDrawerSql {
    const val DELETE_UNCONFIRMED_EVENTS: String =
        "DELETE FROM cash_drawer_events WHERE sessionId = :sessionId " +
            "AND type IN (:serverOwnedTypes) AND id NOT IN (:confirmedIds) " +
            "AND id NOT IN (:protectedIds)"
}

@Dao
interface CashDrawerDao {

    // MARK: - Sessions

    /**
     * La caja abierta del local.
     *
     * 🔴 El `ORDER BY` no es adorno. Con `LIMIT 1` a secas, QUÉ CAJA está abierta lo
     * decidía SQLite: devolvía el rowid más bajo, que es un detalle de
     * implementación —un `VACUUM` o un índice nuevo lo cambian sin avisar— y que
     * además favorecía sistemáticamente a la fila provisional del dispositivo por
     * encima de la confirmada por el server.
     *
     * Criterio: la más RECIENTE por `openedAt`, con `id` como desempate para que el
     * resultado no dependa del azar ni cuando dos filas comparten instante. Una caja
     * vieja ganando pegaría las ventas de hoy al fondo de ayer. Es el mismo orden
     * que ya usa iOS (`CashDrawerStore`, `.order(Column("openedAt").desc)`).
     *
     * Cinturón y tirantes: `adoptServerSession` ya evita que existan dos filas
     * abiertas; esto sostiene el caso en que alguna aparezca igual.
     *
     * 🔴 Varias cajas (v26): la abierta de UNA caja. `cajaId IS :cajaId` y no `=`: con `null` (la principal) `=` no casa nunca.
     */
    @Query(
        "SELECT * FROM cash_drawer_sessions WHERE venueId = :venueId AND cajaId IS :cajaId AND status = 'OPEN' " +
            "ORDER BY openedAt DESC, id DESC LIMIT 1",
    )
    suspend fun getOpenSession(venueId: String, cajaId: String?): CashDrawerSessionEntity?

    /**
     * TODAS las sesiones abiertas de UNA caja del local — normalmente una. Existe para la
     * reconciliación: cuando el server dice cuál es la suya, cualquier otra fila
     * abierta DE ESA CAJA es una provisional que hay que promover (ver
     * `CashDrawerRepository.adoptServerSession`). Las de otra caja no se tocan: nunca se funden cajas distintas.
     */
    @Query("SELECT * FROM cash_drawer_sessions WHERE venueId = :venueId AND cajaId IS :cajaId AND status = 'OPEN'")
    suspend fun getOpenSessions(venueId: String, cajaId: String?): List<CashDrawerSessionEntity>

    /** Las abiertas de TODAS las cajas del local. Sólo para la foto de las copias (leer de más no funde nada). */
    @Query("SELECT * FROM cash_drawer_sessions WHERE venueId = :venueId AND status = 'OPEN'")
    suspend fun getOpenSessionsDeTodasLasCajas(venueId: String): List<CashDrawerSessionEntity>

    /**
     * UNA caja por id, abierta o cerrada. La necesita la adopción para mudar a la del servidor una
     * caja que este aparato ya cerró sin red (hallazgo I2): `getOpenSessions` no la ve.
     */
    @Query("SELECT * FROM cash_drawer_sessions WHERE id = :sessionId")
    suspend fun getSession(sessionId: String): CashDrawerSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: CashDrawerSessionEntity)

    @Update
    suspend fun updateSession(session: CashDrawerSessionEntity)

    /**
     * D9 (24-oct-2026): cierra AQUÍ una caja que el servidor ya no tiene abierta, sólo si sigue OPEN y sin tocar el resto de la fila:
     * un conteo que el cajero guardó mientras tanto no se pisa (Codex apps r15 #3).
     */
    @Query(
        "UPDATE cash_drawer_sessions SET status = 'CLOSED', closedAt = COALESCE(closedAt, :ahora), " +
            "closingNote = COALESCE(closingNote, :nota) WHERE id = :sessionId AND status = 'OPEN'",
    )
    suspend fun marcarCerradaEnOtroAparato(sessionId: String, ahora: Long, nota: String): Int

    @Query("DELETE FROM cash_drawer_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: String)

    @Query("SELECT * FROM cash_drawer_sessions WHERE venueId = :venueId AND status = 'CLOSED' ORDER BY closedAt DESC")
    suspend fun getClosedSessions(venueId: String): List<CashDrawerSessionEntity>

    // MARK: - Events

    @Query("SELECT * FROM cash_drawer_events WHERE sessionId = :sessionId ORDER BY createdAt ASC")
    suspend fun getSessionEvents(sessionId: String): List<CashDrawerEventEntity>

    @Query("SELECT * FROM cash_drawer_events WHERE id = :eventId")
    suspend fun getEvent(eventId: String): CashDrawerEventEntity?

    /** Codex r16 #2: las cajas del negocio que no están abiertas (sólo sus ids): la foto no lee sus ventas, pero sabe cuáles no leyó. */
    @Query("SELECT id FROM cash_drawer_sessions WHERE venueId = :venueId AND status != 'OPEN'")
    suspend fun idsDeCajasNoAbiertas(venueId: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: CashDrawerEventEntity)

    /**
     * 🔴 D2, rediseño r9: la venta en efectivo de un cobro entra al cajón UNA sola vez. Si ya hay un movimiento con ese id, no lo
     * toca (nunca REPLACE: reemplazar cambiaría su caja y su hora). Devuelve -1 si ya estaba.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertarEventoSiNoExiste(event: CashDrawerEventEntity): Long

    @Query("DELETE FROM cash_drawer_events WHERE id = :eventId")
    suspend fun deleteEvent(eventId: String)

    /**
     * Promover un movimiento (id local -> id del server) en UNA transacción: se inserta la copia con el id del server y se
     * borra la local. En dos escrituras sueltas, si la app moría en medio quedaban DOS filas del mismo retiro y el cajón
     * lo restaba dos veces (Codex r2 #5, retiro con gerente).
     */
    @Transaction
    suspend fun promoverEvento(localId: String, copiaConIdDelServidor: CashDrawerEventEntity) {
        insertEvent(copiaConIdDelServidor)
        deleteEvent(localId)
    }

    /**
     * Los eventos se mudan con su sesión cuando ésta adopta el id del server. Sin
     * esto la promoción dejaría el dinero registrado contra un id que ya no existe
     * — que es exactamente el bug que la promoción viene a arreglar.
     *
     * 🔴 `sinceMillis` ACOTA la mudanza a la ventana de la caja del server, y no es
     * un adorno: mudar TODO se llevaba también los movimientos de un turno anterior
     * que este aparato nunca vio cerrar. El retiro a mano de ayer aterrizaba en la
     * caja de hoy y le inventaba al cajero un sobrante del tamaño exacto de ese
     * retiro. La cota es `openedAt` de la caja del server — la MISMA ventana con la
     * que el server calcula su esperado (`calculateExpectedAmount` suma los eventos
     * de la sesión, y un evento anterior a su apertura no puede estar colgado de
     * ella), así que cliente y server no pueden divergir por construcción.
     */
    @Query(
        "UPDATE cash_drawer_events SET sessionId = :toSessionId " +
            "WHERE sessionId = :fromSessionId AND createdAt >= :sinceMillis",
    )
    suspend fun repointEventsFrom(fromSessionId: String, toSessionId: String, sinceMillis: Long)

    /**
     * Borra las copias locales de los eventos que el SERVER escribe por su cuenta
     * (`OPEN` al abrir, `CASH_SALE` al cobrar) y que ya llegaron confirmadas con su
     * id real. Sin esto, la copia local y la confirmada conviven bajo la misma
     * sesión y la venta se cuenta DOS VECES.
     *
     * 🔴 Sólo esos tipos. `PAY_IN`/`PAY_OUT` los escribe el cliente: uno que el
     * server todavía no conoce (registrado sin red) tiene que sobrevivir, o el
     * cajero cierra con un faltante que sí existe.
     *
     * 🔴 `protectedIds` son las filas cuyo cobro SIGUE EN LA COLA — la señal la da la
     * cola, no una corazonada sobre la antigüedad de la fila. Una venta cobrada sin red
     * todavía no puede venir confirmada, así que borrarla le desaparecía al cajero
     * dinero que sí está en el cajón, justo al abrir la pantalla para cerrar su turno.
     * Mientras el cobro esté encolado el gemelo del server no existe por construcción,
     * así que conservar la copia no duplica nada; en cuanto se reproduce, sale de esta
     * lista y se borra como siempre.
     *
     * 🔴 Llegan ya RESUELTAS a ids, no a órdenes: emparejar aquí por `orderId` dejaba
     * fuera a la venta de MOSTRADOR, que se cobra antes de que exista la orden y entra
     * al cajón con `orderId` nulo. Quién queda protegido lo decide
     * `PendingCashSales.ventasProtegidas`, en Kotlin, que es donde se puede consumir
     * cada cobro pendiente UNA sola vez — un `IN` de SQL no sabe hacer eso y
     * protegería a todas las filas que compartan monto.
     *
     * Con la lista vacía se comporta como siempre: SQLite acepta `NOT IN ()` y lo
     * evalúa como verdadero, así que no protege a nadie.
     */
    @Query(CashDrawerSql.DELETE_UNCONFIRMED_EVENTS)
    suspend fun deleteUnconfirmedEvents(
        sessionId: String,
        serverOwnedTypes: List<String>,
        confirmedIds: List<String>,
        protectedIds: List<String>,
    )

    @Query("SELECT COALESCE(SUM(amountCents), 0) FROM cash_drawer_events WHERE sessionId = :sessionId AND type = :type")
    suspend fun sumEventsByType(sessionId: String, type: String): Int
}
