package com.avoqado.pos.printing.presentation

import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.printing.data.AlmacenDeTexto
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.data.model.MARCA_SIN_CANTIDAD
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
    private val dispatcher = mockk<ComandaDispatcher> {
        coEvery { refrescarConfig(any()) } just Runs
        coEvery { canceladasDe(any()) } returns emptySet()
    }
    /** Al primer uso, no al construir la prueba: `viewModelScope` necesita el Main que pone la regla. */
    private val vm by lazy { AvisoDeComandaViewModel(store, ReplayDeComandasPendientes(store, dispatcher)).avisosDeComanda.also { it.reloj = { hora } } }
    private var hora = 10_000L

    /** Se pinta y el mesero la lee. */
    private fun ensenar() { vm.seEnseno(vista()!!); hora += 1_000 }

    /** La que se pinta. */
    private fun vista() = vm.laQueSeVe(vm.avisos.value)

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
        coEvery { dispatcher.reintentar(any(), any(), any(), any(), any(), any()) } coAnswers { impresora.await() }
        store.guardar(noSalio("A"))
        advanceUntilIdle()

        vm.volverAImprimir()
        vm.volverAImprimir()
        advanceUntilIdle()
        assertTrue(vm.reintentando.value)
        impresora.complete(EstadoDeComanda.Salio)
        advanceUntilIdle()

        coVerify(exactly = 1) { dispatcher.reintentar(any(), any(), any(), any(), any(), any()) }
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
        ensenar()
        assertNull("sigue ahí", vm.laQueSeFue(vm.avisos.value))

        store.soltarSi(a.trabajo!!)
        runCurrent()
        assertEquals(a, vm.laQueSeFue(vm.avisos.value))
        vm.verLaQueFalta()
        assertNull(vm.laQueSeFue(vm.avisos.value))

        ensenar()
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

    /** hz:4268d38a:D2 (Codex r1 #4): se quitó por vencida (8 h), no porque saliera: eso sí se dice antes de enseñar la otra. */
    @Test
    fun `volver a imprimir una que ya vencio no la da por salida`() = runTest {
        coEvery { dispatcher.reintentar(any(), any(), any(), any(), any(), any()) } returns EstadoDeComanda.Salio
        store.guardar(noSalio("A"), ahora = System.currentTimeMillis() - 9 * 60 * 60 * 1000L)
        advanceUntilIdle()
        ensenar()
        store.guardar(noSalio("B")) // ésta sí sale, en la misma pasada (Codex r2 #3)
        runCurrent()

        vm.volverAImprimir()
        runCurrent()
        assertTrue(store.pendientes.value.isEmpty())
        store.guardar(noSalio("C"))
        runCurrent()
        assertEquals("A", vm.laQueSeFue(vm.avisos.value)?.orderNumber)
    }

    /**
     * hz:4268d38a:D2 (Codex r1 #2): la estación sin impresora no deja nada que reimprimir y su aviso es su único rastro. Cambiar de persona
     * rehace la pantalla: la nueva todavía lo enseña, hasta que alguien lo canta.
     */
    @Test
    fun `el aviso que no se puede reimprimir sobrevive a que la pantalla se rehaga`() = runTest {
        store.cargar("v1")
        val sinImpresora = EstadoDeComanda.NoSalio(listOf("Barra"), "sin impresora", "C")
        store.avisarSinTrabajo(sinImpresora, "v1")
        store.avisarSinTrabajo(sinImpresora, "v1") // el mismo otra vez: no hay dos que cantar
        advanceUntilIdle()
        assertEquals(sinImpresora, vista())

        val rehecha = AvisoDeComandaViewModel(store, ReplayDeComandasPendientes(store, dispatcher)).avisosDeComanda.also { it.reloj = { hora } }
        advanceUntilIdle()
        assertEquals(listOf(sinImpresora), rehecha.avisos.value)

        store.cargar("v2") // en otra sucursal no se enseña; al regresar, ahí sigue
        store.avisarSinTrabajo(sinImpresora.copy(orderNumber = "D"), "v1") // ni la de una venta de v1 que falló ya con v2 cargada (r2 #1)
        advanceUntilIdle()
        assertTrue(rehecha.avisos.value.isEmpty())
        store.cargar("v1")
        advanceUntilIdle()
        assertEquals(listOf("C", "D"), rehecha.avisos.value.map { it.orderNumber })
        rehecha.avisos.value.forEach { rehecha.yaLaCante(it); hora += 1_000 }
        advanceUntilIdle()
        assertTrue(store.pendientes.value.isEmpty())
    }

    /** hz:4268d38a:D2, visto en la SAMSUNG: la mandó ella y la vio irse; si otra venta falla después, no hay nada que explicarle. */
    @Test
    fun `la que uno mismo volvio a imprimir y salio no avisa que se fue`() = runTest {
        coEvery { dispatcher.reintentar(any(), any(), any(), any(), any(), any()) } returns EstadoDeComanda.Salio
        store.guardar(noSalio("A"))
        advanceUntilIdle()
        ensenar()

        vm.volverAImprimir()
        runCurrent() // sin dejar pasar el minuto del olvido
        assertTrue(store.pendientes.value.isEmpty())

        store.guardar(noSalio("B"))
        runCurrent()
        assertNull("avisó de una que ella misma imprimió", vm.laQueSeFue(vm.avisos.value))
        assertEquals("B", vista()!!.orderNumber)
    }

    /** Codex r6 #1: la marcha se apunta antes de imprimirse y entra a la lista en su lugar, delante de la ronda que falló después. */
    @Test
    fun `un marchar que seguia intentando no le quita el lugar a la que esta leyendo`() = runTest {
        val marcha = noSalio("M").let { it.copy(trabajo = it.trabajo!!.copy(marcha = "Plato fuerte")) }
        store.apartar(marcha.trabajo!!)
        val ronda = noSalio("R")
        store.guardar(ronda)
        runCurrent()
        ensenar()

        store.reemplazar(marcha.trabajo!!, marcha) // por fin se rindió
        runCurrent()
        assertEquals(listOf("M", "R"), vm.avisos.value.map { it.orderNumber })
        assertEquals("sigue viendo la que iba a cantar", "R", vista()!!.orderNumber)
        assertNull(vm.laQueSeFue(vm.avisos.value))

        vm.yaLaCante(vista()!!)
        runCurrent()
        assertEquals(listOf("M"), store.pendientes.value.map { it.orderNumber })
        assertEquals("M", vista()!!.orderNumber)
    }

    @Test
    fun `un doble toque resuelve una sola, tambien al tocar afuera`() = runTest {
        listOf("A", "B", "C").forEach { store.guardar(noSalio(it)) }
        runCurrent()
        ensenar()
        vm.yaLaCante(vista()!!)
        runCurrent()
        vm.seEnseno(vista()!!) // la B, en el mismo lugar
        hora += 150
        vm.yaLaCante(vista()!!)
        vm.ocultar(vista()!!)
        runCurrent()
        assertEquals(listOf("B", "C"), vm.avisos.value.map { it.orderNumber })
        vm.seEnseno(vista()!!) // se vuelve a pintar (llegó otra): el reloj no empieza de cero
        hora += 400
        vm.yaLaCante(vista()!!)
        runCurrent()
        assertEquals(listOf("C"), vm.avisos.value.map { it.orderNumber })
    }

    @Test
    fun `cantarla o esconderla uno mismo no avisa que se fue`() = runTest {
        listOf("A", "B", "C").forEach { store.guardar(noSalio(it)) }
        runCurrent()
        ensenar()
        vm.yaLaCante(vista()!!)
        runCurrent()
        assertNull(vm.laQueSeFue(vm.avisos.value))
        ensenar()
        vm.ocultar(vista()!!)
        runCurrent()
        assertNull(vm.laQueSeFue(vm.avisos.value))
        assertEquals("C", vista()!!.orderNumber)
        // Un cuadro que todavía pinta la recién cantada no la deja como «se fue».
        ensenar()
        val c = vista()!!
        store.guardar(noSalio("D"))
        vm.yaLaCante(c)
        vm.seEnseno(c)
        runCurrent()
        assertNull(vm.laQueSeFue(vm.avisos.value))
    }

    @Test
    fun `dice lo que trae la comanda, con sus cambios y completo`() {
        fun con(vararg lineas: ConsolidatedLine) = noSalio("A").let { it.copy(trabajo = it.trabajo!!.copy(planes = listOf(TicketPlan("cocina", false, lineas.toList())))) }
        fun linea(nombre: String, n: Int = 1, cambios: List<String> = emptyList(), nota: String? = null) = ConsolidatedLine(nombre, n, cambios, nota, listOf(nombre))
        assertEquals("2× Taco Sin cebolla bien dorado, 1× Agua", loQueTrae(con(linea("Taco", 2, listOf("Sin cebolla"), "bien dorado"), linea("Agua"))))
        assertEquals("1× A, 1× B, 1× C, 1× D, 1× E, 1× F", loQueTrae(con(*listOf("A", "B", "C", "D", "E", "F").map { linea(it) }.toTypedArray())))
        assertNull(loQueTrae(con()))
        // Dos renglones de la hoja que se leen igual (uno lo trae de modificador y otro de nota) son dos tacos, no uno (Codex r6 #2).
        val deModificador = ConsolidatedLine("Taco", 1, listOf("Sin cebolla"), null, listOf("i1"))
        val deNota = ConsolidatedLine("Taco", 1, emptyList(), "Sin cebolla", listOf("i2"))
        assertEquals("1× Taco Sin cebolla, 1× Taco Sin cebolla", loQueTrae(con(deModificador, deNota)))
        // El mismo renglón en dos estaciones sí es uno.
        val dosEstaciones = noSalio("A").let { it.copy(trabajo = it.trabajo!!.copy(planes = listOf("cocina", "barra").map { e -> TicketPlan(e, false, listOf(deNota)) })) }
        assertEquals("1× Taco Sin cebolla", loQueTrae(dosEstaciones))
        // Barra no tiene impresora: sus productos no vienen en la hoja, y la lista no se puede leer como completa (Codex r7 #2).
        val faltaBarra = con(deNota).let { it.copy(trabajo = it.trabajo!!.copy(saltadas = listOf("Barra", "Barra"))) }
        assertEquals("1× Taco Sin cebolla\nFalta también lo de: Barra", loQueTrae(faltaBarra))
    }

    /** hz:15ec4b14:D25, visto en la tablet: la hoja de «CAMBIÓ LA NOTA» no es un platillo, y su aviso decía «1× solo sin lacteos». */
    @Test
    fun `una nota que no salió se lee sin cantidad`() {
        val nota = ConsolidatedLine(MARCA_SIN_CANTIDAD + "Alergia a la nuez", 1, emptyList(), null, listOf("nota:o1"))
        val aviso = noSalio("A").let { it.copy(trabajo = it.trabajo!!.copy(planes = listOf(TicketPlan("cocina", false, listOf(nota))))) }
        assertEquals("Alergia a la nuez", loQueTrae(aviso))
    }
}
