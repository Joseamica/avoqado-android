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
import kotlinx.coroutines.test.runCurrent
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
    /** Al primer uso, no al construir la prueba: `viewModelScope` necesita el Main que pone la regla. */
    private val vm by lazy { AvisoDeComandaViewModel(store, ReplayDeComandasPendientes(store, dispatcher)) }

    /** La que se pinta. */
    private fun vista() = vm.avisos.value.firstOrNull()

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
        assertNull(vista())
        val a = noSalio("A")
        store.guardar(a)
        advanceUntilIdle()
        assertEquals(a, vista())

        store.soltarSi(a.trabajo!!) // el reloj por fin la imprimió
        advanceUntilIdle()
        assertNull(vista())
    }

    @Test
    fun `cerrar tocando afuera la esconde sin resolverla, y otra comanda si se avisa`() = runTest {
        val a = noSalio("A")
        store.guardar(a)
        advanceUntilIdle()
        vm.ocultar(vista()!!)
        advanceUntilIdle()
        assertNull(vista())
        assertEquals("sigue en la libreta: la caja la sigue intentando", listOf("A"), store.pendientes.value.map { it.orderNumber })

        // Mismo folio, otro tiempo de la misma mesa: no es la que se escondió.
        val otra = noSalio("A", tipo = "Mesa 5 · Postres")
        store.guardar(otra)
        advanceUntilIdle()
        assertEquals(otra, vista())
    }

    @Test
    fun `Ya la cante tacha la que se pinto aunque haya llegado otra`() = runTest {
        store.guardar(noSalio("A"))
        advanceUntilIdle()
        val pintada = vista()!!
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
        assertNull("ya salió", vista())
    }

    @Test
    fun `dos rondas que no salieron - la segunda no le quita el lugar a la primera, y resolver una ensena la otra`() = runTest {
        val a = noSalio("A")
        val b = noSalio("B")
        store.guardar(a)
        advanceUntilIdle()
        store.guardar(b)
        advanceUntilIdle()
        assertEquals("el mesero está leyendo la A", listOf(a, b), vm.avisos.value)

        vm.ocultar(vista()!!) // siempre la pintada: la libreta la reconoce por su llave
        advanceUntilIdle()
        assertEquals("nadie ha visto la B", listOf(b), vm.avisos.value)
        vm.yaLaCante(vista()!!)
        advanceUntilIdle()
        assertTrue(vm.avisos.value.isEmpty())
        assertEquals("esconder no resolvió la A", listOf("A"), store.pendientes.value.map { it.orderNumber })
    }

    @Test
    fun `la que estaba enfrente se va sola - se avisa solo si queda otra, y se olvida al minuto`() = runTest {
        val a = noSalio("A"); val b = noSalio("B"); val c = noSalio("C")
        store.guardar(a); store.guardar(b)
        runCurrent()
        vm.seEnseno(vista()!!)
        assertNull("sigue ahí", vm.laQueSeFue(vm.avisos.value))

        store.soltarSi(a.trabajo!!)
        runCurrent()
        assertEquals(a, vm.laQueSeFue(vm.avisos.value))
        vm.verLaQueFalta()
        assertNull(vm.laQueSeFue(vm.avisos.value))

        vm.seEnseno(vista()!!)
        store.soltarSi(b.trabajo!!)
        runCurrent()
        assertNull("ya no falta ninguna", vm.laQueSeFue(vm.avisos.value))
        store.guardar(c)
        runCurrent()
        assertEquals("falló otra en ese mismo minuto", b, vm.laQueSeFue(vm.avisos.value))

        store.soltarSi(c.trabajo!!)
        advanceUntilIdle() // pasa el minuto
        store.guardar(noSalio("D"))
        runCurrent()
        assertNull("con una nueva, mucho después, sale como siempre", vm.laQueSeFue(vm.avisos.value))
    }

    @Test
    fun `cantarla o esconderla uno mismo no avisa que se fue`() = runTest {
        listOf("A", "B", "C").forEach { store.guardar(noSalio(it)) }
        runCurrent()
        vm.seEnseno(vista()!!)
        vm.yaLaCante(vista()!!)
        runCurrent()
        assertNull(vm.laQueSeFue(vm.avisos.value))
        vm.seEnseno(vista()!!)
        vm.ocultar(vista()!!)
        runCurrent()
        assertNull(vm.laQueSeFue(vm.avisos.value))
        assertEquals("C", vista()!!.orderNumber)
    }

    @Test
    fun `dice lo que trae la comanda, con sus cambios y completo`() {
        fun con(vararg lineas: ConsolidatedLine) = noSalio("A").let { it.copy(trabajo = it.trabajo!!.copy(planes = listOf(TicketPlan("cocina", false, lineas.toList())))) }
        fun linea(nombre: String, n: Int = 1, cambios: List<String> = emptyList(), nota: String? = null) = ConsolidatedLine(nombre, n, cambios, nota, listOf(nombre))
        assertEquals("2× Taco Sin cebolla bien dorado, 1× Agua", loQueTrae(con(linea("Taco", 2, listOf("Sin cebolla"), "bien dorado"), linea("Agua"))))
        assertEquals("1× A, 1× B, 1× C, 1× D, 1× E, 1× F", loQueTrae(con(*listOf("A", "B", "C", "D", "E", "F").map { linea(it) }.toTypedArray())))
        assertNull(loQueTrae(con()))
    }
}
