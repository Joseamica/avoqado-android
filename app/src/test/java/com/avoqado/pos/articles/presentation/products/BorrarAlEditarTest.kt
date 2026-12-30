package com.avoqado.pos.articles.presentation.products

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:8241b8ca:D6: borrar «Costo», «Código de barras» o «Descripción» al editar no se mandaba y decía «¡Producto actualizado!».
 * Borrar es `null` explícito; lo que no se toca no puede cambiar: ni viaja (hz:e8fc64b1:D7), porque una ficha abierta hace rato
 * regresaba el precio y el costo que otra persona acababa de cambiar en el panel.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class BorrarAlEditarTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val completo = ArticleProduct(
        id = "p1", name = "Agua", description = "Botella de 600 ml", gtin = "7501000000001", price = 20.0, cost = 8.5,
    )

    private val enviados = mutableListOf<String>()
    private var cierres = 0
    private var sinCostos = false
    private var abierta by mutableStateOf(true)

    /** Abre la ficha real, con su ViewModel real. El SERVIDOR contesta [respuestas], en orden (la última se repite). */
    private fun abrir(producto: ArticleProduct?, vararg respuestas: Boolean = booleanArrayOf(true)) {
        val repository = mockk<ArticlesRepository>(relaxed = true) {
            every { categories } returns MutableStateFlow(emptyList())
            every { errorMessage } returns MutableStateFlow(null)
            every { lecturas } returns MutableStateFlow(emptyMap())
            every { listasNegadas } returns MutableStateFlow(emptySet())
            coEvery { updateProduct("p1", capture(enviados)) } returnsMany respuestas.toList()
        }
        val vm = ArticlesViewModel(
            repository,
            mockk<PlanManager>(relaxed = true),
            mockk<RefreshGateFactory>(relaxed = true),
            mockk<RoleManager>(relaxed = true) { every { puedeEnArticulos(any()) } returns true; every { ocultaCostos } answers { sinCostos } },
        )
        rule.setContent {
            AvoqadoTheme { if (abierta) ProductDetailView(product = producto, viewModel = vm, onDismiss = { cierres++; abierta = false }) }
        }
    }

    private fun tocarGuardar() {
        rule.onNodeWithText("Guardar").performClick()
        rule.waitForIdle()
    }

    /** Abre la ficha, deja que [editar] toque los campos, guarda y devuelve lo que se mandó. */
    private fun guardar(producto: ArticleProduct, editar: () -> Unit): JsonObject {
        abrir(producto)
        editar()
        tocarGuardar()
        return Json.parseToJsonElement(enviados.single()).jsonObject
    }

    private fun json(texto: String) = Json.parseToJsonElement(texto)

    private fun campo(etiqueta: String) = rule.onNode(hasSetTextAction() and hasText(etiqueta))

    /** Toca cada texto de la lista, bajando hasta él. */
    private fun elegir(vararg textos: String) = textos.forEachIndexed { i, texto ->
        if (i == 0) rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(texto))
        rule.onNodeWithText(texto).performClick()
        rule.waitForIdle()
    }

    /** 0 = «Rastrear inventario», 1 = «Activo». */
    private fun interruptor(cual: Int): SemanticsNodeInteraction {
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Activo"))
        return rule.onAllNodes(isToggleable())[cual]
    }

    @Test fun `borrar costo, código y descripción los manda como null`() {
        val json = guardar(completo) {
            campo("Costo").performTextClearance()
            campo("Código de barras").performTextClearance()
            campo("Descripción (opcional)").performTextClearance()
        }

        assertEquals(JsonNull, json["cost"])
        assertEquals(JsonNull, json["gtin"])
        assertEquals(JsonNull, json["description"])
    }

    /** hz:e255fb63:D1: sin red el catálogo guardado todavía trae el costo que bajó un gerente: ni se pinta ni se manda. */
    @Test fun `quien no ve costos no ve el campo y editar el precio no manda costo`() {
        sinCostos = true
        val json = guardar(completo) {
            campo("Costo").assertDoesNotExist()
            rule.onNodeWithText("8.5", substring = true).assertDoesNotExist()
            campo("Precio").performTextReplacement("25")
        }

        assertEquals(setOf("price"), json.keys)
    }

    /** Le quitan la casilla con la ficha abierta y un costo ya tecleado: el costo no viaja y lo demás sí se guarda. */
    @Test fun `si deja de ver costos con la ficha abierta, el costo tecleado no viaja`() {
        val json = guardar(completo) {
            campo("Costo").performTextReplacement("9")
            sinCostos = true
            campo("Precio").performTextReplacement("25")
        }

        assertEquals(setOf("price"), json.keys)
    }

    @Test fun `un costo mal escrito que ya no se ve no impide guardar`() {
        val json = guardar(completo) {
            campo("Costo").performTextReplacement("1,250")
            sinCostos = true
            campo("Precio").performTextReplacement("25")
        }

        assertEquals(setOf("price"), json.keys)
    }

    /** Un producto con todo puesto, y con lo que la ficha enseña distinto de como llegó (tipo que ANDROID no conoce, sin unidad). */
    private val conTodo = completo.copy(
        type = "RETAIL", sku = "AG-1", active = false, trackInventory = true, inventoryMethod = "RECIPE", unit = null,
        categoryId = "c1", durationMinutes = 30, soldByWeight = false,
    )

    @Test fun `cambiar sólo la descripción manda sólo la descripción`() {
        val json = guardar(conTodo) { campo("Descripción (opcional)").performTextReplacement("Fría") }

        assertEquals(json("""{"description":"Fría"}"""), json)
    }

    @Test fun `el precio, el costo y la unidad dicen con qué forma de venta se vieron`() {
        val json = guardar(conTodo) { campo("Precio").performTextReplacement("28") }

        assertEquals(json("""{"price":28.0,"expectedSoldByWeight":false}"""), json)
    }

    @Test fun `con un SERVIDOR viejo, que no dice la forma de venta, el precio viaja solo`() {
        val json = guardar(conTodo.copy(soldByWeight = null)) { campo("Precio").performTextReplacement("28") }

        assertEquals(json("""{"price":28.0}"""), json)
    }

    @Test fun `sin tocar nada, Guardar cierra y no manda nada`() {
        abrir(conTodo)
        tocarGuardar()

        assertEquals(emptyList<String>(), enviados)
        assertEquals(1, cierres)
    }

    @Test fun `apagar el inventario manda sólo eso`() {
        val apagado = guardar(conTodo) { interruptor(0).performClick() }
        assertEquals(json("""{"trackInventory":false}"""), apagado)
    }

    @Test fun `prender el inventario manda también el método y la unidad`() {
        val prendido = guardar(conTodo.copy(trackInventory = false, inventoryMethod = null)) { interruptor(0).performClick() }
        assertEquals(json("""{"trackInventory":true,"inventoryMethod":"QUANTITY","unit":"UNIT","expectedSoldByWeight":false}"""), prendido)
    }

    @Test fun `prender Activo manda sólo eso`() {
        val json = guardar(conTodo) { interruptor(1).performClick() }
        assertEquals(json("""{"active":true}"""), json)
    }

    /** Se perdió la respuesta de «$28»: el SERVIDOR pudo guardarlo. Regresarlo a $20 tiene que viajar aunque sea lo que traía la ficha. */
    @Test fun `lo que viajó en un guardado que falló se vuelve a mandar como se ve`() {
        abrir(conTodo, false, true)
        campo("Precio").performTextReplacement("28")
        tocarGuardar()
        rule.onNodeWithText("Entendido").performClick()
        campo("Precio").performTextReplacement("20")
        campo("Nombre").performTextReplacement("Agua natural")
        tocarGuardar()

        assertEquals(json("""{"name":"Agua natural","price":20.0,"expectedSoldByWeight":false}"""), json(enviados.last()))
        assertEquals(1, cierres)
    }

    /** Codex r1 #1: cerrada con la X y vuelta a abrir (con el mismo producto de la lista), lo que quedó en duda ya no se manda. */
    @Test fun `cerrar la ficha olvida lo que quedó en duda`() {
        abrir(conTodo, false, true)
        campo("Precio").performTextReplacement("28")
        tocarGuardar()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithContentDescription("Cerrar").performClick()
        rule.waitForIdle()
        abierta = true
        rule.waitForIdle()
        tocarGuardar()

        assertEquals(1, enviados.size)
        assertEquals(2, cierres)
    }

    /** Codex r1 #2: con «Por receta» la unidad no se ve; mandarla cambiaría algo que nadie eligió. */
    @Test fun `prender el inventario por receta no manda una unidad que no se ve`() {
        val json = guardar(conTodo.copy(trackInventory = false, inventoryMethod = null)) {
            interruptor(0).performClick()
            elegir("Por receta")
        }
        assertEquals(json("""{"trackInventory":true,"inventoryMethod":"RECIPE"}"""), json)
    }

    /** Codex r2 #1: «Litro» quedó en duda y luego se escondió con «Por receta»; reenviarla devolvía la unidad de antes sin enseñarla. */
    @Test fun `lo que quedó en duda y ya no se ve no se vuelve a mandar`() {
        abrir(conTodo.copy(inventoryMethod = "QUANTITY", unit = "PIECE"), false, true)
        elegir("Pieza (pza)", "Litro (L)")
        tocarGuardar()
        rule.onNodeWithText("Entendido").performClick()
        elegir("Por receta")
        tocarGuardar()

        assertEquals("LITER", json(enviados.first()).jsonObject["unit"]?.jsonPrimitive?.content)
        assertEquals(json("""{"trackInventory":true,"inventoryMethod":"RECIPE"}"""), json(enviados.last()))
    }

    @Test fun `la duración en duda no se vuelve a mandar si dejó de ser un servicio de cita`() {
        abrir(conTodo.copy(type = "APPOINTMENTS_SERVICE", trackInventory = false), false, true)
        campo("Duración (minutos)").performTextReplacement("45")
        tocarGuardar()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("Servicio de cita").performClick()
        rule.onNodeWithText("Regular").performClick()
        tocarGuardar()

        assertEquals(json("""{"durationMinutes":45}"""), json(enviados.first()))
        assertEquals(json("""{"type":"REGULAR"}"""), json(enviados.last()))
    }

    @Test fun `vaciar el SKU no se puede guardar, y lo dice`() {
        abrir(conTodo)
        campo("SKU").performTextReplacement("")
        tocarGuardar()

        rule.onNodeWithText("Escribe el SKU del producto.").assertExists()
        assertEquals(emptyList<String>(), enviados)
        assertEquals(0, cierres)
    }

    @Test fun `lo que va por kilo lo dice en el precio y en el costo`() {
        abrir(conTodo.copy(soldByWeight = true))

        campo("Precio por kilo").assertExists()
        campo("Costo por kilo").assertExists()
    }

    @Test fun `lo que la ficha no traía y sigue vacío no se manda`() {
        val json = guardar(ArticleProduct(id = "p1", name = "Agua", description = "", price = 20.0)) {
            campo("Nombre").performTextReplacement("Agua natural")
        }

        assertFalse(json.containsKey("cost"))
        assertFalse(json.containsKey("gtin"))
        assertFalse(json.containsKey("description"))
    }
}
