package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.customers.data.model.GrupoDelCliente
import com.avoqado.pos.loyalty.data.FichaDelEscaneo
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.tables.data.AddItemsRequest
import com.avoqado.pos.tables.data.AddItemsResponse
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.OrderDetailsRequest
import com.avoqado.pos.tables.data.OrderDetailsResponse
import com.avoqado.pos.tables.data.OrderDetailsResult
import com.avoqado.pos.tables.data.RemovedDiscount
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.TablesResponse
import com.avoqado.pos.tables.data.UpdatedOrder
import com.avoqado.pos.tables.domain.CAMBIO_EN_CAMINO
import com.avoqado.pos.tables.domain.LO_ENVIADO_IGUAL_POR_LA_TERMINAL
import com.avoqado.pos.tables.domain.LO_ENVIADO_IGUAL_POR_UN_PAGO
import com.avoqado.pos.tables.domain.LO_ENVIADO_IGUAL_AL_SINCRONIZAR
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import com.avoqado.pos.tables.presentation.HoraFelizDePrueba.Companion.AGREGADO
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 🔴 DINERO. El descuento de un grupo de clientes en una mesa (hz:2eb4740a:D14): lo que falta por enviar lo decide la tablet cuando el
 * SERVIDOR contesta (o cuando el cambio queda en la cola); lo ya enviado, el SERVIDOR. Pantalla, repositorio, cola y disco reales. Qué le
 * toca a cada renglón lo prueba `AlCambiarDeClienteTest`; aquí, cuándo se decide y con qué grupo.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GrupoEnMesasTest : ConTabletaDePrueba() {
    private companion object {
        /** Lo que se agrega después de [HoraFelizDePrueba.termina]. */
        const val DESPUES = "2026-12-29T02:30:00Z"
    }

    private val api = tablet.api

    private fun deGrupo(id: String, grupo: String, porcentaje: Double) =
        ReglaAutomatica(id = id, name = id, porcentaje = porcentaje, customerGroupId = grupo, requiere = listOf("GRUPO"), scope = "ITEM", firma = "firma-$id")

    /** De 18:00 a 19:59, 20 % a todos. A toda hora, 30 % al grupo A y 10 % al B. Al empezar son las 18:30. */
    private val reglas = listOf(
        ReglaAutomatica(id = "hora", name = "Hora feliz", value = 20.0, scope = "ITEM", timeFrom = "18:00", timeUntil = "19:59", firma = "firma-hora"),
        deGrupo("socias", "grupo-a", 30.0), deGrupo("vecinos", "grupo-b", 10.0),
    )
    private val caja = HoraFelizDePrueba(SUCURSAL, reglas)

    private val a = GrupoDelCliente("grupo-a", "Socias")
    /** Lupita y Ana son del grupo A; Beto, del B; Zoe no tiene. */
    private val grupos = mapOf("lupita" to a, "ana" to a, "beto" to GrupoDelCliente("grupo-b", "Vecinos"))

    private val limonada = Product(id = "p-limonada", name = "Limonada", priceValue = 100.0)
    private val cafe = Product(id = "p-cafe", name = "Café", priceValue = 50.0)
    private val jamon = Product(id = "p-jamon", name = "Jamón", priceValue = 200.0, soldByWeight = true)

    /** Lo que contesta el SERVIDOR al cambiar los datos de la cuenta. */
    private var contesta: suspend (OrderDetailsRequest) -> OrderDetailsResponse = { guarda(it); OrderDetailsResponse() }

    init {
        tablet.ponAutomaticos = caja.pon
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers {
            val cambio = thirdArg<OrderDetailsRequest>()
            tablet.enLinea { }
            contesta(cambio)
        }
    }

    // MARK: - El SERVIDOR

    private fun cuentaDe(cliente: String?, vararg items: OrderDetailItem = arrayOf(TACOS), version: Int = 3) =
        mesa4(*items, version = version).copy(customerId = cliente, customerGroup = grupos[cliente])

    /** La cuenta queda con ese cliente: la siguiente lectura ya lo trae. */
    private fun guarda(cambio: OrderDetailsRequest) = quedaDe(cambio.customerId?.ifEmpty { null })
    private fun quedaDe(cliente: String?) {
        val antes = tablet.cuentas.getValue("o1")
        tablet.cuentas["o1"] = antes.copy(customerId = cliente, customerGroup = grupos[cliente], version = antes.version!! + 1)
    }

    private fun laCuentaNoSePuedeLeer() {
        coEvery { api.getOrderDetail(SUCURSAL, any()) } answers { tablet.lecturas.incrementAndGet(); throw UnknownHostException("sin red") }
    }

    private fun rechazo(codigo: Int = 400) = HttpException(Response.error<Any>(codigo, """{"message":"No se pudo"}""".toResponseBody()))

    // MARK: - Los toques

    private fun quieta(p: TableOrderViewModel) = !p.isLoadingCheck.value && !p.hayMutacionEnVuelo &&
        !tablet.repo.hayAlgoEnElAire(SUCURSAL, tablet.sesion.current()?.idsDeLaOrden.orEmpty())

    /** Lo que la pantalla anota después de leer va aparte: se le da tiempo de sobra antes de afirmar que NO se movió nada. */
    private fun TestScope.asentar(p: TableOrderViewModel) {
        esperarHasta("quedarse quieta") { quieta(p) }
        unMomento()
        esperarHasta("quedarse quieta") { quieta(p) }
    }

    /** Para afirmar que algo NO pasó. */
    private fun TestScope.unMomento() = repeat(30) { testScheduler.runCurrent(); Thread.sleep(2) }

    private fun toca(p: TableOrderViewModel, cliente: String?) =
        p.updateDetails(customerId = cliente.orEmpty(), customerGroupId = grupos[cliente]?.id.orEmpty())

    private fun TestScope.elige(p: TableOrderViewModel, cliente: String?) { toca(p, cliente); asentar(p) }

    private fun TestScope.lee(p: TableOrderViewModel) { p.loadCheck(); asentar(p) }

    private suspend fun TestScope.mesaDe(cliente: String?, vararg items: OrderDetailItem = arrayOf(TACOS), sinRed: Boolean = false) =
        mesa4EnPantalla(sinRed = false, cuenta = cuentaDe(cliente, *items)).also { asentar(it); tablet.conRed.value = !sinRed }

    private fun TableOrderViewModel.lineas(): List<CartItem> = pending.value.map { it.item }
    private fun TableOrderViewModel.precios() = lineas().map { it.totalPrice }
    private fun TableOrderViewModel.nombres() = lineas().map { it.automaticoVigente?.nombre }

    /** Cierra la app y la vuelve a abrir en la cuenta. */
    private fun TestScope.reabrir(conRed: Boolean = false, abrir: () -> Unit = tablet::abrirMesa4): TableOrderViewModel {
        tablet.conRed.value = conRed
        tablet.encender()
        abrir()
        return tablet.pantalla().also { lee(it) }
    }

    private fun TestScope.subeLaCola(contesta: (tipo: String, payload: JsonObject) -> SyncAck?) {
        val planos = tablet.planos.get()
        tablet.sincronizar(contesta)
        esperarHasta("subir la cola") { tablet.enLaCola().none { it.endsWith("PENDING") } && tablet.planoAlDia(planos + 1) }
    }

    private fun confirmado(cuenta: String = "o1") = SyncAck("", "ACKED", result = json("""{"orderId":"$cuenta","version":9}"""))

    // MARK: - Con internet

    @Test fun `con la cuenta de Lupita un producto nuevo entra con su descuento, y todos guardan a que hora se agregaron`() = runTest {
        val mesa = mesaDe("lupita")
        mesa.addProduct(limonada)
        mesa.addProductWithModifiers(cafe, 2, emptyList(), "tibio")
        mesa.addProductByWeight(jamon, 0.5)
        assertEquals(listOf(7_000, 7_000, 7_000), mesa.precios())
        assertEquals(listOf("socias", "socias", "socias"), mesa.nombres())

        caja.termina()
        quedaDe(null)
        lee(mesa)
        mesa.addProduct(cafe)
        mesa.addProductWithModifiers(cafe, 1, emptyList(), "frío")
        mesa.addProductByWeight(jamon, 0.5)
        mesa.addCustomAmount("Descorche", 15_000)
        assertEquals(listOf(null, null, null, null), mesa.nombres().takeLast(4))
        assertEquals("sin descuento también; un importe libre no", listOf(DESPUES, DESPUES, DESPUES, null), mesa.lineas().takeLast(4).map { it.agregadoEn })
    }

    @Test fun `elegirla con tres sin enviar los decide al contestar el SERVIDOR, y quitarla los regresa a la hora en que se agregaron`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        caja.termina()
        mesa.addProduct(cafe)
        mesa.addProductByWeight(jamon, 0.5)
        val antes = mesa.pending.value
        assertEquals("montaje", listOf(8_000, 5_000, 10_000), mesa.precios())

        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        contesta = { llego.complete(Unit); puerta.await(); guarda(it); OrderDetailsResponse() }
        toca(mesa, "lupita")
        esperarHasta("mandar el cambio") { llego.isCompleted }
        assertEquals("todavía no contesta", antes, mesa.pending.value)
        puerta.complete(Unit)
        esperarHasta("decidir los tres") { mesa.precios() == listOf(7_000, 3_500, 7_000) }
        asentar(mesa)
        assertEquals(listOf("socias", "socias", "socias"), mesa.nombres())

        contesta = { guarda(it); OrderDetailsResponse() }
        elige(mesa, null)
        assertEquals("la limonada recupera la hora feliz de las 18:30", listOf(8_000, 5_000, 10_000), mesa.precios())
        assertEquals(antes, mesa.pending.value)
    }

    @Test fun `si el SERVIDOR rechaza el cambio, nada se movio y lo nuevo entra como antes`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        val antes = mesa.pending.value
        contesta = { throw rechazo() }
        elige(mesa, "lupita")
        assertTrue(mesa.actionIsError.value)
        assertEquals(antes, mesa.pending.value)
        mesa.addProduct(cafe)
        assertEquals(listOf("Hora feliz", "Hora feliz"), mesa.nombres())
    }

    /** Sólo el GRUPO manda: Ana es del mismo que Lupita, así que ni lo que se le quitó a mano vuelve. */
    @Test fun `otra persona del mismo grupo no mueve nada`() = runTest {
        val mesa = mesaDe("lupita")
        mesa.addProduct(limonada)
        mesa.quitarAutomatico(mesa.lineas().single().id)
        val antes = mesa.pending.value
        elige(mesa, "ana")
        assertEquals(antes, mesa.pending.value)
    }

    @Test fun `Repetir usa el grupo de la cuenta y la hora de ahora`() = runTest {
        caja.termina()
        val mesa = mesaDe("lupita", OrderDetailItem("i1", "p-cafe", "Café", 2, 50.0, 100.0))
        mesa.repeatCourse(null)
        assertEquals(listOf(7_000), mesa.precios())
        assertEquals(listOf(DESPUES), mesa.lineas().map { it.agregadoEn })
    }

    @Test fun `otro aparato cambio al cliente y al leer la cuenta se decide otra vez, solo si el grupo es otro`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        mesa.addProduct(cafe)
        quedaDe("lupita")
        lee(mesa)
        assertEquals(listOf(7_000, 3_500), mesa.precios())

        mesa.quitarAutomatico(mesa.lineas().last().id)
        val conUnoQuitado = mesa.pending.value
        quedaDe("ana")
        lee(mesa)
        assertEquals("mismo grupo", conUnoQuitado, mesa.pending.value)

        quedaDe("beto")
        lee(mesa)
        assertEquals("la limonada recupera su hora feliz; al café se le había quitado el suyo", listOf(8_000, 5_000), mesa.precios())
    }

    // MARK: - La ronda en vuelo

    /** «Enviar» ya salió y el SERVIDOR no contesta: lo que devuelve la contesta. */
    private fun TestScope.enviaYNoContesta(p: TableOrderViewModel): CompletableDeferred<Result<UpdatedOrder>> {
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Result<UpdatedOrder>>()
        coEvery { api.addOrderItems(SUCURSAL, any(), any()) } coAnswers { llego.complete(Unit); AddItemsResponse(data = puerta.await().getOrThrow()) }
        p.sendRound()
        esperarHasta("mandar la ronda") { llego.isCompleted }
        return puerta
    }

    // «Enviar» y el cambio de cliente se esperan: si se cruzan, el SERVIDOR guarda el precio de un cliente con el nombre de otro.

    /** Lo que recibió el SERVIDOR, en su orden: «cliente lupita» o «ronda [la firma del descuento de cada renglón]». */
    private val llegaron = CopyOnWriteArrayList<String>()

    private fun elServidorAnota(antesDeContestar: suspend (OrderDetailsRequest) -> Unit = {}) {
        contesta = { llegaron += "cliente ${it.customerId}"; antesDeContestar(it); guarda(it); OrderDetailsResponse() }
        coEvery { api.addOrderItems(SUCURSAL, any(), any()) } coAnswers {
            llegaron += "ronda ${thirdArg<AddItemsRequest>().items.map { it.autoDiscount?.firma }}"
            AddItemsResponse(data = UpdatedOrder(secondArg(), 5))
        }
    }

    /** Con la cuenta de [antes] y una limonada sin enviar, elige a [cliente] y toca «Enviar» (dos veces) sin que el cambio haya contestado. */
    private suspend fun TestScope.eligeYEnvia(antes: String?, cliente: String?, contesta: suspend (OrderDetailsRequest) -> Unit = {}): Pair<TableOrderViewModel, CompletableDeferred<Unit>> {
        val mesa = mesaDe(antes)
        mesa.addProduct(limonada)
        val puerta = CompletableDeferred<Unit>()
        elServidorAnota { puerta.await(); contesta(it) }
        toca(mesa, cliente)
        repeat(2) { mesa.sendRound() }
        esperarHasta("mandar el cambio") { llegaron.isNotEmpty() }
        unMomento()
        assertEquals("la ronda espera", listOf("cliente ${cliente.orEmpty()}"), llegaron)
        assertTrue("«Enviando…»", mesa.isSending.value)
        return mesa to puerta
    }

    @Test fun `elegir a Lupita y Enviar en seguida, la ronda sale una vez, con su descuento`() = runTest {
        val (mesa, puerta) = eligeYEnvia(null, "lupita")
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals(listOf("cliente lupita", "ronda [firma-socias]"), llegaron)
        assertEquals(emptyList<Int>(), mesa.precios())
    }

    @Test fun `quitar a Lupita y Enviar en seguida, la ronda sale sin su descuento`() = runTest {
        val (mesa, puerta) = eligeYEnvia("lupita", null)
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals(listOf("cliente ", "ronda [firma-hora]"), llegaron)
    }

    @Test fun `si el cambio que espera Enviar cae en la cola, la ronda sale con el descuento de Lupita`() = runTest {
        val (mesa, puerta) = eligeYEnvia(null, "lupita") { throw SocketTimeoutException("el SERVIDOR no contestó") }
        puerta.complete(Unit)
        esperarHasta("mandar la ronda") { llegaron.size == 2 }
        assertEquals("ronda [firma-socias]", llegaron.last())
        assertEquals(listOf("UPDATE_DETAILS PENDING"), tablet.enLaCola().filter { it.startsWith("UPDATE_DETAILS") })
        asentar(mesa)
    }

    @Test fun `si el SERVIDOR rechaza el cambio que espera Enviar, la ronda sale con lo de antes`() = runTest {
        val (mesa, puerta) = eligeYEnvia(null, "lupita") { throw rechazo() }
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals(listOf("cliente lupita", "ronda [firma-hora]"), llegaron)
    }

    /** La ronda no se va a la otra cuenta ni se pierde: al volver sigue por enviar, ya con el precio de Lupita. */
    @Test fun `cambiar de mesa mientras Enviar espera deja la ronda por enviar en la suya`() = runTest {
        tablet.cuentas["o2"] = cuentaDe(null).copy(id = "o2", orderNumber = "1002")
        val (mesa, puerta) = eligeYEnvia(null, "lupita")
        tablet.abrir(TableSession.Active("m5", "5", "Salón", "o2", "1002", 3, 24750, TableSession.Mode.ORDERING))
        mesa.loadCheck()
        esperarHasta("abrir la mesa 5") { mesa.pending.value.isEmpty() }
        mesa.addProduct(cafe)
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals(listOf("cliente lupita"), llegaron)
        assertEquals("la mesa 5", listOf(4_000), mesa.precios())
        assertFalse(mesa.isSending.value)

        tablet.abrirMesa4()
        lee(mesa)
        assertEquals("la mesa 4", listOf(7_000), mesa.precios())
    }

    // Se cerró la pantalla con «Enviar» tocado y la app sigue viva: lo que ya se mandó llega a cocina igual. (Si muere la app, queda por enviar.)

    private fun comandas(): Int {
        val hojas = mutableListOf<List<ComandaDispatcher.Pedido>>()
        runCatching { verify { tablet.cocina.despacharEnFondo(any(), any(), capture(hojas), any(), any(), any(), any(), any()) } } // sin ninguna, truena
        return hojas.size
    }

    /** Una fila, una comanda y nada por enviar; tampoco al volver a abrir la mesa. */
    private fun TestScope.salioUnaVez(firma: String) {
        esperarHasta("mandarla a cocina") { comandas() > 0 }
        unMomento()
        assertEquals(1 to listOf("ADD_ITEMS PENDING"), comandas() to tablet.enLaCola())
        assertEquals(firma, firmaEnLaCola())
        assertEquals("al volver a abrirla", emptyList<Int>() to 1, tablet.pantalla().also { lee(it) }.let { it.precios() to it.queued.value.size })
        assertEquals(1 to listOf("ADD_ITEMS PENDING"), comandas() to tablet.enLaCola())
    }

    @Test fun `cerrar la pantalla mientras Enviar espera manda la ronda ya, por la cola y con su comanda`() = runTest {
        val (mesa, puerta) = eligeYEnvia(null, "lupita")
        mesa.viewModelScope.cancel()
        esperarHasta("escribir la ronda") { tablet.enLaCola().isNotEmpty() }
        assertEquals("sin esperar a que conteste el cambio", listOf("cliente lupita"), llegaron)
        puerta.complete(Unit)
        esperarHasta("guardar a Lupita") { !tablet.repo.hayAlgoEnElAire(SUCURSAL, setOf("o1")) }
        salioUnaVez("firma-hora")
    }

    /** El cambio contesta y la pantalla se cierra en ese instante; con [despues], cuando la ronda ya empezó a escribirse. */
    private suspend fun TestScope.cierraAlTocarle(despues: Boolean) {
        val (mesa, puerta) = eligeYEnvia(null, "lupita")
        val escrita = CompletableDeferred<Unit>()
        if (despues) tablet.disco.antesDeEscribir = { escrita.await() }
        CoroutineScope(Dispatchers.Unconfined).launch {
            mesa.pending.first { it.single().item.totalPrice == 7_000 } // se decide, y en ese mismo paso le toca
            launch(tablet.hilo) { if (despues) yield(); mesa.viewModelScope.cancel(); escrita.complete(Unit) }
        }
        puerta.complete(Unit)
        salioUnaVez("firma-socias")
        assertEquals("nunca en línea", listOf("cliente lupita"), llegaron)
    }

    @Test fun `cerrar la pantalla en el instante en que a Enviar le toca, la ronda sale una vez`() = runTest { cierraAlTocarle(despues = false) }

    @Test fun `cerrar la pantalla cuando la ronda ya se esta escribiendo, sale una vez`() = runTest { cierraAlTocarle(despues = true) }

    @Test fun `mientras Enviar espera no se sale de la mesa, como con la ronda en camino`() = runTest {
        val (mesa, puerta) = eligeYEnvia(null, "lupita")
        assertFalse(mesa.exitToFloor())
        assertEquals("La cuenta se está actualizando. Intenta en un momento.", mesa.blockedNotice.value)
        puerta.complete(Unit)
        asentar(mesa)
        assertTrue("ya salió", mesa.exitToFloor())
    }

    @Test fun `el cambio de cliente de una mesa no detiene el Enviar de otra`() = runTest {
        val mesa = mesaDe(null)
        tablet.cuentas["o2"] = cuentaDe(null).copy(id = "o2", orderNumber = "1002")
        val puerta = CompletableDeferred<Unit>()
        elServidorAnota { puerta.await() }
        toca(mesa, "lupita")
        esperarHasta("mandar el cambio") { llegaron.isNotEmpty() }
        tablet.abrir(TableSession.Active("m5", "5", "Salón", "o2", "1002", 3, 24750, TableSession.Mode.ORDERING))
        mesa.loadCheck()
        mesa.addProduct(cafe)
        mesa.sendRound()
        esperarHasta("mandar la ronda de la mesa 5") { llegaron.size == 2 }
        puerta.complete(Unit)
        asentar(mesa)
    }

    @Test fun `sin internet nadie espera y quedan en la cola en el orden en que se tocaron`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        mesa.addProduct(limonada)
        toca(mesa, "lupita")
        mesa.sendRound()
        esperarHasta("quedar los dos en la cola") { tablet.enLaCola() == listOf("UPDATE_DETAILS PENDING", "ADD_ITEMS PENDING") }
        asentar(mesa)
        assertEquals("firma-socias", firmaEnLaCola())
    }

    @Test fun `una mesa abierta sin internet tampoco espera`() = runTest {
        abrirSinRed()
        val mesa = tablet.pantalla().also { lee(it) }
        mesa.addProduct(limonada)
        toca(mesa, "lupita")
        mesa.sendRound()
        esperarHasta("mandar la ronda") { mesa.queued.value.size == 1 && quieta(mesa) }
        assertEquals("firma-socias", firmaEnLaCola())
        mesa.addProduct(cafe)
        mesa.sendRound()
        toca(mesa, null)
        esperarHasta("quitarla") { mesa.grupoDeLaCuenta == null }
        asentar(mesa)
        assertEquals(listOf("UPDATE_DETAILS", "ADD_ITEMS", "ADD_ITEMS", "UPDATE_DETAILS"), tablet.disco.filas.map { it.type }.filter { it != "OPEN_TABLE" })
        assertEquals("se envió antes de quitarla", "firma-socias", firmaEnLaCola())
    }

    private fun firmaEnLaCola() = tablet.payload("ADD_ITEMS").getValue("items").jsonArray.single().jsonObject
        .getValue("autoDiscount").jsonObject.getValue("firma").jsonPrimitive.content

    /** Al revés: «Enviar» primero. El cliente se guarda cuando la ronda ya está en la cuenta, y el SERVIDOR la mueve con lo demás enviado. */
    private suspend fun TestScope.enviaYElige(antes: String?, cliente: String?, cafeAntes: Int, cafeDespues: Int) {
        val mesa = mesaDe(antes)
        elServidorAnota()
        mesa.addProduct(limonada)
        val ronda = enviaYNoContesta(mesa)
        mesa.addProduct(cafe)
        toca(mesa, cliente)
        unMomento()
        assertEquals("el cambio espera", emptyList<String>(), llegaron)
        assertEquals("y nada se ha movido", cafeAntes, mesa.precios().last())
        ronda.complete(Result.success(UpdatedOrder("o1", 5)))
        asentar(mesa)
        assertEquals(listOf("cliente ${cliente.orEmpty()}"), llegaron)
        assertEquals("lo que no iba en la ronda", listOf(cafeDespues), mesa.precios())
    }

    @Test fun `Enviar y elegir a Lupita en seguida, el cambio sale cuando la ronda ya contesto`() = runTest { enviaYElige(null, "lupita", 4_000, 3_500) }

    @Test fun `Enviar y quitar a Lupita en seguida, el cambio sale cuando la ronda ya contesto`() = runTest { enviaYElige("lupita", null, 3_500, 4_000) }

    @Test fun `si esa ronda se rechaza, lo que regresa se decide con el cliente de ahora`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        val ronda = enviaYNoContesta(mesa)
        toca(mesa, "lupita")
        ronda.complete(Result.failure(rechazo()))
        asentar(mesa)
        assertEquals("lupita", tablet.cuentas.getValue("o1").customerId)
        assertEquals(listOf(7_000), mesa.precios())
    }

    @Test fun `tras una ronda rechazada, recargar el plano no detiene el cambio de cliente`() = runTest {
        val mesa = mesaDe(null)
        elServidorAnota()
        mesa.addProduct(limonada)
        val ronda = enviaYNoContesta(mesa)
        val plano = CompletableDeferred<Unit>()
        coEvery { api.getTables(SUCURSAL, any()) } coAnswers { plano.await(); TablesResponse(data = tablet.plano) }
        toca(mesa, "lupita")
        ronda.complete(Result.failure(rechazo()))
        esperarHasta("mandar el cambio") { llegaron.isNotEmpty() }
        plano.complete(Unit)
        asentar(mesa)
    }

    /** Se cerró la mesa con la ronda en el aire: la ronda cae en la cola y el cambio de cliente que la esperaba sale igual. */
    @Test fun `cerrar la pantalla con el cambio de cliente esperando a la ronda no lo pierde`() = runTest {
        val mesa = mesaDe(null)
        elServidorAnota()
        mesa.addProduct(limonada)
        enviaYNoContesta(mesa)
        toca(mesa, "lupita")
        unMomento()
        assertEquals("el cambio espera", emptyList<String>(), llegaron)
        mesa.viewModelScope.cancel()
        esperarHasta("guardar a Lupita") { tablet.cuentas.getValue("o1").customerId == "lupita" }
        assertEquals(listOf("ADD_ITEMS PENDING"), tablet.enLaCola())
    }

    @Test fun `una ronda rechazada sin cambio de cliente regresa identica`() = runTest {
        val mesa = mesaDe("lupita")
        mesa.addProduct(limonada)
        mesa.quitarAutomatico(mesa.lineas().single().id)
        val antes = mesa.pending.value
        enviaYNoContesta(mesa).complete(Result.failure(rechazo()))
        asentar(mesa)
        assertEquals(antes, mesa.pending.value)
    }

    @Test fun `la respuesta de Enviar no borra el grupo de la cuenta`() = runTest {
        val mesa = mesaDe("lupita")
        mesa.addProduct(limonada)
        laCuentaNoSePuedeLeer()
        enviaYNoContesta(mesa).complete(Result.success(UpdatedOrder("o1", 5)))
        asentar(mesa)
        assertEquals("montaje: ya se envió", emptyList<Int>(), mesa.precios())
        mesa.addProduct(cafe)
        assertEquals(listOf(3_500), mesa.precios())
    }

    /** 🔴 La hora y lo quitado salen de lo guardado: ni el reintento ni la cola ponen «ahora». */
    @Test fun `la ronda dice cuando se agrego y lo que se le quito, igual en linea y en la cola`() = runTest {
        val mesa = mesaDe("lupita")
        mesa.addProduct(limonada)
        mesa.quitarAutomatico(mesa.lineas().single().id)
        mesa.addProduct(cafe)
        caja.termina()
        tablet.conRed.value = false
        val enLinea = mutableListOf<AddItemsRequest>()
        coEvery { api.addOrderItems(SUCURSAL, any(), capture(enLinea)) } answers { throw UnknownHostException("se perdió la respuesta") }
        mesa.sendRound()
        esperarHasta("quedar en la cola") { tablet.enLaCola() == listOf("ADD_ITEMS PENDING") }
        asentar(mesa)

        assertEquals(listOf(AGREGADO to listOf("socias"), AGREGADO to null), enLinea.single().items.map { it.addedAt to it.removedAutoDiscounts })
        val enCola = tablet.payload("ADD_ITEMS").getValue("items").jsonArray.map { it.jsonObject }
        assertEquals(listOf(AGREGADO, AGREGADO), enCola.map { it.getValue("addedAt").jsonPrimitive.content })
        assertEquals(json("""{"x":["socias"]}""")["x"], enCola.first()["removedAutoDiscounts"])
        assertFalse("sin quitados no viaja", "removedAutoDiscounts" in enCola.last())
    }

    // MARK: - Carreras

    /** Desde una tablet no hay dos en el aire: el segundo se niega, así que sus respuestas nunca llegan al revés. */
    @Test fun `el segundo cambio de cliente no sale mientras el primero sigue en el aire`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        val puerta = CompletableDeferred<Unit>()
        val llegaron = mutableListOf<String?>()
        contesta = { llegaron += it.customerId; puerta.await(); guarda(it); OrderDetailsResponse() }
        toca(mesa, "lupita")
        esperarHasta("mandar el primero") { llegaron.size == 1 }
        toca(mesa, "beto")
        esperarHasta("decirle que espere") { mesa.actionIsError.value }
        assertEquals(CAMBIO_EN_CAMINO, mesa.actionMessage.value)
        assertEquals("nada se movió todavía", null to listOf(8_000), mesa.grupoDeLaCuenta to mesa.precios())
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals("grupo-a" to listOf(7_000), mesa.grupoDeLaCuenta to mesa.precios())
        elige(mesa, "beto")
        assertEquals(listOf("lupita", "beto"), llegaron)
        assertEquals("grupo-b" to listOf(8_000), mesa.grupoDeLaCuenta to mesa.precios())
    }

    /** El primero ya contestó y sigue leyendo la cola en un disco lento cuando contesta el segundo. */
    @Test fun `el primer cambio, atorado en el disco, no le gana al segundo`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        laCuentaNoSePuedeLeer() // sin otra lectura que lo corrija
        val (leyendo, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        tablet.disco.antesDeLeerLosTipos = { if (leyendo.complete(Unit)) puerta.await() }
        toca(mesa, "beto")
        esperarHasta("leer la cola") { leyendo.isCompleted }
        toca(mesa, "lupita")
        esperarHasta("contestar el segundo") { mesa.grupoDeLaCuenta == "grupo-a" }
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals("grupo-a" to listOf(7_000), mesa.grupoDeLaCuenta to mesa.precios())
    }

    /** La cuenta se leyó sin cliente y, mientras su lectura espera al disco, el MESERO elige a Lupita. */
    @Test fun `una lectura de antes del cambio no lo deshace al terminar despues`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        val puerta = CompletableDeferred<Unit>()
        val atoradas = AtomicInteger()
        var lento = false
        tablet.disco.antesDeLeerLosTipos = { if (lento) { atoradas.incrementAndGet(); puerta.await() } }
        coEvery { api.getOrderDetail(SUCURSAL, any()) } answers { lento = true; OrderDetailResponse(order = cuentaDe(null)) }
        mesa.loadCheck()
        esperarHasta("leer la cuenta y atorarse en el disco") { atoradas.get() >= 2 }
        repeat(30) { testScheduler.runCurrent(); Thread.sleep(2) }
        lento = false
        laCuentaNoSePuedeLeer()
        toca(mesa, "lupita")
        esperarHasta("contestar") { mesa.grupoDeLaCuenta == "grupo-a" }
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals("grupo-a" to listOf(7_000), mesa.grupoDeLaCuenta to mesa.precios())
    }

    @Test fun `si al contestar ya se ve otra mesa, esa no se mueve, y la primera se decide al volver`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        tablet.cuentas["o2"] = cuentaDe(null).copy(id = "o2", orderNumber = "1002")
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        contesta = { llego.complete(Unit); puerta.await(); guarda(it); OrderDetailsResponse() }
        toca(mesa, "lupita")
        esperarHasta("mandar el cambio") { llego.isCompleted }

        tablet.abrir(TableSession.Active("m5", "5", "Salón", "o2", "1002", 3, 24750, TableSession.Mode.ORDERING))
        mesa.loadCheck()
        esperarHasta("abrir la mesa 5") { mesa.pending.value.isEmpty() }
        mesa.addProduct(cafe)
        puerta.complete(Unit)
        asentar(mesa)
        assertEquals("la mesa 5", null to listOf(4_000), mesa.grupoDeLaCuenta to mesa.precios())

        tablet.abrirMesa4()
        lee(mesa)
        assertEquals("la mesa 4", "grupo-a" to listOf(7_000), mesa.grupoDeLaCuenta to mesa.precios())
    }

    /** Sin espacio, el renglón y su grupo se quedan como estaban y se dice; el cambio sí quedó en la cola, y al reabrir se decide con él. */
    @Test fun `si el disco no deja guardar, nada cambia y lo dice`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        mesa.addProduct(limonada)
        val antes = mesa.pending.value
        tablet.sinEspacioParaBorradores {
            elige(mesa, "lupita")
            assertEquals(null to antes, mesa.grupoDeLaCuenta to mesa.pending.value)
            assertEquals("No se pudo guardar la cuenta en este aparato" to true, mesa.actionMessage.value to mesa.actionIsError.value)
        }
        assertEquals(listOf(7_000), reabrir().precios())
    }

    // MARK: - Un SERVIDOR anterior no dice el grupo

    @Test fun `si la cuenta no dice el grupo, lo decidido se queda`() = runTest {
        val mesa = mesa4EnPantalla(sinRed = false, cuenta = mesa4(TACOS))
        fun quedaSinDecirGrupo(cliente: String?) = tablet.cuentas.set("o1", tablet.cuentas.getValue("o1").let { it.copy(customerId = cliente, version = it.version!! + 1) })
        assertEquals("montaje", FichaDelEscaneo.SIN_LEER, mesa.check.value?.customerGroup)
        contesta = { quedaSinDecirGrupo(it.customerId); OrderDetailsResponse() }
        mesa.addProduct(limonada)
        elige(mesa, "lupita")
        lee(mesa)
        assertEquals(listOf(7_000), mesa.precios())
    }

    // MARK: - Sin internet

    private fun ultimoGrupoEnLaCola() = tablet.payload("UPDATE_DETAILS").let { it["customerId"]?.jsonPrimitive?.content to it["customerGroupId"]?.jsonPrimitive?.content }

    @Test fun `sin internet el grupo viaja en la fila y lo pendiente se decide al guardarse, tambien al quitarla`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        mesa.addProduct(limonada)
        elige(mesa, "lupita")
        assertEquals("lupita" to "grupo-a", ultimoGrupoEnLaCola())
        assertEquals(listOf(7_000), mesa.precios())
        elige(mesa, null)
        assertEquals("vacío = sin grupo", "" to "", ultimoGrupoEnLaCola())
        assertEquals(listOf(8_000), mesa.precios())
    }

    /** Se tocó a Lupita por error: la cuenta acaba como si no, también cuando suben las dos filas. */
    @Test fun `sin internet, elegir a Lupita y quitarla regresa lo que falta por enviar, y al subir gana la ultima`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        listOf(limonada, cafe).forEach { mesa.addProduct(it) }
        elige(mesa, "lupita")
        assertEquals(listOf(7_000, 3_500), mesa.precios())
        elige(mesa, null)
        assertEquals(listOf(8_000, 4_000), mesa.precios())
        assertEquals(List(2) { "UPDATE_DETAILS PENDING" }, tablet.enLaCola())

        val subieron = CopyOnWriteArrayList<String>()
        tablet.conRed.value = true
        subeLaCola { _, fila -> subieron += fila.getValue("customerId").jsonPrimitive.content; quedaDe(subieron.last().ifEmpty { null }); confirmado() }
        asentar(mesa)
        assertEquals(listOf("lupita", ""), subieron.toList())
        assertEquals(listOf(8_000, 4_000) to false, mesa.precios() to mesa.clientePorSubir)
    }

    /** Review Focus 4. */
    @Test fun `P1 dos cafes para Lupita sin internet, se cierra la app, y al reabrir siguen con su descuento y el siguiente tambien`() = runTest {
        caja.termina()
        val mesa = mesaDe(null, sinRed = true)
        elige(mesa, "lupita")
        repeat(2) { mesa.addProduct(cafe) }
        val antes = mesa.pending.value
        assertEquals(listOf(7_000), mesa.precios())

        val reabierta = reabrir()
        assertEquals(antes, reabierta.pending.value)
        reabierta.addProduct(limonada)
        assertEquals(listOf(7_000, 7_000), reabierta.precios())
    }

    @Test fun `P1 una mesa abierta sin internet, igual, y al subir la cuenta se queda como la vio el cliente`() = runTest {
        abrirSinRed()
        val mesa = tablet.pantalla().also { lee(it) }
        mesa.addProduct(limonada)
        elige(mesa, "lupita")
        val antes = mesa.pending.value
        assertEquals(listOf(7_000), mesa.precios())

        val reabierta = reabrir { tablet.abrir(TableSession.Active("m4", "4", "Salón", "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING, isProvisional = true, localOrderId = "local-1")) }
        assertEquals(antes, reabierta.pending.value)

        tablet.plano = planoConMesa4(OpenCheckSummary("o9", "1009", version = 3))
        tablet.cuentas["o9"] = cuentaDe(null, version = 3).copy(id = "o9") // se lee antes de que suba el cliente
        subeLaCola { tipo, _ -> when (tipo) {
            "OPEN_TABLE" -> SyncAck("", "ACKED", result = json("""{"localOrderId":"local-1","orderId":"o9","orderNumber":"1009","version":3}"""))
            else -> { tablet.cuentas["o9"] = cuentaDe("lupita", version = 4).copy(id = "o9"); confirmado("o9") }
        } }
        esperarHasta("leer la cuenta del SERVIDOR") { reabierta.check.value?.id == "o9" }
        asentar(reabierta)
        assertEquals(antes, reabierta.pending.value)
        reabierta.addProduct(cafe)
        assertEquals(listOf(7_000, 3_500), reabierta.precios())
    }

    @Test fun `mientras el cambio sigue en la cola, una lectura sin el no lo deshace, y si el SERVIDOR lo rechaza si`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        mesa.addProduct(limonada)
        elige(mesa, "lupita")
        coEvery { api.syncIntents(SUCURSAL, any(), any()) } answers { throw UnknownHostException("la cola no sube") }
        tablet.conRed.value = true
        lee(mesa)
        assertEquals("leída sin cliente", null, mesa.check.value?.customerId)
        assertEquals(listOf(7_000), mesa.precios())

        subeLaCola { _, _ -> SyncAck("", "REJECTED", "BUSINESS_RULE", "No se pudo") }
        esperarHasta("regresar") { mesa.precios() == listOf(8_000) }
    }

    /** Su fila ya subió: después de eso manda lo que diga la cuenta, aquí y al reabrir. */
    @Test fun `el que se eligio sin internet no le gana al que puso despues otra caja`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        mesa.addProduct(limonada)
        elige(mesa, "lupita")
        subeLaCola { _, _ -> quedaDe("lupita"); confirmado() }
        asentar(mesa)
        assertEquals(listOf(7_000), mesa.precios())
        quedaDe(null)
        lee(mesa)
        assertEquals(listOf(8_000), mesa.precios())
        assertEquals(listOf(8_000), reabrir().precios())
    }

    /** El MESERO se salió de la mesa con la red lenta: el cambio cayó en la cola cuando ya veía otra. */
    @Test fun `el que quedo en la cola sin que la pantalla lo viera se toma al abrir la mesa`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        mesa.addProduct(limonada)
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o1","customerId":"lupita","customerGroupId":"grupo-a"}""")
        assertEquals(listOf(7_000), reabrir().precios())
    }

    // MARK: - Reabrir no decide

    /** El dueño cambió las reglas mientras la app estaba cerrada: lo que vio el cliente se queda, con y sin internet. */
    @Test fun `reabrir no vuelve a decidir por si solo`() = runTest {
        val mesa = mesaDe("lupita")
        mesa.addProduct(limonada)
        mesa.addProduct(cafe)
        mesa.quitarAutomatico(mesa.lineas().last().id)
        val antes = mesa.pending.value
        tablet.ponAutomaticos = HoraFelizDePrueba(SUCURSAL, listOf(deGrupo("nueva", "grupo-a", 50.0))).pon
        assertEquals("sin internet", antes, reabrir().pending.value)
        assertEquals("con internet", antes, reabrir(conRed = true).pending.value)
    }

    @Test fun `reabrir con la cuenta en otro grupo si decide`() = runTest {
        val mesa = mesaDe("lupita")
        mesa.addProduct(limonada)
        assertEquals("montaje", listOf(7_000), mesa.precios())
        quedaDe(null)
        assertEquals(listOf(8_000), reabrir(conRed = true).precios())
    }

    /** Actualizar la app a media comida: el borrador no dice el grupo ni a qué hora se agregó cada producto. */
    @Test fun `un borrador de la version anterior se lee igual, y al leer que es de Lupita se decide`() = runTest {
        val mesa = mesaDe(null)
        mesa.addProduct(limonada)
        caja.termina()
        mesa.addProduct(cafe)
        val vistas = mesa.precios()
        tablet.borradoresDeAntesDeLosGrupos()
        assertEquals("montaje", listOf(8_000, 5_000), vistas)

        val reabierta = reabrir()
        assertEquals(vistas, reabierta.precios())
        assertEquals("ya no se sabe", listOf(null, null), reabierta.lineas().map { it.agregadoEn })
        quedaDe("lupita")
        tablet.conRed.value = true
        lee(reabierta)
        assertEquals(listOf(7_000, 3_500), reabierta.precios())
    }

    // MARK: - Los avisos

    @Test fun `con un pago o un cobro en la terminal dice que lo enviado se queda igual`() = runTest {
        val mesa = mesaDe(null)
        listOf("PAYMENT" to LO_ENVIADO_IGUAL_POR_UN_PAGO, "TERMINAL_CHARGE" to LO_ENVIADO_IGUAL_POR_LA_TERMINAL, "OTRO" to "Cuenta actualizada").forEach { (motivo, texto) ->
            contesta = { guarda(it); OrderDetailsResponse(data = OrderDetailsResult(sentItemsKept = motivo)) }
            elige(mesa, "lupita")
            assertEquals(texto, mesa.actionMessage.value)
            assertFalse(mesa.actionIsError.value)
            assertEquals("no es de «Sin conexión»", null, mesa.mensajeSinRed.value)
        }
    }

    @Test fun `si ademas se quito un descuento, dice las dos cosas, y da tiempo de leerlas`() = runTest {
        val quitado = "Se quitó el descuento «Cumpleaños» porque era del cliente anterior."
        val mesa = mesaDe("beto")
        contesta = { guarda(it); OrderDetailsResponse(data = OrderDetailsResult(listOf(RemovedDiscount("Cumpleaños")))) }
        elige(mesa, "lupita")
        assertEquals("el de hoy", quitado, mesa.actionMessage.value)
        contesta = { guarda(it); OrderDetailsResponse(data = OrderDetailsResult(listOf(RemovedDiscount("Cumpleaños")), sentItemsKept = "PAYMENT")) }
        elige(mesa, "beto")
        val losDos = "$quitado\n$LO_ENVIADO_IGUAL_POR_UN_PAGO"
        assertEquals(losDos, mesa.actionMessage.value)
        listOf(losDos, LO_ENVIADO_IGUAL_POR_UN_PAGO, LO_ENVIADO_IGUAL_POR_LA_TERMINAL).forEach {
            assertEquals(it, TableOrderViewModel.AVISO_DE_DESCUENTOS_QUITADOS_MS, TableOrderViewModel.duracionDelAvisoDeExito(it))
        }
    }

    @Test fun `mientras un cambio de cliente de esta cuenta este por subir, la pestana Cliente lo dice`() = runTest {
        tablet.cuentas["o2"] = cuentaDe(null).copy(id = "o2", orderNumber = "1002")
        for ((antes, cliente) in listOf(null to "lupita", "lupita" to null)) {
            val mesa = mesaDe(antes, sinRed = true)
            assertFalse("sin cambios", mesa.clientePorSubir)
            elige(mesa, cliente)
            assertTrue("$antes → $cliente", mesa.clientePorSubir)
            assertTrue("al reabrir la app", reabrir().clientePorSubir)

            tablet.abrir(TableSession.Active("m5", "5", "Salón", "o2", "1002", 3, 24750, TableSession.Mode.ORDERING))
            val otra = tablet.pantalla().also { lee(it) }
            assertFalse("la mesa 5", otra.clientePorSubir)
            tablet.abrirMesa4()
            lee(otra)
            assertTrue("de vuelta en la 4", otra.clientePorSubir)

            tablet.conRed.value = true
            subeLaCola { _, _ -> quedaDe(cliente); confirmado() }
            asentar(otra)
            assertFalse("ya subió", otra.clientePorSubir)
        }
    }

    @Test fun `sin internet, con algo enviado y un grupo de por medio, dice que lo enviado puede quedarse con su precio`() = runTest {
        val mesa = mesaDe(null, sinRed = true)
        fun TableOrderViewModel.dice() = actionMessage.value to mensajeSinRed.value
        elige(mesa, "zoe")
        assertEquals("sin grupo, el de hoy", SE_APLICARA_AL_SINCRONIZAR to SE_APLICARA_AL_SINCRONIZAR, mesa.dice())
        elige(mesa, "lupita")
        assertEquals("Se aplicará al sincronizar: lo ya enviado puede quedarse con su precio", mesa.actionMessage.value)
        assertEquals(LO_ENVIADO_IGUAL_AL_SINCRONIZAR to LO_ENVIADO_IGUAL_AL_SINCRONIZAR, mesa.dice())
        elige(mesa, "ana")
        assertEquals("el mismo grupo", SE_APLICARA_AL_SINCRONIZAR to SE_APLICARA_AL_SINCRONIZAR, mesa.dice())
        elige(mesa, null)
        assertEquals("quitarla también", LO_ENVIADO_IGUAL_AL_SINCRONIZAR to LO_ENVIADO_IGUAL_AL_SINCRONIZAR, mesa.dice())
    }

    @Test fun `sin internet y sin nada enviado, el aviso de hoy, y una ronda en la cola ya cuenta como enviada`() = runTest {
        abrirSinRed()
        val mesa = tablet.pantalla().also { lee(it) }
        mesa.addProduct(limonada)
        elige(mesa, "lupita")
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, mesa.actionMessage.value)
        mesa.sendRound()
        esperarHasta("mandar la ronda") { mesa.queued.value.size == 1 && quieta(mesa) }
        elige(mesa, null)
        assertEquals(LO_ENVIADO_IGUAL_AL_SINCRONIZAR, mesa.actionMessage.value)
    }
}
