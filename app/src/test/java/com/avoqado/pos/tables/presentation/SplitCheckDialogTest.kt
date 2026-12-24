package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.presentation.SplitPaymentSheet
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.tables.data.OrderDetailItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:14c40593:D4 · La hoja «Separar en otra cuenta»: qué se va, cuánto se cobra, por qué no se puede todavía y cuándo está esperando. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w800dp-h1280dp")
class SplitCheckDialogTest {
    @get:Rule val compose = createComposeRule()

    private var renglones by mutableStateOf(listOf(TACOS, REFRESCO, POZOLE))
    private var separados: List<String>? = null

    private fun hoja(separando: Boolean = false, sinRed: Boolean = false, seCobraAqui: Boolean = true, motivo: String? = null) = compose.setContent {
        AvoqadoTheme { SplitCheckDialog(renglones, onDismiss = {}, onConfirm = { separados = it }, separando = separando, sinRed = sinRed,
            seCobraAqui = seCobraAqui, motivo = motivo) }
    }
    private fun tocar(texto: String) = compose.onNodeWithText(texto).performClick()
    private fun seLee(texto: String) = compose.onNodeWithText(texto).assertExists()
    private fun noSeLee(texto: String) = compose.onAllNodesWithText(texto, substring = true).assertCountEquals(0)

    @Test fun `cada producto dice lo que paga y el botón lo que va a cobrar`() {
        hoja()
        seLee("Elige lo que se va a una cuenta nueva de esta mesa. Debe quedar al menos un producto.")
        listOf("$118.80", "$39.60", "$89.10").forEach(::seLee) // su parte, con el descuento y el servicio: nunca $120.00
        tocar("1× Refresco"); tocar("1× Pozole")
        seLee("Con descuentos y servicio incluidos.")
        compose.onNodeWithText("Separar y cobrar $128.70").assertIsEnabled().performClick()
        assertEquals(listOf("i2", "i3"), separados)
    }

    /** En las dos cuentas mientras la separación espera en la cola: «Mesa 4 - 2 · 3 personas · Por sincronizar». */
    @Test fun `la barra de la cuenta dice que falta sincronizarla`() {
        var espera by mutableStateOf(true)
        compose.setContent { AvoqadoTheme { TableContextBar("Mesa 4 - 2", covers = 3, openedAt = null, onBack = {}, porSincronizar = espera) } }
        seLee("3 personas · Por sincronizar")
        espera = false
        seLee("3 personas")
    }

