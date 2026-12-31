package com.avoqado.pos.giftcards

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.ServerErrorText
import com.avoqado.pos.core.data.network.sello
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.giftcards.presentation.VenderTarjetaViewModel
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.TimeUnit

class VenderTarjetaViewModelTest {
    private lateinit var server: MockWebServer
    private lateinit var fake: SolicitudesDeTarjetaTest.Preferencias
    private lateinit var almacen: SecureStorage
    private lateinit var store: SolicitudesDeTarjetaStore
    private lateinit var repoActual: GiftCardsRepository
    private val conectado = MutableStateFlow(true)
    private val alcanzable = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns alcanzable
    }
    private val ajustes = AjustesDeTarjetas(true, listOf(500.0), 100.0, 10000.0,
        topePorOperacion = 70000.0, sale = VentaPermitida(true), capacidades = setOf("ENTREGA"))
    private val form = FormularioDeVenta(listOf(SobreEnFormulario(50000, "PRINTED", "Ana", "", "", "")), "Luis")
    private fun vm(): VenderTarjetaViewModel {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("Authorization", "Bearer " + almacen.userId).build())
        }.build()
        repoActual = GiftCardsRepository(client, almacen)
        return VenderTarjetaViewModel(repoActual, store, almacen, red).also {
            it.alAbrir("a", ajustes); it.cambiar(form)
        }
    }
    @Before fun preparar() {
        server = MockWebServer().also { it.start() }
        System.setProperty("avoqado.test.baseUrl", server.url("/api/v1").toString())
        fake = SolicitudesDeTarjetaTest.Preferencias()
        fake.values["venueId"] = "a"; fake.values["userId"] = "c000000000000000000000000a"
        fake.values["userFirstName"] = "Ana"; fake.values["userLastName"] = "López"
        almacen = fake.almacen(); store = SolicitudesDeTarjetaStore(almacen)
        SecureStorage::class.java.getDeclaredField("plainPrefs").apply { isAccessible = true }.set(almacen,
            SecureStorage::class.java.getDeclaredField("prefs").apply { isAccessible = true }.get(almacen))
        fake.values["giftCardSettings.a"] = GiftCardsApi.json.encodeToString(AjustesDeTarjetas.serializer(), ajustes)
        conectado.value = true; alcanzable.value = true
    }
    @After fun cerrar() { server.shutdown(); System.clearProperty("avoqado.test.baseUrl") }
    private fun exito(status: String = "PENDING") = MockResponse().setHeader("Content-Type", "application/json").setBody(
        """{"success":true,"data":{"orderId":"o","orderNumber":"n","total":500,"sobres":[{"id":"g","ultimos4":"1234","monto":500,"deliveryChannel":"PRINTED","status":"$status","codigo":"secreto"}]}}""")
    private fun pendiente() = SolicitudDeTarjeta(tipo = "GIFT_CARD_SALE", llave = "k", venueId = "a",
        creadaEn = 1, orderId = "o", orderNumber = "n", cuerpo = "{ \"amount\":500.00 }")
    private fun s4(status: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(
        """{"success":true,"data":{"orderId":"o","orderNumber":"n","total":500,"paymentStatus":"PENDING","orderStatus":"CONFIRMED","sobres":[{"id":"g","ultimos4":"1234","monto":500,"saldo":500,"status":"$status","deliveryChannel":"PRINTED","usada":false,"puedeReenviar":false,"puedeCambiarDestino":false,"puedeRevelar":false}],"cancel":{"allowed":true}}}""")
    private fun alReclamar(terminarOtroActor: () -> Unit) {
        val reales = store.enVueloDeEsteProceso
        var primera = true
        val intercalado = object : MutableSet<String> by reales {
            override fun add(element: String): Boolean {
                if (primera) { primera = false; terminarOtroActor() }
                return reales.add(element)
            }
        }
        // Sólo adelanta al otro actor en la frontera del reclamo; diario y decisiones siguen siendo reales.
        SolicitudesDeTarjetaStore::class.java.getDeclaredField("enVueloDeEsteProceso").also {
            it.isAccessible = true; it.set(store, intercalado)
        }
    }
    /**
     * Task 16 (M3 de la revisión de la Task 15): la venta de tarjetas pasa por la puerta de la caja ANTES de crear su orden (el SERVIDOR
     * le asigna turno con la caja del aparato al crearla). Con la caja cerrada y sin poder abrirla, no sale ninguna petición, no se
     * guarda la solicitud y el formulario se queda como estaba.
     */
    @Test fun `P1 con la caja cerrada la venta de tarjetas no crea la orden`() = runBlocking {
        val puerta = mockk<com.avoqado.pos.cashdrawer.data.PuertaDelCobro> {
            coEvery { revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(
                "PRINCIPAL", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.AvisarCerrada("Caja principal"),
            )
        }
        val client = OkHttpClient.Builder().build()
        repoActual = GiftCardsRepository(client, almacen)
        val vm = VenderTarjetaViewModel(repoActual, store, almacen, red, puerta).also { it.alAbrir("a", ajustes); it.cambiar(form) }

        vm.cobrar()

        assertEquals(0, server.requestCount)
        assertTrue(store.delNegocio("a").isEmpty())
        assertEquals(VenderTarjetaViewModel.Estado.Editando, vm.estado.value)
        assertEquals(form, vm.formulario.value)
        val aviso = vm.puertaDeLaCajaEnPantalla.value as com.avoqado.pos.cashdrawer.presentation.HojaDeAbrirCaja.Estado.Avisando
        assertEquals("La caja «Caja principal» está cerrada. Pide a un gerente o a la cajera que la abra.", aviso.texto)
    }

    /** hz:308c6202:D1: lo que se pidió en la hoja (el papel y lo contado) llega tal cual a la puerta. */
    @Test fun `abrir la caja desde la venta de tarjetas lleva el papel y lo contado`() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val puerta = mockk<com.avoqado.pos.cashdrawer.data.PuertaDelCobro>(relaxed = true) {
                coEvery { revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(
                    "PRINCIPAL", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.PedirAbrir("Caja principal"),
                )
                coEvery { efectivoAntesDeAbrir() } returns null
            }
            repoActual = GiftCardsRepository(OkHttpClient.Builder().build(), almacen)
            val vm = VenderTarjetaViewModel(repoActual, store, almacen, red, puerta).also { it.alAbrir("a", ajustes); it.cambiar(form) }
            vm.cobrar()
            val pedido = com.avoqado.pos.cashdrawer.data.PedidoDelPapel(true,
                com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo().con(com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo.BILLETE_500, 1))
            vm.abrirCajaDesdeLaVenta(50_000, pedido)
            coVerify(exactly = 1) { puerta.abrir(50_000, pedido) }
        } finally {
            Dispatchers.resetMain()
        }
    }

    /**
     * vc-r5 #4 (founder, ronda 6: «B, un solo dueño en cada cruce»): la venta de tarjetas ya no guarda la caja de su primera puerta.
     * El cobro de la cuenta usa la caja que el aparato tenga AL COBRAR, como Square, venga de «Vender tarjeta» o de «Pedidos».
     */
    @Test fun `P1 la venta de tarjetas no guarda la caja de su primera puerta`() = runBlocking {
        val puerta = mockk<com.avoqado.pos.cashdrawer.data.PuertaDelCobro> {
            coEvery { revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(
                "PRINCIPAL", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa,
            )
        }
        vm()
        server.enqueue(exito())
        val venta = VenderTarjetaViewModel(repoActual, store, almacen, red, puerta).also { it.alAbrir("a", ajustes); it.cambiar(form) }
        venta.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), venta.estado.value)
        assertFalse("la solicitud guardada no lleva caja", fake.values.values.any { it.toString().contains("cajaDelCobro") })
    }

    @Test fun `P1 R8 folio anotado antes del reclamo consulta S4 sin repetir POST ni cuerpo`() = runBlocking {
        val original = pendiente().copy(orderId = null, orderNumber = null, cuerpo = "{ \"original\": \"á €\" }")
        assertTrue(store.guardar(original))
        val vm = vm(); assertTrue(vm.reanudar("k"))
        assertTrue(store.enVueloDeEsteProceso.add("k"))
        alReclamar {
            assertTrue(store.anotarOrden("k", "o", "n"))
            assertTrue(store.enVueloDeEsteProceso.remove("k"))
        }
        server.enqueue(s4("PENDING")); vm.cobrar()
        val request = server.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("GET", request?.method)
        assertEquals("/api/v1/mobile/venues/a/gift-cards/orders/o", request?.path)
        assertEquals(0L, request?.bodySize)
        assertEquals(1, server.requestCount)
        assertEquals(listOf(original.copy(orderId = "o", orderNumber = "n")), store.delNegocio("a"))
        assertEquals("k", vm.llave)
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
        assertTrue(store.enVueloDeEsteProceso.isEmpty())
    }
    @Test fun `P1 R8 solicitud retirada o reemplazada antes del reclamo no se recrea ni envia`() = runBlocking {
        for (reemplazar in listOf(false, true)) {
            val original = pendiente().copy(orderId = null, orderNumber = null)
            assertTrue(store.guardar(original))
            val vm = vm(); assertTrue(vm.reanudar("k"))
            alReclamar {
                assertTrue(store.quitar("k"))
                if (reemplazar) assertTrue(store.guardar(original.copy(tipo = "GIFT_CARD_REDEEM")))
            }
            server.enqueue(exito()); vm.cobrar()
            assertEquals("No debe enviar la copia vieja ni recrear la retirada", 0, server.requestCount)
            assertEquals(if (reemplazar) listOf(original.copy(tipo = "GIFT_CARD_REDEEM")) else emptyList(), store.delNegocio("a"))
            assertTrue(store.enVueloDeEsteProceso.isEmpty())
            if (reemplazar) assertTrue(store.quitar("k"))
        }
    }
    @Test fun `P1 R8 cambio de llave antes del reclamo no envia ni modifica ninguna solicitud`() = runBlocking {
        val original = pendiente().copy(orderId = null, orderNumber = null)
        val otra = original.copy(llave = "otra", cuerpo = "{\"otra\":true}")
        assertTrue(store.guardar(original)); assertTrue(store.guardar(otra))
        val vm = vm(); assertTrue(vm.reanudar("k"))
        alReclamar { assertTrue(vm.reanudar("otra")) }
        server.enqueue(exito()); vm.cobrar()
        assertEquals(0, server.requestCount)
        assertEquals(listOf(original, otra), store.delNegocio("a"))
        assertEquals("otra", vm.llave)
        assertTrue(store.enVueloDeEsteProceso.isEmpty())
    }
    @Test fun `P1 reabrir orden conocida consulta S4 PENDING sin POST y conserva bytes`() = runBlocking {
        assertTrue(store.guardar(pendiente()))
        server.enqueue(s4("PENDING"))
        val vm = vm(); vm.reanudar("k"); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("GET", req.method)
        assertTrue(req.path!!.endsWith("/gift-cards/orders/o"))
        assertEquals(listOf(pendiente()), store.delNegocio("a"))
    }
    @Test fun `P1 ACTIVE al reabrir conserva SALE y pasa a resultado pendiente nunca a cobro cero`() = runBlocking {
        assertTrue(store.guardar(pendiente()))
        server.enqueue(s4("ACTIVE"))
        val vm = vm(); vm.reanudar("k"); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.ResultadoPendiente("o"), vm.estado.value)
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertEquals(listOf(pendiente()), store.delNegocio("a"))
    }
    @Test fun `DEACTIVATED al reabrir solo retira SALE si el disco confirma y estrena llave`() = runBlocking {
        assertTrue(store.guardar(pendiente()))
        val vm = vm(); vm.reanudar("k")
        fake.ok = false; server.enqueue(s4("DEACTIVATED")); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error(TextosDeTarjetas.NO_SE_PUDO_GUARDAR), vm.estado.value)
        assertEquals(listOf(pendiente()), store.delNegocio("a"))
        fake.ok = true; server.enqueue(s4("DEACTIVATED")); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Editando, vm.estado.value)
        assertTrue(store.delNegocio("a").isEmpty())
        assertNotEquals("k", vm.llave)
        assertEquals(2, server.requestCount)
    }
    @Test fun `replay de venta ya desactivada no ofrece cobrar ni conserva llave cancelada`() = runBlocking {
        server.enqueue(exito("DEACTIVATED"))
        val vm = vm(); val original = vm.llave; vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Editando, vm.estado.value)
        assertTrue(store.delNegocio("a").isEmpty())
        assertNotEquals(original, vm.llave)
    }
    @Test fun `P1 guarda cuerpo antes de POST y no conserva codigos de respuesta`() = runBlocking {
        var guardadaAntes = false
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                guardadaAntes = store.delNegocio("a").singleOrNull()?.cuerpo == request.body.readUtf8()
                return exito()
            }
        }
        val vm = vm(); vm.cobrar()
        assertTrue("El transporte debe ver la solicitud ya guardada", guardadaAntes)
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
        assertEquals("o", store.delNegocio("a").single().orderId)
        assertFalse(almacen.giftCardRequestsJson!!.contains("secreto"))
    }
    @Test fun `P1 si almacenamiento falla no manda y no permite reescribir falso confirmado`() = runBlocking {
        val vm = vm(); fake.ok = false; vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error(TextosDeTarjetas.NO_SE_PUDO_GUARDAR), vm.estado.value)
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
        assertTrue(store.delNegocio("a").isEmpty())
    }
    @Test fun `P1 sin respuesta reusa bytes y actor informativo con autenticacion actual`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Content-Type", "application/json").setBody("{}"))
        val vm = vm(); vm.cobrar()
        assertEquals(1, store.delNegocio("a").size)
        assertTrue(vm.bloqueado)
        val original = vm.formulario.value
        vm.cambiar(form.copy(deParteDe = "Cambio"))
        assertEquals(original, vm.formulario.value)
        val first = server.takeRequest(1, TimeUnit.SECONDS)
        assertNotNull(first)
        fake.values["userId"] = "c000000000000000000000000b"
        server.enqueue(exito()); vm.cobrar()
        val second = server.takeRequest(1, TimeUnit.SECONDS)
        assertNotNull(second)
        assertArrayEquals(first!!.body.readByteArray(), second!!.body.readByteArray())
        assertNotEquals(first.getHeader("Authorization"), second.getHeader("Authorization"))
        assertEquals("c000000000000000000000000a", store.delNegocio("a").single().iniciadoPor)
    }
    @Test fun `rechazo definitivo solo suelta con persistencia confirmada y conserva message`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json")
            .setBody("""{"code":"GIFT_CARDS_NOT_IN_PLAN","message":"Mensaje del negocio"}"""))
        val vm = vm(); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error("Mensaje del negocio"), vm.estado.value)
        assertTrue(store.delNegocio("a").isEmpty())
        val llave = vm.llave; vm.cambiar(form.copy(deParteDe = "Otra"))
        assertNotEquals(llave, vm.llave)
    }
    @Test fun `P1 sin red o con negocio cambiado no guarda ni manda`() = runBlocking {
        for (which in 0..2) {
            val vm = vm()
            if (which == 0) conectado.value = false
            if (which == 1) alcanzable.value = false
            if (which == 2) fake.values["venueId"] = "b"
            vm.cobrar()
            assertTrue(vm.estado.value is VenderTarjetaViewModel.Estado.Error)
            assertTrue(store.delNegocio("a").isEmpty())
            conectado.value = true; alcanzable.value = true
        }
        assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
    }
    private suspend fun retirarCapacidades() {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
            """{"success":true,"data":{"enabled":true,"suggestedAmounts":[],"minAmount":100,"maxAmount":10000,"sale":{"sellable":true}}}"""))
        assertEquals(EstadoDeAjustes.NoDisponible, repoActual.refrescarAjustes("a"))
        assertTrue(server.takeRequest(1, TimeUnit.SECONDS)?.path?.endsWith("/settings") == true)
    }
    @Test fun `union E vender abierto no crea ni envia tras retirar capacidades`() = runBlocking {
        val vm = vm(); retirarCapacidades(); server.enqueue(exito()); vm.cobrar()
        assertEquals(1, server.requestCount); assertTrue(store.delNegocio("a").isEmpty())
    }
    @Test fun `union E venta durable con dinero sigue consultando su cuenta sin capacidades`() = runBlocking {
        val vm = vm(); val s = pendiente(); assertTrue(store.guardar(s)); assertTrue(vm.reanudar(s.llave))
        retirarCapacidades(); server.enqueue(s4("ACTIVE")); vm.cobrar()
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)?.method)
        assertEquals(2, server.requestCount); assertEquals(VenderTarjetaViewModel.Estado.ResultadoPendiente("o"), vm.estado.value)
        assertEquals(s, store.delNegocio("a").single())
    }

    @Test fun `union E venta enviada no se cancela al retirar capacidades y conserva su solicitud`() = runBlocking {
        val llego=java.util.concurrent.CountDownLatch(1);val seguir=java.util.concurrent.CountDownLatch(1)
        server.dispatcher=object: Dispatcher() {
            override fun dispatch(r: RecordedRequest): MockResponse {
                if(r.path!!.endsWith("/settings")) return MockResponse().setHeader("Content-Type","application/json").setBody(
                    """{"success":true,"data":{"enabled":true,"suggestedAmounts":[],"minAmount":100,"maxAmount":10000,"sale":{"sellable":true}}}""")
                llego.countDown();check(seguir.await(5,TimeUnit.SECONDS));return exito()
            }
        }
        val vm=vm();val llave=vm.llave
        val primero=async(kotlinx.coroutines.Dispatchers.Default) { vm.cobrar() }
        try {
            assertTrue(llego.await(5,TimeUnit.SECONDS));val original=store.delNegocio("a").single()
            assertEquals(EstadoDeAjustes.NoDisponible,repoActual.refrescarAjustes("a"))
            assertEquals(VenderTarjetaViewModel.Estado.Enviando,vm.estado.value)
            assertEquals(original,store.delNegocio("a").single())
            seguir.countDown();primero.await()
            assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"),vm.estado.value)
            assertEquals(llave,store.delNegocio("a").single().llave)
            assertEquals(original.cuerpo,store.delNegocio("a").single().cuerpo)
            assertEquals(2,server.requestCount)
        } finally { seguir.countDown();primero.join() }
    }

    // Permisos 4e-3 (hz:1c2e2347:D7): sin `giftCards:sell`, el PIN del gerente autoriza SÓLO esta venta (su llave y su total).
    private val persona = "c000000000000000000000000a"
    private val dosTarjetas = FormularioDeVenta(listOf(100000, 50000).map { SobreEnFormulario(it, "PRINTED", "", "", "", "") }, "")
    private var puedeVender = false
    private val pinPrendido = MutableStateFlow(true)
    private val teclados = mutableListOf<Triple<String, String?, String?>>()
    private var alTeclear: suspend () -> Unit = {}
    private var autoriza = true
    private val gerente = mockk<ManagerOverrideCoordinator> {
        coEvery { preauthorize(any(), any(), any()) } coAnswers {
            teclados += Triple(firstArg(), secondArg(), thirdArg()); alTeclear(); autoriza
        }
        every { tomarPreautorizado(any(), any()) } answers { "tok-${teclados.size}" }
    }
    private val sellos = java.util.Collections.synchronizedList(mutableListOf<Long?>())
    private fun conPin(): VenderTarjetaViewModel {
        val client = OkHttpClient.Builder().addInterceptor { sellos += it.request().sello; it.proceed(it.request()) }.build()
        repoActual = GiftCardsRepository(client, almacen)
        return VenderTarjetaViewModel(repoActual, store, almacen, red,
            roles = mockk<com.avoqado.pos.core.domain.RoleManager> { every { canSellGiftCards } answers { puedeVender } },
            tpvSettings = mockk<com.avoqado.pos.tpvsettings.data.TpvSettingsRepository> { every { managerPinOverrideEnabled } returns pinPrendido },
            coordinador = gerente,
        ).also { it.alAbrir("a", ajustes); it.cambiar(dosTarjetas) }
    }
    /** Alguien entra a la caja: cambia la sesión aunque sea la misma persona. */
    private fun entra(userId: String) {
        fake.values["userId"] = userId
        SecureStorage::class.java.getDeclaredField("generacion").apply { isAccessible = true }.setLong(almacen, almacen.generacion + 1)
    }
    private fun responde(http: Int, cuerpo: String) =
        MockResponse().setResponseCode(http).setHeader("Content-Type", "application/json").setBody(cuerpo)
    private val noSirve = "La autorización ya no sirve para esta venta de tarjetas de regalo. Pide el PIN otra vez."
    private fun pinNoSirve() = responde(403, """{"code":"AUTORIZACION_NO_SIRVE","message":"$noSirve"}""")
    private fun sinPermiso() = responde(403,
        """{"error":"Forbidden","message":"Permission 'giftCards:sell' required","required":"giftCards:sell","overridable":true}""")
    private fun enviado() = server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()

    @Test fun `sin permiso con PIN - pide el PIN con la llave y el texto de la venta y el token ya está guardado cuando sale la petición`() = runBlocking {
        var guardado: String? = null; var enviado: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                guardado = store.delNegocio("a").single().cuerpo; enviado = request.body.readUtf8()
                return exito()
            }
        }
        entra(persona)
        val vm = conPin(); val llave = vm.llave; vm.cobrar()
        assertEquals(listOf(Triple("giftCards:sell", "tarjetas:vender:$llave:150000", LlavesDeTarjetas.textoDeVender(150000))), teclados)
        assertEquals("Vender tarjetas de regalo por $1,500.00", teclados.single().third)
        assertTrue(guardado!!.contains("\"autorizacion\":\"tok-1\""))
        assertEquals(guardado, enviado)
        assertEquals("Sale con la sesión que pidió el PIN", listOf<Long?>(1L), sellos)
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
    }

    @Test fun `respuesta perdida - el reintento manda el mismo cuerpo y no pide otro PIN`() = runBlocking {
        repeat(2) { server.enqueue(responde(503, "{}")) }; server.enqueue(exito())
        val vm = conPin(); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error(TextosDeTarjetas.SIN_RED), vm.estado.value)
        vm.cobrar()
        // La app se cerró y volvió: el PIN ya no está en memoria, va en el cuerpo guardado.
        val otra = conPin(); assertTrue(otra.reanudar(vm.llave)); otra.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), otra.estado.value)
        val cuerpos = List(3) { enviado() }
        assertEquals("tok-1", autorizacionDelCuerpo(cuerpos.first()))
        assertEquals("Los tres envíos son idénticos", 1, cuerpos.toSet().size)
        assertEquals("Los reintentos también salen con la sesión de quien toca", List<Long?>(3) { 0L }, sellos)
        assertEquals(1, teclados.size)
    }

    @Test fun `con giftCards sell - no pide PIN y el cuerpo es el de hoy`() = runBlocking {
        puedeVender = true
        server.enqueue(exito())
        val vm = conPin(); val llave = vm.llave; vm.cobrar()
        assertTrue(teclados.isEmpty())
        val cuerpo = enviado()
        assertFalse(cuerpo.contains("autorizacion"))
        assertEquals(dosTarjetas.cuerpo(llave, persona, "Ana López"), cuerpo)
        assertEquals("Sin sello, como hoy", listOf<Long?>(null), sellos)
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
    }

    @Test fun `AUTORIZACION_NO_SIRVE de la misma persona - quita la venta, muestra el texto del servidor y el siguiente intento pide PIN otra vez`() = runBlocking {
        server.enqueue(pinNoSirve()); server.enqueue(exito())
        val vm = conPin(); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error(noSirve), vm.estado.value)
        assertTrue(store.delNegocio("a").isEmpty())
        vm.cobrar()
        assertEquals(2, teclados.size)
        assertEquals(listOf<String?>("tok-1", "tok-2"), List(2) { autorizacionDelCuerpo(enviado()) })
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
    }

    @Test fun `AUTORIZACION_NO_SIRVE con otra persona - la venta se queda con su llave y sale «Esta venta la empezó Ana…»`() = runBlocking {
        server.enqueue(responde(503, "{}")); server.enqueue(pinNoSirve()); server.enqueue(exito())
        val vm = conPin(); val llave = vm.llave; vm.cobrar()
        val guardada = store.delNegocio("a").single()
        entra("c000000000000000000000000b"); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error("Esta venta la empezó Ana López: que la retome con su sesión."), vm.estado.value)
        assertEquals(listOf(guardada), store.delNegocio("a"))
        assertEquals(llave, vm.llave)
        // Vuelve quien la empezó: sale con el mismo PIN.
        entra(persona); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
        assertEquals(setOf(guardada.cuerpo), List(3) { enviado() }.toSet())
        assertEquals(1, teclados.size)
    }

    @Test fun `permisos viejos (la tablet cree que puede) - va sin token y el 403 sin código muestra SIN_PERMISO_VENDER sin teclado, como develop`() = runBlocking {
        puedeVender = true
        server.enqueue(sinPermiso())
        val vm = conPin(); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error(TextosDeTarjetas.SIN_PERMISO_VENDER), vm.estado.value)
        assertTrue(teclados.isEmpty()); assertTrue(store.delNegocio("a").isEmpty())
        val peticion = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("El 403 tampoco abre el teclado genérico", "1", peticion.getHeader("X-Avoqado-Local-Error"))
        assertNull(autorizacionDelCuerpo(peticion.body.readUtf8()))
    }

    @Test fun `D14 a quien ya dieron de baja se le dice eso, y la venta se suelta igual que con cualquier 403`() = runBlocking {
        puedeVender = true
        server.enqueue(responde(403, """{"error":"Forbidden","message":"No access to this venue"}"""))
        val vm = conPin(); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error(ServerErrorText.SIN_ACCESO_A_LA_SUCURSAL), vm.estado.value)
        assertTrue(teclados.isEmpty()); assertTrue(store.delNegocio("a").isEmpty())
    }

    @Test fun `cambia el formulario después del PIN - llave nueva y PIN nuevo`() = runBlocking {
        val vm = conPin(); val primera = vm.llave
        fake.ok = false; vm.cobrar() // El gerente autorizó, pero el aparato no pudo guardar: el formulario se puede corregir.
        assertEquals(VenderTarjetaViewModel.Estado.Error(TextosDeTarjetas.NO_SE_PUDO_GUARDAR), vm.estado.value)
        fake.ok = true; vm.cambiar(form)
        val segunda = vm.llave
        server.enqueue(exito()); vm.cobrar()
        assertNotEquals(primera, segunda)
        assertEquals(listOf("tarjetas:vender:$primera:150000", "tarjetas:vender:$segunda:50000"), teclados.map { it.second })
        assertEquals("Vender tarjetas de regalo por $500.00", teclados.last().third)
        assertEquals("tok-2", autorizacionDelCuerpo(enviado()))
        assertEquals(1, server.requestCount)
    }

    @Test fun `entra otra persona con la petición en camino - no se pinta y los PIN se tiran`() = runBlocking {
        // También si es la misma persona que volvió a entrar, y si la petición era el reintento de una respuesta perdida.
        for (entrante in listOf("c000000000000000000000000b", persona)) for (perdidas in 0..1)
            for ((respuesta, folio) in listOf(exito() to "o", pinNoSirve() to null, responde(503, "{}") to null)) {
                val caso = "entra $entrante, $perdidas perdidas, ${respuesta.status}"
                fake.values["userId"] = persona; teclados.clear()
                var antes = perdidas; var enCamino = true
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when {
                        antes > 0 -> { antes--; responde(503, "{}") }
                        enCamino -> { enCamino = false; entra(entrante); respuesta }
                        else -> exito()
                    }
                }
                val vm = conPin(); repeat(perdidas + 1) { vm.cobrar() }
                assertEquals(caso, VenderTarjetaViewModel.Estado.Editando, vm.estado.value)
                val guardada = store.delNegocio("a").single()
                assertEquals("$caso: si entró, su folio no se pierde; si no, la resuelve el recuperador", folio, guardada.orderId)
                assertEquals(caso, "tok-1", autorizacionDelCuerpo(guardada.cuerpo))
                assertEquals(caso, 1, teclados.size)
                // Resuelta, el mismo formulario es otra venta: su PIN ya no está.
                assertTrue(store.quitar(vm.llave)); vm.cobrar()
                assertEquals(caso, 2, teclados.size)
                assertTrue(store.quitar(vm.llave))
            }
    }

    @Test fun `se cae la red entre el toque y el teclado - «Necesitas conexión para pedir autorización» sin abrir el teclado`() = runBlocking {
        for (bandera in listOf(conectado, alcanzable)) {
            val vm = conPin()
            alReclamar { bandera.value = false }
            vm.cobrar()
            assertEquals(VenderTarjetaViewModel.Estado.Error("Necesitas conexión para pedir autorización"), vm.estado.value)
            assertFalse("Al volver la red se puede tocar otra vez", vm.bloqueado)
            bandera.value = true
        }
        assertTrue(teclados.isEmpty()); assertTrue(store.delNegocio("a").isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test fun `mientras el gerente teclea el formulario y el segundo toque esperan, y si cancela vuelve a Editando`() = runBlocking {
        val abierto = CompletableDeferred<Unit>(); val cerrar = CompletableDeferred<Unit>()
        alTeclear = { abierto.complete(Unit); cerrar.await() }; autoriza = false
        val vm = conPin(); val llave = vm.llave
        val cobro = launch { vm.cobrar() }
        try {
            withTimeout(5_000) {
                abierto.await()
                assertEquals(VenderTarjetaViewModel.Estado.Autorizando, vm.estado.value)
                vm.cambiar(form); vm.cobrar()
            }
            assertEquals(dosTarjetas, vm.formulario.value); assertEquals(llave, vm.llave)
        } finally { cerrar.complete(Unit) }
        cobro.join()
        assertEquals(VenderTarjetaViewModel.Estado.Editando, vm.estado.value)
        assertFalse(vm.bloqueado)
        assertEquals("Un solo teclado", 1, teclados.size)
        assertTrue(store.delNegocio("a").isEmpty()); assertTrue(store.enVueloDeEsteProceso.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test fun `«Enviando» empieza cuando sale la petición, y con el teclado abierto tampoco se retoma otra venta guardada`() = runBlocking {
        val estados = java.util.Collections.synchronizedList(mutableListOf<VenderTarjetaViewModel.Estado>())
        assertTrue(store.guardar(pendiente()))
        val vm = conPin(); var retomada = true
        alTeclear = { estados += vm.estado.value; assertTrue(vm.bloqueado); retomada = vm.reanudar("k") }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse { estados += vm.estado.value; return exito() }
        }
        vm.cobrar()
        assertFalse(retomada)
        assertEquals(listOf(VenderTarjetaViewModel.Estado.Autorizando, VenderTarjetaViewModel.Estado.Enviando), estados)
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), vm.estado.value)
    }

    @Test fun `cambia la sucursal, la llave o la sesión mientras el gerente teclea - no sale ni se guarda nada`() = runBlocking {
        for (caso in listOf("sucursal", "llave", "sesión")) {
            val vm = conPin()
            alTeclear = {
                when (caso) {
                    "sucursal" -> fake.values["venueId"] = "b"
                    "llave" -> VenderTarjetaViewModel::class.java.getDeclaredField("llave").apply { isAccessible = true }.set(vm, "otra")
                    else -> entra("c000000000000000000000000b")
                }
            }
            vm.cobrar()
            assertEquals(caso, VenderTarjetaViewModel.Estado.Editando, vm.estado.value)
            fake.values["venueId"] = "a"; fake.values["userId"] = persona
            assertTrue(caso, store.delNegocio("a").isEmpty())
        }
        assertEquals(3, teclados.size)
        assertEquals(0, server.requestCount)
    }

    // Codex código 4e-3 r1 #3: el límite de peticiones frena ANTES de procesar: se queda la venta con su PIN, no sólo el PIN en memoria.
    @Test fun `un 429 del servidor conserva la venta guardada con su PIN, también si la app se reinicia`() = runBlocking {
        repeat(2) { server.enqueue(responde(429, """{"code":"RATE_LIMITED","message":"Espera un momento"}""")) }; server.enqueue(exito())
        val vm = conPin(); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error("Espera un momento"), vm.estado.value)
        vm.cobrar()
        // La app se cerró y volvió: otro ViewModel y otro almacén, sobre lo mismo guardado en el aparato.
        store = SolicitudesDeTarjetaStore(almacen)
        val otra = conPin(); assertTrue("La venta sigue guardada", otra.reanudar(vm.llave)); otra.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o"), otra.estado.value)
        val cuerpos = List(3) { enviado() }
        assertEquals("tok-1", autorizacionDelCuerpo(cuerpos.first()))
        assertEquals("Los tres envíos son idénticos", 1, cuerpos.toSet().size)
        assertEquals(1, teclados.size)
    }

    @Test fun `con el PIN apagado y sin permiso la venta sale sin PIN y el 403 se dice, como develop`() = runBlocking {
        // Le quitaron el permiso, o apagaron el PIN, con la pantalla de la venta ya abierta.
        pinPrendido.value = false
        server.enqueue(sinPermiso())
        val vm = conPin(); vm.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Error(TextosDeTarjetas.SIN_PERMISO_VENDER), vm.estado.value)
        assertTrue(teclados.isEmpty())
        assertNull(autorizacionDelCuerpo(enviado()))
    }
}
