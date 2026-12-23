package com.avoqado.pos.printing.data

import com.avoqado.pos.printing.routing.ComandasPendientesRequest
import com.avoqado.pos.printing.routing.ComandasPendientesResponse
import com.avoqado.pos.printing.routing.ComandasPendientesResult
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** hz:ffa5d034:D3: lo que el gerente ve en el panel es la libreta de comandas de este aparato, entera y al día. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReporteDePendientesTest {

    private class EnMemoria : AlmacenDeTexto {
        private var texto: String? = null
        override fun leer() = texto
        override fun escribir(texto: String): Boolean { this.texto = texto; return true }
        override fun borrar() { texto = null }
    }

    private val config = PrintConfig(
        stations = listOf(StationInfo(id = "st_c", name = "Cocina", copies = 1), StationInfo(id = "st_b", name = "Barra", copies = 1)),
    )
    private fun plan(estacion: String?, renglon: String) =
        TicketPlan(estacion, unrouted = false, lines = listOf(ConsolidatedLine("Taco", 2, emptyList(), null, listOf(renglon))))
    private fun trabajo(vararg planes: TicketPlan, folio: String = "12", venue: String = "A", config: PrintConfig = this.config) = TrabajoPendiente(
        planes = planes.toList(), config = config, orderNumber = folio, orderType = "Mesa 5", serverName = null,
        comboNames = emptyMap(), venueId = venue, orderId = "o-$folio",
    )
    private fun fallo(t: TrabajoPendiente) = EstadoDeComanda.NoSalio(listOf("Cocina"), "No contesta", t.orderNumber, t)

    private val store = ComandasPendientesStore(EnMemoria())
    private val mandadas = mutableListOf<Pair<String, ComandasPendientesRequest>>()
    private var sesion = true
    private var responder: suspend (ComandasPendientesRequest) -> ComandasPendientesResult = { ComandasPendientesResult(true, it.rev) }
    private var hora = 1_000_000L

    private fun prohibido(cuerpo: String) =
        retrofit2.HttpException(retrofit2.Response.error<Any>(403, okhttp3.ResponseBody.create(null, cuerpo)))

    private fun reportero() = ReporteDePendientes(
        store, deviceId = { "tablet" }, haySesion = { sesion }, nombreDeLaImpresora = { if (it == "impresora:p1") "Parrilla" else null },
        subirLista = { venue, lista -> mandadas += venue to lista; ComandasPendientesResponse(data = responder(lista)) },
        reloj = { hora },
    )
    private fun TestScope.arrancar() = reportero().also { it.iniciar(backgroundScope); runCurrent() }

    @Test
    fun `dos rondas de la misma cuenta van las dos, y al salir se manda la lista vacia`() = runTest {
        store.cargar("A")
        arrancar()
        assertTrue("al abrir se manda aunque no deba nada", mandadas.single().second.stations.isEmpty())

        val uno = trabajo(plan("st_c", "r1")); val dos = trabajo(plan("st_c", "r2"))
        store.guardar(fallo(uno)); store.guardar(fallo(dos)); runCurrent()
        val cocina = mandadas.last().second.stations.single()
        assertEquals("Cocina" to 2, cocina.station to cocina.total)
        assertEquals(listOf("12", "12"), cocina.tickets.map { it.orderNumber })
        assertEquals("Mesa 5", cocina.tickets.first().place)

        store.soltarSi(uno); store.soltarSi(dos); runCurrent()
        assertTrue(mandadas.last().second.stations.isEmpty())
        assertEquals(mandadas.map { it.second.rev }.sorted().distinct(), mandadas.map { it.second.rev })
    }

    @Test
    fun `lo que se esta imprimiendo todavia no se reporta, y de lo que fallo solo va la estacion que falta`() = runTest {
        store.cargar("A"); arrancar()
        val hoja = store.hoja()
        val todo = trabajo(plan("st_c", "r1"), plan("st_b", "r2"))
        hoja.falta(todo); runCurrent()
        assertEquals("sólo la vacía de arranque", 1, mandadas.size)
        hoja.cerrar(fallo(todo.copy(planes = listOf(todo.planes[1])))); runCurrent()
        assertEquals(listOf("Barra"), mandadas.last().second.stations.map { it.station })
    }

    @Test
    fun `sin red no se pierde nada - reintenta al minuto con la edad real`() = runTest {
        store.cargar("A")
        store.guardar(fallo(trabajo(plan("st_c", "r1"))), ahora = hora)
        responder = { throw IOException("sin red") }
        arrancar()
        assertEquals(1, mandadas.size)
        responder = { ComandasPendientesResult(true, it.rev) }
        hora += 60_000; advanceTimeBy(ReporteDePendientes.REINTENTO_MS + 1)
        assertEquals(2, mandadas.size)
        assertEquals(60L, mandadas.last().second.stations.single().tickets.single().ageSeconds)
    }

    @Test
    fun `sin permiso no insiste cada minuto, y vuelve a mandar al cambiar la lista`() = runTest {
        store.cargar("A")
        responder = { throw prohibido("""{"error":"Forbidden","message":"Permission 'orders:read' required","required":"orders:read"}""") }
        arrancar()
        advanceTimeBy(60 * 60_000L)
        assertEquals(1, mandadas.size)
        store.guardar(fallo(trabajo(plan("st_c", "r1")))); runCurrent()
        assertEquals(2, mandadas.size)
    }

    @Test
    fun `el 403 de un intermediario no es falta de permiso - reintenta al minuto`() = runTest {
        store.cargar("A")
        responder = { throw prohibido("<html>Access denied</html>") }
        arrancar()
        responder = { ComandasPendientesResult(true, it.rev) }
        advanceTimeBy(ReporteDePendientes.REINTENTO_MS + 1)
        assertEquals(2, mandadas.size)
    }

    @Test
    fun `un SERVIDOR colgado no deja al reportero atorado`() = runTest {
        store.cargar("A")
        responder = { awaitCancellation() }
        arrancar()
        responder = { ComandasPendientesResult(true, it.rev) }
        advanceTimeBy(ReporteDePendientes.TOPE_MS + ReporteDePendientes.REINTENTO_MS + 1)
        assertEquals(2, mandadas.size)
    }

    @Test
    fun `mientras deba algo repite cada 5 minutos, y sin deber nada se calla`() = runTest {
        store.cargar("A"); arrancar()
        advanceTimeBy(60 * 60_000L)
        assertEquals(1, mandadas.size)
        store.guardar(fallo(trabajo(plan("st_c", "r1")))); runCurrent()
        advanceTimeBy(ReporteDePendientes.LATIDO_MS + 1)
        assertEquals(3, mandadas.size)
    }

    @Test
    fun `con el reloj atrasado sigue desde la revision del SERVIDOR`() = runTest {
        store.cargar("A")
        val delServidor = 9_000_000_000_000L
        responder = { ComandasPendientesResult(accepted = it.rev > delServidor, rev = maxOf(delServidor, it.rev)) }
        arrancar()
        assertEquals(listOf(hora, delServidor + 1), mandadas.map { it.second.rev })
    }

    @Test
    fun `la lista de una sucursal nunca va a la otra`() = runTest {
        store.cargar("A")
        store.guardar(fallo(trabajo(plan("st_c", "r1"), venue = "A")))
        arrancar()
        store.cargar("B"); runCurrent()
        assertEquals(listOf("A" to 1, "B" to 0), mandadas.map { it.first to it.second.stations.size })
    }

    @Test
    fun `sin sesion no manda, y al entrar alguien se manda otra vez`() = runTest {
        store.cargar("A"); sesion = false
        val r = arrancar()
        assertTrue(mandadas.isEmpty())
        sesion = true
        r.iniciar(backgroundScope); runCurrent()
        assertEquals(1, mandadas.size)
    }

    @Test
    fun `nombres y topes - la impresora de la caja por su nombre, sin estaciones Cocina, y el total real`() {
        fun debida(t: TrabajoPendiente, desde: Long) = ComandasPendientesStore.Debida(t, null, desde)
        val sinEstaciones = PrintConfig()
        val listas = ReporteDePendientes.estacionesQueDeben(
            listOf(debida(trabajo(plan("impresora:p1", "x"), config = sinEstaciones), 5), debida(trabajo(plan(null, "y"), config = sinEstaciones), 6)) +
                (1..25).map { debida(trabajo(plan("st_b", "r$it"), folio = "$it"), 100L - it) },
            ahora = 100, nombreDeLaImpresora = { "Parrilla" },
        )
        assertEquals(setOf("Parrilla", "Cocina", "Barra"), listas.map { it.station }.toSet())
        val barra = listas.single { it.station == "Barra" }
        assertEquals(25 to 20, barra.total to barra.tickets.size)
        assertEquals("la más vieja primero", "25", barra.tickets.first().orderNumber)
    }
}
