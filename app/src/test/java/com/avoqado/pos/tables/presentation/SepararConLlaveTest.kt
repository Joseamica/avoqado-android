package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_ACKED
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_REJECTED
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RendirseRapido
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.tables.data.AddItemsResponse
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.CuentaSeparada
import com.avoqado.pos.tables.data.DescuentoManualDeMesa
import com.avoqado.pos.tables.data.DesenlaceDelManual
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailsRequest
import com.avoqado.pos.tables.data.OrderDetailsResponse
import com.avoqado.pos.tables.data.Separada
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.data.SplitOrderData
import com.avoqado.pos.tables.data.SplitOrderRequest
import com.avoqado.pos.tables.data.SplitOrderResponse
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import io.mockk.coEvery
import io.mockk.coVerify
import java.net.SocketTimeoutException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * hz:14c40593:D4 · «Separar cuenta» nace con llave: la cuenta nueva se llama igual por HTTP y por la cola, y nada de una cuenta se adelanta a
 * su separación. Pantalla, repositorio y cola reales sobre la «Mesa 4» ([mesa4]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SepararConLlaveTest {
    private val tablet = TabletaDePrueba()
    @get:Rule val main = MainDispatcherRule(tablet.hilo)
    private val api = tablet.api
    private val espera = "Esta mesa tiene cambios sin sincronizar: espera a que se sincronicen."
    private val separacion = """{"orderId":"o1","itemRefs":[{"id":"i3"}],"newLocalOrderId":"k1"}"""
    private val deshacer = """{"orderId":"o1","sourceLocalOrderId":"k1","porCuenta":true,"deshacerSeparacion":true}"""

    @After fun apagar() = tablet.apagar()

    // MARK: - La mesa de cada prueba

    /** El plano guardado y «Mesa 4» abierta: lo que hay siempre que se puede separar. */
    private suspend fun abrirMesa4() {
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        tablet.abrirMesa4()
    }

    /** «Mesa 4» abierta SIN red, como `TablesViewModel.openTableOffline`: su fila y su tarjeta del plano, juntas. */
    private suspend fun abrirSinRed() {
        tablet.plano = planoConMesa4(*emptyArray())
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        tablet.conRed.value = false
        val abierta = TableSession.Active("m4", "4", "Salón", "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING, isProvisional = true, localOrderId = "local-1")
        tablet.repo.markTableOccupiedLocally("m4", 2, SUCURSAL, abierta) { tarjeta ->
            tablet.cola.enqueue(SUCURSAL, "OPEN_TABLE", json("""{"tableId":"m4","localOrderId":"local-1"}"""), tarjetaDelPlano = tarjeta)
        }
        tablet.abrir(abierta)
    }

    /** «Mesa 4» leída con red en la pantalla; con [sinRed], el internet se cae después. */
    private suspend fun TestScope.mesa4EnPantalla(sinRed: Boolean = true, cuenta: OrderDetail = mesa4()): TableOrderViewModel {
        tablet.cuentas["o1"] = cuenta
        abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("leer la cuenta") { pantalla.check.value != null && !pantalla.isLoadingCheck.value }
        tablet.conRed.value = !sinRed
        return pantalla
    }

    /** Toca «Separar» con [ids] elegidos y espera a que la hoja conteste: null = separada; si no, el motivo. */
    private fun TestScope.separar(pantalla: TableOrderViewModel, vararg ids: String): String? {
        val respuestas = mutableListOf<String?>()
        pantalla.splitItems(ids.toList()) { respuestas += it }
        esperarHasta("separar") { respuestas.isNotEmpty() && !pantalla.isLoadingCheck.value }
        return respuestas.single()
    }

    /** Manda una ronda con estos importes libres y devuelve su llave. */
    private fun TestScope.mandarRonda(pantalla: TableOrderViewModel, vararg productos: Pair<String, Int>): String {
        var listo = false
        productos.forEach { (nombre, cents) -> pantalla.addCustomAmount(nombre, cents) }
        pantalla.sendRound { _, _ -> listo = true }
        esperarHasta("mandar la ronda") { listo && !pantalla.isLoadingCheck.value }
        return tablet.disco.filas.last { it.type == "ADD_ITEMS" }.id
    }

    private fun TestScope.verLaNueva(pantalla: TableOrderViewModel): String {
        val nueva = cuentas().last()
        assertNotNull(pantalla.switchToCheck(nueva))
        esperarHasta("ver la cuenta nueva") { pantalla.check.value?.id == nueva.id }
        return nueva.id
    }

    private fun porSincronizar(llave: String) = OrderDetailItem(llave, null, "Café", 1, 35.0, 35.0)
    /** La llave de la última cuenta separada. */
    private fun nueva(): String = tablet.payload("SPLIT_ORDER").getValue("newLocalOrderId").jsonPrimitive.content
    private fun cuentas() = tablet.repo.tables.value.single { it.id == "m4" }.openOrders
    private fun totalesDelPlano() = cuentas().map { it.id to it.total }
    private fun TableOrderViewModel.renglones() = splittableItems.value.map { it.productName }

    /** El acuse de una separación: la cuenta creada, con su id del SERVIDOR. */
    private fun separacionSubida(payload: JsonObject) = SyncAck("", "ACKED", result = json(
        """{"orderId":"o1","sourceVersion":4,"createdOrderId":"o2","createdOrderNumber":"1002","createdVersion":1,"newLocalOrderId":${payload["newLocalOrderId"]}}"""))

    /** Con red, el SERVIDOR acepta todo lo que se le manda en directo. */
    private fun elServidorAceptaTodo() {
        coEvery { api.addOrderItems(SUCURSAL, any(), any()) } returns AddItemsResponse(data = UpdatedOrder("o1", 4))
        coEvery { api.applyOrderDiscount(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.applyManualOrderDiscount(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.compWholeOrder(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.applyServiceCharge(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.moveOrder(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.assignOrder(SUCURSAL, any(), any()) } returns SimpleSuccessResponse()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } returns OrderDetailsResponse()
        coEvery { api.splitOrderBySeat(SUCURSAL, any()) } returns SimpleSuccessResponse()
    }

    /** Ninguna de las acciones de arriba salió por HTTP. */
    private fun nadaSalioEnDirecto() {
        coVerify(exactly = 0) { api.addOrderItems(any(), any(), any()) }
        coVerify(exactly = 0) { api.applyOrderDiscount(any(), any(), any()) }
        coVerify(exactly = 0) { api.applyManualOrderDiscount(any(), any(), any()) }
        coVerify(exactly = 0) { api.compWholeOrder(any(), any(), any()) }
        coVerify(exactly = 0) { api.applyServiceCharge(any(), any(), any()) }
        coVerify(exactly = 0) { api.moveOrder(any(), any(), any()) }
        coVerify(exactly = 0) { api.assignOrder(any(), any(), any()) }
        coVerify(exactly = 0) { api.updateOrderDetails(any(), any(), any()) }
        coVerify(exactly = 0) { api.splitOrderBySeat(any(), any()) }
    }

    // MARK: - La llave

    @Test fun `con red la separación manda la llave de la cuenta nueva y devuelve la cuenta creada`() = runTest {
        val pedidos = mutableListOf<SplitOrderRequest>()
        coEvery { api.splitOrder(SUCURSAL, "o1", capture(pedidos)) } returns SplitOrderResponse(data = SplitOrderData(CuentaSeparada("o2", "1002", 128.7, 3)))
        val separada = tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO, POZOLE), "k1").getOrThrow()
        assertEquals(listOf(SplitOrderRequest(listOf("i2", "i3"), "k1")), pedidos)
        assertEquals(Separada(Aplicado.AHORA, CuentaSeparada("o2", "1002", 128.7, 3)), separada)
        // La cocina (#653): sigue anotado que la ORIGINAL se separó.
        assertEquals(listOf("SPLIT_ORDER ACKED"), tablet.enLaCola())
        assertEquals(json("""{"orderId":"o1"}"""), tablet.payload("SPLIT_ORDER"))
    }

    @Test fun `si se pierde la respuesta la cola reenvía la separación con la misma llave`() = runTest {
        abrirMesa4()
        coEvery { api.splitOrder(SUCURSAL, "o1", any()) } throws SocketTimeoutException()
        assertEquals(Separada(Aplicado.AL_SINCRONIZAR), tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO, POZOLE), "k1").getOrThrow())
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
        assertEquals(json("""{"orderId":"o1","itemRefs":[{"id":"i2"},{"id":"i3"}],"newLocalOrderId":"k1"}"""), tablet.payload("SPLIT_ORDER"))
    }

    @Test fun `con el SERVIDOR mudo separar se rinde rápido como abrir mesa`() {
        val m = ApiService::class.java.methods.first { it.name == "splitOrder" }
        val headers = m.getAnnotation(retrofit2.http.Headers::class.java)?.value.orEmpty().toList()
        assertTrue("$headers", headers.any { it.startsWith(RendirseRapido.HEADER) })
    }

    @Test fun `un rechazo del SERVIDOR al separar se dice y no se encola`() = runTest {
        coEvery { api.splitOrder(SUCURSAL, "o1", any()) } throws HttpException(Response.error<Any>(409, "{}".toResponseBody("application/json".toMediaType())))
        val fallo = tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO), "k1").exceptionOrNull()
        assertEquals(409, (fallo as? HttpException)?.code())
        assertEquals(emptyList<String>(), tablet.enLaCola())
    }

    // MARK: - Detrás de lo que ya está en la cola

    @Test fun `con una ronda de la cuenta en la cola la separación sale detrás de ella`() = runTest {
        abrirMesa4()
        coEvery { api.splitOrder(SUCURSAL, any(), any()) } returns SplitOrderResponse()
        tablet.encolar("ADD_ITEMS", """{"orderId":"o1","items":[]}""")
        assertEquals(Separada(Aplicado.AL_SINCRONIZAR), tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO), "k1").getOrThrow())
        assertEquals(listOf("ADD_ITEMS PENDING", "SPLIT_ORDER PENDING"), tablet.enLaCola())
        coVerify(exactly = 0) { api.splitOrder(any(), any(), any()) }
    }

    @Test fun `un producto por sincronizar viaja con su llave y no como id del SERVIDOR`() = runTest {
        abrirMesa4()
        coEvery { api.splitOrder(SUCURSAL, any(), any()) } returns SplitOrderResponse()
        tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO, porSincronizar("sync:r1:0")), "k1").getOrThrow()
        assertEquals(json("""{"orderId":"o1","itemRefs":[{"id":"i2"},{"externalId":"sync:r1:0"}],"newLocalOrderId":"k1"}"""), tablet.payload("SPLIT_ORDER"))
        coVerify(exactly = 0) { api.splitOrder(any(), any(), any()) } // por HTTP sólo caben ids del SERVIDOR
    }

    @Test fun `una mesa abierta sin internet se separa con su id local`() = runTest {
        abrirSinRed()
        tablet.encolar("ADD_ITEMS", """{"localOrderId":"local-1","items":[]}""", id = "r1")
        tablet.repo.splitOrder(SUCURSAL, "local-1", listOf(porSincronizar("sync:r1:1")), "k1").getOrThrow()
        assertEquals(json("""{"localOrderId":"local-1","itemRefs":[{"externalId":"sync:r1:1"}],"newLocalOrderId":"k1"}"""), tablet.payload("SPLIT_ORDER"))
    }

    // MARK: - Nada de una cuenta se adelanta a su separación

    private suspend fun todoEsperaDetras(): List<Any?> {
        elServidorAceptaTodo()
        val r = tablet.repo
        return listOf(
            r.addRound(SUCURSAL, "o1", emptyList(), 3).exceptionOrNull() is TableServiceRepository.PorLaCola,
            r.applyOrderDiscount(SUCURSAL, "o1", "d1").getOrNull(),
            r.applyManualOrderDiscount(SUCURSAL, "o1", DescuentoManualDeMesa("PERCENTAGE", 10.0, "", "llave-1"), null, encolarSinRed = true, provisional = false).getOrNull(),
            r.compWholeOrder(SUCURSAL, "o1", "Cumpleaños").getOrNull(),
            r.applyServiceCharge(SUCURSAL, "o1", "sc1").getOrNull(),
            r.moveOrder(SUCURSAL, "o1", "m5").getOrNull(),
            r.assignOrder(SUCURSAL, "o1", "mesero-2").getOrNull(),
            r.updateOrderDetails(SUCURSAL, "o1", OrderDetailsRequest(name = "Barra")).getOrNull()?.aplicado,
            r.splitOrderBySeat(SUCURSAL, "o1", listOf(1, 2)).isSuccess,
        )
    }
    private val todoQuedoEnLaCola = listOf(true, Aplicado.AL_SINCRONIZAR, DesenlaceDelManual.GUARDADO_SIN_RED, Aplicado.AL_SINCRONIZAR, Aplicado.AL_SINCRONIZAR,
        Aplicado.AL_SINCRONIZAR, Aplicado.AL_SINCRONIZAR, Aplicado.AL_SINCRONIZAR, true)
    private val susFilas = listOf("APPLY_DISCOUNT", "APPLY_DISCOUNT", "COMP_ORDER", "APPLY_SERVICE_CHARGE", "MOVE_ORDER", "ASSIGN_ORDER", "UPDATE_DETAILS",
        "SPLIT_BY_SEAT").map { "$it PENDING" }

    @Test fun `con la separación en la cola y con red lo demás de esa cuenta va detrás`() = runTest {
        tablet.encolar("SPLIT_ORDER", separacion)
        assertEquals(todoQuedoEnLaCola, todoEsperaDetras())
        assertEquals(listOf("SPLIT_ORDER PENDING") + susFilas, tablet.enLaCola())
        nadaSalioEnDirecto()
    }

    @Test fun `con un Deshacer en la cola también va detrás`() = runTest {
        tablet.encolar("MERGE_ORDERS", deshacer)
        assertEquals(todoQuedoEnLaCola, todoEsperaDetras())
        assertEquals(listOf("MERGE_ORDERS PENDING") + susFilas, tablet.enLaCola())
        nadaSalioEnDirecto()
    }

    @Test fun `sin poder leer la cola va detrás y nunca se da por limpia`() = runTest {
        elServidorAceptaTodo()
        tablet.disco.ilegible = true
        assertTrue(tablet.repo.addRound(SUCURSAL, "o1", emptyList(), 3).exceptionOrNull() is TableServiceRepository.PorLaCola)
        assertEquals(Aplicado.AL_SINCRONIZAR, tablet.repo.applyServiceCharge(SUCURSAL, "o1", "sc1").getOrNull())
        nadaSalioEnDirecto()
    }

    @Test fun `una separación de otra cuenta, una rechazada o una unión normal no detienen a nadie`() = runTest {
        elServidorAceptaTodo()
        tablet.encolar("SPLIT_ORDER", """{"orderId":"o9","itemRefs":[{"id":"x"}],"newLocalOrderId":"k9"}""")
        tablet.encolar("SPLIT_ORDER", separacion, id = "rechazada")
        tablet.disco.resolve("rechazada", STATUS_REJECTED, "BUSINESS_RULE", "No se pudo", null)
        tablet.encolar("MERGE_ORDERS", """{"orderId":"o1","sourceOrderId":"o7","porCuenta":true}""")
        assertEquals(4, tablet.repo.addRound(SUCURSAL, "o1", emptyList(), 3).getOrNull()?.version)
        assertEquals(Aplicado.AHORA, tablet.repo.applyOrderDiscount(SUCURSAL, "o1", "d1").getOrNull())
    }

    @Test fun `lo que sólo va en línea dice que espere y no llama`() = runTest {
        tablet.encolar("SPLIT_ORDER", separacion)
        val r = tablet.repo
        val respuestas = listOf(
            r.removeServiceCharge(SUCURSAL, "o1", "osc1"),
            r.removeOrderDiscount(SUCURSAL, "o1", "od1"),
            r.compItem(SUCURSAL, "o1", "i1", "Cumpleaños"),
            r.voidItem(SUCURSAL, "o1", "i1", "Error"),
            r.redeemLoyaltyPoints(SUCURSAL, "o1", "c1", 100, 10.0),
            r.applyOrderCoupon(SUCURSAL, "o1", "HOLA"),
            // Los que piden el PIN del gerente nunca van a la cola: tampoco se adelantan.
            r.applyOrderDiscount(SUCURSAL, "o1", "d1", pideAprobacion = true),
            r.applyManualOrderDiscount(SUCURSAL, "o1", DescuentoManualDeMesa("PERCENTAGE", 10.0, "", "llave-1"), null, encolarSinRed = false, provisional = false),
        )
        assertEquals(List(8) { espera }, respuestas.map { it.exceptionOrNull()?.message })
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
    }

    // MARK: - Lo que lee el MESERO

    @Test fun `la ronda que espera a la separación lo dice y no culpa al internet`() = runTest {
        elServidorAceptaTodo()
        tablet.cuentas["o1"] = mesa4()
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        try {
            pantalla.loadCheck()
            esperarHasta("leer la cuenta") { pantalla.check.value?.items?.size == 3 }
            tablet.encolar("SPLIT_ORDER", separacion)
            var texto: String? = null
            pantalla.addCustomAmount("Café", 3500)
            pantalla.sendRound { _, t -> texto = t }
            esperarHasta("mandar la ronda") { texto != null }
            assertEquals("Ronda guardada: sale en cuanto suba la separación.", texto)
            assertEquals(listOf("SPLIT_ORDER PENDING", "ADD_ITEMS PENDING"), tablet.enLaCola())
            assertEquals(1, pantalla.queued.value.size)
            nadaSalioEnDirecto()
        } finally { pantalla.viewModelScope.cancel() }
    }

    @Test fun `ese aviso no detiene a la pistola de códigos`() {
        assertTrue(TableOrderViewModel.dejaSeguirLaPistola("Ronda guardada: sale en cuanto suba la separación."))
        assertFalse(TableOrderViewModel.dejaSeguirLaPistola("No se pudo enviar la ronda"))
    }

    @Test fun `el aviso de separar sale de lo que pasó y no de la conexión de antes del toque`() = runTest {
        tablet.cuentas["o1"] = mesa4()
        abrirMesa4()
        val pantalla = tablet.pantalla()
        try {
            pantalla.loadCheck()
            esperarHasta("leer la cuenta") { pantalla.check.value?.items?.size == 3 }
            // Con WiFi, pero el SERVIDOR no contesta: quedó en la cola.
            coEvery { api.splitOrder(SUCURSAL, "o1", any()) } throws SocketTimeoutException()
            pantalla.splitItems(listOf("i2", "i3")) {}
            esperarHasta("separar") { pantalla.actionMessage.value != null }
            assertEquals("Cuenta separada — 2 productos; se sincroniza al volver la señal", pantalla.actionMessage.value)
            assertNull(tablet.payload("SPLIT_ORDER")["localOrderId"])
        } finally { pantalla.viewModelScope.cancel() }
    }

    // MARK: - La cuenta nueva existe en el aparato hasta que sube

    @Test fun `la cuenta nueva y su separación se guardan juntas o no queda ninguna`() = runTest {
        val pantalla = mesa4EnPantalla()
        tablet.disco.muereAlGuardarLaTarjeta = true
        assertNotNull(separar(pantalla, "i2", "i3"))
        assertEquals(emptyList<String>(), tablet.enLaCola())
        assertEquals(listOf("o1" to 247.5), totalesDelPlano())
        assertEquals(listOf("Tacos", "Refresco", "Pozole"), pantalla.renglones())

        tablet.disco.muereAlGuardarLaTarjeta = false
        assertNull(separar(pantalla, "i2", "i3"))
        assertEquals(listOf("SPLIT_ORDER PENDING"), tablet.enLaCola())
        assertEquals(listOf("o1" to 118.8, nueva() to 128.7), totalesDelPlano()) // si la original no bajara, la mesa sumaría $376.20
        assertEquals(listOf(1, 2), cuentas().map { it.itemCount })
        assertEquals(listOf(false, true), cuentas().map { it.isProvisional })
    }

    @Test fun `al cerrar y volver a abrir la app las dos cuentas siguen con lo suyo`() = runTest {
        separar(mesa4EnPantalla(cuenta = mesa4().copy(customerId = "c1", customerName = "Clienta")), "i2", "i3")
        val k = nueva()
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        assertEquals(listOf("o1" to 118.8, k to 128.7), totalesDelPlano())
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("abrir la original") { pantalla.check.value?.id == "o1" && !pantalla.isLoadingCheck.value }
        assertEquals(listOf("Tacos"), pantalla.renglones())
        assertEquals(k, verLaNueva(pantalla))
        assertEquals(listOf("Refresco", "Pozole"), pantalla.renglones())
        // Hereda mesero y comensales; el cliente no, igual que en el SERVIDOR.
        val nueva = pantalla.check.value!!
        assertEquals(listOf("mesero-1", 3, null, null), listOf(nueva.waiter?.id, nueva.covers, nueva.customerId, nueva.customerName))
        assertEquals("o1", tablet.borradores.load(SUCURSAL, k).separadaDe)
    }

    @Test fun `la cuenta que separó otro aparato también dice de cuál salió, sin pisar lo que ya sabe éste`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(separadaDe = Json.decodeFromString("""{"orderId":"o9","orderNumber":"1000"}""")))
        assertEquals("o9", pantalla.separadaDe)
        separar(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        assertEquals("o1", pantalla.separadaDe)
    }

    @Test fun `al subir, la cuenta nueva toma su id del SERVIDOR y su efectivo sigue siendo suyo`() = runTest {
        separar(mesa4EnPantalla(), "i2", "i3")
        val k = nueva()
        tablet.encolar("PAY_CASH", """{"localOrderId":"$k","amountCents":12870,"tipCents":0,"method":"CASH"}""")
        tablet.sincronizar { tipo, payload -> if (tipo == "SPLIT_ORDER") separacionSubida(payload) else null }
        esperarHasta("subir la separación") { tablet.enLaCola().first() == "SPLIT_ORDER ACKED" }
        assertEquals("o2", tablet.borradores.loadResolved(SUCURSAL, k).first)
        assertEquals(12870, tablet.cola.trabajoSinResolverDeLaOrden(SUCURSAL, setOf("o2")).cobradoEnColaCents)
    }

    @Test fun `un descuento en la cuenta nueva sale detrás de su separación y no le pregunta al SERVIDOR`() = runTest {
        separar(mesa4EnPantalla(), "i2", "i3")
        val k = nueva()
        tablet.conRed.value = true // volvió el internet y la separación todavía no sube
        elServidorAceptaTodo()
        assertEquals(Aplicado.AL_SINCRONIZAR, tablet.repo.applyOrderDiscount(SUCURSAL, k, "d1").getOrNull())
        assertEquals(listOf("SPLIT_ORDER PENDING", "APPLY_DISCOUNT PENDING"), tablet.enLaCola())
        assertEquals(k, tablet.payload("APPLY_DISCOUNT")["localOrderId"]?.jsonPrimitive?.content)
        nadaSalioEnDirecto()
    }

    @Test fun `con la cuenta nueva en pantalla, al subir se vuelve a leer sola`() = runTest {
        val pantalla = mesa4EnPantalla()
        separar(pantalla, "i2", "i3")
        verLaNueva(pantalla)
        tablet.cuentas["o1"] = mesa4(TACOS, total = 118.8, version = 4)
        tablet.cuentas["o2"] = OrderDetail("o2", orderNumber = "1002", status = "CONFIRMED", total = 128.7, version = 1, items = listOf(REFRESCO, POZOLE))
        tablet.sincronizar { _, payload -> separacionSubida(payload) }
        esperarHasta("leer la cuenta nueva del SERVIDOR") { pantalla.check.value?.orderNumber == "1002" }
        assertEquals("o2", pantalla.check.value?.id)
        assertEquals("o2" to false, tablet.sesion.current()?.let { it.orderId to it.isProvisional })
    }

    // MARK: - Lo que se fue ya no está en la original

    @Test fun `con la separación ya hecha y la cuenta sin volver a leer, la original sólo enseña lo que se quedó`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        coEvery { api.splitOrder(SUCURSAL, "o1", any()) } answers {
            tablet.conRed.value = false // se fue el internet justo después
            SplitOrderResponse(data = SplitOrderData(CuentaSeparada("o2", "1002", 128.7, 1)))
        }
        assertNull(separar(pantalla, "i2", "i3"))
        assertEquals(listOf("SPLIT_ORDER ACKED"), tablet.enLaCola())
        assertEquals(listOf("Tacos"), pantalla.renglones())
        // También al cerrar y volver a abrir la app.
        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        tablet.abrirMesa4()
        val otra = tablet.pantalla()
        otra.loadCheck()
        esperarHasta("abrir la guardada") { otra.check.value != null && !otra.isLoadingCheck.value }
        assertEquals(listOf("Tacos"), otra.renglones())
    }

    @Test fun `cada cuenta enseña e imprime sólo su importe, sin repetir el descuento ni el servicio`() = runTest {
        val pantalla = mesa4EnPantalla()
        separar(pantalla, "i2", "i3")
        fun importes(cuenta: OrderDetail) = listOf(cuenta.total, cuenta.discountAmount, cuenta.serviceChargeAmount)
        val original = pantalla.check.value!!
        assertEquals("$118.80", textoSubtotalDeMesa(original))
        assertEquals(listOf(118.8, 0.0, 0.0), importes(original))
        assertEquals(listOf(11880), renglonesDelPapel(original).map { it.totalPrice })
        assertEquals(listOf("od1"), original.discounts.map { it.id }) // sigue como aplicado: no se ofrece otra vez
        verLaNueva(pantalla)
        val nueva = pantalla.check.value!!
        assertEquals("$128.70", textoSubtotalDeMesa(nueva))
        assertEquals(listOf(128.7, 0.0, 0.0), importes(nueva))
        assertEquals(listOf(3960, 8910), renglonesDelPapel(nueva).map { it.totalPrice })
    }

    @Test fun `sin el importe del SERVIDOR las dos cuentas dicen Por confirmar y el plano no cambia el total`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4(TACOS.copy(parteCents = null), REFRESCO.copy(parteCents = null), POZOLE.copy(parteCents = null)))
        separar(pantalla, "i2", "i3")
        assertEquals("Por confirmar", textoSubtotalDeMesa(pantalla.check.value))
        assertEquals(247.5, cuentas().first().total, 0.0)
        verLaNueva(pantalla)
        assertEquals("Por confirmar", textoSubtotalDeMesa(pantalla.check.value))
    }

    @Test fun `un producto por sincronizar que se fue no reaparece cuando la cuenta lo trae con su id del SERVIDOR`() = runTest {
        val pantalla = mesa4EnPantalla()
        val ronda = mandarRonda(pantalla, "Café" to 3500)
        separar(pantalla, "sync:$ronda:0")
        assertEquals(listOf("Tacos", "Refresco", "Pozole"), pantalla.renglones())
        // La ronda ya subió; la separación todavía no.
        tablet.disco.resolve(ronda, STATUS_ACKED, null, null, null)
        tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, POZOLE, OrderDetailItem("i9", null, "Café", 1, 35.0, 35.0, externalId = "sync:$ronda:0"), version = 4)
        tablet.conRed.value = true
        pantalla.loadCheck()
        esperarHasta("leer la cuenta con el café") { pantalla.check.value?.version == 4 }
        assertEquals(listOf("Tacos", "Refresco", "Pozole"), pantalla.renglones())
    }

    @Test fun `una ronda que se fue entera no dice que otra caja la movió`() = runTest {
        val pantalla = mesa4EnPantalla()
        separar(pantalla, "sync:${mandarRonda(pantalla, "Café" to 3500)}:0")
        val avisos = mutableListOf<String?>()
        backgroundScope.launch { pantalla.actionMessage.collect { avisos += it } }
        tablet.cuentas["o1"] = mesa4(version = 5)
        tablet.sincronizar { tipo, payload -> if (tipo == "SPLIT_ORDER") separacionSubida(payload) else SyncAck("", "ACKED", result = json("""{"orderId":"o1","version":4}""")) }
        esperarHasta("leer la cuenta y soltar la ronda") { pantalla.check.value?.version == 5 && tablet.borradores.load(SUCURSAL, "o1").rounds.isEmpty() }
        assertFalse("$avisos", TableOrderViewModel.RONDA_EN_OTRA_CUENTA in avisos)
        assertEquals(listOf("Tacos", "Refresco", "Pozole"), pantalla.renglones())
    }

    @Test fun `separar otra vez desde la cuenta nueva manda cada producto por su llave`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        val ronda = mandarRonda(pantalla, "Café" to 3500, "Pan" to 2000, "Jugo" to 4000)
        separar(pantalla, "sync:$ronda:1", "sync:$ronda:2")
        assertEquals(listOf("Café"), pantalla.renglones())
        val k = verLaNueva(pantalla)
        assertEquals(listOf("Pan", "Jugo"), pantalla.renglones())
        separar(pantalla, "sync:$ronda:2")
        assertEquals(json("""{"localOrderId":"$k","itemRefs":[{"externalId":"sync:$ronda:2"}],"newLocalOrderId":"${nueva()}"}"""), tablet.payload("SPLIT_ORDER"))
        assertEquals(listOf("Pan"), pantalla.renglones())
        assertEquals(listOf("local-1" to 0.0, k to 20.0, nueva() to 40.0), totalesDelPlano())
    }

    // MARK: - La separación que el SERVIDOR rechaza

    @Test fun `con la original en pantalla, un rechazo la vuelve a leer sola y regresa lo que se había ido`() = runTest {
        val pantalla = mesa4EnPantalla()
        separar(pantalla, "i2", "i3")
        assertEquals(listOf("Tacos"), pantalla.renglones())
        tablet.sincronizar { _, _ -> SyncAck("", "REJECTED", errorCode = "ITEMS_NOT_RESOLVED", message = "No se pudo separar") }
        esperarHasta("volver a leer la original") { pantalla.renglones().size == 3 }
        assertEquals(listOf("SPLIT_ORDER REJECTED"), tablet.enLaCola())
        assertEquals("$250.00", textoSubtotalDeMesa(pantalla.check.value))
    }

    @Test fun `rechazada con la mesa cerrada, la siguiente lectura buena regresa los productos`() = runTest {
        separar(mesa4EnPantalla(), "i2", "i3")
        tablet.disco.resolve(tablet.disco.filas.single().id, STATUS_REJECTED, "ITEMS_NOT_RESOLVED", "No se pudo separar", null)
        tablet.encender()
        tablet.conRed.value = true
        abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("leer la cuenta") { pantalla.check.value != null && !pantalla.isLoadingCheck.value }
        assertEquals(listOf("Tacos", "Refresco", "Pozole"), pantalla.renglones())
    }
}
