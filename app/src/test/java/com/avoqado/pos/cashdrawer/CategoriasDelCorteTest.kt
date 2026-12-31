package com.avoqado.pos.cashdrawer

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.CategoriasDelCorte
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria.Renglon
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.data.network.ConnectivityInterceptor
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.model.PaperWidth
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * hz:310453f8:D3 · «Ventas por categoría» del corte: lo que contesta el SERVIDOR y lo que sale en el papel. La espera y a qué corte
 * pertenece cada lectura se prueban en `CategoriasEnElCorteTest`.
 */
class CategoriasDelCorteTest {

    // MARK: - Lo que contesta el SERVIDOR

    private lateinit var servidor: MockWebServer

    @Before fun levantar() { servidor = MockWebServer().apply { start() } }

    @After fun bajar() { runCatching { servidor.shutdown() } }

    private fun pedir(codigo: Int, cuerpo: String, sesion: String = "srv-1"): VentasPorCategoria = runBlocking {
        servidor.enqueue(MockResponse().setResponseCode(codigo).setBody(cuerpo))
        val destino = servidor.url("/")
        val cliente = OkHttpClient.Builder().addInterceptor { c ->
            val url = c.request().url.newBuilder().scheme(destino.scheme).host(destino.host).port(destino.port).build()
            c.proceed(c.request().newBuilder().url(url).build()).conEco(c.request())
        }.build()
        cashDrawerRepo(FakeCashDrawerDao(), cliente, secureStorage = cashDrawerSecureStorageConCola()).getCategoriasDelCorte(sesion)
    }

    @Test fun `lee los renglones en centavos exactos y pide la caja de este corte`() {
        val ventas = pedir(
            200,
            """{"success":true,"data":{"oculto":false,"total":36.35,"categorias":[
               {"nombre":"Bebidas","unidades":3,"total":19.99},{"nombre":"Tacos","unidades":2,"total":18.66},
               {"nombre":"Devoluciones","unidades":null,"total":-2.3}]}}""",
        )
        assertEquals(
            VentasPorCategoria.Lista(listOf(Renglon("Bebidas", 3, 1_999), Renglon("Tacos", 2, 1_866), Renglon("Devoluciones", null, -230)), 3_635),
            ventas,
        )
        val url = servidor.takeRequest().requestUrl!!
        assertTrue(url.encodedPath.endsWith("/mobile/venues/$VENUE_ID/cash-drawer/category-breakdown"))
        assertEquals("srv-1", url.queryParameter("sesionId"))
    }

    @Test fun `P1 el conteo ciego lo dice el SERVIDOR`() =
        assertEquals(VentasPorCategoria.Ocultas, pedir(200, """{"success":true,"data":{"oculto":true}}"""))

    @Test fun `un SERVIDOR sin la ruta no es un error, y los demas si`() {
        assertEquals(VentasPorCategoria.SinSoporte, pedir(404, "<pre>Cannot GET /api/v1/mobile</pre>"))
        assertEquals(VentasPorCategoria.NoDisponible, pedir(404, """{"message":"No existe","code":"SESION_NO_EXISTE"}"""))
        assertEquals(VentasPorCategoria.NoDisponible, pedir(500, "{}"))
        assertEquals(VentasPorCategoria.NoDisponible, pedir(409, """{"code":"CORTE_DEMASIADO_GRANDE"}"""))
    }

    @Test fun `P1 un renglon ilegible invalida la lista entera, nunca sale a medias`() {
        listOf("""{"nombre":"Tacos","unidades":1}""", """{"nombre":null,"unidades":1,"total":5}""", "7").forEach { malo ->
            val cuerpo = """{"data":{"oculto":false,"total":10,"categorias":[{"nombre":"Bebidas","unidades":1,"total":5},$malo]}}"""
            assertEquals("con $malo", VentasPorCategoria.NoDisponible, pedir(200, cuerpo))
        }
        assertEquals("sin total", VentasPorCategoria.NoDisponible, pedir(200, """{"data":{"oculto":false,"categorias":[]}}"""))
        assertEquals("sin data", VentasPorCategoria.NoDisponible, pedir(200, """{"success":true}"""))
    }