    // H75: con otro carrito, el cobro abierto niega la tarjeta de regalo (compara el suyo con el de la pantalla).
    @Test fun `si la cuenta cambia de nombre con el cobro abierto, el carrito es el mismo, y al abrirlo otra vez dice el de ahora`() {
        var abierto by mutableStateOf(true)
        var orden by mutableStateOf("o2")
        var nombre by mutableStateOf("Mesa 4 - 2")
        val vistos = mutableListOf<CartState>()
        compose.setContent {
            if (abierto) vistos += carritoDelCobro(11880, orden, 0, nombre) {
                CartState(items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Cuenta $it", unitPrice = 11880)))
            }
        }
        fun cambia(que: () -> Unit) = compose.runOnIdle(que).also { compose.waitForIdle() }
        cambia { nombre = "Mesa 4" }
        assertEquals("se volvió a pintar con el nombre nuevo", 2, vistos.size)
        assertSame(vistos.first(), vistos.last())
        assertEquals("Cuenta Mesa 4 - 2", vistos.last().items.single().name)
        cambia { abierto = false }; cambia { abierto = true }
        assertEquals("al volver a abrirlo", "Cuenta Mesa 4", vistos.last().items.single().name)
        cambia { orden = "o3"; nombre = "Mesa 4 - 2" }
        assertEquals("el de otra cuenta", "Cuenta Mesa 4 - 2", vistos.last().items.single().name)
    }

    @Test fun `el botón apagado dice por qué`() {
        hoja()
        seLee("Elige los productos que quieres separar.")
        compose.onNodeWithText("Separar y cobrar").assertIsNotEnabled()
        listOf("1× Tacos", "1× Refresco", "1× Pozole").forEach(::tocar)
        seLee("Deja al menos un producto en la cuenta original.")
        compose.onNodeWithText("Separar y cobrar").assertIsNotEnabled()
        noSeLee("Con descuentos")
    }

    @Test fun `mientras separa lo dice y no se puede tocar otra vez`() {
        hoja(separando = true)
        compose.onNodeWithText("Separando…").assertIsNotEnabled()
        tocar("1× Pozole")
        compose.onAllNodes(isToggleable())[2].assertIsNotEnabled().assertIsOff()
        noSeLee("Separar y cobrar")
        noSeLee("Elige")
    }

    @Test fun `sin el importe del SERVIDOR no promete ninguno`() {
        renglones = listOf(TACOS, REFRESCO, POZOLE).map { it.copy(parteCents = null) }
        hoja()
        seLee("$90.00")
        tocar("1× Pozole")
        compose.onNodeWithText("Separar y cobrar").assertIsEnabled()
        noSeLee("Con descuentos")
    }

    @Test fun `sin internet avisa que se cobra en efectivo`() {
        hoja(sinRed = true)
        seLee("Sin internet: se cobra en efectivo y se sube sola al volver la conexión.")
    }

    /** H53: decía «Separar y cobrar $118.80» y la cuenta nueva salía con «falta confirmar su importe». */
    @Test fun `si todavía no se puede cobrar, el botón sólo separa y dice qué falta`() {
        hoja(sinRed = true, seCobraAqui = false)
        compose.onNodeWithText("Separar").assertIsNotEnabled()
        tocar("1× Tacos")
        seLee("Falta confirmar el importe: se separa ahora y se cobra cuando vuelva la conexión.")
        listOf("Separar y cobrar", "Con descuentos", "Sin internet").forEach(::noSeLee)
        compose.onNodeWithText("Separar").assertIsEnabled().performClick()
        assertEquals(listOf("i1"), separados)
    }

    @Test fun `lo que otro aparato se llevó deja de contar`() {
        hoja()
        tocar("1× Refresco"); tocar("1× Pozole")
        renglones = listOf(TACOS, REFRESCO)
        compose.waitForIdle()
        compose.onNodeWithText("Separar y cobrar $39.60").performClick()
        assertEquals(listOf("i2"), separados)
        renglones = listOf(REFRESCO)
        compose.waitForIdle()
        seLee("Deja al menos un producto en la cuenta original.")
    }

    @Test fun `un combo se marca completo con cualquiera de sus piezas`() {
        renglones = listOf(TACOS, REFRESCO.copy(orderPromotionId = "combo"), POZOLE.copy(orderPromotionId = "combo"))
        hoja()
        tocar("1× Pozole")
        compose.onAllNodes(isToggleable())[1].assertIsOn()
        compose.onNodeWithText("Separar y cobrar $128.70").assertIsEnabled()
        tocar("1× Refresco")
        compose.onAllNodes(isToggleable())[2].assertIsOff()
        seLee("Elige los productos que quieres separar.")
    }

    @Test fun `lo por sincronizar sigue marcado cuando sube y ya va con su id`() {
        val porSincronizar = OrderDetailItem("sync:r1:0", "p3", "Pozole", 1, 90.0, 90.0)
        renglones = listOf(TACOS, porSincronizar)
        hoja()
        tocar("1× Pozole")
        renglones = listOf(TACOS, POZOLE.copy(externalId = "sync:r1:0"))
        compose.waitForIdle()
        compose.onNodeWithText("Separar y cobrar $89.10").performClick()
        assertEquals(listOf("i3"), separados)
    }

    @Test fun `si no se pudo la hoja sigue abierta y dice el motivo`() {
        hoja(motivo = "Quita los descuentos antes de separar la cuenta.")
        seLee("Quita los descuentos antes de separar la cuenta.")
        assertNull(separados)
    }

    // MARK: - «Dividir la cuenta»

    private val tocados = mutableListOf<String>()
    private fun dividir(motivo: String?, asientos: Int = 2) = compose.setContent {
        AvoqadoTheme { SplitModesDialog(seatsWithItems = asientos, motivoParaNoSeparar = motivo, onPorArticulo = { tocados += "producto" },
            onPorPuesto = { tocados += "puesto" }, onPartesIguales = { tocados += "partes" }, onDismiss = {}) }
    }

    @Test fun `con algo pendiente, «Por producto» y «Por puesto» van en gris y dicen por qué`() {
        dividir("Esta cuenta ya tiene un cobro registrado: ya no se puede separar.")
        compose.onAllNodesWithText("Esta cuenta ya tiene un cobro registrado: ya no se puede separar.").assertCountEquals(2)
        tocar("Por producto"); tocar("Por puesto")
        assertEquals(emptyList<String>(), tocados)
    }

    @Test fun `sin nada pendiente se pueden tocar, y sin asientos «Por puesto» lo dice primero`() {
        dividir(null)
        tocar("Por producto"); tocar("Por puesto")
        assertEquals(listOf("producto", "puesto"), tocados)
    }

    @Test fun `sin asientos «Por puesto» pide asignarlos`() {
        dividir("Esta cuenta ya tiene un cobro registrado: ya no se puede separar.", asientos = 0)
        seLee("Asigna asientos a los productos para usar esta opción")
    }

    // MARK: - «Cancelar cuenta», en Acciones (H57)

    @Test fun `con efectivo por subir, «Cancelar cuenta» en gris dice por qué y no pregunta nada`() {
        var motivo by mutableStateOf<String?>("Esta cuenta ya tiene pagos registrados")
        compose.setContent {
            AvoqadoTheme { TableActionsPanel(hasPending = false, hasSent = true, motivoParaNoCancelar = motivo, onBlocked = { tocados += it },
                onClearPending = {}, onAnular = { tocados += "cancelar" }, onPrintPreBill = {}, onReprintComandas = {}, onCustomAmount = {}) }
        }
        tocar("Cancelar cuenta")
        assertEquals(listOf("Esta cuenta ya tiene pagos registrados"), tocados)
        motivo = null
        tocar("Cancelar cuenta")
        assertEquals("cancelar", tocados.last())
    }

    @Test fun `mientras deshace, el botón lo dice y no acepta otro toque`() {
        var deshaciendo by mutableStateOf(false)
        compose.setContent {
            AvoqadoTheme { TableActionsPanel(hasPending = false, hasSent = true, onDeshacer = { tocados += "deshacer" }, deshaciendo = deshaciendo,
                onBlocked = { tocados += it }, onClearPending = {}, onAnular = {}, onPrintPreBill = {}, onReprintComandas = {}, onCustomAmount = {}) }
        }
        tocar("Deshacer separación")
        assertEquals(listOf("deshacer"), tocados)
        deshaciendo = true
        compose.waitForIdle()
        noSeLee("Deshacer separación")
        compose.onNodeWithText("Deshaciendo…").assertIsNotEnabled().performClick()
        assertEquals(listOf("deshacer"), tocados)
    }

    // MARK: - «Dividir cuenta», dentro del cobro (H46)

    private fun dividirEnElCobro(motivo: String? = null, alSeparar: (() -> Unit)?) = compose.setContent {
        AvoqadoTheme { SplitPaymentSheet(totalCents = 24750, items = listOf(CartItem(type = CartItemType.CustomAmount, name = "Cuenta Mesa 4", unitPrice = 24750)),
            porProductoApagado = motivo, onPorProducto = alSeparar, onDismiss = {}, onConfirm = { tocados += "cobrar" }) }
    }
    private fun elegirPorProducto() {
        compose.onNodeWithText("Por producto").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    @Test fun `en una mesa, «Por producto» del cobro lleva a separar la cuenta`() {
        dividirEnElCobro { tocados += "separar" }
        elegirPorProducto()
        assertEquals(listOf("separar"), tocados)
        noSeLee("Cuenta Mesa 4")
    }

    @Test fun `en una mesa que ya no se puede separar va en gris y dice por qué`() {
        dividirEnElCobro("Esta cuenta ya tiene un cobro registrado: ya no se puede separar.") { tocados += "separar" }
        seLee("Esta cuenta ya tiene un cobro registrado: ya no se puede separar.")
        compose.onNodeWithText("Por producto").assertIsNotEnabled()
        compose.onNodeWithText("Partes iguales").assertIsEnabled()
    }

    // hz:14c40593:D13: la propina de toda la cuenta se quita al dividir; no en silencio.
    @Test fun `con una propina ya elegida, «Dividir cuenta» dice que se quita`() {
        compose.setContent { AvoqadoTheme { SplitPaymentSheet(totalCents = 7500, items = emptyList(), propinaQueSeQuitaCents = 750, onDismiss = {}, onConfirm = {}) } }
        seLee("Al dividir se quita la propina de $7.50 que ya estaba elegida.")
    }

    @Test fun `sin propina elegida no dice nada de propina`() {
        dividirEnElCobro(alSeparar = null)
        assertEquals(0, compose.onAllNodesWithText("propina", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun `en Cobrar, «Por producto» sigue eligiendo de su lista`() {
        dividirEnElCobro(alSeparar = null)
        elegirPorProducto()
        seLee("Selecciona productos")
        seLee("Cuenta Mesa 4 x1")
    }
}
