package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.domain.printing.CAMBIO_LA_NOTA
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import com.avoqado.pos.core.domain.printing.NOTA_SIN_CONFIRMAR
import com.avoqado.pos.core.domain.printing.lineasDeNota
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.data.model.MARCA_SIN_CANTIDAD
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.CategoryRoute
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.OrderDetailsRequest
import com.avoqado.pos.tables.data.OrderDetailsResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:15ec4b14:D25: el MESERO escribe «alérgico a la nuez» en «Nombre y notas» y la cocina no lo veía nunca. Va en todo lo que sale a cocina de esa
 * cuenta, con y sin internet; si ya había algo enviado, sale una hoja corta por estación. Pantalla, repositorio, cola y disco reales.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NotaDeLaCuentaACocinaTest : ConTabletaDePrueba() {
    private val api = tablet.api
    init { coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } answers { tablet.enLinea { OrderDetailsResponse() } } }
    private val nuez = "alérgico a la nuez"
    private fun conNota(nota: String?, version: Int = 3): OrderDetail = mesa4(version = version).copy(specialRequests = nota)

    private fun hojas(): List<ComandaDispatcher.Pedido> {
        val pedidos = mutableListOf<List<ComandaDispatcher.Pedido>>()
        runCatching { verify { tablet.cocina.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) } } // sin ninguna, truena
        return pedidos.flatten()
    }
    private fun avisos() = hojas().filter { CAMBIO_LA_NOTA in it.orderType }
    private fun ComandaDispatcher.Pedido.dice() = lines.map { it.productName.removePrefix(MARCA_SIN_CANTIDAD) }

    /** El tope de 1.5 s al preguntarle al SERVIDOR: el reloj de `runTest` lo vence solo mientras se lee el disco. */
    private suspend fun <T> conRelojDeVerdad(pregunta: suspend () -> T): T = withContext(Dispatchers.Default) { pregunta() }

    private fun quieta(pantalla: TableOrderViewModel) = !pantalla.isLoadingCheck.value && !pantalla.hayMutacionEnVuelo &&
        !tablet.repo.hayAlgoEnElAire(SUCURSAL, tablet.sesion.current()?.idsDeLaOrden.orEmpty())

    private fun TestScope.escribe(pantalla: TableOrderViewModel, nota: String) {
        val filas = tablet.disco.filas.size
        pantalla.updateDetails(notes = nota)
        esperarHasta("guardar la nota en la cola") { tablet.disco.filas.size > filas && quieta(pantalla) }
    }

    private fun TestScope.letrero(pantalla: TableOrderViewModel): LetreroDeCocina {
        val leyendo = async { pantalla.letreroDeCocina(tablet.sesion.current()!!) }
        esperarHasta("saber qué dice la hoja") { leyendo.isCompleted }
        return leyendo.getCompleted()
    }

    private fun TestScope.ronda(pantalla: TableOrderViewModel): ComandaDispatcher.Pedido {
        val antes = hojas().size
        pantalla.addProductWithModifiers(Product(id = "p-flan", name = "Flan", priceValue = 70.0), 1, emptyList(), null)
        pantalla.sendRound { _, _ -> }
        esperarHasta("mandar la ronda a la cocina") { hojas().size > antes && quieta(pantalla) }
        return hojas().last()
    }

    // MARK: - Lo que lleva cada hoja

    @Test fun `la ronda lleva la nota que trae la cuenta`() = runTest {
        val hoja = ronda(mesa4EnPantalla(cuenta = conNota(" $nuez\n")))
        assertEquals("Mesa 4", hoja.orderType)
        assertEquals(lineasDeNota(nuez), hoja.lineasDelEncabezado)
    }

    @Test fun `sin nota la hoja es la de siempre`() = runTest { assertNull(ronda(mesa4EnPantalla()).lineasDelEncabezado) }
    @Test fun `con la nota en blanco tambien`() = runTest { assertNull(ronda(mesa4EnPantalla(cuenta = conNota("  "))).lineasDelEncabezado) }

    @Test fun `marchar lleva la nota debajo de su titulo`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = conNota(nuez))
        pantalla.marcharCourse(null)
        esperarHasta("mandar la hoja") { hojas().isNotEmpty() }
        val lineas = hojas().single().lineasDelEncabezado.orEmpty()
        assertTrue(lineas.toString(), lineas.size == 2 && "TIEMPO COMPLETO" in lineas[0] && lineas.last() == lineasDeNota(nuez).single())
    }

    @Test fun `volver a imprimir la comanda lleva la nota`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota(nuez))
        pantalla.reprintComandas()
        esperarHasta("reimprimir") { pantalla.actionMessage.value != null && !pantalla.isReprinting.value }
        coVerify { tablet.impresora.printComandas(any(), any(), any(), any(), any(), any(), any(), eq(lineasDeNota(nuez))) }
    }

    // MARK: - Sin internet

    @Test fun `la nota escrita sin internet va en la siguiente ronda, tambien al reabrir la app`() = runTest {
        val pantalla = mesa4EnPantalla()
        escribe(pantalla, nuez)
        assertEquals(nuez, ronda(pantalla).nota)
        assertEquals(nuez, tablet.payload("UPDATE_DETAILS")["notes"]?.jsonPrimitive?.content)

        tablet.encender()
        tablet.abrirMesa4()
        val otra = tablet.pantalla().also { it.loadCheck() }
        esperarHasta("abrir la cuenta guardada") { !otra.isLoadingCheck.value && otra.check.value != null }
        assertEquals("Mesa 4" to nuez, letrero(otra).run { etiqueta to nota })
        assertEquals("«Nombre y notas» enseña la que sigue por subir", nuez, otra.notaDeLaCuenta())
    }

    @Test fun `en una mesa abierta sin internet la nota va desde la primera ronda`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla().also { it.loadCheck() }
        escribe(pantalla, nuez)
        assertEquals("nada enviado: no hay a quién avisarle", emptyList<Any>(), avisos())
        assertEquals(nuez, ronda(pantalla).nota)
    }

    @Test fun `borrar la nota sin internet la quita aunque la cuenta guardada la siga trayendo`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = conNota(nuez))
        escribe(pantalla, "")
        assertNull(letrero(pantalla).nota)
        assertEquals("", pantalla.notaDeLaCuenta())
    }

    /** Leída la cuenta después, manda el SERVIDOR: otra caja pudo corregirla. */
    @Test fun `la nota que otra caja puso despues gana a la confirmada aqui`() = runTest {
        val pantalla = mesa4EnPantalla()
        escribe(pantalla, nuez)
        val planos = tablet.planos.get()
        tablet.cuentas["o1"] = conNota(nuez, version = 4)
        tablet.sincronizar { _, _ -> SyncAck("", "ACKED", result = json("""{"orderId":"o1","version":4}""")) }
        esperarHasta("subir la cola") { tablet.enLaCola().none { it.endsWith("PENDING") } && tablet.planoAlDia(planos + 1) }
        tablet.cuentas["o1"] = conNota("al cacahuate", version = 5)
        pantalla.loadCheck()
        esperarHasta("leer la cuenta") { pantalla.check.value?.version == 5 && !pantalla.isLoadingCheck.value }
        esperarHasta("saber que la cambiaron en otra caja") { pantalla.notaDeLaCuenta() == "al cacahuate" }
        assertEquals("al cacahuate", letrero(pantalla).nota)
    }

    @Test fun `la nota que el SERVIDOR rechazo no se queda`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota("mesa de Ana"))
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } throws IllegalStateException("La cuenta ya se cerró")
        pantalla.updateDetails(notes = nuez)
        esperarHasta("rechazar la nota") { quieta(pantalla) && tablet.disco.filas.isEmpty() && pantalla.actionMessage.value != null }
        assertEquals("mesa de Ana", letrero(pantalla).nota)
    }

    /** Codex r1: con un nombre por subir, la nota no se le adelanta; el nombre viejo ganaría después. */
    @Test fun `la nota con el nombre espera detras de otro nombre por subir`() = runTest {
        val pantalla = mesa4EnPantalla()
        pantalla.updateDetails(name = "Ana")
        esperarHasta("guardar el nombre") { tablet.disco.filas.size == 1 && quieta(pantalla) }
        tablet.conRed.value = true
        tablet.repo.updateOrderDetails(SUCURSAL, "o1", OrderDetailsRequest(name = "Ana López", notes = nuez)).getOrThrow()
        assertEquals(listOf("UPDATE_DETAILS PENDING", "UPDATE_DETAILS PENDING"), tablet.enLaCola())
        coVerify(exactly = 1) { api.updateOrderDetails(any(), any(), any()) } // sólo el primer intento, sin red
    }

    // MARK: - Cambió con algo ya en cocina

    @Test fun `la nota escrita despues de enviar saca una hoja corta sin esperar al SERVIDOR`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val (llego, puerta) = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers { llego.complete(Unit); puerta.await(); OrderDetailsResponse() }
        pantalla.updateDetails(notes = nuez)
        esperarHasta("avisarle a la cocina") { llego.isCompleted && avisos().isNotEmpty() }

        val aviso = avisos().single()
        assertEquals("Mesa 4 · $CAMBIO_LA_NOTA", aviso.orderType)
        assertEquals("una por estación, sin repetir los platillos", listOf(nuez), aviso.dice())
        val renglon = aviso.lines.single()
        assertEquals("nota:o1", renglon.orderItemId)
        assertTrue(renglon.modifiers.isEmpty() && renglon.notes == null && renglon.comboName == null && renglon.serviceCourse == null)
        assertNull("ya va en grande", aviso.lineasDelEncabezado)
        puerta.complete(Unit)
        esperarHasta("terminar") { quieta(pantalla) }
        assertEquals("una sola", 1, avisos().size)
    }

    @Test fun `sin internet tambien sale, y al borrarla lo dice`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = conNota("mesa de Ana"))
        escribe(pantalla, nuez)
        esperarHasta("avisar") { avisos().size == 1 }
        escribe(pantalla, "")
        esperarHasta("avisar que se quitó") { avisos().size == 2 }
        assertEquals(listOf(listOf(nuez), listOf("SE QUITÓ LA NOTA")), avisos().map { it.dice() })
    }

    @Test fun `corregir solo el nombre no avisa a la cocina`() = runTest {
        val pantalla = mesa4EnPantalla()
        pantalla.updateDetails(name = "Ana")
        esperarHasta("guardar el nombre") { tablet.disco.filas.size == 1 && quieta(pantalla) }
        assertEquals(emptyList<Any>(), avisos())
    }

    /**
     * Codex r2: la pantalla se cayó, su respaldo salió en papel con la nota de antes y el MESERO la corrige. La hoja sale donde salió ese respaldo;
     * sin ninguna impresora no hubo papel que corregir, y no se avisa de una hoja que nadie espera.
     */
    @Test fun `una estacion solo pantalla recibe la correccion donde sale su respaldo`() = runTest {
        tablet.estaciones = PrintConfig(stations = listOf(StationInfo("s", "Cocina", hasKitchenDisplay = true)), defaultStationId = "s")
        val pantalla = mesa4EnPantalla(cuenta = conNota("mesa de Ana"))
        for ((papel, hojas) in listOf(emptyList<SavedPrinter>() to 0, listOf(SavedPrinter(id = "r", name = "Caja", connectionType = "wifi", address = "10.0.0.9", port = 9100)) to 1)) {
            every { tablet.impresoras.savedPrinters } returns MutableStateFlow(papel)
            escribe(pantalla, "$nuez $hojas")
            // La hoja se pide después de escribir la fila: `escribe` puede volver antes.
            if (hojas > 0) esperarHasta("avisar") { avisos().isNotEmpty() }
            assertEquals(hojas, avisos().size)
        }
        val aviso = avisos().single()
        val plan = PrintRoutingMapper.rutear(aviso.lines, aviso.configCongelada!!, omitirSinComanda = true).plans.single()
        assertEquals("s" to listOf("$nuez 1"), plan.stationId to plan.lines.map { it.productName.removePrefix(MARCA_SIN_CANTIDAD) })
        assertTrue(aviso.configCongelada!!.stations.single().respaldoLocal)
    }

    /**
     * Auditoría r4 a r6: otra caja mandó algo a Barra y ésta no lo sabe, porque hace rato que no puede leer la cuenta (sin internet, SERVIDOR caído,
     * tableta dormida). Le avisa a todas las estaciones que llevan comanda. Con la cuenta leída hace poco, sólo a la que ya recibió algo.
     */
    @Test fun `sin leer la cuenta hace poco la nota va a todas las estaciones, y recien leida solo a la suya`() = runTest {
        tablet.estaciones = PrintConfig(
            stations = listOf(StationInfo("c", "Cocina"), StationInfo("b", "Barra"), StationInfo("e", "Empaque", sendsComanda = false)), defaultStationId = "c",
            categoryRouting = listOf(CategoryRoute("bebidas", "b"), CategoryRoute("cervezas", "b"), CategoryRoute("bolsas", "e")),
        )
        fun sale(): Set<String?> = avisos().last().let { aviso ->
            val planes = PrintRoutingMapper.rutear(aviso.lines, aviso.configCongelada!!, omitirSinComanda = true).plans
            planes.forEach { assertEquals(listOf(nuez), it.lines.map { l -> l.productName.removePrefix(MARCA_SIN_CANTIDAD) }) }
            planes.map { it.stationId }.toSet()
        }
        var ahora = 0L
        val abierta = mesa4EnPantalla(sinRed = false).also { it.relojMs = { ahora } }
        fun cambia(nota: String) {
            val antes = avisos().size
            abierta.updateDetails(notes = nota)
            esperarHasta("avisar") { avisos().size > antes && quieta(abierta) }
        }
        cambia(nuez)
        assertEquals(setOf("c"), sale())
        cambia("")
        ahora += 2 * VIGIA_DE_OTROS_APARATOS_MS
        assertTrue("la pantalla la sigue creyendo al día", abierta.cuentaCompletaAqui)
        cambia(nuez)
        assertEquals("nadie la ha podido leer", setOf("c", "b"), sale())
        cambia("")
        ahora += 2 * VIGIA_DE_OTROS_APARATOS_MS
        abierta.revisarCambiosDeOtroAparato()
        esperarHasta("revisar") { quieta(abierta) }
        cambia(nuez)
        assertEquals("la revisión de cada 10 s la acaba de ver igual", setOf("c"), sale())
    }

    @Test fun `sin haber leido nunca la cuenta tambien sale en todas`() = runTest {
        tablet.estaciones = PrintConfig(stations = listOf(StationInfo("c", "Cocina"), StationInfo("b", "Barra")), defaultStationId = "c",
            categoryRouting = listOf(CategoryRoute("bebidas", "b")))
        abrirMesa4(); tablet.conRed.value = false
        val pantalla = tablet.pantalla().also { it.loadCheck() }
        esperarHasta("no poder leer la cuenta") { quieta(pantalla) }
        escribe(pantalla, nuez)
        esperarHasta("avisar") { avisos().size == 1 }
        assertEquals(setOf("c", "b"), PrintRoutingMapper.rutear(avisos().single().lines, avisos().single().configCongelada!!, omitirSinComanda = true).plans.map { it.stationId }.toSet())
    }

    /** La hoja pendiente de antes de que la cuenta subiera se reconoce por su id local: la nueva los lleva todos, en un solo renglón. */
    @Test fun `en una cuenta sin subir la hoja se imprime una vez y sabe todos sus ids`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla().also { it.loadCheck() }
        esperarHasta("abrir la cuenta") { quieta(pantalla) }
        ronda(pantalla)
        escribe(pantalla, nuez)
        esperarHasta("avisar") { avisos().size == 1 }
        val renglon = PrintRoutingMapper.rutear(avisos().single().lines, PrintConfig(), omitirSinComanda = true).plans.single().lines.single()
        assertTrue(renglon.orderItemIds.toString(), renglon.orderItemIds.containsAll(tablet.sesion.current()!!.idsDeLaOrden.map { "nota:$it" }))
    }

    /** Un texto que se parece a otro campo de la cola no cambia el tipo del pedido. */
    @Test fun `una nota que dice orderType no cambia el tipo de la cuenta`() = runTest {
        val pantalla = mesa4EnPantalla()
        val rara = "dice \"orderType\":\"TAKEOUT\""
        escribe(pantalla, rara)
        assertEquals("Mesa 4" to rara, letrero(pantalla).run { etiqueta to nota })
    }

    // MARK: - Fuera de la mesa

    @Test fun `servicio y entregas y reimprimir desde Cuentas leen la misma nota`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota("mesa de Ana"))
        assertEquals("mesa de Ana", tablet.repo.letreroAhora(SUCURSAL, "o1").nota)
        tablet.conRed.value = false
        assertEquals("sin internet, la de la cuenta guardada", "mesa de Ana", tablet.repo.letreroAhora(SUCURSAL, "o1").nota)
        escribe(pantalla, nuez)
        assertEquals(nuez, tablet.repo.letreroAhora(SUCURSAL, "o1").nota)
        escribe(pantalla, "")
        assertNull("se sabe que ya no tiene", tablet.repo.letreroAhora(SUCURSAL, "o1").nota)
        assertNull("la borró aquí", tablet.repo.notaDeLaCuenta(SUCURSAL, "o1", "mesa de Ana", alPedir = null))
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } throws UnknownHostException("sin red")
        assertEquals("de una cuenta que nadie ha abierto no se dice que no tiene", NOTA_SIN_CONFIRMAR, tablet.repo.letreroAhora(SUCURSAL, "o-otra").nota)
    }

    /** Codex r2: la caja vio la alergia en Cuentas, su copia de la mesa es de antes y se fue el internet: la hoja lleva las dos lecturas. */
    @Test fun `Cuentas sin internet no imprime menos de lo que esta caja ya vio`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota("mesa de Ana"))
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } throws UnknownHostException("sin red")
        suspend fun sale(enPantalla: String?) = conRelojDeVerdad { tablet.repo.notaAhora(SUCURSAL, "o1", enPantalla, tablet.repo.alPedirLaCuenta(SUCURSAL)) }
        assertEquals("mesa de Ana · $nuez", sale(nuez))
        assertEquals("mesa de Ana", sale("mesa de Ana"))
        tablet.conRed.value = false
        escribe(pantalla, "cumpleaños")
        assertEquals("lo que se escribe aquí después reemplaza a las dos, como en la cuenta", "cumpleaños", sale(nuez))
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } returns OrderDetailResponse(order = conNota("al cacahuate"))
        assertEquals("también encima de la del SERVIDOR, mientras no suba", "cumpleaños", sale(nuez))
    }

    @Test fun `en una cuenta cancelada lo que dice ese campo no es una nota`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota("Cancelada: se fue").copy(status = "CANCELLED"))
        assertNull(letrero(pantalla).nota)
        assertNull(tablet.repo.letreroAhora(SUCURSAL, "o1").nota)
        tablet.cuentas["o1"] = mesa4(version = 4).copy(status = "CANCELLED", esDeMesa = true, tableNumber = "4", orderType = "TAKEOUT")
        assertNull("otra caja la juntó hace un momento: su producto ya no es de la Mesa 4", conRelojDeVerdad { tablet.repo.letreroAhora(SUCURSAL, "o1") }.etiqueta)
    }

    /** Con internet manda la del SERVIDOR, también la que puso otra caja. */
    @Test fun `servicio y entregas lee la que puso otra caja`() = runTest {
        mesa4EnPantalla(sinRed = false)
        tablet.cuentas["o1"] = conNota("al cacahuate", version = 4)
        assertEquals("al cacahuate", conRelojDeVerdad { tablet.repo.letreroAhora(SUCURSAL, "o1") }.nota)
    }

    /** hz:0dc01bdd:D14: la hoja «LIBERAR» salía sin decir de qué mesa es ni que es «Para llevar». */
    @Test fun `servicio y entregas dice la mesa y el tipo, con y sin internet`() = runTest {
        suspend fun sale(cuenta: String = "o1") = conRelojDeVerdad { tablet.repo.letreroAhora(SUCURSAL, cuenta) }.etiqueta
        mesa4EnPantalla(sinRed = false)
        tablet.cuentas["o1"] = mesa4(version = 4).copy(esDeMesa = true, tableNumber = "4", orderType = "TAKEOUT")
        assertEquals("Mesa 4 · Para llevar", sale())
        tablet.cuentas["o1"] = mesa4(version = 5).copy(esDeMesa = true, tableNumber = "7", orderType = "DINE_IN")
        assertEquals("otra caja la movió, y «En el local» no se dice", "Mesa 7", sale())
        tablet.cuentas["o1"] = mesa4(version = 6).copy(esDeMesa = true, tableNumber = "Barra 2", etiqueta = "Juan")
        assertEquals("la ficha de barra, por su cuenta", "Juan", sale())
        tablet.cuentas["o1"] = mesa4(version = 7).copy(tableNumber = null, esDeMesa = null)
        assertEquals("un SERVIDOR de antes no la dice: la del plano", "Mesa 4", sale())
        tablet.conRed.value = false
        assertEquals("sin internet, la del plano", "Mesa 4", sale())
        assertNull("lo que no se sabe no se inventa", sale("o-otra"))
    }

    /** La app se reabre a media caída y el mesero va directo a «Más», sin pasar por «Mesas»: el plano y el tipo salen del disco. */
    @Test fun `servicio y entregas sin internet y con la app recien abierta`() = runTest {
        conRelojDeVerdad { tablet.repo.refresh(SUCURSAL) }.getOrThrow()
        val pantalla = mesa4EnPantalla(sinRed = false)
        tablet.conRed.value = false
        val filas = tablet.disco.filas.size
        pantalla.updateDetails(orderType = "TAKEOUT")
        esperarHasta("guardar el tipo en la cola") { tablet.disco.filas.size > filas && quieta(pantalla) }
        tablet.encender()
        assertEquals("Mesa 4 · Para llevar", conRelojDeVerdad { tablet.repo.letreroAhora(SUCURSAL, "o1") }.etiqueta)
    }

    @Test fun `servicio y entregas no le dice Para llevar a lo que nadie eligio`() {
        fun cuenta(source: String, tipo: String = "TAKEOUT", vales: Boolean? = false) =
            OrderDetail(id = "m1", source = source, orderType = tipo, esDeMesa = false, esDeVales = vales)
        assertTrue("Cobrar, con «Para llevar»", cuenta("AVOQADO_ANDROID").alguienEligioSuTipo())
        assertTrue("la terminal no pone «Entrega» sola", cuenta("TPV", "DELIVERY").alguienEligioSuTipo())
        for (sola in listOf(cuenta("TPV"), cuenta("AVOQADO_ANDROID", vales = true), cuenta("AVOQADO_ANDROID", vales = null), cuenta("UBER_EATS", "DELIVERY")))
            assertFalse(sola.toString(), sola.alguienEligioSuTipo())
    }

    // MARK: - Si el SERVIDOR no la acepta (Codex, código r1 y r2)

    /** Codex r2: entre que A la abrió y el SERVIDOR le dijo que no, otra caja puso la alergia: la rectificación dice la del SERVIDOR. */
    @Test fun `la rectificacion de una nota rechazada lleva la del SERVIDOR, no la que se veia aqui`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        val puerta = CompletableDeferred<Unit>()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers { puerta.await(); throw IllegalStateException("Sin permiso") }
        pantalla.updateDetails(notes = "Cumpleaños")
        esperarHasta("avisar") { avisos().size == 1 }
        tablet.cuentas["o1"] = conNota(nuez, version = 4)
        puerta.complete(Unit)
        esperarHasta("rechazar la nota") { quieta(pantalla) && tablet.disco.filas.isEmpty() && avisos().size == 2 }
        assertEquals(listOf(listOf("Cumpleaños"), listOf(nuez)), avisos().map { it.dice() })
    }

    /** Codex r1: el MESERO la borra, la cocina lee «SE QUITÓ LA NOTA» y el SERVIDOR no lo acepta: la alergia sigue y hay que decirlo otra vez. */
    @Test fun `si el SERVIDOR rechaza la nota ya avisada, la cocina recibe otra hoja con la que vale`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota(nuez))
        val puerta = CompletableDeferred<Unit>()
        coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } coAnswers { puerta.await(); throw IllegalStateException("La cuenta ya se cerró") }
        pantalla.updateDetails(notes = "")
        esperarHasta("avisar que se quitó") { avisos().size == 1 }
        puerta.complete(Unit)
        esperarHasta("rechazar la nota") { quieta(pantalla) && tablet.disco.filas.isEmpty() && avisos().size == 2 }
        assertEquals(listOf(listOf("SE QUITÓ LA NOTA"), listOf(nuez)), avisos().map { it.dice() })
    }
}
