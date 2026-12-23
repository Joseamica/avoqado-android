package com.avoqado.pos.giftcards

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.payment.data.comoEstadoDeLaCuenta
import com.avoqado.pos.payment.presentation.avisarQueSigueAbierta
import com.avoqado.pos.payment.presentation.leeAlAbrir
import com.avoqado.pos.payment.presentation.releeAlVolverLaRed
import com.avoqado.pos.payment.presentation.CobroDeCuentaViewModel
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Assert.*

class CuentasAbiertasConSaldoTest {
    /** hz:a5bfa5e4:D6: la ventana de la cuenta dice cuánto falta y de cuánto; sin el total, sólo lo que falta. */
    @Test fun laCuentaDiceCuantoFaltaYDeCuanto() {
        assertEquals("Falta $20.00 de $100.00", com.avoqado.pos.payment.presentation.textoFaltaDe(2000, 10000))
        assertEquals("Falta $20.00", com.avoqado.pos.payment.presentation.textoFaltaDe(2000, 0))
        assertEquals("Falta $20.00", com.avoqado.pos.payment.presentation.textoFaltaDe(2000, 2000))
    }

    /** hz:a5bfa5e4:D6 (Codex r1 #6): el aviso «La cuenta sigue abierta» sólo si la última lectura dice que sigue debiendo. */
    @Test fun elAvisoDeCuentaAbiertaSoloSiSigueDebiendo() {
        val debe = OrderDetail("o", esDeMesa = false, total = 100.0, preBillBalance = PreBillBalance(10000, 8000, 2000, 0))
        assertTrue(com.avoqado.pos.payment.presentation.sigueConSaldo(debe))
        assertFalse("sin leer", com.avoqado.pos.payment.presentation.sigueConSaldo(null))
        assertFalse("otra caja la pagó", com.avoqado.pos.payment.presentation.sigueConSaldo(debe.copy(paymentStatus = "PAID")))
        assertFalse("ya no debe", com.avoqado.pos.payment.presentation.sigueConSaldo(debe.copy(preBillBalance = PreBillBalance(10000, 10000, 0, 0))))
        listOf("CANCELLED", "DELETED").forEach {
            assertFalse("cuenta $it", com.avoqado.pos.payment.presentation.sigueConSaldo(debe.copy(status = it)))
        }
    }

    /** hz:a5bfa5e4:D6 (Codex r2 #5): si la relectura falla al salir (sin red), el aviso sigue lo último que se supo, salvo que el SERVIDOR diga que ya no debe. */
    @Test fun elAvisoAlSalirSinRedSigueLoUltimoQueSeSupo() {
        val aviso = ::avisarQueSigueAbierta
        val debe = OrderDetail("o", esDeMesa = false, total = 100.0, preBillBalance = PreBillBalance(10000, 8000, 2000, 0))
        assertTrue("leída y debe", aviso(debe, false, null))
        assertFalse("leída y pagada", aviso(debe.copy(paymentStatus = "PAID"), true, null))
        assertTrue("sin red: debía", aviso(null, true, "Sin conexión"))
        assertFalse("sin red: ya no debía", aviso(null, false, "Sin conexión"))
        assertFalse("el SERVIDOR dijo que ya no debe", aviso(null, true, com.avoqado.pos.payment.presentation.SIN_SALDO_PENDIENTE))
        assertFalse("la cuenta no existe", aviso(null, true, TextosDeTarjetas.CUENTA_NO_ENCONTRADA))
    }

    /** hz:a5bfa5e4:D6 (plan B): una cuenta nació de un abono con saldo si su `externalId` (del SERVIDOR o el que guardó la caja) es `giftpay:`. */
    @Test fun laCuentaNacidaDeSaldoSeReconocePorSuExternalId() {
        val d = OrderDetail("o", esDeMesa = false)
        assertEquals("giftpay:k", com.avoqado.pos.giftcards.data.cuentaNacidaDeSaldo(d.copy(externalId = "giftpay:k"), null)?.externalId)
        assertEquals("el de la caja si el SERVIDOR no lo manda", "giftpay:k", com.avoqado.pos.giftcards.data.cuentaNacidaDeSaldo(d, "giftpay:k")?.externalId)
        assertNull("una venta de otra forma", com.avoqado.pos.giftcards.data.cuentaNacidaDeSaldo(d.copy(externalId = "sale-1"), "giftpay:k"))
        assertNull("sin nada", com.avoqado.pos.giftcards.data.cuentaNacidaDeSaldo(d, null))
    }

    /** hz:a5bfa5e4:D6: el pago con saldo se llama «Tarjeta de regalo» en el ticket de la cuenta, no «Otra forma de pago». */
    @Test fun elPagoConSaldoSeLlamaTarjetaDeRegaloEnLaCuenta() {
        val d = OrderDetail("o", paymentStatus = "PARTIAL", esDeMesa = false, preBillBalance = PreBillBalance(10000, 8000, 2000, 0),
            payments = listOf(OrderDetailPayment("p1", 500.0, 0.0, "COMPLETED", "OTHER", esSaldoDeTarjeta = true),
                OrderDetailPayment("p2", 1.0, 0.0, "COMPLETED", "OTHER")))
        assertEquals(listOf("Tarjeta de regalo", "Otra forma de pago"),
            d.comoEstadoDeLaCuenta()!!.pagos.map { it.etiqueta })
    }

