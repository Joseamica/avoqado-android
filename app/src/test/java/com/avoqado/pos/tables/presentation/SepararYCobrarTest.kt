package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_REJECTED
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationPage
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import com.avoqado.pos.payment.domain.PagoPreparadoDeMesa
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.tables.data.CuentaSeparada
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.SplitOrderData
import com.avoqado.pos.tables.data.SplitOrderRequest
import com.avoqado.pos.tables.data.SplitOrderResponse
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * hz:14c40593:D4 · «Separar y cobrar»: un toque separa, pasa a la cuenta nueva y abre su cobro. Pantalla, repositorio y cola reales sobre
 * la «Mesa 4» ([mesa4]); [conLaPantalla] hace lo que `TableOrderScreen` con cada [CambioDeCuenta].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SepararYCobrarTest : ConTabletaDePrueba() {
    private val terminal = "Hay un cobro con tarjeta en curso para esta cuenta: cancélalo o espera a que termine."
    private val cambiosSinSubir = "Esta mesa tiene cambios sin sincronizar: sepárala cuando se sincronicen."
    private val yaCobrada = "Esta cuenta ya tiene un cobro registrado: ya no se puede separar."
    private val seActualiza = "La cuenta se está actualizando. Intenta en un momento."
    private val sinPoderRevisar = "No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo."

    // MARK: - Lo que hace la pantalla

    /** La cuenta que dice el encabezado y los cobros que se abrieron: cuenta → importe. */
    private var encabezado = "o1"
    private val cobros = mutableListOf<Pair<String, Int>>()
    /** Cuántas veces se le pidió abrir el cobro, y si ya terminó de atenderlo. */
    private var pedidos = 0
    private var atendidos = 0

    private fun conLaPantalla(pantalla: TableOrderViewModel) = pantalla.also { vm ->
        vm.viewModelScope.launch {
            vm.cambioDeCuenta.filterNotNull().collect {
                if (!vm.cambioDeCuenta.compareAndSet(it, null)) return@collect
                encabezado = it.sesion.orderId
                if (!it.cobrar) return@collect
                pedidos++
                tocarPagar(vm)
                atendidos++
            }
        }
    }

    private suspend fun tocarPagar(vm: TableOrderViewModel) {
        if (!vm.avisarSinLiberar()) prepararPagoDeMesa(vm) {
            vm.cobroDeLaMesa.abrir()
            cobros += vm.tableSession.current()!!.let { it.orderId to it.totalCents }
        }
    }

    /** Toca «Separar y cobrar» y espera a que la hoja y el cobro terminen: null = se cerró la hoja; si no, el motivo que enseña. */
    private fun TestScope.separarYCobrar(pantalla: TableOrderViewModel, vararg ids: String): String? {
        val respuestas = mutableListOf<String?>()
        pantalla.separarYCobrar(ids.toList()) { respuestas += it }
        esperarHasta("separar y cobrar") { respuestas.isNotEmpty() && pantalla.cambioDeCuenta.value == null && pedidos == atendidos && !pantalla.isLoadingCheck.value }
        return respuestas.single()
    }

    /** El SERVIDOR separa el Pozole de verdad: la cuenta «o2» con su importe, y el plano con las dos. */
    private fun elServidorSepara(pozole: OrderDetailItem = POZOLE, antes: suspend (SplitOrderRequest) -> Unit = {}) {
        coEvery { tablet.api.splitOrder(SUCURSAL, "o1", any()) } coAnswers {
            antes(thirdArg())
            tablet.enLinea {
                tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, total = 158.4, version = 4)
                tablet.cuentas["o2"] = mesa4(pozole, total = 89.1, version = 1).copy(id = "o2", orderNumber = "1002")
                tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", total = 158.4, version = 4), OpenCheckSummary("o2", "1002", total = 89.1))
                SplitOrderResponse(data = SplitOrderData(CuentaSeparada("o2", "1002", 89.1, 1)))
            }
        }
    }

    private fun nadaSeSeparo(pantalla: TableOrderViewModel) {
        coVerify(exactly = 0) { tablet.api.splitOrder(any(), any(), any()) }
        assertEquals(listOf("o1", "o1"), listOf(encabezado, tablet.sesion.current()?.orderId))
        assertEquals(emptyList<Any>(), cobros)
        assertEquals(1, cuentas().size)
        assertEquals(listOf("Tacos", "Refresco", "Pozole"), pantalla.renglones().take(3))
    }

    // MARK: - Separa, pasa a la cuenta nueva y abre su cobro

    @Test fun `con internet abre el cobro de la cuenta nueva por lo suyo`() = runTest {
        elServidorSepara()
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        assertNull(separarYCobrar(pantalla, "i3"))
        assertEquals(listOf("o2" to 8910), cobros)
        assertEquals(listOf("o2", "o2"), listOf(encabezado, tablet.sesion.current()?.orderId))
        assertNull(pantalla.actionMessage.value) // el cobro abierto ya lo dice
        assertNull(pantalla.blockedNotice.value)
        assertEquals(listOf("SPLIT_ORDER ACKED"), tablet.enLaCola())
    }

    @Test fun `sin internet abre el cobro de la cuenta nueva y va en efectivo`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla())
        assertNull(separarYCobrar(pantalla, "i3"))
        assertEquals(listOf(nueva() to 8910), cobros)
        assertEquals(nueva(), encabezado)
        assertEquals(true, tablet.sesion.current()?.cobroSinRed)
        assertNull(pantalla.blockedNotice.value)
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
    }

    /** La tablet todavía lee de su disco cuánto debe la cuenta nueva: cobrar antes contestaba «La cuenta se está actualizando…». */
    @Test fun `aunque el aparato tarde en leer la cuenta nueva, abre su cobro`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla())
        val tarda = CompletableDeferred<Unit>()
        // Todas las lecturas esperan: abrir la cuenta hace dos a la vez, y con una sola puerta la podía tomar la que el cobro no espera.
        pantalla.viewModelScope.launch { tablet.sesion.active.first { it?.orderId != "o1" }; repeat(20) { tablet.puertas += tarda } }
        val respuestas = mutableListOf<String?>()
        pantalla.separarYCobrar(listOf("i3")) { respuestas += it }
        esperarHasta("empezar a leer la cuenta nueva") { encabezado != "o1" && tablet.puertas.size in 1..19 }
        assertEquals("la hoja sigue diciendo «Separando…»", 0, respuestas.size + pedidos)
        tarda.complete(Unit)
        esperarHasta("abrir el cobro") { respuestas.isNotEmpty() && atendidos == 1 }
        assertEquals(listOf(nueva() to 8910), cobros)
        assertNull(pantalla.blockedNotice.value)
    }

    @Test fun `dos toques son una separación y un cobro`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla())
        val deLaOtraHoja = mutableListOf<String?>()
        pantalla.separarYCobrar(listOf("i3")) { deLaOtraHoja += it }
        assertEquals(seActualiza, separarYCobrar(pantalla, "i3"))
        esperarHasta("abrir el cobro") { atendidos == 1 && deLaOtraHoja.isNotEmpty() }
        assertEquals(listOf<String?>(null), deLaOtraHoja)
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
        assertEquals(listOf(nueva() to 8910), cobros)
        // Ni otra vez lo que ya se fue.
        pantalla.cerrarCobroDeMesa()
        ver(pantalla, "o1")
        assertEquals(listOf("Tacos", "Refresco"), pantalla.renglones())
        assertEquals(seActualiza, separarYCobrar(pantalla, "i3"))
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
    }

    @Test fun `si se gira el aparato a media separación, la pantalla nueva abre el cobro`() = runTest {
        val pantalla = mesa4EnPantalla()
        val respuestas = mutableListOf<String?>()
        pantalla.separarYCobrar(listOf("i3")) { respuestas += it }
        esperarHasta("separar") { respuestas.isNotEmpty() }
        conLaPantalla(pantalla)
        esperarHasta("abrir el cobro") { atendidos == 1 }
        assertEquals(listOf(nueva() to 8910), cobros)
        assertEquals(nueva(), encabezado)
    }

    @Test fun `si la app se cierra después de separar, la cuenta nueva sigue en el plano y se cobra una vez`() = runTest {
        separar(mesa4EnPantalla(), "i3")
        val k = nueva()
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("abrir la original") { pantalla.check.value?.id == "o1" && !pantalla.isLoadingCheck.value }
        assertEquals(listOf(158.4, 89.1), cuentas().map { it.total })
        repeat(2) {
            ver(pantalla, k)
            var termino = false
            pantalla.viewModelScope.launch { tocarPagar(pantalla); termino = true }
            esperarHasta("tocar Pagar") { termino }
            if (it == 0) tablet.encolar("PAY_CASH", """{"localOrderId":"$k","amountCents":8910,"tipCents":0,"method":"CASH"}""")
            pantalla.cerrarCobroDeMesa()
        }
        assertEquals(listOf(k to 8910), cobros)
    }

    /** Pasar a la cuenta nueva borraría lo que la pistola de códigos agregó en ese instante: se queda en la original y lo dice. */
    @Test fun `lo que se agrega mientras separa no se pierde`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        elServidorSepara { pantalla.addCustomAmount("Café", 3000) }
        assertNull(separarYCobrar(pantalla, "i3"))
        assertEquals("o1", tablet.sesion.current()?.orderId)
        assertEquals(listOf("Café"), pantalla.pending.value.map { it.item.name })
        assertEquals("Cuenta separada — 1 producto a la cuenta nueva", pantalla.actionMessage.value)
        assertEquals(emptyList<Any>(), cobros)
    }

    @Test fun `y sin internet no dice que ya está en la cuenta nueva`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla())
        pantalla.viewModelScope.launch { tablet.repo.tables.first { m -> m.single().openOrders.size == 2 }; pantalla.addCustomAmount("Café", 3000) }
        assertNull(separarYCobrar(pantalla, "i3"))
        assertEquals("o1", tablet.sesion.current()?.orderId)
        assertEquals(listOf("Café"), pantalla.pending.value.map { it.item.name })
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, pantalla.actionMessage.value)
    }

    /** #677: el cobro de la cuenta nueva pasa por el mismo aviso que «Pagar». */
    @Test fun `si la cuenta nueva se lleva un postre sin liberar, avisa y al contestar la cobra`() = runTest {
        val postres = ServiceCourseSnapshot("desserts", "Postres", "STANDARD", preparationVersion = 1)
        tablet.tiempos = mockk<KitchenPreparationRepository>(relaxed = true).also { c ->
            every { c.negotiated(SUCURSAL) } returns true
            every { c.can(PreparationAction.RELEASE) } returns true
            coEvery { c.savedPage(SUCURSAL, any(), any(), any()) } answers {
                val fila = PreparationLine(id = "k1", orderId = secondArg(), orderItemId = "i3", productName = "Pozole", quantity = 1,
                    serviceCourse = postres, preparation = PreparationCounts(HELD = 1))
                PreparationPage(1, listOf(fila).filter { secondArg<String>() == "o2" }, 1, false)
            }
            coEvery { c.localPage(any(), any(), any(), any(), any()) } returns null
            coEvery { c.merge(SUCURSAL, any(), false) } answers { secondArg() }
        }
        val conTiempo = POZOLE.copy(course = "Postres", serviceCourse = postres)
        elServidorSepara(conTiempo)
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false, cuenta = mesa4(TACOS, REFRESCO, conTiempo)))
        assertNull(separarYCobrar(pantalla, "i3"))
        assertEquals(listOf("1× Pozole · Postres"), pantalla.cobroDeLaMesa.avisoSinLiberar?.productos)
        assertEquals(emptyList<Any>(), cobros)
        pantalla.cobrarSinLiberar()
        pantalla.viewModelScope.launch { tocarPagar(pantalla) }
        esperarHasta("abrir el cobro") { cobros.isNotEmpty() }
        assertEquals(listOf("o2" to 8910), cobros)
    }

    // MARK: - La propina elegida en «Pagar» y sin cobrar (H47)

    private fun propina(cuenta: String) = tablet.preparaciones[cuenta]?.propinaPendienteCents ?: 0

    /** «Pagar» → el CLIENTE elige $37.00 de propina → se sale sin cobrar. Así la guarda el cobro: a nombre de la cuenta (`PagoMixtoViewModelTest`). */
    private fun TestScope.eligePropinaYSale(pantalla: TableOrderViewModel) {
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals(TableSession.Mode.PAYING to 24750, tablet.sesion.current()!!.let { it.mode to it.totalCents })
        tablet.preparaciones["o1"] = PreparacionDeMesa(propinaPendienteCents = 3700, revision = 1)
        pantalla.cerrarCobroDeMesa()
        assertEquals("la mesa ya no se queda cobrando", TableSession.Mode.ORDERING, tablet.sesion.current()?.mode)
        esperarHasta("salir del cobro") { !pantalla.isLoadingCheck.value }
    }

    /** Separa Refresco y Pozole ($128.70), sale de su cobro y toca «Pagar» en la original. */
    private fun TestScope.separaYVuelveALaOriginal(pantalla: TableOrderViewModel) {
        assertNull(separarYCobrar(pantalla, "i2", "i3"))
        val aparte = tablet.sesion.current()!!.orderId
        assertEquals(listOf(aparte to 12870), cobros)
        assertEquals("cada cobro pregunta la suya", listOf(0, 0), listOf(propina(aparte), propina("o1")))
        pantalla.cerrarCobroDeMesa()
        ver(pantalla, "o1")
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals("o1" to 11880, tablet.sesion.current()!!.let { it.orderId to it.totalCents })
    }

    @Test fun `al separar, la original se cobra sin la propina que era de la cuenta completa`() = runTest {
        coEvery { tablet.api.splitOrder(SUCURSAL, "o1", any()) } answers {
            tablet.cuentas["o1"] = mesa4(TACOS, total = 118.8, version = 4)
            tablet.cuentas["o2"] = mesa4(REFRESCO, POZOLE, total = 128.7, version = 1).copy(id = "o2", orderNumber = "1002")
            tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", total = 118.8, version = 4), OpenCheckSummary("o2", "1002", total = 128.7))
            SplitOrderResponse(data = SplitOrderData(CuentaSeparada("o2", "1002", 128.7, 1)))
        }
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        eligePropinaYSale(pantalla)
        separaYVuelveALaOriginal(pantalla)
    }

    @Test fun `y sin internet también, en cuanto la separación queda guardada`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        eligePropinaYSale(pantalla)
        tablet.conRed.value = false
        separaYVuelveALaOriginal(pantalla)
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
    }

    @Test fun `si no separa, la propina sigue puesta`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        eligePropinaYSale(pantalla)
        assertEquals("cerró la hoja sin separar", 3700, propina("o1"))
        tablet.cobroEnOtraCola = true
        assertEquals(terminal, separarYCobrar(pantalla, "i3"))
        assertEquals("no se pudo separar", 3700, propina("o1"))
    }

    // H76: dividir por puesto y juntar también le cambian el tamaño.
    @Test fun `al dividir por puesto, la propina del total de antes ya no está puesta`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = porPuestos)
        eligePropinaYSale(pantalla)
        coEvery { tablet.api.splitOrderBySeat(SUCURSAL, "o1") } answers { tablet.enLinea { throw rechazo() } }
        assertEquals(false, porPuesto(pantalla).first)
        assertEquals("no se dividió", 3700, propina("o1"))
        tablet.conRed.value = false
        assertEquals(true to SE_APLICARA_AL_SINCRONIZAR, porPuesto(pantalla))
        assertEquals(0, propina("o1"))
    }

    @Test fun `al juntarle otra cuenta, tampoco`() = runTest {
        tablet.plano = planoConMesa4() + mesa5
        val pantalla = mesa4EnPantalla(sinRed = false)
        eligePropinaYSale(pantalla)
        fun juntar(): Boolean {
            var salio: Boolean? = null
            pantalla.mergeFrom("o9", "m5") { ok, _ -> salio = ok }
            esperarHasta("juntar") { salio != null && !pantalla.isLoadingCheck.value }
            return salio!!
        }
        coEvery { tablet.api.mergeOrders(SUCURSAL, "o1", any()) } answers { tablet.enLinea { throw rechazo() } }
        assertEquals(false, juntar())
        assertEquals("no se juntó", 3700, propina("o1"))
        tablet.conRed.value = false
        assertEquals(true, juntar())
        assertEquals(0, propina("o1"))
    }

    /** «Unir» del plano le junta la 5 a la 4, sin internet. */
    private suspend fun TestScope.unirEnElPlano(preparado: PreparacionDeMesa) {
        tablet.plano = planoConMesa4() + mesa5
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        tablet.preparaciones["o1"] = preparado
        tablet.conRed.value = false
        var lote: Triple<Int, Int, String?>? = null
        val (recibe, otra) = tablet.repo.tables.value
        tablet.planoDeMesas().bulkUnir(recibe, listOf(otra)) { ok, fail, motivo -> lote = Triple(ok, fail, motivo) }
        esperarHasta("unir") { lote != null }
        assertEquals("quedó en la cola", Triple(0, 0, null), lote)
        assertEquals(listOf("MERGE_ORDERS PENDING"), tablet.enLaCola())
    }

    @Test fun `ni con «Unir» del plano`() = runTest {
        unirEnElPlano(PreparacionDeMesa(propinaPendienteCents = 3700, revision = 1))
        assertEquals(0, propina("o1"))
    }

    @Test fun `con pagos preparados, juntar no toca su propina`() = runTest {
        unirEnElPlano(conPagos)
        assertEquals(conPagos, tablet.preparaciones["o1"])
    }
    private val mesa5 = DiningTable("m5", "5", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o9", "1009", total = 50.0)))
    private fun rechazo() = HttpException(Response.error<Any>(400, "{\"message\":\"No se puede\"}".toResponseBody("application/json".toMediaType())))

    private val conPagos = PreparacionDeMesa(listOf(PagoPreparadoDeMesa(1, 5000, FormaPreparadaDeMesa.Efectivo())), propinaPendienteCents = 3700, revision = 4)
    @Test fun `con pagos preparados no separa ni toca su propina`() = frena(MESA_CON_PAGOS_PREPARADOS,
        despues = { assertEquals(conPagos, tablet.preparaciones["o1"]) }) { tablet.preparaciones["o1"] = conPagos }

    // hz:14c40593:D13: «Partes iguales» no la cobraba ni la quitaba, y la acababa pagando la última persona.
    @Test fun `al dividir el cobro, la propina elegida para toda la cuenta se quita`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        assertEquals(0, pantalla.propinaSinCobrar())
        eligePropinaYSale(pantalla)
        assertEquals("la hoja la dice antes de dividir", 3700, pantalla.propinaSinCobrar())
        assertEquals("abrir la hoja no la quita", 3700, propina("o1"))
        pantalla.tableSession.pagosDeLaMismaPersona = setOf("p-de-pagar")

        pantalla.olvidarPropinaAlDividir()
        assertEquals(0, propina("o1"))
        assertEquals(0, pantalla.propinaSinCobrar())
        assertEquals("quien ya pagó en «Pagar» es otra persona (hz:2ff61ccf:D3)", emptySet<String>(), pantalla.tableSession.pagosDeLaMismaPersona)
    }

    @Test fun `con pagos preparados, dividir no toca su propina`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        tablet.preparaciones["o1"] = conPagos
        pantalla.olvidarPropinaAlDividir()
        assertEquals(conPagos, tablet.preparaciones["o1"])
        assertEquals("no se promete quitarla", 0, pantalla.propinaSinCobrar())
    }

    // MARK: - Lo que frena: nada se separa, nada entra a la cola y lo dice

    /** Con [preparar] hecho, el toque no separa nada y la hoja dice [motivo]. */
    private fun frena(motivo: String, sinRed: Boolean = true, cuenta: OrderDetail = mesa4(), despues: TestScope.(TableOrderViewModel) -> Unit = {},
        preparar: suspend TestScope.(TableOrderViewModel) -> Unit) = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed, cuenta))
        preparar(pantalla)
        val antes = tablet.disco.filas.map { it.id }
        assertEquals(motivo, separarYCobrar(pantalla, "i3"))
        assertEquals(antes, tablet.disco.filas.map { it.id })
        nadaSeSeparo(pantalla)
        despues(pantalla)
    }

    @Test fun `con un producto sin enviar no separa y el producto sigue ahí`() = frena("Envía o quita los productos pendientes antes de dividir",
        despues = { assertEquals(listOf("Café"), it.pending.value.map { l -> l.item.name }) }) { it.addCustomAmount("Café", 3000) }

    @Test fun `con pagos preparados no separa`() = frena(MESA_CON_PAGOS_PREPARADOS) {
        tablet.pagosPreparados = PreparacionDeMesa(listOf(PagoPreparadoDeMesa(1, 5000, FormaPreparadaDeMesa.Efectivo())))
    }

    @Test fun `con un cambio por entregar no separa`() = frena("Primero entrega el cambio y toca «Listo».") {
        tablet.cambios.anotar(SUCURSAL, "o1", CambioDeMesa("p1", 1_000, 4_000, 5_000))
        esperarHasta("ver el cambio") { it.cambiosPorEntregar.value.isNotEmpty() }
    }

    @Test fun `lo que el SERVIDOR no separa se dice con sus palabras, también sin internet`() =
        frena("Quita el premio antes de separar la cuenta.", cuenta = mesa4().copy(noSePuedeSeparar = "Quita el premio antes de separar la cuenta.")) {}

    private fun enLaCola(tipo: String) = frena(cambiosSinSubir) { tablet.encolar(tipo, """{"orderId":"o1"}""") }
    @Test fun `con un descuento en la cola no separa`() = enLaCola("APPLY_DISCOUNT")
    @Test fun `con una cortesía de cuenta en la cola no separa`() = enLaCola("COMP_ORDER")
    @Test fun `con un cargo por servicio en la cola no separa`() = enLaCola("APPLY_SERVICE_CHARGE")
    @Test fun `con su cancelación en la cola no separa`() = enLaCola("CANCEL_ORDER")
    @Test fun `con «Por puesto» en la cola no separa`() = enLaCola("SPLIT_BY_SEAT")

    private suspend fun cobrarla() = tablet.encolar("PAY_CASH", """{"orderId":"o1","amountCents":24750,"tipCents":0,"method":"CASH"}""")
    @Test fun `ya cobrada en efectivo sin internet no se separa`() = frena(yaCobrada) { cobrarla() }

    /** El efectivo ya se recibió: que el SERVIDOR no lo haya aceptado no lo regresa. */
    @Test fun `con su efectivo rechazado tampoco`() = frena(yaCobrada) { tablet.disco.resolve(cobrarla(), STATUS_REJECTED, "X", null, null) }

    @Test fun `con efectivo en la cola de cobros tampoco`() {
        tablet.colaDeCobros = mockk<CashPaymentRepository>(relaxed = true).also {
            coEvery { it.efectivoDelPedido("o1") } returns EfectivoDelPedido.EN_COLA
            coEvery { it.cobrosDelPedido(any(), any()) } returns emptyList()
        }
        frena(yaCobrada) {}
    }

    @Test fun `mientras la terminal la cobra no se separa`() = frena(terminal, sinRed = false) { tablet.cobroEnOtraCola = true }
    @Test fun `mientras la terminal la cobra tampoco sin internet`() = frena(terminal) { tablet.cobroEnOtraCola = true }
    @Test fun `si no se puede leer la cola no separa`() = frena(sinPoderRevisar) { tablet.disco.ilegible = true }
    @Test fun `si no se pueden leer los cobros con tarjeta tampoco`() = frena(sinPoderRevisar) { tablet.cobroEnOtraCola = null }

    // MARK: - Lo que no frena

    /** Separa, pero sin importe cierto: la cuenta nueva queda abierta y «Pagar» dice que espere. */
    private fun separaYEspera(tipo: String, payload: String) = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla())
        tablet.encolar(tipo, payload)
        assertNull(separarYCobrar(pantalla, "i3"))
        assertEquals(listOf("$tipo PENDING", "SPLIT_ORDER PENDING"), tablet.enLaCola())
        assertEquals(listOf(nueva(), nueva()), listOf(encabezado, tablet.sesion.current()?.orderId))
        assertEquals(emptyList<Any>(), cobros)
        assertTrue("«Pagar» dice por qué", pantalla.blockedNotice.value?.contains("cóbrala cuando") == true)
    }
    @Test fun `con las personas cambiadas sin internet, separa y espera`() = separaYEspera("UPDATE_DETAILS", """{"orderId":"o1","covers":8}""")
    @Test fun `con otra cuenta fusionada sin internet, separa y espera`() = separaYEspera("MERGE_ORDERS", """{"orderId":"o1","sourceOrderId":"o7"}""")

    private fun noCuenta(vararg filas: String, preparar: suspend TestScope.(TableOrderViewModel) -> Unit) = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla())
        preparar(pantalla)
        assertNull(separarYCobrar(pantalla, "i3"))
        assertEquals(filas.toList() + "SPLIT_ORDER PENDING", tablet.enLaCola())
        assertEquals(listOf(nueva() to 8910), cobros)
    }
    @Test fun `una separación ya deshecha no cuenta`() = noCuenta("SPLIT_ORDER PENDING", "MERGE_ORDERS PENDING") {
        separar(it, "i2")
        deshacer(it, nueva())
    }
    @Test fun `lo de cocina y «Liberar mesa» no cuentan`() = noCuenta("KDS_ITEM_PROGRESS PENDING", "CLEAR_TABLE PENDING") {
        tablet.encolar("KDS_ITEM_PROGRESS", """{"orderId":"o1","status":"COOKING"}""")
        tablet.encolar("CLEAR_TABLE", """{"tableId":"m4","expectedOrderId":"o1"}""")
    }

    // MARK: - Con internet y algo de la cuenta en la cola: primero sube

    /** La fila que ya estaba en la cola de «o1»; el SERVIDOR la deja esperando hasta que se toca «Separar y cobrar», y entonces [contesta]. */
    private suspend fun TestScope.conAlgoEnLaCola(encolar: suspend TestScope.(TableOrderViewModel) -> Unit,
        contesta: (tipo: String, payload: JsonObject) -> SyncAck?): Pair<TableOrderViewModel, AtomicBoolean> {
        val pantalla = conLaPantalla(mesa4EnPantalla())
        encolar(pantalla)
        val alTocar = AtomicBoolean(false)
        val intentos = java.util.concurrent.atomic.AtomicInteger()
        tablet.sincronizar { tipo, payload -> intentos.incrementAndGet(); if (alTocar.get()) contesta(tipo, payload) else null }
        esperarHasta("volver el internet") { intentos.get() > 0 && !pantalla.isLoadingCheck.value }
        return pantalla to alTocar
    }
    private val cobrandose = SyncAck("", "RETRY", errorCode = "ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE")

    @Test fun `si la terminal cobra la cuenta y su ronda espera, no se separa ni se forma`() = runTest {
        val (pantalla, alTocar) = conAlgoEnLaCola({ mandarRonda(it, "Café" to 3000) }) { _, _ -> cobrandose }
        alTocar.set(true)
        assertEquals(terminal, separarYCobrar(pantalla, "i3"))
        assertEquals(listOf("ADD_ITEMS PENDING"), tablet.enLaCola())
        nadaSeSeparo(pantalla)
    }

    @Test fun `si lo que espera es una separación anterior, igual`() = runTest {
        val (pantalla, alTocar) = conAlgoEnLaCola({ separar(it, "i2") }) { _, _ -> cobrandose }
        alTocar.set(true)
        assertEquals(terminal, separarYCobrar(pantalla, "i3"))
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
        assertEquals("o1", tablet.sesion.current()?.orderId)
        assertEquals(emptyList<Any>(), cobros)
    }

    @Test fun `si el SERVIDOR contesta que la terminal la cobra, se lee lo mismo`() = runTest {
        val pantalla = conLaPantalla(mesa4EnPantalla(sinRed = false))
        coEvery { tablet.api.splitOrder(SUCURSAL, "o1", any()) } throws HttpException(Response.error<Any>(409,
            """{"code":"ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE","message":"x","details":{"requestId":"r"}}""".toResponseBody("application/json".toMediaType())))
        assertEquals(terminal, separarYCobrar(pantalla, "i3"))
        assertEquals(emptyList<String>(), tablet.enLaCola())
        assertEquals("o1", tablet.sesion.current()?.orderId)
        assertEquals(emptyList<Any>(), cobros)
    }

    @Test fun `la ronda sube primero y la separación sale directa, con los ids del SERVIDOR`() = runTest {
        var ronda = ""
        var pedida: SplitOrderRequest? = null
        elServidorSepara { pedida = it }
        val (pantalla, alTocar) = conAlgoEnLaCola({ ronda = mandarRonda(it, "Pozole" to 9000) }) { tipo, _ ->
            if (tipo != "ADD_ITEMS") null else {
                tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, POZOLE, OrderDetailItem("i9", null, "Pozole", 1, 90.0, 90.0, parteCents = 8910, externalId = "sync:$ronda:0"), total = 336.6, version = 4)
                SyncAck("", "ACKED", result = json("""{"orderId":"o1","version":4}"""))
            }
        }
        alTocar.set(true)
        assertNull(separarYCobrar(pantalla, "sync:$ronda:0"))
        assertEquals(listOf("i9"), pedida?.itemIds)
        assertEquals(listOf("ADD_ITEMS ACKED", "SPLIT_ORDER ACKED"), tablet.enLaCola())
        assertEquals(listOf("o2" to 8910), cobros)
    }

    @Test fun `si nadie contesta en 10 s, se forma detrás y se cobra en efectivo`() = runTest {
        val (pantalla, _) = conAlgoEnLaCola({ separar(it, "i2") }) { _, _ -> null }
        val primera = nueva()
        coEvery { tablet.api.syncIntents(SUCURSAL, any(), any()) } coAnswers { awaitCancellation() }
        val respuestas = mutableListOf<String?>()
        pantalla.separarYCobrar(listOf("i3")) { respuestas += it }
        repeat(20) { runCurrent(); Thread.sleep(10) }
        assertEquals("sigue «Separando…»", 0, respuestas.size)
        advanceTimeBy(10_001)
        esperarHasta("abrir el cobro") { respuestas.isNotEmpty() && atendidos == 1 }
        assertEquals(listOf<String?>(null), respuestas)
        assertNotEquals(primera, nueva())
        assertEquals(listOf("SPLIT_ORDER PENDING", "SPLIT_ORDER PENDING"), tablet.enLaCola())
        assertEquals(listOf(nueva() to 8910), cobros)
        assertEquals(true, tablet.sesion.current()?.cobroSinRed)
    }

    // MARK: - El botón en gris

    @Test fun `el botón sale en gris con lo que ya se sabe y se prende solo`() = runTest {
        val pantalla = mesa4EnPantalla()
        esperarHasta("leer la cola") { pantalla.motivoParaNoSeparar == null }
        pantalla.addCustomAmount("Café", 3000)
        assertEquals("Envía o quita los productos pendientes antes de dividir", pantalla.motivoParaNoSeparar)
        pantalla.pending.value.forEach { pantalla.removePending(it.item.id) }
        assertNull(pantalla.motivoParaNoSeparar)

        tablet.encolar("COMP_ORDER", """{"orderId":"o1"}""")
        pantalla.loadCheck()
        esperarHasta("leer la cola") { pantalla.motivoParaNoSeparar == cambiosSinSubir }
        tablet.sincronizar { _, _ -> SyncAck("", "ACKED", result = json("""{"orderId":"o1","version":4}""")) }
        esperarHasta("prenderse") { pantalla.motivoParaNoSeparar == null }
    }

    @Test fun `un producto o ninguno dicen por qué, y con dos manda el motivo de la cuenta`() {
        assertEquals("Primero envía a cocina lo que quieras separar.", motivoDeSepararEnGris(0, cuentaSinLeer = false, motivo = terminal))
        assertEquals(CUENTA_SIN_LEER_ESPERA, motivoDeSepararEnGris(0, cuentaSinLeer = true, motivo = null))
        assertEquals("Necesitas al menos 2 productos: uno se va a la cuenta nueva y otro se queda en esta.", motivoDeSepararEnGris(1, false, null))
        assertEquals(terminal, motivoDeSepararEnGris(2, false, terminal))
        assertNull(motivoDeSepararEnGris(2, false, null))
    }

    // MARK: - «Por puesto»

    private fun TestScope.porPuesto(pantalla: TableOrderViewModel): Pair<Boolean, String?> {
        var dijo: Pair<Boolean, String?>? = null
        pantalla.splitBySeat { ok, texto -> dijo = ok to texto }
        esperarHasta("dividir por puesto") { dijo != null }
        return dijo!!
    }
    private val porPuestos = mesa4(TACOS.copy(seat = 1), REFRESCO.copy(seat = 2), POZOLE.copy(seat = 2))

    @Test fun `«Por puesto» se frena con lo mismo`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = porPuestos)
        cobrarla()
        assertEquals(false to yaCobrada, porPuesto(pantalla))
        assertEquals(listOf("PAY_CASH PENDING"), tablet.enLaCola())
        tablet.cobroEnOtraCola = null
        assertEquals(false to sinPoderRevisar, porPuesto(pantalla))
    }

    @Test fun `«Por puesto» sin internet dice que falta sincronizar`() = runTest {
        assertEquals(true to SE_APLICARA_AL_SINCRONIZAR, porPuesto(mesa4EnPantalla(cuenta = porPuestos)))
        assertEquals(listOf("SPLIT_BY_SEAT PENDING"), tablet.enLaCola())
    }

    // MARK: - La pantalla

    /** `TableOrderScreen` no cabe en una prueba: se revisa que atienda [CambioDeCuenta] por «Pagar» y que mover y dividir digan lo mismo. */
    @Test fun `la pantalla cobra la cuenta nueva por «Pagar» y dice «Envía o quita»`() {
        val fuente = File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt").readText()
        assertTrue(fuente.contains("AlCambiarDeCuenta(viewModel) { session = it.sesion; showSplitModes = false; if (it.cobrar) firePagar() }"))
        assertTrue(fuente.contains("viewModel.separarYCobrar(ids)"))
        assertEquals(listOf(0, 2, 2), listOf("Envía o borra", "ENVIA_ANTES_DE_MOVER", "ENVIA_ANTES_DE_DIVIDIR").map { fuente.split(it).size - 1 })
        assertEquals("Envía o quita los productos pendientes antes de mover", ENVIA_ANTES_DE_MOVER)
        assertEquals("Envía o quita los productos pendientes antes de dividir", ENVIA_ANTES_DE_DIVIDIR)
    }
}
