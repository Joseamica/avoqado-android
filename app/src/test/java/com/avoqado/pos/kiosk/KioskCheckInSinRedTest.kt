package com.avoqado.pos.kiosk

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.kiosk.data.KioskCheckInApi
import com.avoqado.pos.kiosk.data.KioskRosterDto
import com.avoqado.pos.kiosk.data.KioskTap
import com.avoqado.pos.kiosk.domain.KioskCodePanel
import com.avoqado.pos.kiosk.domain.KioskContent
import com.avoqado.pos.kiosk.domain.KioskDriver
import com.avoqado.pos.kiosk.domain.KioskPack
import com.avoqado.pos.kiosk.domain.KioskPerson
import com.avoqado.pos.kiosk.domain.KioskState
import com.avoqado.pos.designsystem.components.Countries
import com.avoqado.pos.reservations.data.PendingReservationActionDao
import com.avoqado.pos.reservations.data.PendingReservationActionEntity
import com.avoqado.pos.reservations.data.ReservationActionsRetrier
import com.avoqado.pos.reservations.data.ReservationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * El kiosco SIN RED desde la llegada con código (hz:d46b99a0): **online-only a propósito, y lo dice**.
 *
 * 🔴 Lo que se prueba: el toque por nombre NUNCA guarda una llegada en el aparato (sin código no hay llegada); la cola de
 * la versión anterior (filas ya guardadas) se sigue mandando por su ruta vieja; y la lista caduca sola sin borrar a quien
 * está confirmando, tecleando o pagando.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KioskCheckInSinRedTest {

    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val mainRule = MainDispatcherRule(dispatcher)

    private val C = "2026-10-28T19:20:00.000Z"
    private val ana = KioskPerson("r1", "Ana R.", false, "Tapete 4")
    private val bea = KioskPerson("r2", "Bea S.", false)

    private fun lista(closesInMs: Long = 1_200_000, people: List<KioskPerson> = listOf(ana, bea)) =
        KioskRosterDto("Yoga", "2026-10-28T19:10:00.000Z", "María", people, C, closesInMs)

    private fun enviado() = KioskCheckInApi.CodeRequest.Sent("34", null, true, false, 3, 2, 30_000, false)

    private val api = mockk<KioskCheckInApi>().also {
        coEvery { it.checkInReservation(any(), any(), any(), any()) } returns Result.success(null)
        coEvery { it.roster() } returns Result.failure(IOException())
        coEvery { it.requestCode(any(), any()) } returns Result.failure(IOException())
    }
    private val dao = FakeReservationDao()
    private val retrier = mockk<ReservationActionsRetrier>().also { coEvery { it.drain(any()) } returns emptyMap() }

    // Perezoso: KioskState toma Dispatchers.Main al construirse, y la regla lo cambia hasta que empieza la prueba.
    private val kiosk by lazy { KioskState() }

    /** null = el reloj monótono sigue al tiempo virtual de la prueba. */
    private var monoMs: Long? = null

    /**
     * 🔴 Al terminar se APAGA el kiosco: `runTest` corre `advanceUntilIdle` al final y el reloj del kiosco (cada 15 s)
     * nunca se queda quieto, así que giraba sin fin en tiempo virtual (medido: la corrida se congelaba).
     */
    private fun prueba(cuerpo: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            cuerpo()
        } finally {
            kiosk.setEnabled(false)
            runCurrent()
        }
    }

    private fun TestScope.arrancar() {
        KioskDriver(kiosk, mockk(relaxed = true), api, dao, retrier, mockk(relaxed = true)).apply {
            mono = { (monoMs ?: testScheduler.currentTime) * 1_000_000 }
            attach()
        }
        kiosk.setEnabled(true)
        runCurrent()
    }

    /** La lista llega una vez; después, sin red. */
    private fun unaListaYSinRed(roster: KioskRosterDto? = lista()) {
        coEvery { api.roster() } returnsMany listOf(Result.success(roster), Result.failure(IOException()))
    }

    /** Como la pantalla: el toque lleva la clase del renglón pintado (Codex r5 #3). */
    private fun TestScope.tocar(p: KioskPerson) {
        kiosk.onCheckIn?.invoke(if (p.classSessionId == null) p.copy(classSessionId = (kiosk.content.value as? KioskContent.Roster)?.classSessionId) else p)
        runCurrent()
    }

    private fun TestScope.teclear(codigo: String) {
        codigo.forEach { kiosk.onCodeDigit?.invoke(it.toString()) }
        runCurrent()
    }

    private fun pantalla() = kiosk.content.value as KioskContent.Roster
    private fun persona(id: String) = pantalla().people.first { it.reservationId == id }
    private fun filaVieja(id: String) =
        PendingReservationActionEntity(reservationId = id, action = KioskTap.ACTION, payloadJson = KioskTap.payload("v1", C, 60_000))

    // MARK: - El toque nunca guarda

    @Test
    fun `sin red el toque por nombre no guarda nada, lo dice en gris y no despierta a la cola`() = prueba {
        unaListaYSinRed()
        arrancar()

        tocar(ana)

        val panel = pantalla().panels.getValue("r1")
        assertEquals(KioskCodePanel.Stage.Mostrador, panel.stage)
        assertEquals(KioskCodePanel.Note.OfflineSend, panel.note)
        assertFalse(persona("r1").checkedIn)
        assertTrue(dao.rows.isEmpty())
        coVerify(exactly = 0) { retrier.drain(any()) }
        coVerify(exactly = 0) { api.checkInReservation(any(), any(), any(), any()) }
    }

    // MARK: - La cola de la versión anterior se sigue mandando por su ruta vieja

    @Test
    fun `la lista del servidor no borra una palomita que sigue en la cola, y despues vacia la cola del kiosco`() = prueba {
        dao.insert(filaVieja("r1"))
        unaListaYSinRed()
        arrancar()

        assertTrue(persona("r1").checkedIn)
        assertFalse(persona("r2").checkedIn)
        coVerify(exactly = 1) { retrier.drain(KioskTap.ACTION) }
    }

    @Test
    fun `sin clase en la lista tambien vacia la cola del kiosco`() = prueba {
        dao.insert(filaVieja("r1"))
        coEvery { api.roster() } returns Result.success(null)
        arrancar()

        assertEquals(KioskContent.Welcome, kiosk.content.value)
        coVerify(atLeast = 1) { retrier.drain(KioskTap.ACTION) }
    }

    @Test
    fun `sin llegadas en la cola la lista no despierta al reintentador`() = prueba {
        unaListaYSinRed()
        arrancar()

        assertTrue(kiosk.content.value is KioskContent.Roster)
        coVerify(exactly = 0) { retrier.drain(any()) }
    }

    @Test
    fun `si el envio del refresco rechaza una fila vieja, se le quita la palomita`() = prueba {
        dao.insert(filaVieja("r1"))
        coEvery { api.roster() } returns Result.success(lista())
        var vuelta = 0
        coEvery { retrier.drain(KioskTap.ACTION) } coAnswers {
            vuelta++
            val a = dao.rows.single { it.reservationId == "r1" }.rowId
            if (vuelta == 1) mapOf(a to KioskTap.Outcome.Kept)
            else {
                dao.quarantine(a, ReservationRepository.MAX_ATTEMPTS, "No asistió")
                mapOf(a to KioskTap.Outcome.Refused("No asistió"))
            }
        }
        arrancar()
        assertTrue(persona("r1").checkedIn)

        advanceTimeBy(15_001)

        assertEquals(2, vuelta)
        assertFalse("con red, un rechazo no pinta palomita", persona("r1").checkedIn)
    }

    @Test
    fun `nunca se le quita la palomita a quien el SERVIDOR da por llegada`() = prueba {
        dao.insert(filaVieja("r1"))
        var llamadas = 0
        coEvery { api.roster() } coAnswers {
            llamadas++
            Result.success(if (llamadas == 1) lista() else lista(people = listOf(ana.copy(checkedIn = true), bea)))
        }
        var vuelta = 0
        coEvery { retrier.drain(KioskTap.ACTION) } coAnswers {
            vuelta++
            val a = dao.rows.single { it.reservationId == "r1" }.rowId
            if (vuelta == 1) mapOf(a to KioskTap.Outcome.Kept)
            else {
                dao.quarantine(a, ReservationRepository.MAX_ATTEMPTS, "Otra cosa")
                mapOf(a to KioskTap.Outcome.Refused("Otra cosa"))
            }
        }
        arrancar()
        advanceTimeBy(15_001)

        assertEquals(2, vuelta)
        assertTrue(persona("r1").checkedIn)
    }

    // MARK: - La lista caduca sola

    @Test
    fun `la lista caduca al cerrar su ventana y Cancelar no la regresa`() = prueba {
        unaListaYSinRed(lista(closesInMs = 60_000))
        arrancar()

        advanceTimeBy(20_000)
        // Comprando un paquete: el teclado del teléfono es de la persona, no del reloj.
        kiosk.show(KioskContent.Identify(country = Countries.pinned.first(), national = "", forPack = KioskPack("p1", "10 clases", 150_000, null)))
        "5512".forEach { kiosk.onDigit?.invoke(it.toString()) }
        runCurrent()
        advanceTimeBy(40_001)

        assertNull(kiosk.lastRoster)
        val tecleando = kiosk.content.value as KioskContent.Identify
        assertEquals("5512", tecleando.national)

        kiosk.onRestart?.invoke()
        runCurrent()
        assertEquals(KioskContent.Welcome, kiosk.content.value)
    }

    @Test
    fun `caducar a media confirmacion espera su respuesta`() = prueba {
        unaListaYSinRed(lista(closesInMs = 60_000))
        coEvery { api.requestCode("r1", any()) } returns Result.success(enviado())
        coEvery { api.confirmCode("r1", "07", any(), any()) } coAnswers {
            delay(10_000)
            Result.success(KioskCheckInApi.CodeConfirmed(false, true, 2, "Ana R.", "Tapete 4"))
        }
        arrancar()

        advanceTimeBy(58_000)
        tocar(ana)
        teclear("07")
        advanceTimeBy(2_001) // vence la ventana con la confirmación en camino

        assertEquals(KioskCodePanel.Stage.Confirming, pantalla().panels.getValue("r1").stage)
        assertNotNull(kiosk.lastRoster)

        advanceTimeBy(8_000) // contesta el SERVIDOR: su «¡Listo!» sale aunque la lista caduque enseguida
        assertNotNull(kiosk.notice.value)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
        assertNull(kiosk.lastRoster)

        advanceTimeBy(KioskState.NOTICE_MS) // el aviso dura sus 5 s
        assertNull(kiosk.notice.value)
    }

    @Test
    fun `una lista vacia que llega tarde no borra a quien confirma`() = prueba {
        var llamadas = 0
        coEvery { api.roster() } coAnswers {
            llamadas++
            if (llamadas == 1) Result.success(lista())
            else {
                delay(5_000) // salió antes del toque y llegó al SERVIDOR con la ventana ya cerrada
                Result.success(null)
            }
        }
        coEvery { api.requestCode("r2", any()) } returns Result.success(enviado())
        coEvery { api.confirmCode("r2", "07", any(), any()) } coAnswers {
            delay(10_000)
            Result.success(KioskCheckInApi.CodeConfirmed(false, true, 2, "Bea S.", null))
        }
        arrancar()

        advanceTimeBy(16_000) // la consulta de los 15 s ya va en camino
        tocar(bea)
        teclear("07")
        advanceTimeBy(4_001) // llega `roster: null`

        assertEquals(KioskCodePanel.Stage.Confirming, pantalla().panels.getValue("r2").stage)

        advanceTimeBy(6_000) // regresa la confirmación de Bea
        assertTrue(persona("r2").checkedIn)
    }

    @Test
    fun `caducar la lista no borra un pago en curso`() = prueba {
        unaListaYSinRed(lista(closesInMs = 60_000))
        arrancar()
        val pagando = KioskContent.Paying(customerName = "", pack = KioskPack("p1", "10 clases", 150_000, null), payUrl = "https://pay/x")
        kiosk.show(pagando)

        advanceTimeBy(60_001)

        assertEquals(pagando, kiosk.content.value)
    }

    @Test
    fun `una lista que tardo en llegar cierra antes, nunca despues`() = prueba {
        coEvery { api.roster() } coAnswers { delay(10_000); Result.success(lista(closesInMs = 30_000)) } andThen Result.failure(IOException())
        arrancar()

        advanceTimeBy(29_000)
        assertTrue(kiosk.content.value is KioskContent.Roster)

        // Cierra a los 30 s contados desde que se PIDIÓ, no a los 40 s contados desde que llegó.
        advanceTimeBy(1_001)
        assertEquals(KioskContent.Welcome, kiosk.content.value)
        assertNull(kiosk.lastRoster)
    }

    @Test
    fun `un toque con la ventana ya vencida no pide nada`() = prueba {
        unaListaYSinRed(lista(closesInMs = 60_000))
        arrancar()

        monoMs = 61_000 // el reloj monótono ya pasó el cierre, antes de que corra el delay
        tocar(ana)

        assertTrue(dao.rows.isEmpty())
        assertEquals(KioskContent.Welcome, kiosk.content.value)
        coVerify(exactly = 0) { api.requestCode(any(), any()) }
    }

    @Test
    fun `el guardia del ultimo toque cuenta con el reloj monotono, no con la hora de pared`() = prueba {
        monoMs = 0
        coEvery { api.roster() } returns Result.success(lista())
        arrancar()
        kiosk.onPickCountry?.invoke() // un toque

        monoMs = 10_000
        advanceTimeBy(15_001)
        coVerify(exactly = 1) { api.roster() } // 10 s desde el toque: se respeta a quien tocó

        monoMs = 26_000
        advanceTimeBy(15_000)
        coVerify(exactly = 2) { api.roster() } // 26 s en el reloj monótono: la lista se vuelve a pedir
    }
}

