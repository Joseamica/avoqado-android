package com.avoqado.pos.articles

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.model.ArticleSection
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.articles.presentation.coupons.soloDigitosDeLimite
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import io.mockk.coVerify
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArticlesViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repository = mockk<ArticlesRepository>(relaxed = true)
    private lateinit var repositoryError: MutableStateFlow<String?>

    @Before
    fun setup() {
        every { repository.products } returns MutableStateFlow(emptyList())
        every { repository.categories } returns MutableStateFlow(emptyList())
        every { repository.modifierGroups } returns MutableStateFlow(emptyList())
        every { repository.discounts } returns MutableStateFlow(emptyList())
        every { repository.coupons } returns MutableStateFlow(emptyList())
        every { repository.creditPacks } returns MutableStateFlow(emptyList())
        every { repository.isLoading } returns MutableStateFlow(false)
        repositoryError = MutableStateFlow(null)
        every { repository.errorMessage } returns repositoryError
    }

    /** Default: plan unknown → fail-open (promotions management available). */
    private fun createViewModel(planTier: String? = null): ArticlesViewModel {
        val storage = mockk<SecureStorage>()
        every { storage.planSnapshot } returns null
        every { storage.planTier } returns planTier
        every { storage.planExempt } returns false
        val refreshGateFactory = mockk<com.avoqado.pos.core.domain.refresh.RefreshGateFactory>()
        every { refreshGateFactory.create(any(), any()) } returns
            com.avoqado.pos.core.domain.refresh.RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return ArticlesViewModel(
            repository, PlanManager(storage), refreshGateFactory,
            mockk<com.avoqado.pos.core.domain.RoleManager> {
                every { puedeEnArticulos(any()) } returns true
                every { ocultaCostos } returns false
                // D7: «Paquetes de crédito» pide los productos de su selector sólo a quien lee el menú.
                every { canReadMenu } returns true
            },
        )
    }

    // MARK: - D23: el motivo que enseña la hoja es el de ESTE guardado

    @Test
    fun `guardar cupon o descuento limpia el motivo anterior antes de llamar al servidor`() = runTest {
        val viewModel = createViewModel()
        val tipo = com.avoqado.pos.articles.data.model.DiscountType.PERCENTAGE
        val alcance = com.avoqado.pos.articles.data.model.DiscountScope.ORDER

        viewModel.createCoupon(code = "A1", discountId = "d", active = true)
        viewModel.updateCoupon(couponId = "c", code = "A1", active = true)
        viewModel.createDiscount("D", tipo, 10.0, alcance, active = true, requiresApproval = false)
        viewModel.updateDiscount("d", "D", tipo, 10.0, alcance, active = true, requiresApproval = false)
        advanceUntilIdle()

        io.mockk.coVerifyOrder {
            repository.clearError()
            repository.createCoupon(any())
            repository.clearError()
            repository.updateCoupon("c", any())
            repository.clearError()
            repository.createDiscount(any())
            repository.clearError()
            repository.updateDiscount("d", any())
        }
    }

    // MARK: - Initial State

    @Test
    fun `initial section is PRODUCTS`() {
        val viewModel = createViewModel()
        assertEquals(ArticleSection.PRODUCTS, viewModel.selectedSection.value)
    }

    @Test
    fun `initial searchQuery is empty`() {
        val viewModel = createViewModel()
        assertEquals("", viewModel.searchQuery.value)
    }

    @Test
    fun `initial isSaving is false`() {
        val viewModel = createViewModel()
        assertEquals(false, viewModel.isSaving.value)
    }

    // MARK: - Section Selection

    @Test
    fun `selectSection changes selectedSection`() {
        val viewModel = createViewModel()
        viewModel.selectSection(ArticleSection.DISCOUNTS)
        assertEquals(ArticleSection.DISCOUNTS, viewModel.selectedSection.value)
    }

    @Test
    fun `selectSection PRODUCTS fetches products and categories`() = runTest {
        val viewModel = createViewModel()
        // Reset interactions from init
        viewModel.selectSection(ArticleSection.CATEGORIES) // switch away first
        viewModel.selectSection(ArticleSection.PRODUCTS)

        coVerify(atLeast = 1) { repository.fetchProducts() }
        coVerify(atLeast = 1) { repository.fetchCategories() }
    }

    @Test
    fun `selectSection CATEGORIES fetches only categories`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectSection(ArticleSection.CATEGORIES)

        coVerify(atLeast = 1) { repository.fetchCategories() }
    }

    @Test
    fun `selectSection MODIFIERS fetches modifier groups`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectSection(ArticleSection.MODIFIERS)

        coVerify(atLeast = 1) { repository.fetchModifierGroups() }
    }

    @Test
    fun `selectSection DISCOUNTS fetches discounts`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectSection(ArticleSection.DISCOUNTS)

        coVerify(atLeast = 1) { repository.fetchDiscounts() }
    }

    @Test
    fun `selectSection COUPONS fetches coupons and discounts`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectSection(ArticleSection.COUPONS)

        coVerify(atLeast = 1) { repository.fetchCoupons() }
        coVerify(atLeast = 1) { repository.fetchDiscounts() }
    }

    @Test
    fun `selectSection CREDIT_PACKS fetches credit packs and products`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectSection(ArticleSection.CREDIT_PACKS)

        coVerify(atLeast = 1) { repository.fetchCreditPacks() }
        coVerify(atLeast = 1) { repository.fetchProducts() }
    }

    // MARK: - Search

    @Test
    fun `updateSearch changes searchQuery`() {
        val viewModel = createViewModel()
        viewModel.updateSearch("pizza")
        assertEquals("pizza", viewModel.searchQuery.value)
    }

    @Test
    fun `updateSearch with empty string clears searchQuery`() {
        val viewModel = createViewModel()
        viewModel.updateSearch("pizza")
        viewModel.updateSearch("")
        assertEquals("", viewModel.searchQuery.value)
    }

    // MARK: - Products CRUD

    // MARK: - IVA por producto, plan 7 (D2): la app nunca manda IVA; espejo de iOS I2

    @Test
    fun `P1 crear un producto no manda IVA - nace al 16 por ciento en el servidor`() = runTest {
        val payload = slot<String>()
        coEvery { repository.createProduct(capture(payload)) } returns true
        createViewModel().createProduct(
            name = "Agua",
            type = com.avoqado.pos.articles.data.model.ProductType.FOOD_AND_BEV,
            price = 25.0,
            isActive = true,
            trackInventory = false,
        )
        advanceUntilIdle()
        val json = Json.parseToJsonElement(payload.captured).jsonObject
        assertEquals("Agua", json["name"]?.toString()?.trim('"'))
        assertFalse(json.containsKey("taxRate"))
        assertFalse(json.containsKey("priceType")) // hz:00e03653:D5: el SERVIDOR sólo guarda un precio fijo
        assertFalse(json.containsKey("ivaTratamiento"))
    }

    @Test
    fun `P1 editar un producto no manda IVA - una ficha abierta antes de un cambio no lo regresa a 16`() = runTest {
        val payload = slot<String>()
        coEvery { repository.updateProduct("p1", capture(payload)) } returns true
        createViewModel().updateProduct(
            productId = "p1",
            name = "GRN TURISMO 2 KG",
            type = com.avoqado.pos.articles.data.model.ProductType.FOOD_AND_BEV,
            price = 520.0,
            isActive = true,
            trackInventory = false,
        )
        advanceUntilIdle()
        val json = Json.parseToJsonElement(payload.captured).jsonObject
        assertEquals("GRN TURISMO 2 KG", json["name"]?.toString()?.trim('"'))
        assertFalse(json.containsKey("taxRate"))
        assertFalse(json.containsKey("priceType")) // hz:00e03653:D5: el SERVIDOR sólo guarda un precio fijo
        assertFalse(json.containsKey("ivaTratamiento"))
    }

    // MARK: - D4 (hz:71bf25d3:D4): la duración del servicio de cita se perdía al crear y al editar desde Artículos

    @Test
    fun `P2 crear un servicio de cita manda su duración`() = runTest {
        val payload = slot<String>()
        coEvery { repository.createProduct(capture(payload)) } returns true
        createViewModel().createProduct(
            name = "Corte de cabello",
            type = com.avoqado.pos.articles.data.model.ProductType.APPOINTMENTS_SERVICE,
            price = 250.0,
            isActive = true,
            trackInventory = false,
            durationMinutes = 45,
        )
        advanceUntilIdle()
        val json = Json.parseToJsonElement(payload.captured).jsonObject
        assertEquals("45", json["durationMinutes"]?.toString())
    }

    @Test
    fun `P2 editar un servicio de cita manda su duración, y vaciarla la borra`() = runTest {
        val payloads = mutableListOf<String>()
        coEvery { repository.updateProduct("p1", capture(payloads)) } returns true
        val viewModel = createViewModel()
        viewModel.updateProduct(
            productId = "p1",
            name = "Corte de cabello",
            type = com.avoqado.pos.articles.data.model.ProductType.APPOINTMENTS_SERVICE,
            price = 250.0,
            isActive = true,
            trackInventory = false,
            durationMinutes = 30,
        )
        advanceUntilIdle()
        viewModel.updateProduct(
            productId = "p1",
            name = "Corte de cabello",
            type = com.avoqado.pos.articles.data.model.ProductType.APPOINTMENTS_SERVICE,
            price = 250.0,
            isActive = true,
            trackInventory = false,
            durationMinutes = null,
            abiertaCon = com.avoqado.pos.articles.data.model.ArticleProduct(id = "p1", durationMinutes = 30),
        )
        advanceUntilIdle()
        assertEquals("30", Json.parseToJsonElement(payloads[0]).jsonObject["durationMinutes"]?.toString())
        assertEquals("null", Json.parseToJsonElement(payloads[1]).jsonObject["durationMinutes"]?.toString())
    }

    // hz:8241b8ca:D11/D12: una ficha abierta hace rato pisaba lo que alguien cambió en el panel (y la duración llega a la agenda).
    @Test
    fun `lo que no se toco en la ficha no se manda`() = runTest {
        val payload = slot<String>()
        coEvery { repository.updateProduct("p1", capture(payload)) } returns true
        createViewModel().updateProduct(
            productId = "p1",
            name = "Masaje",
            type = com.avoqado.pos.articles.data.model.ProductType.APPOINTMENTS_SERVICE,
            categoryId = "c1",
            price = 500.0,
            isActive = true,
            trackInventory = false,
            unit = "UNIT",
            durationMinutes = 60,
            abiertaCon = com.avoqado.pos.articles.data.model.ArticleProduct(id = "p1", categoryId = "c1", unit = "UNIT", durationMinutes = 60),
        )
        advanceUntilIdle()
        val json = Json.parseToJsonElement(payload.captured).jsonObject
        assertFalse(json.containsKey("durationMinutes"))
        assertFalse(json.containsKey("unit"))
        assertFalse(json.containsKey("categoryId"))
    }

    @Test
    fun `lo que si se cambio en la ficha se manda`() = runTest {
        val payload = slot<String>()
        coEvery { repository.updateProduct("p1", capture(payload)) } returns true
        createViewModel().updateProduct(
            productId = "p1",
            name = "Masaje",
            type = com.avoqado.pos.articles.data.model.ProductType.APPOINTMENTS_SERVICE,
            categoryId = "c2",
            price = 500.0,
            isActive = true,
            trackInventory = false,
            unit = "HOUR",
            durationMinutes = 90,
            abiertaCon = com.avoqado.pos.articles.data.model.ArticleProduct(id = "p1", categoryId = "c1", unit = "UNIT", durationMinutes = 60),
        )
        advanceUntilIdle()
        val json = Json.parseToJsonElement(payload.captured).jsonObject
        assertEquals("90", json["durationMinutes"]?.toString())
        assertEquals("\"HOUR\"", json["unit"]?.toString())
        assertEquals("\"c2\"", json["categoryId"]?.toString())
    }

    @Test
    fun `P2 un producto que no es servicio de cita no manda duración`() = runTest {
        val payload = slot<String>()
        coEvery { repository.updateProduct("p1", capture(payload)) } returns true
        createViewModel().updateProduct(
            productId = "p1",
            name = "Agua",
            type = com.avoqado.pos.articles.data.model.ProductType.FOOD_AND_BEV,
            price = 25.0,
            isActive = true,
            trackInventory = false,
            durationMinutes = 30,
        )
        advanceUntilIdle()
        assertFalse(Json.parseToJsonElement(payload.captured).jsonObject.containsKey("durationMinutes"))
    }

    @Test
    fun `P1 una ficha abierta sin conexion no guarda aunque la red ya volvio - mandaria precio y campos viejos (r2 R2-14)`() = runTest {
        var resultado: Boolean? = null
        coEvery { repository.updateProduct(any(), any()) } returns true
        createViewModel().updateProduct(
            productId = "p1",
            name = "GRN TURISMO 2 KG",
            type = com.avoqado.pos.articles.data.model.ProductType.FOOD_AND_BEV,
            price = 480.0,
            isActive = true,
            trackInventory = false,
            abiertaSinConexion = true,
            onResult = { resultado = it },
        )
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.updateProduct(any(), any()) }
        assertEquals(false, resultado)
    }

    @Test
    fun `create product does not replace the actionable repository error`() = runTest {
        repositoryError.value = "Este producto debe crearse o activarse desde el Catálogo maestro."
        coEvery { repository.createProduct(any()) } returns false
        val viewModel = createViewModel()

        viewModel.createProduct(
            name = "Agua",
            type = com.avoqado.pos.articles.data.model.ProductType.FOOD_AND_BEV,
            price = 25.0,
            isActive = true,
            trackInventory = false,
        )
        advanceUntilIdle()

        assertEquals(
            "Este producto debe crearse o activarse desde el Catálogo maestro.",
            repositoryError.value,
        )
        verify(exactly = 0) { repository.setError(any()) }
    }

    @Test
    fun `deleteProduct calls repository`() = runTest {
        val viewModel = createViewModel()
        viewModel.deleteProduct("prod-123")

        coVerify { repository.deleteProduct("prod-123") }
    }

    // MARK: - Categories CRUD

    @Test
    fun `createCategory calls repository with correct payload`() = runTest {
        val viewModel = createViewModel()
        viewModel.createCategory(name = "Bebidas", description = "Cold drinks", color = "#FF0000")

        coVerify { repository.createCategory(any()) }
    }

    @Test
    fun `deleteCategory calls repository`() = runTest {
        val viewModel = createViewModel()
        viewModel.deleteCategory("cat-456")

        coVerify { repository.deleteCategory("cat-456") }
    }

    // MARK: - Modifier Groups CRUD

    @Test
    fun `deleteModifierGroup calls repository`() = runTest {
        val viewModel = createViewModel()
        viewModel.deleteModifierGroup("group-789")

        coVerify { repository.deleteModifierGroup("group-789") }
    }

    @Test
    fun `createModifierGroup calls repository`() = runTest {
        val viewModel = createViewModel()
        viewModel.createModifierGroup(
            name = "Salsas",
            required = false,
            allowMultiple = true,
            modifiers = emptyList(),
        )

        coVerify { repository.createModifierGroup(any()) }
    }

    // MARK: - Discounts CRUD

    @Test
    fun `deleteDiscount calls repository`() = runTest {
        val viewModel = createViewModel()
        viewModel.deleteDiscount("disc-abc")

        coVerify { repository.deleteDiscount("disc-abc") }
    }

    // MARK: - Coupons CRUD

    @Test
    fun `deleteCoupon calls repository`() = runTest {
        val viewModel = createViewModel()
        viewModel.deleteCoupon("coup-xyz")

        coVerify { repository.deleteCoupon("coup-xyz") }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.limitesAlEditar(maxUses: Int?, maxUsesPerCustomer: Int?) =
        slot<String>().let { payload ->
            coEvery { repository.updateCoupon("coup-1", capture(payload)) } returns true
            createViewModel().updateCoupon(
                "coup-1", "VERANO", maxUses, maxUsesPerCustomer, active = true,
                abiertoCon = com.avoqado.pos.articles.data.model.AdminCoupon("coup-1", code = "VERANO", maxUses = 100, maxUsesPerCustomer = 1),
            )
            advanceUntilIdle()
            Json.parseToJsonElement(payload.captured).jsonObject
        }

    @Test
    fun `P1 editar un cupon con los limites vacios manda null explicito en los dos`() = runTest {
        val json = limitesAlEditar(maxUses = null, maxUsesPerCustomer = null)

        assertEquals("null", json["maxUses"]?.toString())
        assertEquals("null", json["maxUsesPerCustomer"]?.toString())
    }

    @Test
    fun `P1 editar un cupon vaciando solo un limite conserva el otro numero`() = runTest {
        val json = limitesAlEditar(maxUses = null, maxUsesPerCustomer = 2)

        assertEquals("null", json["maxUses"]?.toString())
        assertEquals("2", json["maxUsesPerCustomer"]?.toString())
    }

    @Test
    fun `editar un cupon con numeros los manda y el cero llega para que el servidor lo explique`() = runTest {
        val json = limitesAlEditar(maxUses = 5, maxUsesPerCustomer = 0)

        assertEquals("5", json["maxUses"]?.toString())
        assertEquals("0", json["maxUsesPerCustomer"]?.toString())
    }

    @Test
    fun `crear un cupon con los limites vacios no manda los campos`() = runTest {
        val payload = slot<String>()
        coEvery { repository.createCoupon(capture(payload)) } returns true
        createViewModel().createCoupon("VERANO", "desc-1", maxUses = null, maxUsesPerCustomer = null, active = true)
        advanceUntilIdle()

        val json = Json.parseToJsonElement(payload.captured).jsonObject
        assertFalse("maxUses" in json)
        assertFalse("maxUsesPerCustomer" in json)
    }

    @Test
    fun `P1 el campo de limite acepta digitos y borrar, y cualquier otra cosa lo deja como estaba`() {
        assertEquals("", soloDigitosDeLimite("", "5"))
        assertEquals("15", soloDigitosDeLimite("15", "5"))
        assertEquals("0", soloDigitosDeLimite("0", ""))
        assertEquals("123456789", soloDigitosDeLimite("123456789", "5"))
    }

    @Test
    fun `P1 texto invalido encima de un limite no lo vacia`() {
        listOf("-", "--", " ", "1.5", "1,5", "-3", "+7", " 4 ", "abc", "2147483648", "99999999999999999999").forEach { escrito ->
            assertEquals("«$escrito»", "5", soloDigitosDeLimite(escrito, "5"))
        }
    }

    // MARK: - Credit Packs CRUD

    @Test
    fun `deleteCreditPack calls repository`() = runTest {
        val viewModel = createViewModel()
        viewModel.deleteCreditPack("pack-001")

        coVerify { repository.deleteCreditPack("pack-001") }
    }

    // MARK: - Raw Materials

    @Test
    fun `searchRawMaterials does nothing for query shorter than 2 chars`() = runTest {
        val viewModel = createViewModel()
        viewModel.searchRawMaterials("a")

        coVerify(exactly = 0) { repository.fetchRawMaterials() }
    }

    @Test
    fun `searchRawMaterials calls repository for 2+ char query`() = runTest {
        coEvery { repository.fetchRawMaterials() } returns Result.success(emptyList())
        val viewModel = createViewModel()
        viewModel.searchRawMaterials("to")

        coVerify { repository.fetchRawMaterials() }
    }

    @Test
    fun `clearRawMaterialResults clears rawMaterialResults`() {
        val viewModel = createViewModel()
        viewModel.clearRawMaterialResults()
        assertEquals(emptyList<Any>(), viewModel.rawMaterialResults.value)
    }

    // MARK: - Refresh

    @Test
    fun `el gesto manual refresca la seccion actual`() = runTest {
        val viewModel = createViewModel()
        viewModel.selectSection(ArticleSection.MODIFIERS) // carga eager (1)
        viewModel.manualRefresh() // gesto vía el gate (2)

        coVerify(atLeast = 2) { repository.fetchModifierGroups() }
    }

    /** hz:212e7ce1:D2: «Búscalo en la lista antes de crearlo otra vez» no sirve si la lista se queda como estaba antes del corte. */
    @Test
    fun `si la creacion quedo en duda, la lista se relee hasta que la conexion regresa`() = runTest {
        coEvery { repository.createCategory(any()) } returns false
        coEvery { repository.fetchCategories() } returnsMany
            listOf(Result.failure(Exception("sin red")), Result.failure(Exception("sin red")), Result.success(Unit))

        createViewModel().createCategory(name = "Bebidas")
        advanceUntilIdle()

        coVerify(exactly = 3) { repository.fetchCategories() }
    }

    @Test
    fun `lo que si se guardo no relee nada de mas`() = runTest {
        coEvery { repository.createCategory(any()) } returns true

        createViewModel().createCategory(name = "Bebidas")
        advanceUntilIdle()

        coVerify(exactly = 0) { repository.fetchCategories() }
    }

    // MARK: - Plan gating (PROMOTIONS, Pro)

    @Test
    fun `FREE plan gates promotions management`() {
        val viewModel = createViewModel(planTier = "FREE")
        assertEquals(false, viewModel.hasPromotions)
        assertEquals("Pro", viewModel.promotionsTierLabel)
    }

    @Test
    fun `PRO plan has promotions management`() {
        val viewModel = createViewModel(planTier = "PRO")
        assertEquals(true, viewModel.hasPromotions)
    }

    @Test
    fun `absent plan fails open - promotions available`() {
        val viewModel = createViewModel(planTier = null)
        assertEquals(true, viewModel.hasPromotions)
    }
}
