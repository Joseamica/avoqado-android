package com.avoqado.pos.onlineorders

import androidx.lifecycle.LifecycleOwner
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.onlineorders.domain.ComandaPorImprimir
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.ReclamoDeImpresion
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.PrintConfig
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a5bfc2b4:D1 · La comanda de un pedido de salida que no salió la dice TODA caja prendida, no sólo la que lo cobró o tocó «Preparar ya»: a la hora
 * de la clase nadie está cobrando. Con el vigilante y la impresión de verdad contra un SERVIDOR falso y el reloj virtual, en segundos desde [INICIO]:
 * la clase sale en el 600, el SERVIDOR suelta el pedido en el 610 y la franja sale en el 750 (2 min 30 s).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ComandaDeSalidaSinSalirTest {

    private enum class Red { BUENA, SIN_INTERNET, ERROR_5XX, RECHAZO_4XX, NO_DISPONIBLE }

    private class Pedido(val id: String, val sale: Long? = SU_HORA, val esDeSalida: Boolean = true) {
        /** Cuándo lo suelta el SERVIDOR: en los segundos 10 y 40 de cada minuto. El que no es de salida pide su comanda desde el principio. */
        var suelto: Long? = if (esDeSalida) sale?.let { it + Math.floorMod(10_000L - it, 30_000L) } else 0L
        var reclamadaEn: Long? = null
        var impresa = false
        var listo = false

        /** La pide 2 h, si no ha salido y nadie la tiene apartada (90 s). */
        fun laPide(t: Long) = !impresa && suelto.let { it != null && t in it until it + 7_200_000L } && reclamadaEn.let { it == null || t - it >= 90_000L }
    }

    private class Servidor(private val prueba: TestScope, vararg pedidos: Pedido) {
        val pedidos = pedidos.toList()
        val ahora: Long get() = prueba.testScheduler.currentTime

        fun fila(p: Pedido) = OnlineOrder(
            orderId = p.id, onlineOrderId = "o-${p.id}", orderNumber = p.id.uppercase(),
            status = if (p.listo) OnlineOrderStatus.READY else OnlineOrderStatus.ACCEPTED, paymentMode = "PAY_AT_PICKUP", paymentStatus = "PAID",
            customerName = "Ana", customerPhone = null, note = null, createdAt = INICIO, acceptDeadlineAt = null, estimatedReadyAt = null,
            totalCents = 9_000, remainingCents = 0, needsPrint = p.laPide(ahora),
            items = listOf(OnlineOrderItem("prod-1", "cat-1", "Shake", 1, null, emptyList())), esDeSalida = p.esDeSalida,
            salida = if (p.esDeSalida && p.suelto.let { it == null || ahora < it }) SalidaDeClase(INICIO.plusMillis(SU_HORA), "Yoga", p.sale?.let(INICIO::plusMillis)) else null,
        )

        fun lista() = ListaPorPagar(
            disponible = true, showTile = true, pollSeconds = 30, counts = ConteosPorPagar(0, pedidos.size), porPagar = emptyList(),
            porEntregar = pedidos.map(::fila), nextCursors = CursoresPorPagar(null, null),
            comandasPorImprimir = pedidos.filter { it.laPide(ahora) }.map { ComandaPorImprimir(it.id, it.id.uppercase()) },
            horaDelServidor = INICIO.plusMillis(ahora),
        )

        private fun de(id: String) = pedidos.first { it.id == id }
        fun reclama(id: String): Boolean = de(id).let { p -> p.laPide(ahora).also { if (it) p.reclamadaEn = ahora } }
        fun confirma(id: String) { de(id).impresa = true }
    }

    private class Caja(
        private val prueba: TestScope,
        private val servidor: Servidor,
        private val impresora: Boolean = true,
        private val tarda: Long = 5_000,
        private val pantalla: Boolean = false,
        private val relojCorrido: Long = 0,
    ) {
        var red = Red.BUENA
        var papel: (String) -> EstadoDeComanda = { EstadoDeComanda.Salio }
        var puedeReclamar = true
        var confirma = true
        var venue = "v1"
        var sesion = true
        var guardada: ListaPorPagar? = null
        var lecturas = 0
        var intentos = 0

        /** Todo lo que la franja llegó a decir, aunque haya sido un instante. */
        val dicho = mutableListOf<String>()

        /** El reloj de pared de la caja, que puede estar mal. */
        private val pared get() = INICIO.toEpochMilli() + servidor.ahora + relojCorrido
        private val sucursal get() = venue.takeIf { sesion }

        private val repositorio = mockk<OnlineOrdersRepository>().also { repo ->
            coEvery { repo.reclamarComanda(any(), any(), any()) } coAnswers { ReclamoDeImpresion(red == Red.BUENA && puedeReclamar && servidor.reclama(firstArg())) }
            coEvery { repo.confirmPrint(any(), any(), any()) } coAnswers { (red == Red.BUENA && confirma).also { if (it) servidor.confirma(firstArg()) } }
        }

        val impresion = ImpresionDePedidoEnLinea(
            repositorio = repositorio, hayImpresoraDeCocina = { impresora }, venueId = { sucursal },
            despachar = { _, _, folio, _, _, _ -> intentos++; delay(tarda); papel(folio) },
            reloj = { pared }, relojMonotono = { 7_000_000L + servidor.ahora }, enPantalla = { pantalla },
        )

        val vigilante = VigilanteDePedidosEnLinea(
            consultar = { _, _ -> contesta(Inbox(INICIO.plusMillis(servidor.ahora), 0, 0, 0, emptyList(), storeOff = false, truncated = false, nextCursor = null)) },
            puedeLeer = { sesion }, tienePlan = { true }, sonar = {}, scope = prueba.backgroundScope, venueActual = { sucursal },
            consultarPorPagar = { _, _ -> lecturas++; if (red == Red.NO_DISPONIBLE) Result.success(SIN_LISTA) else contesta(servidor.lista()) },
            puedeCobrar = { true }, foliosGuardados = { guardada }, seVe = { true }, imprimirComanda = { impresion.imprimirSiToca(it, "dev") },
            puedeImprimirComanda = impresion::puedeIntentar, descansarComanda = impresion::descansar,
            retirarAvisosDeOtrasSucursales = impresion::retirarAvisosDeOtrasSucursales, revisarAdelantados = impresion::revisarAdelantados,
            anotarSalidas = impresion::anotarSalidas, revisarSinLista = impresion::revisarSinLista, ventanaActiva = { true }, hayCocina = { impresora },
            ahoraMs = { pared },
        )

        init {
            prueba.backgroundScope.launch { impresion.incompletas.collect { lista -> dicho += lista.map { it.pedido.orderId } } }
        }

        private fun <T> contesta(dato: T): Result<T> = when (red) {
            Red.BUENA -> Result.success(dato)
            Red.SIN_INTERNET -> Result.failure(IOException("sin internet"))
            else -> Result.failure(IllegalStateException("HTTP $red"))
        }

        fun prende() { vigilante.onStart(DUENO); prueba.runCurrent() }
        fun duerme() = vigilante.onStop(DUENO)

        /** Las que dicen «no salió en esta caja» (las que salieron a medias traen qué impresora faltó). */
        val franja get() = impresion.incompletas.value.filter { it.faltan.isEmpty() }.map { it.pedido.orderId }
    }

    private fun prueba(vararg pedidos: Pedido, cuerpo: TestScope.(Servidor) -> Unit) = runTest { cuerpo(Servidor(this, *pedidos)) }
    private fun TestScope.hasta(segundo: Long) { advanceTimeBy(segundo * 1_000 - testScheduler.currentTime); runCurrent() }
    private fun ocho() = Array(8) { Pedido("p${it + 1}") }

    @Test
    fun `P1 si su papel falla aqui se dice ya, lo haya cobrado quien lo haya cobrado`() = prueba(Pedido("p1"), Pedido("n1", esDeSalida = false)) { servidor ->
        val caja = Caja(this, servidor).apply { papel = SIN_PAPEL; prende() }
        hasta(634)
        assertEquals(NADA, caja.dicho)
        hasta(635)
        assertEquals(listOf("p1"), caja.franja)
        hasta(1500)
        assertEquals("el que no es de salida no avisa, como hoy", setOf("p1"), caja.dicho.toSet())
    }

    @Test
    fun `P1 Entendido es para siempre en esa caja, aunque vuelva a fallar o la sigan pidiendo`() = prueba(Pedido("p1")) { servidor ->
        val caja = Caja(this, servidor).apply { papel = SIN_PAPEL; prende() }
        hasta(640)
        assertEquals(listOf("p1"), caja.franja)
        caja.impresion.entendido("p1")
        runCurrent()
        caja.dicho.clear()
        val antes = caja.intentos
        hasta(1500)
        assertTrue("la siguió intentando", caja.intentos > antes)
        assertEquals(NADA, caja.dicho)
    }

    @Test
    fun `P1 si nadie la saca se dice a los 2 min 30 s de su hora, y se quita sola cuando otra caja la saca`() = prueba(Pedido("p1"), Pedido("n1", esDeSalida = false)) { servidor ->
        val sinImpresora = Caja(this, servidor, impresora = false).apply { prende() }
        val sinPermiso = Caja(this, servidor).apply { puedeReclamar = false; prende() }
        hasta(749)
        assertEquals(NADA, sinImpresora.dicho + sinPermiso.dicho)
        hasta(750)
        assertEquals(listOf("p1"), sinImpresora.franja)
        assertEquals(listOf("p1"), sinPermiso.franja)
        hasta(760)
        Caja(this, servidor).prende()
        hasta(780)
        assertEquals(NADA, sinImpresora.franja + sinPermiso.franja)
    }

    @Test
    fun `P1 si otra caja la saca antes de los 2 min 30 s no se dice nunca`() = prueba(Pedido("p1")) { servidor ->
        val deJunto = Caja(this, servidor, impresora = false).apply { prende() }
        hasta(690)
        Caja(this, servidor).prende()
        hasta(1500)
        assertTrue(servidor.pedidos.single().impresa)
        assertEquals(NADA, deJunto.dicho)
    }

    @Test
    fun `P1 una PAX dormida que saca ocho, uno por uno, no alarma a la tablet de junto`() = prueba(*ocho()) { servidor ->
        val tablet = Caja(this, servidor, impresora = false)
        val pax = Caja(this, servidor, tarda = 5_600)
        hasta(15)
        tablet.prende()
        hasta(645)
        pax.prende()
        hasta(676)
        assertTrue("a los 75 s de su hora todavía faltan papeles", servidor.pedidos.any { !it.impresa })
        hasta(1500)
        assertTrue(servidor.pedidos.all { it.impresa })
        assertEquals(NADA, tablet.dicho + pax.dicho)
    }

    @Test
    fun `P1 sin poder leer la lista desde antes de su hora se dice a los 2 min 30 s, y se quita sola al volver la red y salir`() {
        for (falla in listOf(Red.SIN_INTERNET, Red.ERROR_5XX, Red.RECHAZO_4XX)) prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            caja.red = falla
            hasta(749)
            assertEquals("$falla", NADA, caja.dicho)
            hasta(750)
            assertEquals("$falla", listOf("p1"), caja.franja)
            hasta(765)
            caja.red = Red.BUENA
            hasta(776)
            assertTrue("$falla", servidor.pedidos.single().impresa)
            assertEquals("$falla", NADA, caja.franja)
            caja.dicho.clear()
            hasta(1500)
            assertEquals("$falla", NADA, caja.dicho)
        }
    }

    @Test
    fun `P1 con un 403 o un 404 tambien, sin ponerse a consultar cada 10 s`() {
        prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            caja.red = Red.NO_DISPONIBLE
            hasta(330)
            val antes = caja.lecturas
            hasta(749)
            assertEquals(NADA, caja.dicho)
            hasta(750)
            assertEquals(listOf("p1"), caja.franja)
            assertEquals("una sola lectura más: la de cuando toca avisar", antes + 1, caja.lecturas)
        }
        prueba(Pedido("p1", sale = 72_000_000)) { servidor -> // faltan 20 h
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            caja.red = Red.NO_DISPONIBLE
            val antes = caja.lecturas
            hasta(3_905)
            assertTrue("en una hora leyó ${caja.lecturas - antes} veces", caja.lecturas - antes <= 7)
        }
    }

    @Test
    fun `P1 si la red se cae con ella ya por imprimir tambien se dice, y si ya habia salido no`() {
        prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor, impresora = false).apply { prende() }
            hasta(640)
            caja.red = Red.SIN_INTERNET
            hasta(749)
            assertEquals(NADA, caja.dicho)
            hasta(750)
            assertEquals(listOf("p1"), caja.franja)
        }
        prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor, impresora = false).apply { prende() }
            Caja(this, servidor).prende() // la saca en el 635
            hasta(670)
            caja.red = Red.SIN_INTERNET
            hasta(1500)
            assertEquals(NADA, caja.dicho)
        }
    }

    @Test
    fun `P1 manda la hora del SERVIDOR aunque el reloj de la caja este mal`() {
        for (corrido in listOf(-20 * 60_000L, 20 * 60_000L)) prueba(Pedido("p1")) { servidor ->
            val sinRed = Caja(this, servidor, relojCorrido = corrido).apply { prende() }
            val sinImpresora = Caja(this, servidor, impresora = false, relojCorrido = corrido).apply { prende() }
            hasta(305)
            sinRed.red = Red.SIN_INTERNET
            hasta(749)
            assertEquals("$corrido", NADA, sinRed.dicho + sinImpresora.dicho)
            hasta(750)
            assertEquals("$corrido", listOf("p1"), sinRed.franja)
            assertEquals("$corrido", listOf("p1"), sinImpresora.franja)
        }
    }

    @Test
    fun `P1 la devuelta completa que espera nunca se dice`() = prueba(Pedido("p1", sale = null)) { servidor ->
        val conRed = Caja(this, servidor).apply { prende() }
        val sinRed = Caja(this, servidor).apply { prende() }
        hasta(305)
        sinRed.red = Red.SIN_INTERNET
        hasta(14_400)
        assertEquals(NADA, conRed.dicho + sinRed.dicho)
    }

    @Test
    fun `P1 al cambiar de sucursal o cerrar la sesion se olvida todo`() {
        for (cambio in listOf<Caja.() -> Unit>({ venue = "v2" }, { sesion = false })) prueba(Pedido("p1")) { servidor ->
            val esperando = Caja(this, servidor, impresora = false).apply { prende() }
            val avisando = Caja(this, servidor, impresora = false).apply { prende() }
            hasta(640)
            esperando.red = Red.SIN_INTERNET
            esperando.cambio()
            hasta(750)
            assertEquals(listOf("p1"), avisando.franja)
            avisando.red = Red.SIN_INTERNET
            avisando.cambio()
            hasta(761)
            assertEquals(NADA, avisando.franja)
            hasta(1500)
            assertEquals(NADA, esperando.dicho + avisando.franja)
        }
    }

    @Test
    fun `P1 ocho a la vez se dicen todas`() = prueba(*ocho()) { servidor ->
        val caja = Caja(this, servidor, impresora = false).apply { prende() }
        hasta(750)
        assertEquals(servidor.pedidos.map { it.id }, caja.franja)
    }

    @Test
    fun `P1 con pantalla de cocina y red calla, y sin red avisa hasta que vuelve`() = prueba(Pedido("p1")) { servidor ->
        fun conPantalla() = Caja(this, servidor, impresora = false, pantalla = true).apply { prende() }
        val conRed = conPantalla()
        val sinRed = conPantalla()
        val yaLaTenia = conPantalla()
        hasta(305)
        sinRed.red = Red.SIN_INTERNET
        hasta(640) // el SERVIDOR ya la soltó: la pantalla de cocina la tiene
        yaLaTenia.red = Red.SIN_INTERNET
        hasta(750)
        assertEquals(listOf("p1"), sinRed.franja)
        hasta(765)
        sinRed.red = Red.BUENA
        hasta(770)
        assertEquals(NADA, sinRed.franja)
        hasta(1500)
        assertEquals(NADA, conRed.dicho + yaLaTenia.dicho)
    }

    @Test
    fun `P1 Preparar ya avisa en esta caja a los 45 s, como hoy, y en las demas a los 2 min 30 s de que se solto`() = prueba(Pedido("p1")) { servidor ->
        val esta = Caja(this, servidor, impresora = false).apply { prende() }
        val otra = Caja(this, servidor, impresora = false).apply { prende() }
        hasta(300)
        val p1 = servidor.pedidos.single()
        esta.impresion.adelantadoAqui(servidor.fila(p1))
        p1.suelto = 300_000
        esta.vigilante.sondearFoliosYa()
        hasta(344)
        assertEquals(NADA, esta.dicho)
        hasta(375)
        assertEquals(listOf("p1"), esta.franja)
        hasta(479)
        assertEquals(NADA, otra.dicho)
        hasta(480)
        assertEquals(listOf("p1"), otra.franja)
    }

    @Test
    fun `P1 la que ya salio aqui no se dice aunque su confirmacion se pierda y la copia falle`() = prueba(Pedido("p1")) { servidor ->
        val caja = Caja(this, servidor).apply { confirma = false; prende() }
        hasta(640)
        caja.papel = SIN_PAPEL
        val antes = caja.intentos
        hasta(1500)
        assertTrue("la volvió a sacar", caja.intentos > antes)
        assertEquals(NADA, caja.dicho)
    }

    @Test
    fun `P1 al arrancar sin red la copia guardada tambien cuenta, y la de ayer no`() = prueba(Pedido("p1")) { servidor ->
        hasta(280)
        val copia = servidor.lista()
        hasta(400)
        fun conCopiaDeHace(minutos: Long) = Caja(this, servidor).apply { red = Red.SIN_INTERNET; guardada = copia.copy(guardadoHaceMin = minutos); prende() }
        val deHoy = conCopiaDeHace(2)
        val deAyer = conCopiaDeHace(1_440)
        hasta(749)
        assertEquals(NADA, deHoy.dicho)
        hasta(750)
        assertEquals(listOf("p1"), deHoy.franja)
        hasta(1500)
        assertEquals(NADA, deAyer.dicho)
    }

    @Test
    fun `P1 la tablet que despierta tarde saca las suyas antes de decir que no salieron`() {
        for (tardaElWifi in listOf(false, true)) prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            if (tardaElWifi) {
                hasta(65)
                caja.red = Red.SIN_INTERNET // un corte de la mañana, ya pasado
                hasta(125)
                caja.red = Red.BUENA
            }
            hasta(500)
            caja.duerme()
            hasta(900)
            if (tardaElWifi) caja.red = Red.SIN_INTERNET
            caja.prende()
            hasta(919)
            caja.red = Red.BUENA
            hasta(1500)
            assertTrue(servidor.pedidos.single().impresa)
            assertEquals("tarda el WiFi: $tardaElWifi", NADA, caja.dicho)
        }
    }

    @Test
    fun `P1 la que alguien marco Listo ya no dice preparala, y lo que falto en una impresora se queda`() {
        prueba(Pedido("p1"), Pedido("p2")) { servidor ->
            val caja = Caja(this, servidor, impresora = false).apply { prende() }
            hasta(700)
            servidor.pedidos[0].listo = true
            hasta(755)
            assertEquals(listOf("p2"), caja.franja)
            servidor.pedidos[1].listo = true
            hasta(780)
            assertEquals(NADA, caja.franja)
            hasta(1500)
            assertEquals(setOf("p2"), caja.dicho.toSet())
        }
        prueba(Pedido("p1")) { servidor ->
            val enBarra = TrabajoPendiente(
                planes = emptyList(), config = PrintConfig(), orderNumber = "P1", orderType = "", serverName = null, comboNames = emptyMap(), venueId = "v1", orderId = "p1",
            )
            val caja = Caja(this, servidor).apply {
                papel = { EstadoDeComanda.NoSalio(listOf("Barra"), "no contesta", it, enBarra, algoSalio = true) }
                confirma = false
                prende()
            }
            hasta(640)
            caja.puedeReclamar = false
            servidor.pedidos.single().listo = true
            hasta(1500)
            assertEquals(listOf("Barra"), caja.impresion.incompletas.value.single().faltan)
        }
    }

    private companion object {
        /** El segundo 0, en el reloj del SERVIDOR. */
        val INICIO: Instant = Instant.parse("2026-12-24T14:00:00Z")
        const val SU_HORA = 600_000L
        val NADA = emptyList<String>()
        val DUENO = mockk<LifecycleOwner>(relaxed = true)
        val SIN_PAPEL: (String) -> EstadoDeComanda = { EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", it) }

        /** Un 403 o un 404: «no disponible», y la siguiente lectura en 10 min. */
        val SIN_LISTA = ListaPorPagar(false, false, 600, ConteosPorPagar(0, 0), emptyList(), emptyList(), CursoresPorPagar(null, null))
    }
}