/** La tabla `pending_reservation_action` en memoria, con el mismo comportamiento que las consultas de Room. */
internal class FakeReservationDao : PendingReservationActionDao {
    val rows = mutableListOf<PendingReservationActionEntity>()
    private var next = 1L

    override suspend fun insert(action: PendingReservationActionEntity): Long =
        next++.also { rows += action.copy(rowId = it) }

    override suspend fun deleteEquivalent(reservationId: String, action: String, payloadJson: String?) {
        rows.removeAll { it.reservationId == reservationId && it.action == action && it.payloadJson == payloadJson }
    }

    override suspend fun all() = rows.sortedBy { it.createdAt }.toList()
    override fun pendingCount(maxAttempts: Int): Flow<Int> = flowOf(rows.count { it.attemptCount < maxAttempts })
    override suspend fun exhausted(maxAttempts: Int) = rows.filter { it.attemptCount >= maxAttempts }
    override fun exhaustedCount(maxAttempts: Int): Flow<Int> = flowOf(rows.count { it.attemptCount >= maxAttempts })
    override suspend fun delete(rowId: Long) { rows.removeAll { it.rowId == rowId } }

    override suspend fun incrementAttempt(rowId: Long, error: String?) =
        update(rowId) { it.copy(attemptCount = it.attemptCount + 1, lastError = error) }

    override suspend fun pendingIds(action: String, maxAttempts: Int) =
        rows.filter { it.action == action && it.attemptCount < maxAttempts }.map { it.reservationId }

    override suspend fun countPending(action: String, maxAttempts: Int) = pendingIds(action, maxAttempts).size

    override suspend fun quarantine(rowId: Long, maxAttempts: Int, lastError: String?) =
        update(rowId) { it.copy(attemptCount = maxAttempts, lastError = lastError) }

    override suspend fun byId(rowId: Long) = rows.firstOrNull { it.rowId == rowId }
    /** Punto de corte para pruebas: corre al empezar [deleteQuarantined] (p. ej. `yield()` con el trabajo ya cancelado). */
    var alResolverCuarentena: suspend () -> Unit = {}
    override suspend fun deleteQuarantined(action: String, reservationId: String, maxAttempts: Int) {
        alResolverCuarentena()
        rows.removeAll { it.action == action && it.reservationId == reservationId && it.attemptCount >= maxAttempts }
    }

    private fun update(rowId: Long, f: (PendingReservationActionEntity) -> PendingReservationActionEntity) {
        val i = rows.indexOfFirst { it.rowId == rowId }
        if (i >= 0) rows[i] = f(rows[i])
    }
}
