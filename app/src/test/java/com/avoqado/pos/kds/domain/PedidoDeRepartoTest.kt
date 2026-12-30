package com.avoqado.pos.kds.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Qué enseña la cocina en un pedido de reparto. El SERVIDOR decide; esto sólo lo lee. */
class PedidoDeRepartoTest {
    private val item = KDSOrderItem(id = "i", productName = "Papas", quantity = 2)
    private fun retiro(i: KDSOrderItem, ahora: Long = 1_000, avisando: Boolean = false) = retiroDelRenglon(i, ahora, avisando)

    @Test fun `una venta normal no ofrece nada`() = assertEquals(RetiroDeRenglon.Nada, retiro(item))

    @Test fun `se puede pedir solo si el SERVIDOR lo dice`() =
        assertEquals(RetiroDeRenglon.SePuedePedir, retiro(item.copy(canReportOutOfStock = true)))

    @Test fun `mientras este aparato avisa no se ofrece otra vez`() =
        assertEquals(RetiroDeRenglon.Avisando, retiro(item.copy(canReportOutOfStock = true), avisando = true))

    @Test fun `P1 lo ya quitado no ofrece ni dice nada mas, aunque el aviso siga en vuelo`() =
        assertEquals(RetiroDeRenglon.Nada, retiro(item.copy(removedAt = "2026-12-29T18:00:00.000Z", lineActionState = "CONFIRMED", canReportOutOfStock = true), avisando = true))

    @Test fun `en duda - se espera hasta su hora y desde ese instante se puede reintentar`() {
        val enDuda = item.copy(lineActionState = "UNCERTAIN", lineActionAttempts = 2, canRetryAt = 5_000)
        assertEquals(RetiroDeRenglon.Esperando, retiro(enDuda, ahora = 4_999))
        assertEquals(RetiroDeRenglon.SinConfirmar(2), retiro(enDuda, ahora = 5_000))
        assertEquals("sin hora no se ofrece", RetiroDeRenglon.Esperando, retiro(enDuda.copy(canRetryAt = null), ahora = 9_999))
        assertEquals("sin número de intento no se puede pedir", RetiroDeRenglon.Esperando, retiro(enDuda.copy(lineActionAttempts = null), ahora = 9_999))
        // El SERVIDOR sólo acepta reintentar lo que está en duda: `PENDING` se convierte solo a los 2 min.
        assertEquals(RetiroDeRenglon.Esperando, retiro(enDuda.copy(lineActionState = "PENDING"), ahora = 9_999))
    }

    @Test fun `lo que la app de reparto no acepto se queda dicho`() =
        assertEquals(RetiroDeRenglon.NoAceptado, retiro(item.copy(lineActionState = "REJECTED")))

    @Test fun `un estado que esta version no conoce no inventa botones`() =
        assertEquals(RetiroDeRenglon.Nada, retiro(item.copy(lineActionState = "ALGO_NUEVO")))

    @Test fun `con dos piezas se dice que se van las dos`() {
        assertEquals("Uber Eats le avisará al cliente y quitará los 2 del pedido. No se puede deshacer.", TextosDeReparto.quitarDetalle(item, "Uber Eats"))
        assertEquals("Uber Eats le avisará al cliente y lo quitará del pedido. No se puede deshacer.", TextosDeReparto.quitarDetalle(item.copy(quantity = 1), "Uber Eats"))
    }

    @Test fun `el boton Repartidor solo sale en la app que dice quien recoge`() {
        fun de(proveedor: String?) = KDSOrder(id = "k", orderNumber = "1", orderType = "A domicilio", items = listOf(item), createdAt = 0,
            status = KDSOrderStatus.NEW, impresionReparto = proveedor?.let { ImpresionReparto(proveedor = it) })
        assertTrue(esDeUber(de("UBER_EATS")))
        assertFalse(esDeUber(de("RAPPI")))
        assertFalse("una venta normal", esDeUber(de(null)))
    }

    @Test fun `P1 el dialogo abierto se cierra si el renglon ya cambio en el tablero`() {
        val visto = item.copy(canReportOutOfStock = true)
        fun con(i: KDSOrderItem) = KDSOrder(id = "k", orderNumber = "1", orderType = "A domicilio", items = listOf(i), createdAt = 0, status = KDSOrderStatus.NEW)
        assertTrue(sigueIgual(con(visto), visto, null, 1_000))
        assertFalse("otra pantalla ya lo pidió", sigueIgual(con(visto.copy(canReportOutOfStock = false, lineActionState = "PENDING")), visto, null, 1_000))
        assertFalse("ya se quitó", sigueIgual(con(visto.copy(removedAt = "2026-12-29T18:00:00.000Z")), visto, null, 1_000))
        assertFalse("ya no son los mismos", sigueIgual(con(visto.copy(quantity = 1)), visto, null, 1_000))
        assertFalse("ya no está", sigueIgual(con(visto.copy(id = "otro")), visto, null, 1_000))
        val enDuda = item.copy(lineActionState = "UNCERTAIN", lineActionAttempts = 2, canRetryAt = 0)
        assertTrue(sigueIgual(con(enDuda), enDuda, 2, 1_000))
        assertFalse("otra pantalla ya reintentó", sigueIgual(con(enDuda.copy(lineActionAttempts = 3)), enDuda, 2, 1_000))
    }

