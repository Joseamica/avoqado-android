package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewModelScope
import androidx.test.espresso.IdlingRegistry
import androidx.test.espresso.IdlingResource
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.VENUE_ID
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.data.CajaDelAparato
import com.avoqado.pos.cashdrawer.data.CajaDelAparatoStore
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:nube0000:nadb8e1e: la pantalla «Caja» COMPLETA, en tableta y en teléfono. Si ya se cobró efectivo con la caja cerrada, «Abrir caja»
 * lo dice y pide el fondo sin eso. Sin la línea, quien cuenta todo el cajón teclea también ese dinero, el SERVIDOR lo suma otra vez al
 * abrir y el corte firma un faltante que no existe. Se pinta la pantalla entera porque el aviso ya existía en la hoja: nadie se lo pasaba.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class AbrirCajaAvisaLoCobradoTest {

    /**
     * hz:310453f8:D8: lo que contesta la red llega al hilo de la pantalla, como en la app. Con la regla de fábrica se quedaba en el de la red:
     * Compose 1.7 pierde un cambio que llega mientras anota otro (la hoja no salía de «Revisando…») y el reloj de la prueba se adelantaba solo.
     */
    private val hiloDeLaPantalla = StandardTestDispatcher()

    /** Sólo le dice a la regla cuál usar y se quita al sumarse: si se queda, le gana a `Dispatchers.IO` y la hoja consulta en el hilo de la pantalla. */
    @get:Rule val rule = createComposeRule(object : CoroutineContext by EmptyCoroutineContext {
        override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? = hiloDeLaPantalla[key]
    })

    /** Cada espera de la prueba entrega lo que ya contestó la red; sin esto se queda en la fila. Las versiones nuevas de Compose lo hacen solas. */
    private val entrega = object : IdlingResource {
        override fun getName() = "lo que contestó la red"
        override fun isIdleNow() = true.also { hiloDeLaPantalla.scheduler.runCurrent() }
        override fun registerIdleTransitionCallback(callback: IdlingResource.ResourceCallback?) = Unit
    }

    private val dao = FakeCashDrawerDao()
    private val contesta = CountDownLatch(1)
    @Volatile private var retener = false

    /** Lo demás (subir la cola de la caja) se queda colgado hasta soltar [contesta]: otra subida en curso. */
    @Volatile private var atorarEnvios = false

    /** Lo que contesta `/current` en este momento (`efectivoAntesDeAbrir`); `null` = sin red. Y cuántas veces se le ha preguntado. */
    @Volatile private var responde: String? = null
    private val vueltas = AtomicInteger()

    /** La hora del aparato: la línea dice hasta cuándo cuenta. */
    @Volatile private var ahora = aLas(16, 40).toEpochMilli()

    /** La caja que el aparato ya conocía. Con [discoAtorado], `/current` trae una foto nueva y el aparato nunca acaba de guardarla. */
    @Volatile private var discoAtorado = false
    private val almacenDeLaCaja = CajaDelAparatoStore(leer = { null }, escribir = { _, _ -> if (discoAtorado) awaitCancellation() })

    /** La cola de la caja en el aparato: lo que todavía no le llega al SERVIDOR. */
    private val almacen = cashDrawerSecureStorageConCola()

    @Before fun entregar() {
        IdlingRegistry.getInstance().register(entrega)
    }

    @After fun soltar() {
        contesta.countDown()
        IdlingRegistry.getInstance().unregister(entrega)
    }

    private fun aLas(hora: Int, minuto: Int) = ZonedDateTime.of(2026, 12, 5, hora, minuto, 0, 0, VenueTimeZone.zoneId()).toInstant()
    private val aLas911 = aLas(9, 11)
    private val deAntes461 = """{"cents":46100,"desde":"$aLas911"}"""

    /** `/current` contesta [responde] (con [retener], sólo al soltarlo); lo demás es «sin red». */
    private fun cliente(): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            llamadaFalsa().also { call ->
                every { call.execute() } answers {
                    if (!request.url.encodedPath.endsWith("/cash-drawer/current")) {
                        if (atorarEnvios) contesta.await(10, TimeUnit.SECONDS)
                        throw IOException("sin red")
                    }
                    val antes = responde
                    vueltas.incrementAndGet()
                    if (antes == null) throw IOException("sin red")
                    if (retener) contesta.await(10, TimeUnit.SECONDS)
                    val cuerpo = """{"success":true,"data":null,"caja":{"id":null,"nombre":"Caja principal","ninguna":false},""" +
                        (if (discoAtorado) """"fotoDeLaCaja":{"id":null,"nombre":"Caja principal","ninguna":false,"version":"2"},""" else "") +
                        """"efectivoAntesDeAbrir":$antes,"ultimaCerradaId":null}"""
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(cuerpo.toResponseBody("application/json".toMediaType())).build()
                }
            }
        }
    }

    private fun boton(texto: String): SemanticsNodeInteraction = rule.onAllNodes(hasText(texto) and hasClickAction()).onLast()
    private fun hay(texto: String, enParte: Boolean = false) =
        rule.onAllNodesWithText(texto, substring = enParte).fetchSemanticsNodes().isNotEmpty()

    /** La apertura corre en el hilo principal, y `waitUntil` solo no lo hace avanzar: sin `waitForIdle` esperaba 5 s algo que nadie ejecutaba. */
    private fun esperarAQueAbra() = rule.waitUntil(5_000) {
        rule.waitForIdle()
        dao.sessions.isNotEmpty()
    }

    /** Entra a «Caja» y toca «Abrir caja», como la cajera. [justoAntes] pasa con la pantalla ya cargada, antes de ese toque. */
    private fun tocarAbrirCaja(tableta: Boolean, antes: String?, justoAntes: CashDrawerViewModel.() -> Unit = {}) {
        responde = antes
        runBlocking { almacenDeLaCaja.aplicarFoto(VENUE_ID, CajaDelAparato(id = null, nombre = "Caja", ninguna = false)) }
        val viewModel = CashDrawerViewModel(
            repository = cashDrawerRepo(dao = dao, client = cliente(), secureStorage = almacen, cajaDelAparatoStore = almacenDeLaCaja)
                .also { it.reloj = { ahora } },
            printerService = mockk(relaxed = true),
            roleManager = mockk(relaxed = true),
            tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk(relaxed = true),
            permissionOverrideRepository = mockk(relaxed = true),
            comprobantes = mockk(relaxed = true),
            secureStorage = almacen,
        )
        rule.setContent { AvoqadoTheme { CashDrawerScreen(isTablet = tableta, onDismiss = {}, viewModel = viewModel) } }
        if (!tableta) boton("Caja actual").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { hay("No hay caja abierta") }
        viewModel.justoAntes()
        boton("Abrir caja").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { hay("Ingresa el monto inicial de efectivo en caja.") }
    }

    /** «No hay caja abierta» sale desde el primer cuadro, con la carga de Caja todavía en otros hilos, y Compose no los espera. */
    private fun CashDrawerViewModel.yaCargo() = rule.waitUntil(5_000) {
        viewModelScope.coroutineContext.job.children.none().also { rule.waitForIdle() } // y lo último que dijo ya se pintó
    }

    private fun avisaYPideElFondoSinEso(tableta: Boolean) {
        tocarAbrirCaja(tableta, deAntes461)

        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText(
            "Hoy ya se cobraron \$461.00 en efectivo en esta caja antes de abrir (de 9:11 a 16:40). " +
                "Se suman solos: cuenta el fondo sin esos \$461.00.",
        ).assertExists()
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")
        rule.onNodeWithText("Con esos \$461.00, la caja empieza con \$1,461.00.").assertExists()

        boton("Abrir caja").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        esperarAQueAbra()
        assertEquals("el fondo es lo que tecleó, sin lo cobrado antes", 100_000, dao.sessions.values.single().startingAmountCents)
    }

    @Test fun `en la tableta avisa lo cobrado antes de abrir y pide el fondo sin eso`() = avisaYPideElFondoSinEso(tableta = true)
    @Test fun `en el telefono avisa lo cobrado antes de abrir y pide el fondo sin eso`() = avisaYPideElFondoSinEso(tableta = false)

    @Test
    fun `mientras averigua dice Revisando, no deja abrir y no pierde lo tecleado`() {
        tocarAbrirCajaRetenida()
        rule.onNodeWithText("Monto inicial (\$)").performTextInput("1461")
        boton("Revisando…").assertIsNotEnabled()

        contesta.countDown()
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        // Contó TODO el cajón: la cuenta le enseña que se pasó.
        rule.onNodeWithText("Con esos \$461.00, la caja empieza con \$1,922.00.").assertExists()
        boton("Abrir caja").assertIsEnabled()
        assertTrue("nada se abrió solo", dao.sessions.isEmpty())
    }

    private fun tocarAbrirCajaRetenida() {
        retener = true
        tocarAbrirCaja(tableta = true, antes = deAntes461)
    }

    private fun abreComoSiempre(antes: String?) {
        tocarAbrirCaja(tableta = true, antes = antes)
        rule.onNodeWithText("Monto inicial (\$)").performTextInput("500")
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Revisando…")).fetchSemanticsNodes().isEmpty() }
        assertTrue("sin nada que avisar, sin línea", !hay("antes de abrir", enParte = true) && !hay("la caja empieza con", enParte = true))
        boton("Abrir caja").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        esperarAQueAbra()
        assertEquals(50_000, dao.sessions.values.single().startingAmountCents)
    }

    /** La misma hoja cuando la pide un cobro (hoy apagada): recibe el dato y arma los mismos textos. */
    @Test
    fun `la hoja del cobro dice lo mismo`() {
        val pidiendo = HojaDeAbrirCaja.Estado.Pidiendo(
            "venta", "Caja principal", antes = EfectivoAntesDeAbrir(46_100, aLas911.toEpochMilli(), ahora), revisando = false,
        )
        var fondo: Int? = null
        rule.setContent { AvoqadoTheme { PuertaDeLaCajaUi(pidiendo, onAbrir = { cents, _ -> fondo = cents }, onCerrar = {}) } }
        rule.onNodeWithText("Abrir caja «Caja principal»").assertExists()
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")
        rule.onNodeWithText("Con esos \$461.00, la caja empieza con \$1,461.00.").assertExists()
        boton("Abrir caja").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertEquals(100_000, fondo)
    }

    /** Codex r1 #5: el tope es de la PANTALLA. Aunque la consulta (o el disco del aparato) no termine, a los 4 s ya se puede abrir. */
    @Test
    fun `a los 4 segundos suelta el boton aunque la consulta no termine`() {
        tocarAbrirCajaRetenida()
        rule.onNodeWithText("Monto inicial (\$)").performTextInput("500")
        boton("Revisando…").assertIsNotEnabled()
        rule.waitUntil(6_000) { !hay("Revisando…") } // el reloj de verdad: el tope no corre con el de la prueba
        boton("Abrir caja").assertIsEnabled()
    }

    /** Codex r5 #6: el sincronizador tiene la cola tomada y el disco no termina. La hoja no se congela: a los 4 s ya se puede abrir. */
    @Test
    fun `con la cola del aparato atorada la hoja sigue viva`() {
        var inicio = 0L
        tocarAbrirCaja(tableta = true, antes = deAntes461) {
            // Se atora ya cargada: la carga de Caja sí lee la cola en el hilo de la pantalla (hueco aceptado) y aquí se cuida la HOJA.
            yaCargo()
            every { almacen.pendingDrawerOpsJson(any()) } answers { contesta.await(12, TimeUnit.SECONDS); null }
            inicio = System.nanoTime()
        }
        rule.onNodeWithText("Monto inicial (\$)").performTextInput("500")
        rule.waitUntil(6_000) { !hay("Revisando…") }
        boton("Abrir caja").assertIsEnabled()
        val segundos = (System.nanoTime() - inicio) / 1_000_000_000.0
        assertTrue("se soltó a los $segundos s; tenía que ser ≈4", segundos < 8)
    }

    /**
     * Codex r1 #1, r3 #1 y r4 #2 a #4: contar el cajón tarda y otro aparato puede cobrar o devolver. El importe se pone al día solo y la línea dice
     * hasta qué hora cuenta: sin respuesta (la red, un error, la tableta que se durmió) se queda lo último que dijo el SERVIDOR, con SU hora.
     */
    @Test
    fun `mientras cuenta el importe se pone al dia solo y dice hasta que hora`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")

        ahora = aLas(16, 42).toEpochMilli()
        otraVueltaCon(null)
        otraVueltaCon(null)
        assertTrue("lo último que dijo el SERVIDOR", hay("Fondo (sin los \$461.00)") && hay("(de 9:11 a 16:40)", enParte = true))

        otraVueltaCon("""{"cents":51100,"desde":"$aLas911"}""")
        rule.waitUntil(5_000) { hay("Fondo (sin los \$511.00)") && hay("(de 9:11 a 16:42)", enParte = true) }
        rule.onNodeWithText("Con esos \$511.00, la caja empieza con \$1,511.00.").assertExists()

        otraVueltaCon("null") // se devolvió: el SERVIDOR contesta que ya no hay nada que restar
        rule.waitUntil(5_000) { hay("Monto inicial (\$)") }
        rule.onNodeWithText("1000").assertExists()
    }

    /** Pasan 5 s con la hoja abierta: vuelve a preguntar y le contestan [respuesta]. */
    private fun otraVueltaCon(respuesta: String?) {
        responde = respuesta
        val antes = vueltas.get()
        rule.mainClock.advanceTimeBy(5_000)
        rule.waitUntil(5_000) { vueltas.get() > antes }
        rule.waitForIdle()
    }

    /** Codex r2 #2: las vueltas son cada 5 s desde que EMPIEZA la consulta; con la red lenta se iban a 8 s y el importe envejecía de más. */
    @Test
    fun `con la red lenta tambien vuelve a preguntar a los 5 segundos`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461) {
            yaCargo() // desde aquí sólo pregunta la hoja
            retener = true
            vueltas.set(0)
        }
        rule.mainClock.advanceTimeBy(3_000) // la respuesta tarda 3 s
        contesta.countDown()
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }

        responde = """{"cents":51100,"desde":"$aLas911"}""" // otro aparato cobró $50
        rule.mainClock.autoAdvance = false // la hora de la pantalla sólo la mueve la prueba: 5 s desde que preguntó, no 8
        rule.mainClock.advanceTimeBy(2_000)
        rule.waitUntil(5_000) { vueltas.get() > 1 }
        rule.mainClock.autoAdvance = true
        rule.waitUntil(5_000) { hay("Fondo (sin los \$511.00)") }
    }

    /**
     * Codex r5 #3 a #5: tocar «Abrir caja» abre en el momento, a la primera, aunque la hoja esté preguntando y nadie le conteste. Esperar ahí
     * pedía hasta tres toques, abría después de tocar la X y perdía el intento al girar la tableta.
     */
    @Test
    fun `tocar Abrir caja no espera a nadie`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")
        retener = true
        otraVueltaCon(deAntes461)

        boton("Abrir caja").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertTrue("la hoja se cerró con el toque", !hay("Ingresa el monto inicial de efectivo en caja."))
        esperarAQueAbra()
        assertEquals(100_000, dao.sessions.values.single().startingAmountCents)
    }

    /** Codex r5 #2: la última cifra y el toque en el mismo cuadro. El botón usaba el importe de cuando se pintó: abría con $100 y se leía $1000. */
    @Test
    fun `abre con lo que se ve aunque la ultima cifra llegue junto con el toque`() {
        tocarAbrirCaja(tableta = true, antes = "null")
        rule.waitUntil(5_000) { !hay("Revisando…") }
        val campo = rule.onNodeWithText("Monto inicial (\$)")
        campo.performTextInput("100")
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        campo.performTextInput("0")
        boton("Abrir caja").performSemanticsAction(SemanticsActions.OnClick)
        rule.mainClock.autoAdvance = true
        esperarAQueAbra()
        assertEquals(100_000, dao.sessions.values.single().startingAmountCents)
    }

    /** Codex r2 #1: el importe llegó a tiempo pero esperaba a que el aparato guardara la caja: a los 4 s se podía abrir sin el aviso. */
    @Test
    fun `el importe no espera al disco del aparato`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461) { discoAtorado = true }
        rule.waitUntil(3_000) { hay("Fondo (sin los \$461.00)") }
    }

    /** Lo que dejó en la cola de ESTA tableta la caja anterior. */
    private fun enLaCola(vararg operaciones: String, rechazada: String? = null) {
        val hace2h = ahora - 7_200_000
        almacen.setPendingDrawerOpsJson(
            VENUE_ID,
            operaciones.withIndex().joinToString(",", "[", "]") { (i, que) ->
                val rechazo = if (que == rechazada) ""","rechazadaEn":${hace2h + 600_000},"motivoDelRechazo":"no"""" else ""
                """{"kind":"$que","sessionId":"anterior","amountCents":100000,"localId":"$que","at":${hace2h + i * 60_000}$rechazo}"""
            },
        )
    }

    /**
     * Codex r4 #1: la apertura de antes todavía va a subir. El SERVIDOR no la conoce y contesta con el efectivo de esa caja como si nadie la
     * hubiera abierto: restarlo dejaba un sobrante falso. Primero sube («Revisando…») y luego se pregunta, sin esperar a otra vuelta.
     */
    @Test
    fun `con la apertura anterior por subir espera a que suba y luego pregunta`() {
        enLaCola("OPEN", "CLOSE")
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        Thread.sleep(1_000)
        rule.waitForIdle()
        boton("Revisando…").assertIsNotEnabled()
        assertTrue("ese efectivo es de la caja anterior", !hay("antes de abrir", enParte = true))

        almacen.setPendingDrawerOpsJson(VENUE_ID, null) // subieron: lo que diga ahora sí es de la caja que se va a abrir
        rule.waitUntil(2_000) { hay("Fondo (sin los \$461.00)") }
    }

    @Test
    fun `si la apertura anterior no sube, a los 4 segundos se puede abrir sin la linea`() {
        enLaCola("OPEN", "CLOSE")
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(6_000) { !hay("Revisando…") }
        assertTrue("ese efectivo es de la caja anterior", !hay("antes de abrir", enParte = true) && hay("Monto inicial (\$)"))
    }

    /** Codex r7 #2: sube justo al vencer los 4 s. Se pregunta en ese momento, sin esperar a otra vuelta (esas van con el reloj de la prueba). */
    @Test
    fun `la apertura anterior que sube tarde se pregunta en cuanto sube`() {
        enLaCola("OPEN", "CLOSE")
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.mainClock.autoAdvance = false
        Thread.sleep(4_500)
        assertTrue("todavía es de la caja anterior", !hay("antes de abrir", enParte = true))

        almacen.setPendingDrawerOpsJson(VENUE_ID, null)
        Thread.sleep(1_000)
        rule.mainClock.advanceTimeBy(500)
        assertTrue(hay("Fondo (sin los \$461.00)"))
    }

    /**
     * Codex r7 #1: la cajera tocó «Reintentar» en la apertura rechazada y ésta espera a que acabe otra subida. En el disco todavía dice
     * «rechazada», pero ya va a subir y se queda con ese efectivo: la hoja no puede pedir que lo resten.
     */
    @Test
    fun `una apertura rechazada que ya se esta reintentando cuenta como por subir`() {
        enLaCola("OPEN", "CLOSE", rechazada = "OPEN")
        val retiroDeOtraCaja = """{"kind":"PAY_OUT","sessionId":"otra","amountCents":5000,"localId":"otro","at":${ahora - 9_000_000}}"""
        almacen.setPendingDrawerOpsJson(VENUE_ID, almacen.pendingDrawerOpsJson(VENUE_ID)!!.replaceFirst("[", "[$retiroDeOtraCaja,"))
        atorarEnvios = true
        tocarAbrirCaja(tableta = true, antes = deAntes461) {
            rule.waitUntil(5_000) { hay("Reintentar") }
            boton("Reintentar").performSemanticsAction(SemanticsActions.OnClick)
        }
        rule.waitUntil(6_000) { !hay("Revisando…") }
        assertTrue("ese efectivo es de la caja anterior", !hay("antes de abrir", enParte = true) && hay("Monto inicial (\$)"))

        contesta.countDown() // terminó la otra subida: la apertura ya no está rechazada y sigue por subir
        Thread.sleep(1_000)
        rule.waitForIdle()
        assertTrue("sigue por subir", !hay("antes de abrir", enParte = true))
        almacen.setPendingDrawerOpsJson(VENUE_ID, null)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
    }

    private fun siAvisaCon(vararg operaciones: String, rechazada: String? = null) {
        enLaCola(*operaciones, rechazada = rechazada)
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(3_000) { hay("Fondo (sin los \$461.00)") }
    }

    /**
     * Codex r5 #1, r6 #1 y #2: por lo que se quedó en la cola la hoja escondía el efectivo cobrado HOY y el corte volvía a firmar un faltante
     * falso. Con la caja abierta allá el SERVIDOR contesta que nada; cerrada, lo que la siguiente va a sumar. Sólo una apertura que él no conoce lo cambia.
     */
    @Test fun `un cierre por subir no esconde lo cobrado hoy`() = siAvisaCon("CLOSE")
    @Test fun `un retiro rechazado y su cierre detenido no esconden lo cobrado hoy`() = siAvisaCon("PAY_OUT", "CLOSE", rechazada = "PAY_OUT")
    @Test fun `una apertura rechazada de ayer no esconde lo cobrado hoy`() = siAvisaCon("OPEN", "CLOSE", rechazada = "OPEN")

    /** Codex r1 #6: un punto solo no es un importe: antes abría la caja con fondo de cero. */
    @Test
    fun `un punto solo no deja abrir`() {
        tocarAbrirCaja(tableta = true, antes = "null")
        rule.onNodeWithText("Monto inicial (\$)").performTextInput(".")
        rule.waitUntil(5_000) { !hay("Revisando…") }
        boton("Abrir caja").assertIsNotEnabled()
    }

    /** Codex r2 #6 y r3 #2: lo que no cabe en centavos no entra (abría con $21,474,836.47), y un tope de cifras no se come el punto. */
    @Test
    fun `lo que se ve en el campo es el fondo con que abre`() {
        tocarAbrirCaja(tableta = true, antes = "null")
        rule.waitUntil(5_000) { !hay("Revisando…") }
        val campo = rule.onNodeWithText("Monto inicial (\$)")
        campo.performTextInput("123456789012")
        rule.onNodeWithText("123456789012").assertDoesNotExist()

        "00001000.50".forEach { campo.performTextInput(it.toString()) }
        rule.onNodeWithText("00001000.50").assertExists()
        boton("Abrir caja").performSemanticsAction(SemanticsActions.OnClick)
        esperarAQueAbra()
        assertEquals(100_050, dao.sessions.values.single().startingAmountCents)
    }

    /** En WINDOWS la ventana puede ser baja: con los renglones de más, el botón se alcanza desplazando, como en «Cerrar caja». */
    @Test
    @Config(qualifiers = "w1024dp-h300dp")
    fun `en una ventana baja el boton sigue al alcance`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        boton("Abrir caja").performScrollTo().assertIsDisplayed()
    }

    @Test fun `sin nada cobrado antes abre como siempre`() = abreComoSiempre(antes = "null")
    @Test fun `sin red abre como siempre, sin la linea`() = abreComoSiempre(antes = null)
}
