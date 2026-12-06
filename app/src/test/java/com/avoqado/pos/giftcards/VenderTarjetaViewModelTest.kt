package com.avoqado.pos.giftcards

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.giftcards.presentation.VenderTarjetaViewModel
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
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

    /**
     * vc-r3-final #8: la caja con que la primera puerta dejó pasar la venta de tarjetas llega hasta el cobro: va en el estado `Cobro`
     * (la pantalla se la pasa a «Cobro de cuenta») y queda guardada en la solicitud, para que una venta reanudada cobre con la misma.
     */
    @Test fun `P1 la caja de la primera puerta llega al cobro y queda guardada para reanudar`() = runBlocking {
        val puerta = mockk<com.avoqado.pos.cashdrawer.data.PuertaDelCobro> {
            coEvery { revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(
                "caja-barra", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa,
            )
        }
        vm()
        server.enqueue(exito())
        val primera = VenderTarjetaViewModel(repoActual, store, almacen, red, puerta).also { it.alAbrir("a", ajustes); it.cambiar(form) }
        primera.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o", "caja-barra"), primera.estado.value)
        assertEquals("caja-barra", store.delNegocio("a").single().cajaDelCobro)

        // Reanudada desde «Ventas guardadas» (sin primera puerta): la caja guardada, no la de hoy.
        server.enqueue(s4("PENDING"))
        val reanudada = VenderTarjetaViewModel(repoActual, store, almacen, red, puerta).also { it.alAbrir("a", ajustes) }
        assertTrue(reanudada.reanudar(primera.llave))
        reanudada.cobrar()
        assertEquals(VenderTarjetaViewModel.Estado.Cobro("o", "caja-barra"), reanudada.estado.value)
    }

    /**
     * vc-r4 #3: la CAJERA vende una tarjeta de $500 en «Barra», deja la cuenta pendiente y el DUEÑO pasa el aparato a «Ninguna» → ella
     * la abre desde «Pedidos» y toca «Cobrar $500»: el cobro lleva la caja guardada de la venta, no la de hoy. Lo que llega por la
     * entrada (la venta de tarjetas en curso) manda; otra cuenta u otra sucursal no heredan nada.
     */
    @Test fun `P1 la venta de tarjetas reanudada desde Pedidos cobra con su caja guardada`() = runBlocking {
        val puerta = mockk<com.avoqado.pos.cashdrawer.data.PuertaDelCobro> {
            coEvery { revisar() } returns com.avoqado.pos.cashdrawer.data.PuertaDelCobro.Revision(
                "caja-barra", com.avoqado.pos.cashdrawer.domain.DecisionDeCaja.Pasa,
            )
        }
        vm()
        server.enqueue(exito())
        VenderTarjetaViewModel(repoActual, store, almacen, red, puerta).also { it.alAbrir("a", ajustes); it.cambiar(form) }.cobrar()

        val pedidos = com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel(
            mockk(), almacen, red, mockk(relaxed = true), store,
        )
        assertEquals("caja-barra", pedidos.cajaDelCobro("o", pasada = null))
        assertEquals("la que trae la entrada manda", "PRINCIPAL", pedidos.cajaDelCobro("o", pasada = "PRINCIPAL"))
        assertNull("otra cuenta no hereda nada", pedidos.cajaDelCobro("otra", pasada = null))
        fake.values["venueId"] = "b"
        assertNull("otra sucursal no hereda nada", pedidos.cajaDelCobro("o", pasada = null))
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

}
