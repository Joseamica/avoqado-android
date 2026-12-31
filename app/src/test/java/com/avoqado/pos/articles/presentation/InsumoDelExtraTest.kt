package com.avoqado.pos.articles.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.presentation.modifiers.ModifierDetailSheet
import com.avoqado.pos.articles.presentation.modifiers.unidadesPara
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * hz:00e03653:D6: «Buscar insumo» no enseñaba nada, así que un extra no se podía ligar desde el POS. La hoja, el ViewModel y el
 * repositorio de verdad; sólo el SERVIDOR es de mentira, con la forma exacta de sus respuestas.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1600dp-port")
class InsumoDelExtraTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    // MARK: - El SERVIDOR de mentira

    private val insumos = """{"success":true,"rawMaterials":[
        {"id":"rm-jal","name":"Jalapeño","sku":"CHI-01","gtin":null,"unit":"KILOGRAM","onHand":4.5},
        {"id":"rm-pan","name":"Pan","sku":null,"gtin":null,"unit":"PIECE","onHand":20},
        {"id":"rm-queso","name":"Queso rallado","sku":"LAC-09","gtin":"7501","unit":"GRAM","onHand":1250.5}]}"""

    /** Lo que contesta `raw-materials`; recibe el número de petición (1, 2…). */
    @Volatile private var alPedirInsumos: (Int) -> Pair<Int, String> = { 200 to insumos }
    private val peticiones = AtomicInteger()
    private val guardados = CopyOnWriteArrayList<JsonObject>()

    private val cliente = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val ruta = request.url.encodedPath
        when {
            request.method == "PATCH" -> {
                guardados += Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
                respuesta(request, 200, "{}")
            }
            ruta.endsWith("/inventory/raw-materials") -> alPedirInsumos(peticiones.incrementAndGet()).let { (code, body) -> respuesta(request, code, body) }
            else -> respuesta(request, 200, "[]")
        }
    }.build()

    private fun respuesta(request: Request, code: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("-")
        .body(body.toResponseBody("application/json".toMediaType())).build()

    private val vm: ArticlesViewModel by lazy {
        val storage = mockk<SecureStorage>(relaxed = true) {
            every { venueId } returns "venue-1"
            every { generacion } returns 0L
            every { planSnapshot } returns null
            every { planTier } returns null
            every { planExempt } returns false
        }
        val gates = mockk<RefreshGateFactory> { every { create(any(), any()) } returns RefreshGate(clock = { kotlin.time.Duration.ZERO }) }
        val puesto = mockk<RoleManager>(relaxed = true) { every { puedeEnArticulos(any()) } returns true }
        ArticlesViewModel(ArticlesRepository(storage, cliente, mockk(relaxed = true)), PlanManager(storage), gates, puesto)
    }

    // MARK: - Ayudas

    /** El extra como lo manda el SERVIDOR en `modifier-groups` (los Decimal van como texto). */
    private fun extra(inventario: String = """"rawMaterialId":null,"quantityPerUnit":null,"unit":null,"rawMaterial":null""") =
        Json { ignoreUnknownKeys = true }.decodeFromString<ModifierGroup>(
            """{"id":"g1","name":"Extras","modifiers":[{"id":"m1","name":"Extra queso","price":"10","active":true,"inventoryMode":"ADDITION",$inventario}]}""",
        ).modifiers!!.single()

    private fun ligado(cantidad: String? = "\"30\"", unidad: String? = "\"GRAM\"", unidadDelInsumo: String = "GRAM") = extra(
        """"rawMaterialId":"rm-queso","quantityPerUnit":$cantidad,"unit":$unidad,
           "rawMaterial":{"id":"rm-queso","name":"Queso rallado","unit":"$unidadDelInsumo","currentStock":"1250.5"}""",
    )

    private var cerrada = false

    private fun abrir(inventario: com.avoqado.pos.articles.data.model.ArticleModifier) = rule.setContent {
        AvoqadoTheme { ModifierDetailSheet(groupId = "g1", modifier = inventario, viewModel = vm, onDismiss = { cerrada = true }) }
    }

    private fun campo(etiqueta: String) = rule.onNode(hasSetTextAction() and hasText(etiqueta))
    private fun toca(texto: String) = rule.onNodeWithText(texto).performClick()
    private fun rastrear() = rule.onAllNodes(isToggleable())[1].performClick()
    private fun hay(texto: String) = rule.onAllNodesWithText(texto).fetchSemanticsNodes().isNotEmpty()
    private fun espera(texto: String) = rule.waitUntil(5_000) { hay(texto) }

    private var buscado = "Buscar insumo..."
    private fun busca(texto: String) {
        campo(buscado).performTextReplacement(texto)
        buscado = texto
    }

    private fun guarda(): JsonObject {
        val antes = guardados.size
        toca("Guardar")
        // Sin `waitForIdle` el hilo principal no avanza y la hoja nunca se entera de la respuesta.
        rule.waitUntil(5_000) { rule.waitForIdle(); guardados.size > antes && cerrada }
        return guardados.last()
    }

    private fun JsonObject.texto(campo: String) = (this[campo] as? JsonPrimitive)?.content
    private fun JsonObject.numero(campo: String) = texto(campo)?.toDouble()

    /**
     * Auditoría r1 (H2): lo que la hoja trae puede ser viejo. Si el panel cambió 30 g por 0.03 kg, mandar el 30 al cambiar sólo el
     * precio dejaba 30 kg por venta; y si ligó un insumo mientras tanto, mandar `null` lo borraba.
     */
    private fun sinTocarElInventario(guardado: JsonObject) =
        assertEquals(emptySet<String>(), guardado.keys intersect setOf("rawMaterialId", "inventoryMode", "quantityPerUnit", "unit"))

    // MARK: - Buscar

    @Test fun `se busca, se elige y el extra queda ligado con su cantidad`() {
        abrir(extra())
        rastrear()
        busca("QUESO")
        espera("Queso rallado")
        assertFalse(hay("Pan"))
        toca("Queso rallado")
        rule.onNodeWithText("Stock: 1250.5 g").assertIsDisplayed()
        campo("Cantidad por uso").performTextReplacement("30")

        val guardado = guarda()
        assertEquals("rm-queso", guardado.texto("rawMaterialId"))
        assertEquals(30.0, guardado.numero("quantityPerUnit")!!, 0.0)
        assertEquals("GRAM", guardado.texto("unit"))
    }

    @Test fun `encuentra sin acento y por SKU`() {
        abrir(extra())
        rastrear()
        busca("jalapeno")
        espera("Jalapeño")
        busca("lac-0")
        espera("Queso rallado")
        assertFalse(hay("Jalapeño"))
        assertEquals("El SERVIDOR siempre manda todos: basta pedirlos una vez", 1, peticiones.get())
    }

    @Test fun `con una letra no sale lista ni aviso`() {
        abrir(extra())
        rastrear()
        busca("queso")
        espera("Queso rallado")
        busca("q")
        rule.waitForIdle()
        assertFalse(hay("Queso rallado"))
        assertFalse(hay("No hay insumos con «q»."))
    }

    @Test fun `una lista larga se recorre hasta el ultimo`() {
        val muchos = (10..69).joinToString(",") { """{"id":"rm$it","name":"Salsa $it","sku":null,"gtin":null,"unit":"GRAM","onHand":1}""" }
        alPedirInsumos = { 200 to """{"success":true,"rawMaterials":[$muchos]}""" }
        abrir(extra())
        rastrear()
        busca("salsa")
        espera("Salsa 10")
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Salsa 69"))
        toca("Salsa 69")
        campo("Cantidad por uso").assertIsDisplayed()
    }

    // MARK: - Lo que dice cuando no hay lista

    @Test fun `sin coincidencias lo dice`() {
        abrir(extra())
        rastrear()
        busca("tocino")
        espera("No hay insumos con «tocino».")
    }

    @Test fun `sin red lo dice y al volver basta seguir escribiendo`() {
        alPedirInsumos = { throw UnknownHostException("Unable to resolve host") }
        abrir(extra())
        rastrear()
        busca("que")
        espera("Sin conexión. Revisa la red e inténtalo de nuevo.")

        alPedirInsumos = { 200 to insumos }
        busca("ques")
        espera("Queso rallado")
        assertFalse(hay("Sin conexión. Revisa la red e inténtalo de nuevo."))
    }

    @Test fun `si el servidor falla o contesta otra cosa no dice que no hay insumos`() {
        alPedirInsumos = { n -> if (n == 1) 502 to "<html>Bad Gateway</html>" else 200 to """{"login":true}""" }
        abrir(extra())
        rastrear()
        busca("que")
        espera("No se pudieron cargar los insumos. Inténtalo de nuevo.")
        busca("ques")
        rule.waitUntil(5_000) { peticiones.get() == 2 }
        espera("No se pudieron cargar los insumos. Inténtalo de nuevo.")
    }

    @Test fun `la respuesta vieja no pisa a la busqueda nueva`() {
        val suelta = CountDownLatch(1)
        alPedirInsumos = { n -> if (n == 1) suelta.await(5, TimeUnit.SECONDS); 200 to insumos }
        abrir(extra())
        rastrear()
        busca("queso")
        espera("Buscando…")
        busca("pan")
        suelta.countDown()
        espera("Pan")
        rule.waitForIdle()
        assertFalse(hay("Queso rallado"))
    }

    // MARK: - La cantidad

    @Test fun `con insumo elegido y sin cantidad no se guarda`() {
        abrir(extra())
        rastrear()
        busca("queso")
        espera("Queso rallado")
        toca("Queso rallado")
        listOf("", "0", "0.0").forEach { cantidad ->
            rule.onNode(hasSetTextAction() and hasText("Cantidad por uso")).performTextReplacement(cantidad)
            toca("Guardar")
            rule.onNodeWithText("Escribe la cantidad por uso de «Queso rallado»: tiene que ser mayor a 0.").assertIsDisplayed()
            toca("Entendido")
        }
        assertTrue(guardados.isEmpty())
    }

    @Test fun `al cambiar a un insumo con otra unidad la cantidad vieja no se queda`() {
        abrir(ligado())
        rule.onNodeWithContentDescription("Quitar insumo").performClick()
        busca("jala")
        espera("Jalapeño")
        toca("Jalapeño")
        // 30 g de queso no son 30 kg de jalapeño.
        assertFalse(hay("30.0"))
        toca("Guardar")
        rule.onNodeWithText("Escribe la cantidad por uso de «Jalapeño»: tiene que ser mayor a 0.").assertIsDisplayed()
        toca("Entendido")
        campo("Cantidad por uso").performTextReplacement("0.05")

        val guardado = guarda()
        assertEquals("rm-jal", guardado.texto("rawMaterialId"))
        assertEquals(0.05, guardado.numero("quantityPerUnit")!!, 0.0)
        assertEquals("KILOGRAM", guardado.texto("unit"))
    }

    /** El SERVIDOR no acepta PIECE en un extra, y sin mandar nada conserva la unidad del insumo anterior: `null` = la del propio insumo. */
    @Test fun `un insumo por pieza no hereda la unidad del anterior`() {
        abrir(ligado())
        rule.onNodeWithContentDescription("Quitar insumo").performClick()
        busca("pan")
        espera("Pan")
        toca("Pan")
        rule.onNodeWithText("Pieza (pza)").assertIsDisplayed()
        campo("Cantidad por uso").performTextReplacement("2")

        val guardado = guarda()
        assertEquals("rm-pan", guardado.texto("rawMaterialId"))
        assertEquals(2.0, guardado.numero("quantityPerUnit")!!, 0.0)
        assertEquals(JsonNull, guardado["unit"])
    }

    /** hz:212e7ce1:D2 (Codex r1 #6): quedó como se abrió. Si mandara el inventario vacío, borraría el insumo que el panel ligó mientras tanto. */
    @Test fun `elegir un insumo y arrepentirse no toca el inventario`() {
        abrir(extra())
        rastrear()
        busca("queso")
        espera("Queso rallado")
        toca("Queso rallado")
        rastrear()
        campo("10.0").performTextReplacement("12")
        sinTocarElInventario(guarda())
    }

    /** Codex r2 #4: 30.00 es lo mismo que 30.0; mandarlo regresaba la cantidad que el panel corrigió mientras tanto. */
    @Test fun `escribir la misma cantidad con otros decimales no toca el inventario`() {
        abrir(ligado())
        campo("30.0").performTextReplacement("30.00")
        campo("10.0").performTextReplacement("12")
        sinTocarElInventario(guarda())
    }

    // MARK: - Reabrir un extra ya ligado

    @Test fun `al reabrir se ve el insumo, su cantidad y su unidad`() {
        abrir(ligado())
        rule.onNodeWithText("Queso rallado").assertIsDisplayed()
        campo("30.0").assertIsDisplayed()
        rule.onNodeWithText("Gramo (g)").assertIsDisplayed()
        assertEquals("No hace falta la red para verlo", 0, peticiones.get())
    }

    @Test fun `la unidad que la app no ofrece se ve en espanol y se conserva`() {
        abrir(ligado(cantidad = "\"0.5\"", unidad = "\"CUP\"", unidadDelInsumo = "MILLILITER"))
        rule.onNodeWithText("taza").assertIsDisplayed()
        campo("10.0").performTextReplacement("12")
        val guardado = guarda()
        sinTocarElInventario(guardado)
    }

    @Test fun `cambiar solo el precio conserva la liga aunque no haya red`() {
        alPedirInsumos = { throw UnknownHostException("Unable to resolve host") }
        abrir(ligado())
        campo("10.0").performTextReplacement("12.5")

        val guardado = guarda()
        assertEquals(12.5, guardado.numero("price")!!, 0.0)
        sinTocarElInventario(guardado)
    }

    /** Buscar sin elegir tampoco cambia la liga, ni con la lista cargada y el insumo fuera de ella. */
    @Test fun `si el insumo ligado no se puede ver, el precio se guarda sin pedir cantidad y sin tocar la liga`() {
        abrir(extra(""""rawMaterialId":"rm-borrado","quantityPerUnit":null,"unit":"GRAM","rawMaterial":null"""))
        busca("tocino")
        rule.waitUntil(5_000) { peticiones.get() == 1 }
        campo("10.0").performTextReplacement("12.5")

        val guardado = guarda()
        assertEquals(12.5, guardado.numero("price")!!, 0.0)
        sinTocarElInventario(guardado)
    }

    @Test fun `quitar el insumo de un extra ligado si lo desliga`() {
        abrir(ligado())
        rule.onNodeWithContentDescription("Quitar insumo").performClick()
        val guardado = guarda()
        assertEquals(JsonNull, guardado["rawMaterialId"])
        assertEquals(JsonNull, guardado["quantityPerUnit"])
    }

    @Test fun `un extra ligado sin cantidad guarda el precio, y la pide si se toca su inventario`() {
        abrir(ligado(cantidad = null))
        campo("10.0").performTextReplacement("12.5")
        sinTocarElInventario(guarda())
        cerrada = false
        guardados.clear()
        toca("Sustitución")
        toca("Guardar")
        rule.onNodeWithText("Escribe la cantidad por uso de «Queso rallado»: tiene que ser mayor a 0.").assertIsDisplayed()
        assertTrue(guardados.isEmpty())
        toca("Entendido")
        campo("Cantidad por uso").performTextReplacement("30")
        assertEquals(30.0, guarda().numero("quantityPerUnit")!!, 0.0)
    }

    // MARK: - Auditoría r1

    @Test fun `un extra sin insumo guarda el precio sin borrar la liga que hizo el panel`() {
        abrir(extra())
        campo("10.0").performTextReplacement("12.5")
        sinTocarElInventario(guarda())
    }

    @Test fun `al cambiar la cantidad viajan juntas la cantidad y la unidad que se ven`() {
        abrir(ligado())
        campo("30.0").performTextReplacement("40")
        val guardado = guarda()
        assertEquals("rm-queso", guardado.texto("rawMaterialId"))
        assertEquals(40.0, guardado.numero("quantityPerUnit")!!, 0.0)
        assertEquals("GRAM", guardado.texto("unit"))
        assertEquals("ADDITION", guardado.texto("inventoryMode"))
    }

    /** H1: una onza (peso) de un jarabe en ml se guardaba y no descontaba nunca. */
    @Test fun `solo ofrece las unidades que sirven para el insumo`() {
        abrir(ligado(cantidad = "\"10\"", unidad = "\"MILLILITER\"", unidadDelInsumo = "MILLILITER"))
        toca("Mililitro (ml)")
        espera("Litro (L)")
        listOf("Unidad (u)", "Pieza (pza)", "Kilogramo (kg)", "Gramo (g)", "Onza (oz)", "Libra (lb)", "Docena (doc)")
            .forEach { assertFalse(it, hay(it)) }
        toca("Litro (L)")
        assertEquals("LITER", guarda().texto("unit"))
    }

    @Test fun `un insumo por kilo no ofrece Unidad ni litros`() {
        abrir(ligado(unidadDelInsumo = "KILOGRAM"))
        toca("Gramo (g)")
        espera("Kilogramo (kg)")
        assertTrue(hay("Onza (oz)"))
        listOf("Unidad (u)", "Litro (L)", "Docena (doc)").forEach { assertFalse(it, hay(it)) }
    }

    @Test fun `una unidad guardada que no sirve se dice al cambiar la cantidad`() {
        abrir(ligado(unidad = "\"OUNCE\"", unidadDelInsumo = "MILLILITER"))
        campo("30.0").performTextReplacement("40")
        toca("Guardar")
        rule.onNodeWithText("La unidad no sirve para «Queso rallado»: elige otra de la lista.").assertIsDisplayed()
        assertTrue(guardados.isEmpty())
    }

    @Test fun `buscar sin elegir no se guarda como si rastreara`() {
        abrir(extra())
        rastrear()
        busca("queso")
        espera("Queso rallado")
        toca("Guardar")
        rule.onNodeWithText("Elige de la lista el insumo de este extra. Si no lleva, apaga «Rastrear inventario».").assertIsDisplayed()
        assertTrue(guardados.isEmpty())
    }

    /** El panel no puede guardar «Pieza» en un extra: le pone «Unidad», que es lo mismo. */
    @Test fun `un insumo por pieza que el panel ligo en Unidad se puede cambiar`() {
        abrir(ligado(cantidad = "\"1\"", unidad = "\"UNIT\"", unidadDelInsumo = "PIECE"))
        campo("1.0").performTextReplacement("2")
        val guardado = guarda()
        assertEquals(2.0, guardado.numero("quantityPerUnit")!!, 0.0)
        assertEquals("UNIT", guardado.texto("unit"))
    }

    @Test fun `rastrear prendido sin elegir insumo no se guarda apagado`() {
        abrir(extra())
        rastrear()
        toca("Guardar")
        rule.onNodeWithText("Elige de la lista el insumo de este extra. Si no lleva, apaga «Rastrear inventario».").assertIsDisplayed()
        assertTrue(guardados.isEmpty())
    }

    /** Auditoría r2: para el SERVIDOR una caja vale 1 unidad: «1 Unidad» de «Vasos» por caja descontaba la caja entera. */
    @Test fun `un insumo por caja no ofrece Unidad, y la que puso el panel se ve como caja`() {
        abrir(ligado(cantidad = "\"1\"", unidad = "\"UNIT\"", unidadDelInsumo = "BOX"))
        assertFalse(hay("Unidad (u)"))
        toca("caja")
        rule.waitForIdle()
        assertFalse(hay("Unidad (u)"))
        campo("1.0").performTextReplacement("2")
        assertEquals("descuenta en la del insumo", JsonNull, guarda()["unit"])
    }

    /**
     * Auditorías r2 y r3: el SERVIDOR cuenta 1 caja, bolsa, botella, lata o frasco como 1 «Unidad», así que ofrecerla descontaba el
     * envase entero. Se recorren TODAS las unidades del SERVIDOR (`Unit` de Prisma, 23-dic): «Unidad» sólo donde sabe las piezas.
     */
    @Test fun `Unidad solo se ofrece donde el servidor sabe cuantas piezas trae`() {
        val todas = listOf(
            "MILLIGRAM", "GRAM", "KILOGRAM", "TON", "OUNCE", "POUND", "MILLILITER", "LITER", "TEASPOON", "TABLESPOON", "FLUID_OUNCE",
            "CUP", "PINT", "QUART", "GALLON", "UNIT", "PIECE", "DOZEN", "CASE", "BOX", "BAG", "BOTTLE", "CAN", "JAR", "MILLIMETER",
            "CENTIMETER", "METER", "INCH", "FOOT", "CELSIUS", "FAHRENHEIT", "MINUTE", "HOUR", "DAY",
        )
        assertEquals(setOf("UNIT", "PIECE", "DOZEN", "CASE"), todas.filter { "UNIT" in unidadesPara(it) }.toSet())
        assertTrue("la del insumo siempre va, y primero", todas.all { unidadesPara(it).first() == it })
    }
}
