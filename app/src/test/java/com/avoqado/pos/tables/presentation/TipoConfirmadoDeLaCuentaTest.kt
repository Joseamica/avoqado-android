package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.tables.data.CuentaDeOrigen
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.OrderDetailsResponse
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:0dc01bdd:D1: el tipo de una cuenta es el último que se eligió en este aparato y que su última lectura todavía no trae. Vive en la cola,
 * escrito antes de tocar la red, así que da igual en qué mesa vaya el MESERO, en qué orden lleguen las respuestas o si se cierra la app.
 * Pantalla, repositorio, cola y disco reales; la regla sola, en `TipoDelPedidoTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TipoConfirmadoDeLaCuentaTest : ConTabletaDePrueba() {
    private val api = tablet.api
    init { coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } answers { tablet.enLinea { OrderDetailsResponse() } } }
    private fun tipo(payload: JsonObject) = payload["orderType"]?.jsonPrimitive?.content
    private fun confirmado(cuenta: String = "o1") = SyncAck("", "ACKED", result = json("""{"orderId":"$cuenta","version":4}"""))
    private fun rechazado() = SyncAck("", "REJECTED", "BUSINESS_RULE", "No se pudo", result = json("""{"orderId":"o1"}"""))

    /** El internet se fue justo antes de releer la cuenta: la cola sube, la lectura no llega. */
    private fun laCuentaNoSePuedeLeer() {
        coEvery { api.getOrderDetail(SUCURSAL, any()) } answers { tablet.lecturas.incrementAndGet(); throw UnknownHostException("sin red") }
    }

    /** Lo mismo que espera «Pagar»: ningún cambio de la cuenta va en camino (el tipo no cuenta como cambio de dinero). */
    private fun quieta(pantalla: TableOrderViewModel) = !pantalla.isLoadingCheck.value && !pantalla.hayMutacionEnVuelo &&
        !tablet.repo.hayAlgoEnElAire(SUCURSAL, tablet.sesion.current()?.idsDeLaOrden.orEmpty())

    private fun TestScope.elige(pantalla: TableOrderViewModel, tipo: String) {
        val filas = tablet.disco.filas.size
        pantalla.updateDetails(orderType = tipo)
        esperarHasta("guardar el tipo en la cola") { tablet.disco.filas.size > filas && quieta(pantalla) }
    }

    /** «Recoger» ya salió al SERVIDOR y la respuesta no llega: lo que devuelve la contesta. */
    private fun TestScope.elTipoSaleYNoContesta(pantalla: TableOrderViewModel): CompletableDeferred<Unit> {
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers { llego.complete(Unit); puerta.await(); OrderDetailsResponse() }
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("mandar el tipo") { llego.isCompleted }
        return puerta
    }

    private fun TestScope.subeLaCola(contesta: (tipo: String, payload: JsonObject) -> SyncAck?) {
        val planos = tablet.planos.get()
        tablet.sincronizar(contesta)
        esperarHasta("subir la cola") { tablet.enLaCola().none { it.endsWith("PENDING") } && tablet.planoAlDia(planos + 1) }
    }

    /** La cola guarda la fila contestada antes de avisarle a la pantalla: ya se enteró cuando pidió otra vez la cuenta. */
    private fun TestScope.seEntera(pantalla: TableOrderViewModel, lecturas: Int) =
        esperarHasta("pedir otra vez la cuenta") { tablet.lecturas.get() > lecturas && quieta(pantalla) }

    /** Lo que diría su comanda, ya leída la cola (la lee aparte del resto). */
    private fun TestScope.dice(tipo: String, pantalla: TableOrderViewModel) = esperarHasta("decir $tipo (dice ${pantalla.tipoDeLaCuenta()})") { pantalla.tipoDeLaCuenta() == tipo }

    /** Cierra la app, la vuelve a abrir sin internet y entra a la cuenta: el tipo que diría su comanda. */
    private fun TestScope.alReabrirSinRed(abrir: () -> Unit = tablet::abrirMesa4): String? {
        tablet.conRed.value = false
        tablet.encender()
        abrir()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("abrir la cuenta guardada") { !pantalla.isLoadingCheck.value && pantalla.tipoDeLaCuenta() != null }
        return pantalla.tipoDeLaCuenta()
    }

    @Test fun `el tipo que sube con el mesero en otra mesa se queda en su cuenta`() = runTest {
        elige(mesa4EnPantalla(), "PICKUP")
        tablet.sesion.clear()
        subeLaCola { _, _ -> confirmado() }
        assertEquals("PICKUP", alReabrirSinRed())
    }

    @Test fun `el tipo de una mesa abierta sin internet se queda aunque el SERVIDOR nunca la haya enseñado`() = runTest {
        abrirSinRed()
        elige(tablet.pantalla().also { it.loadCheck() }, "DELIVERY")
        tablet.sesion.clear()
        tablet.plano = planoConMesa4(OpenCheckSummary("o9", "1009", version = 3))
        subeLaCola { tipo, _ -> if (tipo == "OPEN_TABLE") SyncAck("", "ACKED", result = json("""{"localOrderId":"local-1","orderId":"o9","orderNumber":"1009","version":3}"""))
            else confirmado("o9") }
        assertEquals("DELIVERY", alReabrirSinRed {
            tablet.abrir(TableSession.Active("m4", "4", "Salón", "o9", "1009", 3, 0, TableSession.Mode.ORDERING))
        })
    }

    @Test fun `el tipo que la cola sube se sigue diciendo si la cuenta ya no se puede leer`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        laCuentaNoSePuedeLeer()
        subeLaCola { _, _ -> confirmado() }
        esperarHasta("intentar releer") { !pantalla.isLoadingCheck.value }
        assertEquals("PICKUP", pantalla.tipoDeLaCuenta())
        pantalla.addCustomAmount("Café", 3500) // guardar el borrador no regresa el tipo de la última lectura
        assertEquals("PICKUP", alReabrirSinRed())
    }

    @Test fun `el tipo rechazado no se queda por haberse confirmado otro cambio de la cuenta`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN"))
        elige(pantalla, "TAKEOUT")
        elige(pantalla, "DELIVERY")
        laCuentaNoSePuedeLeer()
        subeLaCola { _, payload -> if (tipo(payload) == "DELIVERY") rechazado() else confirmado() }
        esperarHasta("intentar releer") { !pantalla.isLoadingCheck.value }
        dice("TAKEOUT", pantalla) // el que sí entró
        assertEquals("TAKEOUT", alReabrirSinRed())
    }

    @Test fun `con internet el tipo confirmado se queda aunque la cuenta ya no se pueda leer`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("guardar el tipo") { tablet.planoAlDia(planos + 1) && !pantalla.isLoadingCheck.value }
        assertEquals("PICKUP", pantalla.tipoDeLaCuenta())
        assertEquals("PICKUP", alReabrirSinRed())
    }

    @Test fun `el rechazo del tipo de otra cuenta no borra el que esta acaba de guardar`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        pantalla.updateDetails(orderType = "DELIVERY")
        esperarHasta("guardar el tipo") { tablet.planoAlDia(planos + 1) && !pantalla.isLoadingCheck.value }
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o-otra","orderType":"TAKEOUT"}""")
        subeLaCola { _, _ -> SyncAck("", "REJECTED", "BUSINESS_RULE", "No se pudo") }
        dice("DELIVERY", pantalla)
        assertEquals("DELIVERY", alReabrirSinRed())
    }

    /** Leída la cuenta, manda el SERVIDOR: otra caja pudo regresarla a «En el local». */
    @Test fun `la cuenta leida despues gana al tipo confirmado aqui`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        tablet.cuentas["o1"] = mesa4().copy(orderType = "PICKUP")
        subeLaCola { _, _ -> confirmado() }
        tablet.cuentas["o1"] = mesa4(version = 5).copy(orderType = "DINE_IN")
        pantalla.loadCheck()
        esperarHasta("leer la cuenta") { pantalla.check.value?.version == 5 && !pantalla.isLoadingCheck.value }
        dice("DINE_IN", pantalla)
        assertEquals("DINE_IN", alReabrirSinRed())
    }

    /** La cuenta que se separa sin internet nace con el tipo de la suya, también si ése todavía no venía en ninguna lectura. */
    @Test fun `la cuenta separada sin internet se lleva el tipo ya confirmado`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "TAKEOUT")
        tablet.sesion.clear()
        subeLaCola { _, _ -> confirmado() }
        tablet.conRed.value = false
        tablet.abrirMesa4()
        tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO), "k1").getOrThrow()
        assertEquals("TAKEOUT", tablet.borradores.load(SUCURSAL, "k1").cachedCheck?.orderType)
    }

    // MARK: - Codex r3: respuestas que llegan en desorden

    /** El SERVIDOR ya tenía el primero y su respuesta se perdió: con internet, el segundo no se le adelanta a la cola. */
    @Test fun `el que se elige con otro por subir va detras y es el que queda`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        tablet.conRed.value = true
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        pantalla.updateDetails(orderType = "DELIVERY")
        esperarHasta("guardar el segundo") { tablet.disco.filas.size == 2 && tablet.planoAlDia(planos + 1) && !pantalla.isLoadingCheck.value }
        val subieron = mutableListOf<String?>()
        subeLaCola { _, payload -> subieron += tipo(payload); confirmado() }
        assertEquals(listOf<String?>("PICKUP", "DELIVERY"), subieron)
        dice("DELIVERY", pantalla)
        assertEquals("DELIVERY", alReabrirSinRed())
    }

    /** La cuenta se pidió con el tipo todavía por subir: llega con el de antes justo cuando la cola lo acaba de confirmar. */
    @Test fun `una lectura pedida antes de confirmarse no lo borra`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN"))
        elige(pantalla, "PICKUP")
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        coEvery { api.getOrderDetail(SUCURSAL, any()) } coAnswers { llego.complete(Unit); puerta.await(); OrderDetailResponse(order = mesa4(version = 9).copy(orderType = "DINE_IN")) }
        tablet.conRed.value = true
        pantalla.loadCheck()
        esperarHasta("pedir la cuenta") { llego.isCompleted } // «cargando» se prende antes: todavía lee el disco
        tablet.disco.alResolver = {
            laCuentaNoSePuedeLeer() // las que se pidan desde aquí
            puerta.complete(Unit)
            val limite = System.nanoTime() + 5_000_000_000L
            while (pantalla.check.value?.version != 9 && System.nanoTime() < limite) Thread.sleep(2)
        }
        subeLaCola { _, _ -> confirmado() }
        assertEquals("la lectura llegó en ese hueco", 9, pantalla.check.value?.version)
        dice("PICKUP", pantalla)
        assertEquals("PICKUP", alReabrirSinRed())
    }

    /** El SERVIDOR lo aplicó y la app murió esperando la respuesta. */
    @Test fun `la app muere antes de la respuesta y el tipo sigue`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val puerta = elTipoSaleYNoContesta(pantalla)
        tablet.disco.apagado = true // muere aquí: lo que siguiera ya no llega al disco
        puerta.completeExceptionally(UnknownHostException("sin red"))
        esperarHasta("soltar la petición") { quieta(pantalla) }
        assertEquals(listOf("UPDATE_DETAILS HELD"), tablet.enLaCola())
        tablet.disco.apagado = false
        assertEquals("PICKUP", alReabrirSinRed())
    }

    /** «Recoger», «Entrega» y otra vez «Recoger»: el rechazo del primero no es el del último. */
    @Test fun `el mismo tipo elegido dos veces no se quita con el rechazo del primero`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN"))
        listOf("PICKUP", "DELIVERY", "PICKUP").forEach { elige(pantalla, it) }
        laCuentaNoSePuedeLeer()
        var van = 0
        subeLaCola { _, _ -> if (++van == 1) rechazado() else confirmado() }
        dice("PICKUP", pantalla)
        assertEquals("PICKUP", alReabrirSinRed())
    }

    /** Rechazados los dos, vale lo que dice la cuenta. */
    @Test fun `si el SERVIDOR rechaza todos vuelve a decir lo de la cuenta`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN"))
        listOf("PICKUP", "DELIVERY").forEach { elige(pantalla, it) }
        laCuentaNoSePuedeLeer()
        subeLaCola { _, _ -> rechazado() }
        dice("DINE_IN", pantalla)
        assertEquals("DINE_IN", alReabrirSinRed())
    }

    /** Otra caja la corrigió: la hoja que sale de la cuenta recién leída dice lo que trae esa cuenta. */
    @Test fun `volver a imprimir dice el tipo de la cuenta que acaba de leer`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        pantalla.updateDetails(orderType = "TAKEOUT")
        esperarHasta("guardar el tipo") { tablet.planoAlDia(planos + 1) && !pantalla.isLoadingCheck.value }
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } answers { OrderDetailResponse(order = mesa4(version = 5).copy(orderType = "DELIVERY")) }
        pantalla.reprintComandas()
        val hojas = mutableListOf<String>()
        esperarHasta("imprimir") { runCatching { hojas.clear(); coVerify { tablet.impresora.printComandas(any(), any(), any(), capture(hojas), any(), any(), any(), any()) } }.isSuccess }
        assertEquals("Mesa 4 · Entrega · REIMPRESIÓN", hojas.last())

        // Codex r4 #5: la hoja que sigue, ya sin internet, dice lo mismo que ésta.
        esperarHasta("terminar de imprimir") { !pantalla.isReprinting.value }
        tablet.conRed.value = false
        assertEquals("Mesa 4 · Entrega · ¡MARCHAR Inmediato!", marcha(pantalla))
        assertEquals("DELIVERY", alReabrirSinRed())
    }

    /** Lo que dicen las hojas que ya salieron hacia la cocina, en su orden (rondas y «¡MARCHAR!»). */
    private fun hojas(): List<String?> {
        val pedidos = mutableListOf<List<com.avoqado.pos.core.domain.printing.ComandaDispatcher.Pedido>>()
        runCatching { verify { tablet.cocina.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) } } // sin ninguna, truena
        return pedidos.flatten().map { it.orderType }
    }

    /** Lo que dice la hoja de «¡MARCHAR!» tocado en este instante. */
    private fun TestScope.marcha(pantalla: TableOrderViewModel): String? {
        fun marchas() = hojas().filter { "¡MARCHAR" in it.orEmpty() }
        val antes = marchas().size
        pantalla.marcharCourse(null)
        esperarHasta("mandar la hoja") { marchas().size > antes }
        return marchas().last()
    }

    /** Codex r5 #6: lo que no cupo en el aparato no existe para nadie: la cocina tampoco lo lee. */
    @Test fun `marchar mientras se guarda un tipo que no cupo en el aparato no lo dice`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = mesa4().copy(orderType = "DINE_IN"))
        dice("DINE_IN", pantalla)
        tablet.disco.lleno = true
        pantalla.updateDetails(orderType = "DELIVERY")
        assertEquals("Mesa 4 · ¡MARCHAR Inmediato!", marcha(pantalla))
    }

    /** Codex r5 #5: la cuenta guardada dice «En el local» y lo confirmado después todavía no se lee de la cola. */
    @Test fun `al reabrir, marchar espera a que se lea la cola`() = runTest {
        val antes = mesa4EnPantalla(sinRed = false, cuenta = mesa4().copy(orderType = "DINE_IN"))
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        antes.updateDetails(orderType = "PICKUP")
        esperarHasta("guardar el tipo") { tablet.planoAlDia(planos + 1) && !antes.isLoadingCheck.value }

        val puerta = CompletableDeferred<Unit>()
        tablet.disco.antesDeLeerLosTipos = { puerta.await() }
        tablet.conRed.value = false
        tablet.encender()
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        pantalla.marcharCourse(null)
        testScheduler.runCurrent()
        puerta.complete(Unit)
        esperarHasta("mandar la hoja") { hojas().isNotEmpty() }
        assertEquals(listOf<String?>("Mesa 4 · Recoger · ¡MARCHAR Inmediato!"), hojas())
    }

    /** Codex r5 #2: lo mismo, pero el tipo ya se había confirmado cuando la app se actualizó: la cuenta guardada nunca lo leyó. */
    @Test fun `en una cuenta guardada por la version anterior vale el tipo que se confirmo sin volver a leerla`() = runTest {
        elige(mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN")), "PICKUP")
        tablet.sesion.clear()
        laCuentaNoSePuedeLeer()
        subeLaCola { _, _ -> confirmado() }
        tablet.borradoresDeLaVersionAnterior()
        assertEquals("PICKUP", alReabrirSinRed())
    }

    /** Codex r5 #3: la mesa se abrió sin poder leer la cuenta; la primera lectura buena es la de reimprimir. */
    @Test fun `el tipo que leyo reimprimir se queda aunque no hubiera ninguna cuenta guardada`() = runTest {
        laCuentaNoSePuedeLeer()
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("rendirse") { !pantalla.isLoadingCheck.value }
        tablet.conRed.value = false
        pantalla.addProductWithModifiers(com.avoqado.pos.pos.data.model.Product(id = "p-flan", name = "Flan", priceValue = 70.0), 1, emptyList(), null)
        mandarRonda(pantalla)
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } answers { OrderDetailResponse(order = mesa4(version = 5).copy(orderType = "DELIVERY")) }
        pantalla.reprintComandas()
        esperarHasta("terminar de imprimir") { !pantalla.isReprinting.value }
        laCuentaNoSePuedeLeer()
        assertEquals("Mesa 4 · Entrega · ¡MARCHAR Inmediato!", marcha(pantalla))
        assertEquals("DELIVERY", alReabrirSinRed())
    }

    /** «¡MARCHAR!» con el disco sin contestar: pasan los 3 segundos y se ve qué hoja salió. */
    private fun TestScope.marchaSinDisco(pantalla: TableOrderViewModel): String? {
        pantalla.marcharCourse(null)
        esperarHasta("mandar la hoja") { testScheduler.advanceTimeBy(1_000); hojas().isNotEmpty() }
        return hojas().single()
    }

    /** Codex r6 #4: una lectura trabada en el disco no se puede cortar; la hoja sale de todas formas. */
    @Test fun `si el disco se traba, la hoja sale a los tres segundos`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(orderType = "TAKEOUT"))
        dice("TAKEOUT", pantalla)
        val disco = java.util.concurrent.CountDownLatch(1)
        tablet.disco.antesDeLeerLosTipos = { disco.await() }
        try { assertEquals("Mesa 4 · Para llevar · ¡MARCHAR Inmediato!", marchaSinDisco(pantalla)) } finally { disco.countDown() }
    }

    /** Codex r6 #5: a los 3 segundos «Guardar» sigue sin escribirse, y puede no caber: la cocina lee lo que sí está guardado. */
    @Test fun `si Guardar no termina en tres segundos, la hoja no dice lo que todavia no se guarda`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = mesa4().copy(orderType = "TAKEOUT"))
        dice("TAKEOUT", pantalla)
        val disco = CompletableDeferred<Unit>()
        tablet.disco.antesDeLeerLosTipos = { disco.await() }
        pantalla.updateDetails(orderType = "DELIVERY")
        assertEquals("Mesa 4 · Para llevar · ¡MARCHAR Inmediato!", marchaSinDisco(pantalla))
        disco.complete(Unit)
    }

    /** Codex r4 #8: con el disco lento, «¡MARCHAR!» no espera a que termine «Guardar». */
    @Test fun `marchar en cuanto se toca Guardar ya dice el tipo`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN"))
        dice("DINE_IN", pantalla)
        pantalla.updateDetails(orderType = "DELIVERY")
        assertEquals("Mesa 4 · Entrega · ¡MARCHAR Inmediato!", marcha(pantalla))
        esperarHasta("guardarlo") { tablet.enLaCola() == listOf("UPDATE_DETAILS PENDING") && quieta(pantalla) }
        dice("DELIVERY", pantalla)
    }

    /** Codex r4 #4: la app se actualizó con la cuenta abierta. */
    @Test fun `en una cuenta guardada por la version anterior el tipo que se elige despues no se pierde al confirmarse`() = runTest {
        mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN"))
        tablet.borradoresDeLaVersionAnterior()
        assertEquals("DINE_IN", alReabrirSinRed())
        elige(tablet.pantalla().also { it.loadCheck() }, "PICKUP")
        tablet.sesion.clear()
        laCuentaNoSePuedeLeer()
        subeLaCola { _, _ -> confirmado() }
        assertEquals("PICKUP", alReabrirSinRed())
    }

    /** Codex r4 #9: mientras se revisa la cola, otra persona entra con su PIN. */
    @Test fun `lo que eligio un mesero no se guarda a nombre del que acaba de entrar`() = runTest {
        mesa4EnPantalla(sinRed = false)
        tablet.disco.antesDeLeerLosTipos = { every { tablet.storage.userId } returns "mesero-2" }
        assertTrue(tablet.repo.updateOrderDetails(SUCURSAL, "o1", com.avoqado.pos.tables.data.OrderDetailsRequest(orderType = "PICKUP")).isFailure)
        assertEquals(emptyList<String>(), tablet.enLaCola())
    }

    /** Lo que Cuentas le pregunta a la mesa antes de reimprimir (Codex r4 #6 y r5 #4): la misma regla, con la lectura que tiene a la vista. */
    @Test fun `el tipo elegido aqui se sabe fuera de la mesa hasta que una lectura ya lo trae`() = runTest {
        elige(mesa4EnPantalla(), "TAKEOUT")
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o-otra","orderType":"DELIVERY"}""")
        val leidaAntesDeSubir = tablet.repo.alPedirLaCuenta(SUCURSAL)
        assertEquals("TAKEOUT", tablet.repo.tipoElegidoAqui(SUCURSAL, "o1", leidaAntesDeSubir))
        subeLaCola { _, _ -> confirmado() }
        assertEquals("subió con esa cuenta a la vista, que no lo trae", "TAKEOUT", tablet.repo.tipoElegidoAqui(SUCURSAL, "o1", leidaAntesDeSubir))
        assertEquals("no se sabe qué traía", "TAKEOUT", tablet.repo.tipoElegidoAqui(SUCURSAL, "o1", null))
        assertEquals("leída después: manda lo que diga el SERVIDOR", null, tablet.repo.tipoElegidoAqui(SUCURSAL, "o1", tablet.repo.alPedirLaCuenta(SUCURSAL)))
    }

    /** La separación entró y su respuesta se perdió: la cuenta nueva se abre desde el plano, ya con su folio, antes de que suba lo demás. */
    @Test fun `la cuenta separada que se abre con su folio definitivo dice el tipo que se eligio en la provisional`() = runTest {
        mesa4EnPantalla()
        tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO), "k1").getOrThrow()
        tablet.abrir(TableSession.Active("m4", "4", "Salón", "k1", "LOCAL", 1, 0, TableSession.Mode.ORDERING, isProvisional = true, localOrderId = "k1"))
        elige(tablet.pantalla().also { it.loadCheck() }, "TAKEOUT")
        tablet.cuentas["o9"] = mesa4(REFRESCO, total = 39.6, version = 1).copy(id = "o9", orderNumber = "1009", orderType = "DINE_IN",
            separadaDe = CuentaDeOrigen("o1", "1001", "k1"))
        tablet.conRed.value = true
        tablet.abrir(TableSession.Active("m4", "4", "Salón", "o9", "1009", 1, 3960, TableSession.Mode.ORDERING))
        val definitiva = tablet.pantalla()
        definitiva.loadCheck()
        esperarHasta("leer la cuenta nueva") { definitiva.check.value?.id == "o9" && !definitiva.isLoadingCheck.value }
        dice("TAKEOUT", definitiva)
    }

    // MARK: - Lo elegido se escribe antes de tocar la red (dirección 3)

    /** El MESERO lo guarda con el WiFi lento y se sale de la mesa: el envío termina aunque nadie lo mire, y su respuesta se pierde. */
    @Test fun `salirse de la mesa a media peticion no pierde el tipo`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val puerta = elTipoSaleYNoContesta(pantalla)
        pantalla.viewModelScope.cancel()
        puerta.completeExceptionally(UnknownHostException("sin red"))
        esperarHasta("dejarlo en la cola") { tablet.enLaCola() == listOf("UPDATE_DETAILS PENDING") }
        assertEquals("PICKUP", alReabrirSinRed())
    }

    /** Con el WiFi lento cambia de opinión: el segundo no puede llegar antes que el primero. */
    @Test fun `dos tipos seguidos con el primero en camino llegan en orden`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val puerta = CompletableDeferred<Unit>()
        val directos = mutableListOf<String?>()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers {
            directos += thirdArg<com.avoqado.pos.tables.data.OrderDetailsRequest>().orderType; puerta.await(); OrderDetailsResponse() }
        coEvery { api.syncIntents(SUCURSAL, any(), any()) } throws UnknownHostException("la cola todavía no sube")
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("mandar el primero") { directos.size == 1 }
        pantalla.updateDetails(orderType = "DELIVERY")
        esperarHasta("guardar el segundo") { tablet.disco.filas.size == 2 }
        dice("DELIVERY", pantalla)
        puerta.complete(Unit)
        esperarHasta("contestar el primero") { tablet.enLaCola() == listOf("UPDATE_DETAILS ACKED", "UPDATE_DETAILS PENDING") && !pantalla.isLoadingCheck.value }
        assertEquals("sólo el primero salió directo", listOf<String?>("PICKUP"), directos)
        laCuentaNoSePuedeLeer()
        subeLaCola { _, _ -> confirmado() }
        dice("DELIVERY", pantalla)
    }

    @Test fun `sin espacio en el aparato no se manda y la cuenta sigue diciendo lo de antes`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = mesa4().copy(orderType = "DINE_IN"))
        tablet.disco.lleno = true
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("decirlo") { pantalla.actionMessage.value != null && !pantalla.isLoadingCheck.value }
        assertEquals("No se pudo guardar en este aparato. Libera espacio e inténtalo otra vez.", pantalla.actionMessage.value)
        coVerify(exactly = 0) { api.updateOrderDetails(any(), any(), any()) }
        dice("DINE_IN", pantalla)
    }

    @Test fun `el rechazo con internet quita el tipo y no deja nada en la cola`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = mesa4().copy(orderType = "DINE_IN"))
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } throws retrofit2.HttpException(retrofit2.Response.error<Unit>(400,
            """{"message":"La cuenta ya está cerrada"}""".toResponseBody()))
        laCuentaNoSePuedeLeer()
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("rechazarlo") { pantalla.actionMessage.value != null && !pantalla.isLoadingCheck.value }
        assertEquals(emptyList<String>(), tablet.enLaCola())
        dice("DINE_IN", pantalla)
    }

    /** Codex r2 de D3 (#3): la cuenta guardada dice «En el local» y lo confirmado después todavía no se lee de la cola. */
    @Test fun `al reabrir, mientras la cola no se lee el tipo no se sabe, y la ronda la espera`() = runTest {
        val antes = mesa4EnPantalla(sinRed = false, cuenta = mesa4().copy(orderType = "DINE_IN"))
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        antes.updateDetails(orderType = "PICKUP")
        esperarHasta("guardar el tipo") { tablet.planoAlDia(planos + 1) && !antes.isLoadingCheck.value }

        val puerta = CompletableDeferred<Unit>()
        tablet.disco.antesDeLeerLosTipos = { puerta.await() }
        tablet.conRed.value = false
        tablet.encender()
        tablet.abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        assertEquals("DINE_IN", pantalla.check.value?.orderType)
        assertEquals("ni «En el local» ni otro: no se sabe", null, pantalla.tipoDeLaCuenta())
        pantalla.addProductWithModifiers(com.avoqado.pos.pos.data.model.Product(id = "p-flan", name = "Flan", priceValue = 70.0), 1, emptyList(), null)
        var mandada = false
        pantalla.sendRound { _, _ -> mandada = true }
        puerta.complete(Unit)
        esperarHasta("mandar la ronda") { mandada && !pantalla.isLoadingCheck.value }

        assertEquals("PICKUP", pantalla.tipoDeLaCuenta())
        esperarHasta("mandarla a la cocina") { hojas().isNotEmpty() } // sale aparte de la ronda
        assertEquals(listOf("Mesa 4 · Recoger"), hojas())
    }

    // MARK: - Elegir el tipo no quita el cobro

    /** «Recoger» sin internet, la ronda y a cobrar: «Esta mesa tiene cambios sin sincronizar» dejaba al cliente sin poder pagar. */
    @Test fun `sin internet la cuenta a la que se le cambio el tipo se cobra`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla().also { it.loadCheck() }
        elige(pantalla, "PICKUP")
        mandarRonda(pantalla, "Café" to 3500)
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals(3500, tablet.sesion.current()?.totalCents)
        assertEquals(listOf("OPEN_TABLE PENDING", "UPDATE_DETAILS PENDING", "ADD_ITEMS PENDING"), tablet.enLaCola())
    }

    /** Visto en la tableta el 26-dic: la cuenta que el SERVIDOR ya conocía se cobraba sin internet, y con «Recoger» dejaba de poderse. */
    @Test fun `sin internet la cuenta que ya estaba en el SERVIDOR se cobra aunque se le cambie el tipo`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals(24750, tablet.sesion.current()?.totalCents)
        assertEquals(listOf("UPDATE_DETAILS PENDING"), tablet.enLaCola())
    }

    /** Vecinas: con internet el cobro no se le adelanta (Codex r4), y los comensales sí pueden cambiar lo que se debe. */
    @Test fun `con internet, o con comensales en el cambio, el cobro si espera a que suba`() = runTest {
        val enLinea = mesa4EnPantalla(sinRed = false)
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o1","orderType":"PICKUP"}""")
        assertFalse(abreElCobro(enLinea))
        assertEquals(CAMBIOS_SIN_SINCRONIZAR, enLinea.blockedNotice.value)

        tablet.conRed.value = false
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o1","covers":8}""")
        esperarHasta("terminar de releer") { !enLinea.isLoadingCheck.value }
        assertFalse(abreElCobro(enLinea))
        assertEquals(CAMBIOS_SIN_SINCRONIZAR, enLinea.blockedNotice.value)
    }

    /** Codex r7 #1: otra caja le puso un descuento mientras se guardaba «Recoger»; la tableta lo recibía, lo tiraba y cobraba lo de antes. */
    @Test fun `el descuento que otra caja pone mientras se guarda el tipo si se cobra`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers { llego.complete(Unit); puerta.await(); throw UnknownHostException("sin red") }
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("mandar el tipo") { llego.isCompleted }

        tablet.cuentas["o1"] = mesa4(total = 200.0, version = 4)
        revisa(pantalla)
        assertEquals(200.0, pantalla.check.value?.total)

        tablet.conRed.value = false
        puerta.complete(Unit)
        esperarHasta("guardar el tipo en la cola") { tablet.enLaCola() == listOf("UPDATE_DETAILS PENDING") && quieta(pantalla) }
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals(20000, tablet.sesion.current()?.totalCents)
    }

    /**
     * El SERVIDOR ya confirmó «Recoger» y el internet se cae antes de volver a leer la cuenta. No se cobra lo de antes: el mismo costo de cualquier
     * otro cambio (dirección del 27-dic: la excepción dura sólo mientras el tipo está por subir).
     */
    @Test fun `con el tipo ya confirmado y sin poder releer, la cuenta no se cobra con lo que se veia`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } answers { tablet.conRed.value = false; OrderDetailsResponse() }
        elige(pantalla, "PICKUP")
        esperarHasta("confirmarlo") { tablet.enLaCola() == listOf("UPDATE_DETAILS ACKED") && quieta(pantalla) }
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_SALDO_SIN_CONFIRMAR, pantalla.blockedNotice.value)
        assertEquals("PICKUP", pantalla.tipoDeLaCuenta())
    }

    /** Codex r7 #3 B: cambió de opinión con internet lento y se perdió la respuesta del primero. */
    @Test fun `con dos tipos por subir y sin internet la cuenta se cobra`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers { llego.complete(Unit); puerta.await(); throw UnknownHostException("sin red") }
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("mandar el primero") { llego.isCompleted }
        pantalla.updateDetails(orderType = "DELIVERY")
        esperarHasta("guardar el segundo") { tablet.disco.filas.size == 2 }
        tablet.conRed.value = false
        puerta.complete(Unit)
        esperarHasta("dejar los dos por subir") { tablet.enLaCola() == listOf("UPDATE_DETAILS PENDING", "UPDATE_DETAILS PENDING") && quieta(pantalla) }
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals(24750, tablet.sesion.current()?.totalCents)
        assertEquals("DELIVERY", pantalla.tipoDeLaCuenta())
    }

    /** Codex r8 #1: otra caja ya la cobró, el SERVIDOR lo dijo al rechazar «Recoger» y el internet se fue antes de releerla: no se cobra otra vez. */
    @Test fun `si el SERVIDOR rechaza el tipo y se va el internet, la cuenta ya no se cobra con lo que se veia`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } answers {
            tablet.conRed.value = false
            throw retrofit2.HttpException(retrofit2.Response.error<Unit>(400, """{"message":"La cuenta ya está cerrada"}""".toResponseBody()))
        }
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("rechazarlo") { pantalla.actionMessage.value != null && quieta(pantalla) }
        assertEquals(emptyList<String>(), tablet.enLaCola())
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_SALDO_SIN_CONFIRMAR, pantalla.blockedNotice.value)
    }

    @Test fun `el tipo que otra caja pone se ve en la revision y se queda en el aparato`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        tablet.cuentas["o1"] = mesa4().copy(orderType = "DELIVERY")
        revisa(pantalla)
        dice("DELIVERY", pantalla)
        assertEquals("DELIVERY", alReabrirSinRed())
    }

    /**
     * Codex r9 #1: la confirmación del tipo trae la versión de AHORA, que puede incluir el descuento de otra caja. Sin poder releerla, no se cobra lo
     * de antes. El costo, el mismo de cualquier otro cambio que sube de la cola: si el internet se va justo ahí, se cobra cuando vuelve.
     */
    @Test fun `al subir el tipo la cuenta se relee y si no se puede no se cobra con lo que se veia`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        tablet.conRed.value = true
        tablet.cuentas["o1"] = mesa4(total = 200.0, version = 4).copy(orderType = "PICKUP")
        laCuentaNoSePuedeLeer()
        val lecturas = tablet.lecturas.get()
        subeLaCola { _, _ -> confirmado() }
        seEntera(pantalla, lecturas)
        tablet.conRed.value = false
        assertEquals(listOf("UPDATE_DETAILS ACKED"), tablet.enLaCola())
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_SALDO_SIN_CONFIRMAR, pantalla.blockedNotice.value)
        assertEquals("PICKUP", pantalla.tipoDeLaCuenta())
    }

    /** Codex r10 #2: lo que el SERVIDOR dice del dinero se guarda en cuanto llega; saber de qué tipo es va después y no lo detiene. */
    @Test fun `la cuenta que llega pagada se queda aunque el disco no diga los tipos`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        tablet.cuentas["o1"] = mesa4(version = 4).copy(status = "COMPLETED", paymentStatus = "PAID")
        val (leidas, puerta) = tablet.lecturas.get() to CompletableDeferred<Unit>()
        tablet.disco.antesDeLeerLosTipos = { if (tablet.lecturas.get() > leidas) puerta.await() }
        pantalla.loadCheck()
        try { esperarHasta("guardar la cuenta pagada") { pantalla.check.value?.paymentStatus == "PAID" && pantalla.chequeAlDia.value } }
        finally { puerta.complete(Unit) }
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_YA_PAGADA, pantalla.blockedNotice.value)
    }

    /** Codex r10 #3: reimprimir leyó la cuenta de antes mientras la revisión traía el descuento de otra caja: no la hace tirarlo. */
    @Test fun `reimprimir no hace que la revision tire el descuento de otra caja`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } coAnswers {
            // La primera es la de la revisión; la de la reimpresión, también de fondo, contesta luego luego.
            if (!llego.complete(Unit)) return@coAnswers OrderDetailResponse(order = tablet.cuentas["o1"])
            puerta.await(); OrderDetailResponse(order = mesa4(total = 200.0, version = 4))
        }
        var reviso = false
        pantalla.viewModelScope.launch { pantalla.revisarCambiosDeOtroAparato(); reviso = true }
        esperarHasta("pedir la revisión") { llego.isCompleted }
        pantalla.reprintComandas()
        esperarHasta("terminar de imprimir") { !pantalla.isReprinting.value }
        laCuentaNoSePuedeLeer()
        puerta.complete(Unit)
        esperarHasta("revisar") { reviso && !pantalla.isLoadingCheck.value }
        tablet.conRed.value = false
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_SALDO_SIN_CONFIRMAR, pantalla.blockedNotice.value)
    }

    /**
     * Codex r11 #1: otra caja la cobró y la cola lo supo por un rechazo sin datos de la cuenta. El gerente toca «Marcar resuelta» ya sin internet:
     * lo que se veía sigue sin servir para cobrar.
     */
    @Test fun `marcar resuelto el rechazo del tipo no deja cobrar con lo que se veia`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        tablet.conRed.value = true
        laCuentaNoSePuedeLeer()
        val lecturas = tablet.lecturas.get()
        subeLaCola { _, _ -> SyncAck("", "REJECTED", "BUSINESS_RULE", "La cuenta ya está cerrada") }
        seEntera(pantalla, lecturas)
        tablet.conRed.value = false
        tablet.cola.dismissRejected(SUCURSAL, tablet.disco.filas.single().id)
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_SALDO_SIN_CONFIRMAR, pantalla.blockedNotice.value)
    }

    /** Codex r11 #2 y r12 #1: contestado con internet (sí, no o un 500), el saldo guardado del piloto muere; sin respuesta sigue, porque sigue por subir. */
    @Test fun `el saldo guardado de la mesa muere cuando el tipo deja de estar por subir`() = runTest {
        mesa4EnPantalla(sinRed = false)
        coEvery { api.syncIntents(SUCURSAL, any(), any()) } throws UnknownHostException("la cola todavía no sube")
        fun codigo(n: Int): Throwable = retrofit2.HttpException(retrofit2.Response.error<Unit>(n, "{}".toResponseBody()))
        for ((que, falla, queda) in listOf(Triple("200", null, false), Triple("400", codigo(400), false), Triple("403", codigo(403), false),
            Triple("500", codigo(500), false), Triple("503", codigo(503), true), Triple("sin red", UnknownHostException("sin red"), true))) {
            val lectura = tablet.fotos.empezarLectura(setOf("o1"))
            assertTrue(tablet.fotos.crearSi(com.avoqado.pos.core.data.sync.FotoDeMesa(SUCURSAL, "o1", emptyList(), "m4", mesa4(), 1, emptyList(), System.currentTimeMillis()), lectura))
            tablet.fotos.terminarLectura(lectura)
            coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } answers { falla?.let { throw it } ?: OrderDetailsResponse() }
            tablet.repo.updateOrderDetails(SUCURSAL, "o1", com.avoqado.pos.tables.data.OrderDetailsRequest(orderType = "PICKUP"))
            assertEquals(que, queda, tablet.fotos.foto(SUCURSAL, "o1") != null)
        }
    }

    /** Codex r12 #2: lo rechazado es de otra mesa; lo que ésta debe sigue siendo cierto. */
    @Test fun `el rechazo del tipo de otra mesa no quita el cobro de esta`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o-otra","orderType":"TAKEOUT"}""")
        laCuentaNoSePuedeLeer()
        subeLaCola { _, _ -> SyncAck("", "REJECTED", "BUSINESS_RULE", "La cuenta ya está cerrada") }
        esperarHasta("enterarse") { quieta(pantalla) }
        tablet.conRed.value = false
        assertTrue(pantalla.blockedNotice.value, abreElCobro(pantalla))
        assertEquals(24750, tablet.sesion.current()?.totalCents)
    }

    /** Codex r13 #1: nació sin internet y se reabrió por su folio. La cola la sigue llamando por su llave de aquí, y el rechazo sí es de ésta. */
    @Test fun `el rechazo del tipo de una cuenta que nacio sin internet la alcanza aunque se reabra por su folio`() = runTest {
        abrirSinRed()
        elige(tablet.pantalla().also { it.loadCheck() }, "PICKUP")
        tablet.cuentas["o9"] = mesa4().copy(id = "o9", orderNumber = "1009")
        tablet.sincronizar { tipo, _ -> if (tipo == "OPEN_TABLE") SyncAck("", "ACKED", result = json("""{"localOrderId":"local-1","orderId":"o9","orderNumber":"1009","version":3}""")) else null }
        esperarHasta("subir la apertura") { tablet.enLaCola() == listOf("OPEN_TABLE ACKED", "UPDATE_DETAILS PENDING") }
        tablet.encender()
        tablet.abrir(TableSession.Active("m4", "4", "Salón", "o9", "1009", 3, 24750, TableSession.Mode.ORDERING))
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("leer la cuenta") { pantalla.check.value?.id == "o9" && quieta(pantalla) }
        laCuentaNoSePuedeLeer()
        val lecturas = tablet.lecturas.get()
        subeLaCola { _, _ -> SyncAck("", "REJECTED", "BUSINESS_RULE", "La cuenta ya está cerrada") }
        seEntera(pantalla, lecturas)
        tablet.conRed.value = false
        tablet.cola.dismissRejected(SUCURSAL, tablet.disco.filas.last().id)
        assertFalse(abreElCobro(pantalla))
        assertEquals(MESA_SALDO_SIN_CONFIRMAR, pantalla.blockedNotice.value)
    }

    /** Codex r11 #3: la respuesta de reimprimir se tardó y llegó después de otra más nueva: la cocina lee la nueva. */
    @Test fun `una reimpresion que llega tarde no regresa el tipo de antes`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = mesa4().copy(orderType = "PICKUP"))
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        var veces = 0
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } coAnswers {
            if (++veces == 1) { llego.complete(Unit); puerta.await(); OrderDetailResponse(order = mesa4().copy(orderType = "PICKUP")) }
            else OrderDetailResponse(order = mesa4().copy(orderType = "DELIVERY"))
        }
        pantalla.reprintComandas()
        esperarHasta("pedir la cuenta para reimprimir") { llego.isCompleted }
        tablet.cuentas["o1"] = mesa4().copy(orderType = "DELIVERY")
        revisa(pantalla)
        dice("DELIVERY", pantalla)
        puerta.complete(Unit)
        esperarHasta("terminar de imprimir") { !pantalla.isReprinting.value }
        assertEquals("Mesa 4 · Entrega · ¡MARCHAR Inmediato!", marcha(pantalla))
        assertEquals("DELIVERY", alReabrirSinRed())
    }

    private fun TestScope.revisa(pantalla: TableOrderViewModel) {
        var reviso = false
        pantalla.viewModelScope.launch { pantalla.revisarCambiosDeOtroAparato(); reviso = true }
        esperarHasta("revisar lo de otra caja") { reviso && !pantalla.isLoadingCheck.value }
    }
}
