package com.avoqado.pos.onlineorders

import androidx.lifecycle.LifecycleOwner
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.onlineorders.domain.ComandaPorImprimir
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.TimeZone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * hz:a5bfc2b4:D1 · El aparato que imprime no se duerme mientras un pedido para la salida de una clase espera su hora HOY, ni hasta que sale su
 * comanda: con la pantalla apagada el vigilante se detiene y no imprime. Con el vigilante de verdad y un SERVIDOR falso. «Hoy» es la fecha del
 * NEGOCIO (Ciudad de México, UTC-6) con la hora del SERVIDOR: el aparato está en Tokio (UTC+9) y su reloj va dos días atrás.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoSeDuermeTest {

    private val owner = mockk<LifecycleOwner>(relaxed = true)
    private val zonaDelAparato = TimeZone.getDefault()
    private val zonaDelNegocio = VenueTimeZone.current

    @Before fun aparatoEnOtraZona() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        VenueTimeZone.set("America/Mexico_City")
    }

    @After fun restaurar() {
        TimeZone.setDefault(zonaDelAparato)
        VenueTimeZone.set(zonaDelNegocio)
    }

    // Lo que contesta el SERVIDOR: qué hora es y a qué hora se prepara solo lo más próximo que espera (null = nada, o un servidor viejo).
    private var ahora = Instant.parse("2026-12-24T14:10:00Z") // 08:10 del 24 en el negocio
    private var proxima: String? = null
    private var comandas = emptyList<String>() // las que faltan por imprimir y ninguna caja tiene reclamadas
    private var porPagar = emptyList<String?>() // a qué hora sale la clase de cada uno (null = no es de salida)
    private var alLlegar = emptyList<Pair<String, DesenlaceDeGuardado?>>()
    private var conRed = true
    private var alContestar: () -> Unit = {}
    private var alAplicar: () -> Unit = {}

    // Lo de este aparato.
    private var atrasoDelReloj = Duration.ofDays(2)
    private var guardada: ListaPorPagar? = null
    private var venue: String? = "v1"
    private var conSesion = true
    private var impresoraDeCocina: suspend () -> Boolean = { true }
    private var preguntasPorLaImpresora = 0

    /** Las 09:45 del 24 en el negocio: en el aparato ya es 25. */
    private val deHoy = "2026-12-24T15:45:00Z"

    private fun lista(proxima: String?) = ListaPorPagar(
        true, true, 30, ConteosPorPagar(0, 0), porPagar.mapIndexed(::folio), emptyList(), CursoresPorPagar(null, null), proximaSalida = proxima?.let(Instant::parse),
        alLlegar = alLlegar.mapIndexed { i, (sale, desenlace) ->
            GuardadoParaCaja("g$i", "G$i", "Ana", 9_000, emptyList(), null, null, null, desenlace, SalidaDeClase(Instant.parse(sale), "Yoga"))
        },
        comandasPorImprimir = comandas.map { ComandaPorImprimir(it, "T-$it") },
    )

    private fun folio(i: Int, sale: String?) = OnlineOrder(
        orderId = "f$i", onlineOrderId = "o$i", orderNumber = "F$i", status = OnlineOrderStatus.ACCEPTED, paymentMode = "PAY_AT_PICKUP", paymentStatus = "PENDING",
        customerName = "Ana", customerPhone = null, note = null, createdAt = ahora, acceptDeadlineAt = null, estimatedReadyAt = null,
        totalCents = 9_000, remainingCents = 9_000, needsPrint = false, items = emptyList(), esDeSalida = sale != null,
        salida = sale?.let { SalidaDeClase(Instant.parse(it), "Yoga") },
    )

    private fun bandeja(hora: Instant) = Inbox(hora, 0, 0, 0, emptyList(), storeOff = false, truncated = false, nextCursor = null)

    private fun <T> contesta(dato: T): Result<T> = if (conRed) Result.success(dato) else Result.failure(IOException("sin red"))

    private fun prueba(cuerpo: TestScope.(VigilanteDePedidosEnLinea) -> Unit) = runTest {
        val vigilante = VigilanteDePedidosEnLinea(
            consultar = { _, _ -> contesta(bandeja(ahora)) },
            puedeLeer = { conSesion }, tienePlan = { true }, sonar = {}, scope = backgroundScope, venueActual = { venue },
            consultarPorPagar = { _, _ -> contesta(lista(proxima)).also { alContestar() } }, foliosGuardados = { guardada },
            efectivoEnCola = { alAplicar(); emptyMap() },
            hayCocina = { preguntasPorLaImpresora++; impresoraDeCocina() }, ahoraMs = { ahora.minus(atrasoDelReloj).toEpochMilli() },
        )
        vigilante.onStart(owner)
        runCurrent()
        cuerpo(vigilante)
        vigilante.onStop(owner)
    }

    /** Pasa una vuelta de folios (30 s; sin red, tres de 10 s). */
    private fun TestScope.vuelta() { advanceTimeBy(30_000); runCurrent() }

    /** Pasa el tiempo vuelta por vuelta, también en el SERVIDOR. */
    private fun TestScope.pasan(segundos: Int) = repeat(segundos / 30) { ahora = ahora.plusSeconds(30); vuelta() }

    @Test
    fun `P1 con una de hoy y con impresora de cocina no se duerme`() {
        proxima = deHoy
        prueba { vigilante ->
            assertTrue(vigilante.noSeDuerme.value)
            proxima = "2026-12-24T14:09:00Z"; vuelta()
            assertTrue("ya pasó su hora: el SERVIDOR la suelta hasta 30 s después", vigilante.noSeDuerme.value)
            impresoraDeCocina = { false }; vuelta()
            assertFalse("sin impresora de cocina, como hoy", vigilante.noSeDuerme.value)
            impresoraDeCocina = { true }; vuelta()
            assertTrue(vigilante.noSeDuerme.value)
            proxima = null; pasan(300)
            assertFalse("ya nada espera", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 la de otro dia no cuenta, y el dia es el del negocio`() {
        ahora = Instant.parse("2026-12-25T05:50:00Z") // 23:50 del 24 en el negocio: en UTC y en el aparato ya es 25
        proxima = "2026-12-25T14:45:00Z" // 08:45 del 25
        prueba { vigilante ->
            assertFalse("de mañana: la pantalla no se queda prendida toda la noche", vigilante.noSeDuerme.value)
            ahora = Instant.parse("2026-12-25T06:00:00Z"); vuelta()
            assertTrue("00:00 del 25: ya es su día", vigilante.noSeDuerme.value)
            proxima = "2026-12-25T02:00:00Z"; pasan(300)
            assertFalse("la de ayer a las 20:00", vigilante.noSeDuerme.value)
            ahora = Instant.parse("2026-12-24T23:30:00Z"); proxima = "2026-12-25T01:00:00Z"; vuelta()
            assertTrue("17:30 y sale a las 19:00: en UTC son dos días", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 al cambiar de sucursal o cerrar la sesion se apaga`() {
        proxima = deHoy
        prueba { vigilante ->
            assertTrue(vigilante.noSeDuerme.value)
            // Nada espera en la otra. Se sabe en el siguiente sondeo de la bandeja (10 s), sin esperar la lectura de los folios.
            venue = "v2"; proxima = null
            advanceTimeBy(10_000); runCurrent()
            assertFalse("otra sucursal", vigilante.noSeDuerme.value)

            proxima = deHoy; vuelta()
            assertTrue(vigilante.noSeDuerme.value)
            conSesion = false
            advanceTimeBy(10_000); runCurrent()
            assertFalse("sin sesión", vigilante.noSeDuerme.value)
            vuelta()
            assertFalse(vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 si la sucursal cambia a media vuelta, lo de la anterior no la deja prendida`() {
        proxima = deHoy
        prueba { vigilante ->
            alContestar = { venue = "v2" }
            vigilante.sondearFoliosYa(); runCurrent()
            assertFalse("cambió mientras contestaba el SERVIDOR", vigilante.noSeDuerme.value)

            alContestar = {}; vuelta()
            assertTrue(vigilante.noSeDuerme.value)
            impresoraDeCocina = { venue = "v3"; true }
            vigilante.sondearFoliosYa(); runCurrent()
            assertFalse("cambió mientras se preguntaba por la impresora", vigilante.noSeDuerme.value)

            impresoraDeCocina = { true }; vuelta()
            assertTrue(vigilante.noSeDuerme.value)
            alContestar = { venue = null }
            vigilante.sondearFoliosYa(); runCurrent()
            assertFalse("se cerró la sesión mientras contestaba el SERVIDOR", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 una lectura fallida conserva lo ultimo, y pasada la medianoche se apaga`() {
        proxima = deHoy
        prueba { vigilante ->
            conRed = false; vuelta()
            assertTrue("sin red", vigilante.noSeDuerme.value)
            ahora = Instant.parse("2026-12-25T05:59:00Z"); vuelta()
            assertTrue("23:59 del mismo día", vigilante.noSeDuerme.value)
            ahora = Instant.parse("2026-12-25T06:00:00Z"); vuelta()
            assertFalse("00:00 del siguiente", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P2 al abrir sin red cuenta la lista guardada en el aparato`() {
        conRed = false
        atrasoDelReloj = Duration.ZERO // sin haber leído nada, la única hora es la del aparato
        guardada = lista(deHoy)
        prueba { vigilante -> assertTrue(vigilante.noSeDuerme.value) }
    }

    @Test
    fun `P1 sin una de hoy no se pregunta ni por la impresora, tampoco con un servidor viejo`() = prueba { vigilante ->
        repeat(3) { vuelta() }
        proxima = "2026-12-25T14:45:00Z"; vuelta()
        conRed = false; vuelta()
        assertFalse(vigilante.noSeDuerme.value)
        assertEquals("preguntar puede volver a bajar la configuración de impresoras", 0, preguntasPorLaImpresora)
    }

    @Test
    fun `P2 si preguntar por la impresora truena, queda como hoy y el vigilante sigue`() {
        proxima = deHoy
        impresoraDeCocina = { error("configuración ilegible") }
        prueba { vigilante ->
            assertFalse(vigilante.noSeDuerme.value)
            impresoraDeCocina = { true }; vuelta()
            assertTrue(vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P2 si la app se va a segundo plano mientras pregunta por la impresora, conserva lo ultimo`() {
        proxima = deHoy
        prueba { vigilante ->
            impresoraDeCocina = { awaitCancellation() } // bajando la configuración de impresoras
            vuelta()
            assertEquals(2, preguntasPorLaImpresora)
            vigilante.onStop(owner); runCurrent()
            assertTrue("si no, al volver la pantalla puede apagarse antes de la primera lectura", vigilante.noSeDuerme.value)
        }
    }

    // El que se paga al llegar: nada espera todavía su hora, pero en cuanto lo cobren sale su comanda, y la caja tiene que estar despierta.

    /** Clase que sale a las 09:00 del negocio: cuenta toda la mañana y hasta las 09:30. */
    @Test
    fun `P1 con uno de hoy por pagar o que espera a que llegue no se duerme hasta media hora despues de su salida`() {
        val salen = "2026-12-24T15:00:00Z"
        for (caso in listOf("por pagar", "al llegar")) {
            ahora = Instant.parse("2026-12-24T12:00:00Z")
            porPagar = if (caso == "por pagar") listOf(null, salen) else emptyList()
            alLlegar = if (caso == "al llegar") listOf(salen to null) else emptyList()
            prueba { vigilante ->
                assertTrue("$caso, desde las 6:00", vigilante.noSeDuerme.value)
                ahora = Instant.parse("2026-12-24T15:29:30Z"); vuelta()
                assertTrue("$caso, a las 9:29: todavía pueden pasar", vigilante.noSeDuerme.value)
                pasan(300)
                assertFalse("$caso: media hora después ya nadie lo espera", vigilante.noSeDuerme.value)
            }
        }
    }

    @Test
    fun `P1 no la prenden los de manana, los que no son de salida ni los que ya no van`() {
        porPagar = listOf(null, "2026-12-25T15:00:00Z")
        alLlegar = listOf("2026-12-25T15:00:00Z" to null) + DesenlaceDeGuardado.entries.map { "2026-12-24T15:00:00Z" to it }
        prueba { vigilante ->
            assertFalse(vigilante.noSeDuerme.value)
            assertEquals("y sin uno de hoy no se pregunta por la impresora", 0, preguntasPorLaImpresora)
        }
    }

    /** Lo cobran a las 9:10, ya pasada su hora: deja de estar por pagar y su comanda sale enseguida. */
    @Test
    fun `P1 lo cobran despues de su hora y sigue prendida mientras sale su comanda`() {
        ahora = Instant.parse("2026-12-24T15:10:00Z")
        porPagar = listOf("2026-12-24T15:00:00Z")
        prueba { vigilante ->
            porPagar = emptyList(); pasan(30)
            assertTrue("el SERVIDOR la suelta en su siguiente vuelta", vigilante.noSeDuerme.value)
            comandas = listOf("f0"); pasan(600)
            assertTrue("no ha salido", vigilante.noSeDuerme.value)
            comandas = emptyList(); pasan(300)
            assertFalse("ya salió", vigilante.noSeDuerme.value)
        }
    }

    // Cuando el SERVIDOR la suelta, su hora ya no viene y llega su comanda; si se atrasa, su hora deja de venir antes. La caja que la va a imprimir la
    // reclama: 90 s no viene, y si su papel no salió, vuelve.

    @Test
    fun `P1 el servidor deja de decir su hora sin haberla soltado, sigue prendida 5 min y a los 6 se apaga`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = null
            repeat(9) { pasan(30); assertTrue("su comanda todavía puede llegar", vigilante.noSeDuerme.value) }
            pasan(90)
            assertFalse("nunca llegó", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 su hora desaparece y su comanda llega a los 2 min, sigue prendida hasta que sale`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = null; pasan(120)
            assertTrue("se atrasó en soltarla", vigilante.noSeDuerme.value)
            comandas = listOf("c1"); pasan(600)
            assertTrue("no ha salido", vigilante.noSeDuerme.value)
            comandas = emptyList(); pasan(300)
            assertFalse("ya salió", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 sin red mas de 5 min, al volver todavia se espera su comanda`() {
        proxima = deHoy
        prueba { vigilante ->
            conRed = false; pasan(600)
            conRed = true; proxima = null; pasan(30)
            assertTrue("si el caído era el SERVIDOR, apenas la va a soltar", vigilante.noSeDuerme.value)
            conRed = false; pasan(600)
            conRed = true; comandas = listOf("c1"); pasan(30)
            assertTrue("la primera lectura ya la trae", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 se solto y su comanda no ha salido, sigue prendida`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = null; comandas = listOf("c1"); pasan(30)
            assertTrue("apenas se va a imprimir", vigilante.noSeDuerme.value)
            comandas = emptyList()
            repeat(4) { pasan(30); assertTrue("reclamada: no se sabe si salió", vigilante.noSeDuerme.value) }
            comandas = listOf("c1"); pasan(600)
            assertTrue("no salió: espera otro intento", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 ya salio su comanda, se apaga`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = null; comandas = listOf("c1"); pasan(30)
            comandas = emptyList(); pasan(300)
            assertFalse("ningún reclamo dura 5 min", vigilante.noSeDuerme.value)
            comandas = listOf("c2"); pasan(30)
            assertFalse("una comanda sola no la vuelve a prender", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 a la medianoche se apaga aunque la comanda siga atorada`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = null; comandas = listOf("c1"); pasan(30)
            ahora = Instant.parse("2026-12-25T05:59:00Z"); vuelta()
            assertTrue("23:59 del mismo día", vigilante.noSeDuerme.value)
            ahora = Instant.parse("2026-12-25T06:00:00Z"); vuelta()
            assertFalse("00:00 del siguiente", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 al cambiar de sucursal o cerrar la sesion con una comanda atorada se apaga`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = null; comandas = listOf("c1"); pasan(30)
            assertTrue(vigilante.noSeDuerme.value)
            venue = "v2"; pasan(30)
            assertFalse("la otra trae su propia comanda y ninguna salida", vigilante.noSeDuerme.value)

            proxima = deHoy; pasan(30)
            assertTrue(vigilante.noSeDuerme.value)
            proxima = null; alAplicar = { venue = null }
            vigilante.sondearFoliosYa(); runCurrent()
            assertFalse("se cerró la sesión mientras se aplicaba la lista", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 una comanda por imprimir sin que hubiera una salida no la prende`() {
        comandas = listOf("c1") // un pagado en línea que no espera a nadie
        prueba { vigilante ->
            repeat(3) { pasan(30); assertFalse("como hoy", vigilante.noSeDuerme.value) }
            conRed = false; pasan(30)
            assertFalse("sin red, igual", vigilante.noSeDuerme.value)
            assertEquals(0, preguntasPorLaImpresora)
        }
    }

    @Test
    fun `P1 con otra esperando para manana, la de hoy cuenta hasta que sale su comanda`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = "2026-12-25T14:45:00Z"; comandas = listOf("c1"); pasan(30)
            assertTrue("la lista ya sólo dice la hora de mañana", vigilante.noSeDuerme.value)
            comandas = emptyList(); pasan(300)
            assertFalse("ya salió, y la de mañana no cuenta", vigilante.noSeDuerme.value)
        }
    }

    @Test
    fun `P1 sin red no se da por impresa`() {
        proxima = deHoy
        prueba { vigilante ->
            proxima = null; comandas = listOf("c1"); pasan(30)
            comandas = emptyList(); pasan(30)
            conRed = false; pasan(600)
            assertTrue("sin una lectura buena no se sabe si salió", vigilante.noSeDuerme.value)
            conRed = true; pasan(30)
            assertFalse("ya no falta", vigilante.noSeDuerme.value)
        }
    }

    /** El que arma Hilt: le pregunta a la misma pieza que saca la comanda y usa el reloj del aparato. */
    @Test
    fun `P1 en produccion pregunta por la impresora a quien saca la comanda, y donde no hay comandas tampoco se duerme`() = runBlocking {
        for (hayCocina in listOf(true, false)) enProduccion(hayCocina, sinComandas = !hayCocina)
    }

    private suspend fun enProduccion(hayCocina: Boolean, sinComandas: Boolean) {
        val hora = Instant.now()
        val repositorio = mockk<OnlineOrdersRepository>()
        coEvery { repositorio.inbox(any(), any(), any()) } returns Result.success(bandeja(hora))
        coEvery { repositorio.porPagar(any(), any(), any(), any(), any()) } returns Result.success(lista(hora.toString()))
        val impresion = mockk<ImpresionDePedidoEnLinea>(relaxed = true)
        coEvery { impresion.hayCocinaConfirmada() } returns hayCocina
        every { impresion.sinComandas() } returns sinComandas
        val vigilante = VigilanteDePedidosEnLinea(
            repositorio, mockk<RoleManager>(relaxed = true) { every { canReadOnlineOrders } returns true }, mockk(relaxed = true),
            mockk<SecureStorage>(relaxed = true) { every { venueId } returns "v1"; every { accessToken } returns "t" },
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), impresion, mockk(relaxed = true),
        )
        vigilante.onStart(owner)
        try {
            assertTrue(withTimeout(10_000) { vigilante.noSeDuerme.first { it } })
        } finally {
            vigilante.onStop(owner)
        }
    }
}
