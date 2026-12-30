package com.avoqado.pos.articles.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_GUARDO
import com.avoqado.pos.articles.data.model.AdminCoupon
import com.avoqado.pos.articles.data.model.AdminDiscount
import com.avoqado.pos.articles.data.model.ArticleCategory
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.ArticleProduct
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.data.model.CreditPack
import com.avoqado.pos.articles.data.model.CreditPackItem
import com.avoqado.pos.articles.data.model.ModifierGroup
import com.avoqado.pos.articles.data.model.RawMaterial
import com.avoqado.pos.articles.presentation.categories.CategoryFormSheet
import com.avoqado.pos.articles.presentation.coupons.CouponFormSheet
import com.avoqado.pos.articles.presentation.creditpacks.AVISO_PAQUETE_PRODUCTOS_EN_DUDA
import com.avoqado.pos.articles.presentation.creditpacks.CreditPackFormSheet
import com.avoqado.pos.articles.presentation.discounts.DiscountFormSheet
import com.avoqado.pos.articles.presentation.modifiers.ModifierDetailSheet
import com.avoqado.pos.articles.presentation.modifiers.ModifierGroupFormSheet
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * hz:212e7ce1:D2: las hojas de categoría, grupo, extra, cupón, descuento y paquete mandaban la ficha entera; una hoja abierta con datos
 * viejos regresaba lo que otra persona acababa de cambiar en el panel. Lo que no se toca no viaja (como el artículo, hz:e8fc64b1:D7).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h2400dp-port")
class FichasSoloLoQueCambioTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** «quién {lo que se mandó}», en orden. */
    private val enviados = mutableListOf<String>()
    private var cierres = 0

    /** Lo que contesta el SERVIDOR, en orden; al acabarse, todo entra. */
    private val respuestas = ArrayDeque<Boolean>()

    private fun manda(quien: String, datos: String): Boolean {
        enviados += "$quien $datos"
        return (respuestas.removeFirstOrNull() ?: true).also { if (!it) motivo.value = motivos.removeFirstOrNull() }
    }

    /** Por qué falló, en orden, junto con el `false` de [respuestas]. */
    private val motivos = ArrayDeque<String>()
    private val motivo = MutableStateFlow<String?>(null)

    private val negadas = MutableStateFlow<Set<ArticleSection>>(emptySet())

    private val repository = mockk<ArticlesRepository>(relaxed = true) {
        every { products } returns MutableStateFlow(listOf(ArticleProduct("lagree", "Lagree"), ArticleProduct("shake", "Shake")))
        every { categories } returns MutableStateFlow(listOf(ArticleCategory("c1", "Bebidas"), ArticleCategory("c2", "Postres")))
        every { modifierGroups } returns MutableStateFlow(emptyList())
        every { discounts } returns MutableStateFlow(emptyList())
        every { errorMessage } returns motivo
        every { setError(any()) } answers { motivo.value = firstArg() }
        every { clearError() } answers { motivo.value = null }
        every { isLoading } returns MutableStateFlow(false)
        every { lecturas } returns MutableStateFlow(emptyMap())
        every { listasNegadas } returns negadas
        coEvery { updateCategory("c1", any()) } answers { manda("categoria", secondArg()) }
        coEvery { updateModifierGroup("g1", any()) } answers { manda("grupo", secondArg()) }
        coEvery { updateModifier("g1", any(), any()) } answers { manda(secondArg(), thirdArg()) }
        coEvery { updateDiscount("d1", any()) } answers { manda("descuento", secondArg()) }
        coEvery { updateCoupon("k1", any()) } answers { manda("cupon", secondArg()) }
        coEvery { updateCreditPack("p1", any()) } answers { manda("paquete", secondArg()) }
    }

    private val vm by lazy {
        ArticlesViewModel(
            repository,
            mockk<PlanManager>(relaxed = true),
            mockk<RefreshGateFactory>(relaxed = true),
            mockk<RoleManager>(relaxed = true) {
                every { puedeEnArticulos(any()) } returns true
                every { canReadMenu } returns true
            },
        )
    }

    private fun abrir(hoja: @Composable (ArticlesViewModel, () -> Unit) -> Unit) {
        rule.setContent { AvoqadoTheme { hoja(vm) { cierres++ } } }
    }

    private fun guardar() {
        rule.onNodeWithText("Guardar").performClick()
        rule.waitForIdle()
    }

    /** «Guardar» y, como falló, «Entendido»: la hoja sigue abierta. */
    private fun guardarYFalla() {
        guardar()
        rule.onNodeWithText("Entendido").performClick()
        rule.waitForIdle()
    }

    /** El SERVIDOR contesta que este puesto ya no ve el menú, con la hoja abierta. */
    private fun perderElMenu() {
        negadas.value = setOf(ArticleSection.CATEGORIES)
        rule.waitForIdle()
    }

    private fun escribir(etiqueta: String, texto: String, cual: Int = 0) {
        rule.onAllNodes(hasSetTextAction() and hasText(etiqueta))[cual].performTextReplacement(texto)
        rule.waitForIdle()
    }

    private fun tocar(texto: String) {
        rule.onNodeWithText(texto).performClick()
        rule.waitForIdle()
    }

    private fun interruptor(cual: Int) {
        rule.onAllNodes(isToggleable())[cual].performClick()
        rule.waitForIdle()
    }

    /** Lo mandado, sin que importe el orden de las llaves. */
    private fun seMando(vararg esperado: String) = assertEquals(esperado.map(::leido), enviados.map(::leido))

    private fun leido(renglon: String) = renglon.substringBefore(' ') to Json.parseToJsonElement(renglon.substringAfter(' '))

    // MARK: - Categoría

    private val bebidas = ArticleCategory("c1", "Bebidas", color = "#EF4444", description = "Frías")

    @Test fun `categoria - cambiar la descripcion manda solo la descripcion`() {
        abrir { vm, cerrar -> CategoryFormSheet(bebidas, vm, cerrar) }
        escribir("Descripción (opcional)", "Calientes")
        guardar()
        seMando("""categoria {"description":"Calientes"}""")
    }

    @Test fun `categoria - sin tocar nada cierra y no manda nada`() {
        abrir { vm, cerrar -> CategoryFormSheet(bebidas, vm, cerrar) }
        guardar()
        seMando()
        assertEquals(1, cierres)
    }

    // MARK: - Cupón

    private val verano = AdminCoupon("k1", discountId = "d1", code = "VERANO", maxUses = 100, maxUsesPerCustomer = 1, active = true)

    @Test fun `cupon - cambiar el codigo no regresa el tope que otra persona cambio`() {
        abrir { vm, cerrar -> CouponFormSheet(verano, vm, cerrar) }
        escribir("Código", "verano27")
        guardar()
        seMando("""cupon {"code":"VERANO27"}""")
    }

    /** hz:212e7ce1:D2 (Codex r1 #7): el SERVIDOR quita los espacios de las orillas; el código que quedó igual no regresa el viejo. */
    @Test fun `un espacio al final no cuenta como cambio`() {
        var hoja by mutableStateOf(0)
        abrir { vm, cerrar ->
            when (hoja) {
                0 -> CouponFormSheet(verano, vm, cerrar)
                1 -> DiscountFormSheet(buenFin, vm, cerrar)
                2 -> CategoryFormSheet(bebidas, vm, cerrar)
                3 -> CreditPackFormSheet(diezClases, vm, cerrar)
                else -> ModifierGroupFormSheet(leches, vm, cerrar)
            }
        }
        listOf("Código" to "verano ", "Nombre del descuento" to "Buen Fin ", "Nombre de la categoría" to "Bebidas ", "Nombre" to " 10 clases", "Nombre del grupo (ej: Tamaño)" to "Leches ")
            .forEachIndexed { i, (etiqueta, texto) ->
                hoja = i
                rule.waitForIdle()
                escribir(etiqueta, texto)
                guardar()
            }
        seMando()
        assertEquals(5, cierres)
    }

    @Test fun `cupon - vaciar un limite lo quita y no toca el otro`() {
        abrir { vm, cerrar -> CouponFormSheet(verano, vm, cerrar) }
        escribir("Usos totales", "")
        guardar()
        seMando("""cupon {"maxUses":null}""")
    }

    @Test fun `cupon - lo que viajo en un guardado que fallo se vuelve a mandar como se ve, y se relee la lista`() {
        respuestas += false
        abrir { vm, cerrar -> CouponFormSheet(verano, vm, cerrar) }
        escribir("Usos totales", "200")
        guardarYFalla()
        coVerify(exactly = 1) { repository.fetchCoupons() }
        escribir("Usos totales", "100")
        interruptor(0)
        guardar()
        seMando("""cupon {"maxUses":200}""", """cupon {"maxUses":100,"active":false}""")
        assertEquals(1, cierres)
    }

    // MARK: - Descuento

    private val buenFin = AdminDiscount("d1", name = "Buen Fin", type = "PERCENTAGE", value = 10.0, scope = "ORDER", active = true, requiresApproval = false)

    @Test fun `descuento - corregir el nombre no regresa el porcentaje`() {
        abrir { vm, cerrar -> DiscountFormSheet(buenFin, vm, cerrar) }
        escribir("Nombre del descuento", "Buen Fin 2027")
        guardar()
        seMando("""descuento {"name":"Buen Fin 2027"}""")
    }

    /** 15 no dice si es % o pesos: si otra persona lo pasó a monto fijo, sólo el número lo volvería $15 (como el panel, hz:ca356e9f:D1). */
    @Test fun `descuento - el numero viaja con su tipo, y el tipo con su numero`() {
        abrir { vm, cerrar -> DiscountFormSheet(buenFin, vm, cerrar) }
        escribir("Porcentaje", "15")
        guardar()
        seMando("""descuento {"type":"PERCENTAGE","value":15.0}""")
    }

    @Test fun `descuento - una cortesia guardada con otro numero no lo manda si nadie lo toco`() {
        abrir { vm, cerrar -> DiscountFormSheet(buenFin.copy(type = "COMP", value = 50.0), vm, cerrar) }
        escribir("Nombre del descuento", "Casa")
        guardar()
        seMando("""descuento {"name":"Casa"}""")
    }

    @Test fun `descuento - el alcance que viajo en un guardado que fallo se vuelve a mandar como se ve`() {
        respuestas += false
        abrir { vm, cerrar -> DiscountFormSheet(buenFin.copy(scope = "CATEGORY", targetCategoryIds = listOf("c1")), vm, cerrar) }
        tocar("Postres")
        guardarYFalla()
        tocar("Postres")
        guardar()
        seMando(
            """descuento {"scope":"CATEGORY","targetCategoryIds":["c1","c2"]}""",
            """descuento {"scope":"CATEGORY","targetCategoryIds":["c1"]}""",
        )
    }

    // Sin el menú la selección no se ve y la hoja dice «conserva las categorías que ya tiene»: viaja el alcance sin ella, y el SERVIDOR conserva las suyas.

    /** Codex r2 #6: mandar las de cuando se abrió quitaba las que sí entraron. */
    @Test fun `descuento - uno de todos los productos que se limito en un guardado que fallo vuelve a ser de todos`() {
        respuestas += false
        abrir { vm, cerrar -> DiscountFormSheet(AdminDiscount("d1", "Martes", value = 10.0, scope = "ITEM", targetItemIds = emptyList()), vm, cerrar) }
        rule.onNodeWithText("Lagree").performClick()
        guardarYFalla()
        rule.onNodeWithText("Lagree").performClick()
        guardar()
        assertEquals(
            listOf("""descuento {"scope":"ITEM","targetItemIds":["lagree"]}""", """descuento {"scope":"ITEM","targetItemIds":[]}"""),
            enviados,
        )
    }

    @Test fun `descuento - si el servidor deja de ensenar el menu, el alcance que viajo se repite sin su seleccion`() {
        respuestas += false
        abrir { vm, cerrar -> DiscountFormSheet(buenFin.copy(scope = "CATEGORY", targetCategoryIds = listOf("c1")), vm, cerrar) }
        tocar("Postres")
        guardarYFalla()
        perderElMenu()
        guardar()
        seMando("""descuento {"scope":"CATEGORY","targetCategoryIds":["c1","c2"]}""", """descuento {"scope":"CATEGORY"}""")
        assertEquals(1, cierres)
    }

    /** Codex r3 #1 y r6 #2: un alcance que la hoja no ofrece no se ve; mandarlo deshacía la categoría que sí entró, también si el menú regresa. */
    @Test fun `descuento - un alcance que la hoja no ofrece no se manda al perder el menu ni al recuperarlo`() {
        respuestas += false
        abrir { vm, cerrar -> DiscountFormSheet(buenFin.copy(scope = "MODIFIER"), vm, cerrar) }
        tocar("Categoría")
        tocar("Postres")
        guardarYFalla()
        perderElMenu()
        negadas.value = emptySet()
        rule.waitForIdle()
        guardar()
        seMando("""descuento {"scope":"CATEGORY","targetCategoryIds":["c2"]}""")
    }

    /** Codex r4 #1: sin leer el menú se puede ir a «Cuenta» y arrepentirse; si aquello sí entró, no mandar el regreso lo dejaba para toda la cuenta. */
    @Test fun `descuento - sin el menu, volver a tocar el alcance que tenia si lo manda`() {
        negadas.value = setOf(ArticleSection.CATEGORIES)
        respuestas += false
        abrir { vm, cerrar -> DiscountFormSheet(buenFin.copy(scope = "CATEGORY", targetCategoryIds = listOf("c1")), vm, cerrar) }
        tocar("Cuenta")
        guardarYFalla()
        tocar("Categoría")
        guardar()
        seMando("""descuento {"scope":"ORDER"}""", """descuento {"scope":"CATEGORY"}""")
    }

    /** Codex r5 #1 y r6 #1: lo mismo si el «no» del menú llega después de tocarlo, aunque antes hubiera marcado otra categoría. */
    @Test fun `descuento - si el menu se pierde despues de volver a tocar el alcance tambien lo manda`() {
        respuestas += false
        abrir { vm, cerrar -> DiscountFormSheet(buenFin.copy(scope = "CATEGORY", targetCategoryIds = listOf("c1")), vm, cerrar) }
        tocar("Postres")
        tocar("Cuenta")
        guardarYFalla()
        tocar("Categoría")
        perderElMenu()
        guardar()
        seMando("""descuento {"scope":"ORDER"}""", """descuento {"scope":"CATEGORY"}""")
    }

    @Test fun `descuento - al perder el menu, Cuenta se manda como se ve`() {
        respuestas += false
        abrir { vm, cerrar -> DiscountFormSheet(buenFin, vm, cerrar) }
        tocar("Categoría")
        tocar("Postres")
        guardarYFalla()
        perderElMenu()
        guardar()
        seMando("""descuento {"scope":"CATEGORY","targetCategoryIds":["c2"]}""", """descuento {"scope":"ORDER"}""")
    }

    // MARK: - Lo que se dice cuando no se sabe

    /** Codex r3 #3 y r4 #2: el segundo intento falló por otra cosa; del primero se sigue sin saber. */
    @Test fun `otro fallo no dice que no se guardo lo que quedo sin confirmar`() {
        val avisos = listOf(
            "Sin conexión. Revisa la red e inténtalo de nuevo." to "No se pudo guardar",
            NO_SABEMOS_SI_SE_GUARDO to "No se pudo confirmar",
            "Sin conexión. Revisa la red e inténtalo de nuevo." to "No se pudo confirmar",
            SesionSinRenovar("sin red").message!! to "No se pudo confirmar",
            "Tu puesto no puede editar categorías." to "No se pudo confirmar",
        )
        respuestas += avisos.map { false }
        motivos += avisos.map { it.first }
        abrir { vm, cerrar -> CategoryFormSheet(bebidas, vm, cerrar) }
        escribir("Descripción (opcional)", "Calientes")
        for ((causa, titulo) in avisos) {
            guardar()
            rule.onNodeWithText(titulo).assertExists()
            rule.onNodeWithText(causa).assertExists()
            tocar("Entendido")
        }
    }

    /** Codex r3 #2: el aviso manda a volver a abrir la ficha; antes de darlo se espera la lista, y si no llega, no se espera más de 5 s. */
    @Test fun `el aviso de no sabemos espera a que la lista se relea`() {
        for (llega in listOf(true, false)) {
            val lista = CompletableDeferred<Result<Unit>>()
            coEvery { repository.fetchCategories() } coAnswers { lista.await() }
            respuestas += false
            motivos += NO_SABEMOS_SI_SE_GUARDO
            val dijo = mutableListOf<Boolean>()
            vm.updateCategory("c1", "Frías", abiertaCon = bebidas) { dijo += it }
            ShadowLooper.idleMainLooper(4_000, TimeUnit.MILLISECONDS)
            assertEquals(emptyList<Boolean>(), dijo)
            assertEquals(true, vm.isSaving.value)
            if (llega) lista.complete(Result.success(Unit)) else ShadowLooper.idleMainLooper(1_100, TimeUnit.MILLISECONDS)
            ShadowLooper.idleMainLooper()
            assertEquals(listOf(false), dijo)
            assertEquals(NO_SABEMOS_SI_SE_GUARDO, vm.errorMessage.value)
        }
    }

    /** Codex r4 #4: con la red caída un segundo, la primera lectura truena al instante; la siguiente cabe en la espera del aviso. */
    @Test fun `si la primera lectura falla al instante se vuelve a leer antes de dar el aviso`() {
        coEvery { repository.fetchCategories() } returnsMany listOf(Result.failure(java.io.IOException("sin red")), Result.success(Unit))
        respuestas += false
        motivos += NO_SABEMOS_SI_SE_GUARDO
        val dijo = mutableListOf<Boolean>()
        vm.updateCategory("c1", "Frías", abiertaCon = bebidas) { dijo += it }
        ShadowLooper.idleMainLooper(900, TimeUnit.MILLISECONDS)
        assertEquals(emptyList<Boolean>(), dijo)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(listOf(false), dijo)
        coVerify(exactly = 2) { repository.fetchCategories() }
    }

    // MARK: - Paquete

    private val diezClases = CreditPack(
        "p1", name = "10 clases", description = "Sólo mañanas", price = 1500.0, validityDays = 30, maxPerCustomer = 1, active = true,
        items = listOf(CreditPackItem(id = "i1", productId = "lagree", quantity = 10)),
    )

    @Test fun `paquete - corregir el nombre no regresa el precio`() {
        abrir { vm, cerrar -> CreditPackFormSheet(diezClases, vm, cerrar) }
        escribir("Nombre", "Diez clases")
        guardar()
        seMando("""paquete {"name":"Diez clases"}""")
    }

    @Test fun `paquete - vaciar los dias manda solo eso`() {
        abrir { vm, cerrar -> CreditPackFormSheet(diezClases, vm, cerrar) }
        escribir("Días de validez", "")
        guardar()
        seMando("""paquete {"validityDays":null}""")
    }

    @Test fun `paquete - los productos que viajaron en un guardado que fallo se vuelven a mandar como se ven`() {
        respuestas += false
        abrir { vm, cerrar -> CreditPackFormSheet(diezClases, vm, cerrar) }
        escribir("10", "12")
        guardarYFalla()
        escribir("12", "10")
        guardar()
        seMando(
            """paquete {"items":[{"productId":"lagree","quantity":12,"unlimited":false}]}""",
            """paquete {"items":[{"productId":"lagree","quantity":10,"unlimited":false}]}""",
        )
    }

    /** Codex r7 #1: sin el menú los renglones se ven («Cantidad: 10») pero no se tocan; lo que ya viajó tiene que quedar como se ve. */
    @Test fun `paquete - si se pierde el menu, los productos que ya viajaron quedan como se ven`() {
        respuestas += false
        abrir { vm, cerrar -> CreditPackFormSheet(diezClases, vm, cerrar) }
        escribir("10", "12")
        guardarYFalla()
        negadas.value = setOf(ArticleSection.PRODUCTS)
        rule.waitForIdle()
        rule.onNodeWithText("Cantidad: 10").assertExists()
        rule.onNodeWithText(AVISO_PAQUETE_PRODUCTOS_EN_DUDA).assertExists() // Codex r8 #1: no «quedaron como estaban»
        guardar()
        seMando(
            """paquete {"items":[{"productId":"lagree","quantity":12,"unlimited":false}]}""",
            """paquete {"items":[{"productId":"lagree","quantity":10,"unlimited":false}]}""",
        )
    }

    @Test fun `paquete - sin el menu, los productos que no viajaron no se mandan`() {
        abrir { vm, cerrar -> CreditPackFormSheet(diezClases, vm, cerrar) }
        negadas.value = setOf(ArticleSection.PRODUCTS)
        rule.waitForIdle()
        escribir("Nombre", "Diez clases")
        guardar()
        seMando("""paquete {"name":"Diez clases"}""")
    }

    // MARK: - Grupo de modificadores

    private val leche = ArticleModifier("m1", "Almendra", price = 10.0, active = true)
    private val avena = ArticleModifier("m2", "Avena", price = 12.0, active = true)
    private val leches = ModifierGroup(
        "g1", "Leches", required = false, allowMultiple = true, minSelections = 0, maxSelections = 2, active = true, modifiers = listOf(leche, avena),
    )

    private fun abrirGrupo(grupo: ModifierGroup = leches) = abrir { vm, cerrar -> ModifierGroupFormSheet(grupo, vm, cerrar) }

    @Test fun `grupo - corregir el nombre no regresa el minimo ni el precio de sus opciones`() {
        abrirGrupo()
        escribir("Nombre del grupo (ej: Tamaño)", "Tipo de leche")
        guardar()
        seMando("""grupo {"name":"Tipo de leche"}""")
    }

    @Test fun `grupo - cambiar el precio de una opcion manda solo ese precio`() {
        abrirGrupo()
        escribir("$", "15", cual = 1)
        guardar()
        seMando("""m2 {"price":15.0}""")
    }

    @Test fun `grupo - el minimo viaja solo, y vaciar el maximo lo quita`() {
        abrirGrupo()
        escribir("Mín", "1")
        escribir("Máx", "")
        guardar()
        seMando("""grupo {"minSelections":1,"maxSelections":null}""")
    }

    /** Apagarlo deja que el SERVIDOR ajuste el mínimo; prenderlo otra vez manda el mín y el máx que se ven, no los que él dejó. */
    @Test fun `grupo - permitir multiples manda tambien el minimo y el maximo que se ven`() {
        respuestas += false
        abrirGrupo(leches.copy(minSelections = 2))
        interruptor(1)
        guardarYFalla()
        interruptor(1)
        guardar()
        seMando("""grupo {"allowMultiple":false}""", """grupo {"allowMultiple":true,"minSelections":2,"maxSelections":2}""")
    }

    /** Codex r1 #8: el mínimo ya viajó y se escondió al apagar «Permitir múltiples»; un mínimo de 1 escondido haría obligatorio lo opcional. */
    @Test fun `grupo - el minimo que ya viajo no se queda escondido al volver a una sola opcion`() {
        respuestas += false
        abrirGrupo(leches.copy(allowMultiple = false, maxSelections = null))
        interruptor(1)
        escribir("Mín", "1")
        guardarYFalla()
        interruptor(1)
        guardar()
        seMando(
            """grupo {"allowMultiple":true,"minSelections":1,"maxSelections":null}""",
            """grupo {"allowMultiple":false,"minSelections":0}""",
        )
    }

    /** Con una sola opción el máximo no se ve ni limita nada, y el mínimo de 2 lo ajusta el SERVIDOR, que lo hace si no viaja ninguno. */
    @Test fun `grupo - el maximo que ya viajo no va al volver a una sola opcion`() {
        respuestas += false
        abrirGrupo(leches.copy(minSelections = 2, maxSelections = 3))
        escribir("Máx", "5")
        guardarYFalla()
        interruptor(1)
        guardar()
        seMando("""grupo {"maxSelections":5}""", """grupo {"allowMultiple":false}""")
    }

    /** Codex r2 #1: nadie tocó aquí el máximo; mandarlo regresaba el que la dueña acababa de cambiar. */
    @Test fun `grupo - el minimo que ya viajo no se lleva al maximo que nadie toco`() {
        respuestas += false
        abrirGrupo(leches.copy(maxSelections = 4))
        escribir("Mín", "2")
        guardarYFalla()
        interruptor(1)
        guardar()
        seMando("""grupo {"minSelections":2}""", """grupo {"allowMultiple":false,"minSelections":0}""")
    }

    /** Codex r2 #2: el SERVIDOR ya había dejado el mínimo en 1 y no lo decía; apagar «Requerido» tiene que quitarlo, haya llegado o no. */
    @Test fun `grupo - con una sola opcion, Requerido viaja con su minimo`() {
        respuestas += false
        abrirGrupo(leches.copy(required = true, minSelections = 2))
        interruptor(1)
        guardarYFalla()
        interruptor(0)
        guardar()
        seMando("""grupo {"allowMultiple":false}""", """grupo {"allowMultiple":false,"required":false,"minSelections":0}""")
    }

    @Test fun `grupo - de una sola opcion, corregir el nombre no manda el minimo que no se ve`() {
        abrirGrupo(leches.copy(allowMultiple = false, minSelections = 1))
        escribir("Nombre del grupo (ej: Tamaño)", "Tipo de leche")
        guardar()
        seMando("""grupo {"name":"Tipo de leche"}""")
    }

    /** El precio sí entró y falló el paso siguiente: regresarlo a como estaba tiene que viajar. */
    @Test fun `grupo - lo que ya entro y se regresa se vuelve a mandar`() {
        respuestas += listOf(true, false)
        abrirGrupo()
        escribir("$", "15", cual = 1)
        escribir("Nombre del grupo (ej: Tamaño)", "Tipo de leche")
        guardarYFalla()
        escribir("$", "12", cual = 1)
        guardar()
        seMando("""m2 {"price":15.0}""", """grupo {"name":"Tipo de leche"}""", """m2 {"price":12.0}""", """grupo {"name":"Tipo de leche"}""")
    }

    /** El grupo nunca salió (falló la opción): regresar su nombre no manda el nombre viejo encima del que otra persona puso. */
    @Test fun `grupo - lo que no llego a salir no queda en duda`() {
        respuestas += false
        abrirGrupo()
        escribir("$", "15", cual = 1)
        escribir("Nombre del grupo (ej: Tamaño)", "Tipo de leche")
        guardarYFalla()
        escribir("Nombre del grupo (ej: Tamaño)", "Leches")
        guardar()
        seMando("""m2 {"price":15.0}""", """m2 {"price":15.0}""")
    }

    // MARK: - Un extra

    @Test fun `extra - corregir el nombre no regresa el precio ni lo vuelve a activar`() {
        abrir { vm, cerrar -> ModifierDetailSheet("g1", leche, vm, cerrar) }
        escribir("Nombre", "Leche de almendra")
        guardar()
        seMando("""m1 {"name":"Leche de almendra"}""")
    }

    private val conInsumo = leche.copy(
        rawMaterialId = "r1", quantityPerUnit = 30.0, unit = "GRAM", inventoryMode = "ADDITION",
        rawMaterial = RawMaterial("r1", name = "Leche de almendra", unit = "GRAM"),
    )

    @Test fun `extra - el inventario que viajo en un guardado que fallo se vuelve a mandar como se ve`() {
        respuestas += false
        abrir { vm, cerrar -> ModifierDetailSheet("g1", conInsumo, vm, cerrar) }
        interruptor(1)
        guardarYFalla()
        interruptor(1)
        guardar()
        seMando(
            """m1 {"rawMaterialId":null,"inventoryMode":null,"quantityPerUnit":null,"unit":null}""",
            """m1 {"rawMaterialId":"r1","inventoryMode":"ADDITION","quantityPerUnit":30.0,"unit":"GRAM"}""",
        )
    }
}
