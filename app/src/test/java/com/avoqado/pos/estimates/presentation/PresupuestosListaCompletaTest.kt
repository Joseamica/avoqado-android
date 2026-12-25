package com.avoqado.pos.estimates.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.FalloDeLectura
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.estimates.data.EstimatesRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** hz:0ee8cafa:D4: sólo se veían los más recientes, nada lo decía, y «Buscar» sólo miraba en ésos. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1280dp-h800dp-land")
class PresupuestosListaCompletaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Lo que hay en el SERVIDOR, del más nuevo al más viejo. */
    @Volatile private var folios = (120 downTo 1).toList()
    @Volatile private var conRed = true
    @Volatile private var sePierdeLaRespuesta = false
    @Volatile private var codigo = 200

    /** Antes de contestar: (página, texto). */
    @Volatile private var alPedir: (Int, String) -> Unit = { _, _ -> }

    private fun renglon(n: Int) =
        """{"id":"e$n","number":"EST-%03d","customerName":"Cliente $n","status":"DRAFT","total":${n * 10},"createdAt":"2026-01-01T00:%02d:%02d.000Z"}"""
            .format(n, n / 60, n % 60)

    private val cliente = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        if (chain.request().method == "POST") {
            if (sePierdeLaRespuesta) throw java.io.IOException("se perdió la respuesta")
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(201).message("-")
                .body("""{"success":true,"data":{"id":"nuevo"}}""".toResponseBody("application/json".toMediaType())).build()
        }
        val pagina = url.queryParameter("page")!!.toInt()
        val porPagina = url.queryParameter("pageSize")!!.toInt().coerceAtMost(50)
        val texto = url.queryParameter("search").orEmpty()
        val todos = folios.filter { renglon(it).contains(texto, ignoreCase = true) }
        alPedir(pagina, texto)
        if (!conRed) throw UnknownHostException("api.avoqado.io")
        val cuerpo = """{"success":true,"estimates":[${todos.drop((pagina - 1) * porPagina).take(porPagina).joinToString { renglon(it) }}],""" +
            """"pagination":{"page":$pagina,"pageSize":$porPagina,"total":${todos.size},"totalPages":${(todos.size + porPagina - 1) / porPagina}}}"""
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(codigo).message("-")
            .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private val sesion = MutableStateFlow(0L)
    private val storage = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns "venue-1"
        every { generacion } answers { sesion.value }
        every { generacionDeSesion } returns sesion
    }
    private val repo = EstimatesRepository(storage, cliente)
    private fun ids() = repo.lista.value.estimates.map { it.id }

    private fun hay(texto: String) = rule.onAllNodesWithText(texto, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun espera(texto: String) = hasta { hay(texto) }

    /** Adelanta el reloj de Android en cada vuelta: «Buscar» espera 400 ms a que se deje de teclear, y Robolectric no lo mueve. */
    private fun hasta(condicion: () -> Boolean) = rule.waitUntil(5_000) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(200))
        rule.waitForIdle() // sin esto, lo que contestó el SERVIDOR no llega a la pantalla
        condicion()
    }
    private fun abrir(tableta: Boolean, vm: EstimatesViewModel = EstimatesViewModel(repo, storage)) {
        rule.setContent { AvoqadoTheme { EstimatesScreen(isTablet = tableta, onDismiss = {}, viewModel = vm) } }
        espera("120 presupuestos")
    }
    private fun teclea(texto: String) = rule.onNode(hasSetTextAction()).performTextInput(texto)
    private fun bajaHasta(texto: String) {
        repeat(6) {
            if (hay(texto)) return
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Cliente ${120 - ids().size + 1}"))
            rule.waitForIdle()
            Thread.sleep(150)
        }
        espera(texto)
    }

    // En la pantalla

    @Test fun `tableta al bajar se llega hasta el mas viejo`() { abrir(tableta = true); bajaHasta("EST-001") }
    @Test fun `telefono al bajar se llega hasta el mas viejo`() { abrir(tableta = false); bajaHasta("EST-001") }

    @Test fun `llegar al final pide una pagina, no todas en cadena`() {
        abrir(tableta = true)
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(50)
        hasta { ids().size > 50 }
        repeat(5) { rule.waitForIdle(); Thread.sleep(100) }
        assertEquals(100, ids().size)
    }

    @Test fun `buscar encuentra uno que no se ha cargado, por el folio como se ve`() {
        abrir(tableta = true)
        teclea("EST-007 ")
        espera("Cliente 7")
        espera("1 encontrado")
        rule.onNodeWithContentDescription("Limpiar").performClick()
        espera("120 presupuestos")
    }

    private fun bajaAlRenglon(n: Int) = rule.onNode(hasScrollToIndexAction()).performScrollToIndex(n)

    @Test fun `a media lista, buscar y limpiar empiezan desde arriba`() {
        abrir(tableta = true)
        bajaAlRenglon(30)
        assertFalse(hay("Cliente 120"))
        teclea("Cliente")
        espera("120 encontrados")
        espera("Cliente 120")
        bajaAlRenglon(30)
        rule.onNodeWithContentDescription("Limpiar").performClick()
        espera("Cliente 120")
    }

    @Test fun `el recien creado se ve, y uno de otro aparato no mueve a quien va a media lista`() {
        val vm = EstimatesViewModel(repo, storage)
        abrir(tableta = true, vm)
        bajaAlRenglon(30)
        folios = (121 downTo 1).toList()
        vm.refresh()
        espera("121 presupuestos")
        assertFalse(hay("Cliente 121"))
        folios = (122 downTo 1).toList()
        vm.createEstimate(items = listOf(EstimatesViewModel.EstimateItemInput("Silla", unitPrice = 900.0)))
        espera("Cliente 122")

        bajaAlRenglon(30)
        folios = (123 downTo 1).toList()
        sePierdeLaRespuesta = true
        vm.createEstimate(items = listOf(EstimatesViewModel.EstimateItemInput("Silla", unitPrice = 900.0)))
        espera("Entendido")
        vm.cerrarFalloAlCrear()
        espera("Cliente 123")
    }

    @Test fun `sin red busca en lo que tiene y lo dice, y al volver la red encuentra`() {
        abrir(tableta = true)
        conRed = false
        teclea("EST-007")
        espera("Sin conexión: sólo se buscó en los 50 que ya están en este aparato.")
        assertTrue(hay("No se pudo buscar en todos"))
        assertFalse(hay("No se encontraron presupuestos"))
        conRed = true
        rule.onNodeWithText("Reintentar").performClick()
        espera("Cliente 7")
    }

    @Test fun `no dice que no se encontraron mientras pregunta`() {
        abrir(tableta = false)
        val suelta = CountDownLatch(1)
        alPedir = { _, texto -> if (texto.isNotEmpty()) suelta.await(5, TimeUnit.SECONDS) }
        teclea("nadie")
        espera("Buscando en todos…")
        assertFalse(hay("No se encontraron"))
        suelta.countDown()
        espera("No se encontraron presupuestos")
    }

    @Test fun `si falla la pagina que sigue se dice y se puede reintentar`() {
        abrir(tableta = true)
        conRed = false
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(50)
        espera("No se pudieron cargar más presupuestos")
        assertEquals(50, ids().size)
        conRed = true
        rule.onNodeWithText("Reintentar").performClick()
        hasta { ids().size >= 100 }
    }

    // Lo que llega tarde

    @Test fun `uno nuevo a media lista no se repite ni esconde a otro`() = runBlocking {
        repo.fetchEstimates()
        folios = (121 downTo 1).toList()
        repo.cargarMas(""); repo.cargarMas("")
        assertEquals((120 downTo 1).map { "e$it" }, ids())
        assertEquals(121, repo.lista.value.total)
        assertFalse(repo.lista.value.hayMas)
    }

    @Test fun `una pagina que llega despues de releer la lista no se pega`() = runBlocking {
        repo.fetchEstimates()
        val antes = repo.lista.value.lectura
        alPedir = { pagina, _ -> if (pagina == 2) { alPedir = { _, _ -> }; folios = (170 downTo 1).toList(); runBlocking { repo.fetchEstimates() } } }
        repo.cargarMas("")
        assertEquals((170 downTo 121).map { "e$it" }, ids())
        assertTrue("la pantalla sabe que tiene que pedir la página otra vez", repo.lista.value.lectura > antes)
        assertFalse(repo.lista.value.cargandoMas)
        repo.cargarMas("")
        assertEquals((170 downTo 71).map { "e$it" }, ids())
    }

    @Test fun `una pagina o una busqueda de quien salio no se le ensena a quien entra`() = runBlocking {
        repo.fetchEstimates()
        alPedir = { _, _ -> sesion.value++; repo.vaciarSiCambioLaSesion() }
        repo.cargarMas("")
        assertTrue(ids().isEmpty())
        repo.buscar("Cliente")
        assertTrue(repo.busqueda.value.estimates.isEmpty())
    }

    @Test fun `al preguntar otra vez lo mismo no dice que no esta hasta que le contestan`() = runBlocking {
        fun vista() = vistaDePresupuestos(repo.lista.value, repo.busqueda.value, "nadie")
        repo.buscar("nadie")
        assertNull("ya se buscó en todos y no está", vista().resumen)
        val suelta = CountDownLatch(1)
        val pidiendo = CountDownLatch(1)
        alPedir = { _, _ -> pidiendo.countDown(); suelta.await(5, TimeUnit.SECONDS) }
        conRed = false
        val otraVez = async(Dispatchers.IO) { repo.buscar("nadie") }
        pidiendo.await(5, TimeUnit.SECONDS)
        assertTrue(vista().buscando)
        assertEquals("Buscando en todos…", vista().resumen)
        suelta.countDown(); otraVez.await()
        assertEquals("Sin conexión: no se pudo buscar.", vista().resumen)
    }

    @Test fun `la respuesta de lo que ya no se busca no se publica`() = runBlocking {
        val suelta = CountDownLatch(1)
        alPedir = { _, texto -> if (texto == "EST-007") suelta.await(5, TimeUnit.SECONDS) }
        val vieja = async(Dispatchers.IO) { repo.buscar("EST-007") }
        while (repo.busqueda.value.texto != "EST-007") Thread.sleep(5)
        repo.buscar("EST-009")
        suelta.countDown(); vieja.await()
        assertEquals(listOf("e9"), repo.busqueda.value.estimates.map { it.id })
    }

    @Test fun `salir de la pantalla a media carga no la deja cargando para siempre`() = runBlocking {
        repo.fetchEstimates()
        val suelta = CountDownLatch(1)
        alPedir = { _, _ -> suelta.await(5, TimeUnit.SECONDS) }
        val carga = async(Dispatchers.IO, CoroutineStart.DEFAULT) { repo.cargarMas("") }
        while (!repo.lista.value.cargandoMas) Thread.sleep(5)
        carga.cancel(); suelta.countDown(); carga.join()
        assertFalse(repo.lista.value.cargandoMas)
        alPedir = { _, _ -> }
        repo.cargarMas("")
        assertEquals(100, ids().size)
    }

    // Qué se dice

    @Test fun `un importe que el SERVIDOR viejo no sabe buscar sale de lo que ya esta en el aparato`() = runBlocking {
        repo.fetchEstimates()
        repo.buscar("$1,200.00")
        val vista = vistaDePresupuestos(repo.lista.value, repo.busqueda.value, "$1,200.00")
        assertEquals(listOf("e120"), vista.estimates.map { it.id })
        assertEquals("1 encontrado", vista.resumen)
    }

    @Test fun `el resumen dice cuantos hay y hasta donde se busco`() = runBlocking {
        fun resumen(texto: String) = vistaDePresupuestos(repo.lista.value, repo.busqueda.value, texto).resumen
        assertNull("todavía no se sabe", resumen(""))
        codigo = 500
        repo.buscar("Cliente")
        assertEquals("El servidor no respondió bien: no se pudo buscar.", resumen("Cliente"))
        assertEquals(FalloDeLectura.SERVIDOR, repo.busqueda.value.fallo)
        codigo = 200
        repo.fetchEstimates()
        assertEquals("120 presupuestos", resumen("  "))
        repo.buscar("Cliente")
        assertEquals("aunque sólo hayan llegado 50", "120 encontrados", resumen(" Cliente "))
        repo.cargarMas("Cliente"); repo.cargarMas("Cliente")
        assertEquals("120 encontrados", resumen("Cliente"))
        folios = (1200 downTo 1).toList()
        repo.fetchEstimates()
        assertEquals("1,200 presupuestos", resumen(""))
    }
}