    @Test fun `una caja que el SERVIDOR no conoce no se pregunta`() {
        assertEquals(VentasPorCategoria.NoDisponible, pedir(200, "{}", sesion = "0b6f7f0a-6a0c-4f4b-9d0e-2f1d3c4b5a69"))
        assertEquals(0, servidor.requestCount)
    }

    /** Auditoría r2 #1: rendirse a los 3 s al imprimir (o salir de la pantalla) apagaba la conexión de TODO el POS. */
    @Test fun `P1 dejar de esperar las categorias no pone al POS sin conexion`() = runTest {
        val monitor = mockk<ConnectivityMonitor>(relaxed = true)
        val terminadas = Semaphore(0)
        val destino = servidor.url("/")
        val cliente = OkHttpClient.Builder()
            .addInterceptor { c -> try { c.proceed(c.request()) } finally { terminadas.release() } }
            .addInterceptor(ConnectivityInterceptor(monitor))
            .addInterceptor { c -> c.proceed(c.request().newBuilder().url(destino).build()) }
            .build()
        val repo = cashDrawerRepo(FakeCashDrawerDao(), cliente, secureStorage = cashDrawerSecureStorageConCola())
        repeat(2) { servidor.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }

        assertNull("quien imprime se rinde", withTimeoutOrNull(3_000) { repo.getCategoriasDelCorte("srv-1") })
        assertEquals("y sola también termina", VentasPorCategoria.NoDisponible, repo.getCategoriasDelCorte("srv-1"))

        assertTrue("las dos llamadas se soltaron", terminadas.tryAcquire(2, 10, TimeUnit.SECONDS))
        verify(exactly = 0) { monitor.reportServerError() }
    }

    // MARK: - El papel

    private val abierta = CashDrawerSessionEntity(
        id = "s1", venueId = VENUE_ID, deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana Ruiz",
        openedAt = 1_785_000_000_000L, startingAmountCents = 50_000,
    )
    private val cerrada = abierta.copy(status = "CLOSED", closedAt = 1_785_030_000_000L, actualAmountCents = 50_000)

    /** $360 vendidos y $20 de propina: «Ventas netas» $360.00. */
    private val desglose = listOf(CashDrawerRepository.TenderRow("CASH", 38_000, tipsCents = 2_000))
    private val lista = VentasPorCategoria.Lista(
        listOf(
            Renglon("Bebidas calientes y frías de la barra", 12, 24_000), Renglon("Tacos", 1, 14_000),
            Renglon("Ventas sin producto (importe libre)", null, 1_000), Renglon("Devoluciones", null, -3_000),
        ),
        36_000,
    )

    private fun papel(
        ventas: VentasPorCategoria?,
        caja: CashDrawerSessionEntity = cerrada,
        tenders: List<CashDrawerRepository.TenderRow>? = desglose,
        verEsperado: Boolean = true,
        ancho: PaperWidth = PaperWidth.MM80,
        events: List<CashDrawerEventEntity> = emptyList(),
    ) = String(
        CorteTicketBuilder.build(
            session = caja, events = events, tenders = tenders, venueName = "Un negocio", paperWidth = ancho,
            isPartial = caja.closedAt == null, showExpected = verEsperado, ventasPorCategoria = ventas,
        ),
        Charsets.ISO_8859_1,
    )

    private fun seccion(papel: String) = papel.substringAfter("VENTAS POR CATEGORÍA", missingDelimiterValue = "")

    @Test fun `el papel trae cada categoria con sus piezas, los renglones aparte y el total, despues del efectivo`() {
        val papel = papel(lista)
        val ventas = seccion(papel)
        assertTrue(papel.indexOf("Conteo real") in 1 until papel.indexOf("VENTAS POR CATEGORÍA"))
        assertTrue(Regex("""12\s+Bebidas calientes.*\$240\.00""").containsMatchIn(ventas))
        assertTrue(Regex("""Devoluciones\s+-\$30\.00""").containsMatchIn(ventas))
        assertTrue(Regex("""Total\s+\$360\.00""").containsMatchIn(ventas))
        assertFalse("cuadra con «Ventas netas»: no dice nada más", ventas.contains("No suma igual"))
    }

