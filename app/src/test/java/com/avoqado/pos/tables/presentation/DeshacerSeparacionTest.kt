package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.database.SyncIntentEntity.Companion.STATUS_REJECTED
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.payment.data.CashPaymentRepository
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import com.avoqado.pos.payment.domain.PagoPreparadoDeMesa
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel.CambioDeMesa
import com.avoqado.pos.tables.data.CuentaDeOrigen
import com.avoqado.pos.tables.data.MergeOrdersRequest
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.data.TablesResponse
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * hz:14c40593:D4 · «Deshacer separación»: lo que se fue regresa a la cuenta de la que salió, con y sin internet, y cuándo ya no se puede.
 * Pantalla, repositorio y cola reales sobre la «Mesa 4» ([mesa4]): $247.50 = Tacos $118.80 + Refresco $39.60 + Pozole $89.10.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeshacerSeparacionTest : ConTabletaDePrueba() {
    private val yaSeCobro = "Ya se cobró después de separar: esta separación ya no se puede deshacer."
    private val huboCambios = "Hubo cambios después de separar: para deshacer, espera a que se sincronicen."
    private val faltaInternet = "Esta separación ya se sincronizó: para deshacer hace falta internet."
    private val terminal = "Hay un cobro con tarjeta en curso para esta cuenta: cancélalo o espera a que termine."
    private val enviaAntes = "Envía o quita los productos pendientes antes de deshacer"
    private val cancelada = "Esta cuenta está cancelada, abre una nueva."
    private val cambioDespues = "La cuenta cambió después de separar. Para unirlas usa «Fusionar cuentas»: se quedan los importes de ahora."

    // MARK: - Lo que toca y lo que lee el MESERO

    /** Toca «Deshacer separación» y contesta el aviso que sale. */
    private fun TestScope.tocar(pantalla: TableOrderViewModel): String? {
        val toque = pantalla.deshacerSeparacion()
        esperarHasta("deshacer") { toque.isCompleted && !pantalla.isLoadingCheck.value }
        return pantalla.blockedNotice.value ?: pantalla.mensajeSinRed.value ?: pantalla.actionMessage.value
    }

    /** Separa el Pozole sin internet y se queda viendo la cuenta nueva; contesta su llave. */
    private fun TestScope.pozoleAparte(pantalla: TableOrderViewModel): String {
        assertNull(separar(pantalla, "i3"))
        return verLaNueva(pantalla).also { esperarHasta("leer lo que debe") { pantalla.saldoDeMesaConocido } }
    }

    private fun total(pantalla: TableOrderViewModel) = pantalla.renglones() to pantalla.payableTotalCents
    private val completa = listOf("Tacos", "Refresco", "Pozole") to 24750

    // MARK: - Con internet

    private val pedidas = mutableListOf<MergeOrdersRequest>()

    /** El SERVIDOR ya tiene las dos cuentas (las separó [llave], de esta tablet o de otra) y aquí se ve la nueva, sin borrador. */
    private suspend fun TestScope.leidaDelServidor(): TableOrderViewModel {
        tablet.cuentas["o2"] = mesa4(POZOLE, total = 89.1, version = 1).copy(id = "o2", orderNumber = "1002", separadaDe = CuentaDeOrigen("o1", "1001", "llave-de-otra"))
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", total = 158.4, itemCount = 2, version = 4), OpenCheckSummary("o2", "1002", total = 89.1, itemCount = 1))
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = mesa4(TACOS, REFRESCO, total = 158.4, version = 4))
        ver(pantalla, "o2")
        return pantalla
    }

    private fun elServidorContesta(respuesta: () -> SimpleSuccessResponse = {
        tablet.cuentas["o1"] = mesa4(version = 6)
        tablet.plano = planoConMesa4()
        SimpleSuccessResponse(true)
    }) = coEvery { tablet.api.mergeOrders(SUCURSAL, "o1", any()) } answers { pedidas += thirdArg<MergeOrdersRequest>(); tablet.enLinea(respuesta) }

    private fun rechazo(codigo: String, mensaje: String) = HttpException(Response.error<Any>(409,
        """{"code":"$codigo","message":"$mensaje"}""".toResponseBody("application/json".toMediaType())))

    @Test fun `con internet regresa a la original, también lo que separó otra tablet`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta()
        assertEquals("o1", pantalla.separadaDe)
        assertNull(pantalla.motivoParaNoDeshacer)

        assertEquals("Separación deshecha", tocar(pantalla))
        assertFalse(pantalla.actionIsError.value)
        val pedida = pedidas.single()
        assertEquals(listOf("o2", true, true), listOf(pedida.sourceOrderId, pedida.porCuenta, pedida.deshacerSeparacion))
        assertEquals(listOf("o1", "o1"), listOf(pantalla.cambioDeCuenta.value?.sesion?.orderId, tablet.sesion.current()?.orderId))
        assertEquals("sólo cambia de cuenta: no abre ningún cobro", false, pantalla.cambioDeCuenta.value?.cobrar)
        assertEquals(completa, total(pantalla))
        assertEquals(listOf("o1"), cuentas().map { it.id })
        assertEquals(emptyList<String>(), tablet.enLaCola())
        assertNull("la original no salió de ninguna", pantalla.separadaDe)
    }

    @Test fun `con una separada que esta tablet hizo en línea, lo que se había ido regresa a la vista`() = runTest {
        val pantalla = leidaDelServidor()
        // La original no se ha vuelto a leer desde que se separó: su borrador todavía dice que el Pozole se fue.
        tablet.borradores.cambiarSeparados(SUCURSAL, "o1") { mapOf("llave-de-otra" to setOf("i3")) }
        elServidorContesta()
        assertEquals("Separación deshecha", tocar(pantalla))
        assertEquals(completa, total(pantalla))
    }

    @Test fun `si la cuenta cambió después, la ventana ofrece fusionarlas`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta { throw rechazo("SEPARACION_CAMBIO", cambioDespues) }
        assertNull("lo dice la ventana, no un aviso", tocar(pantalla))
        assertEquals("la ventana recuerda con cuál se fusiona", "o1", pantalla.noSePuedeDeshacer.value)
        siguesEnLaSeparada(pantalla)
        assertEquals(cambioDespues, com.avoqado.pos.tables.domain.LA_CUENTA_CAMBIO_DESPUES)
        assertEquals("la separada sigue ahí", listOf("o1", "o2"), cuentas().map { it.id })
        assertEquals(emptyList<String>(), tablet.enLaCola())

        elServidorContesta()
        pantalla.fusionarLaQueCambio()
        esperarHasta("fusionar") { pantalla.actionMessage.value != null && !pantalla.isLoadingCheck.value }
        assertEquals("Cuentas fusionadas", pantalla.actionMessage.value)
        assertEquals("es una fusión normal", listOf("o2", null), pedidas.last().let { listOf(it.sourceOrderId, it.deshacerSeparacion) })
        assertNull(pantalla.noSePuedeDeshacer.value)
        assertEquals(listOf("o1", "o1"), listOf(pantalla.cambioDeCuenta.value?.sesion?.orderId, tablet.sesion.current()?.orderId))
        assertEquals(completa, total(pantalla))
    }

    // MARK: - No se pudo: el MESERO se queda donde estaba, con la cuenta que debe a la vista

    private val yaSeCobroLaOtra = "La otra cuenta ya se cobró: esta separación ya no se puede deshacer."

    private fun siguesEnLaSeparada(pantalla: TableOrderViewModel) {
        assertEquals(listOf("o2", "o2"), listOf(pantalla.cambioDeCuenta.value?.sesion?.orderId, tablet.sesion.current()?.orderId))
        assertEquals(false, pantalla.cambioDeCuenta.value?.cobrar)
        assertEquals(listOf("Pozole") to 8910, total(pantalla))
        assertEquals(emptyList<String>(), tablet.enLaCola())
    }

    @Test fun `si el SERVIDOR dice que no, el motivo se lee en la cuenta separada`() = runTest {
        for ((codigo, mensaje) in listOf("SEPARACION_COBRADA" to yaSeCobroLaOtra, "ORDER_MOVED" to com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR)) {
            val pantalla = leidaDelServidor()
            elServidorContesta { throw rechazo(codigo, mensaje) }
            assertEquals(mensaje, tocar(pantalla))
            assertTrue(pantalla.actionIsError.value)
            siguesEnLaSeparada(pantalla)
        }
    }

    /** 🔴 DINERO (hz:f240839f:D18, Codex r8): ya en la original y por regresar sola a la separada, «Pagar» cobraba ésa. */
    @Test fun `mientras puede regresar sola a la separada no se cobra`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta { throw rechazo("SEPARACION_COBRADA", yaSeCobroLaOtra) }
        val releyendo = CompletableDeferred<Unit>()
        val sigue = CompletableDeferred<Unit>()
        coEvery { tablet.api.getTables(SUCURSAL, any()) } coAnswers { releyendo.complete(Unit); sigue.await(); TablesResponse(data = tablet.plano) }
        val toque = pantalla.deshacerSeparacion()
        esperarHasta("releer el plano") { releyendo.isCompleted }
        assertEquals("montaje: se ve la original", "o1", tablet.sesion.current()?.orderId)
        assertTrue(pantalla.cambiaraDeCuenta.value)
        assertFalse(pantalla.esLaCuentaALaVista(tablet.sesion.current()))
        sigue.complete(Unit)
        esperarHasta("regresar") { toque.isCompleted && !pantalla.isLoadingCheck.value }
        siguesEnLaSeparada(pantalla)
        assertFalse(pantalla.cambiaraDeCuenta.value)
        assertTrue(pantalla.esLaCuentaALaVista(tablet.sesion.current()))
        // Y si el MESERO elige otra antes de que la pantalla recoja ese regreso, ya no la pisa.
        ver(pantalla, "o1")
        assertNull(pantalla.cambioDeCuenta.value)
    }

    /** Codex r9: ya deshecha no va a regresar; con la red lenta «Pagar» seguía apagado hasta releer el plano. */
    @Test fun `ya deshecha se puede cobrar aunque el plano tarde`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta()
        val releyendo = CompletableDeferred<Unit>()
        val sigue = CompletableDeferred<Unit>()
        coEvery { tablet.api.getTables(SUCURSAL, any()) } coAnswers { releyendo.complete(Unit); sigue.await(); TablesResponse(data = tablet.plano) }
        val toque = pantalla.deshacerSeparacion()
        esperarHasta("releer el plano") { releyendo.isCompleted }
        assertFalse(pantalla.cambiaraDeCuenta.value)
        assertTrue(pantalla.esLaCuentaALaVista(tablet.sesion.current()))
        sigue.complete(Unit)
        esperarHasta("terminar") { toque.isCompleted }
    }

    /** hz:dcc82294:D6 (auditoría r1 #1): releer el plano puede tardar 30 s; el motivo no se pierde con la pantalla. */
    @Test fun `si sale de la mesa mientras se relee el plano, el motivo lo dice el plano`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta { throw rechazo("SEPARACION_COBRADA", yaSeCobroLaOtra) }
        val releyendo = CompletableDeferred<Unit>()
        coEvery { tablet.api.getTables(SUCURSAL, any()) } coAnswers { releyendo.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        pantalla.deshacerSeparacion()
        esperarHasta("releer el plano") { releyendo.isCompleted }
        pantalla.viewModelScope.cancel()
        val plano = tablet.planoDeMesas()
        plano.startPolling()
        esperarHasta("avisar") { plano.actionMessage.value != null }
        assertEquals("Mesa 4: No se pudo deshacer la separación: $yaSeCobroLaOtra", plano.actionMessage.value)
        assertTrue(plano.actionIsError.value)
    }

    @Test fun `si «Fusionar cuentas» falla, también regresa a la separada`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta { throw rechazo("SEPARACION_CAMBIO", cambioDespues) }
        tocar(pantalla)
        elServidorContesta { throw rechazo("X", "La cuenta origen ya tiene pagos; no se puede fusionar") }
        pantalla.fusionarLaQueCambio()
        esperarHasta("fallar") { pantalla.actionMessage.value != null && !pantalla.isLoadingCheck.value }
        assertEquals("La cuenta origen ya tiene pagos; no se puede fusionar", pantalla.actionMessage.value)
        siguesEnLaSeparada(pantalla)
    }

    @Test fun `si otra tablet ya la deshizo, se queda en la original y ahí lo lee`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta {
            tablet.cuentas["o1"] = mesa4(version = 6)
            tablet.plano = planoConMesa4()
            throw rechazo("SEPARACION_YA_DESHECHA", "Esta separación ya se deshizo.")
        }
        assertEquals("Esta separación ya se deshizo.", tocar(pantalla))
        assertEquals("o1", tablet.sesion.current()?.orderId)
        assertEquals(completa, total(pantalla))
    }

    @Test fun `lo que se agregó en la original mientras contestaba no se borra`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta { pantalla.addCustomAmount("Café", 3_000); throw rechazo("SEPARACION_CAMBIO", cambioDespues) }
        assertEquals("sin la ventana, el motivo", cambioDespues, tocar(pantalla))
        assertEquals("o1", tablet.sesion.current()?.orderId)
        assertEquals(1, pantalla.pendingCount)
        assertNull(pantalla.noSePuedeDeshacer.value)
    }

    // MARK: - La tenía abierta (o en un plano viejo) y otra tablet la deshizo o la juntó

    /** Lo que contesta el SERVIDOR de una cuenta cancelada: sin productos, en $0.00 y, si se juntó, con cuál. */
    private fun canceladaEnElServidor(juntadaCon: CuentaDeOrigen?) {
        tablet.cuentas["o2"] = mesa4(total = 0.0, version = 2).copy(id = "o2", orderNumber = "1002", status = "CANCELLED", items = emptyList(), juntadaCon = juntadaCon)
    }

    private fun TestScope.releer(pantalla: TableOrderViewModel) {
        pantalla.loadCheck()
        esperarHasta("releerla") { pantalla.check.value?.status == "CANCELLED" && !pantalla.isLoadingCheck.value }
    }

    @Test fun `la que otra tablet ya juntó lo dice al leerla, no recibe productos y no borra lo que no se había enviado`() = runTest {
        val juntada = com.avoqado.pos.payment.domain.CancelacionDeCobro.CUENTA_JUNTADA
        val pantalla = leidaDelServidor()
        pantalla.addCustomAmount("Café", 3_000)
        canceladaEnElServidor(CuentaDeOrigen("o1", "1001"))
        releer(pantalla)
        assertEquals(juntada, pantalla.blockedNotice.value)
        assertEquals("nadie la cambia sola de cuenta", "o2", tablet.sesion.current()?.orderId)

        pantalla.addCustomAmount("Pan", 1_000)
        assertEquals("el Café sigue y el Pan no entra", 1, pantalla.pendingCount)
        assertEquals("el aviso no se va con el toque", juntada, pantalla.blockedNotice.value)

        ver(pantalla, "o1")
        assertNull("en otra cuenta ya no es cierto", pantalla.blockedNotice.value)
        ver(pantalla, "o2") // el plano viejo la sigue enseñando
        assertEquals(juntada, pantalla.blockedNotice.value)
    }

    /** hz:815d3a29:D2: se quedaba en pantalla con «Pagar $…» y recibía productos, como si siguiera abierta. */
    @Test fun `la que otra caja canceló lo dice sola, no se cobra, no recibe ni manda productos y no borra lo que no se había enviado`() = runTest {
        val pantalla = leidaDelServidor()
        pantalla.addCustomAmount("Café", 3_000)
        canceladaEnElServidor(juntadaCon = null)
        pantalla.revisarCambiosDeOtroAparato() // nadie toca nada: lo ve el vigía
        esperarHasta("enterarse") { pantalla.check.value?.status == "CANCELLED" && !pantalla.isLoadingCheck.value }
        assertEquals(cancelada, pantalla.blockedNotice.value)
        assertEquals("nadie la saca de la pantalla", "o2", tablet.sesion.current()?.orderId)

        pantalla.addCustomAmount("Pan", 1_000)
        assertEquals("el Café sigue y el Pan no entra", 1, pantalla.pendingCount)
        var mandada: Boolean? = null
        pantalla.sendRound { ok, _ -> mandada = ok }
        assertEquals("la ronda ni sale", false, mandada)
        assertEquals("el Café no se pierde", 1, pantalla.pendingCount)
        assertTrue("ni queda en la cola", tablet.disco.filas.none { it.type == "ADD_ITEMS" })

        pantalla.clearPending()
        pantalla.dismissBlockedNotice()
        assertFalse("no abre el cobro", abreElCobro(pantalla))
        assertEquals(cancelada, pantalla.blockedNotice.value)
        ver(pantalla, "o1")
        assertNull("en otra cuenta ya no es cierto", pantalla.blockedNotice.value)
    }

    /** 🔴 DINERO: «abre una nueva» invitaba a cobrar otra vez el abono que este aparato ya recibió y el SERVIDOR todavía no conoce. */
    @Test fun `si este aparato guarda un cobro por revisar de la cancelada, eso se dice primero`() = runTest {
        tablet.colaDeCobros = mockk(relaxed = true) {
            coEvery { efectivoDelPedido(any()) } returns EfectivoDelPedido.NINGUNO
            coEvery { efectivoDelPedido("o2") } returns EfectivoDelPedido.POR_REVISAR
            coEvery { cobrosDelPedido(any(), any()) } returns emptyList()
        }
        val pantalla = leidaDelServidor()
        canceladaEnElServidor(juntadaCon = null)
        releer(pantalla)
        esperarHasta("leer la cola") { pantalla.blockedNotice.value == MESA_COBRO_POR_REVISAR }
        pantalla.addCustomAmount("Pan", 1_000)
        esperarHasta("leer la cola otra vez") { pantalla.blockedNotice.value == MESA_COBRO_POR_REVISAR }
        assertEquals("sigue sin recibir productos", 0, pantalla.pendingCount)
    }

    /** Un abono ya cobrado que llega tarde la reabre en el SERVIDOR: la pantalla no se queda diciendo que está cancelada. */
    @Test fun `si la cancelada se reabre, el aviso se quita y vuelve a recibir productos`() = runTest {
        val pantalla = leidaDelServidor()
        val abierta = tablet.cuentas.getValue("o2")
        canceladaEnElServidor(juntadaCon = null)
        releer(pantalla)
        tablet.cuentas["o2"] = abierta.copy(version = 3)
        pantalla.loadCheck()
        esperarHasta("reabrirse") { pantalla.check.value?.status == abierta.status && !pantalla.isLoadingCheck.value }
        assertNull(pantalla.blockedNotice.value)
        pantalla.addCustomAmount("Pan", 1_000)
        assertEquals(1, pantalla.pendingCount)
    }

    @Test fun `los otros rechazos se leen tal cual y el botón se quita`() = runTest {
        for ((codigo, mensaje) in listOf("SEPARACION_YA_DESHECHA" to "Esta separación ya se deshizo.",
            "SEPARACION_NO_ES_ESTA_PAREJA" to "Estas dos cuentas no salieron de la misma separación.")) {
            val pantalla = leidaDelServidor()
            elServidorContesta { throw rechazo(codigo, mensaje) }
            assertEquals(mensaje, tocar(pantalla))
            assertTrue(pantalla.actionIsError.value)
            assertNull(pantalla.noSePuedeDeshacer.value)
            // El SERVIDOR ya no la da por separada: al volver a verla, no hay botón aunque esta tablet la haya separado.
            tablet.cuentas["o2"] = tablet.cuentas.getValue("o2").copy(separadaDe = null)
            tablet.borradores.save(SUCURSAL, "o2", emptyList(), emptyMap(), separadaDe = "o1")
            ver(pantalla, "o2")
            assertNull(pantalla.separadaDe)
        }
    }

    @Test fun `si se pierde la respuesta, el mismo toque espera en la cola y nadie cobra encima`() = runTest {
        val pantalla = leidaDelServidor()
        elServidorContesta { throw SocketTimeoutException("sin respuesta") }
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(listOf("MERGE_ORDERS PENDING"), tablet.enLaCola())
        val fila = tablet.disco.filas.single()
        assertEquals("la misma llave", pedidas.single().httpOperation?.id, fila.id)
        assertEquals(listOf("o1", "o2", "true"), listOf("orderId", "sourceOrderId", "deshacerSeparacion").map { json(fila.payloadJson).getValue(it).jsonPrimitive.content })
        assertFalse(abreElCobro(pantalla))
        ver(pantalla, "o2")
        assertFalse(abreElCobro(pantalla))
    }

    // MARK: - Sin internet, detrás de su separación

    @Test fun `sin internet la cuenta queda como estaba, también al volver a abrir la app`() = runTest {
        val pantalla = mesa4EnPantalla()
        val k = pozoleAparte(pantalla)
        assertEquals("o1", pantalla.separadaDe)
        assertNull(pantalla.motivoParaNoDeshacer)

        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(listOf("SPLIT_ORDER PENDING", "MERGE_ORDERS PENDING"), tablet.enLaCola())
        val payload = tablet.payload("MERGE_ORDERS")
        assertEquals(listOf("o1", k, "true", "true"), listOf("orderId", "sourceLocalOrderId", "porCuenta", "deshacerSeparacion").map { payload.getValue(it).jsonPrimitive.content })
        assertEquals("o1", tablet.sesion.current()?.orderId)
        assertEquals(completa, total(pantalla))
        assertEquals(listOf(Triple("o1", 247.5, 3)), cuentas().map { Triple(it.id, it.total, it.itemCount) })

        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        tablet.abrirMesa4()
        val otraVez = tablet.pantalla()
        otraVez.loadCheck()
        esperarHasta("volver a leer") { otraVez.payableTotalCents == 24750 && !otraVez.isLoadingCheck.value }
        assertEquals(completa, total(otraVez))
        assertEquals(1, cuentas().size)
    }

    @Test fun `la segunda se deshace y la primera sigue aparte`() = runTest {
        val pantalla = mesa4EnPantalla()
        val pozole = pozoleAparte(pantalla)
        ver(pantalla, "o1")
        assertNull(separar(pantalla, "i2"))
        verLaNueva(pantalla)
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(listOf("Tacos", "Refresco") to 15840, total(pantalla))
        assertEquals(listOf(Triple("o1", 158.4, 2), Triple(pozole, 89.1, 1)), cuentas().map { Triple(it.id, it.total, it.itemCount) })
    }

    @Test fun `separar, deshacer y separar otra vez`() = runTest {
        val pantalla = mesa4EnPantalla()
        val primera = pozoleAparte(pantalla)
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        val segunda = pozoleAparte(pantalla)
        assertEquals(listOf("Pozole") to 8910, total(pantalla))
        assertEquals(listOf("o1", segunda), cuentas().map { it.id })
        assertTrue(primera != segunda)
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(completa, total(pantalla))
        assertEquals(listOf("SPLIT_ORDER", "MERGE_ORDERS", "SPLIT_ORDER", "MERGE_ORDERS").map { "$it PENDING" }, tablet.enLaCola())
    }

    @Test fun `una mesa abierta sin internet se separa y se deshace`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla()
        val ronda = mandarRonda(pantalla, "Agua" to 5_000, "Pay" to 3_000)
        assertNull(separar(pantalla, "sync:$ronda:1"))
        verLaNueva(pantalla)
        assertEquals("local-1", pantalla.separadaDe)
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(listOf("Agua", "Pay"), pantalla.renglones())
        assertEquals("local-1", tablet.payload("MERGE_ORDERS").getValue("localOrderId").jsonPrimitive.content)
        assertEquals(listOf("local-1"), cuentas().map { it.id })
    }

    // MARK: - La propina de la original elegida y sin cobrar (H47)

    private val conPropina = PreparacionDeMesa(propinaPendienteCents = 2400, revision = 1)

    @Test fun `al deshacer, la original vuelve a preguntar la propina`() = runTest {
        val pantalla = leidaDelServidor()
        tablet.preparaciones["o1"] = conPropina
        elServidorContesta()
        assertEquals("Separación deshecha", tocar(pantalla))
        assertEquals(0, tablet.preparaciones["o1"]?.propinaPendienteCents)
    }

    @Test fun `si el SERVIDOR no la deshace, la propina de la original se queda`() = runTest {
        val pantalla = leidaDelServidor()
        tablet.preparaciones["o1"] = conPropina
        elServidorContesta { throw rechazo("SEPARACION_CAMBIO", cambioDespues) }
        assertNull(tocar(pantalla))
        assertEquals(conPropina, tablet.preparaciones["o1"])
    }

    @Test fun `y sin internet también`() = runTest {
        val pantalla = mesa4EnPantalla()
        pozoleAparte(pantalla)
        tablet.preparaciones["o1"] = conPropina
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(0, tablet.preparaciones["o1"]?.propinaPendienteCents)
    }

    @Test fun `lo que la original ya tenía preparado no se toca`() = runTest {
        val pantalla = mesa4EnPantalla()
        pozoleAparte(pantalla)
        val preparado = conPropina.copy(pagos = listOf(PagoPreparadoDeMesa(1, 5000, FormaPreparadaDeMesa.Efectivo())))
        tablet.preparaciones["o1"] = preparado
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(preparado, tablet.preparaciones["o1"])
    }

    @Test fun `dos toques son un deshacer`() = runTest {
        val pantalla = mesa4EnPantalla()
        pozoleAparte(pantalla)
        val toques = List(2) { pantalla.deshacerSeparacion() }
        esperarHasta("terminar los dos") { toques.all { it.isCompleted } && !pantalla.isLoadingCheck.value }
        assertEquals(listOf("SPLIT_ORDER PENDING", "MERGE_ORDERS PENDING"), tablet.enLaCola())
        assertEquals(completa, total(pantalla))
    }

    // Con 3 s por respuesta pasaban ~8 s sin nada en pantalla (visto en la tableta).
    @Test fun `mientras el SERVIDOR contesta dice que está deshaciendo, también ya en la original`() = runTest {
        for (acepta in listOf(false, true)) {
            val pantalla = leidaDelServidor()
            assertFalse(pantalla.deshaciendo.value)
            val respuesta = CompletableDeferred<Unit>()
            var pedida = false
            coEvery { tablet.api.mergeOrders(SUCURSAL, "o1", any()) } coAnswers {
                pedida = true
                respuesta.await()
                if (!acepta) throw rechazo("SEPARACION_COBRADA", yaSeCobroLaOtra)
                tablet.cuentas["o1"] = mesa4(version = 6)
                tablet.plano = planoConMesa4()
                SimpleSuccessResponse(true)
            }
            val toque = pantalla.deshacerSeparacion()
            esperarHasta("pedirlo") { pedida }
            assertEquals("o1", tablet.sesion.current()?.orderId)
            assertTrue("ya en la original", pantalla.deshaciendo.value)
            respuesta.complete(Unit)
            esperarHasta("deshacer") { toque.isCompleted && !pantalla.isLoadingCheck.value }
            assertFalse("terminó, acepta: $acepta", pantalla.deshaciendo.value)
        }
    }

    @Test fun `con un tiempo liberado detrás también se puede`() = runTest {
        val pantalla = mesa4EnPantalla()
        val k = pozoleAparte(pantalla)
        tablet.encolar("KDS_ITEM_PROGRESS", """{"localOrderId":"$k","status":"COOKING"}""")
        tablet.encolar("CLEAR_TABLE", """{"tableId":"m4","expectedOrderId":"o1"}""")
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        assertEquals(completa, total(pantalla))
    }

    @Test fun `si el SERVIDOR lo rechaza al subir, las dos cuentas regresan a la vista`() = runTest {
        val pantalla = mesa4EnPantalla()
        pozoleAparte(pantalla)
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, tocar(pantalla))
        tablet.sincronizar { tipo, payload ->
            if (tipo == "SPLIT_ORDER") {
                tablet.cuentas["o1"] = mesa4(TACOS, REFRESCO, total = 158.4, version = 4)
                tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", total = 158.4, itemCount = 2, version = 4), OpenCheckSummary("o2", "1002", total = 89.1, itemCount = 1))
                separacionSubida(payload)
            } else SyncAck("", "REJECTED", errorCode = "SEPARACION_CAMBIO", message = cambioDespues)
        }
        esperarHasta("ver las dos") { tablet.enLaCola() == listOf("SPLIT_ORDER ACKED", "MERGE_ORDERS REJECTED") &&
            pantalla.renglones() == listOf("Tacos", "Refresco") && !pantalla.isLoadingCheck.value && cuentas().size == 2 }
        assertEquals(listOf("o1", "o2"), cuentas().map { it.id })
    }

    @Test fun `fusionar cuentas no lleva la marca, ni en línea ni en la cola`() = runTest {
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", total = 247.5, version = 3), OpenCheckSummary("o9", "1009", total = 50.0))
        val pantalla = mesa4EnPantalla(sinRed = false)
        elServidorContesta()
        var dijo: String? = null
        pantalla.mergeFrom("o9") { _, msg -> dijo = msg }
        esperarHasta("fusionar") { dijo == "Cuentas fusionadas" }
        assertNull(pedidas.single().deshacerSeparacion)
        tablet.conRed.value = false
        pantalla.mergeFrom("o9") { _, msg -> dijo = msg }
        esperarHasta("encolar") { dijo == SE_APLICARA_AL_SINCRONIZAR }
        assertFalse("deshacerSeparacion" in tablet.payload("MERGE_ORDERS"))
    }

    // MARK: - Lo que lo frena: el botón en gris, al tocar el mismo texto, y ninguna fila de más

    /** [pasa] después de separar el Pozole; el botón sale en gris con [motivo], tocarlo lo dice y no cambia nada. */
    private fun frena(motivo: String, sinRed: Boolean = true, enGris: Boolean = true, pasa: suspend TestScope.(TableOrderViewModel, String) -> Unit) = runTest {
        val pantalla = if (sinRed) mesa4EnPantalla() else leidaDelServidor()
        val k = if (sinRed) pozoleAparte(pantalla) else "o2"
        pasa(pantalla, k)
        val antes = tablet.enLaCola()
        if (enGris) {
            pantalla.loadCheck()
            runCatching { esperarHasta("pintarse en gris") { pantalla.motivoParaNoDeshacer != null && !pantalla.isLoadingCheck.value } }
            assertEquals(motivo, pantalla.motivoParaNoDeshacer)
        }
        assertEquals(motivo, tocar(pantalla))
        assertEquals(antes, tablet.enLaCola())
        assertEquals(k, tablet.sesion.current()?.orderId)
        assertEquals(listOf("Pozole"), pantalla.renglones().take(1))
        assertTrue(k in cuentas().map { it.id })
        assertEquals(emptyList<Any>(), pedidas)
    }

    /** Un cambio de O: se va a la original, lo hace y regresa a la nueva. */
    private suspend fun TestScope.enLaOriginal(pantalla: TableOrderViewModel, k: String, hace: suspend TestScope.() -> Unit) {
        ver(pantalla, "o1"); hace(); ver(pantalla, k)
    }

    private fun conUnCafe(sinRed: Boolean) = frena(enviaAntes, sinRed) { pantalla, _ ->
        pantalla.addCustomAmount("Café", 3_000)
        assertEquals(1, pantalla.pendingCount)
    }
    @Test fun `con un Café sin enviar en la nueva no deshace`() = conUnCafe(sinRed = true)
    @Test fun `y con internet tampoco`() = conUnCafe(sinRed = false)

    @Test fun `con pagos preparados no deshace`() = frena(MESA_CON_PAGOS_PREPARADOS) { _, _ ->
        tablet.pagosPreparados = PreparacionDeMesa(listOf(PagoPreparadoDeMesa(1, 5000, FormaPreparadaDeMesa.Efectivo())))
    }

    /** La cuenta se lee varias veces seguidas: la lectura que empezó antes y termina al último traía lo de antes. */
    @Test fun `una lectura vieja que termina al último no prende el botón`() = runTest {
        val pantalla = mesa4EnPantalla()
        pozoleAparte(pantalla)
        fun unRato() = repeat(50) { runCurrent(); Thread.sleep(2) }
        unRato()
        val vieja = CompletableDeferred<Unit>()
        repeat(20) { tablet.puertas += vieja }
        pantalla.loadCheck()
        esperarHasta("empezar la lectura vieja") { tablet.puertas.size < 20 }
        unRato()
        tablet.puertas.clear()
        tablet.pagosPreparados = PreparacionDeMesa(listOf(PagoPreparadoDeMesa(1, 5000, FormaPreparadaDeMesa.Efectivo())))
        pantalla.loadCheck()
        esperarHasta("pintarse en gris") { pantalla.motivoParaNoDeshacer == MESA_CON_PAGOS_PREPARADOS }
        vieja.complete(Unit)
        unRato()
        assertEquals(MESA_CON_PAGOS_PREPARADOS, pantalla.motivoParaNoDeshacer)
    }

    @Test fun `con lo que diga el SERVIDOR no deshace, y se lee sin tocarlo`() = frena(yaSeCobroLaOtra, sinRed = false) { _, _ ->
        tablet.cuentas["o2"] = tablet.cuentas.getValue("o2").let { it.copy(separadaDe = it.separadaDe?.copy(noSePuedeDeshacer = yaSeCobroLaOtra)) }
    }

    @Test fun `con un cambio por entregar no deshace`() = frena("Primero entrega el cambio y toca «Listo».") { pantalla, k ->
        tablet.cambios.anotar(SUCURSAL, k, CambioDeMesa("p1", 1_000, 4_000, 5_000))
        esperarHasta("ver el cambio") { pantalla.cambiosPorEntregar.value.isNotEmpty() }
    }

    @Test fun `con otra separación después no deshace la primera`() = frena(huboCambios) { pantalla, k ->
        enLaOriginal(pantalla, k) { assertNull(separar(pantalla, "i2")) }
    }

    @Test fun `con la original cobrada no deshace`() = frena(yaSeCobro) { pantalla, k ->
        enLaOriginal(pantalla, k) { tablet.encolar("PAY_CASH", """{"orderId":"o1","amountCents":15840,"tipCents":0,"method":"CASH"}""") }
    }

    @Test fun `con su efectivo rechazado tampoco`() = frena(yaSeCobro) { _, _ ->
        tablet.disco.resolve(tablet.encolar("PAY_CASH", """{"orderId":"o1","amountCents":15840,"tipCents":0,"method":"CASH"}"""), STATUS_REJECTED, "X", "x", null)
    }

    @Test fun `con la original cobrada en la cola de cobros tampoco`() {
        tablet.colaDeCobros = mockk<CashPaymentRepository>(relaxed = true).also { cola ->
            coEvery { cola.efectivoDelPedido(any()) } answers { if (firstArg<String>() == "o1") EfectivoDelPedido.EN_COLA else EfectivoDelPedido.NINGUNO }
            coEvery { cola.cobrosDelPedido(any(), any()) } returns emptyList()
        }
        frena(yaSeCobro, sinRed = false) { _, _ -> }
    }

    @Test fun `con una ronda a la original no deshace`() = frena(huboCambios) { pantalla, k ->
        enLaOriginal(pantalla, k) { mandarRonda(pantalla, "Café" to 3_000) }
    }

    @Test fun `con una ronda a la nueva tampoco, y el botón se entera solo`() = frena(huboCambios, enGris = false) { pantalla, _ ->
        mandarRonda(pantalla, "Café" to 3_000)
        esperarHasta("ponerse en gris") { pantalla.motivoParaNoDeshacer == huboCambios }
    }

    @Test fun `mientras la terminal cobra una de las dos no deshace`() = frena(terminal) { _, _ -> tablet.cobroEnOtraCola = true }
    @Test fun `y con internet tampoco deshace`() = frena(terminal, sinRed = false) { _, _ -> tablet.cobroEnOtraCola = true }

    @Test fun `con la separación ya arriba y sin internet dice que hace falta`() = frena(faltaInternet, sinRed = false) { _, _ -> tablet.conRed.value = false }

    @Test fun `si no se puede leer la cola no deshace`() = frena("No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo.", enGris = false) { _, _ ->
        tablet.disco.ilegible = true
    }

    @Test fun `si la original ya no está en esta mesa no se junta a ciegas`() = runTest {
        val pantalla = leidaDelServidor()
        tablet.plano = planoConMesa4(OpenCheckSummary("o2", "1002", total = 89.1, itemCount = 1))
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        assertEquals("La cuenta de la que salió ya no está abierta en esta mesa.", tocar(pantalla))
        assertEquals(emptyList<Any>(), pedidas)
        assertEquals("o2", tablet.sesion.current()?.orderId)
    }

    // MARK: - La pantalla

    @Test fun `la pantalla ofrece Deshacer sólo en la que se separó y ya no pega la pista de reversar`() {
        val fuente = File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt").readText()
        assertEquals("en las dos formas del panel", 2, fuente.split("onDeshacer = if (viewModel.separadaDe == null && !deshaciendo) null else { { viewModel.deshacerSeparacion() } }").size - 1)
        assertTrue(fuente.contains("else \"Deshacer separación\""))
        assertTrue(fuente.contains("title = \"No se puede deshacer\""))
        assertFalse(fuente.contains("reversa su pago"))
    }
}
