package com.avoqado.pos.printing.presentation

import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.printing.data.AlmacenDeTexto
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.TicketPlan
import com.avoqado.pos.MainDispatcherRule
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** hz:ffa5d034:D1. El mesero ya regresó al plano: la comanda que no salió se le avisa ahí, con sus dos botones. */
@OptIn(ExperimentalCoroutinesApi::class)
class AvisoDeComandaEnElPlanoTest {

    @get:Rule val main = MainDispatcherRule()

    private val store = ComandasPendientesStore(object : AlmacenDeTexto {
        private var texto: String? = null
        override fun leer() = texto
        override fun escribir(texto: String): Boolean { this.texto = texto; return true }
        override fun borrar() { texto = null }
    })
    private val dispatcher = mockk<ComandaDispatcher> { coEvery { refrescarConfig(any()) } just Runs }
    private val vm = AvisoDeComandaViewModel(store, ReplayDeComandasPendientes(store, dispatcher))

    private fun noSalio(folio: String, tipo: String = "Mesa 5") = EstadoDeComanda.NoSalio(
        listOf("Cocina"), "No respondió", folio,
        TrabajoPendiente(
            planes = listOf(TicketPlan("cocina", false, listOf(ConsolidatedLine("Taco", 2, emptyList(), null, listOf("i-$folio"))))),
            copiasPendientes = emptyMap(), saltadas = emptyList(), config = PrintConfig(),
            orderNumber = folio, orderType = tipo, serverName = null, comboNames = emptyMap(), venueId = "v1", orderId = "o-$folio",
        ),
    )

    @Test
    fun `la comanda que no salio se ve en el plano y se quita sola cuando sale`() = runTest {
        assertNull(vm.aviso.value)
        val a = noSalio("A")
        store.guardar(a)
        advanceUntilIdle()
        assertEquals(a, vm.aviso.value)

        store.soltarSi(a.trabajo!!) // el reloj por fin la imprimió
        advanceUntilIdle()
        assertNull(vm.aviso.value)
    }

    @Test
    fun `cerrar tocando afuera la esconde sin resolverla, y otra comanda si se avisa`() = runTest {
        val a = noSalio("A")
        store.guardar(a)
        advanceUntilIdle()
        vm.ocultar(vm.aviso.value!!)
        advanceUntilIdle()
        assertNull(vm.aviso.value)
        assertEquals("sigue en la libreta: la caja la sigue intentando", listOf("A"), store.pendientes.value.map { it.orderNumber })

        // Mismo folio, otro tiempo de la misma mesa: no es la que se escondió.
        val otra = noSalio("A", tipo = "Mesa 5 · Postres")
        store.guardar(otra)
        advanceUntilIdle()
        assertEquals(otra, vm.aviso.value)
    }

    @Test
    fun `Ya la cante tacha la que se pinto aunque haya llegado otra`() = runTest {
        store.guardar(noSalio("A"))
        advanceUntilIdle()
        val pintada = vm.aviso.value!!
        store.guardar(noSalio("B"))

        vm.yaLaCante(pintada)

        assertEquals(listOf("B"), store.pendientes.value.map { it.orderNumber })
    }

    @Test
    fun `dos toques a Volver a imprimir mandan una sola hoja y el boton se ocupa mientras tanto`() = runTest {
        val impresora = CompletableDeferred<EstadoDeComanda>()
        coEvery { dispatcher.reintentar(any(), any(), any()) } coAnswers { impresora.await() }
        store.guardar(noSalio("A"))
        advanceUntilIdle()

        vm.volverAImprimir()
        vm.volverAImprimir()
        advanceUntilIdle()
        assertTrue(vm.reintentando.value)
        impresora.complete(EstadoDeComanda.Salio)
        advanceUntilIdle()

        coVerify(exactly = 1) { dispatcher.reintentar(any(), any(), any()) }
        assertFalse(vm.reintentando.value)
        assertNull("ya salió", vm.aviso.value)
    }

    @Test
    fun `dos rondas que no salieron - esconder una ensena la otra`() = runTest {
        val a = noSalio("A")
        val b = noSalio("B")
        store.guardar(a)
        store.guardar(b)
        advanceUntilIdle()
        assertEquals(b, vm.aviso.value)
        vm.ocultar(b)
        advanceUntilIdle()
        assertEquals("nadie la había visto", a, vm.aviso.value)
        vm.ocultar(a)
        advanceUntilIdle()
        assertNull(vm.aviso.value)
    }

    // Aquí no hay `createComposeRule`: el cableado se revisa en la fuente; lo que se ve, en `AvisoDeComandaEnLaEscenaTest` (desktop).
    @Test
    fun `el plano lo pinta, sin encimarse a lo que este abierto`() {
        val plano = java.io.File("src/main/java/com/avoqado/pos/tables/presentation/TablesScreen.kt").readText()
        val llamada = plano.substringBefore("AvisoDeComandaEnElPlano()", "").takeLast(700)
        assertTrue("el plano no pinta el aviso", llamada.isNotEmpty())
        assertTrue(llamada.contains("if (actionMessage == null && avisoDeMesaBorrada == null && !algoAbierto)"))
        for (abierto in listOf("selectedTableId != null", "showAbrirCuenta", "showBulkUnir", "showBulkAnular", "showBulkCortesia", "showBulkAsignar", "showBulkMover"))
            assertTrue(abierto, llamada.substringAfter("val algoAbierto").contains(abierto))
    }
}