    /** Codex plan r1 #1: al marcar «Listo» se pierde el reintento; no se hace sin avisar, ni en montón. */
    @Test fun `P1 con un producto en duda la comanda avisa antes de salir y no sale en Marcar todas`() {
        fun con(id: String, i: KDSOrderItem) = KDSOrder(id = id, orderNumber = "1", orderType = "A domicilio", items = listOf(i), createdAt = 0, status = KDSOrderStatus.NEW)
        val enDuda = con("k1", item.copy(lineActionState = "UNCERTAIN"))
        assertEquals(listOf("Papas"), esperandoRetiro(enDuda, emptySet()).map { it.productName })
        assertEquals(listOf("Papas"), esperandoRetiro(con("k", item), avisando = setOf("i")).map { it.productName })
        assertEquals("ya quitado o rechazado: nada que esperar", emptyList<KDSOrderItem>(),
            esperandoRetiro(con("k", item.copy(lineActionState = "REJECTED")), emptySet()) + esperandoRetiro(con("k", item.copy(removedAt = "x", lineActionState = "CONFIRMED")), setOf("i")))
        assertEquals(listOf("k2"), idsParaMarcarTodas(listOf(enDuda, con("k2", item)), emptySet()))
        assertEquals("la que este aparato está avisando tampoco (Codex r1 #1)", emptyList<String>(), idsParaMarcarTodas(listOf(con("k2", item)), setOf("i")))
        assertEquals("ni la que se está cancelando", emptyList<String>(), idsParaMarcarTodas(listOf(con("k2", item)), setOf("k2")))
        assertEquals("Falta saber si quitó 2x Papas. Si marcas lista la comanda, ya no podrás reintentarlo desde aquí.",
            TextosDeReparto.listaSinConfirmarDetalle(esperandoRetiro(enDuda, emptySet())))
    }

    // D1: de quién es el pedido y «Cancelar pedido»

    private fun pedido(proveedor: String? = "UBER_EATS", cancelable: Boolean = true, sinAceptar: Boolean = false, i: KDSOrderItem = item) =
        KDSOrder(id = "k", orderNumber = "8", orderType = "A domicilio", needsAcceptance = sinAceptar, items = listOf(i), createdAt = 0, status = KDSOrderStatus.NEW,
            impresionReparto = proveedor?.let { ImpresionReparto(proveedor = it) }, customerName = "Ana", customerContact = "+52 55 0000 0000 · PIN 123", canCancelDelivery = cancelable)

    @Test fun `el cliente se lee con lo que haya, y solo en un pedido de Uber`() {
        assertEquals("Ana\n+52 55 0000 0000 · PIN 123", clienteDe(pedido()))
        assertEquals("Ana", clienteDe(pedido().copy(customerContact = null)))
        assertEquals("nada que enseñar, nada que pintar", null, clienteDe(pedido().copy(customerName = null, customerContact = null)))
        assertEquals("una venta normal se ve como siempre", null, clienteDe(pedido(proveedor = null)))
    }

    @Test fun `P1 cancelar solo sale si el SERVIDOR lo deja, ya aceptado y sin un producto en duda`() {
        assertTrue(sePuedeCancelar(pedido(), emptySet()))
        assertFalse(sePuedeCancelar(pedido(cancelable = false), emptySet()))
        assertFalse("sin aceptar, el botón es «No puedo»", sePuedeCancelar(pedido(sinAceptar = true), emptySet()))
        assertFalse("en Rappi no se cancela desde aquí", sePuedeCancelar(pedido(proveedor = "RAPPI"), emptySet()))
        assertFalse(sePuedeCancelar(pedido(i = item.copy(lineActionState = "UNCERTAIN")), emptySet()))
        assertFalse("este aparato le está avisando de un producto", sePuedeCancelar(pedido(), setOf("i")))
    }

    // MARK: - D4: «Me saturé», un renglón por app

    @Test fun `P1 me sature - con dos apps cada renglon dice de cual habla`() {
        val uber = CanalReparto(id = "u", proveedor = "UBER_EATS", pausado = false, pausadoHasta = null)
        val rappi = uber.copy(id = "r", proveedor = "RAPPI")
        assertEquals(listOf("Uber Eats · recibiendo pedidos", "Rappi · recibiendo pedidos"), listOf(uber, rappi).map { TextosDeReparto.canal(it, null) })
        assertEquals("Rappi en pausa · se reanuda en 19:05", TextosDeReparto.canal(rappi.copy(pausado = true), 1_145_000))
        assertEquals("Uber Eats · pausado por el administrador", TextosDeReparto.canal(uber.copy(pausado = true), null))
        assertEquals("se acabó el reloj: no la pausó el dueño", "Uber Eats · reanudando…", TextosDeReparto.canal(uber.copy(pausado = true), 0))
        assertEquals("una app que esta versión no conoce", "Reparto · recibiendo pedidos", TextosDeReparto.canal(uber.copy(proveedor = "NUEVA"), null))
        assertEquals("Frenar Rappi", TextosDeReparto.frenarTitulo("Rappi"))
        assertEquals("Dejarás de recibir pedidos de Rappi. Se reanuda solo cuando pase el tiempo.", TextosDeReparto.frenarDetalle("Rappi"))
    }
}
