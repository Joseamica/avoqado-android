package com.avoqado.pos.giftcards

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.giftcards.presentation.CuentaDeTarjetasViewModel
import com.avoqado.pos.orders.data.OrdersRepository
import com.avoqado.pos.orders.data.model.*
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import com.avoqado.pos.transactions.data.AssociatedRefundData
import com.avoqado.pos.transactions.data.DesenlaceDeReembolso
import com.avoqado.pos.transactions.data.PendingRefund
import com.avoqado.pos.transactions.data.RefundPendingStore
import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.EstadoDelReembolso
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.*
import org.junit.Assert.*

class CuentaDeTarjetasViewModelTest {
    @get:Rule val main = MainDispatcherRule()
    private var venue = "c123456789012345678901234"
    private var usuario = "c223456789012345678901234"
    private val order = "c323456789012345678901234"
    private var sesion = 1L
    private val online = MutableStateFlow(true)
    private val reach = MutableStateFlow(true)
    private val repo = mockk<GiftCardsRepository>()
    private val orders = mockk<OrdersRepository>()
    private val txs = mockk<TransactionRepository>()
    private val roles = mockk<RoleManager>(relaxed=true)
    private val storage = mockk<SecureStorage>(relaxed=true) {
        every { venueId } answers { venue }; every { userId } answers { usuario }; every { generacion } answers { sesion }
    }
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns online; every { isServerReachable } returns reach
    }
    // Permisos 4e-3 (hz:1c2e2347:D7): «PIN de gerente» nace apagado, como hoy; cada prueba del PIN lo prende con [conPin].
    private val pinPrendido = MutableStateFlow(false)
    private val teclados = mutableListOf<Triple<String,String?,String?>>()
    private var alTeclear: suspend () -> Unit = {}
    private var autoriza = true
    private val gerente = mockk<ManagerOverrideCoordinator> {
        coEvery { preauthorize(any(),any(),any()) } coAnswers { teclados += Triple(firstArg(),secondArg(),thirdArg());alTeclear();autoriza }
        every { tomarPreautorizado(any(),any()) } answers { "tok-${teclados.size}" }
    }
    private var guardado: PendingRefund? = null
    private val guardados = mockk<RefundPendingStore> {
        coEvery { deLaSucursal(any()) } answers { listOfNotNull(guardado) }
        coEvery { pendiente(any(),any(),any()) } answers { guardado }
        coEvery { guardar(any()) } answers { (guardado == null).also { guardado=firstArg() } }
        coEvery { borrar(any()) } answers { guardado=null }
    }
    private val reembolsos = mockk<RefundRepository>()
    private val vm = CuentaDeTarjetasViewModel(repo,orders,txs,storage,roles,red,reembolsos,mockk(relaxed=true),
        mockk<TpvSettingsRepository> { every { managerPinOverrideEnabled } returns pinPrendido },guardados,gerente)
    private var cancellation = Cancelacion(true)
    private val cancelada = Cancelacion(false,"ALREADY_CANCELLED","Esta venta de tarjetas ya se canceló.")
    /** Con la venta ya cancelada, los cobros que todavía no se devuelven: ninguno si otra caja terminó. */
    private var faltan = emptySet<String>()
    /** Permisos 4e-3: en curso, el SERVIDOR siempre dice desde cuándo; «Liberar» sin esa fecha no se ofrece. */
    private val enCurso = Cancelacion(false,"IN_PROGRESS",desde="2026-12-21T10:00:00.000Z")
    private var cuantos = 2
    private var folio = "ORD-7"
    /** Lo que salió al SERVIDOR: la llave de la ventana, el PIN con su sello y, al liberar, la cancelación que se revisó. */
    private data class Envio(val op: String, val token: String?, val sello: Long?, val desde: String? = null)
    private val envios = mutableListOf<Envio>()
    private var alCancelar: suspend () -> Respuesta<List<String>> = { cancellation=enCurso;Respuesta.Ok(listOf("tarjeta")) }
    private var alLiberar: suspend () -> Respuesta<Unit> = { cancellation=Cancelacion(true);Respuesta.Ok(Unit) }
    private var lecturas = 0
    private var alLeer: suspend () -> Respuesta<CuentaDeTarjetas>? = { null }
    private fun cuenta(id: String = order) = CuentaDeTarjetas(id,folio,1000.02,"PAID","COMPLETED",sobres=(1..cuantos).map {
        SobreDeLaCuenta("c42345678901234567890123$it","JKMN",500.01,500.01,"ACTIVE",deliveryChannel="WHATSAPP",usada=false,puedeReenviar=true,puedeCambiarDestino=true,puedeRevelar=true)
    },cancel=cancellation)
    @Before fun setup() {
        every { roles.canReadGiftCards } returns true
        every { roles.canManageGiftCards } returns true
        coEvery { repo.cuenta(any(),any()) } coAnswers { lecturas++;alLeer() ?: Respuesta.Ok(cuenta(secondArg())) }
        coEvery { repo.cancelarVenta(any(),any(),any(),any(),any()) } coAnswers { envios += Envio(arg(2),arg(3),arg(4));alCancelar() }
        coEvery { repo.liberarCancelacion(any(),any(),any(),any(),any(),any()) } coAnswers { envios += Envio(arg(2),arg(4),arg(5),arg(3));alLiberar() }
        coEvery { orders.fetchOrderDetail(any()) } answers { OrderDetail(firstArg(),payments=listOf(OrderPaymentInfo("p1",status="COMPLETED"),OrderPaymentInfo("p2",status="PENDING"),OrderPaymentInfo("p3",status="COMPLETED"))) }
        coEvery { txs.fetchTransactionDetail(any()) } answers {
            Transaction(firstArg(),method="CASH",remainingRefundable=if (cancellation.reason == "ALREADY_CANCELLED" && firstArg<String>() !in faltan) 0.0 else 500.01)
        }
    }
    @After fun close() { vm.cerrar();vm.viewModelScope.cancel();ReembolsoEnPantalla.estado.value=null }

    /** hz:801a9cf9:D2 (Codex r8 #2, #3 y #6): iba por un camino aparte que no guardaba nada y podía decir «no se hizo» de uno en duda. */
    @Test fun `el reembolso sin respuesta se queda guardado, no deja hacer otro y Confirmar estado manda lo mismo con la sesión de quien toca`() = runBlocking {
        suspend fun listo() = ReembolsoEnPantalla.leido(ReembolsoEnPantalla.estado.value as EstadoDelReembolso.Termino).join()
        cancellation=enCurso;vm.abrir(order).join()
        assertEquals(listOf("p1","p3"),vm.pagosPorDevolver.value.map{it.id});assertNull(vm.sinConfirmar.value)
        coEvery { reembolsos.enviarCuerpo(any(),any(),any()) } returns Result.failure(java.io.IOException("se perdió"))
        assertTrue(vm.enviarReembolso(PendingRefund(venue,"p1","{}","llave-1",importeCents=50001)).await() is DesenlaceDeReembolso.Pendiente)
        assertEquals("Reembolso sin confirmar",(ReembolsoEnPantalla.estado.value as EstadoDelReembolso.Termino).titulo)
        listo();vm.refrescar().join()
        assertEquals("es de esta venta aunque el SERVIDOR no mande su cuenta",order,vm.sinConfirmar.value?.orderId)
        assertTrue(vm.pagosPorDevolver.value.isEmpty())

        online.value=false;assertNull("sin red no sale",vm.confirmarReembolso());online.value=true
        sesion=2
        coEvery { reembolsos.enviarCuerpo(any(),any(),any()) } returns Result.success(AssociatedRefundData("r",500.01,0.0,"COMPLETED"))
        vm.confirmarReembolso()!!.join()
        assertEquals("Se confirmó el reembolso",(ReembolsoEnPantalla.estado.value as EstadoDelReembolso.Termino).titulo)
        assertNull("ya se sabe cómo quedó",vm.sinConfirmar.value);assertNotNull("pero nadie lo ha leído",guardado)
        listo();assertNull(guardado)
        coVerifyOrder { reembolsos.enviarCuerpo("p1","{}",1L);reembolsos.enviarCuerpo("p1","{}",2L) }
        assertNull(vm.confirmarReembolso())
    }

    /** Codex r10 #3: con esta pantalla abierta alguien supo que no se hizo; confirmarlo desde aquí lo habría hecho por primera vez. */
    @Test fun `confirmar uno que ya se supo no manda nada y la cuenta sigue con lo que falta`() = runBlocking {
        cancellation=enCurso
        guardado=PendingRefund(venue,"p1","{}","llave-1",importeCents=50001,orderId=order)
        vm.abrir(order).join();assertNotNull(vm.sinConfirmar.value)
        guardado=null
        vm.confirmarReembolso()!!.join()
        assertEquals("Ya no hay nada por confirmar",(ReembolsoEnPantalla.estado.value as EstadoDelReembolso.Termino).titulo)
        assertNull(vm.sinConfirmar.value);assertEquals(listOf("p1","p3"),vm.pagosPorDevolver.value.map{it.id})
        coVerify(exactly=0) { reembolsos.enviarCuerpo(any(),any(),any()) }
    }
    @Test fun permisoYAllowedGobiernanCancelarYElMessageEsLiteral() = runBlocking {
        vm.abrir(order).join(); assertTrue(vm.puedeCancelar)
        every { roles.canManageGiftCards } returns false; assertFalse(vm.puedeCancelar)
        vm.abrirDialogo();vm.confirmarCancelacion()?.join();coVerify(exactly=0){repo.cancelarVenta(any(),any(),any())}
        every { roles.canManageGiftCards } returns true
        cancellation=Cancelacion(false,"ALREADY_USED","Texto literal de cancel.message")
        vm.refrescar().join();assertFalse(vm.puedeCancelar);assertEquals("Texto literal de cancel.message",vm.aviso.value)
    }
    @Test fun confirmacionSumaCentavosYUsaOrderNumberYSingular() = runBlocking {
        vm.abrir(order).join();assertEquals("Venta #ORD-7: se cancelan juntas sus 2 tarjetas ($1,000.02)",vm.confirmacion)
        cuantos=1;vm.refrescar().join();assertEquals("Venta #ORD-7: se cancela su tarjeta ($500.01)",vm.confirmacion)
    }
    @Test fun cancelarCargaSoloCompletedYDiceDevolverCompleto() = runBlocking {
        vm.abrir(order).join();vm.abrirDialogo();vm.confirmarCancelacion()?.join()
        assertEquals("Ahora reembolsa completo cada cobro de esta venta.",vm.aviso.value)
        assertEquals(listOf("p1","p3"),vm.pagosPorDevolver.value.map{it.id})
        coVerify(exactly=0){txs.fetchTransactionDetail("p2")}
    }
    @Test fun mismaLlaveEnReintentoYUnaNuevaPorDialogo() = runBlocking {
        val llaves=mutableListOf<String>()
        coEvery { repo.cancelarVenta(any(),any(),capture(llaves)) } returns Respuesta.SinRespuesta
        vm.abrir(order).join();vm.abrirDialogo();vm.confirmarCancelacion()?.join();vm.confirmarCancelacion()?.join()
        assertEquals(2,llaves.size);assertEquals(llaves[0],llaves[1])
        vm.cerrarDialogo();vm.abrirDialogo();vm.confirmarCancelacion()?.join()
        assertEquals(3,llaves.size);assertNotEquals(llaves[0],llaves[2])
        assertTrue(vm.pagosPorDevolver.value.isEmpty());assertNull(vm.exito.value)
    }
    @Test fun dobleToqueNoDuplicaCancelacion() = runBlocking {
        val entra=CompletableDeferred<Unit>();val fin=CompletableDeferred<Unit>()
        coEvery { repo.cancelarVenta(any(),any(),any()) } coAnswers { entra.complete(Unit);fin.await();Respuesta.Ok(listOf("t")) }
        vm.abrir(order).join();vm.abrirDialogo();val uno=vm.confirmarCancelacion()
        try { assertTrue("La operacion debe empezar antes de probar su suspension",entra.isCompleted); vm.confirmarCancelacion()?.join();coVerify(exactly=1){repo.cancelarVenta(any(),any(),any())} }
        finally {fin.complete(Unit);uno?.join()}
    }
    @Test fun rechazosDeCancelacionConservanElMessage() = runBlocking {
        for (code in listOf("GIFT_CARD_SALE_REFUND_MUST_BE_FULL","GIFT_CARD_ALREADY_USED","GIFT_CARD_CANCEL_WINDOW_CLOSED")) {
            coEvery { repo.cancelarVenta(any(),any(),any()) } returns Respuesta.Rechazo(FalloDeTarjeta(409,code,"Mensaje de $code",null,null))
            vm.abrir(order).join();vm.abrirDialogo();vm.confirmarCancelacion()?.join()
            assertEquals("Mensaje de $code",vm.aviso.value);assertTrue(vm.pagosPorDevolver.value.isEmpty());vm.cerrarDialogo()
        }
    }
    @Test fun liberarSoloEnCursoConPermisoYConfirmacionExplicita() = runBlocking {
        cancellation=enCurso;vm.abrir(order).join();assertTrue(vm.puedeLiberar)
        vm.abrirDialogo(liberar=true);vm.liberar(false)?.join();coVerify(exactly=0){repo.liberarCancelacion(any(),any(),any(),any())}
        vm.liberar(true)?.join();coVerify(exactly=1){repo.liberarCancelacion(venue,order,any(),any())}
        cancellation=Cancelacion(false,"ALREADY_USED");vm.refrescar().join();assertFalse(vm.puedeLiberar)
        every { roles.canManageGiftCards } returns false;cancellation=enCurso;vm.refrescar().join();assertFalse(vm.puedeLiberar)
    }
    @Test fun bloqueadaAlLiberarNoAnunciaExito() = runBlocking {
        cancellation=enCurso;vm.abrir(order).join();vm.abrirDialogo(liberar=true)
        coEvery { repo.liberarCancelacion(any(),any(),any(),any()) } returns Respuesta.Rechazo(FalloDeTarjeta(409,"GIFT_CARD_BLOCKED","Bloqueada por otro motivo",null,null))
        vm.liberar(true)?.join();assertEquals("Bloqueada por otro motivo",vm.aviso.value);assertNull(vm.exito.value)
    }
    @Test fun sinRedCeroPeticionesYMensajeCanonico() = runBlocking {
        vm.abrir(order).join();clearMocks(repo,answers=false);online.value=false
        vm.abrirDialogo();vm.confirmarCancelacion()?.join();vm.refrescar().join()
        assertEquals(TextosDeTarjetas.SIN_RED,vm.aviso.value);coVerify(exactly=0){repo.cancelarVenta(any(),any(),any())};coVerify(exactly=0){repo.cuenta(any(),any())}
        online.value=true;cancellation=enCurso;vm.refrescar().join();clearMocks(repo,answers=false);reach.value=false
        vm.abrirDialogo(liberar=true);vm.liberar(true)?.join();assertEquals(TextosDeTarjetas.SIN_RED,vm.aviso.value);coVerify(exactly=0){repo.liberarCancelacion(any(),any(),any(),any())}
    }
    @Test fun detalleFaltanteNoOmiteUnCobroNiOfreceDevolverUnaParte() = runBlocking {
        coEvery { txs.fetchTransactionDetail("p3") } returns null
        vm.abrir(order).join();vm.abrirDialogo();vm.confirmarCancelacion()?.join()
        assertTrue(vm.pagosPorDevolver.value.isEmpty());assertNotNull(vm.aviso.value);assertNull(vm.exito.value)
    }
    @Test fun respuestaTardiaDeAtrasAbrirBNoPublicaPagosNiMensajeEnB() = runBlocking {
        val entra=CompletableDeferred<Unit>();val fin=CompletableDeferred<Unit>()
        coEvery { repo.cancelarVenta(any(),order,any()) } coAnswers {entra.complete(Unit);withContext(NonCancellable){fin.await()};Respuesta.Ok(listOf("t"))}
        vm.abrir(order).join();vm.abrirDialogo();val uno=vm.confirmarCancelacion()
        try { assertTrue("La operacion debe empezar antes de probar su suspension",entra.isCompleted);
            vm.abrir("c523456789012345678901234").join();fin.complete(Unit);uno?.join()
            assertEquals("c523456789012345678901234",vm.cuenta.value?.orderId);assertTrue(vm.pagosPorDevolver.value.isEmpty());assertNull(vm.aviso.value)
        } finally {fin.complete(Unit);uno?.join()}
    }
    @Test fun cambiarUsuarioDuranteLecturaNoPublicaCuentaAjena() = runBlocking {
        val entra=CompletableDeferred<Unit>();val fin=CompletableDeferred<Unit>()
        coEvery { repo.cuenta(any(),any()) } coAnswers {entra.complete(Unit);fin.await();Respuesta.Ok(cuenta())}
        val uno=vm.abrir(order);try { assertTrue("La operacion debe empezar antes de probar su suspension",entra.isCompleted);usuario="c623456789012345678901234";fin.complete(Unit);uno.join()
            assertNull(vm.cuenta.value);assertFalse(vm.puedeCancelar)
        } finally {fin.complete(Unit);uno.join()}
    }

    @Test fun clienteDeGerenteConservaPinYConfirmacionNoDevuelto() = runBlocking {
        every { storage.leerAjustesDeTarjetas(any()) } returns null
        val server=okhttp3.mockwebserver.MockWebServer();server.start()
        val previa=System.getProperty("avoqado.test.baseUrl")
        System.setProperty("avoqado.test.baseUrl",server.url("/api/v1").toString())
        try {
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"success":true,"data":{"giftCardIds":["t"]}}"""))
            server.enqueue(okhttp3.mockwebserver.MockResponse().setBody("""{"success":true,"data":{"released":true}}"""))
            val real=GiftCardsRepository(okhttp3.OkHttpClient(),storage)
            assertTrue(real.cancelarVenta(venue,order,"cancela-an7") is Respuesta.Ok)
            assertTrue(real.liberarCancelacion(venue,order,"libera-an7") is Respuesta.Ok)
            val cancelar=server.takeRequest();val liberar=server.takeRequest()
            assertTrue(cancelar.path!!.endsWith("/cancel-sale"));assertTrue(liberar.path!!.endsWith("/release-cancel"))
            for(r in listOf(cancelar,liberar)) {
                assertNull(r.getHeader(com.avoqado.pos.core.data.network.ForbiddenInterceptor.LOCAL_ERROR_HEADER))
                assertNull(r.getHeader(com.avoqado.pos.core.data.network.ForbiddenInterceptor.FAIL_FAST_HEADER))
            }
            assertEquals(0,real.clienteDeGerente.callTimeoutMillis)
            assertEquals("""{"operationKey":"libera-an7","confirmacionNoDevuelto":true}""",liberar.body.readUtf8())
        } finally {
            if(previa==null) System.clearProperty("avoqado.test.baseUrl") else System.setProperty("avoqado.test.baseUrl",previa)
            server.shutdown()
        }
    }

    @Test fun liberarReintentaConLaMismaLlaveSinInventarExito() = runBlocking {
        val llaves=mutableListOf<String>();cancellation=enCurso
        coEvery { repo.liberarCancelacion(any(),any(),capture(llaves),any()) } returns Respuesta.SinRespuesta
        vm.abrir(order).join();vm.abrirDialogo(liberar=true);vm.liberar(true)?.join();vm.liberar(true)?.join()
        assertEquals(2,llaves.size);assertEquals(llaves[0],llaves[1]);assertNull(vm.exito.value)
    }
    @Test fun cancelacionYaEnCursoSeRetomaDesdeSusPagosSinOtroCancelSale() = runBlocking {
        cancellation=enCurso;vm.abrir(order).join()
        assertEquals(listOf("p1","p3"),vm.pagosPorDevolver.value.map{it.id});assertEquals(TextosDeTarjetas.DEVUELVE_COMPLETO,vm.aviso.value)
        coVerify(exactly=0){repo.cancelarVenta(any(),any(),any())}
    }
    /** hz:801a9cf9:D2: con el PRIMER reembolso el SERVIDOR ya la da por cancelada. El otro cobro dejaba de ofrecerse y nadie decía que faltaba. */
    @Test fun `pagada en dos cobros - ya cancelada, sigue ofreciendo el que falta, y sin nada que falte sólo dice que se canceló`() = runBlocking {
        fun ofrecidos()=vm.pagosPorDevolver.value.map{it.id}
        cancellation=enCurso;vm.abrir(order).join();assertEquals(listOf("p1","p3"),ofrecidos())
        cancellation=cancelada;faltan=setOf("p3");vm.refrescar().join()
        assertEquals(listOf("p3"),ofrecidos());assertEquals(TextosDeTarjetas.FALTA_DEVOLVER,vm.aviso.value)
        assertFalse("ya no hay cancelación que liberar",vm.muestraLiberar);assertFalse(vm.muestraCancelar)
        guardado=PendingRefund(venue,"p3","{}","llave-3",importeCents=50001,orderId=order);vm.refrescar().join()
        assertTrue("con ése sin confirmar no se ofrece otra vez",ofrecidos().isEmpty())
        guardado=null;faltan=emptySet();vm.refrescar().join()
        assertTrue(ofrecidos().isEmpty());assertEquals(cancelada.message,vm.aviso.value)
    }
    /** Codex r15: el «no» de la ventana tapaba que falta un cobro, o que no se pudo saber. */
    @Test fun `otra caja ya la canceló y falta un cobro - el 409 de esta ventana no lo tapa`() = runBlocking {
        for (noSePudoSaber in listOf(false,true)) {
            if (noSePudoSaber) coEvery { txs.fetchTransactionDetail("p3") } returns null
            cancellation=Cancelacion(true);faltan=setOf("p3");vm.abrir(order).join();vm.abrirDialogo()
            alCancelar={ cancellation=cancelada;rechazo(409,"GIFT_CARD_SALE_ALREADY_CANCELLED",cancelada.message) }
            vm.confirmarCancelacion()!!.join()
            assertTrue(vm.ventanaTerminada)
            assertEquals(if (noSePudoSaber) "No se pudieron consultar todos los cobros. Reintenta antes de reembolsar." else TextosDeTarjetas.FALTA_DEVOLVER,vm.aviso.value)
            assertEquals(if (noSePudoSaber) emptyList<String>() else listOf("p3"),vm.pagosPorDevolver.value.map{it.id})
            vm.cerrarDialogo()
        }
    }
    @Test fun sinPermisoDeLeerNoConsultaCuentaNiPermiteDinero() = runBlocking {
        every { roles.canReadGiftCards } returns false;vm.abrir(order).join()
        assertEquals(TextosDeTarjetas.SIN_PERMISO_CONSULTAR,vm.aviso.value)
        assertFalse(vm.puedeCancelar);assertFalse(vm.puedeLiberar);coVerify(exactly=0){repo.cuenta(any(),any())}
    }
    @Test fun permisoDenegadoPorRutaDeGerenteNoDuplicaElAvisoGlobal() = runBlocking {
        coEvery { repo.cancelarVenta(any(),any(),any()) } returns Respuesta.Rechazo(FalloDeTarjeta(403,null,"Permission giftCards:manage required",null,null))
        vm.abrir(order).join();vm.abrirDialogo();vm.confirmarCancelacion()?.join()
        assertNull(vm.aviso.value);assertFalse(vm.ventanaTerminada);assertTrue(vm.pagosPorDevolver.value.isEmpty())
    }

    @Test fun cancelacionConfirmadaTrasCaerLaRedNoConsultaCobros() = runBlocking {
        val respuesta = CompletableDeferred<Respuesta<List<String>>>()
        coEvery { repo.cancelarVenta(any(),any(),any()) } coAnswers { respuesta.await() }
        vm.abrir(order).join();vm.abrirDialogo()
        val operacion=vm.confirmarCancelacion()
        try {
            assertNotNull(operacion)
            online.value=false
            respuesta.complete(Respuesta.Ok(listOf("tarjeta")));operacion?.join()
            coVerify(exactly=0){orders.fetchOrderDetail(any())}
            coVerify(exactly=0){txs.fetchTransactionDetail(any())}
            assertTrue(vm.ventanaTerminada);assertTrue(vm.muestraLiberar)
            assertEquals(TextosDeTarjetas.SIN_RED,vm.aviso.value)
            assertTrue(vm.pagosPorDevolver.value.isEmpty())
        } finally { respuesta.complete(Respuesta.SinRespuesta);operacion?.join() }
    }

    @Test fun lecturaEnCursoTrasCaerLaRedNoConsultaDetalle() = runBlocking {
        cancellation=enCurso
        val respuesta=CompletableDeferred<Respuesta<CuentaDeTarjetas>>()
        coEvery { repo.cuenta(any(),any()) } coAnswers { respuesta.await() }
        val lectura=vm.abrir(order)
        try {
            online.value=false
            respuesta.complete(Respuesta.Ok(cuenta()));lectura.join()
            coVerify(exactly=0){orders.fetchOrderDetail(any())}
            coVerify(exactly=0){txs.fetchTransactionDetail(any())}
            assertTrue(vm.muestraLiberar)
            assertEquals(TextosDeTarjetas.SIN_RED,vm.aviso.value)
            assertTrue(vm.pagosPorDevolver.value.isEmpty())
        } finally { respuesta.complete(Respuesta.SinRespuesta);lectura.join() }
    }

    @Test fun alVolverLaRedRefrescarPreparaLosCobrosUnaSolaVez() = runBlocking {
        cancellation=enCurso
        coEvery { repo.cuenta(any(),any()) } coAnswers { online.value=false;Respuesta.Ok(cuenta()) }
        vm.abrir(order).join()
        coVerify(exactly=0){orders.fetchOrderDetail(any())}
        coEvery { repo.cuenta(any(),any()) } answers { Respuesta.Ok(cuenta(secondArg())) }
        online.value=true;vm.refrescar().join()
        coVerify(exactly=1){orders.fetchOrderDetail(order)}
        coVerify(exactly=1){txs.fetchTransactionDetail("p1")}
        coVerify(exactly=1){txs.fetchTransactionDetail("p3")}
        coVerify(exactly=0){txs.fetchTransactionDetail("p2")}
        assertEquals(listOf("p1","p3"),vm.pagosPorDevolver.value.map{it.id})
        assertEquals(TextosDeTarjetas.DEVUELVE_COMPLETO,vm.aviso.value)
    }

    /** [conflicto]: en vez de liberarse, el SERVIDOR contesta que otra caja ya la resolvió y empezó otra. */
    private fun liberacionConCaidaDeRed(sinServidor: Boolean, conflicto: Boolean = false) = runBlocking {
        cancellation=enCurso;vm.abrir(order).join();vm.abrirDialogo(liberar=true)
        clearMocks(repo,orders,txs,answers=false)
        val respuesta=CompletableDeferred<Respuesta<Unit>>()
        coEvery { repo.liberarCancelacion(any(),any(),any(),any()) } coAnswers { respuesta.await() }
        val operacion=vm.liberar(true)
        try {
            assertNotNull(operacion)
            coVerify(exactly=1){repo.liberarCancelacion(venue,order,any(),any())}
            vm.liberar(true)?.join()
            coVerify(exactly=1){repo.liberarCancelacion(any(),any(),any(),any())}
            if(sinServidor) reach.value=false else online.value=false
            respuesta.complete(if (conflicto) rechazo(409,"GIFT_CARD_CANCEL_CHANGED",cambio) else Respuesta.Ok(Unit));operacion?.join()
            coVerify(exactly=0){repo.cuenta(any(),any())}
            coVerify(exactly=0){orders.fetchOrderDetail(any())}
            coVerify(exactly=0){txs.fetchTransactionDetail(any())}
            cancellation=if (conflicto) enCurso.copy(desde=otraFecha) else Cancelacion(true);online.value=true;reach.value=true
            // Volvió la conexión y nadie ha releído: no se ofrece devolver nada ni liberar otra vez.
            assertEquals(if (conflicto) cambio else TextosDeTarjetas.SIN_RED,vm.aviso.value)
            assertTrue(vm.pagosPorDevolver.value.isEmpty());assertFalse(vm.ocupado.value)
            assertNull("Esa cancelación ya se resolvió: su fecha se olvidó",vm.cuenta.value?.cancel?.desde)
            vm.cerrarDialogo();vm.abrirDialogo(liberar=true);assertNull(vm.liberar(true))
            coVerify(exactly=1){repo.liberarCancelacion(any(),any(),any(),any())}
            vm.refrescar().join()
            coVerify(exactly=1){repo.cuenta(venue,order)}
            if (conflicto) { assertEquals(otraFecha,vm.cuenta.value?.cancel?.desde);assertEquals(listOf("p1","p3"),porDevolver()) }
            else { assertNull(vm.aviso.value);assertTrue(vm.puedeCancelar) }
        } finally {respuesta.complete(Respuesta.SinRespuesta);operacion?.join()}
    }
    @Test fun liberarConfirmadoSinRedNoIniciaOtraCuentaYRecuperaUnaVez() = liberacionConCaidaDeRed(false)
    @Test fun liberarConfirmadoSinServidorNoIniciaOtraCuentaYRecuperaUnaVez() = liberacionConCaidaDeRed(true)
    @Test fun cancelacionQueCambioSinRedNoOfreceDevolverHastaReleer() = liberacionConCaidaDeRed(false,conflicto=true)
    @Test fun cancelacionQueCambioSinServidorNoOfreceDevolverHastaReleer() = liberacionConCaidaDeRed(true,conflicto=true)

    @Test fun caerLaRedDuranteDetalleNoIniciaTransacciones() = runBlocking {
        cancellation=enCurso
        val respuesta=CompletableDeferred<OrderDetail?>()
        coEvery { orders.fetchOrderDetail(any()) } coAnswers { respuesta.await() }
        val lectura=vm.abrir(order)
        try {
            coVerify(exactly=1){orders.fetchOrderDetail(order)}
            online.value=false
            respuesta.complete(OrderDetail(order,payments=listOf(OrderPaymentInfo("p1",status="COMPLETED"))));lectura.join()
            coVerify(exactly=0){txs.fetchTransactionDetail(any())}
            assertTrue(vm.pagosPorDevolver.value.isEmpty());assertEquals(TextosDeTarjetas.SIN_RED,vm.aviso.value)
        } finally {respuesta.complete(null);lectura.join()}
    }
    @Test fun caerLaRedDuranteUnCobroNoIniciaElSiguienteNiPublicaListaParcial() = runBlocking {
        cancellation=enCurso
        val respuesta=CompletableDeferred<Transaction?>()
        coEvery { txs.fetchTransactionDetail("p1") } coAnswers { respuesta.await() }
        val lectura=vm.abrir(order)
        try {
            coVerify(exactly=1){txs.fetchTransactionDetail("p1")}
            reach.value=false;respuesta.complete(Transaction("p1",method="CASH",remainingRefundable=500.01));lectura.join()
            coVerify(exactly=0){txs.fetchTransactionDetail("p3")}
            assertTrue(vm.pagosPorDevolver.value.isEmpty());assertEquals(TextosDeTarjetas.SIN_RED,vm.aviso.value)
            reach.value=true;clearMocks(repo,orders,txs,answers=false);vm.refrescar().join()
            coVerify(exactly=1){repo.cuenta(venue,order)}
            coVerify(exactly=1){orders.fetchOrderDetail(order)}
            coVerify(exactly=1){txs.fetchTransactionDetail("p1")}
            coVerify(exactly=1){txs.fetchTransactionDetail("p3")}
            assertEquals(listOf("p1","p3"),vm.pagosPorDevolver.value.map{it.id})
        } finally {respuesta.complete(null);lectura.join()}
    }

    // Permisos 4e-3 (hz:1c2e2347:D7): sin `giftCards:manage`, el PIN del gerente autoriza SÓLO la operación de esa ventana.
    private val otraFecha = "2026-12-21T11:30:00.000Z"
    private val cambio = "Esta cancelación cambió mientras la revisabas. Vuelve a abrir la venta para ver su estado."
    private val ambas = listOf(false,true)
    private fun rechazo(http: Int, code: String?, message: String?) = Respuesta.Rechazo(FalloDeTarjeta(http,code,message,null,null))
    private fun conPin() { every { roles.canManageGiftCards } returns false;pinPrendido.value=true }
    private fun conPermiso() { every { roles.canManageGiftCards } returns true;pinPrendido.value=true }
    /** Abre la venta desde cero (ya en curso si se va a liberar) y su ventana. */
    private suspend fun abrirVentana(liberar: Boolean) {
        vm.cerrar();teclados.clear();envios.clear();lecturas=0;alLeer={null}
        cancellation=if (liberar) enCurso else Cancelacion(true)
        vm.abrir(order).join();vm.abrirDialogo(liberar)
    }
    private suspend fun tocar(liberar: Boolean) { (if (liberar) vm.liberar(true) else vm.confirmarCancelacion())?.join() }
    /** El SERVIDOR contesta lo mismo, se cancele o se libere. */
    private fun contesta(r: Respuesta<Nothing>) { alCancelar={r};alLiberar={r} }
    private fun porDevolver() = vm.pagosPorDevolver.value.map { it.id }

    // Codex código 4e-3 r2 #1 y #2: la página sólo ofrece lo que acaba de leer.
    /** Las formas en que una relectura no se puede hacer, con lo que dice entonces la página: sin decir nada no hay «Volver a consultar». */
    private val relecturasQueFallan = listOf<Pair<() -> Unit,String>>(
        { alLeer={Respuesta.SinRespuesta} } to "No se pudo consultar la cuenta. Reintenta.",
        { alLeer={rechazo(403,"OTRO","No puedes ver esta venta.")} } to "No puedes ver esta venta.",
        { alLeer={rechazo(404,null,null)} } to "No se pudo consultar la cuenta. Reintenta.",
        { online.value=false } to TextosDeTarjetas.SIN_RED)
    /** No se pudo releer: nada de lo de antes se ofrece ni sale, la página dice [aviso] y, al volver a consultar, ofrece lo que diga la cuenta. */
    private suspend fun nadaHastaVolverAConsultar(caso: String, aviso: String) {
        assertEquals(caso,aviso,vm.aviso.value);assertFalse(caso,vm.ocupado.value)
        assertFalse(caso,vm.muestraCancelar);assertNull("$caso: «Liberar» apagado",vm.cuenta.value?.cancel?.desde);assertTrue(caso,porDevolver().isEmpty())
        online.value=true;alLeer={null}
        val salieron=envios.size
        for (liberar in ambas) { vm.abrirDialogo(liberar);tocar(liberar) }
        assertEquals("$caso: nada sale",salieron,envios.size)
        for (dice in listOf(enCurso,Cancelacion(true))) {
            cancellation=dice;vm.refrescar().join()
            assertEquals(caso,dice,vm.cuenta.value?.cancel);assertEquals(caso,dice.allowed,vm.muestraCancelar)
            assertEquals(caso,if (dice.allowed) emptyList<String>() else listOf("p1","p3"),porDevolver())
        }
    }

    @Test fun `sin giftCards manage y PIN prendido - muestra «Cancelar venta» y, ya en curso, «Liberar» con los pagos por devolver cargados`() = runBlocking {
        conPin();vm.abrir(order).join()
        assertTrue(vm.muestraCancelar);assertFalse(vm.muestraLiberar);assertFalse("Sigue sin tener el permiso",vm.puedeCancelar)
        cancellation=enCurso;vm.refrescar().join()
        assertTrue(vm.muestraLiberar);assertFalse(vm.muestraCancelar);assertFalse("Sigue sin tener el permiso",vm.puedeLiberar)
        assertEquals(listOf("p1","p3"),porDevolver());assertEquals(TextosDeTarjetas.DEVUELVE_COMPLETO,vm.aviso.value)
        every { roles.canReadGiftCards } returns false
        assertFalse("Sin poder ver la venta, tampoco con PIN",vm.muestraLiberar)
    }

    @Test fun `PIN apagado sin permiso - ni «Cancelar venta» ni «Liberar», como develop`() = runBlocking {
        every { roles.canManageGiftCards } returns false
        for (liberar in ambas) {
            abrirVentana(liberar);tocar(liberar)
            assertFalse(vm.muestraCancelar);assertFalse(vm.muestraLiberar);assertNull(vm.aviso.value)
            assertTrue(envios.isEmpty());assertTrue(teclados.isEmpty());assertTrue(porDevolver().isEmpty())
        }
        coVerify(exactly=0){orders.fetchOrderDetail(any())}
    }

    @Test fun `cancelar con PIN manda el token atado a la operationKey de la ventana`() = runBlocking {
        conPin();abrirVentana(liberar=false);tocar(liberar=false)
        val op=envios.single().op
        assertTrue("La forma que el SERVIDOR pide con PIN: $op",Regex("[A-Za-z0-9_-]{8,64}").matches(op))
        assertEquals(listOf(Triple("giftCards:manage","tarjetas:cancelar-venta:$order:$op","Cancelar la venta de tarjetas de regalo #ORD-7")),teclados)
        assertEquals(Envio(op,"tok-1",sesion),envios.single())
        assertTrue(vm.ventanaTerminada);assertEquals(enCurso,vm.cuenta.value?.cancel);assertEquals(listOf("p1","p3"),porDevolver())
    }

    @Test fun `sin respuesta - el reintento en la misma ventana no pide otro PIN`() = runBlocking {
        conPin()
        for ((liberar,texto) in listOf(false to "No se pudo comprobar la cancelación. Reintenta con esta misma ventana.",
            true to "No se pudo comprobar la liberación. Reintenta con esta misma ventana.")) {
            contesta(Respuesta.SinRespuesta);abrirVentana(liberar);tocar(liberar)
            assertEquals(texto,vm.avisoDeVentana.value);assertFalse("La ventana se queda para reintentar",vm.ventanaTerminada)
            tocar(liberar);assertEquals("En la misma ventana no se relee",1,lecturas)
            alCancelar={cancellation=enCurso;Respuesta.Ok(listOf("tarjeta"))};alLiberar={cancellation=Cancelacion(true);Respuesta.Ok(Unit)}
            tocar(liberar)
            assertEquals("Un solo teclado",1,teclados.size)
            assertEquals(3,envios.size);assertEquals("Misma llave y mismo PIN",1,envios.toSet().size);assertEquals("tok-1",envios.first().token)
            assertTrue(vm.ventanaTerminada);assertNull("Ya se sabe que se hizo: cerrarla no relee otra vez",vm.cerrarDialogo());assertEquals(2,lecturas)
        }
    }

    @Test fun `liberar con PIN - llave de liberar, el teclado dice la confirmación («Liberar la venta #1234 · Comprobé…») y manda cancelacionDesde`() = runBlocking {
        folio="1234";conPin();abrirVentana(liberar=true);tocar(liberar=true)
        val op=envios.single().op
        assertEquals(listOf(Triple("giftCards:manage","tarjetas:liberar-cancelacion:$order:$op",
            "Liberar la venta #1234 · Comprobé que el reembolso NO se hizo. Las tarjetas volverán a estar disponibles")),teclados)
        assertEquals(Envio(op,"tok-1",sesion,enCurso.desde),envios.single())
        assertTrue(vm.ventanaTerminada);assertEquals("Cancelación liberada",vm.exito.value);assertTrue(vm.muestraCancelar)
    }

    @Test fun `permisos viejos - con el permiso en la tablet, cancelar y liberar van sin token, sin el encabezado y por el cliente de gerente (el teclado de hoy)`() = runBlocking {
        conPermiso()
        every { storage.leerAjustesDeTarjetas(any()) } returns null
        val server=okhttp3.mockwebserver.MockWebServer();server.start()
        val previa=System.getProperty("avoqado.test.baseUrl")
        System.setProperty("avoqado.test.baseUrl",server.url("/api/v1").toString())
        try {
            val sueltos=java.util.Collections.synchronizedList(mutableListOf<String>())
            val plazos=java.util.Collections.synchronizedList(mutableListOf<Int>())
            val tecladoDeHoy=object : ManagerOverrideCoordinator(mockk(relaxed=true)) {
                override fun awaitToken(permission: String, rafaga: String?, vivo: () -> Boolean): String? { sueltos += permission;return "tok-suelto" }
            }
            val real=GiftCardsRepository(okhttp3.OkHttpClient.Builder()
                .addInterceptor { plazos += it.readTimeoutMillis();it.proceed(it.request()) }
                .addInterceptor(ForbiddenInterceptor(ErrorNotifier(),tecladoDeHoy)).build(),storage)
            coEvery { repo.cancelarVenta(any(),any(),any(),any(),any()) } coAnswers {
                real.cancelarVenta(arg(0),arg(1),arg(2),arg(3),arg(4)).also { cancellation=enCurso }
            }
            coEvery { repo.liberarCancelacion(any(),any(),any(),any(),any(),any()) } coAnswers {
                real.liberarCancelacion(arg(0),arg(1),arg(2),arg(3),arg(4),arg(5))
            }
            // El SERVIDOR ya no le da el permiso: 403, el teclado de siempre y la misma petición con el PIN suelto.
            for (exito in listOf("""{"success":true,"data":{"giftCardIds":["t"]}}""","""{"success":true,"data":{"released":true}}""")) {
                server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(403).setHeader("Content-Type","application/json").setBody(
                    """{"error":"Forbidden","message":"Permission 'giftCards:manage' required","required":"giftCards:manage","overridable":true}"""))
                server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type","application/json").setBody(exito))
            }
            abrirVentana(liberar=false);tocar(liberar=false)
            vm.cerrarDialogo();vm.abrirDialogo(liberar=true);tocar(liberar=true)
            assertEquals("Cancelación liberada",vm.exito.value)
            val salieron=List(4) { server.takeRequest(5,java.util.concurrent.TimeUnit.SECONDS)!! }
            assertEquals(listOf("cancel-sale","cancel-sale","release-cancel","release-cancel"),salieron.map { it.path!!.substringAfterLast('/') })
            assertEquals(listOf(null,"tok-suelto",null,"tok-suelto"),salieron.map { it.getHeader(ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER) })
            val cuerpos=salieron.map { it.body.readUtf8() }
            for (cuerpo in cuerpos) assertFalse(cuerpo,cuerpo.contains("autorizacion"))
            for (cuerpo in cuerpos.drop(2)) assertTrue(cuerpo,cuerpo.contains("\"cancelacionDesde\":\"${enCurso.desde}\""))
            for (r in salieron) assertNull(r.getHeader(ForbiddenInterceptor.LOCAL_ERROR_HEADER))
            assertEquals(listOf("giftCards:manage","giftCards:manage"),sueltos);assertTrue("El PIN atado no se pide",teclados.isEmpty())
            assertEquals("El cliente de gerente espera 30 s",setOf(30_000),plazos.toSet())
        } finally {
            if (previa == null) System.clearProperty("avoqado.test.baseUrl") else System.setProperty("avoqado.test.baseUrl",previa)
            server.shutdown()
        }
    }

    @Test fun `con giftCards manage - sin PIN y por el camino de hoy`() = runBlocking {
        conPermiso()
        for (liberar in ambas) {
            abrirVentana(liberar);tocar(liberar)
            assertNull(envios.single().token);assertNull("Sin sello, como hoy",envios.single().sello)
            assertTrue(teclados.isEmpty());assertTrue(vm.ventanaTerminada)
        }
    }

    @Test fun `cancelar y liberar sin salir - «Liberar» manda el desde de la relectura`() = runBlocking {
        for (pin in ambas) {
            if (pin) conPin() else conPermiso()
            alCancelar={cancellation=enCurso.copy(desde=otraFecha);Respuesta.Ok(listOf("tarjeta"))}
            abrirVentana(liberar=false);tocar(liberar=false)
            assertTrue(vm.ventanaTerminada);vm.cerrarDialogo()
            vm.abrirDialogo(liberar=true);tocar(liberar=true)
            assertEquals(listOf(null,otraFecha),envios.map { it.desde });assertNotEquals(envios[0].op,envios[1].op)
            assertEquals("Cancelación liberada",vm.exito.value);assertEquals("Un PIN por operación",if (pin) 2 else 0,teclados.size)
        }
    }

    /** En curso y sin su fecha: «Liberar» ni abre ventana ni manda; «Volver a consultar la cuenta» trae la vigente y los cobros. */
    private suspend fun liberarEsperaLaFecha(vigente: String?) {
        val salieron=envios.size
        assertTrue(vm.muestraLiberar);assertNull(vm.cuenta.value?.cancel?.desde);assertTrue(porDevolver().isEmpty())
        vm.cerrarDialogo();vm.abrirDialogo(liberar=true);assertNull(vm.liberar(true));assertEquals(salieron,envios.size)
        alLeer={null};vm.refrescar().join()
        assertEquals(vigente,vm.cuenta.value?.cancel?.desde);assertEquals(listOf("p1","p3"),porDevolver())
        vm.abrirDialogo(liberar=true);tocar(liberar=true);assertEquals(vigente,envios.last().desde);assertEquals(salieron+1,envios.size)
    }

    @Test fun `si la relectura falla - ventana cerrada, sin devoluciones, «Liberar» apagado y «Volver a consultar»`() = runBlocking {
        for (pin in ambas) for (falla in listOf(Respuesta.SinRespuesta,rechazo(500,null,null))) {
            if (pin) conPin() else conPermiso()
            abrirVentana(liberar=false);alLeer={falla};tocar(liberar=false)
            assertTrue(vm.ventanaTerminada);assertNotEquals(TextosDeTarjetas.DEVUELVE_COMPLETO,vm.aviso.value)
            liberarEsperaLaFecha(enCurso.desde)
        }
    }

    @Test fun `cancelar con la respuesta perdida y otra caja ya devolvió - el reintento da 200, la relectura dice cancelada - ventana cerrada, sin «Ahora reembolsa…» ni devoluciones`() = runBlocking {
        conPin();contesta(Respuesta.SinRespuesta);abrirVentana(liberar=false);tocar(liberar=false)
        alCancelar={cancellation=Cancelacion(false,"ALREADY_CANCELLED","Esta venta de tarjetas ya se canceló.");Respuesta.Ok(listOf("tarjeta"))}
        tocar(liberar=false)
        assertTrue(vm.ventanaTerminada);assertEquals("Esta venta de tarjetas ya se canceló.",vm.aviso.value)
        assertTrue(porDevolver().isEmpty())
        assertFalse(vm.muestraCancelar);assertFalse(vm.muestraLiberar)
    }

    /** Otra caja resolvió la cancelación que se revisaba y empezó otra: tras [perdidas] respuestas perdidas, el SERVIDOR contesta 409 [code]. */
    private suspend fun cambioMientrasSeRevisaba(code: String, mensaje: String, perdidas: Int) {
        for (pin in ambas) {
            if (pin) conPin() else conPermiso()
            var faltan=perdidas
            alLiberar={ if (faltan-- > 0) Respuesta.SinRespuesta else {cancellation=enCurso.copy(desde=otraFecha);rechazo(409,code,mensaje)} }
            abrirVentana(liberar=true);repeat(perdidas) { tocar(liberar=true) }
            assertFalse(vm.ventanaTerminada)
            var fechaAlReleer: String? = "no se releyó";alLeer={fechaAlReleer=vm.cuenta.value?.cancel?.desde;null}
            tocar(liberar=true)
            assertNull("La fecha vieja se olvida antes de releer",fechaAlReleer)
            assertTrue(vm.ventanaTerminada);assertNull(vm.exito.value);assertEquals("La relectura no lo pisa",mensaje,vm.aviso.value)
            assertEquals(otraFecha,vm.cuenta.value?.cancel?.desde);assertEquals(listOf("p1","p3"),porDevolver())
            val primera=envios.map { it.op }.toSet().single()
            // La pantalla cerró la ventana: otro «Liberar» es otra operación, sobre la cancelación de ahora y con su propio PIN.
            alLiberar={cancellation=Cancelacion(true);Respuesta.Ok(Unit)}
            vm.cerrarDialogo();vm.abrirDialogo(liberar=true);tocar(liberar=true)
            assertNotEquals(primera,envios.last().op);assertEquals(otraFecha,envios.last().desde)
            assertEquals("Cancelación liberada",vm.exito.value);assertEquals(if (pin) 2 else 0,teclados.size)
        }
    }

    @Test fun `409 GIFT_CARD_CANCEL_CHANGED - ventana cerrada sin éxito, casilla limpia, desde olvidado al momento, cuenta releída y el aviso del conflicto se queda, el siguiente «Liberar» trae operationKey nueva`() =
        runBlocking { cambioMientrasSeRevisaba("GIFT_CARD_CANCEL_CHANGED",cambio,perdidas=0) }

    @Test fun `reenvío de «Liberar» ya hecho y luego otra cancelación (409 GIFT_CARD_BLOCKED) - se cierra como el 409 GIFT_CARD_CANCEL_CHANGED y el aviso del SERVIDOR se queda`() =
        runBlocking { cambioMientrasSeRevisaba("GIFT_CARD_BLOCKED","Esta liberación ya se había hecho, pero después las tarjetas se volvieron a " +
            "bloquear. Vuelve a abrir la venta para ver su estado.",perdidas=1) }

    @Test fun `si esa relectura falla - «Liberar» apagado con «Volver a consultar»`() = runBlocking {
        conPin()
        for (code in listOf("GIFT_CARD_CANCEL_CHANGED","GIFT_CARD_BLOCKED")) for (falla in listOf(Respuesta.SinRespuesta,rechazo(500,null,null))) {
            alLiberar={cancellation=enCurso.copy(desde=otraFecha);rechazo(409,code,cambio)}
            abrirVentana(liberar=true);alLeer={falla};tocar(liberar=true)
            assertTrue(vm.ventanaTerminada);assertNull(vm.exito.value);assertEquals(cambio,vm.aviso.value)
            liberarEsperaLaFecha(otraFecha)
        }
    }

    @Test fun `409 GIFT_CARD_SALE_ALREADY_CANCELLED al liberar (un gerente ya reembolsó en otra caja) - ventana cerrada sin éxito, cuenta releída, sin devoluciones y el aviso del SERVIDOR se queda`() = runBlocking {
        val yaDevuelta="Esta venta ya se canceló: no hay nada que liberar."
        for (pin in ambas) {
            if (pin) conPin() else conPermiso()
            abrirVentana(liberar=true)
            alLiberar={cancellation=Cancelacion(false,"ALREADY_CANCELLED","Esta venta de tarjetas ya se canceló.");rechazo(409,"GIFT_CARD_SALE_ALREADY_CANCELLED",yaDevuelta)}
            var fechaAlReleer: String? = "no se releyó";alLeer={fechaAlReleer=vm.cuenta.value?.cancel?.desde;null}
            tocar(liberar=true)
            assertNull("La fecha se olvida antes de releer",fechaAlReleer)
            assertTrue(vm.ventanaTerminada);assertNull(vm.exito.value);assertEquals("La relectura no lo pisa",yaDevuelta,vm.aviso.value)
            assertTrue(porDevolver().isEmpty());assertFalse(vm.muestraLiberar);assertFalse(vm.muestraCancelar)
            tocar(liberar=true);assertEquals("Otro toque no manda ni pide otro PIN",1 to (if (pin) 1 else 0),envios.size to teclados.size)
        }
    }

    @Test fun `409, el que sea, al cancelar o al liberar, con la ventana abierta o ya cerrada - termina, la cuenta se relee y queda el texto del SERVIDOR`() = runBlocking {
        val dijo="Lo que contestó el SERVIDOR."
        for (pin in ambas) for (cerrada in ambas) for ((liberar,code,queda) in listOf(
            Triple(false,"GIFT_CARD_SALE_ALREADY_CANCELLED",Cancelacion(false,"ALREADY_CANCELLED","Esta venta de tarjetas ya se canceló.")),
            Triple(false,"GIFT_CARD_ALREADY_USED",Cancelacion(false,"ALREADY_USED","Una de las tarjetas de esta venta ya se usó: la venta no se puede cancelar.")),
            Triple(false,"GIFT_CARD_BLOCKED",Cancelacion(false,null,"Una de las tarjetas de esta venta está bloqueada por otro motivo.")),
            // Otra caja la empezó a cancelar entre el rechazo y la relectura: manda la relectura.
            Triple(false,"GIFT_CARD_BLOCKED",enCurso),
            Triple(true,"IDEMPOTENCY_KEY_REUSED",enCurso))) for (falla in listOf<(() -> Unit)?>(null)+relecturasQueFallan.map { it.first }) {
            val r=rechazo(409,code,dijo)
            if (cerrada) cierraEnCamino(liberar,pin,queda,r,falla ?: {})
            else {
                if (pin) conPin() else conPermiso()
                val sale={ cancellation=queda;falla?.invoke();r }
                abrirVentana(liberar);alCancelar={sale()};alLiberar={sale()};tocar(liberar)
            }
            val caso="pin=$pin, cerrada=$cerrada, liberar=$liberar, $code, $queda, relectura ${if (falla == null) "bien" else "fallida"}"
            assertTrue(caso,vm.ventanaTerminada);assertNull(caso,vm.exito.value);assertEquals("$caso: la relectura no lo pisa",dijo,vm.aviso.value)
            assertNull("$caso: cerrarla ya no relee",vm.cerrarDialogo())
            if (falla != null) { nadaHastaVolverAConsultar(caso,dijo);continue }
            assertEquals(caso,2,lecturas);assertEquals(caso,queda,vm.cuenta.value?.cancel)
            assertFalse(caso,vm.muestraCancelar);assertEquals(caso,queda == enCurso,vm.muestraLiberar)
            assertEquals(caso,if (queda == enCurso) listOf("p1","p3") else emptyList<String>(),porDevolver())
        }
    }

    @Test fun `entra alguien con la petición en camino - no se pinta, si es la misma persona esa ventana termina con una sola relectura, y la siguiente pide su propio PIN`() = runBlocking {
        conPin()
        val cajera=usuario;val otra="c723456789012345678901234"
        // null = el SERVIDOR sí la hizo. La misma persona que vuelve a entrar también es otra sesión.
        for (liberar in ambas) for (entra in listOf(cajera,otra)) for (cerrada in ambas) for (r in listOf(null,rechazo(409,"OTRO","No se pinta"),
            rechazo(403,"AUTORIZACION_NO_SIRVE","No se pinta"),Respuesta.SinRespuesta)) {
            val misma=entra == cajera
            val caso="liberar=$liberar, entra ${if (misma) "la misma" else "otra"}, cerrada=$cerrada, $r"
            usuario=cajera;abrirVentana(liberar)
            val pintada=vm.cuenta.value;val aviso=vm.aviso.value
            val entonces={ sesion++;usuario=entra;if (cerrada) vm.cerrarDialogo() }
            alCancelar={entonces();r ?: Respuesta.Ok(listOf("tarjeta"))}
            alLiberar={entonces();r ?: Respuesta.Ok(Unit)}
            tocar(liberar)
            assertEquals(caso,misma,vm.ventanaTerminada);assertNull(caso,vm.exito.value);assertFalse(caso,vm.ocupado.value)
            assertEquals(caso,aviso,vm.aviso.value);assertEquals(caso,pintada,vm.cuenta.value)
            if (misma) { tocar(liberar);assertEquals("$caso: esa ventana ya no manda nada",1,envios.size);assertNull(caso,vm.cerrarDialogo()) }
            assertEquals("$caso: la otra persona la abre en su pantalla",if (misma) 2 else 1,lecturas)
            if (!misma) vm.abrir(order).join()
            vm.abrirDialogo(liberar);contesta(Respuesta.SinRespuesta);tocar(liberar)
            assertEquals("$caso: la siguiente ventana pide su propio PIN",listOf("tok-1","tok-2"),envios.map { it.token })
        }
        // Sí se canceló y volvió la misma persona: la relectura lo enseña y esa ventana ya no manda.
        usuario=cajera;abrirVentana(liberar=false)
        alCancelar={sesion++;cancellation=enCurso;Respuesta.Ok(listOf("tarjeta"))};tocar(liberar=false)
        assertEquals(enCurso,vm.cuenta.value?.cancel);assertEquals(listOf("p1","p3"),porDevolver());assertNull(vm.confirmarCancelacion())
    }

    @Test fun `con el teclado abierto cierran la ventana, abren otra venta, cambia la sesión o el gerente cancela - no sale nada`() = runBlocking {
        conPin()
        for (liberar in ambas) for (caso in listOf("ventana","venta","sesión","cancela")) {
            abrirVentana(liberar);autoriza=caso != "cancela"
            alTeclear={ when (caso) { "ventana" -> vm.cerrarDialogo();"venta" -> vm.abrir("c523456789012345678901234").join();"sesión" -> sesion++;else -> Unit } }
            tocar(liberar)
            assertEquals("$caso, liberar=$liberar",1,teclados.size);assertTrue("$caso, liberar=$liberar",envios.isEmpty())
            assertFalse(vm.ventanaTerminada);assertFalse(vm.ocupado.value);assertNull(vm.exito.value)
        }
    }

    // Tableta (22-dic): al girarla esta pantalla se cierra; su teclado se quedaba solo y el gerente ponía su PIN para nada.
    @Test fun `la pantalla se va (salir o girar) con el teclado abierto - el teclado se va con ella`() = runBlocking {
        conPin()
        val teclado=ManagerOverrideCoordinator(mockk(relaxed=true))
        coEvery { gerente.preauthorize(any(),any(),any()) } coAnswers { teclado.preauthorize(firstArg(),secondArg(),thirdArg()) }
        for (liberar in ambas) {
            abrirVentana(liberar)
            val intento=(if (liberar) vm.liberar(true) else vm.confirmarCancelacion())!!
            assertNotNull("liberar=$liberar",teclado.prompt.value)
            vm.cerrar();withTimeoutOrNull(2_000) { intento.join() }
            assertNull("liberar=$liberar",teclado.prompt.value);assertTrue(intento.isCompleted);assertTrue(envios.isEmpty())
        }
    }
    @Test fun `la pantalla se va con la petición ya en camino - no se corta`() = runBlocking {
        conPin()
        for (liberar in ambas) {
            val llega=CompletableDeferred<Unit>()
            alCancelar={ llega.await();Respuesta.SinRespuesta };alLiberar={ llega.await();Respuesta.SinRespuesta }
            abrirVentana(liberar)
            val intento=(if (liberar) vm.liberar(true) else vm.confirmarCancelacion())!!
            assertEquals("liberar=$liberar",1,envios.size)
            vm.cerrar();assertTrue("liberar=$liberar",intento.isActive)
            llega.complete(Unit);intento.join()
        }
    }

    @Test fun `un 429 conserva el PIN y cualquier otro rechazo lo olvida, en la misma ventana`() = runBlocking {
        conPin()
        val noSirve="La autorización ya no sirve para esta venta de tarjetas de regalo. Pide el PIN otra vez."
        for (liberar in ambas) for ((r,pines) in listOf(rechazo(429,"RATE_LIMITED","Espera un momento") to listOf("tok-1","tok-1"),
            rechazo(403,"AUTORIZACION_NO_SIRVE",noSirve) to listOf("tok-1","tok-2"),rechazo(422,"OTRO","Otro motivo") to listOf("tok-1","tok-2"))) {
            val caso="${r.fallo.code}, liberar=$liberar"
            contesta(r);abrirVentana(liberar);tocar(liberar)
            assertEquals(caso,r.fallo.message,vm.aviso.value);assertFalse(caso,vm.ventanaTerminada)
            tocar(liberar)
            assertEquals(caso,pines,envios.map { it.token });assertEquals(caso,1,envios.map { it.op }.toSet().size)
        }
    }

    @Test fun `con PIN el 403 sin código se dice en la ventana (su petición no abre el aviso global)`() = runBlocking {
        conPin();contesta(rechazo(403,null,"Permission 'giftCards:manage' required"))
        for (liberar in ambas) {
            abrirVentana(liberar);tocar(liberar)
            assertTrue(vm.aviso.value,vm.aviso.value.orEmpty().startsWith("No tienes permiso para hacer esto."));assertFalse(vm.ventanaTerminada)
        }
    }

    @Test fun `se cae la red entre el toque y el teclado - «Necesitas conexión para pedir autorización» sin abrir el teclado`() = runBlocking {
        for (liberar in ambas) for (bandera in listOf(online,reach)) {
            conPin();abrirVentana(liberar)
            // Al preguntar por el permiso ya se había mirado la red: la siguiente mirada es la del teclado.
            every { roles.canManageGiftCards } answers { bandera.value=false;false }
            tocar(liberar)
            assertEquals("Necesitas conexión para pedir autorización",vm.aviso.value)
            assertTrue(teclados.isEmpty());assertTrue(envios.isEmpty());assertFalse(vm.ventanaTerminada);assertFalse(vm.ocupado.value)
            bandera.value=true
        }
    }

    @Test fun `liberada y la relectura falla - «Liberar» no se vuelve a ofrecer hasta «Volver a consultar la cuenta»`() = runBlocking {
        for (pin in ambas) for (falla in listOf(Respuesta.SinRespuesta,rechazo(500,null,null))) {
            if (pin) conPin() else conPermiso()
            // Entre tanto otra caja empieza otra cancelación: la que trae la consulta es ésa.
            alLiberar={cancellation=enCurso.copy(desde=otraFecha);Respuesta.Ok(Unit)}
            abrirVentana(liberar=true);alLeer={falla};tocar(liberar=true)
            assertTrue(vm.ventanaTerminada);assertEquals("Cancelación liberada",vm.exito.value)
            liberarEsperaLaFecha(otraFecha)
        }
    }

    // Codex código 4e-3 r1 #1: cerrar la ventana con la petición en camino no tira la respuesta.
    /** La CAJERA toca, la petición sale y ella cierra la ventana con la X antes de que el SERVIDOR conteste [r] (null = sí la hizo). */
    private suspend fun cierraEnCamino(liberar: Boolean, pin: Boolean, queda: Cancelacion?, r: Respuesta<Nothing>?, falla: () -> Unit = {}): String {
        if (pin) conPin() else conPermiso()
        abrirVentana(liberar)
        var relee: Job? = null
        val sale={ relee=vm.cerrarDialogo();queda?.let { cancellation=it };falla() }
        alCancelar={sale();r ?: Respuesta.Ok(listOf("tarjeta"))};alLiberar={sale();r ?: Respuesta.Ok(Unit)}
        tocar(liberar)
        val caso="liberar=$liberar, pin=$pin, queda=$queda, $r"
        assertNull("$caso: con la petición en camino no relee al cerrar, la atiende su respuesta",relee)
        assertEquals(caso,listOf(if (pin) "tok-1" else null),envios.map { it.token });assertFalse(caso,vm.ocupado.value)
        return caso
    }

    @Test fun `cierran la ventana con la petición en camino y sí se hizo - lo mismo que con la ventana abierta`() = runBlocking {
        for (pin in ambas) {
            var caso=cierraEnCamino(liberar=false,pin=pin,queda=enCurso,r=null)
            assertTrue(caso,vm.ventanaTerminada);assertEquals(caso,enCurso,vm.cuenta.value?.cancel);assertFalse(caso,vm.muestraCancelar)
            assertEquals(caso,TextosDeTarjetas.DEVUELVE_COMPLETO,vm.aviso.value);assertEquals(caso,listOf("p1","p3"),porDevolver())
            caso=cierraEnCamino(liberar=true,pin=pin,queda=Cancelacion(true),r=null)
            assertTrue(caso,vm.ventanaTerminada);assertEquals(caso,"Cancelación liberada",vm.exito.value)
            assertTrue(caso,vm.muestraCancelar);assertFalse(caso,vm.muestraLiberar);assertTrue(caso,porDevolver().isEmpty())
        }
    }

    @Test fun `cierran la ventana de «Liberar» con la petición en camino y otra caja ya la resolvió - lo mismo que con la ventana abierta`() = runBlocking {
        for (pin in ambas) for (code in listOf("GIFT_CARD_CANCEL_CHANGED","GIFT_CARD_BLOCKED","GIFT_CARD_SALE_ALREADY_CANCELLED")) {
            val caso=cierraEnCamino(liberar=true,pin=pin,queda=enCurso.copy(desde=otraFecha),r=rechazo(409,code,cambio))
            assertTrue(caso,vm.ventanaTerminada);assertNull(caso,vm.exito.value);assertEquals(caso,cambio,vm.aviso.value)
            assertEquals(caso,otraFecha,vm.cuenta.value?.cancel?.desde);assertEquals(caso,listOf("p1","p3"),porDevolver())
        }
    }

    // Codex código 4e-3 r3 #2: un rechazo contesta por SU envío, no por el que se perdió antes. La ventana no lo deduce: se relee.
    @Test fun `el SERVIDOR rechaza, haya o no una respuesta perdida antes, y cierran la ventana mientras contesta o después - una sola relectura y se ofrece lo que ésta dice`() = runBlocking {
        for (pin in ambas) for (liberar in ambas) for (perdidas in 0..1) for (durante in ambas) for (r in listOf(
            // Con el permiso propio, el 403 sin código lo dice el aviso global, no la página.
            if (pin) rechazo(403,"AUTORIZACION_NO_SIRVE","Ya no sirve") else rechazo(403,null,"Permission 'giftCards:manage' required"),
            rechazo(422,"OTRO","Otro motivo"),rechazo(429,"RATE_LIMITED","Espera un momento"))) {
            val caso="liberar=$liberar, pin=$pin, perdidas=$perdidas, durante=$durante, ${r.fallo.http}"
            if (pin) conPin() else conPermiso()
            contesta(Respuesta.SinRespuesta);abrirVentana(liberar);repeat(perdidas) { tocar(liberar) }
            // Lo de la respuesta perdida sí se había hecho: el rechazo no lo dice, la relectura sí.
            val queda=if ((perdidas == 1) == liberar) Cancelacion(true) else enCurso
            var alCerrar: Job? = null
            val rechaza={ cancellation=queda;if (durante) alCerrar=vm.cerrarDialogo();r }
            alCancelar={rechaza()};alLiberar={rechaza()};tocar(liberar)
            assertEquals("$caso: el intento sí salió",perdidas+1,envios.size)
            if (durante) { assertNull("$caso: la relee quien recibe la respuesta",alCerrar);assertTrue("$caso: y la pantalla se entera",vm.ventanaTerminada) }
            else {
                assertEquals("$caso: con la ventana abierta se reintenta en ella",1,lecturas);assertFalse(caso,vm.ventanaTerminada)
                vm.cerrarDialogo()?.join()
            }
            assertEquals(caso,2,lecturas);assertNull("$caso: ya no se relee otra vez",vm.cerrarDialogo());assertFalse(caso,vm.ocupado.value)
            assertEquals(caso,queda,vm.cuenta.value?.cancel);assertEquals(caso,queda.allowed,vm.muestraCancelar);assertEquals(caso,queda == enCurso,vm.muestraLiberar)
            assertEquals(caso,if (queda == enCurso) listOf("p1","p3") else emptyList<String>(),porDevolver())
            val deLaCuenta=if (queda == enCurso) TextosDeTarjetas.DEVUELVE_COMPLETO else null
            assertEquals(caso,if (durante && (pin || r.fallo.code != null)) r.fallo.message else deLaCuenta,vm.aviso.value)
        }
    }

    @Test fun `se perdió una respuesta y, en otro intento, cierran la ventana mientras el gerente teclea - se relee una vez aunque de ése no salga nada`() = runBlocking {
        for (pin in ambas) for (liberar in ambas) for (teclea in ambas) {
            val caso="liberar=$liberar, pin=$pin, autoriza=$teclea"
            if (pin) conPin() else conPermiso()
            contesta(Respuesta.SinRespuesta);abrirVentana(liberar);tocar(liberar)
            // El otro intento pide un PIN: el primero ya se gastó, o a quien toca le quitaron el permiso.
            if (pin) { contesta(rechazo(403,"AUTORIZACION_NO_SIRVE","Ya no sirve"));tocar(liberar) } else conPin()
            val salieron=envios.size;val queda=if (liberar) Cancelacion(true) else enCurso
            var alCerrar: Job? = null
            alTeclear={cancellation=queda;alCerrar=vm.cerrarDialogo()};autoriza=teclea
            tocar(liberar)
            alTeclear={};autoriza=true
            assertNull("$caso: con el teclado abierto no se relee al cerrar",alCerrar);assertEquals(caso,salieron,envios.size)
            assertTrue(caso,vm.ventanaTerminada);assertEquals(caso,2,lecturas);assertEquals(caso,queda,vm.cuenta.value?.cancel)
            assertNull("$caso: ya no se relee otra vez",vm.cerrarDialogo());assertFalse(caso,vm.ocupado.value)
        }
    }

    @Test fun `cierran la ventana con la petición en camino y la respuesta se pierde - la cuenta releída dice si se hizo`() = runBlocking {
        for (pin in ambas) for (liberar in ambas) for (hecha in ambas) {
            val queda=if (hecha == liberar) Cancelacion(true) else enCurso
            val caso=cierraEnCamino(liberar,pin,queda,r=Respuesta.SinRespuesta)
            assertEquals(caso,2,lecturas);assertEquals(caso,queda,vm.cuenta.value?.cancel);assertNull(caso,vm.exito.value)
            // Nada de «Reintenta con esta misma ventana»: esa ventana ya no existe.
            assertEquals(caso,if (queda == enCurso) TextosDeTarjetas.DEVUELVE_COMPLETO else null,vm.aviso.value)
            assertEquals(caso,if (queda == enCurso) listOf("p1","p3") else emptyList<String>(),porDevolver())
        }
    }

    @Test fun `cierran la ventana de «Liberar» y se pierden la respuesta y la relectura - «Liberar» espera a «Volver a consultar la cuenta»`() = runBlocking {
        for (pin in ambas) {
            val caso=cierraEnCamino(liberar=true,pin=pin,queda=null,r=Respuesta.SinRespuesta,falla={alLeer={Respuesta.SinRespuesta}})
            assertEquals(caso,"No se pudo consultar la cuenta. Reintenta.",vm.aviso.value);assertNull(caso,vm.exito.value)
            liberarEsperaLaFecha(enCurso.desde)
        }
    }

    @Test fun `cierran la ventana con la petición en camino y se pierden la respuesta y la relectura - no se ofrece nada hasta «Volver a consultar la cuenta»`() = runBlocking {
        for (pin in ambas) for (liberar in ambas) for ((falla,aviso) in relecturasQueFallan) {
            val caso=cierraEnCamino(liberar,pin,queda=null,r=Respuesta.SinRespuesta,falla=falla)
            assertTrue(caso,vm.ventanaTerminada);assertNull(caso,vm.exito.value)
            nadaHastaVolverAConsultar("$caso, $aviso",aviso)
        }
    }

    @Test fun `la respuesta se pierde con la ventana abierta y después la cierran - una sola relectura y la siguiente ventana trae otra llave`() = runBlocking {
        for (pin in ambas) for (liberar in ambas) for (hecha in ambas) {
            val caso="liberar=$liberar, pin=$pin, hecha=$hecha"
            if (pin) conPin() else conPermiso()
            contesta(Respuesta.SinRespuesta);abrirVentana(liberar);tocar(liberar)
            val queda=if (hecha == liberar) Cancelacion(true) else enCurso
            cancellation=queda
            var mientras: List<Any?>? = null
            alLeer={mientras=listOf(vm.muestraCancelar,vm.cuenta.value?.cancel?.desde,porDevolver(),vm.aviso.value);null}
            vm.cerrarDialogo()?.join()
            assertEquals("$caso: mientras se relee no se ofrece nada ni se manda a una ventana que ya no existe",
                listOf(false,null,emptyList<String>(),if (liberar) TextosDeTarjetas.DEVUELVE_COMPLETO else null),mientras)
            assertEquals(caso,2,lecturas);assertEquals(caso,queda,vm.cuenta.value?.cancel);assertNull(caso,vm.exito.value)
            assertEquals(caso,if (queda == enCurso) TextosDeTarjetas.DEVUELVE_COMPLETO else null,vm.aviso.value)
            assertEquals(caso,if (queda == enCurso) listOf("p1","p3") else emptyList<String>(),porDevolver())
            assertNull("$caso: ya cerrada no se relee otra vez",vm.cerrarDialogo())
            vm.abrirDialogo(liberar=queda == enCurso);tocar(liberar=queda == enCurso)
            assertEquals(caso,2,envios.map { it.op }.toSet().size);assertEquals(caso,if (pin) 2 else 0,teclados.size)
        }
    }

    @Test fun `la respuesta se pierde, cierran la ventana y la relectura falla - no se ofrece nada hasta «Volver a consultar la cuenta»`() = runBlocking {
        for (pin in ambas) for (liberar in ambas) for ((falla,aviso) in relecturasQueFallan) {
            if (pin) conPin() else conPermiso()
            contesta(Respuesta.SinRespuesta);abrirVentana(liberar);tocar(liberar)
            falla();vm.cerrarDialogo()?.join()
            nadaHastaVolverAConsultar("liberar=$liberar, pin=$pin, $aviso",aviso)
        }
    }

    @Test fun `vuelve a entrar la misma persona con la petición en camino y la relectura falla - no se ofrece nada`() = runBlocking {
        conPin()
        for (liberar in ambas) for ((falla,aviso) in relecturasQueFallan) {
            abrirVentana(liberar)
            val entra: suspend () -> Respuesta<Nothing> = { sesion++;falla();Respuesta.SinRespuesta }
            alCancelar=entra;alLiberar=entra;tocar(liberar)
            nadaHastaVolverAConsultar("liberar=$liberar, $aviso",aviso)
        }
    }

    /** «Volver a consultar la cuenta», o al volver de un reembolso: el cobro que ya se devolvió no se vuelve a ofrecer. */
    @Test fun `se vuelve a consultar la cuenta y no se puede - no se ofrece nada de lo que decía antes`() = runBlocking {
        for (liberar in ambas) for ((falla,aviso) in relecturasQueFallan) {
            abrirVentana(liberar);vm.cerrarDialogo();falla();vm.refrescar().join()
            nadaHastaVolverAConsultar("en curso=$liberar, $aviso",aviso)
        }
    }

    @Test fun `cierran una ventana de la que no salió nada - no se relee`() = runBlocking {
        val noSalio=listOf<Pair<String,() -> Unit>>("ni la tocan" to {},"el gerente cancela" to {autoriza=false},
            "se cae la red antes del teclado" to { every { roles.canManageGiftCards } answers { online.value=false;false };Unit })
        for (liberar in ambas) for ((que,antes) in noSalio) {
            conPin();abrirVentana(liberar);antes()
            if (que != "ni la tocan") tocar(liberar)
            online.value=true;autoriza=true
            assertTrue("$que, liberar=$liberar",envios.isEmpty());assertNull("$que, liberar=$liberar",vm.cerrarDialogo());assertEquals(1,lecturas)
        }
    }

    @Test fun `la ventana sólo dice lo que nació en ella, también si se repite, y la página conserva lo suyo`() = runBlocking {
        for (liberar in ambas) {
            val deLaCuenta=if (liberar) TextosDeTarjetas.DEVUELVE_COMPLETO else null
            conPin();contesta(Respuesta.SinRespuesta);abrirVentana(liberar)
            assertEquals(deLaCuenta,vm.aviso.value);assertNull(vm.avisoDeVentana.value)
            repeat(2) {
                tocar(liberar)
                assertEquals("No se pudo comprobar la ${if (liberar) "liberación" else "cancelación"}. Reintenta con esta misma ventana.",vm.avisoDeVentana.value)
            }
            alCancelar={error("inesperado")};alLiberar={error("inesperado")};tocar(liberar)
            assertEquals("No se pudo comprobar esta operación. Reintenta.",vm.avisoDeVentana.value)
            contesta(rechazo(422,"OTRO","Otro motivo"));tocar(liberar);assertEquals("Otro motivo",vm.avisoDeVentana.value)
            // El rechazo gastó el PIN: el siguiente toque lo pide otra vez, y justo ahí se cae la red. En la segunda ventana no pasa nada más.
            for (salioAlgo in listOf(true,false)) {
                every { roles.canManageGiftCards } answers { online.value=false;false }
                tocar(liberar);online.value=true;conPin()
                assertEquals("Necesitas conexión para pedir autorización",vm.avisoDeVentana.value)
                vm.cerrarDialogo()?.join()
                assertEquals("La página dice lo de la cuenta releída y, si de la ventana no salió nada, lo sigue diciendo",
                    if (salioAlgo) deLaCuenta else "Necesitas conexión para pedir autorización",vm.aviso.value)
                vm.abrirDialogo(liberar)
                assertNull("La siguiente ventana empieza sin avisos",vm.avisoDeVentana.value)
            }
        }
    }
}
