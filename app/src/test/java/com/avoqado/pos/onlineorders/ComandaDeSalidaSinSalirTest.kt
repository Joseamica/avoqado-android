package com.avoqado.pos.onlineorders

import androidx.lifecycle.LifecycleOwner
import com.avoqado.pos.onlineorders.data.ImpresionDePedidoEnLinea
import com.avoqado.pos.onlineorders.data.OnlineOrdersRepository
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.onlineorders.domain.ComandaPorImprimir
import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.Inbox
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.OnlineOrderItem
import com.avoqado.pos.onlineorders.domain.OnlineOrderStatus
import com.avoqado.pos.onlineorders.domain.ReclamoDeImpresion
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.presentation.textoDeLasComandasIncompletas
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:a5bfc2b4:D1 · La comanda de un pedido de salida que no salió la dice TODA caja prendida, no sólo la que lo cobró o tocó «Preparar ya»: a la hora
 * de la clase nadie está cobrando. Con el vigilante y la impresión de verdad contra un SERVIDOR falso y el reloj virtual, en segundos desde [INICIO]:
 * la clase sale en el 600, el SERVIDOR suelta el pedido en el 610 y la franja sale en el 750 (2 min 30 s).
 * Luego, la que sí salió pero cuya confirmación se quedó sin respuesta: se vuelve a confirmar, no a imprimir. Y al final (hz:be9ff982:D1), la de uno
 * pagado en línea que espera a que la clienta llegue: la vigila la caja donde se tocó «Ya llegó».
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ComandaDeSalidaSinSalirTest {

    private enum class Red { BUENA, SIN_INTERNET, ERROR_5XX, COLGADO, RECHAZO_4XX, NO_DISPONIBLE }

    private class Pedido(val id: String, val sale: Long? = SU_HORA, val esDeSalida: Boolean = true) {
        /** Cuándo lo suelta el SERVIDOR: en los segundos 10 y 40 de cada minuto. El que no es de salida pide su comanda desde el principio. */
        var suelto: Long? = if (esDeSalida) sale?.let { it + Math.floorMod(10_000L - it, 30_000L) } else 0L
        var pagado = true

        /** A qué hora sale la clase: el estudio la puede mover. */
        var clase = SU_HORA
        var reclamadaEn: Long? = null
        var reclamadaPor: Caja? = null
        var reclamos = 0
        var impresa = false
        var listo = false

        /** Todavía nadie lo paga: el SERVIDOR no lo suelta y dice a qué hora se prepararía. */
        fun porPagar() = apply { pagado = false; suelto = null }

        /** hz:be9ff982:D1: ya pagado en línea, espera a que la clienta llegue: ni está en «Por entregar» ni se pide su comanda. */
        fun esperaALaClienta() = apply { suelto = null }

        /** El SERVIDOR ya sabe que se pagó: lo suelta a su hora o, si ya pasó, en su siguiente vuelta. */
        fun sePaga(t: Long) { pagado = true; suelto = maxOf(t, sale!!).let { it + Math.floorMod(10_000L - it, 30_000L) } }

        /** La pide 2 h, si no ha salido y nadie la tiene apartada (90 s). */
        fun laPide(t: Long) = !impresa && suelto.let { it != null && t in it until it + 7_200_000L } && reclamadaEn.let { it == null || t - it >= 90_000L }
    }

    private class Servidor(private val prueba: TestScope, vararg pedidos: Pedido) {
        val pedidos = pedidos.toList()
        val ahora: Long get() = prueba.testScheduler.currentTime

        fun fila(p: Pedido) = OnlineOrder(
            orderId = p.id, onlineOrderId = "o-${p.id}", orderNumber = p.id.uppercase(),
            status = if (p.listo) OnlineOrderStatus.READY else OnlineOrderStatus.ACCEPTED,
            // De los que no son de salida, el SERVIDOR sólo lista los de tarjeta que nadie acepta.
            paymentMode = if (p.esDeSalida) "PAY_AT_PICKUP" else "CARD_ONLINE", requiresAcceptance = false,
            paymentStatus = if (p.pagado) "PAID" else "PENDING",
            customerName = "Ana", customerPhone = null, note = null, createdAt = INICIO, acceptDeadlineAt = null, estimatedReadyAt = null,
            totalCents = 9_000, remainingCents = if (p.pagado) 0 else 9_000, needsPrint = p.laPide(ahora),
            items = listOf(OnlineOrderItem("prod-1", "cat-1", "Shake", 1, null, emptyList())), esDeSalida = p.esDeSalida,
            salida = if (p.esDeSalida && p.suelto.let { it == null || ahora < it }) p.sale?.let(INICIO::plusMillis).let {
                SalidaDeClase(INICIO.plusMillis(p.clase), "Yoga", sale = it.takeIf { p.pagado }, prepararA = it.takeUnless { p.pagado })
            } else null,
        )

        fun lista() = ListaPorPagar(
            disponible = true, showTile = true, pollSeconds = 30, counts = ConteosPorPagar(pedidos.count { !it.pagado }, pedidos.count { it.pagado }),
            porPagar = pedidos.filter { !it.pagado }.map(::fila), porEntregar = pedidos.filter { it.pagado && (it.esDeSalida || it.suelto != null) }.map(::fila), nextCursors = CursoresPorPagar(null, null),
            comandasPorImprimir = pedidos.filter { it.laPide(ahora) }.map { ComandaPorImprimir(it.id, it.id.uppercase()) },
            horaDelServidor = INICIO.plusMillis(ahora), alLlegar = if (pedidos.any { it.pagado && !it.esDeSalida && it.suelto == null }) listOf(RENGLON) else emptyList(),
            // Como el de verdad (PROXIMA_SALIDA_VENCIDA_MS): la primera de las pagadas, hasta 45 s después de su hora.
            proximaSalida = pedidos.filter { it.pagado && it.esDeSalida }.mapNotNull { it.sale }.filter { ahora < it + 45_000 }.minOrNull()?.let(INICIO::plusMillis),
        )

        private fun de(id: String) = pedidos.first { it.id == id }
        fun reclama(id: String, caja: Caja): Boolean = de(id).let { p ->
            p.laPide(ahora).also { if (it) { p.reclamadaEn = ahora; p.reclamadaPor = caja; p.reclamos++ } }
        }

        /** La sella si nadie lo había hecho y la última que la reclamó fue [caja], aunque ya pasaran los 90 s. */
        fun confirma(id: String, caja: Caja): Boolean = de(id).let { p -> (!p.impresa && p.reclamadaPor === caja).also { if (it) p.impresa = true } }
    }

    private class Caja(
        private val prueba: TestScope,
        private val servidor: Servidor,
        var impresora: Boolean = true,
        private val tarda: Long = 5_000,
        private val pantalla: Boolean = false,
        private val relojCorrido: Long = 0,
        private val sinCocina: Boolean = false,
    ) {
        var red = Red.BUENA

        /** Su configuración de impresoras bajó bien del SERVIDOR. */
        var configBuena = true
        var papel: (String) -> EstadoDeComanda = { EstadoDeComanda.Salio }
        var puedeReclamar = true

        /** `false` = su confirmación no llega al SERVIDOR aunque haya red. */
        var confirma = true

        /** Llega y la sella, pero la respuesta no regresa. */
        var pierdeLaRespuesta = false
        var truena = false
        var venue = "v1"
        var sesion = true
        var guardada: ListaPorPagar? = null

        /** Lo cobrado en ESTA caja que el SERVIDOR no sabe: el efectivo en su cola y la tarjeta. */
        var efectivo = emptyMap<String, Long>()
        var tarjeta = emptyMap<String, Long>()
        var lecturas = 0
        var intentos = 0

        /** En orden: [LEE] la lista o el pedido que mandó confirmar. */
        val pasos = mutableListOf<String>()
        val confirmaciones get() = pasos.count { it != LEE }

        /** Todo lo que la franja llegó a decir, aunque haya sido un instante. */
        val dicho = mutableListOf<String>()

        /** El reloj de pared de la caja, que puede estar mal. */
        private val pared get() = INICIO.toEpochMilli() + servidor.ahora + relojCorrido
        private val sucursal get() = venue.takeIf { sesion }

        private val repositorio = mockk<OnlineOrdersRepository>().also { repo ->
            coEvery { repo.reclamarComanda(any(), any(), any()) } coAnswers { ReclamoDeImpresion(red == Red.BUENA && puedeReclamar && servidor.reclama(firstArg(), this@Caja)) }
            coEvery { repo.confirmPrint(any(), any(), any()) } coAnswers {
                pasos += firstArg<String>()
                if (truena) error("no debió escapar")
                if (red == Red.COLGADO) delay(PLAZO)
                when {
                    red in SIN_RESPUESTA || !confirma -> null
                    red != Red.BUENA -> false
                    else -> servidor.confirma(firstArg(), this@Caja).takeUnless { pierdeLaRespuesta }
                }
            }
        }

        val impresion = ImpresionDePedidoEnLinea(
            repositorio = repositorio, hayImpresoraDeCocina = { impresora }, venueId = { sucursal },
            despachar = { _, _, folio, _, _, _ -> intentos++; delay(tarda); papel(folio) },
            reloj = { pared }, relojMonotono = { 7_000_000L + servidor.ahora }, enPantalla = { pantalla },
            configSinDescargar = { !configBuena }, sinCocina = { sinCocina },
        )

        val vigilante = VigilanteDePedidosEnLinea(
            consultar = { _, _ -> contesta(Inbox(INICIO.plusMillis(servidor.ahora), 0, 0, 0, emptyList(), storeOff = false, truncated = false, nextCursor = null)) },
            puedeLeer = { sesion }, tienePlan = { true }, sonar = {}, scope = prueba.backgroundScope, venueActual = { sucursal },
            consultarPorPagar = { _, _ ->
                lecturas++
                pasos += LEE
                val lista = servidor.lista().let { if (venue == "v1") it else it.copy(porPagar = emptyList(), porEntregar = emptyList(), comandasPorImprimir = emptyList()) }
                if (red == Red.NO_DISPONIBLE) Result.success(SIN_LISTA) else contesta(lista)
            },
            puedeCobrar = { true }, efectivoEnCola = { efectivo }, positivosConTarjeta = { tarjeta }, foliosGuardados = { guardada }, seVe = { true },
            imprimirComanda = { impresion.imprimirSiToca(it, "dev") },
            puedeImprimirComanda = impresion::puedeIntentar, descansarComanda = impresion::descansar,
            retirarAvisosDeOtrasSucursales = impresion::retirarAvisosDeOtrasSucursales, revisarAdelantados = impresion::revisarAdelantados,
            anotarSalidas = impresion::anotarSalidas, revisarSinLista = impresion::revisarSinLista, ventanaActiva = { true },
            // Como en la app: preguntarlo en cada vuelta es lo que recuerda que la configuración ya bajó.
            hayCocina = { impresora || impresion.sinComandas() },
            confirmarLoQueYaSalio = { impresion.confirmarLoQueYaSalio("dev") }, ahoraMs = { pared },
        )

        init {
            prueba.backgroundScope.launch { impresion.incompletas.collect { lista -> dicho += lista.map { it.pedido.orderId } } }
        }

        private suspend fun <T> contesta(dato: T): Result<T> {
            if (red == Red.COLGADO) delay(PLAZO)
            return when (red) {
                Red.BUENA -> Result.success(dato)
                Red.SIN_INTERNET, Red.COLGADO -> Result.failure(IOException("sin internet"))
                else -> Result.failure(IllegalStateException("HTTP $red"))
            }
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
    fun `P1 la que ya salio aqui no se dice ni se repite aunque su confirmacion nunca llegue`() = prueba(Pedido("p1")) { servidor ->
        val caja = Caja(this, servidor).apply { confirma = false; prende() }
        hasta(1500)
        assertTrue("el SERVIDOR la siguió pidiendo cada 90 s", servidor.pedidos.single().reclamos > 5)
        assertEquals(1, caja.intentos)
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

    // MARK: - Un negocio sin impresora ni pantalla de cocina en el panel: se dice que ya es hora, no que su comanda no salió

    @Test
    fun `P1 sin cocina se dice a los 2 min 30 s de su hora, con red y sin ella, y Entendido o Listo la quitan`() = prueba(Pedido("p1"), Pedido("p2")) { servidor ->
        fun caja() = Caja(this, servidor, impresora = false, sinCocina = true).apply { prende() }
        val conRed = caja()
        val sinRed = caja()
        hasta(305)
        sinRed.red = Red.SIN_INTERNET
        hasta(749)
        assertEquals(NADA, conRed.dicho + sinRed.dicho)
        hasta(750)
        assertEquals(listOf("p1", "p2"), sinRed.franja)
        assertEquals(listOf("p1", "p2"), conRed.franja)
        assertTrue((conRed.impresion.incompletas.value + sinRed.impresion.incompletas.value).all { it.sinCocina })
        conRed.impresion.entendido("p1")
        servidor.pedidos[1].listo = true
        hasta(1500)
        assertEquals(NADA, conRed.franja)
    }

    /** Una terminal imprime comandas aunque el panel no tenga ninguna impresora: dormida, despierta a los 45 s de la hora y las saca una por una. */
    @Test
    fun `P1 sin cocina en el panel no se dice nunca si una terminal la saca a los 100 s`() = prueba(Pedido("p1")) { servidor ->
        val caja = Caja(this, servidor, impresora = false, sinCocina = true).apply { prende() }
        hasta(700)
        servidor.pedidos.single().impresa = true
        hasta(1500)
        assertEquals(NADA, caja.dicho)
    }

    /** Sin haberla bajado no se sabe si el negocio tiene cocina: puede ser que esta caja sólo no lo sepa. */
    @Test
    fun `P1 con la configuracion sin bajar es el texto de siempre, y la que ya habia bajado se cree aunque se vaya la red`() = prueba(Pedido("p1")) { servidor ->
        fun caja(conocida: Boolean) = Caja(this, servidor, impresora = false, sinCocina = true).apply { configBuena = conocida; prende() }
        val desconocida = caja(false)
        val desconocidaSinRed = caja(false)
        val conocida = caja(true)
        hasta(305)
        desconocidaSinRed.red = Red.SIN_INTERNET
        conocida.red = Red.SIN_INTERNET
        conocida.configBuena = false // el refresco que falla olvida que ya había bajado
        hasta(749)
        assertEquals(NADA, desconocida.dicho + desconocidaSinRed.dicho + conocida.dicho)
        hasta(750)
        for (caja in listOf(desconocida, desconocidaSinRed, conocida)) {
            assertEquals(listOf("p1"), caja.franja)
            assertEquals(caja === conocida, caja.impresion.incompletas.value.single().sinCocina)
        }
    }

    @Test
    fun `P1 si el estudio mueve la clase, el aviso trae la hora nueva`() = prueba(Pedido("p1")) { servidor ->
        val caja = Caja(this, servidor, impresora = false, sinCocina = true).apply { prende() }
        hasta(200)
        servidor.pedidos.single().clase = SU_HORA + 1_800_000
        hasta(750)
        assertEquals(INICIO.plusMillis(SU_HORA + 1_800_000), caja.impresion.incompletas.value.single().pedido.salida?.hora)
    }

    // MARK: - Cobrado en esta caja y el SERVIDOR no lo sabe

    /** Se cobra en el 300, ya sin red: el efectivo se queda en la cola y su comanda no sale hasta que vuelva. */
    @Test
    fun `P1 lo cobrado aqui sin red se dice a su hora solo en esta caja, y al volver la red sale y se quita`() {
        for (conTarjeta in listOf(false, true)) for (falla in listOf(Red.SIN_INTERNET, Red.ERROR_5XX, Red.RECHAZO_4XX)) prueba(Pedido("p1").porPagar(), Pedido("p2").porPagar()) { servidor ->
            val caso = "$falla tarjeta=$conTarjeta"
            val caja = Caja(this, servidor).apply { prende() }
            val otra = Caja(this, servidor).apply { prende() }
            hasta(200)
            caja.red = falla
            otra.red = falla
            hasta(300)
            if (conTarjeta) caja.tarjeta = mapOf("p1" to 9_000L) else caja.efectivo = mapOf("p1" to 9_000L)
            hasta(749)
            assertEquals(caso, NADA, caja.dicho)
            hasta(750)
            assertEquals("$caso: la que nadie ha pagado no", listOf("p1"), caja.franja)
            hasta(765)
            caja.red = Red.BUENA
            caja.efectivo = emptyMap()
            caja.tarjeta = emptyMap()
            servidor.pedidos[0].sePaga(765_000)
            hasta(815)
            assertTrue(caso, servidor.pedidos[0].impresa)
            assertEquals(caso, NADA, caja.franja)
            hasta(1500)
            assertEquals(caso, NADA, otra.dicho)
            assertEquals(caso, 1, caja.intentos)
        }
    }

    @Test
    fun `P1 cobrado sin red cuando ya habia pasado su hora se dice en la siguiente vuelta, y Entendido lo calla`() = prueba(Pedido("p1").porPagar()) { servidor ->
        val caja = Caja(this, servidor).apply { prende() }
        hasta(305)
        caja.red = Red.SIN_INTERNET
        hasta(900)
        assertEquals("nadie la ha pagado", NADA, caja.dicho)
        caja.efectivo = mapOf("p1" to 9_000L)
        hasta(910)
        assertEquals(listOf("p1"), caja.franja)
        caja.impresion.entendido("p1")
        runCurrent()
        caja.dicho.clear()
        hasta(1500)
        assertEquals(NADA, caja.dicho)
    }

    /** «Reiniciar» sin red: la lista guardada dice a qué hora se prepararía y la cola sigue en el aparato. */
    @Test
    fun `P1 al arrancar sin red lo cobrado aqui tambien cuenta`() = prueba(Pedido("p1").porPagar()) { servidor ->
        hasta(280)
        val copia = servidor.lista().copy(guardadoHaceMin = 2)
        hasta(400)
        val caja = Caja(this, servidor).apply { red = Red.SIN_INTERNET; guardada = copia; efectivo = mapOf("p1" to 9_000L); prende() }
        hasta(749)
        assertEquals(NADA, caja.dicho)
        hasta(750)
        assertEquals(listOf("p1"), caja.franja)
    }

    /** Se pagó en otra caja, con red, cuando ya había pasado su hora: se espera desde que se soltó, no desde la hora en que se habría preparado. */
    @Test
    fun `P1 la que se paga tarde con red espera sus 2 min 30 s como cualquiera`() = prueba(Pedido("p1").porPagar()) { servidor ->
        val caja = Caja(this, servidor, impresora = false).apply { prende() }
        hasta(905)
        servidor.pedidos.single().sePaga(905_000) // la suelta en el 910 y esta caja la ve en el 930
        hasta(1079)
        assertEquals(NADA, caja.dicho)
        hasta(1080)
        assertEquals(listOf("p1"), caja.franja)
    }

    // MARK: - Lo que ya salió aquí se confirma, no se imprime otra vez

    /** Sale el papel (635) y en ese instante se va la red: la confirmación no llega y desde el 720 el SERVIDOR la vuelve a pedir. */
    @Test
    fun `P1 si la confirmacion se queda sin respuesta, al volver la red se confirma y no sale otro papel`() {
        for (falla in listOf(Red.SIN_INTERNET, Red.ERROR_5XX)) for (vuelve in listOf(660L, 800L)) prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor).apply { papel = { red = falla; EstadoDeComanda.Salio }; prende() }
            val pedido = servidor.pedidos.single()
            hasta(vuelve)
            assertEquals("$falla $vuelve", 1, caja.intentos)
            assertFalse("$falla $vuelve", pedido.impresa)
            caja.red = Red.BUENA
            hasta(vuelve + 11)
            assertTrue("$falla $vuelve", pedido.impresa)
            hasta(1500)
            assertEquals("$falla $vuelve", 1, caja.intentos)
            assertEquals("$falla $vuelve", 1, pedido.reclamos)
            assertEquals("$falla $vuelve: primero confirma y luego lee", listOf("p1", "p1", LEE), caja.pasos.dropWhile { it == LEE }.take(3))
            assertEquals("$falla $vuelve", NADA, caja.dicho)
        }
    }

    @Test
    fun `P1 si el SERVIDOR contesta que no, no se insiste, y si la vuelve a pedir se reclama y se confirma sin papel`() {
        prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor).apply { papel = { red = Red.RECHAZO_4XX; EstadoDeComanda.Salio }; prende() }
            hasta(640)
            caja.red = Red.BUENA
            hasta(719)
            assertEquals("un 4xx es respuesta", 1, caja.confirmaciones)
            hasta(760)
            assertTrue(servidor.pedidos.single().impresa)
            assertEquals(2, servidor.pedidos.single().reclamos)
            hasta(1500)
            assertEquals(2, caja.confirmaciones)
            assertEquals(1, caja.intentos)
            assertEquals(NADA, caja.dicho)
        }
        // La primera sí llegó y sólo se perdió la respuesta: la segunda contesta «ya estaba» (`ok: false`).
        prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor).apply { pierdeLaRespuesta = true; prende() }
            hasta(640)
            caja.pierdeLaRespuesta = false
            hasta(1500)
            assertEquals(2, caja.confirmaciones)
            assertEquals(1, caja.intentos)
        }
    }

    @Test
    fun `P1 con el SERVIDOR colgado y varias sin confirmar se espera una sola vez por vuelta`() = prueba(Pedido("p1"), Pedido("p2"), Pedido("p3")) { servidor ->
        val caja = Caja(this, servidor).apply { confirma = false; prende() }
        hasta(655)
        assertEquals(3, caja.intentos)
        caja.red = Red.COLGADO
        caja.pasos.clear()
        hasta(900)
        assertTrue("${caja.pasos}", caja.confirmaciones > 3 && caja.pasos.zipWithNext().none { (a, b) -> a != LEE && b != LEE })
        caja.red = Red.BUENA
        caja.confirma = true
        hasta(960)
        assertTrue(servidor.pedidos.all { it.impresa })
        assertTrue("al contestar van todas en la misma vuelta: ${caja.pasos}", listOf("p1", "p2", "p3", LEE) in caja.pasos.windowed(4))
        hasta(1500)
        assertEquals(3, caja.intentos)
    }

    @Test
    fun `P1 en otra sucursal no se confirman las de la primera, y al volver si`() {
        for (aMediaImpresion in listOf(true, false)) prueba(Pedido("p1")) { servidor ->
            val caja = Caja(this, servidor).apply { papel = { if (aMediaImpresion) venue = "v2" else red = Red.SIN_INTERNET; EstadoDeComanda.Salio }; prende() }
            hasta(636)
            caja.venue = "v2"
            caja.red = Red.BUENA
            val antes = caja.confirmaciones
            hasta(900)
            assertEquals("a media impresión: $aMediaImpresion", antes, caja.confirmaciones)
            caja.venue = "v1"
            hasta(940)
            assertTrue("a media impresión: $aMediaImpresion", servidor.pedidos.single().impresa)
            hasta(1500)
            assertEquals("a media impresión: $aMediaImpresion", 1, caja.intentos)
            assertEquals("a media impresión: $aMediaImpresion", NADA, caja.dicho)
        }
    }

    @Test
    fun `P1 Reimprimir a mano sigue sacando papel, sin reclamar ni confirmar`() = prueba(Pedido("p1")) { servidor ->
        val caja = Caja(this, servidor).apply { prende() }
        hasta(640)
        backgroundScope.launch { caja.impresion.reimprimir(servidor.fila(servidor.pedidos.single())) }
        hasta(1500)
        assertEquals(2, caja.intentos)
        assertEquals(1, caja.confirmaciones)
        assertEquals(1, servidor.pedidos.single().reclamos)
    }

    @Test
    fun `P2 si confirmar truena, la lista se lee igual`() = prueba(Pedido("p1")) { servidor ->
        val caja = Caja(this, servidor).apply { confirma = false; prende() }
        hasta(640)
        caja.truena = true
        val antes = caja.lecturas
        hasta(715)
        assertTrue("${caja.lecturas - antes}", caja.lecturas >= antes + 2)
    }

    // MARK: - hz:be9ff982:D1: «Ya llegó» de uno que la clienta ya pagó en línea

    private fun pagado() = Pedido("p1", esDeSalida = false).esperaALaClienta()

    /** Se toca en [caja]: lo apunta, lo manda y relee. El SERVIDOR lo suelta en ese momento y, si había red, contesta; [corte] = cómo queda la red. */
    private fun TestScope.yaLlegoEn(caja: Caja, servidor: Servidor, corte: Red = caja.red) {
        caja.impresion.llegoAqui(RENGLON)
        servidor.pedidos.single().suelto = testScheduler.currentTime
        if (caja.red == Red.BUENA) caja.impresion.quedoRegistrada("p1")
        caja.red = corte
        caja.vigilante.sondearFoliosYa()
        runCurrent()
    }

    /** El PIN de «Ya llegó» no sirve para imprimir: con una persona sin `orders:update` ni `payments:create`, el reclamo es un 403. */
    @Test
    fun `P1 la de un pagado que llego aqui se dice a los 45 s si esta caja no la puede sacar, y se quita sola cuando sale en otra`() {
        for (negada in listOf<Caja.() -> Unit>({ puedeReclamar = false }, { impresora = false })) prueba(pagado()) { servidor ->
            val esta = Caja(this, servidor).apply { negada(); prende() }
            val otra = Caja(this, servidor, impresora = false).apply { prende() }
            hasta(305)
            yaLlegoEn(esta, servidor)
            hasta(349)
            assertEquals(NADA, esta.dicho)
            hasta(380)
            assertEquals(listOf("p1"), esta.franja)
            assertEquals(
                "La comanda del pedido P1 no salió en esta caja: prepáralo o avísale a quien lo prepara",
                textoDeLasComandasIncompletas(esta.impresion.incompletas.value),
            )
            hasta(1000)
            assertEquals("sólo lo dice la caja donde se tocó", NADA, otra.dicho)
            Caja(this, servidor).prende()
            hasta(1040)
            assertTrue(servidor.pedidos.single().impresa)
            assertEquals(NADA, esta.franja)
        }
    }

    @Test
    fun `P1 la de un pagado que llego aqui se dice en cuanto falla su papel, y si sale no se dice nunca`() {
        prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor).apply { papel = SIN_PAPEL; prende() }
            hasta(305)
            yaLlegoEn(caja, servidor)
            hasta(311)
            assertEquals(listOf("p1"), caja.franja)
        }
        prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            yaLlegoEn(caja, servidor)
            hasta(1500)
            assertTrue(servidor.pedidos.single().impresa)
            assertEquals(NADA, caja.dicho)
        }
    }

    @Test
    fun `P1 la de un pagado que llego aqui no se dice si otra caja la saca a tiempo`() = prueba(pagado()) { servidor ->
        val esta = Caja(this, servidor, impresora = false).apply { prende() }
        Caja(this, servidor).prende()
        hasta(305)
        yaLlegoEn(esta, servidor)
        hasta(1500)
        assertTrue(servidor.pedidos.single().impresa)
        assertEquals(NADA, esta.dicho)
    }

    /** La bandeja la puede reclamar antes de que el vigilante lea la lista. */
    @Test
    fun `P1 la de un pagado que llego aqui tambien se dice si la imprime la bandeja antes de leer la lista`() = prueba(pagado()) { servidor ->
        val caja = Caja(this, servidor).apply { papel = SIN_PAPEL }
        caja.impresion.llegoAqui(RENGLON)
        val p1 = servidor.pedidos.single().apply { suelto = 0 }
        backgroundScope.launch { caja.impresion.imprimirSiToca(servidor.fila(p1), "dev") }
        hasta(6)
        assertEquals(listOf("p1"), caja.franja)
    }

    @Test
    fun `P1 si se perdio la respuesta de Ya llego y si entro, se dice cuando la lista lo trae`() = prueba(pagado()) { servidor ->
        val caja = Caja(this, servidor).apply { puedeReclamar = false; prende() }
        hasta(305)
        caja.red = Red.SIN_INTERNET
        yaLlegoEn(caja, servidor)
        hasta(500)
        assertEquals("sin lista no se sabe si entró", NADA, caja.dicho)
        caja.red = Red.BUENA
        hasta(600)
        assertEquals(listOf("p1"), caja.franja)
    }

    @Test
    fun `P1 si el SERVIDOR contesto que no, la de un pagado no se vigila aunque despues llegue en otra caja`() = prueba(pagado()) { servidor ->
        val caja = Caja(this, servidor, impresora = false).apply { prende() }
        hasta(305)
        caja.impresion.llegoAqui(RENGLON)
        caja.impresion.noSeAdelanto("p1")
        servidor.pedidos.single().suelto = 400_000
        hasta(1500)
        assertEquals(NADA, caja.dicho)
    }

    @Test
    fun `P1 la de un pagado marcado Listo o de otra sucursal ya no se dice`() {
        prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor, impresora = false).apply { prende() }
            hasta(305)
            yaLlegoEn(caja, servidor)
            hasta(380)
            assertEquals(listOf("p1"), caja.franja)
            servidor.pedidos.single().listo = true
            hasta(410)
            assertEquals(NADA, caja.franja)
        }
        prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor, impresora = false).apply { prende() }
            hasta(305)
            caja.impresion.llegoAqui(RENGLON)
            caja.venue = "v2"
            hasta(400)
            caja.venue = "v1"
            servidor.pedidos.single().suelto = 400_000
            hasta(1500)
            assertEquals(NADA, caja.dicho)
        }
    }

    /** «Ya está pagado: entrégalo» y la red se corta ahí mismo: esta caja no llegó a leer la lista que pide su comanda. */
    @Test
    fun `P1 si la red se corta justo tras Ya llego se dice a los 45 s, y al volver sale una vez y se quita`() {
        for (falla in listOf(Red.SIN_INTERNET, Red.ERROR_5XX, Red.COLGADO, Red.RECHAZO_4XX, Red.NO_DISPONIBLE)) prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            yaLlegoEn(caja, servidor, corte = falla)
            hasta(349)
            assertEquals("$falla", NADA, caja.dicho)
            hasta(420)
            assertEquals("$falla", listOf("p1"), caja.franja)
            assertEquals(
                "La comanda del pedido P1 no salió en esta caja: prepáralo o avísale a quien lo prepara",
                textoDeLasComandasIncompletas(caja.impresion.incompletas.value),
            )
            assertEquals("no inventa productos", 0, caja.impresion.incompletas.value.single().pedido.items.size)
            caja.red = Red.BUENA
            caja.vigilante.sondearFoliosYa()
            hasta(1500)
            assertTrue("$falla", servidor.pedidos.single().impresa)
            assertEquals("$falla", 1, caja.intentos)
            assertEquals("$falla", NADA, caja.franja)
            assertEquals("$falla: un solo aviso", listOf("p1"), caja.dicho)
        }
    }

    /** Alcanzó a leer la lista que la pide, pero no a sacarla: tampoco espera los 2 min 30 s de las que salen a una hora. */
    @Test
    fun `P1 si la red se corta con la de un pagado ya por imprimir tambien se dice a los 45 s`() = prueba(pagado()) { servidor ->
        val esta = Caja(this, servidor, impresora = false).apply { prende() }
        val otra = Caja(this, servidor, impresora = false).apply { prende() }
        hasta(305)
        yaLlegoEn(esta, servidor)
        hasta(310)
        esta.red = Red.SIN_INTERNET
        otra.red = Red.SIN_INTERNET
        hasta(354)
        assertEquals(NADA, esta.dicho)
        hasta(400)
        assertEquals(listOf("p1"), esta.franja)
        hasta(1500)
        assertEquals("sólo lo dice la caja donde se tocó", NADA, otra.dicho)
    }

    @Test
    fun `P1 la de un pagado que ya salio, aqui o en otra caja, no se dice al cortarse la red`() {
        prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            yaLlegoEn(caja, servidor)
            hasta(320)
            assertTrue(servidor.pedidos.single().impresa)
            // Repite «Ya llegó» en un renglón que todavía no se quita.
            yaLlegoEn(caja, servidor, corte = Red.SIN_INTERNET)
            hasta(1500)
            assertEquals("salió aquí", NADA, caja.dicho)
        }
        // La lista que lee después ya no la pide: la sacó otra caja, antes o después de que ésta la viera por imprimir.
        for (laVioPorImprimir in listOf(true, false)) prueba(pagado()) { servidor ->
            val esta = Caja(this, servidor, impresora = false).apply { prende() }
            hasta(305)
            if (!laVioPorImprimir) servidor.pedidos.single().impresa = true
            yaLlegoEn(esta, servidor)
            servidor.pedidos.single().impresa = true
            hasta(345)
            esta.red = Red.SIN_INTERNET
            hasta(1500)
            assertEquals("la vio por imprimir: $laVioPorImprimir", NADA, esta.dicho)
        }
    }

    /** La del compás pudo salir antes del toque y llegar después: trae al pedido esperando a la clienta y no dice nada de su comanda. */
    @Test
    fun `P1 una lista pedida antes de Ya llego no cuenta como que su comanda salio`() = prueba(pagado()) { servidor ->
        val caja = Caja(this, servidor).apply { prende() }
        hasta(305)
        caja.impresion.llegoAqui(RENGLON)
        caja.impresion.quedoRegistrada("p1")
        caja.vigilante.sondearFoliosYa()
        runCurrent()
        servidor.pedidos.single().suelto = testScheduler.currentTime
        caja.red = Red.SIN_INTERNET
        hasta(420)
        assertEquals(listOf("p1"), caja.franja)
    }

    @Test
    fun `P1 Entendido calla la de un pagado sin red y no regresa al volver`() = prueba(pagado()) { servidor ->
        val caja = Caja(this, servidor).apply { puedeReclamar = false; prende() }
        hasta(305)
        yaLlegoEn(caja, servidor, corte = Red.SIN_INTERNET)
        hasta(420)
        assertEquals(listOf("p1"), caja.franja)
        caja.impresion.entendido("p1")
        hasta(600)
        assertEquals("sin red", NADA, caja.franja)
        caja.red = Red.BUENA
        hasta(1500)
        assertEquals("con red, y el SERVIDOR la sigue pidiendo", NADA, caja.franja)
        assertEquals(listOf("p1"), caja.dicho)
    }

    /** Vuelve la red y, antes de leer la lista, tocan «Ya llegó» otra vez: ya se entregó o se canceló en otra caja. */
    @Test
    fun `P1 si al repetir Ya llego el SERVIDOR contesta que no, el aviso puesto sin red se quita`() = prueba(pagado()) { servidor ->
        val caja = Caja(this, servidor).apply { prende() }
        hasta(305)
        yaLlegoEn(caja, servidor, corte = Red.SIN_INTERNET)
        hasta(420)
        assertEquals(listOf("p1"), caja.franja)
        caja.impresion.llegoAqui(RENGLON)
        caja.impresion.noSeAdelanto("p1")
        assertEquals(NADA, caja.franja)
    }

    @Test
    fun `P1 si la red vuelve antes de los 45 s, o se cambia de sucursal, la de un pagado no se dice`() {
        prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            yaLlegoEn(caja, servidor, corte = Red.SIN_INTERNET)
            hasta(335)
            caja.red = Red.BUENA
            hasta(1500)
            assertTrue(servidor.pedidos.single().impresa)
            assertEquals(1, caja.intentos)
            assertEquals(NADA, caja.dicho)
        }
        prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor).apply { prende() }
            hasta(305)
            yaLlegoEn(caja, servidor, corte = Red.SIN_INTERNET)
            hasta(310)
            caja.venue = "v2"
            hasta(500)
            caja.venue = "v1"
            hasta(1500)
            assertEquals(NADA, caja.dicho)
        }
    }

    /** Ahí el aviso no habla de una comanda: dice que ya es hora de prepararlo, igual que con red. */
    @Test
    fun `P1 en un negocio sin cocina la de un pagado trae su texto de siempre, con red y sin ella`() {
        for (corte in listOf(Red.BUENA, Red.SIN_INTERNET)) prueba(pagado()) { servidor ->
            val caja = Caja(this, servidor, impresora = false, sinCocina = true).apply { prende() }
            hasta(305)
            yaLlegoEn(caja, servidor, corte)
            hasta(420)
            assertEquals("$corte", "Ya es hora de preparar el pedido P1.", textoDeLasComandasIncompletas(caja.impresion.incompletas.value))
        }
    }

    private companion object {
        /** Lo único que la caja sabe de un pagado que espera a la clienta: su renglón de «Se prepara al llegar». */
        val RENGLON = GuardadoParaCaja(null, "P1", "Ana", 9_000, emptyList(), null, null, null, null, orderId = "p1", pagado = true)

        /** El segundo 0, en el reloj del SERVIDOR. */
        val INICIO: Instant = Instant.parse("2026-12-24T14:00:00Z")
        const val SU_HORA = 600_000L
        val NADA = emptyList<String>()
        const val LEE = "lee"

        /** Lo que se espera a un SERVIDOR que no contesta. */
        const val PLAZO = 15_000L
        val SIN_RESPUESTA = setOf(Red.SIN_INTERNET, Red.ERROR_5XX, Red.COLGADO)
        val DUENO = mockk<LifecycleOwner>(relaxed = true)
        val SIN_PAPEL: (String) -> EstadoDeComanda = { EstadoDeComanda.NoSalio(listOf("Cocina"), "sin papel", it) }

        /** Un 403 o un 404: «no disponible», y la siguiente lectura en 10 min. */
        val SIN_LISTA = ListaPorPagar(false, false, 600, ConteosPorPagar(0, 0), emptyList(), emptyList(), CursoresPorPagar(null, null))
    }
}