    /** hz:a5bfa5e4:D6 (Codex r3 #5): la comanda de una cuenta guardada dice los kilos de lo vendido por peso, como la del carrito. */
    @Test fun laComandaDeLaCuentaDiceLosKilosDeLoVendidoPorPeso() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val d = json.decodeFromString<OrderDetail>(
            """{"id":"o","total":50.0,"items":[{"id":"i1","productId":"p1","productName":"Arrachera","quantity":1,"weightQuantity":0.75},
                {"id":"i2","productId":"p2","productName":"Refresco","quantity":2,"categoryId":"barra"},{"id":"i3","productName":"Importe","quantity":1}]}""")
        // Codex r3 #4: la categoría del SERVIDOR gana a la del catálogo de la caja; sin ella (SERVIDOR viejo), la del catálogo.
        val lineas = com.avoqado.pos.payment.presentation.lineasDeCocinaDeLaCuenta(d, mapOf("p1" to "carnes", "p2" to "bebidas-vieja"))
        assertEquals(listOf("Arrachera (0.750 kg)", "Refresco"), lineas.map { it.productName })
        assertEquals(listOf("carnes", "barra"), lineas.map { it.categoryId })
    }

    /** hz:a5bfa5e4:D6 (Codex r4 #6): la comanda de la cuenta conserva el tiempo de cada línea y sale por tiempos, como la del carrito
     *  (así el despachador no saca en papel un tiempo retenido); sin tiempos, sigue por el camino de siempre. */
    @Test fun laComandaDeLaCuentaConservaLosTiemposDeCadaLinea() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val d = json.decodeFromString<OrderDetail>(
            """{"id":"o","total":50.0,"items":[{"id":"i1","productId":"p1","productName":"Torta","quantity":1,"externalId":"combo:c1:g:g1","orderPromotionId":"c1",
                "serviceCourse":{"id":"immediate","label":"Inmediato","kind":"IMMEDIATE"}},
                {"id":"i2","productId":"p2","productName":"Flan","quantity":1,"externalId":"combo:c1:g:g2","orderPromotionId":"c1",
                "serviceCourse":{"id":"desserts","label":"Postres","kind":"STANDARD","preparationVersion":1}}]}""")
        val lineas = com.avoqado.pos.payment.presentation.lineasDeCocinaDeLaCuenta(d, emptyMap())
        assertEquals(listOf(null, 1), lineas.map { it.serviceCourse?.preparationVersion })
        assertEquals(listOf("combo:c1:g:g1", "combo:c1:g:g2"), lineas.map { it.externalId })
        assertEquals(listOf("c1", "c1"), lineas.map { it.orderPromotionId })
        val pedidos = com.avoqado.pos.payment.domain.pedidosPorTiempo(lineas)!!
        assertEquals(listOf(null, "Postres"), pedidos.map { it.curso })
        assertEquals(listOf("En el local", "En el local · Postres"), pedidos.map { it.orderType })
        assertTrue(pedidos.all { it.omitirSinComanda })
        val sinTiempos = json.decodeFromString<OrderDetail>("""{"id":"o","total":50.0,"items":[{"id":"i1","productId":"p1","productName":"Torta","quantity":1}]}""")
        assertNull(com.avoqado.pos.payment.domain.pedidosPorTiempo(com.avoqado.pos.payment.presentation.lineasDeCocinaDeLaCuenta(sinTiempos, emptyMap())))
    }

    /** hz:a5bfa5e4:D6 (Codex r4 #2, #3 y #4): cuándo lee sola la ventana «Cuenta abierta». */
    @Test fun laVentanaLeeSolaSoloCuandoToca() {
        val alAbrir = ::leeAlAbrir
        assertTrue(alAbrir(true, false, false))
        assertTrue(alAbrir(true, true, false)) // Se perdió la cuenta (el proceso murió): hay que leerla para poder cobrar.
        assertFalse(alAbrir(true, true, true)) // Giró la tablet con el cobro abierto: leer lo desmontaría.
        assertFalse(alAbrir(false, false, false))
        val alVolver = ::releeAlVolverLaRed
        assertTrue(alVolver(true, false, true)) // Quedó una lectura pendiente (falló la de abrir, o un cobro terminó sin red).
        assertFalse(alVolver(true, false, false)) // Ya se gastó: un 500 que baja y sube la conexión no la repite en bucle.
        assertFalse(alVolver(true, true, true)) // Con un cobro abierto, nunca.
        assertFalse(alVolver(false, false, true))
    }

    /** hz:bdd815fd:D5: «Pedidos → Cobrar» manda lo que faltaba sólo si lo dijo el SERVIDOR y es lo que cobra la pantalla. */
    @Test fun saldoLeidoDelServidorSoloSiLoDijoElServidorYEsLoQueSeCobra() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val conSaldo = json.decodeFromString<OrderDetail>(
            """{"id":"o","total":50.0,"preBillBalance":{"orderTotalCents":6000,"totalPaidCents":3500,"remainingBalanceCents":2500}}""")
        assertEquals(2500, com.avoqado.pos.payment.presentation.saldoLeidoDelServidor(conSaldo, restanteCents(conSaldo)!!))
        assertNull(com.avoqado.pos.payment.presentation.saldoLeidoDelServidor(conSaldo, 2400))
        // SERVIDOR viejo, sin `preBillBalance`: el importe sale de `total` y el cobro va sin el dato.
        val sinSaldo = json.decodeFromString<OrderDetail>("""{"id":"o","total":50.0}""")
        assertNull(com.avoqado.pos.payment.presentation.saldoLeidoDelServidor(sinSaldo, restanteCents(sinSaldo)!!))
    }

    @Test fun saldoCanonicoSinPropinaConservaElResto() {
        val lectura = runCatching { kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString<OrderDetail>(
            """{"id":"o","total":1000.0,"preBillBalance":{"orderTotalCents":100000,"totalPaidCents":20000,"remainingBalanceCents":80000}}"""
        ) }
        assertTrue("El saldo canónico debe leerse aunque falte la propina: ${lectura.exceptionOrNull()?.javaClass?.simpleName}", lectura.isSuccess)
        val detalle = lectura.getOrThrow()
        assertEquals(80000, restanteCents(detalle))
        assertEquals(0, detalle.preBillBalance?.tipAmountCents)
    }

    @Test fun detalleReleeYNoOfreceConPendiente()=runTest {
        val repo=mockk<TableServiceRepository>()
        val storage=mockk<SecureStorage>();every {storage.venueId} returns "a"
        val locales=mockk<CobrosLocalesDeLaCuenta>()
        var pendiente=true;var reads=0
        coEvery {locales.hayPendiente("a","o")} answers {pendiente}
        var cuenta=OrderDetail("o",esDeMesa=false,cobrosConSaldo=1,total=100.0,preBillBalance=PreBillBalance(10000,2000,8000,0))
        coEvery {repo.getOrderDetail("a","o")} answers {reads++;Result.success(cuenta)}
        val vm=CobroDeCuentaViewModel(repo,storage,mockk<ConnectivityMonitor>(),mockk(relaxed=true),mockk(relaxed=true),locales)
        assertEquals(OfertaDeLaCuenta.COBRO_SIN_SINCRONIZAR,vm.ofertaParaCobrar("o"))
        pendiente=false
        assertEquals(OfertaDeLaCuenta.OFRECER,vm.ofertaParaCobrar("o"))
        assertEquals(2,reads)
        cuenta=cuenta.copy(paymentStatus="PAID")
        assertEquals(OfertaDeLaCuenta.NADA,vm.ofertaParaCobrar("o"))
        assertEquals(3,reads)
        cuenta=cuenta.copy(paymentStatus="PARTIAL",esDeMesa=true)
        assertEquals(OfertaDeLaCuenta.NADA,vm.ofertaParaCobrar("o"))
        cuenta=cuenta.copy(esDeMesa=false)
        assertEquals(OfertaDeLaCuenta.NADA,vm.ofertaParaCobrar("o",laTraeUnCarrito=true))
    }
    @Test fun avisosSonUnoPorCuentaYNuncaIncluyenT1NiOtroNegocio() {
        val fila=SolicitudDeTarjeta(tipo="GIFT_CARD_REDEEM",llave="uno",venueId="a",creadaEn=1,cuerpo="",orderId="o",porTerminar=true,restanteCents=2000)
        val rows=listOf(fila,fila.copy(llave="dos"),fila.copy(llave="t1",orderId=null,nuevaCuenta=true,porTerminar=false,porRecuperar=true))
        val avisos=com.avoqado.pos.giftcards.presentation.avisosDeCuentasConSaldo(rows)
        assertEquals(listOf("o"),avisos.map {it.orderId})
        assertTrue(avisos.all {it.cuerpo.isEmpty()})
    }


    /** Codex r5 #2: el aviso de «la venta quedó pagada» se enseña antes de salir sólo cuando el abono repetido ya figura pagado. */
    @Test fun elAbonoRepetidoQueYaFiguraPagadoAvisaAntesDeSalir() {
        assertTrue(com.avoqado.pos.payment.presentation.pideAvisoAntesDeSalir("PAID"))
        assertFalse(com.avoqado.pos.payment.presentation.pideAvisoAntesDeSalir("PARTIAL"))
        assertFalse(com.avoqado.pos.payment.presentation.pideAvisoAntesDeSalir(null))
    }
}
