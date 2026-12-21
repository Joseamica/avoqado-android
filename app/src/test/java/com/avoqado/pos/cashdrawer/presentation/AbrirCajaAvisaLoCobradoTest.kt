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
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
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

    @After fun soltar() = contesta.countDown()

    private val aLas911 = ZonedDateTime.of(2026, 12, 5, 9, 11, 0, 0, VenueTimeZone.zoneId()).toInstant()
    private val deAntes461 = """{"cents":46100,"desde":"$aLas911"}"""

    /** `/current` contesta [antes] (con [retener], sólo al soltarlo); lo demás es «sin red». `null` = tampoco `/current` contesta. */
    private fun cliente(antes: String?): OkHttpClient = mockk {
        every { newCall(any()) } answers {
            val request = firstArg<Request>()
            llamadaFalsa().also { call ->
                every { call.execute() } answers {
                    if (antes == null || !request.url.encodedPath.endsWith("/cash-drawer/current")) throw IOException("sin red")
                    if (retener) contesta.await(10, TimeUnit.SECONDS)
                    val cuerpo = """{"success":true,"data":null,"caja":{"id":null,"nombre":"Caja principal","ninguna":false},""" +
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

    /** Entra a «Caja» y toca «Abrir caja», como la cajera. */
    private fun tocarAbrirCaja(tableta: Boolean, antes: String?) {
        val almacen = cashDrawerSecureStorageConCola()
        val viewModel = CashDrawerViewModel(
            repository = cashDrawerRepo(dao = dao, client = cliente(antes), secureStorage = almacen),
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
        rule.waitUntil(5_000) { dao.sessions.isNotEmpty() }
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
        rule.waitUntil(5_000) { dao.sessions.isNotEmpty() }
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
