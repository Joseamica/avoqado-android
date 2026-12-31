package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.domain.printing.CAMBIO_LA_NOTA
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import com.avoqado.pos.core.domain.printing.lineasDeNota
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.data.model.MARCA_SIN_CANTIDAD
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailsRequest
import com.avoqado.pos.tables.data.OrderDetailsResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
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

    @Test fun `sin nota la hoja es la de siempre`() = runTest {
        for (nota in listOf(null, "  ")) assertNull(ronda(mesa4EnPantalla(cuenta = conNota(nota))).lineasDelEncabezado)
    }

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
        esperarHasta("abrir la cuenta guardada") { !otra.isLoadingCheck.value && otra.tipoDeLaCuenta() != null }
        assertEquals(LetreroDeCocina("Mesa 4", nuez), letrero(otra))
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
            assertEquals(hojas, avisos().size)
        }
        val aviso = avisos().single()
        val plan = PrintRoutingMapper.rutear(aviso.lines, aviso.configCongelada!!, omitirSinComanda = true).plans.single()
        assertEquals("s" to listOf("$nuez 1"), plan.stationId to plan.lines.map { it.productName.removePrefix(MARCA_SIN_CANTIDAD) })
        assertTrue(aviso.configCongelada!!.stations.single().respaldoLocal)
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
        assertEquals(LetreroDeCocina("Mesa 4", rara), letrero(pantalla))
    }

    // MARK: - Fuera de la mesa

    @Test fun `servicio y entregas y reimprimir desde Cuentas leen la misma nota`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota("mesa de Ana"))
        assertEquals("mesa de Ana", tablet.repo.notaAhora(SUCURSAL, "o1"))
        tablet.conRed.value = false
        assertEquals("sin internet, la de la cuenta guardada", "mesa de Ana", tablet.repo.notaAhora(SUCURSAL, "o1"))
        escribe(pantalla, nuez)
        assertEquals(nuez, tablet.repo.notaAhora(SUCURSAL, "o1"))
        assertEquals(nuez, tablet.repo.notaDeLaCuenta(SUCURSAL, "o1", "mesa de Ana", alPedir = null))
        coEvery { api.getOrderDetailEnSegundoPlano(SUCURSAL, any()) } throws UnknownHostException("sin red")
        assertNull("de una cuenta que nadie ha abierto no se inventa", tablet.repo.notaAhora(SUCURSAL, "o-otra"))
    }

    @Test fun `en una cuenta cancelada lo que dice ese campo no es una nota`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false, cuenta = conNota("Cancelada: se fue").copy(status = "CANCELLED"))
        assertNull(letrero(pantalla).nota)
        assertNull(tablet.repo.notaAhora(SUCURSAL, "o1"))
    }
}
