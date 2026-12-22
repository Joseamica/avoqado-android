package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.test.performTextReplacement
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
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
 * hz:nube0000:nadb8e1e: la pantalla «Caja» COMPLETA, en tableta y en teléfono. Si ya se cobró efectivo con la caja cerrada, «Abrir caja»
 * lo dice y pide el fondo sin eso. Sin la línea, quien cuenta todo el cajón teclea también ese dinero, el SERVIDOR lo suma otra vez al
 * abrir y el corte firma un faltante que no existe. Se pinta la pantalla entera porque el aviso ya existía en la hoja: nadie se lo pasaba.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class AbrirCajaAvisaLoCobradoTest {

    @get:Rule val rule = createComposeRule()

    private val dao = FakeCashDrawerDao()
    private val contesta = CountDownLatch(1)
    @Volatile private var retener = false

    /** Lo que contesta `/current` en este momento (`efectivoAntesDeAbrir`); `null` = sin red. Y cuántas veces se le ha preguntado. */
    @Volatile private var responde: String? = null
    private val vueltas = AtomicInteger()

    /** La caja que el aparato ya conocía. Con [discoAtorado], `/current` trae una foto nueva y el aparato nunca acaba de guardarla. */
    @Volatile private var discoAtorado = false
    private val almacenDeLaCaja = CajaDelAparatoStore(leer = { null }, escribir = { _, _ -> if (discoAtorado) awaitCancellation() })

    /** La cola de la caja en el aparato: lo que todavía no le llega al SERVIDOR. */
    private val almacen = cashDrawerSecureStorageConCola()

    @After fun soltar() = contesta.countDown()

    private val aLas911 = ZonedDateTime.of(2026, 12, 5, 9, 11, 0, 0, VenueTimeZone.zoneId()).toInstant()
    private val deAntes461 = """{"cents":46100,"desde":"$aLas911"}"""

    /** `/current` contesta [responde] (con [retener], sólo al soltarlo); lo demás es «sin red». */
    private fun cliente(): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            llamadaFalsa().also { call ->
                every { call.execute() } answers {
                    if (!request.url.encodedPath.endsWith("/cash-drawer/current")) throw IOException("sin red")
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

    /** Entra a «Caja» y toca «Abrir caja», como la cajera. */
    private fun tocarAbrirCaja(tableta: Boolean, antes: String?, conElDiscoAtorado: Boolean = false) {
        responde = antes
        runBlocking { almacenDeLaCaja.aplicarFoto(VENUE_ID, CajaDelAparato(id = null, nombre = "Caja", ninguna = false)) }
        val viewModel = CashDrawerViewModel(
            repository = cashDrawerRepo(dao = dao, client = cliente(), secureStorage = almacen, cajaDelAparatoStore = almacenDeLaCaja),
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
        discoAtorado = conElDiscoAtorado
        boton("Abrir caja").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { hay("Ingresa el monto inicial de efectivo en caja.") }
    }

    private fun avisaYPideElFondoSinEso(tableta: Boolean) {
        tocarAbrirCaja(tableta, deAntes461)

        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText(
            "Hoy ya se cobraron \$461.00 en efectivo en esta caja antes de abrir (desde las 9:11). " +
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
            "venta", "Caja principal", antes = EfectivoAntesDeAbrir(46_100, aLas911.toEpochMilli()), revisando = false,
        )
        var fondo: Int? = null
        rule.setContent { AvoqadoTheme { PuertaDeLaCajaUi(pidiendo, onAbrir = { fondo = it }, onCerrar = {}) } }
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
        rule.mainClock.advanceTimeBy(4_000)
        rule.waitForIdle()
        assertTrue("el botón de la hoja ya no espera (el «Abrir caja» de atrás siempre está)", !hay("Revisando…"))
        boton("Abrir caja").assertIsEnabled()
    }

    /** Toca «Abrir caja» y espera la respuesta: abrió, o la hoja sigue ahí diciendo por qué no. */
    private fun tocarAbrir() {
        val antes = vueltas.get()
        boton("Abrir caja").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { vueltas.get() > antes }
        rule.waitUntil(5_000) { dao.sessions.isNotEmpty() || !hay("Revisando…") }
        rule.waitForIdle()
    }

    /**
     * Codex r1 #1, r2 #2, r3 #1 y r4 #4 (contar el cajón tarda, la red lenta, la tableta que se durmió): otro aparato cobró después de que
     * la hoja preguntó. Abrir con el importe viejo firmaba un faltante falso: al tocar «Abrir caja» se pregunta otra vez y, si cambió, lo dice.
     */
    @Test
    fun `si otro aparato cobro mientras contaba lo dice antes de abrir`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1050")
        responde = """{"cents":51100,"desde":"$aLas911"}"""

        tocarAbrir()
        assertTrue("no abrió con el importe viejo", dao.sessions.isEmpty())
        rule.onNodeWithText(cambio).assertExists()
        rule.onNodeWithText("Con esos \$511.00, la caja empieza con \$1,561.00.").assertExists()

        rule.onNodeWithText("1050").performTextReplacement("1000")
        tocarAbrir()
        assertEquals(100_000, dao.sessions.values.single().startingAmountCents)
    }

    /** Si se devolvió, el SERVIDOR contesta que ya no hay nada que restar: también se dice antes de abrir. */
    @Test
    fun `si se devolvio lo cobrado antes tambien lo dice`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")
        responde = "null"

        tocarAbrir()
        assertTrue(dao.sessions.isEmpty())
        rule.onNodeWithText(cambio).assertExists()
        assertTrue(hay("Monto inicial (\$)") && !hay("en efectivo en esta caja", enParte = true))
        tocarAbrir()
        assertEquals(100_000, dao.sessions.values.single().startingAmountCents)
    }

    /** Codex r3 #1, r4 #2 y #3: el SERVIDOR ya no contesta. Lo aclara una vez, sin decir por qué (pudo ser la red o un error), y deja abrir. */
    @Test
    fun `sin respuesta al abrir aclara una vez que pudo cambiar y al segundo toque abre`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")
        responde = null

        tocarAbrir()
        assertTrue(dao.sessions.isEmpty())
        assertTrue("lo último que dijo el SERVIDOR se queda, con su aclaración", hay("Fondo (sin los \$461.00)") && hay(viejo, enParte = true))
        tocarAbrir()
        assertEquals(100_000, dao.sessions.values.single().startingAmountCents)
    }

    /** La red lenta: mientras vuelve a preguntar dice «Revisando…», no se puede tocar otra vez ni cambiar el fondo que ya se confirmó. */
    @Test
    fun `mientras vuelve a preguntar no abre dos veces ni con otro fondo`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")
        retener = true
        boton("Abrir caja").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { hay("Revisando…") }
        boton("Revisando…").assertIsNotEnabled()
        assertTrue("el fondo ya no se edita", !rule.onNodeWithText("1000").fetchSemanticsNode().config.contains(SemanticsActions.SetText))
        assertTrue(dao.sessions.isEmpty())

        contesta.countDown()
        esperarAQueAbra()
        assertEquals(100_000, dao.sessions.values.single().startingAmountCents)
    }

    /** Aunque esa segunda pregunta nunca termine, a los 4 s la hoja deja seguir. */
    @Test
    fun `si al abrir la consulta no termina a los 4 segundos deja seguir`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { hay("Fondo (sin los \$461.00)") }
        rule.onNodeWithText("Fondo (sin los \$461.00)").performTextInput("1000")
        retener = true
        boton("Abrir caja").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitUntil(5_000) { hay("Revisando…") }
        rule.mainClock.advanceTimeBy(4_000)
        rule.waitUntil(1_000) { hay(viejo, enParte = true) }
        boton("Abrir caja").assertIsEnabled()
    }

    /** Codex r2 #1: el importe llegó a tiempo pero esperaba a que el aparato guardara la caja: a los 4 s se podía abrir sin el aviso. */
    @Test
    fun `el importe no espera al disco del aparato`() {
        tocarAbrirCaja(tableta = true, antes = deAntes461, conElDiscoAtorado = true)
        rule.waitUntil(3_000) { hay("Fondo (sin los \$461.00)") }
    }

    /**
     * Codex r4 #1: la apertura y el cierre de antes siguen en la cola de ESTA tableta. El SERVIDOR no los conoce y contesta con el efectivo de
     * esa caja como si nadie la hubiera abierto: restarlo dejaba un sobrante falso. Sin la línea hasta que suban; luego sale sola.
     */
    @Test
    fun `con la caja anterior sin subir no pide restar su efectivo`() {
        val hace2h = aLas911.toEpochMilli()
        almacen.setPendingDrawerOpsJson(
            VENUE_ID,
            """[{"kind":"OPEN","sessionId":"anterior","amountCents":100000,"localId":"abre","at":$hace2h},""" +
                """{"kind":"CLOSE","sessionId":"anterior","amountCents":146100,"localId":"cierra","at":${hace2h + 60_000}}]""",
        )
        tocarAbrirCaja(tableta = true, antes = deAntes461)
        rule.waitUntil(5_000) { !hay("Revisando…") }
        assertTrue("ese efectivo es de la caja anterior", !hay("antes de abrir", enParte = true) && hay("Monto inicial (\$)"))

        almacen.setPendingDrawerOpsJson(VENUE_ID, null) // subieron mientras contaba: eso sí es de la caja que se va a abrir
        rule.onNodeWithText("Monto inicial (\$)").performTextInput("1000")
        tocarAbrir()
        assertTrue(dao.sessions.isEmpty())
        rule.onNodeWithText(cambio).assertExists()
        assertTrue(hay("Fondo (sin los \$461.00)"))
    }

    private val cambio = "Lo cobrado antes de abrir cambió. Revisa el fondo y toca «Abrir caja» otra vez."
    private val viejo = "No se pudo volver a revisar. Si otro aparato acaba de cobrar o devolver en efectivo, este importe pudo cambiar; " +
        "si está bien, toca «Abrir caja» otra vez."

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