    @Test fun `en 58 y 80 mm ningun renglon se pasa del papel ni se recorta un nombre`() {
        listOf(PaperWidth.MM58, PaperWidth.MM80).forEach { ancho ->
            val ventas = seccion(papel(lista, ancho = ancho))
            ventas.lines().map { l -> l.filter { it >= ' ' } }.forEach { l ->
                assertTrue("«$l» no cabe en ${ancho.charsPerLine}", l.length <= ancho.charsPerLine + 8) // los comandos ESC dejan letras sueltas
            }
            val palabras = ventas.split(Regex("""\s+"""))
            listOf("Bebidas", "calientes", "frías", "barra", "(importe", "libre)").forEach { assertTrue("$ancho perdió «$it»", it in palabras) }
        }
    }

    @Test fun `P1 si no suma igual que Ventas netas lo dice sin acusar un faltante`() {
        val ventas = seccion(papel(lista.copy(totalCents = 35_000))).replace(Regex("""\s+"""), " ")
        assertTrue(ventas.contains(CategoriasDelCorte.NO_CUADRA))
        assertTrue(CategoriasDelCorte.NO_CUADRA.contains("No es un faltante"))
    }

    @Test fun `sin desglose el papel solo trae el efectivo, y el total por categoria dice que suma todo`() {
        val ventas = seccion(papel(lista, tenders = null)).replace(Regex("""\s+"""), " ")
        assertTrue(ventas.contains(CategoriasDelCorte.SIN_DESGLOSE))
        assertFalse(ventas.contains("No suma igual"))
        assertFalse(seccion(papel(lista)).contains("Suma todas"))
    }

    @Test fun `P1 a ciegas el parcial no imprime importes, aunque lleguen`() {
        listOf(lista, VentasPorCategoria.Ocultas).forEach { ventas ->
            val seccion = seccion(papel(ventas, caja = abierta, verEsperado = false))
            assertTrue(seccion.contains(CorteTicketBuilder.OCULTO_CIEGO))
            assertFalse(seccion.contains("$"))
            assertFalse(seccion.contains("Bebidas"))
        }
    }

    @Test fun `si no se pudo consultar el papel dice que faltan, tambien en un corte cerrado que el SERVIDOR aun ve abierto`() {
        listOf(VentasPorCategoria.NoDisponible, VentasPorCategoria.Ocultas).forEach {
            val seccion = seccion(papel(it)).replace(Regex("""\s+"""), " ")
            assertTrue(seccion.contains(CategoriasDelCorte.NO_DISPONIBLE_TICKET))
            assertFalse(seccion.contains(CorteTicketBuilder.OCULTO_CIEGO))
        }
    }

    @Test fun `con un SERVIDOR viejo el papel sale igual que hoy`() {
        assertEquals(papel(null), papel(VentasPorCategoria.SinSoporte))
        assertFalse(papel(null).contains("CATEGOR"))
    }

    @Test fun `vacia con una venta en efectivo sin subir no es que no hubo cobros`() {
        val vacia = VentasPorCategoria.Lista(emptyList(), 0)
        val venta = CashDrawerEventEntity("e1", "s1", VENUE_ID, "CASH_SALE", 3_000, null, "st1", "Ana", createdAt = 1_785_005_000_000L)
        assertTrue(seccion(papel(vacia, tenders = emptyList())).contains(CategoriasDelCorte.SIN_COBROS))
        assertEquals(VentasPorCategoria.NoDisponible, CategoriasDelCorte.aLaVista(vacia, listOf(venta), isPartial = false, ciego = false))
        assertNull(CategoriasDelCorte.aLaVista(null, listOf(venta), isPartial = false, ciego = false))
    }
}
