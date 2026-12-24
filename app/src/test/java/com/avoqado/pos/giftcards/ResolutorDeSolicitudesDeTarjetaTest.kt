package com.avoqado.pos.giftcards

import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Test
import org.junit.Assert.*

/**
 * hz:nube0000:nae4bd87 y hz:41f156cf:D2: `start()` trabaja en `Dispatchers.IO` y la prueba le ganaba o no según los hilos. Con su ámbito en el
 * reloj de la prueba, `runCurrent()` termina lo que ya está en camino y el sondeo de 5 s no espera de verdad.
 */
internal fun ResolutorDeSolicitudesDeTarjeta.enElReloj(prueba: TestScope) = apply {
    ResolutorDeSolicitudesDeTarjeta::class.java.getDeclaredField("scope").apply { isAccessible = true }.set(this, prueba.backgroundScope)
}

@OptIn(ExperimentalCoroutinesApi::class)
class ResolutorDeSolicitudesDeTarjetaTest {
    private val fake = SolicitudesDeTarjetaTest.Preferencias().apply {
        values["venueId"] = "a"; values["accessToken"] = "fixture-con-sesion"
    }
    private val storage = fake.almacen()
    private val store = SolicitudesDeTarjetaStore(storage)
    private val conectado = MutableStateFlow(true)
    private val servidor = MutableStateFlow(true)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns conectado
        every { isServerReachable } returns servidor
    }
    private val repo = mockk<GiftCardsRepository>()
    private fun fila(orderId: String? = "o", venue: String = "a") = SolicitudDeTarjeta(
        tipo = "GIFT_CARD_SALE", llave = "k", venueId = venue, creadaEn = 1, orderId = orderId,
        cuerpo = "{ \"iniciadoPor\":\"Ana\", \"amount\":500.00 }", iniciadoPor = "Ana")
    private fun cuenta(status: String) = CuentaDeTarjetas("o", "n", 500.0, "PENDING", "CONFIRMED",
        sobres = listOf(SobreDeLaCuenta("g", "1234", 500.0, 500.0, status, deliveryChannel = "PRINTED",
            usada = false, puedeReenviar = false, puedeCambiarDestino = false, puedeRevelar = false)), cancel = Cancelacion(true))
    private fun vm() = ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red)
    private fun TestScope.vmEnElReloj(coordinador: CobroConSaldoCoordinator? = null) =
        ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red, coordinador).enElReloj(this)
    @Test fun `P1 orden anotada consulta S4 nunca reenvia venta y ACTIVE publica`() = runBlocking {
        assertTrue(store.guardar(fila()))
        coEvery { repo.cuenta("a", "o") } returns Respuesta.Ok(cuenta("ACTIVE"))
        val vm = vm(); vm.resolverAhora()
        assertEquals(listOf("k"), vm.ventasListas.value)
        assertEquals(1, store.delNegocio("a").size)
        coVerify(exactly = 1) { repo.cuenta("a", "o") }
        coVerify(exactly = 0) { repo.vender(any(), any()) }
    }
    @Test fun `P1 sin orden reenvia bytes originales y anota PENDING`() = runBlocking {
        val original = fila(null); assertTrue(store.guardar(original))
        coEvery { repo.vender("a", original.cuerpo) } returns Respuesta.Ok(VentaDeTarjetas("o", "n", 500.0,
            sobres = listOf(SobreVendido("g", ultimos4 = "1234", monto = 500.0, deliveryChannel = "PRINTED", status = "PENDING"))))
        val vm = vm(); vm.resolverAhora()
        assertEquals("o", store.delNegocio("a").single().orderId)
        assertEquals(original.cuerpo, store.delNegocio("a").single().cuerpo)
        assertTrue(vm.ventasListas.value.isEmpty())
        coVerify(exactly = 1) { repo.vender("a", original.cuerpo) }
    }
    @Test fun `DEACTIVATED solo quita con escritura confirmada y PENDING conserva`() = runBlocking {
        assertTrue(store.guardar(fila()))
        coEvery { repo.cuenta("a", "o") } returns Respuesta.Ok(cuenta("PENDING"))
        val vm = vm(); vm.resolverAhora(); assertEquals(1, store.delNegocio("a").size)
        coEvery { repo.cuenta("a", "o") } returns Respuesta.Ok(cuenta("DEACTIVATED"))
        fake.ok = false; vm.resolverAhora(); assertEquals(1, store.delNegocio("a").size)
        fake.ok = true; vm.resolverAhora(); assertTrue(store.delNegocio("a").isEmpty())
    }
    @Test fun `negocio ajeno en vuelo y falta una bandera de red no se tocan`() = runBlocking {
        assertTrue(store.guardar(fila(venue = "b")))
        val vm = vm(); vm.resolverAhora()
        assertTrue(store.quitar("k")); assertTrue(store.guardar(fila()))
        store.enVueloDeEsteProceso.add("k"); vm.resolverAhora(); store.enVueloDeEsteProceso.remove("k")
        conectado.value = false; vm.resolverAhora()
        conectado.value = true; servidor.value = false; vm.resolverAhora()
        assertEquals(1, store.delNegocio("a").size)
        coVerify(exactly = 0) { repo.cuenta(any(), any()) }
        coVerify(exactly = 0) { repo.vender(any(), any()) }
    }
    @Test fun `P1 dos pasadas concurrentes no mandan la misma fila a la vez`() = runBlocking {
        assertTrue(store.guardar(fila(null)))
        var concurrentes = 0; var maximo = 0
        coEvery { repo.vender(any(), any()) } coAnswers {
            concurrentes++; maximo = maxOf(maximo, concurrentes); delay(20); concurrentes--
            Respuesta.SinRespuesta
        }
        val vm = vm(); coroutineScope { awaitAll(async { vm.resolverAhora() }, async { vm.resolverAhora() }) }
        assertEquals(1, maximo)
        assertEquals(1, store.delNegocio("a").size)
    }
    @Test fun `start al recuperar ambas banderas publica venta y es idempotente`() = runTest {
        assertTrue(store.guardar(fila())); conectado.value = false; servidor.value = false
        coEvery { repo.cuenta("a", "o") } returns Respuesta.Ok(cuenta("ACTIVE"))
        val vm = vmEnElReloj(); vm.start(); vm.start(); runCurrent()
        assertEquals("El segundo start() no abre otro oyente", 1, conectado.subscriptionCount.value)
        conectado.value = true; runCurrent()
        assertTrue(vm.ventasListas.value.isEmpty())
        servidor.value = true; runCurrent()
        assertEquals(listOf("k"), vm.ventasListas.value)
        coVerify(exactly = 1) { repo.cuenta("a", "o") }
    }

    @Test fun `R5 K2 anotada mientras K1 espera consulta S4 sin repetir POST`() = runBlocking {
        assertTrue(store.guardar(fila("o1").copy(llave = "k1")))
        assertTrue(store.guardar(fila(null).copy(llave = "k2")))
        val consultadas = mutableListOf<String>()
        val ventas = mutableListOf<String>()
        val esperandoK1 = CompletableDeferred<Unit>()
        val continuarK1 = CompletableDeferred<Unit>()
        coEvery { repo.cuenta("a", "o1") } coAnswers {
            consultadas += "o1"
            esperandoK1.complete(Unit)
            continuarK1.await()
            Respuesta.Ok(cuenta("PENDING"))
        }
        coEvery { repo.cuenta("a", "o2") } coAnswers {
            consultadas += "o2"
            Respuesta.Ok(cuenta("ACTIVE"))
        }
        coEvery { repo.vender(any(), any()) } coAnswers {
            ventas += secondArg<String>()
            Respuesta.SinRespuesta
        }
        val vm = vm()
        val pasada = async { vm.resolverAhora() }
        withTimeout(2000) { esperandoK1.await() }
        assertTrue(store.anotarOrden("k2", "o2", "n2"))
        continuarK1.complete(Unit)
        pasada.await()

        assertEquals("K2 ya tiene folio: sólo GET S4", listOf("o1", "o2"), consultadas)
        assertEquals("No repetir creación de K2", 0, ventas.size)
        assertEquals(listOf("k2"), vm.ventasListas.value)
        assertEquals("o2", store.delNegocio("a").single { it.llave == "k2" }.orderId)
    }
    @Test fun `AN4 mezcla activa y pending abre resultado sin limpiar`() = runBlocking {
        assertTrue(store.guardar(fila()))
        val a=cuenta("ACTIVE")
        coEvery { repo.cuenta("a","o") } returns Respuesta.Ok(a.copy(sobres=a.sobres + a.sobres.single().copy(id="g2",status="PENDING")))
        val vm=vm();vm.resolverAhora()
        assertEquals(listOf("k"),vm.ventasListas.value)
        assertEquals(1,store.delNegocio("a").size)
    }
    @Test fun `AN4 rechazo de S4 con folio no destruye la evidencia`() = runBlocking {
        assertTrue(store.guardar(fila()))
        coEvery { repo.cuenta("a","o") } returns Respuesta.Rechazo(FalloDeTarjeta(409,"GIFT_CARDS_DISABLED","Apagadas",null,null))
        val vm=vm();vm.resolverAhora()
        assertEquals(1,store.delNegocio("a").size)
        assertEquals("o",store.delNegocio("a").single().orderId)
    }

    private fun redeem(orderId: String? = null, mandado: Boolean = false, mostrador: Boolean = true) = SolicitudDeTarjeta(
        tipo = "GIFT_CARD_REDEEM", llave = "red", venueId = "a", creadaEn = 1, orderId = orderId,
        nuevaCuenta = orderId == null, deMostrador = mostrador, cuerpo = "secreto", mandado = mandado)

    @Test fun T1InerteSeLimpiaAunqueNoHayaRed() = runBlocking {
        assertTrue(store.guardar(redeem())); conectado.value = false; servidor.value = false
        vm().resolverAhora()
        assertTrue(store.delNegocio("a").isEmpty())
        coVerify(exactly = 0) { repo.recuperarCobro(any(), any()) }
    }
    @Test fun T2InerteSoloSeConvierteAlArrancar() = runBlocking {
        assertTrue(store.guardar(redeem("o"))); conectado.value = false
        val vm = vm(); vm.resolverAhora()
        assertFalse(store.delNegocio("a").single().porTerminar)
        vm.resolverAhora(arranque = true)
        val s = store.delNegocio("a").single()
        assertTrue(s.porTerminar); assertEquals("", s.cuerpo); assertEquals("o", s.orderId)
        assertTrue(store.cuentasTrabadas.value.isEmpty())
        coVerify(exactly = 0) { repo.recuperarCobro(any(), any()) }
    }
    @Test fun inerteEnVueloNoSeTocaNiAlArrancar() = runBlocking {
        val original = redeem("o"); assertTrue(store.guardar(original))
        store.enVueloDeEsteProceso.add("red")
        vm().resolverAhora(arranque = true)
        assertEquals(original, store.delNegocio("a").single())
    }
    @Test fun resuelveRedeemDelNegocioActualYRespetaEnVuelo() = runBlocking {
        assertTrue(store.guardar(redeem("o", true)))
        val dao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>()
        coEvery { dao.forVenue(any()) } returns emptyList()
        val coordinador = CobroConSaldoCoordinator(repo, store, storage, CobrosLocalesDeLaCuenta(dao, storage, store))
        val vm = ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red, coordinador)
        val cobrado = CobroConSaldo("p", "o", "n", 80.0, 0.0, emptyList(), 0.0, "PAID", null, null)
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.Ok(cobrado)
        store.enVueloDeEsteProceso.add("red"); vm.resolverAhora()
        coVerify(exactly = 0) { repo.recuperarCobro(any(), any()) }
        store.enVueloDeEsteProceso.remove("red"); vm.resolverAhora()
        assertTrue(store.delNegocio("a").isEmpty())
        coVerify(exactly = 1) { repo.recuperarCobro("a", "red") }
    }

    @Test fun vuelveCadaCincoSegundosSoloMientrasHayDuda() = runTest {
        assertTrue(store.guardar(redeem("o", true)))
        val dao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>()
        coEvery { dao.forVenue(any()) } returns emptyList()
        val coordinador = CobroConSaldoCoordinator(repo, store, storage, CobrosLocalesDeLaCuenta(dao, storage, store))
        val vm = vmEnElReloj(coordinador)
        var llamadas = 0
        coEvery { repo.recuperarCobro("a", "red") } coAnswers { llamadas++; Respuesta.SinRespuesta }
        vm.start(); advanceTimeBy(5000)
        assertEquals("Antes de cinco segundos no vuelve", 1, llamadas)
        runCurrent()
        assertEquals("Debe volver a consultar tras cinco segundos", 2, llamadas)
        store.dejarPorTerminar("red", "o", "n", 50000)
        advanceTimeBy(5500)
        assertEquals("porTerminar no sostiene sondeo de cobro", 2, llamadas)
    }

    @Test fun cambiarSucursalLimpiaLasPublicacionesDeCobroAnterior() = runBlocking {
        assertTrue(store.guardar(redeem("o", true)))
        val dao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>()
        coEvery { dao.forVenue(any()) } returns emptyList()
        val coordinador = CobroConSaldoCoordinator(repo, store, storage, CobrosLocalesDeLaCuenta(dao, storage, store))
        val vm = ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red, coordinador)
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.Ok(CobroConSaldo("p", "o", "n", 80.0, 0.0, emptyList(), 0.0, "PAID", null, null))
        vm.resolverAhora(); assertEquals(1, vm.recuperados.value.size)
        storage.venueId = "b"; vm.onSessionChanged(true)
        assertTrue(vm.recuperados.value.isEmpty())
        assertTrue(vm.porRecuperar.value.isEmpty()); assertTrue(vm.porOfrecerAlArrancar.value.isEmpty())
    }

    @Test fun limpiaInerteSinRedYReconectarDespiertaLoMandado() = runTest {
        assertTrue(store.guardar(redeem().copy(llave = "inerte")))
        assertTrue(store.guardar(redeem("o", true)))
        conectado.value = false
        val dao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>()
        coEvery { dao.forVenue(any()) } returns emptyList()
        val coordinador = CobroConSaldoCoordinator(repo, store, storage, CobrosLocalesDeLaCuenta(dao, storage, store))
        val vm = vmEnElReloj(coordinador)
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.Ok(CobroConSaldo("p", "o", "n", 80.0, 0.0, emptyList(), 0.0, "PAID", null, null))
        vm.start(); runCurrent()
        assertTrue(store.solicitudes.value.none { it.llave == "inerte" })
        coVerify(exactly = 0) { repo.recuperarCobro(any(), any()) }
        conectado.value = true; runCurrent()
        assertTrue("Reconectar debe despertar la misma llave", vm.recuperados.value.isNotEmpty())
    }

    @Test fun porTerminarReleeRestoYSoloSaleAlTerminarLaCuenta() = runBlocking {
        assertTrue(store.guardar(redeem("o", true).copy(porTerminar = true, cuerpo = "")))
        val cuentas = mockk<com.avoqado.pos.tables.data.TableServiceRepository>()
        val detalle = com.avoqado.pos.tables.data.OrderDetail("o", status = "CONFIRMED", paymentStatus = "PARTIAL",
            preBillBalance = com.avoqado.pos.tables.data.PreBillBalance(100000,20000,80000,0))
        coEvery { cuentas.getOrderDetail("a", "o") } returns Result.success(detalle)
        val vm = ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red, cuentas = cuentas)
        vm.resolverAhora()
        assertEquals(80000, store.delNegocio("a").single().restanteCents)
        assertTrue(store.cuentasTrabadas.value.isEmpty())
        assertEquals(listOf("o"), vm.porOfrecerAlArrancar.value.map { it.orderId })
        coEvery { cuentas.getOrderDetail("a", "o") } returns Result.success(detalle.copy(paymentStatus = "PAID"))
        vm.resolverAhora(); assertTrue(store.delNegocio("a").isEmpty())
        // hz:a5bfa5e4:D6: pagada, tampoco se sigue ofreciendo («faltan $800.00» ya no es cierto).
        assertTrue(vm.porOfrecerAlArrancar.value.isEmpty())
        coVerify(exactly = 0) { repo.recuperarCobro(any(), any()) }
    }

    // Permisos 4e-3 (hz:1c2e2347:D7): la venta con el PIN del gerente lleva su token en el cuerpo y es de quien la empezó.
    private val conPin = fila(null).copy(creadaEn = System.currentTimeMillis(),
        cuerpo = "{ \"iniciadoPor\":\"Ana\", \"autorizacion\":\"tok-1\", \"amount\":500.00 }")
    private fun rechazo(http: Int, code: String) = Respuesta.Rechazo(FalloDeTarjeta(http, code, "Texto del servidor", null, null))

    @Test fun `reenvía la venta con su autorizacion tal cual`() = runBlocking {
        assertTrue(store.guardar(conPin))
        coEvery { repo.vender(any(), any()) } returns Respuesta.SinRespuesta
        vm().resolverAhora()
        coVerify(exactly = 1) { repo.vender("a", conPin.cuerpo) }
        assertEquals(listOf(conPin), store.delNegocio("a"))
    }

    @Test fun `AUTORIZACION_NO_SIRVE no borra la venta guardada ni abre ventanas`() = runBlocking {
        assertTrue(store.guardar(conPin))
        coEvery { repo.vender("a", conPin.cuerpo) } returns rechazo(403, "AUTORIZACION_NO_SIRVE")
        val vm = vm(); vm.resolverAhora()
        assertEquals(listOf(conPin), store.delNegocio("a"))
        assertTrue(vm.ventasListas.value.isEmpty()); assertTrue(vm.recuperados.value.isEmpty())
        assertTrue(vm.porRecuperar.value.isEmpty()); assertTrue(vm.porOfrecerAlArrancar.value.isEmpty())
        assertTrue(store.enVueloDeEsteProceso.isEmpty())
        // Vuelve quien la empezó: la resuelve el mismo recuperador.
        coEvery { repo.vender("a", conPin.cuerpo) } returns Respuesta.Ok(VentaDeTarjetas("o", "n", 500.0,
            sobres = listOf(SobreVendido("g", ultimos4 = "1234", monto = 500.0, deliveryChannel = "PRINTED", status = "PENDING"))))
        vm.resolverAhora()
        assertEquals("o", store.delNegocio("a").single().orderId)
    }

    @Test fun `AUTORIZACION_NO_SIRVE con más de 7 días - se quita`() = runBlocking {
        coEvery { repo.vender("a", conPin.cuerpo) } returns rechazo(403, "AUTORIZACION_NO_SIRVE")
        val sieteDias = 7 * 24 * 60 * 60 * 1000L; val unMinuto = 60_000L
        // Un minuto antes se conserva: ese PIN todavía vive en el SERVIDOR y quien la empezó puede volver.
        val porVencer = conPin.copy(creadaEn = System.currentTimeMillis() - sieteDias + unMinuto)
        assertTrue(store.guardar(porVencer)); vm().resolverAhora()
        assertEquals(listOf(porVencer), store.delNegocio("a"))
        assertTrue(store.quitar("k"))
        assertTrue(store.guardar(porVencer.copy(creadaEn = porVencer.creadaEn - 2 * unMinuto))); vm().resolverAhora()
        assertTrue(store.delNegocio("a").isEmpty())
    }

    /** El SERVIDOR frena con [http] ANTES de procesar: la venta y su PIN se quedan, y la siguiente pasada manda el mismo cuerpo. */
    private fun conservaYReenvia(http: Int, code: String) = runBlocking {
        assertTrue(store.guardar(conPin))
        coEvery { repo.vender("a", conPin.cuerpo) } returns rechazo(http, code)
        val vm = vm(); vm.resolverAhora()
        coVerify(exactly = 1) { repo.vender("a", conPin.cuerpo) }
        assertEquals(listOf(conPin), store.delNegocio("a"))
        assertTrue(store.enVueloDeEsteProceso.isEmpty())
        coEvery { repo.vender("a", conPin.cuerpo) } returns Respuesta.Ok(VentaDeTarjetas("o", "n", 500.0,
            sobres = listOf(SobreVendido("g", ultimos4 = "1234", monto = 500.0, deliveryChannel = "PRINTED", status = "PENDING"))))
        vm.resolverAhora()
        coVerify(exactly = 2) { repo.vender("a", conPin.cuerpo) }
        assertEquals("o", store.delNegocio("a").single().orderId)
    }

    // Codex código 4e-3 r1 #3 y r2 #3.
    @Test fun `un 429 no borra la venta guardada y la siguiente pasada manda lo mismo`() = conservaYReenvia(429, "RATE_LIMITED")
    @Test fun `un 401 con código (cambió la sesión) no borra la venta guardada y la siguiente pasada manda lo mismo`() =
        conservaYReenvia(401, "SESSION_SWITCHED_USER")

    @Test fun `otro rechazo con código la borra como hoy`() = runBlocking {
        assertTrue(store.guardar(conPin))
        coEvery { repo.vender("a", conPin.cuerpo) } returns rechazo(409, "GIFT_CARDS_DISABLED")
        vm().resolverAhora()
        assertTrue(store.delNegocio("a").isEmpty())
    }
}
