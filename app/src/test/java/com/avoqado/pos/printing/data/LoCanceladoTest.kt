package com.avoqado.pos.printing.data

import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.PrinterInfo
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * hz:ffa5d034:D6 — la comanda que se quedó pendiente sale SIN lo que se canceló mientras la impresora estaba apagada. Lo que nunca
 * puede pasar: que por preguntar se pierda un platillo que el cliente sigue esperando.
 */
class LoCanceladoTest {
    private val config = PrintConfig(
        defaultStationId = "cocina",
        printers = listOf(PrinterInfo("p", "Cocina", "NETWORK", "192.168.1.50:9100")),
        stations = listOf(StationInfo(id = "cocina", name = "Cocina", printerId = "p")),
    )

    private fun taco(id: String, llave: String?, cuantos: Int = 1) =
        RoutableItem(orderItemId = id, productId = "taco", categoryId = null, productName = "Taco", quantity = cuantos, externalId = llave)

    private val agua = RoutableItem(orderItemId = "c", productId = "agua", categoryId = null, productName = "Agua", quantity = 1, externalId = "sync:r:2")

    /** 2 tacos + 1 taco (van sumados: «3 Taco») y un agua. */
    private val ronda = listOf(taco("a", "sync:r:0", 2), taco("b", "sync:r:1"), agua)

    private fun trabajo(renglones: List<RoutableItem> = ronda, venueId: String? = "v") = TrabajoPendiente(
        planes = PrintRoutingMapper.buildComandas(renglones, config), config = config, orderNumber = "88", orderType = "Mesa 8",
        serverName = null, comboNames = emptyMap(), venueId = venueId, orderId = "o",
    )

    private val api = mockk<ApiService>()
    private fun contesta(vararg canceladas: String) {
        coEvery { api.comandasCanceladas(any(), any()) } returns
            ComandasCanceladasResponse(true, ComandasCanceladasResponse.Datos(canceladas.toList()))
    }

    private val impresos = mutableListOf<List<TicketPlan>>()
    private fun despachador(imprime: Boolean = true): ComandaDispatcher {
        val printer = mockk<ComandaPrinter>()
        coEvery { printer.printComandas(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val planes = firstArg<List<TicketPlan>>()
            impresos += planes
            if (imprime) {
                ComandaPrinter.Result(attempted = 1, printed = 1, skippedNoPrinter = 0, lastError = null, hojas = 1)
            } else {
                ComandaPrinter.Result(attempted = 1, printed = 0, skippedNoPrinter = 0, lastError = "apagada", failedStations = listOf("Cocina"), failedPlans = planes)
            }
        }
        val repo = mockk<PrintConfigRepository>(relaxed = true)
        every { repo.getCurrentConfig() } returns config
        return ComandaDispatcher(
            repo, ReintentoDeComanda(printer, reporteDeComandas = mockk(relaxed = true)), mockk(relaxed = true), loCancelado = LoCancelado(api),
        )
    }

    private fun renglones() = impresos.last().flatMap { it.lines }.map { "${it.quantity} ${it.productName}" }

    @Test
    fun `de tres tacos iguales cancelaron uno y salen dos`() = runTest {
        contesta("sync:r:1")
        assertEquals(EstadoDeComanda.Salio, despachador().reintentar(trabajo(), refrescar = false))
        assertEquals(listOf("2 Taco", "1 Agua"), renglones())
    }

    @Test
    fun `cancelaron toda la cuenta y no sale ninguna hoja`() = runTest {
        contesta("sync:r:0", "sync:r:1", "sync:r:2")
        assertEquals("se suelta de la libreta, como si ya no faltara nada", EstadoDeComanda.Salio, despachador().reintentar(trabajo(), refrescar = false))
        assertTrue(impresos.isEmpty())
    }

    @Test
    fun `sin internet, sin respuesta o con un servidor viejo sale completa`() = runTest {
        for (falla in listOf<suspend () -> ComandasCanceladasResponse>({ throw IOException("sin red") }, { awaitCancellation() }, { ComandasCanceladasResponse() })) {
            coEvery { api.comandasCanceladas(any(), any()) } coAnswers { falla() }
            assertEquals(EstadoDeComanda.Salio, despachador().reintentar(trabajo(), refrescar = false))
            assertEquals(listOf("3 Taco", "1 Agua"), renglones())
        }
    }

    /** La hoja se reconoce por sus planes en la libreta y en las entregas por WiFi: recortarlos ahí la haría otra. */
    @Test
    fun `si la impresora sigue apagada la hoja conserva su identidad`() = runTest {
        contesta("sync:r:1")
        val original = trabajo()
        val estado = despachador(imprime = false).reintentar(original, refrescar = false, seDebia = true) as EstadoDeComanda.NoSalio
        assertEquals(listOf("2 Taco", "1 Agua"), renglones())
        assertEquals(original.planes, estado.trabajo?.planes)
    }

    @Test
    fun `P1 una respuesta vieja no quita nada, la cuenta pudo volver a abrirse`() = runTest {
        contesta("sync:r:1")
        val sut = LoCancelado(api)
        assertEquals(setOf("sync:r:1"), sut.de(trabajo(), ahora = 0))
        coEvery { api.comandasCanceladas(any(), any()) } throws IOException("sin red")
        assertEquals(emptySet<String>(), sut.de(trabajo(), ahora = 60_000))
    }

    @Test
    fun `una cuenta que volvio a estar viva ya no cuenta como cancelada`() = runTest {
        contesta("sync:r:1")
        val sut = LoCancelado(api)
        sut.de(trabajo(), ahora = 0)
        contesta()
        assertEquals(emptySet<String>(), sut.de(trabajo(), ahora = 60_000))
    }

    @Test
    fun `sin respuesta no vuelve a esperar por cada comanda de la pasada`() = runTest {
        coEvery { api.comandasCanceladas(any(), any()) } throws IOException("sin red")
        val sut = LoCancelado(api)
        repeat(5) { sut.de(trabajo(), ahora = 1_000) }
        coVerify(exactly = 1) { api.comandasCanceladas(any(), any()) }

        contesta("sync:r:1") // volvió: a los 5 s ya se le hace caso
        assertEquals(setOf("sync:r:1"), sut.de(trabajo(), ahora = 6_000))
    }

    @Test
    fun `P1 un renglon sin llave de ronda se conserva y por el no se pregunta`() = runTest {
        contesta()
        LoCancelado(api).de(trabajo(listOf(taco("x", null), taco("y", "0b9f-uuid"))))
        coVerify(exactly = 0) { api.comandasCanceladas(any(), any()) }

        contesta("sync:r:1")
        despachador().reintentar(trabajo(listOf(taco("x", null), taco("b", "sync:r:1"))), refrescar = false)
        assertEquals(listOf("1 Taco"), renglones())
    }

    /** «¡MARCHAR!» arma su renglón con la llave de ronda en el id. */
    @Test
    fun `una marcha tambien se recorta`() = runTest {
        contesta("sync:r:0")
        despachador().reintentar(trabajo(listOf(taco("sync:r:0", null), taco("sync:r:1", null))), refrescar = false)
        assertEquals(listOf("1 Taco"), renglones())
    }
}
