package com.avoqado.pos.tables

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_PENDING
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_REJECTED
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.di.NetworkModule
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.PIN_SIN_RED
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.pos.data.CUPON_SIN_RED_AL_VALIDAR
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.ApplyServiceChargeRequest
import com.avoqado.pos.tables.data.CompItemRequest
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.ServiceChargeOption
import com.avoqado.pos.tables.data.ServiceChargesResponse
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.VoidItemRequest
import com.avoqado.pos.tables.data.VoidItemResponse
import com.avoqado.pos.tables.data.coloresDeMesaEnMemoria
import com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import com.avoqado.pos.tables.domain.TextosDeMesaConPin.CAMBIOS_SIN_SUBIR
import com.avoqado.pos.tables.domain.TextosDeMesaConPin.CUENTA_CAMBIO
import com.avoqado.pos.tables.domain.TextosDeMesaConPin.EFECTIVO_POR_REVISAR
import com.avoqado.pos.tables.presentation.CUENTA_SE_ACTUALIZA
import com.avoqado.pos.tables.presentation.CUPON_CON_CAMBIOS_POR_SUBIR
import com.avoqado.pos.tables.presentation.CUPON_CON_COBRO_ABIERTO
import com.avoqado.pos.tables.presentation.CUPON_CON_EFECTIVO_POR_REVISAR
import com.avoqado.pos.tables.presentation.MESA_COBROS_SIN_LEER
import com.avoqado.pos.tables.presentation.MESA_COBRO_POR_REVISAR
import com.avoqado.pos.tables.presentation.MESA_COBRO_SIN_SINCRONIZAR
import com.avoqado.pos.tables.presentation.TableOrderViewModel
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

private const val VENUE = "test-cortesia-y-cargo"
private const val CUENTA = "cuenta-del-servidor"
private val MESA_5 = TableSession.Active(tableId = "mesa", tableNumber = "5", areaName = null, orderId = CUENTA, orderNumber = "1",
    version = 3, totalCents = 0, mode = TableSession.Mode.ORDERING, localOrderId = "cuenta-local")
private val PLATILLO = OrderDetailItem(id = "r1", productName = "Arrachera", quantity = 2, unitPrice = 225.0, total = 450.0)
private val LEIDA = OrderDetail(id = CUENTA, subtotal = 450.0, total = 450.0, version = 3, items = listOf(PLATILLO))
private val REGALADA = LEIDA.copy(subtotal = 0.0, total = 0.0, version = 4, items = listOf(PLATILLO.copy(isCortesia = true, total = 0.0)))
private val SERVICIO = ServiceChargeOption("servicio", "Servicio", "PERCENTAGE", 12.5)
private val DESCORCHE = ServiceChargeOption("descorche", "Descorche", "FIXED_AMOUNT", 150.0)

/** Los dos botones de la cuenta que piden un gerente, con lo que él lee y lo que sale, sobre [LEIDA]. */
private enum class Boton(val tocar: TableOrderViewModel.() -> Unit, val permiso: String, val llave: String, val contexto: String,
    val conPin: String, val sinPin: String, val hecho: String, val siNo: String, val enCola: String) {
    CORTESIA({ compWholeCheck("Queja") }, "orders:comp", "cuenta:cortesia:$CUENTA:3:45000", "Dar de cortesía la cuenta: $450.00",
        "cortesía «Queja» v3 45000", "cortesía «Queja»", "Cuenta de cortesía — Queja",
        "No se pudo dar la cortesía", "COMP_ORDER"),
    COBRO({ applyServiceCharge("servicio") }, "orders:update", "cuenta:cargo:$CUENTA:servicio:5625",
        "Poner «Servicio» de 12.5 % a la cuenta: $56.25", "cobro servicio 5625", "cobro servicio", "Cobro por servicio aplicado",
        "No se pudo aplicar el cobro", "APPLY_SERVICE_CHARGE"),
}

/** Los dos de UN producto ya enviado: sólo en línea, y su PIN lo pide el SERVIDOR. */
private enum class BotonDeProducto(val tocar: TableOrderViewModel.() -> Unit, val sale: String, val hecho: String, val siNo: String) {
    CORTESIA({ compSentItem("r1", "Queja") }, "cortesía de r1 «Queja»", "Producto de cortesía — Queja", "No se pudo dar de cortesía"),
    CANCELAR({ voidSentItem("r1", "Queja") }, "cancelar r1 «Queja»", "Producto cancelado — Queja", "No se pudo cancelar el producto"),
}

private data class Teclado(val permiso: String, val llave: String?, val contexto: String?)

private fun rechazo(codigo: Int, cuerpo: String, tipo: String = "application/json") =
    HttpException(Response.error<Any>(codigo, cuerpo.toResponseBody(tipo.toMediaType())))

/**
 * La cuenta de la Mesa 5 abierta por un mesero sin permiso de regalar ni de cambiarla, en un negocio con «PIN de gerente» prendido. El
 * repositorio es el de verdad: se ve lo que llega al SERVIDOR y lo que entra a la cola.
 */
private class CuentaDelMesero {
    /** La cuenta y el catálogo como los tiene el SERVIDOR. */
    var cuenta = LEIDA
    var catalogo = listOf(SERVICIO, DESCORCHE)
    /** Lo que contesta al regalar o cobrar. */
    var contesta: suspend () -> SimpleSuccessResponse = { SimpleSuccessResponse() }
    var permisos = listOf("orders:read")
    val pinDeGerente = MutableStateFlow(true)
    val conRed = MutableStateFlow(true)
    val contestaElPing = MutableStateFlow(true)
    var sello = 7L
    /** Lo que esta tablet tiene por subir de la cuenta, en sus dos colas. `null` = no se pudo leer. */
    var filas: List<FilaDeLaOrden>? = emptyList()
    var efectivo: EfectivoDelPedido? = EfectivoDelPedido.NINGUNO
    /** La llave con que esta tablet guardó las dos cosas: sólo aparecen si se pregunta por ella. */
    var guardadoCon = CUENTA

