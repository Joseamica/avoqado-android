package com.avoqado.pos.cashdrawer.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.cashdrawer.data.ConteoSospechoso
import com.avoqado.pos.cashdrawer.data.RetiroDelDia
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** hz:1d0a1223:D1: contar pieza por pieza llena el total de siempre en «Abrir caja» y «Cerrar caja», sin enseñar lo esperado. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class ContarEfectivoTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val cierres = mutableListOf<Int>()
    private var cerrando by mutableStateOf(false)
    private var salidas = 0

    private fun abrirCierre(retiros: List<RetiroDelDia> = emptyList(), cobrado: Int = 0) = rule.setContent {
        AvoqadoTheme {
            CloseDrawerSheet(
                expectedAmountCents = 777_700,
                onConfirm = { contado, _, _ -> cierres += contado },
                onDismiss = { salidas++ },
                retiros = retiros,
                efectivoCobradoCents = cobrado,
                cerrando = cerrando,
            )
        }
    }

    private fun tocar(texto: String) {
        rule.onNode(hasText(texto) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        if (texto in listOf(CONTAR_BILLETES, "Editar", USAR_ESTE_TOTAL, "Cerrar caja")) {
            rule.waitForIdle() // primero cambia la pantalla: hasta entonces no empieza a contar
            rule.mainClock.advanceTimeBy(700) // medio segundo sin contestar (doble toque)
        }
    }
    private fun campo(nombre: String) = rule.onNodeWithContentDescription(nombre)
    /** Elige el renglón y teclea en el teclado de la pantalla. */
    private fun escribir(nombre: String, cifras: String) {
        campo(nombre).performSemanticsAction(SemanticsActions.OnClick)
        cifras.forEach { campo(if (it == '.') "Punto" else "Tecla $it").performSemanticsAction(SemanticsActions.OnClick) }
    }
    private fun borrar() = campo("Borrar").performSemanticsAction(SemanticsActions.OnClick)
    private fun mas(nombre: String) = campo("Agregar uno: $nombre").performSemanticsAction(SemanticsActions.OnClick)
    private fun hay(texto: String) = rule.onAllNodes(hasText(texto, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun atras() {
        rule.runOnIdle { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(700)
    }

    @Test
    fun `contar y usar el total cierra la caja con esos centavos`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        escribir("Billetes de $200", "4")
        escribir("Billetes de $100", "16")
        repeat(3) { mas("Monedas de 10¢") }
        escribir(OTRO_IMPORTE, "250.29")
        rule.onNodeWithText("$2,650.59").assertIsDisplayed()
        assertFalse("el conteo es a ciegas", hay("7,777"))

        tocar(USAR_ESTE_TOTAL)
        rule.onNodeWithText("Conteo real ($)").assertTextContains("2650.59")
        rule.onNodeWithText("4 de $200, 16 de $100, 3 de 10¢, $250.29 de otro importe").assertIsDisplayed()
        tocar("Cerrar caja")
        rule.runOnIdle { assertEquals(listOf(265_059), cierres) }
    }

    @Test
    fun `editar regresa a lo contado y otro total a mano quita el resumen`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        mas("Billetes de $500")
        tocar(USAR_ESTE_TOTAL)
        tocar("Editar")
        campo("Billetes de $500").assertTextContains("1")
        mas("Billetes de $500")
        campo("Quitar uno: Billetes de $500").performSemanticsAction(SemanticsActions.OnClick)
        mas("Billetes de $500")
        tocar(USAR_ESTE_TOTAL)
        rule.onNodeWithText("Conteo real ($)").assertTextContains("1000.00")

        rule.onNodeWithText("Conteo real ($)").performTextReplacement("950")
        assertFalse("el resumen contradice al número", hay("2 de $500"))
        assertTrue(hay(CONTAR_BILLETES))
        tocar("Cerrar caja")
        rule.runOnIdle { assertEquals("manda lo que se ve en el campo", listOf(95_000), cierres) }
    }

    @Test
    fun `atras regresa a la hoja con lo contado y no cambia el total`() {
        abrirCierre()
        rule.onNodeWithText("Conteo real ($)").performTextInput("300")
        tocar(CONTAR_BILLETES)
        mas("Billetes de $50")
        atras()
        rule.runOnIdle { assertEquals("sigue en «Cerrar caja»", 0, salidas) }
        rule.onNodeWithText("Conteo real ($)").assertTextContains("300")

        tocar(CONTAR_BILLETES)
        campo("Billetes de $50").assertTextContains("1")
        campo("Volver").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertTrue("«Volver» regresa a la hoja", hay("Conteo real"))
        rule.runOnIdle { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.runOnIdle { assertEquals("un «atrás» pegado a la flecha no tira lo contado", 0, salidas) }
        rule.mainClock.advanceTimeBy(700)
        atras()
        rule.runOnIdle { assertEquals("sin contar, «atrás» la cierra", 1, salidas) }
    }

    /** Founder, 27-dic: «A, teclado fijo». El del aparato salía a media cuenta y subía la lista: el segundo toque caía en otro billete. */
    @Test
    fun `se cuenta sin campos de texto y el teclado siempre esta a la vista`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        campo("Tecla 5").assertIsDisplayed()
        campo("Billetes de $1,000").assertIsSelected()
        campo("Billetes de $20").performSemanticsAction(SemanticsActions.OnClick)
        campo("Billetes de $20").assertIsSelected()
        campo("Billetes de $1,000").assertIsNotSelected()
        campo("Punto").assertIsNotEnabled() // no hay medias piezas
        campo(OTRO_IMPORTE).performSemanticsAction(SemanticsActions.OnClick)
        campo("Punto").assertIsEnabled()
    }

    @Test
    fun `mas y menos eligen su renglon y ahi cae lo que se teclea`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        mas("Monedas de $5")
        campo("Monedas de $5").assertIsSelected()
        campo("Tecla 2").performSemanticsAction(SemanticsActions.OnClick)
        campo("Monedas de $5").assertTextContains("12")
        borrar()
        campo("Monedas de $5").assertTextContains("1")
        borrar(); borrar()
        rule.onNodeWithText("$0.00").assertIsDisplayed()
    }

    @Test
    fun `lo contado sobrevive a girar y a un cierre que fallo`() {
        val estado = StateRestorationTester(rule)
        estado.setContent {
            AvoqadoTheme { CloseDrawerSheet(expectedAmountCents = 0, onConfirm = { c, _, _ -> cierres += c }, onDismiss = {}, cerrando = cerrando) }
        }
        tocar(CONTAR_BILLETES)
        repeat(2) { mas("Monedas de $20") }
        escribir(OTRO_IMPORTE, "7.5")
        estado.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("$47.50").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(700) // la pantalla es nueva: sus botones esperan otra vez
        tocar(USAR_ESTE_TOTAL)
        tocar("Cerrar caja")
        rule.runOnIdle { cerrando = true }
        rule.waitForIdle()
        rule.runOnIdle { cerrando = false }
        tocar("Editar")
        campo("Monedas de $20").assertTextContains("2")
        rule.runOnIdle { assertEquals(listOf(4_750), cierres) }
    }

    @Test
    fun `volver a contar por un conteo sospechoso empieza de cero`() {
        abrirCierre(retiros = listOf(RetiroDelDia("Banco", 50_000)))
        tocar(CONTAR_BILLETES)
        mas("Billetes de $500")
        tocar(USAR_ESTE_TOTAL)
        tocar("Cerrar caja")
        tocar(ConteoSospechoso.VOLVER_A_CONTAR)
        rule.runOnIdle { assertEquals(emptyList<Int>(), cierres) }
        tocar(CONTAR_BILLETES)
        rule.onNodeWithText("$0.00").assertIsDisplayed()
    }

    @Test
    fun `al abrir con efectivo ya cobrado, la cuenta dice que no lo incluya`() {
        val fondos = mutableListOf<Int>()
        rule.setContent {
            AvoqadoTheme {
                OpenDrawerSheet(
                    onConfirm = { cents, _ -> fondos += cents },
                    onDismiss = {},
                    antes = EfectivoAntesDeAbrir(cents = 146_100, desdeMillis = 0, hastaMillis = 1),
                    revisando = false,
                    imprimir = false,
                )
            }
        }
        assertTrue("la hoja dice cuánto", hay("cuenta el fondo sin esos $1,461.00"))
        tocar(CONTAR_BILLETES)
        // Sin el importe: llega después o cambia, y al crecer el renglón los «+» se movían bajo el dedo (Codex r10 #2).
        assertTrue(hay("sin lo que ya se cobró hoy"))
        repeat(5) { mas("Billetes de $100") }
        tocar(USAR_ESTE_TOTAL)
        assertTrue("la hoja sigue diciendo con cuánto empieza", hay("la caja empieza con $1,961.00"))
        tocar("Abrir caja")
        rule.runOnIdle { assertEquals(listOf(50_000), fondos) }
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp")
    fun `en un telefono el total y su boton siempre estan a la vista`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        rule.onNodeWithText(USAR_ESTE_TOTAL).assertIsDisplayed()
        campo(OTRO_IMPORTE).performScrollTo().assertIsDisplayed()
        campo("Tecla 5").assertIsDisplayed()
        rule.onNodeWithText("Total contado").assertIsDisplayed()
    }

    /** Codex r1 #2: teclear de prisa perdía cifras. Aquí las cuatro llegan sin que la pantalla se haya repintado, y la quinta no cabe. */
    @Test
    fun `teclear de prisa no pierde ninguna cifra`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        escribir("Billetes de $100", "12345")
        rule.mainClock.autoAdvance = true
        rule.onNodeWithText("$123,400.00").assertIsDisplayed()
    }

    /** Codex r1 #4: si no se sabe cuánto se cobró antes de abrir (sin red, o todavía preguntando), también se avisa. */
    @Test
    fun `al abrir sin saber lo ya cobrado, la cuenta pide solo el fondo`() {
        rule.setContent { AvoqadoTheme { OpenDrawerSheet(onConfirm = { _, _ -> }, onDismiss = {}, antes = null, revisando = true, imprimir = false) } }
        tocar(CONTAR_BILLETES)
        assertTrue(hay("sólo el fondo con el que empieza la caja, sin lo que ya se cobró"))
    }

    /** Codex r1 #8: la última cifra y el toque en el mismo cuadro. Cerraba con el importe de cuando se pintó el botón. */
    @Test
    fun `cierra con lo que se ve aunque la ultima cifra llegue junto con el toque`() {
        abrirCierre()
        val campo = rule.onNodeWithText("Conteo real ($)")
        campo.performTextInput("100")
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        campo.performTextInput("0")
        tocar("Cerrar caja")
        rule.mainClock.autoAdvance = true
        rule.runOnIdle { assertEquals(listOf(100_000), cierres) }
    }

    /** Codex r1 #9: más de lo que cabe se guardaba como $21,474,836.47 sin decir nada. */
    @Test
    fun `un conteo que no cabe no entra al campo`() {
        abrirCierre()
        rule.onNodeWithText("Conteo real ($)").performTextInput("21474836.47")
        rule.onNodeWithText("Conteo real ($)").performTextReplacement("21474836.48")
        rule.onNodeWithText("Conteo real ($)").assertTextContains("21474836.47")
    }

    /** Codex r1 #3 y r2 #1 a #3: con algo contado, sólo se sale a propósito; y lo contado nunca pasa a otra apertura ni a otro cierre. */
    @Test
    fun `con algo contado sale Cancelar y al salir no queda nada`() {
        var abierta by mutableStateOf(true)
        rule.setContent {
            AvoqadoTheme { if (abierta) OpenDrawerSheet(onConfirm = { _, _ -> }, onDismiss = { abierta = false }, antes = null, revisando = false, imprimir = false) }
        }
        assertFalse("sin contar, la hoja es la de siempre", hay("Cancelar"))
        tocar(CONTAR_BILLETES)
        mas("Billetes de $500")
        tocar(USAR_ESTE_TOTAL)
        tocar("Cancelar")
        rule.runOnIdle { assertFalse(abierta); abierta = true }
        rule.waitForIdle()
        assertFalse(hay("Cancelar"))
        tocar(CONTAR_BILLETES)
        rule.onNodeWithText("$0.00").assertIsDisplayed()
    }

    /** Codex r3 #3 y #4: el segundo toque de «Usar este total» cerraba la caja, o tiraba lo contado con «Cancelar». */
    @Test
    fun `el segundo toque de Usar este total no cierra ni cancela`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        mas("Billetes de $500")
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText(USAR_ESTE_TOTAL).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle() // con el reloj detenido, el cambio de pantalla se avisa aquí
        rule.mainClock.advanceTimeBy(150)
        rule.onNode(hasText("Cerrar caja") and hasClickAction()).assertIsNotEnabled()
        rule.onNode(hasText("Cancelar") and hasClickAction()).assertIsNotEnabled()
        rule.mainClock.advanceTimeBy(700)
        rule.mainClock.autoAdvance = true
        tocar("Cerrar caja")
        rule.runOnIdle { assertEquals(listOf(50_000), cierres); assertEquals(0, salidas) }
    }

    /** Codex r5 #1: el segundo toque de «Cerrar caja» contestaba «Cerrar con este conteo» sin leer el aviso, o borraba lo contado. */
    @Test
    fun `el segundo toque de Cerrar caja no contesta el aviso de conteo sospechoso`() {
        abrirCierre(cobrado = 50_000)
        tocar(CONTAR_BILLETES)
        mas("Billetes de $500")
        tocar(USAR_ESTE_TOTAL)
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onNode(hasText("Cerrar caja") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(150)
        rule.onNode(hasText(ConteoSospechoso.CERRAR_ASI) and hasClickAction()).assertIsNotEnabled()
        rule.onNode(hasText(ConteoSospechoso.VOLVER_A_CONTAR) and hasClickAction()).assertIsNotEnabled()
        assertEquals(emptyList<Int>(), cierres)
        rule.mainClock.advanceTimeBy(700)
        rule.mainClock.autoAdvance = true
        tocar(ConteoSospechoso.CERRAR_ASI)
        rule.runOnIdle { assertEquals(listOf(50_000), cierres) }
    }

    /** Codex r4 #4: también sin piezas, que es cuando cerraba en $0. */
    @Test
    fun `el segundo toque de Usar este total no cierra una caja en cero`() {
        abrirCierre()
        tocar(CONTAR_BILLETES)
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText(USAR_ESTE_TOTAL).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle() // con el reloj detenido, el cambio de pantalla se avisa aquí
        rule.mainClock.advanceTimeBy(150)
        rule.onNode(hasText("Cerrar caja") and hasClickAction()).assertIsNotEnabled()
        rule.mainClock.advanceTimeBy(700)
        rule.mainClock.autoAdvance = true
        tocar("Cerrar caja")
        rule.runOnIdle { assertEquals(listOf(0), cierres); assertEquals(0, salidas) }
    }
}
