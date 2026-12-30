package com.avoqado.pos.payment

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.loyalty.cotizado
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.local.database.filaAlReemplazar
import com.avoqado.pos.cashdrawer.data.CashDrawerDao
import com.avoqado.pos.cashdrawer.data.model.*
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.SolicitudesDeTarjetaTest
import com.avoqado.pos.giftcards.TablaDeLaCajaTest
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.payment.data.*
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import com.avoqado.pos.pos.data.model.*
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.pos.presentation.cart.DESCUENTO_DEL_CLIENTE_SOURCE
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tpvsettings.data.TpvSettings
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentFlowConSaldoTest {
    @get:Rule val main = MainDispatcherRule()
    private val preferences = SolicitudesDeTarjetaTest.Preferencias()
    internal val storage = preferences.almacen()
    private val dao = mockk<PendingPaymentDao>(relaxed=true)
    private val filasDelEfectivo = linkedMapOf<String, PendingPaymentEntity>()
    internal val roles = mockk<RoleManager>(relaxed = true)
    internal val connected = MutableStateFlow(true)
    internal val reachable = MutableStateFlow(true)
    private val network = mockk<ConnectivityMonitor>()
    internal val session = TableSession()
    private val subjects = mutableListOf<PaymentFlowViewModel>()
    internal lateinit var server: MockWebServer
    private lateinit var store: SolicitudesDeTarjetaStore
    private lateinit var repo: GiftCardsRepository
    private lateinit var coordinator: CobroConSaldoCoordinator
    private lateinit var local: CobrosLocalesDeLaCuenta
    internal var cart = CartState(items = listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"), name="Servicio", unitPrice=10000)))
    internal val identified = TarjetaIdentificada(PruebaDeTarjeta.Codigo("proof-only-fixture"),TarjetaConsultada("g","1234",200.0,"ACTIVE",usable=true))
    private var cleared = 0
    private var restored = 0
    private var clearSawDurable = false
    private var restoreSawEmpty = false
    private var reservas = 0
    private var alCalcularEfectivo: (() -> Unit)? = null
    private var alCrearOrden: (() -> Unit)? = null
    private var antesDeRecibirEfectivo: (() -> Unit)? = null
    private val terminal=mockk<TerminalPaymentService>(relaxed=true)
    // hz:a5bfa5e4:D6: la comanda y el ticket del cobro con saldo se miran aquí.
    private val comandas=mockk<com.avoqado.pos.core.domain.printing.ComandaDispatcher>(relaxed=true)
    private val impresora=mockk<com.avoqado.pos.printing.data.PrinterService>(relaxed=true)
    // hz:a5bfa5e4:D6 (plan B): el catálogo del aparato (la categoría decide la estación) y la cuenta que nació de un abono con saldo.
    private val productos=mockk<com.avoqado.pos.pos.data.ProductsRepository>(relaxed=true).also {
        every { it.products } returns MutableStateFlow(listOf(com.avoqado.pos.pos.data.model.Product(id="catalog",name="Servicio",categoryId="barra")))
    }
    private var cuentaNacida: CuentaNacidaDeSaldo? = null
    private val mesas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>(relaxed = true)
    internal val sellos = java.util.Collections.synchronizedList(mutableListOf<Long?>())
    private val settings = AjustesDeTarjetas(true,emptyList(),1.0,10000.0,sale=VentaPermitida(true))
    @Before fun setUp() {
        val prefsField=storage.javaClass.getDeclaredField("prefs").apply {isAccessible=true}
        storage.javaClass.getDeclaredField("plainPrefs").apply {isAccessible=true}.set(storage,prefsField.get(storage))
        preferences.values["venueId"]="a";preferences.values["accessToken"]="fixture";preferences.values["userId"]="staff"
        storage.guardarAjustesDeTarjetas("a",GiftCardsApi.json.encodeToString(AjustesDeTarjetas.serializer(),settings))
        every { roles.canReadGiftCards } returns true;every { roles.canRedeemGiftCards } returns true
        every { roles.hasVenuePermission("orders:create") } returns true
        // D6: de fábrica la cajera tiene «Aplicar descuentos»; las pruebas de D6 se lo quitan.
        every { roles.canApplyDiscounts } returns true
        coEvery { dao.forVenue(any()) } coAnswers { filasDelEfectivo.values.filter { it.venueId == firstArg<String>() } }
        coEvery { dao.findForVenue(any(), any()) } coAnswers {
            filasDelEfectivo[secondArg<String>()]?.takeIf { it.venueId == firstArg<String>() }
        }
        coEvery { dao.findByIdQ15(any()) } coAnswers { filasDelEfectivo[firstArg<String>()] }
        coEvery { dao.enVueloDelVenue(any()) } coAnswers {
            filasDelEfectivo.values.filter { it.venueId == firstArg<String>() && it.syncStatus == "EN_VUELO" }
        }
        coEvery { dao.insert(any()) } coAnswers { reservas++; guardarFilaDelEfectivo(firstArg()) }
        coEvery { dao.reservarEnLugarDe(any(), any()) } coAnswers {
            secondArg<Collection<String>>().forEach(::descartarFilaDelEfectivo)
            reservas++; guardarFilaDelEfectivo(firstArg())
        }
        coEvery { dao.borrarSiEnVuelo(any()) } returns 0
        coEvery { dao.descartarReservaRechazada(any()) } coAnswers { descartarFilaDelEfectivo(firstArg()) }
        coEvery { dao.actualizarApartadoEnVuelo(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val fila = filasDelEfectivo[firstArg<String>()]?.takeIf { it.syncStatus == "EN_VUELO" }
            if (fila == null) 0 else {
                filasDelEfectivo[fila.id] = fila.copy(amountCents = secondArg(), orderId = thirdArg()); 1
            }
        }
        coEvery { dao.registrarResultadoQ15(any(), any(), any(), any(), any(), any()) } coAnswers {
            val fila = filasDelEfectivo[secondArg<String>()]?.takeIf { it.venueId == firstArg<String>() }
            if (fila == null) 0 else {
                val motivo = arg<String?>(3); val resultado = arg<String?>(4)
                filasDelEfectivo[fila.id] = fila.copy(
                    syncStatus = if (fila.syncStatus == "SYNCED" || arg<Boolean>(2)) "SYNCED" else "PENDING",
                    q15InitialResultJson = fila.q15InitialResultJson ?: resultado,
                    q15ResultJson = resultado ?: fila.q15ResultJson,
                    q15Reason = fila.q15Reason ?: motivo,
                    q15DetectedAt = if (fila.q15Reason != null || motivo != null) fila.q15DetectedAt ?: arg<Long>(5) else fila.q15DetectedAt,
                ); 1
            }
        }
        every { network.isConnected } returns connected;every { network.isServerReachable } returns reachable
        server=MockWebServer().also {it.start()};System.setProperty("avoqado.test.baseUrl",server.url("/api/v1").toString())
        // Permisos 4e-2 (hz:1c2e2347:D7): el sello con que sale cada petición de tarjetas (sólo se anota).
        store=SolicitudesDeTarjetaStore(storage);repo=GiftCardsRepository(OkHttpClient.Builder().addInterceptor { chain ->
            sellos += chain.request().tag(com.avoqado.pos.core.data.network.SelloDePeticion::class.java)?.generacion; chain.proceed(chain.request())
        }.build(),storage)
        local=CobrosLocalesDeLaCuenta(dao,storage,store);coordinator=CobroConSaldoCoordinator(repo,store,storage,local)
    }
    private fun guardarFilaDelEfectivo(fila: PendingPaymentEntity) {
        val anterior = filasDelEfectivo[fila.id]
        if (anterior?.syncStatus != "SYNCED") filasDelEfectivo[fila.id] = filaAlReemplazar(anterior, fila)
    }
    private fun descartarFilaDelEfectivo(id: String): Int {
        val fila = filasDelEfectivo[id] ?: return 0
        if (fila.syncStatus != "EN_VUELO" || fila.q15CaptureJson == null || fila.q15Reason != null ||
            fila.method != "CASH" || fila.tenderTypeId != null) return 0
        filasDelEfectivo.remove(id); return 1
    }

    private suspend fun cerrarScopes() {
        val trabajos = subjects.mapNotNull { it.viewModelScope.coroutineContext[Job] }
        trabajos.forEach { it.cancel() }
        trabajos.joinAll()
    }
    @After fun tearDown() {
        runBlocking { withTimeout(5000) { cerrarScopes() } }
        server.shutdown();System.clearProperty("avoqado.test.baseUrl")
    }
    private val pantallaDelCliente by lazy { com.avoqado.pos.customerdisplay.CustomerDisplayState() } // después de que la regla ponga Dispatchers.Main
    internal fun vm(orderId:String?=null, flags:Set<String> = emptySet(), efectivoReal:Boolean=false,
        colaDeMesas:com.avoqado.pos.core.data.sync.SyncOutbox=mockk(relaxed=true), alFrenarPorDescuento:() -> Unit = {}, cliente:String?=null,
        motivoDeLaCita:String?=null, pinPrendido:Boolean=false,
        coordinador:com.avoqado.pos.core.data.network.ManagerOverrideCoordinator?=null):PaymentFlowViewModel {
        coEvery {terminal.fetchOnlineTerminals(any())} returns TerminalListResult.Success(emptyList())
        val tpv=mockk<com.avoqado.pos.tpvsettings.data.TpvSettingsRepository>()
        every {tpv.getCurrentSettings()} returns TpvSettings(showReviewScreen="estrellas" in flags,showTipScreen=false)
        every {tpv.managerPinOverrideEnabled} returns MutableStateFlow(pinPrendido)
        val areas=mockk<com.avoqado.pos.areatickets.data.AreaTicketRepository>(relaxed=true)
        every { areas.session.current() } returns null
        val orders=if(efectivoReal) OrderRepository(storage,OkHttpClient.Builder().addInterceptor { chain ->
            val local=server.url(chain.request().url.encodedPath)
            check(java.net.InetAddress.getByName(local.host).isLoopbackAddress)
            chain.proceed(chain.request().newBuilder().url(local).build()).also {
                if (local.encodedPath.endsWith("/pay")) antesDeRecibirEfectivo?.invoke()
            }
        }.build()).apply { baseUrl=server.url("/api/v1").toString().trimEnd('/') } else mockk(relaxed=true)
        if(motivoDeLaCita!=null) {
            every { network.isFullyConnected } returns true
            coEvery { orders.motivoParaNoCobrarLaCita(any(),any(),any()) } returns OrderRepository.RechazoDeLaCita(motivoDeLaCita)
        }
        if(alCrearOrden!=null) coEvery { orders.createOrder(any(),any(),any(),any(),any(),any(),any(),any()) } coAnswers {
            alCrearOrden?.invoke()
            Result.success(com.avoqado.pos.payment.data.model.CreateOrderResponse(success=true,
                data=com.avoqado.pos.payment.data.model.OrderData(id="o",orderNumber="ORD",total=100.0)))
        }
        val efectivo=if(efectivoReal) spyk(CashPaymentRepository(storage,dao)) else mockk(relaxed=true)
        if(efectivoReal) every { efectivo.processCashPayment(any(),any()) } answers {
            val respuesta=callOriginal()
            alCalcularEfectivo?.invoke()
            respuesta
        }
        val result=PaymentFlowViewModel(orderRepository=orders,cashPaymentRepository=efectivo,
            tenderTypeRepository=mockk(relaxed=true),terminalPaymentService=terminal,tpvSettingsRepository=tpv,
            paymentSyncService=mockk(relaxed=true),cashDrawerRepository=mockk(relaxed=true),kdsRepository=mockk(relaxed=true),
            kdsOrderBus=mockk(relaxed=true),printerService=impresora,secureStorage=storage,
            comandaDispatcher=comandas,comandasPendientesStore=mockk(relaxed=true),replayDeComandas=mockk(relaxed=true),
            customerDisplay=pantallaDelCliente,areaTicketRepository=areas,
            cancelacionDeCobro=mockk(relaxed=true),savedStateHandle=androidx.lifecycle.SavedStateHandle(),tableSession=session,
            syncOutbox=colaDeMesas,connectivityMonitor=network,cobroConSaldo=coordinator,tarjetasRepository=repo,
            rolesDeSaldo=roles,cobrosLocalesDeSaldo=local,productsRepository=productos,tableServiceRepository=mesas,
            managerOverrideCoordinator=coordinador)
        result.startPaymentFlow(cart,customerId=cliente,resumeOrderId=orderId,cuentaDeTarjetas="regalo" in flags,cuentaNacidaDeSaldo=cuentaNacida,mesa=result.mesaPorCobrar())
        result.configurarSaldo(ventaViva={cart},foto={cart.aFoto(null)},vaciar={
            val rows=store.delNegocio("a");clearSawDurable=rows.size==1 && rows.single().mandado && rows.single().foto!=null
            cleared++;cart=CartState()
        },restaurar={photo ->
            restoreSawEmpty=store.delNegocio("a").isEmpty();restored++
            if (!cart.isEmpty) null else photo.aCartState().also {cart=it}
        },desdeCuentas="lista" in flags,alFrenarPorDescuento=alFrenarPorDescuento)
        subjects+=result;return result
    }
    private fun response(status:Int=200,body:String=success())=MockResponse().setResponseCode(status).setHeader("Content-Type","application/json").setBody(body)
    private fun success(rest:Int=0)="""{"success":true,"data":{"paymentId":"p","orderId":"o","orderNumber":"ORD","amount":80,"tipAmount":0,"redeemed":[],"orderRemaining":$rest,"orderPaymentStatus":"${if(rest>0) "PARTIAL" else "PAID"}"}}"""
    private fun active()=SolicitudDeTarjeta(tipo="GIFT_CARD_REDEEM",llave="existing",venueId="a",creadaEn=1,orderId="o",cuerpo="{}",mandado=true)

    @Test fun unionDaoActualizaSoloApartadoEnVueloYConservaCaptura() = runTest {
        val llave = "c000000000000000000000002"
        assertEquals(0, dao.actualizarApartadoEnVuelo(llave, 9000, "o"))
        val efectivo = CashPaymentRepository(storage, dao)
        efectivo.reservarCobro(com.avoqado.pos.payment.data.model.CreateOrderRequest(emptyList(),
            subtotal = 10000, total = 10000, paymentMethod = "CASH"), "staff", 10000, 0, null,
            orderId = "o", idempotencyKey = llave, venueId = "a")
        val original = dao.findForVenue("a", llave)
        assertNotNull("El DAO debe conservar la reserva escrita por el repositorio real", original)
        assertNotNull(original!!.q15CaptureJson)
        assertEquals(1, dao.actualizarApartadoEnVuelo(llave, 9000, "o"))
        val actualizada = dao.findForVenue("a", llave)!!
        assertEquals(9000, actualizada.amountCents)
        assertEquals("o", actualizada.orderId)
        assertEquals(original.q15CaptureJson, actualizada.q15CaptureJson)
        dao.insert(actualizada.copy(syncStatus = "PENDING", q15CaptureJson = null))
        assertEquals(0, dao.actualizarApartadoEnVuelo(llave, 7000, "otra"))
        val pendiente = dao.findForVenue("a", llave)!!
        assertEquals(9000, pendiente.amountCents)
        assertEquals("o", pendiente.orderId)
        assertEquals(original.q15CaptureJson, pendiente.q15CaptureJson)
        assertNull(dao.findForVenue("b", llave))
    }

    @Test fun laTablaEntera()=runTest {
        for (row in TablaDeLaCajaTest.casos()) {
            val label=row[0] as String;val expected=row[1] as FilaDeLaCaja
            @Suppress("UNCHECKED_CAST") val flags=row[2] as Set<String>
            connected.value="offline" !in flags
            every {roles.canReadGiftCards} returns ("sinRead" !in flags)
            every {roles.canRedeemGiftCards} returns ("sinRedeem" !in flags)
            every {roles.hasVenuePermission("orders:create")} returns ("sinCrear" !in flags)
            storage.guardarAjustesDeTarjetas("a",if ("noDisponible" in flags) null else GiftCardsApi.json.encodeToString(AjustesDeTarjetas.serializer(),settings.copy(enabled="apagado" !in flags,tieneTarjetas="tarjetas" in flags)))
            cart=CartState(items=if ("rapido" in flags) emptyList() else listOf(CartItem(type=if("membresia" in flags) CartItemType.CreditPack("pack") else CartItemType.ProductItem("catalog"),name="Artículo",unitPrice=10000,areaTicketId=if("vales" in flags) "vale" else null)),creacionIncierta=if("incierta" in flags) "x" else null,vinoDeCarritoGuardado="guardada" in flags)
            if("mesa" in flags || "provisional" in flags) session.start(TableSession.Active("t","1",null,"o","ORD",1,10000,TableSession.Mode.PAYING,isProvisional="provisional" in flags)) else session.clear()
            store.quitar("existing");if("trabada" in flags) assertTrue(store.guardar(active()))
            coEvery {dao.forVenue(any())} returns if("local" in flags) listOf(mockk(relaxed=true){every {this@mockk.orderId} returns "o";every {syncStatus} returns "PENDING"}) else emptyList()
            val subject=vm(if("ligada" in flags) "o" else null,flags)
            val behavior=subject.conductaDeSaldo();assertEquals(label,expected,behavior.fila)
            val before=server.requestCount
            if(behavior.habilitada) server.enqueue(response())
            val r=subject.cobrarConSaldo(identified,8000)
            assertEquals(label,if(behavior.habilitada) before+1 else before,server.requestCount)
            if(behavior.habilitada) {
                assertTrue(label,r is DesenlaceDeCobro.Cobrado)
                val req=server.takeRequest(1,TimeUnit.SECONDS)!!
                assertTrue(label,req.path!!.endsWith(if(expected==FilaDeLaCaja.T1) "/gift-cards/pay-new-order" else "/orders/o/pay-gift-card"))
                val body=Json.parseToJsonElement(req.body.readUtf8()).jsonObject
                assertEquals(80.0,body.getValue("amount").jsonPrimitive.double,0.0)
                assertEquals(identified.prueba.aJson(),body["proof"])
                assertFalse(body.containsKey("externalId"));assertTrue(store.delNegocio("a").isEmpty())
            } else assertTrue(label,r is DesenlaceDeCobro.NoSalio)
            subject.viewModelScope.cancel()
        }
    }
    /** hz:afea9bc6:D5 (Codex r5): la X ya mandó cancelar la venta; un «Pagar con saldo» o «Tarjeta de regalo» que llega tarde no hace nada. */
    @Test fun conLaVentaCancelandoseElSaldoNoCobraNiAbreSuHoja()=runTest {
        val subject=vm("o")
        assertTrue("montaje: antes de cancelar sí abre",subject.abrirHojaDeSaldo())
        @Suppress("UNCHECKED_CAST")
        val fase=PaymentFlowViewModel::class.java.getDeclaredField("_state").apply { isAccessible=true }.get(subject) as MutableStateFlow<PaymentFlowState>
        val antes=server.requestCount
        for (cancelando in listOf(PaymentFlowState.CancelandoCobro(10000),PaymentFlowState.CancelacionPendiente(10000,sinRed=true))) {
            fase.value=cancelando
            server.enqueue(response())
            assertTrue("$cancelando",subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.NoSalio)
            assertFalse("$cancelando",subject.abrirHojaDeSaldo())
            assertEquals("sigue cancelando",cancelando,subject.state.value)
        }
        assertEquals("no sale ningún canje",antes,server.requestCount)
        assertEquals("el carrito no se vacía",0,cleared)
        assertTrue(store.delNegocio("a").isEmpty())
    }
    /** 🔴 hz:83064746:D5: una tarjeta anterior de esta venta ya la pagó (aprobada tarde): el saldo de una tarjeta de regalo tampoco cobra. */
    @Test fun laVentaQueYaPagoUnaTarjetaNoSeCobraConSaldo()=runTest {
        val subject=vm(null)
        every { terminal.ventaYaCobrada(cart.llaveParaLaMaquina) } returns true
        every { terminal.ventaCobradaEn(cart.llaveParaLaMaquina) } returns 1_000L
        val antes=server.requestCount
        assertEquals(DesenlaceDeCobro.NoSalio(com.avoqado.pos.pos.presentation.cart.textoVentaYaCobrada(1_000L)),subject.cobrarConSaldo(identified,8000))
        assertEquals(antes,server.requestCount)
        subject.viewModelScope.cancel()
    }
    /** hz:ddfcd1d0:D5 (Codex r6 #2): la marca de «no se vende» llega con la hoja de saldo abierta: ni la cuenta nueva ni la que ya existe se cobran. */
    @Test fun enUnaSucursalQueNoVendeElSaldoNoCobraNiLaCuentaQueYaExiste()=runTest {
        for (orden in listOf<String?>(null, "o")) {
            val subject=vm(orden)
            val antes=server.requestCount;val vaciados=cleared
            storage.anotarMarcas(listOf(com.avoqado.pos.core.data.local.MarcaDeSucursal("a", salesEnabled=false)))
            val r=subject.cobrarConSaldo(identified,8000)
            assertEquals("orden=$orden",DesenlaceDeCobro.NoSalio(com.avoqado.pos.core.data.network.ErrorNotifier.VENTAS_APAGADAS),r)
            assertEquals("orden=$orden",antes,server.requestCount);assertEquals(vaciados,cleared)
            storage.anotarMarcas(listOf(com.avoqado.pos.core.data.local.MarcaDeSucursal("a", salesEnabled=true)))
            server.enqueue(response())
            assertTrue("orden=$orden: con la tienda vendiendo cobra como siempre",subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
            server.takeRequest(1,TimeUnit.SECONDS)
            subject.viewModelScope.cancel();cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=10000)))
        }
    }
    /** D2 · 6g: un carrito con el descuento del cliente, en una sesión sin `discounts:apply` ni PIN, no crea la cuenta con saldo. */
    @Test fun descuentoDelClienteSinPermisoNiTokenNoCreaLaCuentaConSaldo()=runTest {
        every { roles.canApplyDiscounts } returns false
        cart=cart.copy(orderDiscount=Discount(id="d-10",name="Cliente frecuente",value=10.0,source=DESCUENTO_DEL_CLIENTE_SOURCE))
        var avisosReleidos=0
        val r=vm(alFrenarPorDescuento={ avisosReleidos++ }).cobrarConSaldo(identified,8000)
        assertEquals(DesenlaceDeCobro.NoSalio("Tu puesto no puede aplicar el descuento de este cliente. Pide autorización o quítalo."),r)
        assertEquals(0,server.requestCount);assertEquals(0,cleared);assertFalse(cart.isEmpty)
        assertEquals("el carrito relee su aviso al frenar",1,avisosReleidos)

        every { roles.canApplyDiscounts } returns true
        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        assertTrue(server.takeRequest(1,TimeUnit.SECONDS)!!.path!!.endsWith("/gift-cards/pay-new-order"))
    }
    /**
     * D6 (hz:1d10e3f9:D6): un descuento de cuenta sin «Aplicar descuentos» ni el PIN vigente que se pidió al ponerlo (carrito restaurado,
     * otra sesión) no crea la cuenta con saldo. Con el PIN del gerente, el token viaja en el CUERPO de `pay-new-order`.
     */
    @Test fun descuentoDeCuentaSinPermisoNiPinNoCreaLaCuentaConSaldoYConPinViajaEnElCuerpo()=runTest {
        every { roles.canApplyDiscounts } returns false
        val diez=Discount(id="cmn3a6xr8000kn227eg8zeh50",name="10%",value=10.0)
        cart=cart.copy(orderDiscount=diez)
        val r=vm().cobrarConSaldo(identified,8000)
        assertEquals(DesenlaceDeCobro.NoSalio(com.avoqado.pos.pos.presentation.cart.DESCUENTO_DE_CUENTA_PIDE_GERENTE),r)
        assertEquals(0,server.requestCount);assertEquals(0,cleared);assertFalse(cart.isEmpty)

        cart=cart.copy(autorizacionDeCuenta=com.avoqado.pos.pos.data.model.AutorizacionDeCuenta("tok-cuenta",diez.id,cart.identidadDeVenta,"p100000"))
        val venta=cart.identidadDeVenta
        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        val req=server.takeRequest(1,TimeUnit.SECONDS)!!
        assertTrue(req.path!!.endsWith("/gift-cards/pay-new-order"))
        val cuerpo=req.body.readUtf8()
        assertTrue(cuerpo.contains("\"autorizacionDelDescuento\":\"tok-cuenta\""))
        // D21: el carrito que pidió el PIN viaja con él (el SERVIDOR sólo lo gasta para esa venta).
        assertTrue(cuerpo.contains("\"ventaDelDescuento\":\"$venta\""))
    }
    /**
     * D15 (Codex r1 #2): `pay-new-order` no lleva el PIN de un gerente. Una venta que regala un producto, de una sesión sin el permiso de
     * cortesía, no sale por ahí (antes: 403 «No tienes permiso»); con el permiso sale como hoy.
     */
    @Test fun cortesiaDeProductoSinPermisoNoCreaLaCuentaConSaldo()=runTest {
        every { roles.canCompOrders } returns false
        cart=cart.copy(items=cart.items+CartItem(id="regalo",type=CartItemType.ProductItem("catalog-2"),name="Helado",unitPrice=5000,
            isCortesia=true,cortesiaReason="Cortesía"))
        val r=vm().cobrarConSaldo(identified,8000)
        assertEquals(DesenlaceDeCobro.NoSalio(com.avoqado.pos.payment.data.model.SALDO_NO_LLEVA_PIN_DE_GERENTE),r)
        assertEquals(0,server.requestCount);assertEquals(0,cleared);assertFalse(cart.isEmpty)

        every { roles.canCompOrders } returns true
        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        assertTrue(server.takeRequest(1,TimeUnit.SECONDS)!!.path!!.endsWith("/gift-cards/pay-new-order"))
    }
    /** D2 · 7b: `pay-new-order` crea la venta con el mismo cuerpo que el cobro: la etiqueta y el PIN en el CUERPO, nunca en el encabezado. */
    @Test fun descuentoDelClienteViajaConSuEtiquetaYSuTokenAPayNewOrder()=runTest {
        every { roles.canApplyDiscounts } returns false
        cart=cart.copy(orderDiscount=Discount(id="d-10",name="Cliente frecuente",value=10.0,source=DESCUENTO_DEL_CLIENTE_SOURCE),
            autorizacionDelDescuento=AutorizacionDelDescuento("tok-1",1000,"c-cecilia","d-10"))
        server.enqueue(response())
        assertTrue(vm(cliente="c-cecilia").cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        val req=server.takeRequest(1,TimeUnit.SECONDS)!!
        assertTrue(req.path!!.endsWith("/gift-cards/pay-new-order"))
        assertNull(req.getHeader(com.avoqado.pos.core.data.network.ForbiddenInterceptor.PERMISSION_OVERRIDE_HEADER))
        val body=Json.parseToJsonElement(req.body.readUtf8()).jsonObject
        assertEquals("c-cecilia",body.getValue("customerId").jsonPrimitive.content)
        assertEquals(1000,body.getValue("discount").jsonPrimitive.int)
        val etiqueta=body.getValue("descuentoDelCliente").jsonObject
        assertEquals("d-10",etiqueta.getValue("discountId").jsonPrimitive.content)
        assertEquals(1000,etiqueta.getValue("montoCents").jsonPrimitive.int)
        assertEquals("tok-1",body.getValue("autorizacionDelDescuento").jsonPrimitive.content)
    }
    /** hz:3d4be3d8:D3: el saldo de regalo crea la venta con el mismo cuerpo; un «no» del SERVIDOR regresa la venta al carrito con su texto. */
    @Test fun elDescuentoAutomaticoViajaAPayNewOrderYSuRechazoRegresaLaVenta()=runTest {
        val auto=com.avoqado.pos.pos.data.model.AutomaticoDelRenglon("regla-1","Hora feliz",20.0,"firma-1","2026-12-29T00:30:00Z")
        cart=cart.copy(items=cart.items.map { it.copy(automatico=auto) })
        val texto="Un descuento de esta venta no se pudo comprobar. Quítalo y vuelve a cobrar."
        server.enqueue(response(400,"""{"success":false,"code":"AUTO_DISCOUNT_INVALIDO","message":"$texto"}"""))
        val r=vm().cobrarConSaldo(identified,8000)
        assertTrue("$r",r is DesenlaceDeCobro.Rechazado && r.texto.contains(texto))
        assertEquals("la venta sigue ahí, con su descuento",auto,cart.items.single().automaticoVigente)
        val req=server.takeRequest(1,TimeUnit.SECONDS)!!
        assertTrue(req.path!!.endsWith("/gift-cards/pay-new-order"))
        val renglon=Json.parseToJsonElement(req.body.readUtf8()).jsonObject.getValue("items").jsonArray.single().jsonObject
        assertEquals(Json.parseToJsonElement("""{"firma":"firma-1","addedAt":"2026-12-29T00:30:00Z"}"""),renglon["autoDiscount"])
    }
    @Test fun guardarOMarcarFalseNoVaciaNiManda()=runTest {
        val subject=vm();preferences.ok=false
        val r=subject.cobrarConSaldo(identified,8000)
        assertTrue(r is DesenlaceDeCobro.NoSalio);assertEquals(0,cleared);assertFalse(cart.isEmpty);assertEquals(0,server.requestCount)
    }
    @Test fun guardaYMarcaAntesDeVaciarYDelPost()=runTest {
        val subject=vm();server.enqueue(response());assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        assertTrue(clearSawDurable);assertEquals(1,cleared);assertTrue(cart.isEmpty)
    }
    @Test fun rechazoT1ActualizaLaIdentidadDelMismoCobroYLuegoEfectivoCreaUnaOrden()=runTest {
        val subject=vm();val identity=cart.identidadDeVenta
        server.enqueue(response(409,"""{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
        subject.cobrarConSaldo(identified,8000)
        assertEquals(1,restored);assertTrue(restoreSawEmpty);assertNotEquals(identity,cart.identidadDeVenta)
        assertEquals(FilaDeLaCaja.T1,subject.conductaDeSaldo().fila)
        assertEquals(10000,subject.buildPaymentContext().totalCents)
    }
    // MARK: - Tarjeta de sellos fase 1 (hz:ca384958:D2): el premio en `pay-new-order`

    private val parteCafe=com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO",productId="p-cafe",nombre="Café")
    private val premioDeCafe=com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1","Café gratis","FREE_PRODUCT",null,partes=listOf(parteCafe))
    private fun cafeEnLaCuenta()=CartItem(id="cafe",type=CartItemType.ProductItem("p-cafe"),name="Café",unitPrice=4500)

    /** El saldo de regalo no manda un premio que no aplica: sin su pieza el servidor lo rechazaría y la venta entera no saldría. */
    @Test fun elSaldoNoMandaUnPremioQueNoAplica()=runTest {
        cart=cart.copy(pendingStampReward=premioDeCafe) // la cuenta trae «Servicio», no el café
        assertEquals("Agrega Café para usar el premio",cart.faltanteDelPremio)
        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        val body=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertFalse(body.containsKey("stampRewardId"));assertFalse(body.containsKey("stampRewardAware"))
        assertFalse(body.containsKey("stampRewardPartsAware"));assertFalse(body.containsKey("stampRewardExpectedDiscount"))
    }
    /**
     * Fase 2 (hz:ca384958:D3): con un combo, el saldo de regalo declara que la caja lo entiende y la versión que leyó.
     */
    @Test fun elSaldoMandaStampRewardComboAwareYStampRewardVersionDelCombo()=runTest {
        val combo=premioDeCafe.copy(version="2026-12-01T10:00:00.000Z",
            partes=listOf(parteCafe,com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO",productId="p-pan",nombre="Pan")))
        cart=cart.copy(items=cart.items+cafeEnLaCuenta()+CartItem(id="pan",type=CartItemType.ProductItem("p-pan"),name="Pan",unitPrice=2000),
            pendingStampReward=combo).cotizado(6500)
        server.enqueue(response())
        // Con un combo el saldo paga la cuenta completa en un solo pago (A2): otro monto no sale.
        val subject=vm()
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.NoSalio)
        assertTrue(subject.cobrarConSaldo(identified,cart.totalCents) is DesenlaceDeCobro.Cobrado)
        val body=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertTrue(body.getValue("stampRewardComboAware").jsonPrimitive.boolean)
        assertEquals("2026-12-01T10:00:00.000Z",body.getValue("stampRewardVersion").jsonPrimitive.content)
        assertFalse("el saldo no es efectivo",body.containsKey("stampRewardCash"))
    }
    private fun conCombo(){
        val combo=premioDeCafe.copy(version="2026-12-01T10:00:00.000Z",
            partes=listOf(parteCafe,com.avoqado.pos.loyalty.data.ParteDelPremio("PRODUCTO",productId="p-pan",nombre="Pan")))
        cart=cart.copy(items=cart.items+cafeEnLaCuenta()+CartItem(id="pan",type=CartItemType.ProductItem("p-pan"),name="Pan",unitPrice=2000),
            pendingStampReward=combo).cotizado(6500)
    }
    /** D26 (hz:a029cb6b): con un combo, «Tarjeta de regalo» sale prendida y todas sus puertas abren. */
    @Test fun conComboLaTarjetaDeRegaloSePuedeUsar()=runTest {
        conCombo()
        val subject=vm()
        val fila=subject.conductaDeSaldo()
        assertTrue(fila.visible);assertTrue(fila.habilitada);assertNull(fila.motivo)
        var elegida=false
        assertTrue(subject.abrirSaldoDesdeConsultar(identified,subject.toqueActual){elegida=true});assertTrue(elegida)
        assertTrue(subject.abrirHojaDeSaldo())
    }
    /** D26 (Codex r1 #3): los extras viajan con el precio que vio la clienta sin esperar a la bandera de D7 (app recién abierta). */
    @Test fun saldoConComboMandaElPrecioDeLosExtrasQueVioLaClienta()=runTest {
        conExtraQueVioLaClienta(catalogAt="2026-12-15T10:00:00.000Z")
        assertEquals(listOf(1500),extrasVistosEnElCobro())
    }
    @Test fun saldoConComboSinHoraDelCatalogoNoMandaLosExtras()=runTest {
        conExtraQueVioLaClienta(catalogAt=null)
        assertEquals(emptyList<Int>(),extrasVistosEnElCobro())
    }
    private fun conExtraQueVioLaClienta(catalogAt:String?){
        conCombo()
        val queso=com.avoqado.pos.pos.data.model.SelectedModifier("g","Extras","m-queso","Queso",1500)
        cart=cart.copy(items=cart.items.map{it.copy(catalogAt=catalogAt,selectedModifiers=if(it.id=="pan")listOf(queso)else emptyList())}).cotizado(6500)
        com.avoqado.pos.pos.data.model.RevisionDelTotal.laHaceElServidor=false
    }
    private suspend fun extrasVistosEnElCobro():List<Int>{
        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,cart.totalCents) is DesenlaceDeCobro.Cobrado)
        return Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject.getValue("items").jsonArray
            .mapNotNull{it.jsonObject["displayedModifierPrices"]?.jsonObject?.get("m-queso")?.jsonPrimitive?.int}
    }
    /**
     * Si el SERVIDOR todavía lo tiene apagado (409 `STAMP_COMBO_NO_GIFT_CARD`), la venta vuelve al carrito con su texto y el premio: nada
     * se debitó ni se canjeó.
     */
    @Test fun saldoConComboYElServidorApagadoVuelveAlCarritoConSuTextoYElPremio()=runTest {
        conCombo()
        val texto="El premio combo todavía no se puede pagar con tarjeta de regalo. Cobra de otra forma o quita el premio."
        server.enqueue(response(409,"""{"code":"STAMP_COMBO_NO_GIFT_CARD","message":"$texto"}"""))
        val subject=vm()
        val r=subject.cobrarConSaldo(identified,cart.totalCents)
        assertTrue("$r",r is DesenlaceDeCobro.Rechazado)
        assertEquals(texto,(r as DesenlaceDeCobro.Rechazado).texto)
        assertTrue(subject.debeSalir.value)
        val tras=subject.tomarPremioTrasSalir()
        assertEquals(texto,tras?.aviso)
        assertFalse("el premio se queda",tras!!.quitar)
        assertEquals("rw1",cart.pendingStampRewardId)
        assertTrue(store.delNegocio("a").isEmpty())
    }
    /** Fix round 1 #6 (hz:ca384958:D3): `pay-new-order` rechaza con STAMP_COMBO_ONE_PAYMENT: vuelve al carrito con el premio. D26: la caja ya
     *  cobraba todo en un pago, así que dice que cambió el total; la venta vuelve sin cotización y el siguiente «Cobrar» la pide otra vez. */
    @Test fun saldoConComboYUnSoloPagoVuelveAlCarritoConElTextoFijo()=runTest {
        conCombo()
        server.enqueue(response(409,"""{"code":"STAMP_COMBO_ONE_PAYMENT","message":"One payment"}"""))
        val subject=vm()
        subject.cobrarConSaldo(identified,cart.totalCents)
        assertTrue(subject.debeSalir.value)
        val tras=subject.tomarPremioTrasSalir()
        assertEquals(com.avoqado.pos.loyalty.data.COMBO_TOTAL_CAMBIO,tras?.aviso)
        assertFalse(tras!!.quitar);assertTrue(cart.comboSinCotizar)
    }
    /**
     * Codex r2 #1 y #3: «Reintentar» tras una respuesta perdida con un combo sólo CONFIRMA (consulta la llave). Sin cobro en el
     * SERVIDOR no se reenvía nada: el premio no se gastó, la venta vuelve al carrito con el premio y la hoja se cierra (sale el flujo).
     */
    @Test fun saldoConComboReintentarSinCobroNoReenviaYVuelveAlCarrito()=runTest {
        conCombo()
        server.enqueue(response(429,"""{"code":"RATE_LIMITED","message":"Too many requests","retryAfter":0}"""))
        val subject=vm()
        val primero=subject.cobrarConSaldo(identified,cart.totalCents)
        assertTrue("$primero",primero is DesenlaceDeCobro.Reintentable)
        server.enqueue(response(body="""{"success":true,"data":{"found":false,"closed":true}}"""))
        server.enqueue(response(409,"""{"code":"STAMP_COMBO_ONE_PAYMENT","message":"One payment"}"""))
        val r=subject.reintentarSaldo()
        assertEquals("sólo el cierre, ningún reenvío",2,server.requestCount)
        assertTrue("$r",r is DesenlaceDeCobro.Rechazado)
        assertTrue("sale al carrito",subject.debeSalir.value)
        val tras=subject.tomarPremioTrasSalir()
        assertEquals(TextosDeTarjetas.COMBO_NO_SE_COBRO,tras?.aviso)
        assertFalse(tras!!.quitar)
        assertTrue("el carrito recibió la venta con el premio",cart.pendingStampReward!=null)
    }
    /** Fix round 1 #7: el alta por saldo también anota el combo enviado; sin respuesta, la salida lo quita. */
    @Test fun saldoConComboSinRespuestaSaleSinElPremio()=runTest {
        conCombo()
        server.enqueue(response(503,"""{"message":"temporal"}"""))
        val subject=vm()
        val r=subject.cobrarConSaldo(identified,cart.totalCents)
        assertTrue("$r",r is DesenlaceDeCobro.Incierto || r is DesenlaceDeCobro.Reintentable)
        assertTrue(subject.tomarPremioTrasSalir()?.quitar==true)
    }
    @Test fun elSaldoMandaElPremioQueAplicaConLaMarcaYLoQueDescontoLaCaja()=runTest {
        cart=cart.copy(items=cart.items+cafeEnLaCuenta(),pendingStampReward=premioDeCafe)
        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        val body=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals("rw1",body.getValue("stampRewardId").jsonPrimitive.content)
        assertTrue(body.getValue("stampRewardPartsAware").jsonPrimitive.boolean)
        assertEquals("el café, no lo más caro",4500,body.getValue("stampRewardExpectedDiscount").jsonPrimitive.int)
    }
    /**
     * El servidor recalculó otro monto: 409 sin tocar el saldo ni gastar el premio. La caja dice cuánto descuenta AHORA, vuelve la venta
     * al carrito con ese monto y el siguiente intento va con una llave NUEVA (la anterior queda sellada 10 min).
     */
    @Test fun elPremioQueCambioMuestraElMontoNuevoYElReintentoVaConLlaveNueva()=runTest {
        cart=cart.copy(items=cart.items+cafeEnLaCuenta(),pendingStampReward=premioDeCafe)
        server.enqueue(response(409,"""{"message":"El premio ahora descuenta ${'$'}40.00: revisa el cobro","code":"STAMP_REWARD_AMOUNT_CHANGED","details":{"discount":40}}"""))
        val r=vm().cobrarConSaldo(identified,8000)
        assertTrue("$r",r is DesenlaceDeCobro.Rechazado)
        r as DesenlaceDeCobro.Rechazado
        assertEquals("STAMP_REWARD_AMOUNT_CHANGED",r.codigo)
        assertTrue(r.texto,r.texto.contains("El premio ahora descuenta ${'$'}40.00"))
        val primera=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals(4500,primera.getValue("stampRewardExpectedDiscount").jsonPrimitive.int)

        assertEquals("la venta volvió al carrito",1,restored);assertFalse(cart.isEmpty)
        assertEquals("el carrito ya enseña el monto nuevo",4000,cart.stampRewardCents)
        assertEquals("rw1",cart.pendingStampRewardId)

        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        val segunda=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals("ahora declara lo que dijo el servidor",4000,segunda.getValue("stampRewardExpectedDiscount").jsonPrimitive.int)
        assertNotEquals(primera.getValue("idempotencyKey").jsonPrimitive.content,segunda.getValue("idempotencyKey").jsonPrimitive.content)
    }
    // MARK: - Ronda 1 (hz:ca384958:D2): C3 y C4

    /** C3: la caja no puede estimar el premio (foto de la categoría omitida): «Se calcula al cobrar». */
    private fun premioPorConfirmar()=com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1","Café gratis","FREE_PRODUCT",null,
        partes=listOf(com.avoqado.pos.loyalty.data.ParteDelPremio("CATEGORIA",categoryId="c-cafes",nombre="Cafés",productIds=null)))
    private fun conductaDelRechazo409(descuento:Int)="""{"message":"El premio ahora descuenta ${'$'}$descuento.00: revisa el cobro","code":"STAMP_REWARD_AMOUNT_CHANGED","details":{"discount":$descuento}}"""

    @Test fun c3ElSaldoConElPremioPorConfirmarMandaElEsperadoCeroExplicitoYElRechazoActualizaElMonto()=runTest {
        cart=cart.copy(items=cart.items+CartItem(id="cafe",type=CartItemType.ProductItem("p-cafe"),name="Café",unitPrice=4500,categoryId="c-cafes"),
            pendingStampReward=premioPorConfirmar())
        assertEquals("«Se calcula al cobrar»",0,cart.stampRewardCents)
        server.enqueue(response(409,conductaDelRechazo409(45)))
        val r=vm().cobrarConSaldo(identified,8000)
        assertTrue("$r",r is DesenlaceDeCobro.Rechazado)
        val body=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals("rw1",body.getValue("stampRewardId").jsonPrimitive.content)
        assertEquals("el 0 explícito: el SERVIDOR contesta el 409 antes de debitar, no el 422 de «no paga de más»",
            0,body.getValue("stampRewardExpectedDiscount").jsonPrimitive.int)
        assertEquals("la venta vuelve con el monto que dijo el SERVIDOR",4500,cart.stampRewardCents)
    }

    /** C4: tras el 409 el premio sigue siendo «producto gratis» con sus partes; el monto corregido vale sólo para ESA cuenta. */
    @Test fun c4TrasElRechazoElPremioSigueSiendoProductoGratisConSusPartes()=runTest {
        cart=cart.copy(items=cart.items+cafeEnLaCuenta(),pendingStampReward=premioDeCafe)
        server.enqueue(response(409,conductaDelRechazo409(40)))
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Rechazado)
        assertEquals(4000,cart.stampRewardCents)
        assertEquals("FREE_PRODUCT",cart.pendingStampReward?.tipo)
        assertNotNull("«Por producto» sigue en gris mientras haya premio de producto gratis",cart.razonSinPorProducto)

        val sinCafe=cart.copy(items=cart.items.filter { it.id!="cafe" })
        assertEquals("quitar el café vuelve a decir qué agregar","Agrega Café para usar el premio",sinCafe.faltanteDelPremio)
        assertFalse(sinCafe.premioAplica);assertEquals(0,sinCafe.stampRewardCents)

        val conOtroRenglon=cart.copy(items=cart.items+CartItem(id="pan",type=CartItemType.ProductItem("p-pan"),name="Pan",unitPrice=2000))
        assertEquals("al editar la venta la caja vuelve a estimar con la parte (el café), no con el monto viejo",
            4500,conOtroRenglon.stampRewardCents)
    }
    // MARK: - Ronda 2 (hz:ca384958:D2): D2 y D3

    /** D2: el 409 corrige el monto para ESTA cuenta; quitar el descuento de la cuenta (el cupón) deja de valer la corrección. */
    @Test fun d2QuitarElDescuentoDeLaCuentaTiraLaCorreccionDelPremio()=runTest {
        cart=cart.copy(items=cart.items+CartItem(id="cafe",type=CartItemType.ProductItem("p-cafe"),name="Café",unitPrice=6000),
            orderDiscount=Discount(id="cup",name="Cupón de \$20",value=20.0,type="FIXED",couponCode="CUP20"),pendingStampReward=premioDeCafe)
        server.enqueue(response(409,conductaDelRechazo409(40)))
        val r=vm().cobrarConSaldo(identified,8000)
        assertTrue("$r",r is DesenlaceDeCobro.Rechazado)
        assertEquals("con el cupón el SERVIDOR dijo \$40",4000,cart.stampRewardCents)
        assertNotNull("el cupón sigue en la venta",cart.orderDiscount)

        val sinCupon=cart.copy(orderDiscount=null)
        assertEquals("sin el cupón la caja vuelve a estimar el café completo, no resta los \$40 de antes",6000,sinCupon.stampRewardCents)
    }

    /** D3: la corrección vale para CUALQUIER tipo de premio y conserva el suyo: un porcentaje reintenta con lo que dijo el SERVIDOR. */
    @Test fun d3UnPremioDePorcentajeReintentaConElMontoCorregidoSinRepetirElRechazo()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=9000)),
            pendingStampReward=com.avoqado.pos.loyalty.data.PremioPorAplicar("rw1","10 %","PERCENTAGE",10.0))
        assertEquals("el estimado es el 10 % de \$90",900,cart.stampRewardCents)
        server.enqueue(response(409,conductaDelRechazo409(8)))
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Rechazado)
        val primera=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals(900,primera.getValue("stampRewardExpectedDiscount").jsonPrimitive.int)
        assertEquals("el premio conserva su tipo","PERCENTAGE",cart.pendingStampReward?.tipo)
        assertEquals("la venta vuelve con lo que dijo el SERVIDOR",800,cart.stampRewardCents)

        server.enqueue(response())
        assertTrue(vm().cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        val segunda=Json.parseToJsonElement(server.takeRequest(1,TimeUnit.SECONDS)!!.body.readUtf8()).jsonObject
        assertEquals("el reintento declara los \$8 y no repite el 409",800,segunda.getValue("stampRewardExpectedDiscount").jsonPrimitive.int)
    }
    @Test fun unCobroQueEmpezoAntesNoSeMandaSiCambioLaVenta()=runTest {
        val subject=vm();cart=cart.copy(creacionIncierta="creation-in-flight")
        val r=subject.cobrarConSaldo(identified,8000);assertEquals(DesenlaceDeCobro.NoSalio(TextosDeTarjetas.VENTA_LOCAL_SIN_COBROS),r)
        assertEquals(0,server.requestCount);assertEquals(0,cleared)
    }
    @Test fun otroCobroLocalBloqueaSoloSaldo()=runTest {
        val subject=vm("o");store.guardar(active())
        assertEquals(FilaDeLaCaja.T13,subject.conductaDeSaldo().fila)
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.NoSalio);assertEquals(0,server.requestCount)
    }
    /** D12: el cobro de una cuenta hecho con la copia es sólo efectivo puro: el saldo de regalo no se abre ni se cobra. */
    @Test fun desdeLaCopiaNoSeCobraConSaldoDeRegalo()=runTest {
        val subject=vm("o")
        assertTrue("control: el mismo cobro NORMAL sí ofrece el saldo",subject.conductaDeSaldo().habilitada)
        subject.startPaymentFlow(cart,resumeOrderId="o",origen=com.avoqado.pos.payment.domain.OrigenDelCobro.CUENTA_ABIERTA_DESDE_LA_COPIA)
        val fila=subject.conductaDeSaldo()
        assertFalse(fila.visible);assertFalse(fila.habilitada)
        assertFalse(subject.abrirSaldoDesdeConsultar(identified, subject.toqueActual) { fail("no abre la hoja del saldo") })
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.NoSalio)
        assertEquals(0,server.requestCount)
    }
    /** Ronda 1 (Minor 3c): un pedido de Rappi en efectivo tampoco abre ni cobra el saldo de regalo (antes sólo la pantalla lo escondía). */
    @Test fun rappiEnEfectivoNoSeCobraConSaldoDeRegalo()=runTest {
        for (origen in listOf(com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO,
                com.avoqado.pos.payment.domain.OrigenDelCobro.PEDIDO_DE_PLATAFORMA_EFECTIVO_SALDO_GUARDADO)) {
            val subject=vm("o")
            assertTrue("control: el mismo cobro NORMAL sí ofrece el saldo",subject.conductaDeSaldo().habilitada)
            subject.startPaymentFlow(cart,resumeOrderId="o",origen=origen)
            val fila=subject.conductaDeSaldo()
            assertFalse("$origen",fila.visible);assertFalse("$origen",fila.habilitada)
            assertFalse(subject.abrirSaldoDesdeConsultar(identified, subject.toqueActual) { fail("no abre la hoja del saldo") })
            assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.NoSalio)
            assertEquals(0,server.requestCount)
            subject.viewModelScope.cancel()
        }
    }

    @Test fun marcarFalseNoVaciaNiManda()=runTest {
        val disk=spyk(storage);var writes=0
        every {disk.escribirSolicitudesDeTarjeta(any())} answers {if(++writes==2) false else callOriginal()}
        store=SolicitudesDeTarjetaStore(disk);local=CobrosLocalesDeLaCuenta(dao,disk,store)
        coordinator=CobroConSaldoCoordinator(repo,store,disk,local)
        val subject=vm();val r=subject.cobrarConSaldo(identified,8000)
        assertTrue(r is DesenlaceDeCobro.NoSalio);assertEquals(0,cleared);assertFalse(cart.isEmpty);assertEquals(0,server.requestCount)
    }
    @Test fun quitarFalseNoRestauraLaVenta()=runTest {
        store=spyk(store);every {store.reservarEntrega(any())} returns false
        coordinator=CobroConSaldoCoordinator(repo,store,storage,local)
        val subject=vm();server.enqueue(response(409,"""{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
        subject.cobrarConSaldo(identified,8000)
        assertEquals(0,restored);assertEquals(1,cleared);assertNotNull(store.delNegocio("a").single().foto)
    }
    @Test fun t2ConRestoQuedaPorTerminarSinFotoNiCarrito()=runTest {
        val subject=vm("o");server.enqueue(response(body=success(20)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        assertEquals(1,cleared);assertTrue(cart.isEmpty)
        val row=store.delNegocio("a").single();assertTrue(row.porTerminar);assertTrue(row.deMostrador);assertNull(row.foto);assertEquals("",row.cuerpo)
        assertEquals(0,restored)
    }
    @Test fun retryConsultaLaMismaLlaveAntesDeReenviar()=runTest {
        val subject=vm();server.enqueue(response(429,"""{"code":"RATE_LIMITED","message":"Too many requests","retryAfter":0}"""))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Reintentable)
        val first=server.takeRequest(1,TimeUnit.SECONDS)!!;val body=first.body.readUtf8()
        val row=store.delNegocio("a").single();assertEquals(body,row.cuerpo)
        server.enqueue(response(body="""{"success":true,"data":{"found":false}}"""));server.enqueue(response())
        assertTrue(subject.reintentarSaldo() is DesenlaceDeCobro.Cobrado)
        val get=server.takeRequest(1,TimeUnit.SECONDS)!!;val replay=server.takeRequest(1,TimeUnit.SECONDS)!!
        assertEquals("GET",get.method);assertTrue(get.path!!.endsWith("/payments/"+row.llave));assertEquals(body,replay.body.readUtf8());assertEquals(1,cleared)
    }
    @Test fun tocarPagarDosVecesMandaUnaSolaSolicitud()=runTest {
        val subject=vm("o");val gate=CompletableDeferred<List<com.avoqado.pos.core.data.local.database.PendingPaymentEntity>>()
        coEvery {dao.forVenue(any())} coAnswers {gate.await()}
        server.enqueue(response());val first=async {subject.cobrarConSaldo(identified,8000)};runCurrent()
        assertEquals(DesenlaceDeCobro.Incierto,subject.cobrarConSaldo(identified,8000))
        gate.complete(emptyList());assertTrue(first.await() is DesenlaceDeCobro.Cobrado);assertEquals(1,server.requestCount)
    }
    @Test fun activeRedeemQueLlegoDespuesDeElegirEfectivoLoBloquea()=runTest {
        val subject=vm("o");subject.selectPaymentMethod(com.avoqado.pos.payment.data.model.PaymentMethod.CASH)
        store.guardar(active());subject.processCashPayment(10000)
        val state=subject.state.value
        assertTrue(state is com.avoqado.pos.payment.data.model.PaymentFlowState.Error)
        assertEquals(TextosDeTarjetas.COMPROBANDO_COBRO,(state as com.avoqado.pos.payment.data.model.PaymentFlowState.Error).message)
    }
    @Test fun redeemLlegaEntreToqueYReservaDeEfectivoNoReservaNiManda()=runTest {
        alCalcularEfectivo={assertTrue(store.guardar(active()))}
        val subject=vm("o",efectivoReal=true)
        subject.processCashPayment(10000)
        runCurrent()
        assertEquals(0,reservas)
        assertEquals(0,server.requestCount)
        assertEquals(TextosDeTarjetas.COMPROBANDO_COBRO,(subject.state.value as? com.avoqado.pos.payment.data.model.PaymentFlowState.Error)?.message)
    }
    @Test fun redeemLlegaEntreToqueYPostDeTerminalNoManda()=runTest {
        alCrearOrden={assertTrue(store.guardar(active()))}
        val subject=vm()
        subject.selectPaymentMethod(com.avoqado.pos.payment.data.model.PaymentMethod.CARD)
        subject.selectTerminalAndPay("terminal")
        runCurrent()
        coVerify(exactly=0) { terminal.sendPaymentToTerminal(any(),any(),any(),any(),any(),any(),any()) }
    }
    @Test fun rechazoT1YEfectivoUsanLaIdentidadRestauradaConUnaOrden()=runTest {
        val subject=vm(efectivoReal=true)
        val anterior=cart.identidadDeVenta
        server.enqueue(response(409,"""{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
        subject.cobrarConSaldo(identified,8000)
        val nueva=cart.identidadDeVenta
        assertNotEquals(anterior,nueva)
        server.takeRequest(1,TimeUnit.SECONDS)
        server.enqueue(response(201,"""{"success":true,"data":{"id":"cash-order","orderNumber":"ORD-CASH","total":100}}"""))
        server.enqueue(response(200,"""{"success":true,"data":{"id":"cash-payment","remainingBalance":0,"orderPaymentStatus":"PAID"}}"""))
        subject.processCashPayment(10000)
        runCurrent()
        // Esperar el IO real del repositorio; nunca avanzar un reloj que tiene un poll infinito.
        withContext(Dispatchers.IO) {
            val creacion=server.takeRequest(5,TimeUnit.SECONDS)
            assertNotNull(creacion)
            assertTrue(creacion!!.path!!.endsWith("/orders"))
            val pago=server.takeRequest(5,TimeUnit.SECONDS)
            assertNotNull(pago)
            assertTrue(pago!!.path!!.contains("/orders/cash-order/"))
        }
        assertEquals(3,server.requestCount)
        assertEquals(1,reservas)
        assertEquals(nueva,cart.identidadDeVenta)
    }
    @Test fun otroPagoLocalNoBloqueaLosMediosNormales()=runTest {
        val subject=vm("o")
        coEvery {dao.forVenue(any())} returns listOf(mockk(relaxed=true){every {orderId} returns "o";every {syncStatus} returns "PENDING"})
        assertEquals(TextosDeTarjetas.COBRO_SIN_SINCRONIZAR,subject.conductaDeSaldo().motivo)
        subject.selectPaymentMethod(com.avoqado.pos.payment.data.model.PaymentMethod.CASH)
        assertTrue(subject.state.value is com.avoqado.pos.payment.data.model.PaymentFlowState.CollectingCashAmount)
    }
    /**
     * D5 · B1, acuerdo (b) con la dueña de la puerta del efectivo (`docs/audit/2026-11-11-mesas-cobro-sin-red/acuerdos-con-duenas.md`):
     * un abono en efectivo de una mesa del servidor cobrada por la cola de mesas queda pendiente; después, el saldo de regalo NUNCA
     * cubre lo que ya cubre la cola: sin red, con la red de vuelta en la misma pantalla, y con la mesa reabierta normal (sin la
     * bandera) mientras el abono no suba. `conductaDeSaldo` conserva el default de `hayPendiente` (incluye la cola de mesas).
     */
    @Test fun b1AbonoEnEfectivoPendienteYDespuesSaldoNuncaCubreLoDeLaCola()=runTest {
        val cola=mockk<com.avoqado.pos.core.data.sync.SyncOutbox>(relaxed=true)
        val abonos=mutableListOf<JsonObject>()
        coEvery { cola.enqueue(any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any()) } answers {
            if (secondArg<String>()=="PAY_CASH") abonos += thirdArg<JsonObject>(); arg<String>(3) }
        coEvery { cola.trabajoSinResolverDeLaOrden(any(),any()) } answers {
            if (abonos.isNotEmpty() && "o" in secondArg<Set<String>>()) com.avoqado.pos.core.data.sync.TrabajoSinResolver(1,0,setOf("PAY_CASH"),4000)
            else com.avoqado.pos.core.data.sync.TrabajoSinResolver(0,0,emptySet(),0) }
        local=CobrosLocalesDeLaCuenta(dao,storage,store,cola);coordinator=CobroConSaldoCoordinator(repo,store,storage,local)
        val mesa=TableSession.Active("t","1",null,"o","ORD",1,10000,TableSession.Mode.PAYING,cobroSinRed=true)
        session.start(mesa)
        server.enqueue(response(503,"{}")) // si el abono saliera por /pay (sin B1), que no se quede esperando al servidor
        fun cuenta(cents:Int)=CartState(items=listOf(CartItem(id="cuenta",type=CartItemType.ProductItem("catalog"),name="Cuenta",unitPrice=cents)))
        cart=cuenta(4000) // el abono: $40 de una cuenta de $100
        val abono=vm("o",efectivoReal=true,colaDeMesas=cola)
        assertEquals("con red, la mesa por la cola de mesas no ofrece saldo",FilaDeLaCaja.T3,abono.conductaDeSaldo().fila)
        connected.value=false
        abono.selectPaymentMethod(com.avoqado.pos.payment.data.model.PaymentMethod.CASH)
        abono.processCashPayment(4000)
        withContext(Dispatchers.Default) { withTimeoutOrNull(5000) {
            while (abono.state.value !is com.avoqado.pos.payment.data.model.PaymentFlowState.Success) delay(10) } }
        assertEquals("el abono es UN PAY_CASH en la cola de mesas, con el id real",listOf("o"),abonos.map { it["orderId"]?.jsonPrimitive?.content })
        val pedidos=server.requestCount

        // El siguiente cobro de la misma mesa, sin red: saldo en gris y nada sale.
        session.start(mesa.copy(totalCents=6000))
        cart=cuenta(6000)
        val resto=vm("o",colaDeMesas=cola)
        assertFalse(resto.conductaDeSaldo().habilitada)
        assertTrue(resto.cobrarConSaldo(identified,6000) is DesenlaceDeCobro.NoSalio)
        // Vuelve la red con la pantalla abierta: sigue en gris.
        connected.value=true
        assertFalse(resto.conductaDeSaldo().habilitada)
        assertTrue(resto.cobrarConSaldo(identified,6000) is DesenlaceDeCobro.NoSalio)
        // La mesa reabierta normal (sin la bandera), con red y el abono todavía en la cola: «hay un cobro sin sincronizar».
        session.start(mesa.copy(totalCents=6000,cobroSinRed=false))
        val reabierta=vm("o",colaDeMesas=cola)
        assertEquals(TextosDeTarjetas.COBRO_SIN_SINCRONIZAR,reabierta.conductaDeSaldo().motivo)
        assertTrue(reabierta.cobrarConSaldo(identified,6000) is DesenlaceDeCobro.NoSalio)
        assertEquals("ningún cobro con saldo salió al servidor",pedidos,server.requestCount)
    }
    @Test fun entregaSinConfirmarBloqueaEfectivoTerminalYSaldo()=runTest {
        val subject=vm(efectivoReal=true)
        val fila=SolicitudDeTarjeta(tipo="GIFT_CARD_REDEEM",llave="entrega",venueId="a",creadaEn=1,
            cuerpo="",nuevaCuenta=true,porRecuperar=true,foto="{}")
        assertTrue(store.guardar(fila));assertTrue(store.reservarEntrega("entrega"))
        subject.selectPaymentMethod(com.avoqado.pos.payment.data.model.PaymentMethod.CASH)
        assertEquals(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR,(subject.state.value as? com.avoqado.pos.payment.data.model.PaymentFlowState.Error)?.message)
        subject.processCashPayment(10000);subject.selectTerminalAndPay("terminal");runCurrent()
        assertEquals(0,reservas);assertEquals(0,server.requestCount)
        coVerify(exactly=0) {terminal.sendPaymentToTerminal(any(),any(),any(),any(),any(),any(),any())}
        assertEquals(DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR),subject.cobrarConSaldo(identified,8000))
    }
    @Test fun Q101EntregaActualizaSnapshotDelHostSinOtraApertura()=runTest {
        val subject=vm();var host=cart
        subject.startPaymentFlow(host,apertura="una-apertura")
        subject.configurarSaldo(ventaViva={cart},foto={cart.aFoto(null)},vaciar={cart=CartState()},
            restaurar={photo ->photo.aCartState().also {cart=it}},alRestaurarSnapshot={host=it})
        val anterior=host.identidadDeVenta
        server.enqueue(response(409,"""{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
        subject.cobrarConSaldo(identified,8000)
        assertNotEquals(anterior,cart.identidadDeVenta)
        assertEquals("El host debe fotografiar la identidad entregada en el mismo acto",cart,host)
        assertTrue(subject.esElCobroEnCurso("una-apertura"))
        subject.startPaymentFlow(host,apertura="una-apertura")
        assertEquals(10000,subject.buildPaymentContext().totalCents)
    }
    @Test fun exitoConSaldoEntregaElRestoRealYSuReciboSinReconciliarElCarrito()=runTest {
        val subject=vm();server.enqueue(response(body=success(20)))
        subject.cobrarConSaldo(identified,8000)
        val completion=subject.consumeCompletion()
        assertNotNull("El saldo usa la misma entrega de resultado que los otros medios",completion)
        assertEquals("o",completion?.orderId);assertEquals(2000,completion?.remainingBalanceCents)
        assertNull(subject.consumeCompletion())
        assertTrue(cart.isEmpty);assertEquals(0,restored)
    }

    @Test fun regresarElSaldoSeOfreceTrasReiniciarPorCobrosConSaldo() = runTest {
        val sujeto = vm(orderId = "o")
        assertTrue(sujeto.ofreceRegresarSaldo(1, pagada = false))
        assertFalse(sujeto.ofreceRegresarSaldo(0, pagada = false))
        assertFalse(sujeto.ofreceRegresarSaldo(1, pagada = true))
    }
    @Test fun alVolverLaRedElDialogoDeRegresoYaNoDiceSinConexion() = runTest {
        for (senal in listOf(connected, reachable)) {
            val sujeto = vm(orderId = "o")
            assertTrue(sujeto.prepararRegresoDeSaldo("o", 1, false))
            senal.value = false; runCurrent()
            assertFalse(sujeto.regresarSaldoYCancelar())
            assertEquals(TextosDeTarjetas.SIN_RED, sujeto.cancelFailure.value)
            senal.value = true; runCurrent()
            assertNull("Ya hay red: el aviso del intento anterior ya no es cierto", sujeto.cancelFailure.value)
        }
    }
    @Test fun regresarSaldoEnMesaAjenaDiceDeQuienEs() = runTest {
        val sujeto = vm(orderId = "o")
        assertTrue(sujeto.prepararRegresoDeSaldo("o", 1, false))
        server.enqueue(MockResponse().setResponseCode(403).setHeader("Content-Type", "application/json")
            .setBody("""{"code":"TABLE_OWNED_BY_OTHER","message":"Solo Ana puede modificar esta mesa"}"""))
        assertFalse(sujeto.regresarSaldoYCancelar())
        assertEquals("Solo Ana puede modificar esta mesa", sujeto.cancelFailure.value)
    }
    @Test fun alVolverLaRedUnRechazoDelServidorSeQueda() = runTest {
        val sujeto = vm(orderId = "o")
        assertTrue(sujeto.prepararRegresoDeSaldo("o", 1, false))
        server.enqueue(MockResponse().setResponseCode(409).setHeader("Content-Type", "application/json")
            .setBody("""{"success":false,"code":"ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE","message":"Ocupada"}"""))
        assertFalse(sujeto.regresarSaldoYCancelar())
        connected.value = false; runCurrent()
        connected.value = true; runCurrent()
        assertEquals("El motivo del servidor no depende de la red", "Ocupada", sujeto.cancelFailure.value)
    }
    @Test fun regresarElSaldoUsaUnaLlavePorDialogoYNoDuplicaConOtraVenta() = runTest {
        val sujeto = vm(orderId = "o")
        assertTrue("Debe preparar el diálogo de la cuenta canónica", sujeto.prepararRegresoDeSaldo("o", 1, false))
        server.enqueue(MockResponse().setResponseCode(409).setHeader("Content-Type", "application/json")
            .setBody("""{"success":false,"code":"ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE","message":"Ocupada"}"""))
        assertFalse(sujeto.regresarSaldoYCancelar())
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"success":true,"data":{"cancelled":true}}"""))
        assertTrue(sujeto.regresarSaldoYCancelar())
        val a = server.takeRequest(2, TimeUnit.SECONDS)!!; val b = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertTrue(a.path!!.endsWith("/orders/o/gift-balance-return-and-cancel"))
        val cuerpo = a.body.readUtf8(); assertEquals(cuerpo, b.body.readUtf8())
        val key = Json.parseToJsonElement(cuerpo).jsonObject["operationKey"]!!.jsonPrimitive.content
        assertTrue(key.length in 8..128)
        assertTrue(sujeto.prepararRegresoDeSaldo("otra", 1, false))
        preferences.values["venueId"] = "b"
        assertFalse(sujeto.regresarSaldoYCancelar()); assertEquals(2, server.requestCount)
        preferences.values["venueId"] = "a"
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"success":true,"data":{"cancelled":true}}"""))
        assertTrue(sujeto.regresarSaldoYCancelar())
        val c = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertTrue(c.path!!.endsWith("/orders/otra/gift-balance-return-and-cancel"))
        assertNotEquals(cuerpo, c.body.readUtf8())
    }


    @Test fun elCierreEsperaLaRespuestaDeEfectivoSuspendidaAntesDeSoltarMain() = runTest {
        val dentro = java.util.concurrent.CountDownLatch(1)
        val liberar = java.util.concurrent.CountDownLatch(1)
        antesDeRecibirEfectivo = { dentro.countDown(); check(liberar.await(5, TimeUnit.SECONDS)) }
        val sujeto = vm(efectivoReal = true)
        val trabajo = sujeto.viewModelScope.coroutineContext[Job]!!
        server.enqueue(response(201,"""{"success":true,"data":{"id":"cash-order","orderNumber":"ORD-CASH","total":100}}"""))
        server.enqueue(response(200,"""{"success":true,"data":{"id":"cash-payment","remainingBalance":0,"orderPaymentStatus":"PAID"}}"""))
        try {
            sujeto.processCashPayment(10000); runCurrent()
            withContext(Dispatchers.IO) { assertTrue("La respuesta real de efectivo debe estar suspendida", dentro.await(5, TimeUnit.SECONDS)) }
            assertEquals(2, server.requestCount)
            val cierre = async(start = CoroutineStart.UNDISPATCHED) { cerrarScopes() }
            runCurrent()
            assertFalse("El teardown no puede soltar Main mientras la respuesta sigue en IO", cierre.isCompleted)
            liberar.countDown()
            withContext(Dispatchers.Default) { withTimeout(5000) { cierre.await() } }
            assertTrue("Todos los hijos propios terminaron antes de resetMain/shutdown", trabajo.isCompleted)
        } finally {
            liberar.countDown()
            withContext(Dispatchers.Default) { withTimeout(5000) { trabajo.cancelAndJoin() } }
        }
    }

    @Test fun dialogoDeRegresoDeMesaRevalidaOrdenNegocioYEpocaAntesDelPost() = runTest {
        val llamadas = mutableListOf<Int>()
        for (caso in listOf("orden", "negocio", "epoca")) {
            session.clear(); session.sincronizarContexto("staff", "a")
            val original = TableSession.Active("t", "1", null, "o", "ORD", 1, 10000, TableSession.Mode.ORDERING)
            session.start(original, "a")
            val sujeto = vm(orderId = "o")
            assertTrue(sujeto.prepararRegresoDeSaldo("o", 1, false))
            when (caso) {
                "orden" -> session.start(original.copy(orderId = "otra"), "a")
                "negocio" -> session.sincronizarContexto("staff", "otra")
                else -> { session.clear(); session.sincronizarContexto("staff", "a"); session.start(original, "a") }
            }
            val antes = server.requestCount
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"success":true,"data":{"cancelled":true}}"""))
            sujeto.regresarSaldoYCancelar()
            llamadas += server.requestCount - antes
        }
        assertEquals("Un diálogo viejo de Mesas no manda después de cambiar el contexto", listOf(0, 0, 0), llamadas)
    }

    @Test fun regresoDeMesaVigenteConservaLaLlaveEntreReintentos() = runTest {
        session.sincronizarContexto("staff", "a")
        session.start(TableSession.Active("t", "1", null, "o", "ORD", 1, 10000, TableSession.Mode.ORDERING), "a")
        val sujeto = vm(orderId = "o")
        assertTrue(sujeto.prepararRegresoDeSaldo("o", 1, false))
        server.enqueue(MockResponse().setResponseCode(409).setHeader("Content-Type", "application/json")
            .setBody("""{"success":false,"message":"Ocupada"}"""))
        assertFalse(sujeto.regresarSaldoYCancelar())
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"success":true,"data":{"cancelled":true}}"""))
        assertTrue(sujeto.regresarSaldoYCancelar())
        val a = server.takeRequest(2, TimeUnit.SECONDS)!!; val b = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals(a.body.readUtf8(), b.body.readUtf8())
        assertTrue(b.path!!.endsWith("/orders/o/gift-balance-return-and-cancel"))
        assertEquals(2, server.requestCount)
    }

    @Test fun r17T1EnVueloRemontadoNoPermiteReservarNiEnviarEfectivo() = runTest {
        val retenido = java.util.concurrent.CountDownLatch(1)
        val liberar = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path!!.endsWith("/gift-cards/pay-new-order")) {
                    retenido.countDown(); check(liberar.await(8, TimeUnit.SECONDS))
                    return response(503, "{\"message\":\"temporal\"}")
                }
                return response(201, """{"success":true,"data":{"id":"segunda","orderNumber":"SEG","total":100}}""")
            }
        }
        val original = cart
        val sujeto = vm(efectivoReal = true)
        sujeto.startPaymentFlow(original, apertura = "r17-misma-apertura")
        val saldo = async { sujeto.cobrarConSaldo(identified, 8000) }
        runCurrent()
        try {
            withContext(Dispatchers.IO) { assertTrue(retenido.await(5, TimeUnit.SECONDS)) }
            assertTrue(store.delNegocio("a").single().mandado)
            // El composable recreado pierde su hoja; el ViewModel y la apertura sobreviven.
            sujeto.startPaymentFlow(original, apertura = "r17-misma-apertura")
            sujeto.selectPaymentMethod(com.avoqado.pos.payment.data.model.PaymentMethod.CASH)
            sujeto.processCashPayment(10000); runCurrent()
            withContext(Dispatchers.IO) { Thread.sleep(250) }
            runCurrent()
            assertEquals("No reservar otro cobro mientras T1 sigue en vuelo", 0, reservas)
            assertEquals("Sólo el POST original de saldo", 1, server.requestCount)
            assertEquals(TextosDeTarjetas.COMPROBANDO_COBRO,
                (sujeto.state.value as? com.avoqado.pos.payment.data.model.PaymentFlowState.Error)?.message)
        } finally {
            liberar.countDown()
            saldo.await()
        }
    }


    @Test fun r18ReintentarEntregaAMismaAperturaYEfectivoVaciaLaVenta() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            cart = carrito.cartState.value
            var host = cart
            val subject = vm(efectivoReal = true)
            subject.startPaymentFlow(host, apertura = "r18-misma-apertura")
            subject.configurarSaldo(ventaViva = { carrito.cartState.value }, foto = { carrito.fotoDeLaVenta() },
                vaciar = { carrito.clearCart(); cart = carrito.cartState.value },
                restaurar = { foto ->
                    if (!carrito.restaurarFoto(foto)) null else carrito.cartState.value.also { cart = it }
                }, alRestaurarSnapshot = { host = it })
            val anterior = host.identidadDeVenta
            server.enqueue(response(503, """{"message":"temporal"}"""))
            assertTrue(subject.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Incierto)
            val primero = server.takeRequest(1, TimeUnit.SECONDS)!!
            val bytes = primero.body.readUtf8()
            val llave = store.delNegocio("a").single().llave
            server.enqueue(response(200, """{"success":true,"data":{"found":false}}"""))
            server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
            assertTrue(subject.reintentarSaldo() is DesenlaceDeCobro.Rechazado)
            val consulta = server.takeRequest(1, TimeUnit.SECONDS)!!
            val reenvio = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("GET", consulta.method)
            assertTrue(consulta.path!!.endsWith("/payments/$llave"))
            assertEquals(bytes, reenvio.body.readUtf8())
            assertNotEquals("Reintentar entrega identidad nueva a ESTA apertura", anterior, carrito.cartState.value.identidadDeVenta)
            assertEquals(carrito.cartState.value, host)
            assertTrue(subject.esElCobroEnCurso("r18-misma-apertura"))
            assertTrue(store.delNegocio("a").isEmpty())
            assertEquals(10000, subject.buildPaymentContext().totalCents)
            assertEquals(3, server.requestCount)
            assertEquals(0, reservas)
            server.enqueue(response(201, """{"success":true,"data":{"id":"cash-order","orderNumber":"ORD-CASH","total":100}}"""))
            server.enqueue(response(200, """{"success":true,"data":{"id":"cash-payment","remainingBalance":0,"orderPaymentStatus":"PAID"}}"""))
            subject.processCashPayment(10000)
            withContext(Dispatchers.Default) {
                withTimeout(5000) {
                    while (subject.state.value !is com.avoqado.pos.payment.data.model.PaymentFlowState.Success) delay(10)
                }
            }
            val completion = subject.consumeCompletion()!!
            assertEquals(host.identidadDeVenta, completion.identidadDeVenta)
            assertEquals("cash-order", completion.orderId)
            assertEquals(1, reservas)
            val aplicado = carrito.aplicarCobroConfirmado(completion.splitType, completion.paidItemIds,
                completion.remainingBalanceCents, identidadDeVentaDelCobro = completion.identidadDeVenta)
            assertTrue(aplicado.aplicadoAlCarritoActual)
            assertTrue(carrito.cartState.value.isEmpty)
            val crear = server.takeRequest(1, TimeUnit.SECONDS)!!
            val pagar = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertTrue(crear.path!!.endsWith("/orders"))
            assertTrue(pagar.path!!.contains("/orders/cash-order/"))
            assertEquals(5, server.requestCount)
            assertNull(subject.consumeCompletion())
        } finally {
            val trabajo = carrito.viewModelScope.coroutineContext[Job]!!
            trabajo.cancel(); trabajo.join()
        }
    }

    @Test fun r18ResolutorSinPantallaConservaFotoPorRecuperar() = runTest {
        val subject = vm()
        server.enqueue(response(503, """{"message":"temporal"}"""))
        assertTrue(subject.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Incierto)
        val fila = store.delNegocio("a").single()
        server.enqueue(response(200, """{"success":true,"data":{"found":false}}"""))
        server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
        assertTrue(coordinator.resolver(fila.llave) is DesenlaceDeCobro.Rechazado)
        assertTrue(cart.isEmpty)
        assertEquals(0, restored)
        val pendiente = store.delNegocio("a").single()
        assertTrue(pendiente.porRecuperar)
        assertEquals(fila.foto, pendiente.foto)
        assertEquals(0, reservas)
        assertEquals(3, server.requestCount)
    }

    @Test fun r21FondoRecuperaConAperturaVivaRemontaYCobraUnaVez() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            cart = carrito.cartState.value
            val original = cart.identidadDeVenta
            val subject = vm(efectivoReal = true)
            subject.startPaymentFlow(cart, apertura = "r21-apertura-viva")
            subject.configurarSaldo(ventaViva = { carrito.cartState.value }, foto = carrito::fotoDeLaVenta,
                vaciar = { carrito.clearCart(); cart = carrito.cartState.value },
                restaurar = { foto -> if (carrito.restaurarFoto(foto)) carrito.cartState.value else null })
            subject.vincularRecuperacionDeFoto(carrito::observarRestauracionDeFoto)
            server.enqueue(response(503, """{"message":"temporal"}"""))
            assertTrue(subject.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Incierto)
            val primero = server.takeRequest(1, TimeUnit.SECONDS)!!
            val bytes = primero.body.readUtf8()
            val llave = store.delNegocio("a").single().llave
            server.enqueue(response(200, """{"success":true,"data":{"found":false}}"""))
            server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
            val fondo = ResolutorDeSolicitudesDeTarjeta(repo, store, storage, network, coordinator)
            fondo.resolverAhora()
            assertEquals(llave, fondo.porRecuperar.value.single().llave)
            assertTrue(carrito.cartState.value.isEmpty)
            val recuperar = com.avoqado.pos.giftcards.presentation.RecuperacionDeSaldoViewModel(store, storage, coordinator, local)
            try {
                assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar(llave, carrito))
                cart = carrito.cartState.value
                assertNotEquals(original, cart.identidadDeVenta)
                assertTrue(store.delNegocio("a").isEmpty())
                assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
                assertEquals(bytes, server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
                // Remontaje de la misma apertura: el VM sigue vivo aunque desapareciera la hoja.
                subject.startPaymentFlow(cart, apertura = "r21-apertura-viva")
                server.enqueue(response(201, """{"success":true,"data":{"id":"cash-order","orderNumber":"ORD-CASH","total":100}}"""))
                server.enqueue(response(200, """{"success":true,"data":{"id":"cash-payment","remainingBalance":0,"orderPaymentStatus":"PAID"}}"""))
                subject.processCashPayment(10000)
                withContext(Dispatchers.Default) {
                    withTimeout(5000) {
                        while (subject.state.value !is com.avoqado.pos.payment.data.model.PaymentFlowState.Success) delay(10)
                    }
                }
                val completion = subject.consumeCompletion()!!
                assertEquals(1, reservas)
                assertEquals(5, server.requestCount)
                val crear = server.takeRequest(1, TimeUnit.SECONDS)!!
                val pagar = server.takeRequest(1, TimeUnit.SECONDS)!!
                assertTrue(crear.path!!.endsWith("/orders"))
                assertTrue(pagar.path!!.contains("/orders/cash-order/"))
                val aplicado = carrito.aplicarCobroConfirmado(completion.splitType, completion.paidItemIds,
                    completion.remainingBalanceCents, identidadDeVentaDelCobro = completion.identidadDeVenta)
                assertTrue("H1: el efectivo de la apertura remontada debe consumir ESTA venta recuperada", aplicado.aplicadoAlCarritoActual)
                assertTrue(carrito.cartState.value.isEmpty)
                assertEquals(cart.identidadDeVenta, completion.identidadDeVenta)
                assertNull(subject.consumeCompletion())
            } finally {
                val trabajo = recuperar.viewModelScope.coroutineContext[Job]!!
                trabajo.cancel(); trabajo.join()
            }
        } finally { cerrarR21(carrito) }
    }

    private fun enlazarR21(subject: PaymentFlowViewModel,
        carrito: com.avoqado.pos.pos.presentation.cart.CartViewModel, despuesDeRestaurar: () -> Unit = {}) {
        subject.configurarSaldo(ventaViva = { carrito.cartState.value }, foto = carrito::fotoDeLaVenta,
            vaciar = { carrito.clearCart(); cart = carrito.cartState.value },
            restaurar = { foto ->
                if (!carrito.restaurarFoto(foto)) null else carrito.cartState.value.also {
                    cart = it; despuesDeRestaurar()
                }
            })
        subject.vincularRecuperacionDeFoto(carrito::observarRestauracionDeFoto)
    }

    private fun duenoR21(carrito: com.avoqado.pos.pos.presentation.cart.CartViewModel,
        apertura: String, efectivoReal: Boolean = false): PaymentFlowViewModel {
        cart = carrito.cartState.value
        return vm(efectivoReal = efectivoReal).also {
            it.startPaymentFlow(cart, apertura = apertura)
            enlazarR21(it, carrito)
        }
    }

    private suspend fun fondoR21(subject: PaymentFlowViewModel): String {
        server.enqueue(response(503, """{"message":"temporal"}"""))
        assertTrue(subject.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Incierto)
        val original = server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()
        val llave = store.delNegocio("a").single().llave
        server.enqueue(response(200, """{"success":true,"data":{"found":false}}"""))
        server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
        val fondo = ResolutorDeSolicitudesDeTarjeta(repo, store, storage, network, coordinator)
        fondo.resolverAhora()
        assertEquals(llave, fondo.porRecuperar.value.single().llave)
        assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
        assertEquals(original, server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
        return llave
    }

    private suspend fun TestScope.cerrarR21(vararg modelos: androidx.lifecycle.ViewModel) {
        val trabajos = modelos.mapNotNull { it.viewModelScope.coroutineContext[Job] }
        trabajos.forEach { it.cancel() }; trabajos.joinAll()
        cerrarScopes()
        // La pantalla del cliente tiene su propio temporizador; se drena con Main aún disponible.
        advanceUntilIdle()
    }

    private fun recuperadorR21() = com.avoqado.pos.giftcards.presentation.RecuperacionDeSaldoViewModel(
        store, storage, coordinator, local)

    @Test fun r21AntesDeRecuperarLaAperturaViejaNoCobraPorOtroMedio() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val subject = duenoR21(carrito, "r21-antes", efectivoReal = true)
            val llave = fondoR21(subject)
            assertTrue(carrito.cartState.value.isEmpty)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = when {
                    request.path!!.endsWith("/orders") -> response(201, """{"success":true,"data":{"id":"cash-order","orderNumber":"ORD-CASH","total":100}}""")
                    else -> response(200, """{"success":true,"data":{"id":"cash-payment","remainingBalance":0,"orderPaymentStatus":"PAID"}}""")
                }
            }
            subject.selectPaymentMethod(com.avoqado.pos.payment.data.model.PaymentMethod.CASH)
            subject.processCashPayment(10000)
            runCurrent()
            withContext(Dispatchers.Default) { delay(250) }; runCurrent()
            assertEquals("La foto pendiente no habilita efectivo sobre una identidad vaciada", 0, reservas)
            subject.selectTerminalAndPay("terminal")
            subject.confirmPayment()
            subject.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(
                com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
            subject.cobrarConSaldo(identified, 8000)
            runCurrent()
            withContext(Dispatchers.Default) { delay(250) }; runCurrent()
            assertEquals(0, reservas)
            assertEquals(3, server.requestCount)
            coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) }
            assertTrue(store.delNegocio("a").single { it.llave == llave }.porRecuperar)
        } finally { cerrarR21(carrito) }
    }

    @Test fun r21DosAperturasVivasQuedanInvalidasAlRecuperar() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val recuperar = recuperadorR21()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val uno = duenoR21(carrito, "r21-uno", efectivoReal = true)
            val dos = duenoR21(carrito, "r21-dos", efectivoReal = true)
            val llave = fondoR21(uno)
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar(llave, carrito))
            assertFalse("No puede sobrevivir el primer snapshot cobrable", uno.esElCobroEnCurso("r21-uno"))
            assertFalse("Tampoco otro VM que vio los mismos artículos", dos.esElCobroEnCurso("r21-dos"))
            assertNull(uno.consumeCompletion()); assertNull(dos.consumeCompletion())
            for (subject in listOf(uno, dos)) {
                subject.processCashPayment(10000); subject.selectTerminalAndPay("terminal")
                subject.confirmManualChoice(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(
                    com.avoqado.pos.payment.domain.ManualPaymentMethod.TRANSFER))
                assertEquals(DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR), subject.cobrarConSaldo(identified, 8000))
            }
            runCurrent()
            assertEquals(0, reservas); assertEquals(3, server.requestCount)
            coVerify(exactly = 0) { terminal.sendPaymentToTerminal(any(), any(), any(), any(), any(), any(), any()) }
            uno.startPaymentFlow(carrito.cartState.value, apertura = "r21-uno")
            assertTrue(uno.esElCobroEnCurso("r21-uno")); assertFalse(dos.esElCobroEnCurso("r21-dos"))
            assertEquals(10000, uno.buildPaymentContext().totalCents)
        } finally { cerrarR21(carrito, recuperar) }
    }

    @Test fun r21RestauracionPropiaConservaSuAperturaEInvalidaLaOtra() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val propia = duenoR21(carrito, "r21-propia")
            val otra = duenoR21(carrito, "r21-otra")
            val identidad = carrito.cartState.value.identidadDeVenta
            server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
            assertTrue(propia.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Rechazado)
            assertTrue(propia.esElCobroEnCurso("r21-propia"))
            assertFalse(otra.esElCobroEnCurso("r21-otra"))
            assertNotEquals(identidad, carrito.cartState.value.identidadDeVenta)
            assertEquals(10000, propia.buildPaymentContext().totalCents)
            assertTrue(store.delNegocio("a").isEmpty()); assertEquals(1, server.requestCount)
        } finally { cerrarR21(carrito) }
    }

    @Test fun r21Reintento404InvalidaOtraAperturaYConservaBytes() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val propia = duenoR21(carrito, "r21-404")
            val otra = duenoR21(carrito, "r21-404-otra")
            server.enqueue(response(503, """{"message":"temporal"}"""))
            assertTrue(propia.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Incierto)
            val bytes = server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()
            server.enqueue(response(404, """{"code":"NOT_FOUND","message":"No existe"}"""))
            server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
            assertTrue(propia.reintentarSaldo() is DesenlaceDeCobro.Rechazado)
            assertTrue(propia.esElCobroEnCurso("r21-404")); assertFalse(otra.esElCobroEnCurso("r21-404-otra"))
            assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
            assertEquals(bytes, server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals(3, server.requestCount); assertTrue(store.delNegocio("a").isEmpty())
        } finally { cerrarR21(carrito) }
    }

    @Test fun r21ReusoDeLlaveInvalidaOtraAperturaSinOtraCuenta() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val propia = duenoR21(carrito, "r21-reuso")
            val otra = duenoR21(carrito, "r21-reuso-otra")
            server.enqueue(response(409, """{"code":"IDEMPOTENCY_KEY_REUSED","message":"Ya existe"}"""))
            server.enqueue(response(200, """{"success":true,"data":{"found":false}}"""))
            server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
            assertTrue(propia.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Rechazado)
            assertTrue(propia.esElCobroEnCurso("r21-reuso")); assertFalse(otra.esElCobroEnCurso("r21-reuso-otra"))
            val bytes = server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()
            assertEquals("GET", server.takeRequest(1, TimeUnit.SECONDS)!!.method)
            assertEquals(bytes, server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())
            assertEquals(3, server.requestCount); assertTrue(store.delNegocio("a").isEmpty())
        } finally { cerrarR21(carrito) }
    }

    @Test fun r21ConfirmacionFallidaYDestinoPerdidoInvalidanTambienAlDuenoNuevo() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val recuperar = recuperadorR21()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val primero = duenoR21(carrito, "r21-confirmar-original")
            enlazarR21(primero, carrito, despuesDeRestaurar = { preferences.ok = false })
            server.enqueue(response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}"""))
            assertTrue(primero.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.Rechazado)
            val llave = coordinator.entregaPendienteDelNegocio()!!
            val identidadEntregada = carrito.cartState.value.identidadDeVenta
            assertEquals(10000, carrito.cartState.value.totalCents)
            val segundo = duenoR21(carrito, "r21-confirmar-nuevo", efectivoReal = true)
            segundo.processCashPayment(10000); runCurrent()
            assertEquals(0, reservas); assertEquals(1, server.requestCount)
            // El destino se perdió; la foto durable vuelve a ser recuperable. El segundo VM sigue vivo.
            carrito.clearCart()
            preferences.ok = true
            assertFalse(coordinator.confirmarEntrega(llave))
            assertTrue(store.delNegocio("a").single { it.llave == llave }.porRecuperar)
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar(llave, carrito))
            assertFalse("No basta invalidar al emisor original del POST", segundo.esElCobroEnCurso("r21-confirmar-nuevo"))
            assertFalse(primero.esElCobroEnCurso("r21-confirmar-original"))
            assertNotEquals(identidadEntregada, carrito.cartState.value.identidadDeVenta)
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertTrue(store.delNegocio("a").isEmpty())
            assertTrue(SolicitudesDeTarjeta.reservas(storage.giftCardRequestsJson).isEmpty())
            assertEquals(1, server.requestCount)
        } finally { preferences.ok = true; cerrarR21(carrito, recuperar) }
    }

    @Test fun r21ReservaFallidaYCarritoOcupadoNoInvalidanNiPierdenLaFoto() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val recuperar = recuperadorR21()
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val subject = duenoR21(carrito, "r21-no-entregada")
            val llave = fondoR21(subject)
            val foto = store.delNegocio("a").single().foto
            preferences.ok = false
            assertEquals(Recuperacion.NO_SE_PUDO_SOLTAR, recuperar.recuperar(llave, carrito))
            assertTrue(subject.esElCobroEnCurso("r21-no-entregada")); assertTrue(carrito.cartState.value.isEmpty)
            preferences.ok = true
            carrito.addCustomAmount("Otra venta", 2500)
            assertEquals(Recuperacion.CARRITO_OCUPADO, recuperar.recuperar(llave, carrito))
            assertTrue(subject.esElCobroEnCurso("r21-no-entregada"))
            assertEquals(2500, carrito.cartState.value.totalCents)
            assertEquals(foto, store.delNegocio("a").single().foto)
            carrito.clearCart()
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar(llave, carrito))
            assertFalse(subject.esElCobroEnCurso("r21-no-entregada"))
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertEquals(3, server.requestCount)
        } finally { preferences.ok = true; cerrarR21(carrito, recuperar) }
    }

    @Test fun r21DiarioRecreadoSinDuenoRecuperaFotoSinPost() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val foto = GiftCardsApi.json.encodeToString(FotoDeLaVenta.serializer(), cart.aFoto(null))
        assertTrue(store.guardar(SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = "r21-proceso-muerto",
            venueId = "a", creadaEn = 1, cuerpo = "", nuevaCuenta = true, porRecuperar = true, mandado = true, foto = foto)))
        val reabierto = SolicitudesDeTarjetaStore(storage)
        val nuevoCoordinator = CobroConSaldoCoordinator(repo, reabierto, storage, local)
        val recuperar = com.avoqado.pos.giftcards.presentation.RecuperacionDeSaldoViewModel(reabierto, storage, nuevoCoordinator, local)
        try {
            val vacia = carrito.cartState.value.identidadDeVenta
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar("r21-proceso-muerto", carrito))
            assertNotEquals(vacia, carrito.cartState.value.identidadDeVenta)
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertTrue(reabierto.delNegocio("a").isEmpty()); assertEquals(0, server.requestCount)
        } finally { cerrarR21(carrito, recuperar) }
    }

    @Test fun r21CambiarElVinculoNoInvalidaElCobroDeOtroCarrito() = runTest {
        val fabrica = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }
        val uno = fabrica.createViewModel(); val dos = fabrica.createViewModel()
        try {
            val foto = cart.aFoto(null)
            assertTrue(uno.restaurarFoto(foto)); assertTrue(dos.restaurarFoto(foto))
            val movido = duenoR21(uno, "r21-vinculo-anterior")
            val vecino = duenoR21(dos, "r21-vecino")
            movido.startPaymentFlow(dos.cartState.value, apertura = "r21-vinculo-nuevo")
            enlazarR21(movido, dos)
            uno.clearCart(); assertTrue(uno.restaurarFoto(foto))
            assertTrue(movido.esElCobroEnCurso("r21-vinculo-nuevo"))
            assertTrue(vecino.esElCobroEnCurso("r21-vecino"))
            dos.clearCart(); assertTrue(dos.restaurarFoto(foto))
            assertFalse(movido.esElCobroEnCurso("r21-vinculo-nuevo"))
            assertFalse(vecino.esElCobroEnCurso("r21-vecino"))
            assertEquals(0, server.requestCount)
        } finally { cerrarR21(uno, dos) }
    }

    @Test fun r21NoPublicaLaFotoNiInvalidaSiOtroDuenoNoPuedeSoltar() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val recuperar = recuperadorR21()
        var puedeSoltar = false
        var desvincular: () -> Unit = {}
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val subject = duenoR21(carrito, "r21-dinero-en-vuelo")
            val llave = fondoR21(subject)
            desvincular = carrito.observarRestauracionDeFoto({ puedeSoltar }, { true }, {}).first
            val vacia = carrito.cartState.value.identidadDeVenta
            assertEquals(Recuperacion.CARRITO_OCUPADO, recuperar.recuperar(llave, carrito))
            assertTrue(carrito.cartState.value.isEmpty); assertEquals(vacia, carrito.cartState.value.identidadDeVenta)
            assertTrue(subject.esElCobroEnCurso("r21-dinero-en-vuelo"))
            assertTrue(store.delNegocio("a").single { it.llave == llave }.porRecuperar)
            puedeSoltar = true
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar(llave, carrito))
            assertFalse(subject.esElCobroEnCurso("r21-dinero-en-vuelo"))
            assertEquals(10000, carrito.cartState.value.totalCents); assertEquals(3, server.requestCount)
        } finally { desvincular(); cerrarR21(carrito, recuperar) }
    }

    @Test fun r21OtroCobroEnVueloImpideCrearT1YDuplicarSuFoto() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val entrada = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.endsWith("/orders") -> {
                    response(201, """{"success":true,"data":{"id":"cash-order","orderNumber":"ORD-CASH","total":100}}""")
                }
                request.path!!.endsWith("/gift-cards/pay-new-order") ->
                    response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}""")
                else -> {
                    entrada.countDown(); check(soltar.await(10, TimeUnit.SECONDS))
                    response(200, """{"success":true,"data":{"id":"cash-payment","remainingBalance":0,"orderPaymentStatus":"PAID"}}""")
                }
            }
        }
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val efectivo = duenoR21(carrito, "r21-efectivo-vivo", efectivoReal = true)
            val saldo = duenoR21(carrito, "r21-saldo-vecino")
            val identidad = carrito.cartState.value.identidadDeVenta
            efectivo.processCashPayment(10000)
            assertTrue(withContext(Dispatchers.Default) { entrada.await(5, TimeUnit.SECONDS) })
            assertEquals(DesenlaceDeCobro.NoSalio(TextosDeTarjetas.COMPROBANDO_COBRO), saldo.cobrarConSaldo(identified, 8000))
            assertEquals(identidad, carrito.cartState.value.identidadDeVenta)
            assertFalse(carrito.cartState.value.isEmpty)
            assertTrue(store.delNegocio("a").isEmpty())
            assertEquals(1, reservas); assertEquals(2, server.requestCount)
            soltar.countDown()
            withContext(Dispatchers.Default) {
                withTimeout(5000) {
                    while (efectivo.state.value !is com.avoqado.pos.payment.data.model.PaymentFlowState.Success) delay(10)
                }
            }
            val completion = efectivo.consumeCompletion()!!
            assertTrue(carrito.aplicarCobroConfirmado(completion.splitType, completion.paidItemIds,
                completion.remainingBalanceCents, identidadDeVentaDelCobro = completion.identidadDeVenta).aplicadoAlCarritoActual)
            assertTrue(carrito.cartState.value.isEmpty)
            assertEquals(2, server.requestCount)
        } finally { soltar.countDown(); cerrarR21(carrito) }
    }

    @Test fun r21UnaVentaNuevaNoHeredaElVueloDelCobroAnterior() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val entrada = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        var intento: Deferred<DesenlaceDeCobro>? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path!!.endsWith("/gift-cards/pay-new-order") -> {
                    entrada.countDown(); check(soltar.await(10, TimeUnit.SECONDS))
                    response(409, """{"code":"GIFT_CARD_BLOCKED","message":"Blocked"}""")
                }
                request.path!!.endsWith("/fast") ->
                    response(200, """{"success":true,"data":{"id":"fast-payment","amount":25}}""")
                else -> response(500, """{"message":"Ruta inesperada en control de venta rápida"}""")
            }
        }
        try {
            assertTrue(carrito.restaurarFoto(cart.aFoto(null)))
            val anterior = duenoR21(carrito, "r21-venta-anterior")
            intento = async { anterior.cobrarConSaldo(identified, 8000) }
            assertTrue(withContext(Dispatchers.Default) { entrada.await(5, TimeUnit.SECONDS) })
            assertTrue(carrito.cartState.value.isEmpty)
            carrito.addCustomAmount("Otra venta", 2500)
            val nueva = duenoR21(carrito, "r21-venta-nueva", efectivoReal = true)
            nueva.processCashPayment(2500)
            runCurrent(); withContext(Dispatchers.Default) { delay(250) }; runCurrent()
            assertEquals("Una venta distinta no hereda el vuelo del saldo anterior", 1, reservas)
            withContext(Dispatchers.Default) {
                withTimeout(5000) {
                    while (nueva.state.value !is com.avoqado.pos.payment.data.model.PaymentFlowState.Success) delay(10)
                }
            }
            assertEquals("fast-payment", (nueva.state.value as com.avoqado.pos.payment.data.model.PaymentFlowState.Success).paymentId)
            val completion = nueva.consumeCompletion()!!
            assertTrue(carrito.aplicarCobroConfirmado(completion.splitType, completion.paidItemIds,
                completion.remainingBalanceCents, identidadDeVentaDelCobro = completion.identidadDeVenta).aplicadoAlCarritoActual)
            assertTrue(carrito.cartState.value.isEmpty)
            soltar.countDown()
            assertTrue(intento.await() is DesenlaceDeCobro.Rechazado)
            assertTrue(anterior.esElCobroEnCurso("r21-venta-anterior"))
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertTrue(store.delNegocio("a").isEmpty())
            assertTrue(nueva.esElCobroEnCurso("r21-venta-nueva"))
            assertEquals(2, server.requestCount)
            assertTrue(server.takeRequest(1, TimeUnit.SECONDS)!!.path!!.endsWith("/gift-cards/pay-new-order"))
            val rapido = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertTrue(rapido.path!!.endsWith("/fast"))
            assertEquals(2500.0, Json.parseToJsonElement(rapido.body.readUtf8()).jsonObject.getValue("amount").jsonPrimitive.double, 0.0)
        } finally { soltar.countDown(); intento?.cancelAndJoin(); cerrarR21(carrito) }
    }

    @Test fun r21RecuperarEnOtroNegocioNoTocaAlDuenoAnterior() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val entrada = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        var original: PaymentFlowViewModel? = null
        val recuperar = recuperadorR21()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entrada.countDown(); check(soltar.await(10, TimeUnit.SECONDS))
                return response(201, """{"success":true,"data":{"id":"cash-order","orderNumber":"ORD-CASH","total":100}}""")
            }
        }
        try {
            val foto = cart.aFoto(null)
            assertTrue(carrito.restaurarFoto(foto))
            val anterior = duenoR21(carrito, "r21-negocio-a", efectivoReal = true)
            original = anterior
            anterior.processCashPayment(10000)
            assertTrue(withContext(Dispatchers.Default) { entrada.await(5, TimeUnit.SECONDS) })
            preferences.values["venueId"] = "b"
            carrito.clearCart()
            assertTrue(store.guardar(SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = "r21-negocio-b",
                venueId = "b", creadaEn = 1, cuerpo = "", nuevaCuenta = true, porRecuperar = true,
                mandado = true, foto = GiftCardsApi.json.encodeToString(FotoDeLaVenta.serializer(), foto))))
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar("r21-negocio-b", carrito))
            assertTrue("El dueño de otro negocio no se invalida ni bloquea esta entrega", anterior.esElCobroEnCurso("r21-negocio-a"))
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertTrue(store.delNegocio("b").isEmpty())
            assertEquals(1, server.requestCount)
        } finally {
            val trabajo = original?.viewModelScope?.coroutineContext?.get(Job)
            trabajo?.cancel(); soltar.countDown(); trabajo?.join()
            cerrarR21(carrito, recuperar)
        }
    }

    @Test fun r21CuentaConocidaVivaNoSeInvalidaNiConsumeLaFotoRecuperada() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val recuperar = recuperadorR21()
        val entrada = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entrada.countDown(); check(soltar.await(10, TimeUnit.SECONDS))
                return response(200, """{"success":true,"data":{"id":"cash-payment","remainingBalance":0,"orderPaymentStatus":"PAID"}}""")
            }
        }
        try {
            val foto = cart.aFoto(null)
            val conocida = vm("o", efectivoReal = true)
            conocida.startPaymentFlow(cart, resumeOrderId = "o", apertura = "r21-cuenta-conocida")
            enlazarR21(conocida, carrito)
            assertTrue(carrito.cartState.value.isEmpty)
            conocida.processCashPayment(10000)
            assertTrue(withContext(Dispatchers.Default) { entrada.await(5, TimeUnit.SECONDS) })
            assertTrue(store.guardar(SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = "r21-otra-foto",
                venueId = "a", creadaEn = 1, cuerpo = "", nuevaCuenta = true, porRecuperar = true,
                mandado = true, foto = GiftCardsApi.json.encodeToString(FotoDeLaVenta.serializer(), foto))))
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar("r21-otra-foto", carrito))
            val identidad = carrito.cartState.value.identidadDeVenta
            assertTrue(conocida.esElCobroEnCurso("r21-cuenta-conocida"))
            soltar.countDown()
            withContext(Dispatchers.Default) {
                withTimeout(5000) {
                    while (conocida.state.value !is com.avoqado.pos.payment.data.model.PaymentFlowState.Success) delay(10)
                }
            }
            val completion = conocida.consumeCompletion()!!
            assertEquals("o", completion.orderId)
            assertFalse(carrito.aplicarCobroConfirmado(completion.splitType, completion.paidItemIds,
                completion.remainingBalanceCents, identidadDeVentaDelCobro = completion.identidadDeVenta).aplicadoAlCarritoActual)
            assertEquals(identidad, carrito.cartState.value.identidadDeVenta)
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertEquals(1, reservas); assertEquals(1, server.requestCount)
            assertTrue(server.takeRequest(1, TimeUnit.SECONDS)!!.path!!.contains("/orders/o/"))
            assertTrue(store.delNegocio("a").isEmpty())
        } finally { soltar.countDown(); cerrarR21(carrito, recuperar) }
    }

    @Test fun r21EfectivoEnVueloProtegeSuFotoYTerminaUnaVez() = runTest {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val recuperar = recuperadorR21()
        val entrada = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        var dejarDeObservar: (() -> Unit)? = null
        every { terminal.intentoEnVuelo() } returns null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entrada.countDown(); check(soltar.await(10, TimeUnit.SECONDS))
                return response(200, """{"success":true,"data":{"id":"cash-payment-a","remainingBalance":0,"orderPaymentStatus":"PAID"}}""")
            }
        }
        try {
            val foto = cart.aFoto(null)
            assertTrue(carrito.restaurarFoto(foto))
            cart = carrito.cartState.value
            val identidadA = cart.identidadDeVenta
            val subject = vm("o", efectivoReal = true)
            subject.startPaymentFlow(cart, resumeOrderId = "o", apertura = "r21-cuenta-a-tardia")
            enlazarR21(subject, carrito)
            runCurrent()
            val parent = subject.viewModelScope.coroutineContext[Job]!!
            val previos = parent.children.toSet()
            subject.processCashPayment(10000)
            assertTrue(withContext(Dispatchers.Default) { entrada.await(5, TimeUnit.SECONDS) })
            val productores = parent.children.filter { it !in previos }.toList()
            assertTrue("El productor real de efectivo sigue vivo", productores.isNotEmpty())
            subject.cancelarVenta(); runCurrent()
            assertFalse("D2 v6: el efectivo suspendido no permite salir", subject.debeSalir.value)
            val observador = carrito.observarRestauracionDeFoto({ true }, { true }, {})
            dejarDeObservar = observador.first
            assertFalse("Dinero en curso impide otro cobro sobre la misma foto", observador.second())
            assertEquals(identidadA, carrito.cartState.value.identidadDeVenta)
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertEquals("a", storage.venueId)
            soltar.countDown()
            withContext(Dispatchers.Default) { withTimeout(5000) { productores.joinAll() } }
            runCurrent()
            val completion = subject.consumeCompletion()!!
            assertEquals(identidadA, completion.identidadDeVenta)
            assertEquals("o", completion.orderId)
            assertTrue(carrito.aplicarCobroConfirmado(completion.splitType, completion.paidItemIds,
                completion.remainingBalanceCents, identidadDeVentaDelCobro = completion.identidadDeVenta).aplicadoAlCarritoActual)
            assertTrue(carrito.cartState.value.isEmpty)
            assertNull("El resultado de A se consume una sola vez", subject.consumeCompletion())
            assertEquals(1, reservas)
            assertTrue(store.guardar(SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = "r21-foto-b-tardia",
                venueId = "a", creadaEn = 1, cuerpo = "", nuevaCuenta = true, porRecuperar = true,
                mandado = true, foto = GiftCardsApi.json.encodeToString(FotoDeLaVenta.serializer(), foto))))
            assertEquals(Recuperacion.RECUPERADA, recuperar.recuperar("r21-foto-b-tardia", carrito))
            cart = carrito.cartState.value
            val identidadB = cart.identidadDeVenta
            subject.startPaymentFlow(cart, apertura = "r21-foto-b-tardia")
            enlazarR21(subject, carrito)
            assertFalse("La finalización de A no puede consumir la foto posterior de B",
                carrito.aplicarCobroConfirmado(completion.splitType, completion.paidItemIds,
                    completion.remainingBalanceCents, identidadDeVentaDelCobro = completion.identidadDeVenta).aplicadoAlCarritoActual)
            assertNull(subject.consumeCompletion())
            assertEquals(identidadB, carrito.cartState.value.identidadDeVenta)
            assertEquals(10000, carrito.cartState.value.totalCents)
            assertEquals("a", storage.venueId)
            assertTrue(subject.state.value is com.avoqado.pos.payment.data.model.PaymentFlowState.SelectingPaymentMethod)
            assertEquals(1, server.requestCount)
            assertTrue(server.takeRequest(1, TimeUnit.SECONDS)!!.path!!.contains("/orders/o/"))
        } finally { dejarDeObservar?.invoke(); soltar.countDown(); cerrarR21(carrito, recuperar) }
    }

    @Test fun r22ControlExitoObsoletoRegistraArqueoAutoritativoSinCambiarB() = runTest {
        controlarEfectivoObsoletoR22(encolable = false)
    }

    @Test fun r22ControlFalloObsoletoEncolaYRegistraArqueoSinCambiarB() = runTest {
        controlarEfectivoObsoletoR22(encolable = true)
    }

    private suspend fun TestScope.controlarEfectivoObsoletoR22(encolable: Boolean) {
        val carrito = com.avoqado.pos.pos.presentation.cart.CartPromotionTest().apply { setup() }.createViewModel()
        val arqueo = mockk<com.avoqado.pos.cashdrawer.data.CashDrawerRepository>(relaxed = true)
        val caja = CashDrawerSessionEntity("c000000000000000000000001", "a", "FULLTEST", "staff", "Ana A", 1, 0)
        val eventos = linkedMapOf<String, CashDrawerEventEntity>()
        val cajon = mockk<CashDrawerDao>(relaxed = true)
        coEvery { cajon.getSession(any()) } coAnswers { caja.takeIf { it.id == firstArg<String>() } }
        coEvery { cajon.getSessionEvents(any()) } coAnswers { eventos.values.filter { it.sessionId == firstArg<String>() } }
        coEvery { cajon.insertarEventoSiNoExiste(any()) } coAnswers {
            val evento = firstArg<CashDrawerEventEntity>()
            if (eventos.putIfAbsent(evento.id, evento) == null) 1L else -1L
        }
        coEvery { arqueo.getOpenSession() } returns caja
        every { arqueo.cajasQueEsperanSuApertura() } returns emptySet()
        val salida = SalidaDelApartado(dao, cajon, storage)
        val efectivo = spyk(CashPaymentRepository(storage, dao, salida))
        val filas = filasDelEfectivo.values
        val entrada = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        preferences.values["userFirstName"] = "Ana"
        preferences.values["userLastName"] = "A"
        every { terminal.intentoEnVuelo() } returns null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entrada.countDown(); check(soltar.await(10, TimeUnit.SECONDS))
                return if (encolable) response(503, """{"message":"temporal"}""")
                else response(200, """{"success":true,"payment":{"paymentId":"cash-a","orderId":"o","venueId":"a","status":"COMPLETED","method":"CASH","splitType":"FULLPAYMENT","amount":7500,"tipAmount":500,"remainingBalanceCents":0,"orderPaymentStatus":"PAID"}}""")
            }
        }
        try {
            val subject = vmControlR22(efectivo, arqueo, salida)
            subject.startPaymentFlow(cart, resumeOrderId = "o", apertura = "r22-a")
            enlazarR21(subject, carrito)
            runCurrent()
            val parent = subject.viewModelScope.coroutineContext[Job]!!
            val previos = parent.children.toSet()
            subject.processCashPayment(10000)
            assertTrue(withContext(Dispatchers.Default) { entrada.await(5, TimeUnit.SECONDS) })
            val productores = parent.children.filter { it !in previos }.toList()
            assertTrue(productores.isNotEmpty())
            // D4: el cajón se lee al TERMINAR el cobro, en su propio hilo. Si la venta se anotara en un launch suelto, esto falla
            // siempre, y no 1 de cada 5,340 veces como el coVerify de antes (verificaba después de `joinAll`, contra el reloj).
            val cajonAlTerminar = java.util.concurrent.CopyOnWriteArrayList<Int>()
            productores.forEach { it.invokeOnCompletion { cajonAlTerminar += eventos.size } }
            subject.cancelarVenta(); runCurrent()
            assertFalse("D2 v6 conserva A mientras su efectivo está en vuelo", subject.debeSalir.value)
            subject.consumirSalida()
            preferences.values["venueId"] = "b"
            preferences.values["userId"] = "staff-b"
            preferences.values["userFirstName"] = "Bea"
            preferences.values["userLastName"] = "B"
            val fotoB = cart.copy(items = listOf(CartItem(id = "b", type = CartItemType.ProductItem("catalog-b"),
                name = "Otro artículo", unitPrice = 2500))).aFoto(null)
            assertTrue(carrito.restaurarFoto(fotoB))
            cart = carrito.cartState.value
            val identidadB = cart.identidadDeVenta
            subject.startPaymentFlow(cart, apertura = "r22-b")
            enlazarR21(subject, carrito)
            runCurrent()
            val estadoB = subject.state.value
            soltar.countDown()
            withContext(Dispatchers.Default) { withTimeout(5000) { productores.joinAll() } }
            runCurrent()
            assertEquals("D4: la venta ya está en el cajón cuando termina el cobro", 1, cajonAlTerminar.maxOrNull())
            assertEquals(1, eventos.size)
            coVerify(exactly = 1) { cajon.insertarEventoSiNoExiste(any()) }
            val evento = eventos.values.single()
            assertEquals(CashDrawerEventType.CASH_SALE.name, evento.type)
            assertEquals(caja.id, evento.sessionId)
            assertEquals("a", evento.venueId)
            assertEquals("staff", evento.staffId)
            assertEquals("Ana A", evento.staffName)
            assertEquals("o", evento.orderId)
            assertEquals(if (encolable) 10000 else 8000, evento.amountCents)
            coVerify(exactly = if (encolable) 1 else 0) {
                efectivo.queueCashPayment(any(), any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), cajaDelCobro = caja.id, lineasDelTicket = any())
            }
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertTrue(request.path!!.contains("/venues/a/orders/o/pay"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("staff", body.getValue("staffId").jsonPrimitive.content)
            val llave = body.getValue("idempotencyKey").jsonPrimitive.content
            assertEquals(com.avoqado.pos.cashdrawer.data.CashDrawerRepository.idDeLaVentaEnEfectivo(llave), evento.id)
            assertEquals(filas.single { it.id == llave }.createdAt, evento.createdAt)
            if (encolable) {
                val pendiente = filas.single { it.syncStatus == "PENDING" }
                assertEquals(body.getValue("idempotencyKey").jsonPrimitive.content, pendiente.id)
                assertEquals("a", pendiente.venueId)
                assertEquals("staff", pendiente.staffId)
                assertEquals("o", pendiente.orderId)
                assertEquals(10000, pendiente.amountCents)
                assertEquals(0, pendiente.tipCents)
            } else {
                assertTrue(filas.none { it.syncStatus == "PENDING" })
                val confirmada = filas.single { it.id == llave }
                assertEquals("SYNCED", confirmada.syncStatus)
                assertEquals(10000, confirmada.amountCents)
                assertEquals(0, confirmada.tipCents)
                assertEquals(ConciliacionDelCobro.DIFERENCIA, confirmada.q15Reason)
            }
            assertEquals(estadoB, subject.state.value)
            assertTrue(estadoB is com.avoqado.pos.payment.data.model.PaymentFlowState.SelectingPaymentMethod)
            assertNull(subject.consumeCompletion())
            assertFalse(subject.debeSalir.value)
            assertEquals(identidadB, carrito.cartState.value.identidadDeVenta)
            assertEquals(2500, carrito.cartState.value.totalCents)
            assertEquals(1, server.requestCount)
        } finally { soltar.countDown(); cerrarR21(carrito) }
    }

    // Colaboradores observables sólo para los controles R22; las fixtures acreditadas quedan literales.
    private fun vmControlR22(efectivo: CashPaymentRepository,
        arqueo: com.avoqado.pos.cashdrawer.data.CashDrawerRepository, salida: SalidaDelApartado): PaymentFlowViewModel {
        val tpv = mockk<com.avoqado.pos.tpvsettings.data.TpvSettingsRepository>()
        every { tpv.getCurrentSettings() } returns TpvSettings(showReviewScreen = false, showTipScreen = false)
        val areas = mockk<com.avoqado.pos.areatickets.data.AreaTicketRepository>(relaxed = true)
        every { areas.session.current() } returns null
        val orders = OrderRepository(storage, OkHttpClient.Builder().addInterceptor { chain ->
            val destino = server.url(chain.request().url.encodedPath)
            check(java.net.InetAddress.getByName(destino.host).isLoopbackAddress)
            chain.proceed(chain.request().newBuilder().url(destino).build())
        }.build(), dao, salida)
        return PaymentFlowViewModel(orderRepository = orders, cashPaymentRepository = efectivo,
            tenderTypeRepository = mockk(relaxed = true), terminalPaymentService = terminal, tpvSettingsRepository = tpv,
            paymentSyncService = mockk(relaxed = true), cashDrawerRepository = arqueo, kdsRepository = mockk(relaxed = true),
            kdsOrderBus = mockk(relaxed = true), printerService = mockk(relaxed = true), secureStorage = storage,
            comandaDispatcher = mockk(relaxed = true), comandasPendientesStore = mockk(relaxed = true), replayDeComandas = mockk(relaxed = true),
            customerDisplay = com.avoqado.pos.customerdisplay.CustomerDisplayState(), areaTicketRepository = areas,
            cancelacionDeCobro = mockk(relaxed = true), savedStateHandle = androidx.lifecycle.SavedStateHandle(), tableSession = session,
            syncOutbox = mockk(relaxed = true), connectivityMonitor = network, cobroConSaldo = coordinator, tarjetasRepository = repo,
            rolesDeSaldo = roles, cobrosLocalesDeSaldo = local).also { subjects += it }
    }

    @Test fun r7IdentificarBDescartaEl409DeAYMuestraSaldoDeB() = runTest {
        val subject=vm()
        server.enqueue(response(409,"""{"code":"GIFT_CARD_INSUFFICIENT_BALANCE","message":"Quedan 25","saldoDisponible":25}"""))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.SaldoInsuficiente)
        val b=identified.copy(tarjeta=identified.tarjeta.copy(giftCardId="otra",last4="BBBB",balance=450.0))
        subject.descartarAvisoAlIdentificar()
        assertNull(subject.desenlaceDeSaldo.value)
        assertEquals(450.0,com.avoqado.pos.giftcards.presentation.saldoMostrado(b,subject.desenlaceDeSaldo.value),0.0)
        assertEquals(10000,subject.montoParaSaldo(b).montoCents)
        assertEquals(1,server.requestCount)
    }
    @Test fun alReabrirLaHojaNoSeVeElAvisoAnterior() = runTest {
        val subject=vm(null)
        server.enqueue(response(403,"""{"code":"GIFT_CARDS_DISABLED","message":"Apagadas"}"""))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Rechazado)
        assertNull(subject.cuentaParaContinuarConSaldo)
        subject.descartarAvisoAlIdentificar()
        assertNull(subject.desenlaceDeSaldo.value)
    }
    @Test fun elRechazoDeUnaCuentaExistenteSigueMandandoLaXaSuCuenta() = runTest {
        val subject=vm("o")
        server.enqueue(response(403,"""{"code":"GIFT_CARDS_DISABLED","message":"Apagadas"}"""))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Rechazado)
        subject.descartarAvisoAlIdentificar()
        assertEquals("o",subject.cuentaParaContinuarConSaldo)
    }
    @Test fun r7IdentificarNoDescartaInciertoNiSuLlaveODiario() = runTest {
        val subject=vm("o")
        server.enqueue(response(503,"{}"))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Incierto)
        val diario=storage.giftCardRequestsJson
        val llave=subject.llaveDeLaSolicitudDeSaldo
        assertNotNull(llave)
        subject.descartarAvisoAlIdentificar()
        assertTrue(subject.desenlaceDeSaldo.value is DesenlaceDeCobro.Incierto)
        assertEquals(llave,subject.llaveDeLaSolicitudDeSaldo)
        assertEquals(diario,storage.giftCardRequestsJson)
        assertEquals(1,server.requestCount)
    }
    private suspend fun retirarCapacidadesUnionE() {
        server.enqueue(response(body="""{"success":true,"data":{"enabled":true,"suggestedAmounts":[],"minAmount":100,"maxAmount":10000,"sale":{"sellable":true}}}"""))
        assertEquals(EstadoDeAjustes.NoDisponible, repo.refrescarAjustes("a"))
        assertTrue(server.takeRequest(1, TimeUnit.SECONDS)?.path?.endsWith("/settings") == true)
    }
    @Test fun `union E monto abierto observa retiro 200 y no manda dinero nuevo`() = runTest {
        storage.guardarAjustesDeTarjetas("a", GiftCardsApi.json.encodeToString(AjustesDeTarjetas.serializer(), settings.copy(capacidades=setOf("PAGE_TOKEN"))))
        val subject=vm("o"); subject.actualizarFilaDeSaldo(); runCurrent()
        assertTrue(subject.conductaDelSaldo.value.visible)
        retirarCapacidadesUnionE(); runCurrent()
        assertFalse("El cobro abierto observa el retiro sin otro toque", subject.conductaDelSaldo.value.visible)
        assertTrue(subject.cobrarConSaldo(identified, 8000) is DesenlaceDeCobro.NoSalio)
        assertEquals(1, server.requestCount); assertTrue(store.delNegocio("a").isEmpty())
    }
    @Test fun `union E saldo incierto mantiene llave y recupera despues de retirar capacidades`() = runTest {
        val subject=vm("o"); server.enqueue(response(503,"{}"))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Incierto)
        server.takeRequest(1,TimeUnit.SECONDS)
        val diario=storage.giftCardRequestsJson;val llave=subject.llaveDeLaSolicitudDeSaldo
        retirarCapacidadesUnionE(); runCurrent()
        assertEquals(diario,storage.giftCardRequestsJson);assertEquals(llave,subject.llaveDeLaSolicitudDeSaldo)
        assertTrue(subject.desenlaceDeSaldo.value is DesenlaceDeCobro.Incierto)
        server.enqueue(response(body="""{"success":true,"data":{"found":false}}"""));server.enqueue(response())
        assertTrue(subject.reintentarSaldo() is DesenlaceDeCobro.Cobrado)
        val get=server.takeRequest(1,TimeUnit.SECONDS)!!;val replay=server.takeRequest(1,TimeUnit.SECONDS)!!
        assertEquals("GET",get.method);assertTrue(get.path!!.endsWith("/payments/"+llave))
        assertEquals(SolicitudesDeTarjeta.leer(diario).single().cuerpo,replay.body.readUtf8())
        assertEquals(4,server.requestCount);assertEquals(1,cleared)
    }

    // MARK: - hz:a5bfa5e4:D6: la venta de mostrador cobrada con saldo manda su comanda y su ticket dice lo cobrado

    private fun lineasDeLaComanda(): List<List<com.avoqado.pos.printing.routing.RoutableItem>> {
        val lineas = mutableListOf<List<com.avoqado.pos.core.domain.printing.ComandaDispatcher.Pedido>>()
        coVerify(atLeast = 0) {
            comandas.despacharEnFondo(any(), any(), capture(lineas), any(), any(), any(), any(), any())
        }
        return lineas.map { pedidos -> pedidos.flatMap { it.lines } }
    }

    private fun foliosDeLaComanda(): List<String?> {
        val folios = mutableListOf<String?>()
        coVerify(atLeast = 0) {
            comandas.despacharEnFondo(any(), any(), any(), any(), any(), captureNullable(folios), any(), any())
        }
        return folios
    }

    private fun llaveDelCobro(): String {
        val cuerpo=generateSequence { server.takeRequest(1,java.util.concurrent.TimeUnit.SECONDS) }.map { it.body.readUtf8() }.first { "idempotencyKey" in it }
        return Json.parseToJsonElement(cuerpo).jsonObject["idempotencyKey"]!!.jsonPrimitive.content
    }
    private fun repetido(rest:Int)=success(rest).replace("\"orderRemaining\"", "\"replay\":true,\"orderRemaining\"")

    /** Como la tarjeta: el cobro con saldo que PAGA la venta manda su comanda una vez, con el folio del SERVIDOR (Codex r1 #2), y su ticket. */
    @Test fun elCobroConSaldoQuePagaLaVentaMandaSuComandaUnaVez()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=8000)))
        val subject=vm();server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertEquals(listOf(listOf("Servicio")),lineasDeLaComanda().map { l -> l.map { it.productName } })
        assertEquals(listOf("sale:giftpay:${llaveDelCobro()}"),foliosDeLaComanda())
        coVerify(exactly=1) { impresora.autoPrintReceipt(any()) }
        assertNull(subject.cobroParcialConSaldo)
    }

    /** Plan B (founder, 14-dic): un ABONO con saldo no cierra la venta: ni ticket ni comanda; la caja pasa a cobrar lo que falta. */
    @Test fun elAbonoConSaldoNoImprimeNiMandaComanda()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=10000)))
        val subject=vm();server.enqueue(response(body=success(20)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
        coVerify(exactly=0) { impresora.autoPrintReceipt(any()) }
        assertEquals("o",subject.cobroParcialConSaldo?.orderId)
    }

    /** El cliente no lee «¡Gracias por tu compra!» ni el QR de un ticket cuando todavía debe: ve lo que falta. Al pagar todo, sí. */
    @Test fun trasUnAbonoElClienteVeLoQueFaltaYNoElGracias()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=10000)))
        val subject=vm();server.enqueue(response(body=success(20)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertEquals(com.avoqado.pos.customerdisplay.CustomerContent.Total(totalCents=2000,etiqueta="Falta por pagar"),pantallaDelCliente.content.value)
    }
    @Test fun siElSaldoPagaTodoElClienteSiVeElGracias()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=8000)))
        val subject=vm();server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        runCurrent() // sin avanzar el reloj: el «Gracias» se quita solo a los 30 s
        assertTrue(pantallaDelCliente.content.value is com.avoqado.pos.customerdisplay.CustomerContent.Done)
    }

    /**
     * Codex r2 #3: la respuesta se perdió y, al reintentar, el SERVIDOR contesta el cobro repetido con lo que falta AHORA: 0, porque otra
     * caja liquidó mientras. Este cobro sólo abonó: no imprime un ticket completo ni manda otra comanda.
     */
    @Test fun elCobroRepetidoDeUnAbonoQueOtraCajaYaLiquidoNoImprimeNiMandaComanda()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=10000)))
        val subject=vm();server.enqueue(response(body=repetido(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
        coVerify(exactly=0) { impresora.autoPrintReceipt(any()) }
        assertNotNull(subject.cobroParcialConSaldo)
    }

    /** El cobro repetido que sí pagaba toda la venta manda su comanda (la respuesta perdida no la pierde). */
    @Test fun elCobroRepetidoQuePagabaTodaLaVentaSiMandaSuComanda()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=8000)))
        val subject=vm();server.enqueue(response(body=repetido(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertEquals(1,lineasDeLaComanda().size)
        assertNull(subject.cobroParcialConSaldo)
    }

    private val cuentaDeUnAbono=com.avoqado.pos.tables.data.OrderDetail("o",paymentStatus="PARTIAL",esDeMesa=false,subtotal=100.0,total=100.0,
        preBillBalance=com.avoqado.pos.tables.data.PreBillBalance(10000,2000,8000,0),
        payments=listOf(com.avoqado.pos.tables.data.OrderDetailPayment("p0",20.0,0.0,"COMPLETED","OTHER",esSaldoDeTarjeta=true)),
        items=listOf(com.avoqado.pos.tables.data.OrderDetailItem(id="i1",productId="catalog",productName="Servicio",quantity=1,unitPrice=100.0,total=100.0)))

    /**
     * Plan B: el cobro que deja PAGADA una venta nacida de un abono con saldo (aquí, con otra tarjeta desde la cuenta) manda la comanda de
     * la cuenta una vez, ruteada por su categoría y con el folio del SERVIDOR, e imprime el ticket con los productos y las dos formas de pago.
     */
    @Test fun alQuedarPagadaUnaCuentaNacidaDeSaldoSalenSuComandaYSuTicketCompleto()=runTest {
        cuentaNacida=CuentaNacidaDeSaldo("giftpay:k",cuentaDeUnAbono.copy(orderNumber="ORD-0000000000201"))
        // hz:d97109a2:D2: el ticket completo sale de la relectura del SERVIDOR de después del cobro.
        coEvery { mesas.cuentaEnSegundoPlano(any(),"o") } returns (cuentaDeUnAbono.copy(paymentStatus="PAID",
            preBillBalance=com.avoqado.pos.tables.data.PreBillBalance(10000,10000,0,0),
            payments=cuentaDeUnAbono.payments+com.avoqado.pos.tables.data.OrderDetailPayment("p",80.0,0.0,"COMPLETED","OTHER",esSaldoDeTarjeta=true)))
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        val lineas=lineasDeLaComanda()
        assertEquals(listOf(listOf("Servicio")),lineas.map { l -> l.map { it.productName } })
        assertEquals("barra",lineas.single().single().categoryId)
        assertEquals(listOf("sale:giftpay:k"),foliosDeLaComanda())
        // hz:86fd7984:D3: el papel de cocina lleva el folio de la cuenta, no el final de su id.
        val enElPapel=mutableListOf<String>()
        coVerify(exactly=1) { comandas.despacharEnFondo(any(),capture(enElPapel),any(),any(),any(),any(),any(),any()) }
        assertEquals(listOf("ORD-0000000000201"),enElPapel)
        val ticket=slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coVerify(exactly=1) { impresora.autoPrintReceipt(capture(ticket)) }
        val t=ticket.captured
        assertEquals(listOf("Servicio"),t.items.map { it.name })
        assertEquals(listOf("Tarjeta de regalo","Tarjeta de regalo"),t.pagos?.map { it.etiqueta })
        assertEquals(listOf(2000,8000),t.pagos?.map { it.montoCents })
        assertEquals(10000,t.total)
    }

    /** Codex r3 #3: la propina del cobro que liquida también va en el total del ticket final: total = suma de los pagos. */
    @Test fun elTicketFinalCuadraConLaPropinaDelCobroQueLiquida()=runTest {
        cuentaNacida=CuentaNacidaDeSaldo("giftpay:k",cuentaDeUnAbono)
        // hz:d97109a2:D2: el total y la propina salen de la relectura del SERVIDOR de después del cobro.
        coEvery { mesas.cuentaEnSegundoPlano(any(),"o") } returns (cuentaDeUnAbono.copy(paymentStatus="PAID",
            preBillBalance=com.avoqado.pos.tables.data.PreBillBalance(11000,11000,0,1000),
            payments=cuentaDeUnAbono.payments+com.avoqado.pos.tables.data.OrderDetailPayment("p",80.0,10.0,"COMPLETED","OTHER",esSaldoDeTarjeta=true)))
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0).replace("\"tipAmount\":0","\"tipAmount\":10")))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        val ticket=slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coVerify(exactly=1) { impresora.autoPrintReceipt(capture(ticket)) }
        val t=ticket.captured
        assertEquals(1000,t.tipAmount)
        assertEquals(11000,t.total)
        assertEquals(t.total,t.pagos?.sumOf { it.montoCents })
    }

    /** Codex r3 #2: el SERVIDOR deja PAGADA una venta a la que le falta un centavo (su tolerancia): es un pago, con su ticket y su comanda. */
    @Test fun laVentaQueElServidorDaPorPagadaConUnCentavoDeToleranciaSiImprimeYMandaComanda()=runTest {
        cart=CartState(items=listOf(CartItem(id="line",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=8001)))
        val subject=vm();server.enqueue(response(body=success(0).replace("\"orderRemaining\":0","\"orderRemaining\":0.01")))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertEquals(1,lineasDeLaComanda().size)
        coVerify(exactly=1) { impresora.autoPrintReceipt(any()) }
        assertNull(subject.cobroParcialConSaldo)
    }

    /** Codex r3 #10: en una cuenta que NO nació de saldo (una de «Pagar después»), el abono con saldo conserva su comprobante y su ticket. */
    @Test fun elAbonoConSaldoEnUnaCuentaQueNoNacioDeSaldoConservaSuTicket()=runTest {
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(20)))
        assertTrue(subject.cobrarConSaldo(identified,6000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
        coVerify(exactly=1) { impresora.autoPrintReceipt(any()) }
        assertNull(subject.cobroParcialConSaldo)
    }

    /** hz:736a17d8:D1 (Codex r2 #3): mientras falte pagar no se le pide la calificación; al liquidar, sí. */
    @Test fun elAbonoConSaldoNoPideLaCalificacionMientrasFalte()=runTest { assertNull(ticketPorCalificarTrasElSaldo(falta=20)) }

    @Test fun alLiquidarConSaldoSiPideLaCalificacion()=runTest { assertEquals("tk",ticketPorCalificarTrasElSaldo(falta=0)) }

    private suspend fun kotlinx.coroutines.test.TestScope.ticketPorCalificarTrasElSaldo(falta:Int):String? {
        val vistos=mutableListOf<com.avoqado.pos.customerdisplay.CustomerContent>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { pantallaDelCliente.content.collect { vistos+=it } }
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista","estrellas"));subject.alAparecer()
        server.enqueue(response(body=success(falta).replace("\"paymentId\":\"p\"","\"paymentId\":\"p\",\"digitalReceipt\":{\"accessKey\":\"tk\"}")))
        val desenlace=subject.cobrarConSaldo(identified,8000-falta*100)
        assertTrue("fue $desenlace",desenlace is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        return vistos.filterIsInstance<com.avoqado.pos.customerdisplay.CustomerContent.Done>().last().ticketPorCalificar
    }

    /** hz:d97109a2:D2: una cuenta de «Pagar después» con un abono de $20 en efectivo (no nació de un saldo). */
    private val cuentaConAbonoEnEfectivo=cuentaDeUnAbono.copy(
        payments=listOf(com.avoqado.pos.tables.data.OrderDetailPayment("p0",20.0,0.0,"COMPLETED","CASH")))

    /**
     * hz:d97109a2:D2: cualquier cuenta con abonos (aquí, una de «Pagar después» con $20 en efectivo, que NO nació de un saldo) que se
     * termina de cobrar desde Más › Cuentas imprime el ticket de toda la cuenta, con la lectura del SERVIDOR de DESPUÉS del cobro (Codex r1).
     * La comanda no se repite: ya salió al guardarla.
     */
    @Test fun alTerminarDeCobrarCualquierCuentaConAbonosSaleElTicketCompletoSinComanda()=runTest {
        coEvery { mesas.cuentaEnSegundoPlano(any(),"o") } returns (cuentaConAbonoEnEfectivo.copy(paymentStatus="PAID",
            preBillBalance=com.avoqado.pos.tables.data.PreBillBalance(10000,10000,0,0),
            payments=cuentaConAbonoEnEfectivo.payments+com.avoqado.pos.tables.data.OrderDetailPayment("p",80.0,0.0,"COMPLETED","OTHER",esSaldoDeTarjeta=true)))
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
        val ticket=slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coVerify(exactly=1) { impresora.autoPrintReceipt(capture(ticket)) }
        assertEquals(listOf("Servicio"),ticket.captured.items.map { it.name })
        assertEquals(listOf(2000,8000),ticket.captured.pagos?.map { it.montoCents })
        assertEquals(10000,ticket.captured.total)
    }

    /** hz:ea7cb746:D2: una cuenta de «Pagar después» sin abonos, cobrada de un solo pago, imprime sus productos y su folio, sin repetir la comanda. */
    @Test fun unaCuentaCobradaDeUnSoloPagoImprimeSusProductosYSuFolio()=runTest {
        coEvery { mesas.cuentaEnSegundoPlano(any(),"o") } returns (cuentaDeUnAbono.copy(orderNumber="ORD-160",paymentStatus="PAID",
            preBillBalance=com.avoqado.pos.tables.data.PreBillBalance(10000,10000,0,0),
            payments=listOf(com.avoqado.pos.tables.data.OrderDetailPayment("p",100.0,0.0,"COMPLETED","OTHER",esSaldoDeTarjeta=true))))
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=10000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0).replace("\"amount\":80","\"amount\":100")))
        assertTrue(subject.cobrarConSaldo(identified,10000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
        val ticket=slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coVerify(exactly=1) { impresora.autoPrintReceipt(capture(ticket)) }
        assertEquals(listOf("Servicio"),ticket.captured.items.map { it.name })
        assertEquals("ORD-160",ticket.captured.orderNumber)
        assertEquals(10000,ticket.captured.total)
        assertNull(ticket.captured.pagos)
    }

    /** Codex r1 #4: pedir el papel mientras la relectura va en camino espera el ticket completo; no manda el de «Saldo pendiente». */
    @Test fun imprimirAManoMientrasSeReleeEsperaElTicketCompleto()=runTest {
        coEvery { mesas.cuentaEnSegundoPlano(any(),"o") } coAnswers { kotlinx.coroutines.delay(3_000); cuentaDeUnAbono.copy(orderNumber="ORD-160",
            paymentStatus="PAID",preBillBalance=com.avoqado.pos.tables.data.PreBillBalance(10000,10000,0,0),
            payments=listOf(com.avoqado.pos.tables.data.OrderDetailPayment("p",100.0,0.0,"COMPLETED","OTHER",esSaldoDeTarjeta=true))) }
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=10000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0).replace("\"amount\":80","\"amount\":100")))
        assertTrue(subject.cobrarConSaldo(identified,10000) is DesenlaceDeCobro.Cobrado)
        subject.reprintReceipt()
        advanceUntilIdle()
        val aMano=slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coVerify(exactly=1) { impresora.manualPrintReceipt(capture(aMano)) }
        assertEquals(listOf("Servicio"),aMano.captured.items.map { it.name })
    }

    /** Codex r2 #1: el papel ya pedido a la terminal sale aunque la cajera abra otra venta mientras se espera la relectura. */
    @Test fun elPapelPedidoALaTerminalSaleAunqueEmpieceOtraVenta()=runTest {
        coEvery { mesas.cuentaEnSegundoPlano(any(),"o") } coAnswers { kotlinx.coroutines.delay(3_000); cuentaDeUnAbono.copy(orderNumber="ORD-160",
            paymentStatus="PAID",preBillBalance=com.avoqado.pos.tables.data.PreBillBalance(10000,10000,0,0),
            payments=listOf(com.avoqado.pos.tables.data.OrderDetailPayment("p",100.0,0.0,"COMPLETED","OTHER",esSaldoDeTarjeta=true))) }
        val papel=slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coEvery { terminal.printReceiptOnTerminal("terminal-1",capture(papel),any(),any()) } returns Result.success(Unit)
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=10000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0).replace("\"amount\":80","\"amount\":100")))
        assertTrue(subject.cobrarConSaldo(identified,10000) is DesenlaceDeCobro.Cobrado)
        PaymentFlowViewModel::class.java.getDeclaredField("selectedTerminalId").apply { isAccessible=true }.set(subject,"terminal-1")
        subject.printReceiptOnTerminal()
        subject.startPaymentFlow(CartState(items=listOf(CartItem(id="b",type=CartItemType.CustomAmount,name="Otra venta",unitPrice=500))))
        advanceUntilIdle()
        coVerify(exactly=1) { terminal.printReceiptOnTerminal(any(),any(),any(),any()) }
        assertEquals(listOf("Servicio"),papel.captured.items.map { it.name })
        assertNull("el resultado de la venta anterior no se enseña en la nueva",subject.printResult.value)
    }

    /** hz:d97109a2:D2: si la relectura falla (sin red, SERVIDOR colgado), sale el ticket de este cobro como siempre, no uno inventado. */
    @Test fun sinLaRelecturaSaleElTicketDeEsteCobro()=runTest {
        coEvery { mesas.cuentaEnSegundoPlano(any(),"o") } returns null
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        val ticket=slot<com.avoqado.pos.printing.data.model.ReceiptData>()
        coVerify(exactly=1) { impresora.autoPrintReceipt(capture(ticket)) }
        assertEquals(listOf("Saldo pendiente"),ticket.captured.items.map { it.name })
        assertTrue(ticket.captured.pagos.isNullOrEmpty())
    }

    /** Codex r5 #5: sin estaciones, la comanda de la cuenta sale como la del carrito: un ticket a TODAS las impresoras de cocina. */
    @Test fun laComandaDeLaCuentaLiquidadaLlevaElRespaldoSinEstacionesDelCarrito()=runTest {
        cuentaNacida=CuentaNacidaDeSaldo("giftpay:k",cuentaDeUnAbono)
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,8000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        val pedidos=slot<List<com.avoqado.pos.core.domain.printing.ComandaDispatcher.Pedido>>()
        coVerify(exactly=1) { comandas.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) }
        assertEquals(com.avoqado.pos.core.domain.printing.NoStationsFallback.CadaImpresoraDeCocina,pedidos.captured.single().sinEstaciones)
    }

    /** Plan B: otro abono sobre esa cuenta (sigue debiendo) no manda nada todavía. */
    @Test fun otroAbonoEnUnaCuentaNacidaDeSaldoNoMandaNada()=runTest {
        cuentaNacida=CuentaNacidaDeSaldo("giftpay:k",cuentaDeUnAbono)
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=8000)))
        val subject=vm("o",setOf("lista"));server.enqueue(response(body=success(20)))
        assertTrue(subject.cobrarConSaldo(identified,6000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
        coVerify(exactly=0) { impresora.autoPrintReceipt(any()) }
    }

    /** El resto se cobra desde la cuenta con un importe suelto («Saldo pendiente»): ese cobro no repite la comanda. */
    @Test fun elSaldoDeUnaCuentaQueYaExisteNoRepiteLaComanda()=runTest {
        cart=CartState(items=listOf(CartItem(id="resto",type=CartItemType.CustomAmount,name="Saldo pendiente",unitPrice=2000)))
        val subject=vm("o",setOf("lista"))
        server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,2000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
    }

    /** Codex r1 #1: la segunda parte de una venta ya partida (la primera mandó todo a cocina) no repite los productos que quedan. */
    @Test fun elSaldoQueSigueUnaVentaPartidaNoRepiteLaComanda()=runTest {
        cart=CartState(items=listOf(CartItem(id="queda",type=CartItemType.ProductItem("catalog"),name="Servicio",unitPrice=2000)))
        val subject=vm("o")
        server.enqueue(response(body=success(0)))
        assertTrue(subject.cobrarConSaldo(identified,2000) is DesenlaceDeCobro.Cobrado)
        advanceUntilIdle()
        assertTrue(lineasDeLaComanda().isEmpty())
        coVerify(exactly=1) { impresora.autoPrintReceipt(any()) }
    }
}
