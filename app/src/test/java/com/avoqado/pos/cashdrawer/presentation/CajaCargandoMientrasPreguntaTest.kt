package com.avoqado.pos.cashdrawer.presentation

import android.os.Handler
import android.os.Looper
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:ddb06eb6:D3 (visto en la D3, 27-dic, con 3 s por respuesta): la caja la abrió otro aparato y éste todavía no la conoce. Mientras el
 * SERVIDOR contestaba, y luego mientras mandaba el historial, Más › Caja decía «No hay caja abierta» y ofrecía abrir otra.
 * Cada visita espera SU respuesta: ni el historial ni la espera de la visita anterior la terminan (Codex r1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class CajaCargandoMientrasPreguntaTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Una petición que ya salió. No contesta hasta que la prueba lo diga; `null` = se corta la conexión. */
    private class Pedido(val ruta: String) { val respuesta = CompletableFuture<String?>() }

    private val pedidos = CopyOnWriteArrayList<Pedido>()
    private val cajas get() = pedidos.filter { it.ruta.endsWith("/current") }
    private val historiales get() = pedidos.filter { it.ruta.endsWith("/history") }
    @Volatile private var termino = false

    private val red = MutableStateFlow(true)
    @Volatile private var fallaLaLectura = false
    @Volatile private var lecturaAtorada: CompletableDeferred<Unit>? = null
    private val guardaLaCaja = CompletableDeferred<Unit>()
    private val dao = object : FakeCashDrawerDao() {
        override suspend fun getOpenSession(venueId: String, cajaId: String?): CashDrawerSessionEntity? {
            if (fallaLaLectura) throw IllegalStateException("no se pudo leer lo guardado")
            lecturaAtorada?.await()
            return super.getOpenSession(venueId, cajaId)
        }

        override suspend fun insertSession(session: CashDrawerSessionEntity) {
            if (session.deviceName != DEL_SERVIDOR) guardaLaCaja.await()
            super.insertSession(session)
        }
    }

    private val almacen by lazy { cashDrawerSecureStorageConCola() }
    private val repo by lazy {
        val cliente = mockk<OkHttpClient> {
            every { newCall(any()) } answers {
                val peticion = firstArg<Request>()
                llamadaFalsa().also { call ->
                    every { call.execute() } answers {
                        if (!red.value || termino) throw IOException("sin red")
                        val cuerpo = Pedido(peticion.url.encodedPath).also { pedidos += it }.respuesta.get(30, TimeUnit.SECONDS)
                            ?: throw IOException("se cortó")
                        Response.Builder().request(peticion).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
                    }
                }
            }
        }
        cashDrawerRepo(dao = dao, client = cliente, secureStorage = almacen)
    }

    private val vm by lazy { ventana() }

    /** Un ViewModel por ventana de la app; lo guardado y las preguntas al SERVIDOR son de las dos. */
    private fun ventana() =
        CashDrawerViewModel(
            repository = repo,
            printerService = mockk(relaxed = true),
            roleManager = mockk<RoleManager>(relaxed = true) { every { puedeOperarCajon } returns true },
            tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk<ConnectivityMonitor>(relaxed = true) {
                every { isOnline() } answers { red.value }
                every { isConnected } returns red
                every { isServerReachable } returns MutableStateFlow(true)
            },
            permissionOverrideRepository = mockk(relaxed = true),
            comprobantes = mockk(relaxed = true),
            secureStorage = almacen,
        ).also { it.dondeEspera = porElHiloPrincipal }

    /** Con el reloj de verdad, pero de regreso siempre por el hilo de la pantalla (hz:29f1cd57:D1). */
    private val porElHiloPrincipal by lazy {
        val principal = Handler(Looper.getMainLooper())
        object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { principal.post(block) }
        }
    }

    @After
    fun soltar() {
        termino = true
        guardaLaCaja.complete(Unit)
        lecturaAtorada?.complete(Unit)
        // Lo que quedó en camino termina aquí, no en la prueba que sigue. Su hilo principal es éste: hay que hacerlo avanzar.
        hasta("termine lo que quedó en camino") {
            pedidos.forEach { it.respuesta.complete(null) }
            vm.viewModelScope.coroutineContext.job.children.none()
        }
    }

    private fun hasta(que: String, tope: Long = 10_000, listo: () -> Boolean) = rule.waitUntil(que, tope) { rule.waitForIdle(); listo() }
    private fun cuantos(texto: String) = rule.onAllNodes(hasText(texto)).fetchSemanticsNodes().size
    private fun ofreceAbrir() = cuantos("No hay caja abierta") > 0 && cuantos("Abrir caja") > 0
    private fun diceCargando(cuando: String) {
        rule.waitForIdle()
        assertEquals("$cuando: todavía no se sabe si hay caja", 0, cuantos("No hay caja abierta"))
        assertEquals("$cuando: se podría abrir otra", 0, cuantos("Abrir caja"))
        assertEquals(cuando, 1, cuantos("Cargando la caja…"))
    }

    // MARK: - Entrar y salir de verdad: la pantalla se desmonta y nace otra

    private var enCaja by mutableStateOf(false)
    private var enCierreDelDia by mutableStateOf(false)
    /** Al cambiar de sucursal la navegación se rehace y «Caja» nace con otro ViewModel. */
    private var enPantalla by mutableStateOf<CashDrawerViewModel?>(null)

    /** [pestana]: como la barra de la app, que guarda lo de la pestaña que se deja; sin ella, como «Regresar» y volver a tocar «Caja». */
    private fun app(pestana: Boolean = false) {
        vm
        rule.setContent {
            val pestanas = rememberSaveableStateHolder()
            AvoqadoTheme {
                if (enCierreDelDia) {
                    EndOfDayScreen(onDismiss = {}, viewModel = enPantalla ?: vm)
                } else if (enCaja && pestana) {
                    pestanas.SaveableStateProvider("mas") { CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = enPantalla ?: vm) }
                } else if (enCaja) {
                    CashDrawerScreen(isTablet = true, onDismiss = {}, viewModel = enPantalla ?: vm)
                }
            }
        }
    }

    private fun entra() = rule.runOnIdle { enCaja = true }.also { rule.waitForIdle() }
    /** Con lo que tarda una persona en volver: lo preguntado en el último cuarto de segundo todavía vale para quien entra. */
    private fun sale() = rule.runOnIdle { enCaja = false }.also { pasan(MARGEN_AL_ENTRAR_MS + 100) }
    private fun pasan(ms: Long) { Thread.sleep(ms); rule.waitForIdle() }

    /** Lo que tarda en ofrecer abrir, con el reloj de verdad, desde que se llama. */
    private fun tardaEnOfrecerAbrir(): Long {
        val desde = System.nanoTime()
        hasta("ofrezca abrir la caja") { ofreceAbrir() }
        return (System.nanoTime() - desde) / 1_000_000
    }

    private fun assertCincoSegundos(ms: Long) = assertTrue("fueron $ms ms", ms in 4_500..7_400)

    /** Entra con el reloj detenido y para en el primer cuadro que enseña «Caja». */
    private fun primerCuadro(revisa: () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { enCaja = true }
        repeat(10) { if (cuantos("Caja actual") == 0) rule.mainClock.advanceTimeByFrame() }
        assertTrue("nunca se vio la pantalla", cuantos("Caja actual") > 0)
        revisa()
        rule.mainClock.autoAdvance = true
    }

    private fun sinCaja(pedido: Pedido) = pedido.respuesta.complete("""{"success":true,"data":null}""")
    private fun conCaja(pedido: Pedido) = pedido.respuesta.complete(sesionJson("srv-1", startingAmount = 500.00))

    // MARK: - Una visita

    @Test
    fun `mientras el SERVIDOR contesta dice Cargando y la caja sale sin esperar al historial ni al tope`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() && vm.cajaLeida.value }
        diceCargando("al entrar")
        conCaja(cajas[0])
        hasta("salga la caja de otro aparato", tope = 2_000) { cuantos("Caja abierta") > 0 }
        assertTrue("el historial no había contestado", historiales.none { it.respuesta.isDone })
        assertEquals(0, cuantos("Cargando la caja…"))
    }

    @Test
    fun `si el SERVIDOR dice que no hay caja se ofrece abrirla sin esperar al historial ni al tope`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() && vm.cajaLeida.value }
        diceCargando("al entrar")
        sinCaja(cajas[0])
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
        assertTrue("el historial no había contestado", historiales.none { it.respuesta.isDone })
    }

    @Test
    fun `si se corta la conexion se ofrece abrirla sin esperar al tope`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() && vm.cajaLeida.value }
        cajas[0].respuesta.complete(null)
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
    }

    @Test
    fun `si el SERVIDOR no contesta la espera es de 5 segundos`() {
        app()
        entra()
        assertCincoSegundos(tardaEnOfrecerAbrir())
        assertTrue("el SERVIDOR seguía sin contestar", cajas.none { it.respuesta.isDone })
    }

    /** Codex r1 #2. */
    @Test
    fun `si contesta despues del tope la caja sale en ese momento sin esperar al historial`() {
        app()
        entra()
        tardaEnOfrecerAbrir()
        pasan(2_000) // que también haya vencido lo que empezó el ViewModel al nacer: aquí ya nadie está esperando
        conCaja(cajas[0])
        hasta("salga la caja que contestó tarde", tope = 2_000) { cuantos("Caja abierta") > 0 }
        assertTrue("el historial no había contestado", historiales.none { it.respuesta.isDone })
    }

    @Test
    fun `sin conexion no se queda cargando`() {
        red.value = false
        app()
        entra()
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
        assertEquals(0, cuantos("Cargando la caja…"))
    }

    @Test
    fun `girar no corta la espera ni la empieza otra vez`() {
        val desde = System.nanoTime()
        rule.caja(vm)
        pasan(2_500)
        rule.girar(vm)
        diceCargando("al girar")
        tardaEnOfrecerAbrir()
        assertCincoSegundos((System.nanoTime() - desde) / 1_000_000)
    }

    /** Codex r2 #6: ya se sabía que no hay caja; girar pregunta otra vez, pero no quita «Abrir caja». */
    @Test
    fun `girar cuando ya se ofrece abrir no vuelve a Cargando`() {
        rule.caja(vm)
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        // Conteste lo que pregunte, hasta que ya no haya nada en camino.
        hasta("acabe de preguntar") { cajas.forEach(::sinCaja); historiales.forEach { it.respuesta.complete(null) }; ofreceAbrir() && vm.puedePonerseAlDia() }
        val antes = cajas.size
        rule.girar(vm)
        hasta("pregunte otra vez") { cajas.size > antes }
        assertTrue("se quitó «Abrir caja»", ofreceAbrir())
        assertEquals(0, cuantos("Cargando la caja…"))
    }

    /** Codex r2 #4: la petición sigue en camino, pero el aparato ya sabe que no hay red. */
    @Test
    fun `si se va la red a media espera se ofrece abrirla sin esperar al tope`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() && vm.cajaLeida.value }
        diceCargando("con red")
        red.value = false
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
        assertTrue("la petición seguía en camino", cajas.none { it.respuesta.isDone })
    }

    /** hz:8095744c:D10: el envío sigue en camino y hay internet: se dice que falta confirmar, no que no hay conexión. */
    @Test
    fun `una apertura que tarda en llegar sale Por sincronizar y se quita al confirmar`() {
        guardaLaCaja.complete(Unit)
        val cobro = CoroutineScope(Dispatchers.IO).launch { repo.openSession(50_000) }
        hasta("la apertura salga hacia el SERVIDOR") { pedidos.any { it.ruta.endsWith("/open") } }
        app()
        entra()
        fun porSincronizar() = rule.onAllNodes(hasText("Por sincronizar", substring = true)).fetchSemanticsNodes().size
        hasta("salga la caja") { cuantos("Caja abierta") > 0 }
        hasta("diga que falta confirmar") { porSincronizar() == 1 }
        assertEquals(0, rule.onAllNodes(hasText("sin conexión", substring = true, ignoreCase = true)).fetchSemanticsNodes().size)

        pedidos.first { it.ruta.endsWith("/open") }.respuesta.complete(sesionJson("srv-1", cajaCreada = true, startingAmount = 500.00))
        hasta("se quite al confirmar") { cuantos("Caja abierta") > 0 && porSincronizar() == 0 }
        cobro.cancel()
    }

    /** Codex r4 #4: ya se leyó lo guardado y se va la red mientras otra lectura no termina. */
    @Test
    fun `si se va la red no espera a una lectura que no termina`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() && vm.cajaLeida.value }
        pasan(300)
        lecturaAtorada = CompletableDeferred()
        diceCargando("con red")
        red.value = false
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
    }

    /** Codex r5 #3: contestó, se empezó a leer lo guardado, la lectura se atoró y entonces se fue la red. */
    @Test
    fun `si se va la red mientras lee lo guardado tampoco espera`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() && vm.cajaLeida.value }
        pasan(300)
        lecturaAtorada = CompletableDeferred()
        cajas[0].respuesta.complete("esto no es una respuesta")
        hasta("pida el historial") { historiales.isNotEmpty() }
        diceCargando("leyendo lo guardado")
        red.value = false
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
    }

    // MARK: - Dos ventanas de la app (Codex r2 #3): la segunda espera la pregunta de la primera

    @Test
    fun `la caja que le contestaron a otra ventana sale sin esperar al historial`() {
        val otra = ventana()
        hasta("la otra ventana pregunte") { cajas.isNotEmpty() }
        pasan(MARGEN_AL_ENTRAR_MS + 100)
        app()
        entra()
        diceCargando("mientras la otra pregunta")
        conCaja(cajas[0])
        hasta("salga la caja", tope = 2_000) { cuantos("Caja abierta") > 0 }
        assertTrue("el historial no había contestado", historiales.none { it.respuesta.isDone })
        otra.viewModelScope.cancel()
    }

    /** Codex r3 #3. */
    @Test
    fun `la caja que le contestaron tarde a otra ventana tambien sale sin esperar al historial`() {
        val otra = ventana()
        hasta("la otra ventana pregunte") { cajas.isNotEmpty() }
        app()
        entra()
        tardaEnOfrecerAbrir()
        conCaja(cajas[0])
        hasta("salga la caja", tope = 2_000) { cuantos("Caja abierta") > 0 }
        assertTrue("el historial no había contestado", historiales.none { it.respuesta.isDone })
        otra.viewModelScope.cancel()
    }

    @Test
    fun `lo que le contestaron a otra ventana antes de entrar no dice que no hay caja`() {
        val otra = ventana()
        hasta("la otra ventana pregunte") { cajas.isNotEmpty() }
        pasan(MARGEN_AL_ENTRAR_MS + 100)
        app()
        entra()
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() }
        historiales[0].respuesta.complete(null)
        hasta("esta ventana pregunte por su cuenta") { cajas.size > 1 }
        diceCargando("con la respuesta de la otra")
        conCaja(cajas[1])
        hasta("salga la caja que otro abrió", tope = 2_000) { cuantos("Caja abierta") > 0 }
        otra.viewModelScope.cancel()
    }

    /** Codex r5 #2B: a la otra ventana le contestaron que no hay, y se cerró antes de bajar el historial. */
    @Test
    fun `si la otra ventana se cierra a medio historial no espera hasta el tope`() {
        val otra = ventana()
        hasta("la otra ventana pregunte") { cajas.isNotEmpty() }
        pasan(MARGEN_AL_ENTRAR_MS + 100)
        app()
        entra()
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() }
        diceCargando("con la respuesta de la otra")
        otra.viewModelScope.cancel()
        historiales[0].respuesta.complete(null)
        hasta("ofrezca abrir la caja", tope = 2_000) { cajas.drop(1).forEach(::sinCaja); ofreceAbrir() }
    }

    // MARK: - Otra visita

    /** Codex r2 #2, y visto en la SUNMI D3: el primer cuadro de «Caja» decía «No hay caja abierta» (67 ms). Las dos pantallas usan el mismo ViewModel. */
    @Test
    fun `lo que pregunto Cierre del dia no termina la espera de Caja`() {
        app()
        rule.runOnIdle { enCierreDelDia = true }
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() }
        rule.runOnIdle { enCierreDelDia = false }
        pasan(MARGEN_AL_ENTRAR_MS + 100)
        primerCuadro { assertEquals("No hay caja abierta", 0, cuantos("No hay caja abierta")) }
        diceCargando("al entrar a Caja")
        historiales[0].respuesta.complete(null)
        hasta("pregunte otra vez por la caja") { cajas.size > 1 }
        diceCargando("al acabar el historial de Cierre del día")
        conCaja(cajas[1])
        hasta("salga la caja que otro abrió", tope = 2_000) { cuantos("Caja abierta") > 0 }
    }

    /** Codex r4 #2: la pregunta en camino era de otra sucursal; su respuesta no dice nada de ésta. */
    @Test
    fun `la respuesta de otra sucursal no termina la espera`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sale()
        every { almacen.venueId } returns "venue-2"
        val nueva = ventana()
        rule.runOnIdle { enPantalla = nueva }
        entra()
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() }
        diceCargando("con la respuesta de la otra sucursal")
        historiales[0].respuesta.complete(null)
        hasta("pregunte por la de esta sucursal") { cajas.size > 1 }
        diceCargando("mientras pregunta por la suya")
        sinCaja(cajas[1])
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
        nueva.viewModelScope.cancel()
    }

    /** Codex r4 #3: la pregunta de antes falló y ya no se va a repetir: no hay a quién esperar. */
    @Test
    fun `si la pregunta anterior no se entendio no espera hasta el tope`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        cajas[0].respuesta.complete("esto no es una respuesta")
        hasta("pida el historial") { historiales.isNotEmpty() && ofreceAbrir() }
        sale()
        entra()
        historiales[0].respuesta.complete(null)
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
        assertEquals("no preguntó otra vez", 1, cajas.size)
    }

    /** Codex r5 #2A: con el mismo ViewModel, la pregunta de antes era de otra caja, falló y no se repite. */
    @Test
    fun `si ya nadie esta preguntando no espera hasta el tope`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sale()
        every { almacen.venueId } returns "venue-2"
        entra()
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() }
        historiales[0].respuesta.complete(null)
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
        assertEquals("nadie preguntó otra vez", 1, cajas.size)
    }

    /** Codex r1 #1. */
    @Test
    fun `el historial de la visita anterior no termina la espera de la nueva`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() && ofreceAbrir() }
        sale()
        entra()
        diceCargando("al volver")
        historiales[0].respuesta.complete(null)
        hasta("pregunte otra vez por la caja") { cajas.size > 1 }
        diceCargando("al acabar el historial viejo")
        conCaja(cajas[1])
        hasta("salga la caja que otro abrió", tope = 2_000) { cuantos("Caja abierta") > 0 }
    }

    /** La respuesta que ya venía en camino se pidió antes de volver: otro aparato pudo abrir la caja mientras tanto. */
    @Test
    fun `la respuesta que pidio la visita anterior no dice que no hay caja`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sale()
        entra()
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() }
        diceCargando("con la respuesta de la visita anterior")
    }

    /** Codex r1 #3. */
    @Test
    fun `con el SERVIDOR colgado la segunda visita tiene sus 5 segundos completos`() {
        app()
        entra()
        pasan(3_000)
        sale()
        entra()
        assertCincoSegundos(tardaEnOfrecerAbrir())
    }

    /** Codex r1 #3, por la barra de la app: la pantalla se restaura y con la pregunta anterior en camino no volvía a preguntar. */
    @Test
    fun `con el SERVIDOR colgado volver por la pestana tambien espera sus 5 segundos`() {
        app(pestana = true)
        entra()
        pasan(3_000)
        sale()
        entra()
        assertCincoSegundos(tardaEnOfrecerAbrir())
    }

    /** Codex r1 #3: heredaba la espera de la visita con red. */
    @Test
    fun `volver sin conexion no espera`() {
        app()
        entra()
        diceCargando("con red")
        sale()
        red.value = false
        entra()
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
    }

    /** Visto en la CPAD, 28-dic: el ViewModel vive días, y de la segunda visita en adelante el primer cuadro decía «No hay caja abierta». */
    @Test
    fun `el primer cuadro de la segunda visita ya dice Cargando`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sinCaja(cajas[0])
        hasta("ofrezca abrir la caja") { ofreceAbrir() }
        sale()
        primerCuadro { assertEquals("No hay caja abierta", 0, cuantos("No hay caja abierta")) }
    }

    /** Codex r1 #4. */
    @Test
    fun `lo que la visita anterior termina de leer despues de salir no quita el primer Cargando`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sinCaja(cajas[0])
        hasta("pida el historial") { historiales.isNotEmpty() && ofreceAbrir() }
        sale()
        historiales[0].respuesta.complete(null)
        hasta("la visita anterior termine de leer") { cajas.size > 1 && vm.cajaLeida.value }
        pasan(MARGEN_AL_ENTRAR_MS + 100)
        primerCuadro { assertEquals("No hay caja abierta", 0, cuantos("No hay caja abierta")) }
        sinCaja(cajas[1])
        hasta("conteste lo que se preguntó con la pantalla cerrada") { historiales.size > 1 }
        diceCargando("con lo que se preguntó antes de volver")
    }

    /** Codex r1 #5. */
    @Test
    fun `si al volver sin conexion no se puede leer lo guardado no se queda cargando`() {
        red.value = false
        app(pestana = true)
        entra()
        hasta("ofrezca abrir la caja") { ofreceAbrir() }
        sale()
        fallaLaLectura = true
        entra()
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
    }

    /** Codex r2 #5: la lectura ni falla ni termina, y ahí no hay reloj que la corte. */
    @Test
    fun `si al volver sin conexion la lectura no termina no se queda cargando`() {
        red.value = false
        app(pestana = true)
        entra()
        hasta("ofrezca abrir la caja") { ofreceAbrir() }
        sale()
        lecturaAtorada = CompletableDeferred()
        entra()
        hasta("ofrezca abrir la caja", tope = 2_000) { ofreceAbrir() }
    }

    /** Codex r3 #4: se volvió sin red, regresó la red y se supo que no hay; girar no quita «Abrir caja». */
    @Test
    fun `girar despues de haber vuelto sin conexion no vuelve a Cargando`() {
        red.value = false
        rule.caja(vm)
        hasta("ofrezca abrir la caja") { ofreceAbrir() }
        red.value = true
        rule.girar(vm)
        hasta("pregunte") { cajas.isNotEmpty() }
        assertTrue("se quitó «Abrir caja»", ofreceAbrir())
        assertEquals(0, cuantos("Cargando la caja…"))
    }

    /** Codex r1 #6. */
    @Test
    fun `salir y volver mientras se abre sigue diciendo Abriendo`() {
        app()
        entra()
        hasta("le pregunte al SERVIDOR") { cajas.isNotEmpty() }
        sinCaja(cajas[0])
        hasta("ofrezca abrir la caja") { ofreceAbrir() }
        rule.runOnIdle { vm.openSession(50_000, com.avoqado.pos.cashdrawer.SIN_PAPEL) }
        hasta("diga que se está abriendo") { cuantos("Abriendo caja…") > 0 }
        sale()
        entra()
        assertEquals(1, cuantos("Abriendo caja…"))
        assertEquals(0, cuantos("Cargando la caja…"))
        guardaLaCaja.complete(Unit)
        hasta("salga la caja recién abierta") { cuantos("Caja abierta") > 0 }
    }

    private companion object {
        const val DEL_SERVIDOR = "Sunmi D3"
    }
}