    val teclados = mutableListOf<Teclado>()
    var gerente: suspend () -> Boolean = { true }
    val conPin = mutableListOf<String>()
    val sinPin = mutableListOf<String>()
    val enCola = mutableListOf<String>()
    val cupones = mutableListOf<String>()
    /** Qué cuentas se leyeron y cuántas veces se pidió el plano. */
    val lecturas = mutableListOf<String>()
    /** Lo que tarda, o lo que falla, leer una cuenta. */
    var alLeer: suspend () -> Unit = {}
    var planos = 0
    val sesion = TableSession()

    private val api = mockk<ApiService>(relaxed = true) {
        coEvery { getOrderDetail(VENUE, any()) } coAnswers {
            lecturas += secondArg<String>()
            alLeer()
            OrderDetailResponse(order = if (secondArg<String>() == CUENTA) cuenta else OrderDetail(id = secondArg(), total = 80.0, version = 1))
        }
        coEvery { getServiceCharges(VENUE) } answers { ServiceChargesResponse(data = catalogo) }
        // El plano no es de esta prueba. Se queda esperando: con cualquier respuesta, o con su copia en disco ilegible ([disco]), el repositorio
        // sigue en un hilo de fondo, que volvía con la prueba ya terminada y tumbaba a la que siguiera.
        coEvery { getTables(any()) } coAnswers { planos++; awaitCancellation() }
        coEvery { compWholeOrder(VENUE, any(), any()) } coAnswers { sinPin += "cortesía «${thirdArg<CompItemRequest>().reason}»${en(secondArg())}"; contesta() }
        coEvery { compWholeOrderEsperando(VENUE, any(), any(), any()) } coAnswers {
            val c = thirdArg<CompItemRequest>()
            conPin += "cortesía «${c.reason}» v${c.version} ${c.hastaCentavos} ${c.autorizacion}${en(secondArg())}"
            contesta()
        }
        coEvery { applyServiceCharge(VENUE, any(), any(), any(), any()) } coAnswers {
            val c = thirdArg<ApplyServiceChargeRequest>()
            if (c.autorizacion == null) sinPin += "cobro ${c.serviceChargeId}${en(secondArg())}"
            else conPin += "cobro ${c.serviceChargeId} ${c.hastaCentavos} ${c.autorizacion}${en(secondArg())}"
            contesta()
        }
        coEvery { compOrderItem(VENUE, CUENTA, any(), any()) } coAnswers { sinPin += "cortesía de ${thirdArg<String>()} «${arg<CompItemRequest>(3).reason}»"; contesta() }
        coEvery { voidOrderItem(VENUE, CUENTA, any(), any()) } coAnswers {
            sinPin += "cancelar ${thirdArg<String>()} «${arg<VoidItemRequest>(3).reason}»"; contesta(); VoidItemResponse()
        }
        coEvery { applyOrderCoupon(VENUE, CUENTA, any()) } coAnswers { cupones += "cupón"; SimpleSuccessResponse() }
    }
    private fun en(cuenta: String) = if (cuenta == CUENTA) "" else " en $cuenta"
    private val disco = mockk<CachedPayloadDao>(relaxed = true).also { coEvery { it.get(any()) } returns null }
    private val cola = mockk<SyncOutbox>(relaxed = true) {
        every { acks } returns MutableSharedFlow()
        every { pendingCount } returns MutableStateFlow(0)
        coEvery { trabajoSinResolverDeLaOrden(any(), any()) } answers {
            val suyas = de(secondArg())
            TrabajoSinResolver(suyas.size, suyas.count { it.estado == STATUS_REJECTED }, suyas.map { it.tipo }.toSet(), 0)
        }
        coEvery { filasSinResolverDeLaOrden(any(), any()) } answers { de(secondArg()) }
        coEvery { enqueue(any(), any(), any(), any()) } answers { enCola += secondArg<String>(); "intent" }
    }
    private fun de(ids: Set<String>) = (filas ?: throw IOException("no se pudo leer la cola")).takeIf { guardadoCon in ids }.orEmpty()
    private val cobros = mockk<CashPaymentRepository> {
        coEvery { efectivoDelPedido(any()) } answers {
            val suyo = efectivo ?: throw IOException("no se pudo leer la cola")
            if (firstArg<String>() == guardadoCon) suyo else EfectivoDelPedido.NINGUNO
        }
        coEvery { cobrosDelPedido(any(), any()) } returns emptyList()
    }
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns VENUE
        every { userId } returns "mesero"
        every { userRole } returns "WAITER"
        every { venuePermissions } answers { permisos }
        every { generacion } answers { sello }
    }
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns conRed
        every { isServerReachable } returns contestaElPing
        every { sinRespuesta } returns MutableStateFlow(false)
    }
    private val ajustes = mockk<TpvSettingsRepository> { every { managerPinOverrideEnabled } returns pinDeGerente }
    private val coordinador = mockk<ManagerOverrideCoordinator> {
        coEvery { preauthorize(any(), any(), any()) } coAnswers { teclados += Teclado(firstArg(), secondArg(), thirdArg()); gerente() }
        every { tomarPreautorizado(any(), any()) } answers { "token-${teclados.size}" }
    }

    fun viewModel(mesa: TableSession.Active): TableOrderViewModel {
        sesion.start(mesa, VENUE)
        return TableOrderViewModel(
            repository = TableServiceRepository(api, PayloadCache(disco), cola, sesion, mockk(relaxed = true), mockk(relaxed = true), coloresDeMesaEnMemoria()),
            tableSession = sesion,
            printConfigRepository = mockk<PrintConfigRepository>(relaxed = true) { every { getCurrentConfig() } returns PrintConfig() },
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true), secureStorage = almacen, syncOutbox = cola,
            productsRepository = mockk(relaxed = true), connectivityMonitor = red, timeEntryRepository = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true), comandasPendientesStore = mockk(relaxed = true),
            efectivoEnColaDeCobros = cobros, ajustes = ajustes, coordinador = coordinador,
        ).also { it.loadCheck(); it.loadServiceCharges() }
    }
}

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): «Cortesía en la cuenta» y un cobro por servicio con el PIN de un gerente. Cada PIN sirve para ESA cuenta,
 * ESA acción y hasta ESE importe, y con él la petición va sólo en línea. Con el permiso, o con «PIN de gerente» apagado, todo sigue igual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CortesiaYCargoConPinTest {
    @get:Rule val main = MainDispatcherRule()

    private lateinit var m: CuentaDelMesero
    private lateinit var vm: TableOrderViewModel

    private fun conLaCuenta(mesa: TableSession.Active = MESA_5, antes: CuentaDelMesero.() -> Unit = {}, prueba: suspend TestScope.() -> Unit) = runTest {
        m = CuentaDelMesero().apply(antes)
        vm = m.viewModel(mesa)
        advanceUntilIdle()
        try { prueba() } finally { vm.viewModelScope.cancel() }
    }

    /** La misma prueba con cada botón, en una cuenta recién abierta. */
    private fun conLosDos(antes: CuentaDelMesero.() -> Unit = {}, prueba: suspend TestScope.(Boton) -> Unit) {
        for (boton in Boton.entries) conLaCuenta(antes = antes) { prueba(boton) }
    }

    private fun TestScope.toca(boton: Boton) { boton.tocar(vm); advanceUntilIdle() }

    /** Un aviso gris: esperar la red o no saber no es una falla. */
    private fun avisoGris(cual: String, texto: String) {
        assertEquals(cual, texto, vm.mensajeSinRed.value)
        assertEquals(cual, texto, vm.actionMessage.value)
    }

    private fun sinAvisos(cual: String) {
        assertNull(cual, vm.actionMessage.value)
        assertNull(cual, vm.mensajeSinRed.value)
        assertNull(cual, vm.blockedNotice.value)
    }

    // MARK: - Lo de siempre

    private fun comoEnDevelop(antes: CuentaDelMesero.() -> Unit) = conLosDos(antes) { boton ->
        toca(boton)
        assertEquals(listOf(boton.sinPin), m.sinPin)
        assertEquals(boton.hecho, vm.actionMessage.value)
        assertFalse(vm.actionIsError.value)
        // Sin internet, a la cola.
        m.conRed.value = false
        m.contesta = { throw IOException("sin red") }
        toca(boton)
        assertEquals(listOf(boton.enCola), m.enCola)
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, vm.actionMessage.value)
        assertEquals("$boton: 0 teclados y nada con PIN", emptyList<Any>(), m.teclados + m.conPin)
    }

    @Test fun `con permiso - 0 teclados y la petición de develop, con su cola`() = comoEnDevelop { permisos = listOf("orders:comp", "orders:update") }

    @Test fun `PIN apagado - lo de hoy`() = comoEnDevelop { pinDeGerente.value = false }

    // MARK: - Lo que ve el gerente y lo que sale

    /** Los $120 que todavía no se envían se ven en la pantalla, pero no van en lo que autoriza el gerente: se cobran cuando se envíen. */
    @Test fun `cortesía sin permiso - pide «Dar de cortesía la cuenta» con su total y manda 45000 y la versión leída`() = conLaCuenta {
        vm.addCustomAmount("Sin mandar", 12_000)
        toca(Boton.CORTESIA)
        assertEquals(listOf(Teclado("orders:comp", "cuenta:cortesia:$CUENTA:3:45000", "Dar de cortesía la cuenta: $450.00")), m.teclados)
        assertEquals(listOf("cortesía «Queja» v3 45000 token-1"), m.conPin)
        assertEquals("Cuenta de cortesía — Queja", vm.actionMessage.value)
        assertFalse(vm.actionIsError.value)
    }

    @Test fun `cargo sin permiso - pide «Poner «Servicio» de 12_5 por ciento a la cuenta» y manda 5625, y uno fijo dice sólo su importe`() = conLaCuenta {
        vm.addCustomAmount("Sin mandar", 12_000)
        toca(Boton.COBRO)
        assertEquals("Cobro por servicio aplicado", vm.actionMessage.value)
        vm.applyServiceCharge("descorche")
        advanceUntilIdle()
        assertEquals(listOf(
            Teclado("orders:update", "cuenta:cargo:$CUENTA:servicio:5625", "Poner «Servicio» de 12.5 % a la cuenta: $56.25"),
            Teclado("orders:update", "cuenta:cargo:$CUENTA:descorche:15000", "Poner «Descorche» a la cuenta: $150.00"),
        ), m.teclados)
        assertEquals(listOf("cobro servicio 5625 token-1", "cobro descorche 15000 token-2"), m.conPin)
    }

    @Test fun `cancela - no sale nada y puede volver a intentar`() = conLosDos { boton ->
        m.gerente = { false }
        toca(boton)
        sinAvisos("$boton")
        m.gerente = { true }
        toca(boton)
        assertEquals(listOf("${boton.conPin} token-2"), m.conPin)
    }

    @Test fun `sin red, o con el SERVIDOR sin contestar - lo dice en gris, 0 teclados`() {
        for (sinRed in listOf<CuentaDelMesero.() -> Unit>({ conRed.value = false }, { contestaElPing.value = false })) conLosDos { boton ->
            m.sinRed()
            toca(boton)
            avisoGris("$boton", PIN_SIN_RED)
            assertEquals(emptyList<Any>(), m.teclados + m.conPin + m.sinPin + m.enCola)
        }
    }

    @Test fun `doble toque - un teclado y una petición`() = conLosDos { boton ->
        val gerente = CompletableDeferred<Boolean>()
        val respuesta = CompletableDeferred<SimpleSuccessResponse>()
        m.gerente = { gerente.await() }
        m.contesta = { respuesta.await() }
        repeat(2) { toca(boton) }
        gerente.complete(true)
        advanceUntilIdle()
        toca(boton) // con la petición en camino
        respuesta.complete(SimpleSuccessResponse())
        advanceUntilIdle()
        assertEquals(listOf(Teclado(boton.permiso, boton.llave, boton.contexto)), m.teclados)
        assertEquals(listOf("${boton.conPin} token-1"), m.conPin)
        assertNull("$boton: el segundo toque no dice nada", vm.blockedNotice.value)
        assertNull("$boton: el botón queda libre", vm.botonEnCurso.value)
    }

    /** El motivo ya elegido no se pierde callado porque otro botón siga en camino. */
    @Test fun `con otro cambio de la cuenta en camino, la cortesía dice que espere`() = conLaCuenta(antes = { permisos = listOf("orders:update") }) {
        val respuesta = CompletableDeferred<SimpleSuccessResponse>()
        m.contesta = { respuesta.await() }
        toca(Boton.COBRO)
        toca(Boton.CORTESIA)
        assertEquals(CUENTA_SE_ACTUALIZA, vm.blockedNotice.value)
        assertEquals(emptyList<Any>(), m.teclados + m.conPin)
        respuesta.complete(SimpleSuccessResponse())
    }

    /** El SERVIDOR ya contestó la primera; la mesa tiene otra cuenta y el gerente la toca antes de que la pantalla termine de leer. */
    @Test fun `el mismo botón en OTRA cuenta mientras la primera se relee - dice que espere, y al terminar de leer sale`() =
        conLosDos(antes = { permisos = listOf("orders:comp", "orders:update") }) { boton ->
            val lectura = CompletableDeferred<Unit>()
            m.alLeer = { lectura.await() }
            toca(boton)
            assertNotNull(vm.switchToCheck(deJuan))
            advanceUntilIdle()
            toca(boton)
            assertEquals("$boton: nunca callada", CUENTA_SE_ACTUALIZA, vm.blockedNotice.value)
            assertEquals("$boton", listOf(boton.sinPin), m.sinPin)
            lectura.complete(Unit)
            advanceUntilIdle()
            toca(boton)
            assertEquals("$boton", listOf(boton.sinPin, "${boton.sinPin} en ${deJuan.id}"), m.sinPin)
            assertEquals("$boton", boton.hecho, vm.actionMessage.value)
        }

    // MARK: - Sin una respuesta del SERVIDOR

    /** La repetida: el SERVIDOR reconoce que ese PIN ya se gastó y contesta 200 con 0 productos. Para la persona, la cortesía sí se dio. */
    private val repetida = NetworkModule.provideJson().decodeFromString(SimpleSuccessResponse.serializer(),
        """{"success":true,"data":{"itemsComped":0,"compedAmount":0,"reason":"Queja","total":0}}""")

    @Test fun `respuesta perdida - aviso gris, y el segundo toque manda el MISMO token sin teclado`() = conLosDos { boton ->
        m.contesta = { throw IOException("se cayó el WiFi") }
        toca(boton)
        avisoGris("$boton", NO_SE_PUDO_CONFIRMAR)
        m.contesta = { repetida }
        toca(boton)
        assertEquals(List(2) { "${boton.conPin} token-1" }, m.conPin)
        assertEquals(1, m.teclados.size)
        assertEquals(boton.hecho, vm.actionMessage.value)
        assertFalse(vm.actionIsError.value)
        toca(boton)
        assertEquals("$boton: ya contestó, otro toque es otra autorización", 2, m.teclados.size)
    }

    @Test fun `con la respuesta perdida, si le dan el permiso repite con el mismo PIN`() = conLosDos { boton ->
        m.contesta = { throw IOException("se cayó el WiFi") }
        toca(boton)
        m.permisos = listOf(boton.permiso)
        m.contesta = { SimpleSuccessResponse() }
        toca(boton)
        assertEquals(List(2) { "${boton.conPin} token-1" }, m.conPin)
        assertEquals(emptyList<Any>(), m.sinPin)
        toca(boton)
        assertEquals("$boton: con el permiso, la de siempre", listOf(boton.sinPin), m.sinPin)
    }

    @Test fun `respuesta perdida pero sí entró, y la relectura trae todo de cortesía - el segundo toque lo dice, 0 teclados y 0 peticiones`() = conLaCuenta {
        m.contesta = { m.cuenta = REGALADA; throw IOException("se cayó el WiFi") }
        toca(Boton.CORTESIA)
        avisoGris("la primera", NO_SE_PUDO_CONFIRMAR)
        m.teclados.clear()
        m.conPin.clear()
        toca(Boton.CORTESIA)
        assertEquals("La cuenta no tiene productos por dar de cortesía", vm.actionMessage.value)
        assertEquals(emptyList<Any>(), m.teclados + m.conPin + m.sinPin + m.enCola)
    }

    /** Un 401, un 429, un 5xx o lo que contesta el WiFi de una plaza no dicen si entró. */
    @Test fun `un 429 o un 503 - el siguiente toque manda el mismo token`() {
        val pasajeros = listOf(rechazo(401, """{"message":"Unauthorized"}"""), rechazo(429, """{"message":"Demasiadas peticiones"}"""),
            rechazo(500, """{"message":"Error interno"}"""), rechazo(503, """{"message":"Service Unavailable"}"""),
            rechazo(403, "<html>Acepta los términos</html>", "text/html"))
        for (pasajero in pasajeros) conLosDos { boton ->
            val cual = "$boton ${pasajero.code()}"
            m.contesta = { throw pasajero }
            toca(boton)
            avisoGris(cual, NO_SE_PUDO_CONFIRMAR)
            m.contesta = { SimpleSuccessResponse() }
            toca(boton)
            assertEquals(cual, List(2) { "${boton.conPin} token-1" }, m.conPin)
            assertEquals(cual, 1, m.teclados.size)
        }
    }

    @Test fun `nada con PIN llega a la cola`() {
        val fallos = listOf(IOException("sin red"), java.net.SocketTimeoutException("tardó"), java.net.UnknownHostException("sin DNS"),
            rechazo(504, """{"error":"Gateway Timeout"}"""), IllegalStateException("respuesta ilegible"))
        for (fallo in fallos) conLosDos { boton ->
            m.contesta = { throw fallo }
            repeat(2) { toca(boton) }
            assertEquals("$boton $fallo", List(2) { "${boton.conPin} token-1" }, m.conPin)
            assertEquals("$boton $fallo", emptyList<Any>(), m.enCola + m.sinPin)
        }
    }

    // MARK: - El SERVIDOR dice que no

    @Test fun `403 no sirve - relee y el siguiente toque pide otro PIN`() = conLosDos { boton ->
        val texto = "La cuenta cambió mientras se autorizaba. Revísala y pide el PIN otra vez."
        m.contesta = {
            // Otra caja le agregó $50; o el dueño subió el cobro a 15 %.
            if (boton == Boton.CORTESIA) m.cuenta = LEIDA.copy(subtotal = 500.0, total = 500.0, version = 4)
            else m.catalogo = listOf(SERVICIO.copy(value = 15.0))
            throw rechazo(403, """{"error":"Forbidden","message":"$texto","code":"AUTORIZACION_NO_SIRVE"}""")
        }
        toca(boton)
        assertEquals("$boton", texto, vm.actionMessage.value)
        assertTrue("$boton", vm.actionIsError.value)
        m.contesta = { SimpleSuccessResponse() }
        toca(boton)
        val otra = if (boton == Boton.CORTESIA) "cortesía «Queja» v4 50000 token-2" else "cobro servicio 6750 token-2"
        assertEquals(listOf("${boton.conPin} token-1", otra), m.conPin)
        assertEquals(if (boton == Boton.CORTESIA) "Dar de cortesía la cuenta: $500.00" else "Poner «Servicio» de 15 % a la cuenta: $67.50",
            m.teclados.last().contexto)
    }

    @Test fun `un rechazo definitivo dice su texto y el siguiente toque pide otro PIN`() = conLosDos { boton ->
        m.contesta = { throw rechazo(400, """{"error":"La cuenta ya tiene un pago"}""") }
        repeat(2) { toca(boton) }
        assertEquals("$boton", "La cuenta ya tiene un pago", vm.actionMessage.value)
        assertTrue("$boton", vm.actionIsError.value)
        assertEquals(listOf("${boton.conPin} token-1", "${boton.conPin} token-2"), m.conPin)
    }

    // MARK: - Lo que cambia con el teclado abierto

    private fun caso(nombre: String, pasa: CuentaDelMesero.() -> Unit) = nombre to pasa

    @Test fun `con el teclado abierto, la relectura trae otra versión u otro importe - CUENTA_CAMBIO, 0 peticiones y el siguiente toque pide otro PIN con lo nuevo`() {
        val subio = LEIDA.copy(subtotal = 500.0, total = 500.0)
        val casos = listOf(
            Boton.CORTESIA to caso("cortesía «Queja» v4 45000") { cuenta = LEIDA.copy(version = 4) },
            Boton.CORTESIA to caso("cortesía «Queja» v3 50000") { cuenta = subio },
            Boton.COBRO to caso("cobro servicio 6250") { cuenta = subio },
            Boton.COBRO to caso("cobro servicio 6750") { catalogo = listOf(SERVICIO.copy(value = 15.0)) },
        )
        for ((boton, caso) in casos) conLaCuenta {
            val (nueva, cambia) = caso
            val gerente = CompletableDeferred<Boolean>()
            m.gerente = { gerente.await() }
            toca(boton)
            m.cambia()
            vm.loadCheck()
            vm.loadServiceCharges()
            advanceUntilIdle()
            gerente.complete(true)
            advanceUntilIdle()
            assertEquals(nueva, CUENTA_CAMBIO, vm.actionMessage.value)
            assertEquals(nueva, emptyList<Any>(), m.conPin + m.sinPin + m.enCola)
            m.gerente = { true }
            toca(boton)
            assertEquals(listOf("$nueva token-2"), m.conPin)
        }
    }

    @Test fun `la lectura no trae version - relee, y si sigue sin venir, 0 teclados`() = conLaCuenta(antes = { cuenta = LEIDA.copy(version = null) }) {
        val antes = m.lecturas.size
        toca(Boton.CORTESIA)
        assertEquals("la vuelve a leer una vez", antes + 1, m.lecturas.size)
        assertEquals("nadie ha autorizado nada", CUENTA_SE_ACTUALIZA, vm.actionMessage.value)
        assertEquals(emptyList<Any>(), m.teclados + m.conPin + m.sinPin + m.enCola)
        m.cuenta = LEIDA
        toca(Boton.CORTESIA)
        assertEquals("con la relectura ya se puede pedir", listOf("${Boton.CORTESIA.conPin} token-1"), m.conPin)
    }

    /** La relectura no llega: si el SERVIDOR la negó, manda lo que dijo la lectura; sin red, la lectura no dice nada. */
    @Test fun `la relectura falla - queda el aviso de la lectura, y sin red dice que se está actualizando`() = conLaCuenta(antes = { cuenta = LEIDA.copy(version = null) }) {
        for ((fallo, texto) in listOf(rechazo(404, """{"message":"No encontrada"}""") to "No se pudo actualizar la cuenta",
            IOException("sin red") to CUENTA_SE_ACTUALIZA)) {
            m.alLeer = { throw fallo }
            toca(Boton.CORTESIA)
            assertEquals("$fallo", texto, vm.actionMessage.value)
            assertTrue("$fallo", vm.actionIsError.value)
        }
        assertEquals(emptyList<Any>(), m.teclados + m.conPin + m.sinPin + m.enCola)
    }

    private val deJuan = OpenCheckSummary(id = "cuenta-de-juan", orderNumber = "2")
    private fun CuentaDelMesero.pasarADeJuan() = sesion.start(MESA_5.copy(orderId = deJuan.id, localOrderId = null), VENUE)

    @Test fun `cambia la persona o la cuenta con el teclado abierto - 0 peticiones`() {
        val cambios = listOf(caso("otra persona") { sello++ }, caso("otra cuenta de la mesa") { vm.switchToCheck(deJuan) },
            caso("otra cuenta, por fuera del selector") { pasarADeJuan() }, caso("salió al plano") { assertTrue(vm.exitToFloor()) })
        for ((cual, cambia) in cambios) conLosDos { boton ->
            val gerente = CompletableDeferred<Boolean>()
            m.gerente = { gerente.await() }
            toca(boton)
            m.cambia()
            advanceUntilIdle()
            gerente.complete(true)
            advanceUntilIdle()
            assertEquals("$boton, $cual", 1, m.teclados.size)
            assertEquals("$boton, $cual", emptyList<Any>(), m.conPin + m.sinPin + m.enCola)
            sinAvisos("$boton, $cual")
        }
    }

    /** El sello sólo se compara antes de mandar: un 200 puede volver cuando ya entró otra persona, o con otra cuenta en la pantalla. */
    @Test fun `la respuesta llega con otra persona o con otra cuenta en la pantalla - no se toca la pantalla nueva`() {
        val respuestas = listOf(null, IOException("sin red"), rechazo(400, """{"error":"La cuenta ya tiene un pago"}"""), SesionCambiada())
        val cambios = listOf(caso("otra persona") { sello++ }, caso("otra cuenta") { pasarADeJuan() })
        for (fallo in respuestas) for ((cual, cambia) in cambios) conLosDos { boton ->
            val caso = "$boton, ${fallo ?: "un 200"}, $cual"
            val llega = CompletableDeferred<Unit>()
            m.contesta = { llega.await(); fallo?.let { throw it } ?: SimpleSuccessResponse() }
            toca(boton)
            assertEquals(caso, 1, m.conPin.size)
            m.cambia()
            val planos = m.planos
            llega.complete(Unit)
            advanceUntilIdle()
            sinAvisos(caso)
            assertEquals("$caso: ni el plano", planos, m.planos)
            assertFalse("$caso: ni relee la otra cuenta", deJuan.id in m.lecturas)
            // De regreso en la cuenta, sólo se repite con el mismo PIN lo que se quedó sin respuesta.
            val mismo = fallo is IOException && fallo !is SesionCambiada && cual == "otra cuenta"
            m.sesion.start(MESA_5, VENUE)
            m.contesta = { SimpleSuccessResponse() }
            toca(boton)
            assertEquals(caso, "${boton.conPin} token-${if (mismo) 1 else 2}", m.conPin.last())
            assertEquals("$caso: aquí sí", planos + 1, m.planos)
        }
    }

    // MARK: - Lo que esta tablet todavía no sube

    private fun fila(tipo: String, estado: String = STATUS_PENDING, porRevisar: Boolean = false) =
        FilaDeLaOrden("fila", tipo, estado, importeCents = null, requiereRevision = porRevisar)

    /** Antes del teclado; y si aparece mientras el gerente teclea, tampoco sale. */
    private fun frena(texto: String, vararg pendientes: Pair<String, CuentaDelMesero.() -> Unit>) {
        for ((cual, pendiente) in pendientes) {
            conLosDos(pendiente) { boton ->
                toca(boton)
                assertEquals("$boton, $cual", texto, vm.actionMessage.value)
                assertEquals("$boton, $cual", emptyList<Any>(), m.teclados + m.conPin + m.sinPin + m.enCola)
            }
            conLosDos { boton ->
                m.gerente = { m.pendiente(); true }
                toca(boton)
                assertEquals("$boton, $cual con el teclado abierto", texto, vm.actionMessage.value)
                assertEquals("$boton, $cual con el teclado abierto", emptyList<Any>(), m.conPin + m.sinPin + m.enCola)
            }
        }
    }

    @Test fun `con una ronda, un PAY_CASH o un efectivo de la cola de cobros sin subir - CAMBIOS_SIN_SUBIR y 0 teclados`() = frena(CAMBIOS_SIN_SUBIR,
        caso("una ronda") { filas = listOf(fila("ADD_ITEMS")) },
        caso("un PAY_CASH") { filas = listOf(fila("PAY_CASH")) },
        caso("un efectivo de la cola de cobros") { efectivo = EfectivoDelPedido.EN_COLA },
        caso("no se pudo leer la cola de mesas") { filas = null },
        caso("ni la de cobros") { efectivo = null })

    @Test fun `con un efectivo rechazado o por revisar - EFECTIVO_POR_REVISAR`() = frena(EFECTIVO_POR_REVISAR,
        caso("un PAY_CASH rechazado") { filas = listOf(fila("PAY_CASH", STATUS_REJECTED)) },
        caso("un PAY_CASH por revisar") { filas = listOf(fila("PAY_CASH", porRevisar = true)) },
        caso("uno de la cola de cobros") { efectivo = EfectivoDelPedido.POR_REVISAR })

    @Test fun `la cuenta abierta sin internet cuya apertura no ha subido - CAMBIOS_SIN_SUBIR y 0 teclados`() {
        for (boton in Boton.entries) conLaCuenta(MESA_5.copy(orderId = "cuenta-local", isProvisional = true)) {
            toca(boton)
            avisoGris("$boton", CAMBIOS_SIN_SUBIR)
            assertEquals(emptyList<Any>(), m.teclados + m.conPin + m.sinPin + m.enCola)
        }
    }

    // MARK: - Sin PIN (hz:14c40593:D14)

    /** Quien no necesita al gerente: tiene el permiso, o el negocio no pide PIN. */
    private val sinPedirPin = listOf(
        caso("con permiso") { permisos = listOf("orders:comp", "orders:update") },
        caso("PIN apagado") { pinDeGerente.value = false })

    /** Guardado antes de abrir la cuenta y con el botón ya pintado, con internet y sin él. [leida]: la cuenta como se leyó al abrirla. */
    private fun frenaSinPin(texto: String, vararg pendientes: Pair<String, CuentaDelMesero.() -> Unit>, leida: OrderDetail = LEIDA) {
        for ((quien, libre) in sinPedirPin) for ((cual, pendiente) in pendientes) for (conRed in listOf(true, false)) for (yaPintado in listOf(false, true))
            conLosDos({ cuenta = leida; libre(); if (!yaPintado) pendiente() }) { boton ->
                val donde = "$boton, $quien, $cual, red $conRed, ya pintado $yaPintado"
                m.conRed.value = conRed
                if (!conRed) m.contesta = { throw IOException("sin red") }
                if (yaPintado) m.pendiente()
                toca(boton)
                assertEquals(donde, emptyList<Any>(), m.sinPin + m.enCola + m.conPin + m.teclados)
                assertEquals(donde, texto, vm.blockedNotice.value)
                assertEquals("$donde: el motivo ya elegido no quedó", boton.siNo, vm.actionMessage.value)
                assertTrue(donde, vm.actionIsError.value)
                assertEquals("$donde: el porqué también sale sobre la hoja abierta", texto, vm.actionHint.value)
                assertNull("$donde: el botón queda libre", vm.botonEnCurso.value)
            }
    }

    @Test fun `sin PIN, con un efectivo de la cuenta sin subir - ni sale ni se encola, y dice que espera ese pago`() = frenaSinPin(MESA_COBRO_SIN_SINCRONIZAR,
        caso("en la cola de mesas") { filas = listOf(fila("ADD_ITEMS"), fila("PAY_CASH")) },
        caso("en la de cobros") { efectivo = EfectivoDelPedido.EN_COLA })

    @Test fun `sin PIN, con el efectivo por revisar - lo ve un gerente`() = frenaSinPin(MESA_COBRO_POR_REVISAR,
        caso("rechazado en la cola de mesas") { filas = listOf(fila("PAY_CASH", STATUS_REJECTED)) },
        caso("en la de cobros") { efectivo = EfectivoDelPedido.POR_REVISAR })

    /** La Mesa 5 se abrió sin internet y ya subió; o se le juntó otra cuenta. El efectivo sigue guardado con la llave de entonces. */
    @Test fun `sin PIN, el efectivo guardado con otra llave de la cuenta también la frena`() {
        for ((cual, llave) in listOf("la de cuando se abrió" to "cuenta-local", "la de la cuenta que se le juntó" to "cuenta-unida"))
            frenaSinPin(MESA_COBRO_SIN_SINCRONIZAR,
                caso("$cual, en la cola de mesas") { guardadoCon = llave; filas = listOf(fila("PAY_CASH")) },
                caso("$cual, en la de cobros") { guardadoCon = llave; efectivo = EfectivoDelPedido.EN_COLA },
                leida = LEIDA.copy(cuentasUnidas = listOf("cuenta-unida")))
    }

    /** Sin saber si hay dinero, no se regala: se vuelve a tocar y sale. */
    @Test fun `sin PIN, si no se pudo leer una cola - lo dice, y al leerla sale`() {
        frenaSinPin(MESA_COBROS_SIN_LEER,
            caso("la de mesas") { filas = null },
            caso("la de cobros") { efectivo = null })
        for ((_, libre) in sinPedirPin) conLosDos(libre) { boton ->
            m.filas = null
            toca(boton)
            m.filas = emptyList()
            toca(boton)
            assertEquals(listOf(boton.sinPin), m.sinPin)
            assertEquals(boton.hecho, vm.actionMessage.value)
        }
    }

    /** Sólo mira dinero: una ronda por subir o rechazada, o el efectivo de otra cuenta, no la frenan. */
    @Test fun `sin PIN y sin dinero por subir - sale con internet y se encola sin él, como siempre`() {
        val sinDinero = listOf(
            caso("nada") {},
            caso("una ronda por subir") { filas = listOf(fila("ADD_ITEMS")) },
            caso("una ronda rechazada") { filas = listOf(fila("ADD_ITEMS", STATUS_REJECTED)) },
            caso("el efectivo de otra cuenta") { guardadoCon = "otra"; filas = listOf(fila("PAY_CASH")); efectivo = EfectivoDelPedido.EN_COLA })
        for ((quien, libre) in sinPedirPin) for ((cual, pendiente) in sinDinero) conLosDos({ libre(); pendiente() }) { boton ->
            toca(boton)
            assertEquals("$boton, $quien, $cual", listOf(boton.sinPin), m.sinPin)
            assertEquals("$boton, $quien, $cual", boton.hecho, vm.actionMessage.value)
            m.conRed.value = false
            m.contesta = { throw IOException("sin red") }
            toca(boton)
            assertEquals("$boton, $quien, $cual, sin internet", listOf(boton.enCola), m.enCola)
            assertEquals("$boton, $quien, $cual, sin internet", SE_APLICARA_AL_SINCRONIZAR, vm.actionMessage.value)
        }
    }

    /** No pasan por el PIN de esta pantalla: si hace falta, lo pide el SERVIDOR cuando ya salieron. */
    @Test fun `cortesía o cancelar UN producto con dinero de la cuenta sin subir - no sale, y dice por qué`() {
        val conDinero = listOf(
            MESA_COBRO_SIN_SINCRONIZAR to caso("en la cola de mesas") { filas = listOf(fila("PAY_CASH")) },
            MESA_COBRO_SIN_SINCRONIZAR to caso("en la de cobros") { efectivo = EfectivoDelPedido.EN_COLA },
            MESA_COBRO_SIN_SINCRONIZAR to caso("con la llave de cuando se abrió") { guardadoCon = "cuenta-local"; filas = listOf(fila("PAY_CASH")) },
            MESA_COBRO_POR_REVISAR to caso("por revisar") { filas = listOf(fila("PAY_CASH", STATUS_REJECTED)) },
            MESA_COBROS_SIN_LEER to caso("cola ilegible") { filas = null })
        for (boton in BotonDeProducto.entries) for ((texto, caso) in conDinero) for (yaPintado in listOf(false, true))
            conLaCuenta(antes = { if (!yaPintado) caso.second(this) }) {
                val donde = "$boton, ${caso.first}, ya pintado $yaPintado"
                if (yaPintado) caso.second(m)
                boton.tocar(vm)
                advanceUntilIdle()
                assertEquals(donde, emptyList<Any>(), m.sinPin + m.enCola)
                assertEquals(donde, texto, vm.blockedNotice.value)
                assertEquals(donde, boton.siNo, vm.actionMessage.value)
                assertTrue(donde, vm.actionIsError.value)
                assertEquals("$donde: el porqué también sale sobre la hoja abierta", texto, vm.actionHint.value)
                // Ya subió (o ya se pudo leer): el mismo toque sale.
                m.filas = emptyList()
                m.efectivo = EfectivoDelPedido.NINGUNO
                boton.tocar(vm)
                advanceUntilIdle()
                assertEquals(donde, listOf(boton.sale), m.sinPin)
                assertEquals(donde, boton.hecho, vm.actionMessage.value)
            }
    }

    @Test fun `cortesía o cancelar UN producto con una ronda por subir, o sin internet - como siempre`() {
        for (boton in BotonDeProducto.entries) conLaCuenta(antes = { filas = listOf(fila("ADD_ITEMS")) }) {
            boton.tocar(vm)
            advanceUntilIdle()
            assertEquals(listOf(boton.sale), m.sinPin)
            assertEquals(boton.hecho, vm.actionMessage.value)
            m.conRed.value = false
            m.filas = listOf(fila("PAY_CASH"))
            boton.tocar(vm)
            advanceUntilIdle()
            assertEquals("sin internet no sale ni se encola", listOf(boton.sale), m.sinPin + m.enCola)
            assertTrue("$boton", vm.mensajeSinRed.value.orEmpty().startsWith("Sin conexión — "))
        }
    }

    /** La revisión es la misma función; el cupón conserva sus palabras. */
    @Test fun `el cupón sigue frenándose con sus propios textos`() {
        val frenos = listOf(
            caso(CUPON_CON_CAMBIOS_POR_SUBIR) { filas = listOf(fila("ADD_ITEMS")) },
            caso(CUPON_CON_CAMBIOS_POR_SUBIR) { efectivo = EfectivoDelPedido.EN_COLA },
            caso(CUPON_CON_EFECTIVO_POR_REVISAR) { filas = listOf(fila("PAY_CASH", STATUS_REJECTED)) },
            caso(CUPON_CON_COBRO_ABIERTO) { vm.cobroDeLaMesa.abrir() },
            caso(CUPON_SIN_RED_AL_VALIDAR) { conRed.value = false },
        )
        for ((texto, freno) in frenos) conLaCuenta {
            m.freno()
            vm.applyCoupon("CUMPLE20")
            advanceUntilIdle()
            assertEquals(texto, vm.actionMessage.value)
            assertEquals(texto, emptyList<Any>(), m.cupones)
            assertFalse(texto, vm.aplicandoCupon.value)
        }
        conLaCuenta {
            m.filas = listOf(fila("ADD_ITEMS", STATUS_REJECTED)) // una ronda rechazada no va a subir: no lo frena
            vm.applyCoupon("CUMPLE20")
            advanceUntilIdle()
            assertEquals("Cupón aplicado", vm.actionMessage.value)
            assertEquals(1, m.cupones.size)
        }
    }
}
