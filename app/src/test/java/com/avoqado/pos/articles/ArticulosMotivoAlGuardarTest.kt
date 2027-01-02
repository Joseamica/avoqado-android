package com.avoqado.pos.articles

import com.avoqado.pos.pos.data.ProductoSinConfirmar
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_AGREGO
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_CREO
import com.avoqado.pos.articles.data.NO_SABEMOS_SI_SE_GUARDO
import com.avoqado.pos.articles.data.SIN_SABER
import com.avoqado.pos.articles.data.model.ArticleModifier
import com.avoqado.pos.articles.data.model.ProductType
import com.avoqado.pos.articles.presentation.ArticlesViewModel
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

/**
 * D2: las hojas de producto, categoría, grupo de modificadores y paquete de créditos enseñan lo que tenga
 * `errorMessage` del repositorio. Tiene que ser el motivo real del rechazo del SERVIDOR; sin red, decirlo; y una página
 * que no es nuestra API (502 de Render) nunca llega a la pantalla.
 */
class ArticulosMotivoDelRechazoRepositorioTest {
    /** Cada guardado con el texto de respaldo que tiene hoy. */
    private val guardados: List<Pair<String, suspend (ArticlesRepository) -> Boolean>> = listOf(
        "Error al crear producto" to { it.createProduct("{}") },
        "Error al actualizar producto" to { it.updateProduct("producto-1", "{}") },
        "Error al crear categoría" to { it.createCategory("{}") },
        "Error al actualizar categoría" to { it.updateCategory("categoria-1", "{}") },
        "Error al eliminar categoría" to { it.deleteCategory("categoria-1") },
        "Error al eliminar producto" to { it.deleteProduct("producto-1") },   // hz:d4ff7f2a:D1
        "Error al crear grupo de modificadores" to { it.createModifierGroup("{}") },
        "Error al actualizar grupo de modificadores" to { it.updateModifierGroup("grupo-1", "{}") },
        "Error al agregar modificador" to { it.addModifierToGroup("grupo-1", "{}") != null },
        "Error al actualizar modificador" to { it.updateModifier("grupo-1", "modificador-1", "{}") },
        "Error al crear paquete de crédito" to { it.createCreditPack("{}") },
        "Error al actualizar paquete de crédito" to { it.updateCreditPack("paquete-1", "{}") },
        "Error al crear opción de producto" to { it.createProductOption("{}") },
    )

    @Test
    fun `un 400 deja el motivo que mando el servidor`() = runTest {
        val motivo = "Ya existe un registro con ese nombre en este negocio"
        guardados.forEach { (respaldo, guardar) ->
            val repository = repositorio(clientQueResponde(400, """{"success":false,"message":"$motivo"}"""))

            assertFalse(respaldo, guardar(repository))
            assertEquals(respaldo, motivo, repository.errorMessage.value)
        }
    }

    /** hz:d5513640:D1: sin `explain` el SERVIDOR apaga la categoría en silencio (contrato de las apps viejas) y sus productos dejan de venderse. */
    @Test
    fun `D1 eliminar una categoria pide el porque`() = runTest {
        val client = clientQueResponde(400, """{"success":false,"message":"No se puede eliminar «Navidad»: todavía tiene 3 productos (todos pausados)."}""")

        assertFalse(repositorio(client).deleteCategory("categoria-1"))
        verify { client.newCall(match { it.method == "DELETE" && it.url.queryParameter("explain") == "true" }) }
    }

    /** hz:e8fc64b1:D7: «Ábrelo de nuevo para ver cómo quedó» sólo sirve si la lista ya trae lo nuevo. */
    @Test
    fun `si el producto cambio mientras se guardaba, relee la lista y conserva el motivo`() = runTest {
        val motivo = "Este producto cambió mientras se guardaba. Ábrelo de nuevo para ver cómo quedó."
        val rechazo = clientQueResponde(409, """{"success":false,"message":"$motivo","code":"PRODUCT_CHANGED"}""")
        val lista = clientQueResponde(200, """{"success":true,"data":[{"id":"producto-1","name":"Agua","price":28}]}""")
        val repository = repositorio(
            mockk { every { newCall(any()) } answers { (if (firstArg<Request>().method == "PUT") rechazo else lista).newCall(firstArg()) } },
        )

        assertFalse(repository.updateProduct("producto-1", "{}"))

        assertEquals(28.0, repository.products.value.single().price)
        assertEquals(motivo, repository.errorMessage.value)
    }

    /** Un SKU repetido también es 409, y no hace esperar a que baje la lista (Codex r1 #3). El cliente sólo sabe contestar el rechazo. */
    @Test
    fun `otro 409 dice su motivo sin releer la lista`() = runTest {
        val rechazo = clientQueResponde(409, """{"success":false,"message":"Ya existe un producto con ese SKU"}""")
        val repository = repositorio(rechazo)

        assertFalse(repository.updateProduct("producto-1", "{}"))

        assertEquals("Ya existe un producto con ese SKU", repository.errorMessage.value)
        verify(exactly = 1) { rechazo.newCall(any()) }
    }

    @Test
    fun `sin red dice que no hay conexion`() = runTest {
        guardados.forEach { (respaldo, guardar) ->
            val call = mockk<Call>()
            every { call.execute() } throws java.net.UnknownHostException("Unable to resolve host")
            val repository = repositorio(mockk { every { newCall(any()) } returns call })

            assertFalse(respaldo, guardar(repository))
            assertEquals(respaldo, "Sin conexión. Revisa la red e inténtalo de nuevo.", repository.errorMessage.value)
        }
    }

    /** hz:212e7ce1:D2: la petición salió y no hubo respuesta: pudo quedar guardado, así que nunca dice «error» ni «sin conexión». */
    @Test
    fun `si se corta a media peticion dice que no sabemos si quedo`() = runTest {
        val cortes = listOf(
            java.io.IOException("unexpected end of stream on http://127.0.0.1:3079/..."),
            java.net.SocketException("Connection reset"),
            java.net.SocketTimeoutException("timeout"),
        )
        for (corte in cortes) {
            guardados.forEach { (respaldo, guardar) ->
                val call = mockk<Call>()
                every { call.timeout() } returns okio.Timeout()
                every { call.execute() } throws corte
                val repository = repositorio(mockk { every { newCall(any()) } returns call })

                assertFalse(respaldo, guardar(repository))
                val aviso = repository.errorMessage.value.orEmpty()
                if ("eliminar" in respaldo) return@forEach
                assertEquals("$respaldo · $corte · $aviso", true, aviso in SIN_SABER)
                assertEquals("$respaldo · $aviso", "actualizar" in respaldo, "Toca «Guardar» otra vez" in aviso)
            }
        }
    }

    /** Un 5xx con su mensaje tampoco prueba nada: el SERVIDOR pudo fallar después de guardar (Codex r3 #4). */
    @Test
    fun `un 408 o un 5xx no ensena su pagina ni dice que fallo lo que pudo guardarse`() = runTest {
        for (code in listOf(408, 500, 502, 503, 504)) for (cuerpo in listOf("<html>Bad Gateway</html>", """{"message":"Gateway Timeout"}""")) guardados.forEach { (respaldo, guardar) ->
            if ("eliminar" in respaldo && code != 502) return@forEach
            val repository = repositorio(clientQueResponde(code, cuerpo))

            assertFalse(respaldo, guardar(repository))
            if ("eliminar" in respaldo && "html" !in cuerpo) return@forEach
            // hz:310453f8:D14 y hz:212e7ce1:D2: no puede decir «error» si el SERVIDOR pudo haberlo guardado.
            val esperado = when {
                respaldo == "Error al crear producto" -> ProductoSinConfirmar.message
                "crear" in respaldo -> NO_SABEMOS_SI_SE_CREO
                "actualizar" in respaldo -> NO_SABEMOS_SI_SE_GUARDO
                "agregar" in respaldo -> NO_SABEMOS_SI_SE_AGREGO
                else -> respaldo
            }
            assertEquals("$respaldo · $code · $cuerpo", esperado, repository.errorMessage.value)
        }
    }

    /** Codex r3 #6 y r4 #7: el SERVIDOR ya había contestado; que se corte lo demás no lo vuelve «no sabemos». */
    @Test
    fun `si se corta lo que sigue al codigo, un rechazo es un rechazo y un guardado entro`() = runTest {
        val cortado = object : okhttp3.ResponseBody() {
            override fun contentType() = null
            override fun contentLength() = -1L
            override fun source(): okio.BufferedSource = throw java.io.IOException("unexpected end of stream")
        }
        fun contesta(codigo: Int): ArticlesRepository {
            val call = mockk<Call>()
            every { call.execute() } returns Response.Builder().request(Request.Builder().url("https://api.avoqado.io/test").build())
                .protocol(Protocol.HTTP_1_1).code(codigo).message("-").body(cortado).build()
            return repositorio(mockk { every { newCall(any()) } returns call })
        }

        val rechazo = contesta(400)
        assertFalse(rechazo.updateCoupon("cupon-1", "{}"))
        assertEquals("Error al actualizar cupón", rechazo.errorMessage.value)
        val entro = contesta(200)
        assertEquals(true, entro.updateCoupon("cupon-1", "{}"))
        assertEquals("una lista cortada es no haberla leído", true, entro.fetchCoupons().exceptionOrNull() is java.io.IOException)
    }

    private fun repositorio(client: OkHttpClient) = ArticlesRepository(
        mockk<SecureStorage> { every { venueId } returns "venue-1"; every { generacion } returns 0L },
        client,
        mockk(relaxed = true),
    )

    private fun clientQueResponde(status: Int, body: String): OkHttpClient {
        val call = mockk<Call>()
        // hz:310453f8:D14: la repetición sola del alta de producto le pone su propio tope a la llamada.
        every { call.timeout() } returns okio.Timeout()
        every { call.execute() } returns Response.Builder()
            .request(Request.Builder().url("https://api.avoqado.io/test").build())
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("Rechazo")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
        return mockk { every { newCall(any()) } returns call }
    }
}

/**
 * D2: la hoja lee el motivo al terminar el guardado, así que el ViewModel tiene que limpiar el de un intento anterior
 * antes de guardar, y el grupo de modificadores (que hace varias peticiones) no puede pisar el motivo del servidor.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArticulosMotivoAlGuardarViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repository = mockk<ArticlesRepository>(relaxed = true)
    private val repositoryError = MutableStateFlow<String?>(null)

    private val respaldoDelGrupo = "No se pudo guardar el grupo de modificadores. Intenta de nuevo."

    private fun viewModel(): ArticlesViewModel {
        every { repository.products } returns MutableStateFlow(emptyList())
        every { repository.categories } returns MutableStateFlow(emptyList())
        every { repository.modifierGroups } returns MutableStateFlow(emptyList())
        every { repository.discounts } returns MutableStateFlow(emptyList())
        every { repository.coupons } returns MutableStateFlow(emptyList())
        every { repository.creditPacks } returns MutableStateFlow(emptyList())
        every { repository.isLoading } returns MutableStateFlow(false)
        every { repository.errorMessage } returns repositoryError
        // El repositorio de verdad: setError y clearError mueven el mismo flujo que lee la hoja.
        every { repository.setError(any()) } answers { repositoryError.value = firstArg() }
        every { repository.clearError() } answers { repositoryError.value = null }
        val storage = mockk<SecureStorage>()
        every { storage.planSnapshot } returns null
        every { storage.planTier } returns null
        every { storage.planExempt } returns false
        val refreshGateFactory = mockk<com.avoqado.pos.core.domain.refresh.RefreshGateFactory>()
        every { refreshGateFactory.create(any(), any()) } returns
            com.avoqado.pos.core.domain.refresh.RefreshGate(clock = { kotlin.time.Duration.ZERO })
        return ArticlesViewModel(repository, PlanManager(storage), refreshGateFactory, mockk<com.avoqado.pos.core.domain.RoleManager> { every { puedeEnArticulos(any()) } returns true; every { ocultaCostos } returns false })
    }

    @Test
    fun `guardar limpia el motivo anterior antes de llamar al servidor`() = runTest {
        val vm = viewModel()

        vm.createProduct(name = "A", type = ProductType.FOOD_AND_BEV, price = 1.0, isActive = true, trackInventory = false)
        vm.updateProduct(productId = "p", name = "A", type = ProductType.FOOD_AND_BEV, price = 1.0, isActive = true, trackInventory = false)
        vm.createCategory(name = "C")
        vm.updateCategory(categoryId = "c", name = "C")
        vm.createModifierGroup(name = "G", required = false, allowMultiple = false, modifiers = emptyList())
        vm.updateModifierGroup(groupId = "g", name = "G", required = false, allowMultiple = false, originalModifiers = emptyList(), currentModifiers = emptyList())
        vm.createCreditPack(name = "P", price = 1.0, active = true, items = emptyList())
        vm.updateCreditPack(packId = "k", name = "P", price = 1.0, active = true, items = emptyList())
        advanceUntilIdle()

        coVerifyOrder {
            repository.clearError()
            repository.createProduct(any())
            repository.clearError()
            repository.updateProduct("p", any())
            repository.clearError()
            repository.createCategory(any())
            repository.clearError()
            repository.updateCategory("c", any())
            repository.clearError()
            repository.createModifierGroup(any())
            repository.clearError()
            repository.updateModifierGroup("g", any())
            repository.clearError()
            repository.createCreditPack(any())
            repository.clearError()
            repository.updateCreditPack("k", any())
        }
    }

    @Test
    fun `una ficha abierta sin conexion no deja a la hoja el motivo de otro intento`() = runTest {
        repositoryError.value = "Error al eliminar grupo de modificadores"
        var queLeeLaHoja: String? = "sin llamar"

        viewModel().updateProduct(
            productId = "p",
            name = "A",
            type = ProductType.FOOD_AND_BEV,
            price = 1.0,
            isActive = true,
            trackInventory = false,
            abiertaSinConexion = true,
            onResult = { queLeeLaHoja = repositoryError.value },
        )
        advanceUntilIdle()

        assertEquals(null, queLeeLaHoja)
        coVerify(exactly = 0) { repository.updateProduct(any(), any()) }
    }

    @Test
    fun `grupo rechazado deja el motivo del servidor, no archiva y la hoja ya sabe el id de lo que se creo`() = runTest {
        val motivo = "Ya existe un grupo con ese nombre"
        coEvery { repository.updateModifierGroup("g", any()) } answers { repositoryError.value = motivo; false }
        coEvery { repository.updateModifier("g", "m-uno", any()) } returns true
        coEvery { repository.addModifierToGroup("g", any()) } returns "m-nuevo"
        var resultado: Boolean? = null
        var queLeeLaHoja: String? = null
        val avisosALaHoja = mutableListOf<Pair<Int, String>>()

        viewModel().updateModifierGroup(
            groupId = "g",
            name = "G",
            required = false,
            allowMultiple = false,
            originalModifiers = listOf(ArticleModifier(id = "m-viejo")),
            currentModifiers = listOf(
                ArticlesViewModel.InlineModifier(id = "m-uno", name = "Uno", price = 1.0),
                ArticlesViewModel.InlineModifier(name = "Nuevo", price = 2.0),
            ),
            onModificadorCreado = { indice, id -> avisosALaHoja += indice to id },
            onResult = { resultado = it; queLeeLaHoja = repositoryError.value },
        )
        advanceUntilIdle()

        assertEquals(false, resultado)
        assertEquals(motivo, queLeeLaHoja)
        // hz:5fad4f26:D4 (Codex r3 y r4): las opciones van antes que el grupo, así un corte nunca deja un mínimo que la caja no
        // puede cumplir. Lo que se creó ya trae su id en la hoja, así que reintentar no lo duplica; lo que se quitó no se archiva
        // hasta que el grupo pase.
        assertEquals(listOf(1 to "m-nuevo"), avisosALaHoja)
        coVerify(exactly = 0) { repository.updateModifier("g", "m-viejo", any()) }
        verify(exactly = 0) { repository.setError(any()) }
    }

    @Test
    fun `grupo rechazado sin motivo de ningun lado cae al texto propio y no a uno de otro intento`() = runTest {
        repositoryError.value = "motivo de un intento anterior"
        coEvery { repository.updateModifierGroup("g", any()) } returns false
        var queLeeLaHoja: String? = null

        viewModel().updateModifierGroup(
            groupId = "g",
            name = "G",
            required = false,
            allowMultiple = false,
            originalModifiers = emptyList(),
            currentModifiers = emptyList(),
            onResult = { queLeeLaHoja = repositoryError.value },
        )
        advanceUntilIdle()

        assertEquals(respaldoDelGrupo, queLeeLaHoja)
    }

    @Test
    fun `una excepcion en el guardado del grupo no pisa el motivo que ya hay`() = runTest {
        val motivo = "El máximo no puede ser menor que el mínimo"
        coEvery { repository.updateModifierGroup("g", any()) } answers {
            repositoryError.value = motivo
            throw IllegalStateException("boom")
        }
        var resultado: Boolean? = null

        viewModel().updateModifierGroup(
            groupId = "g",
            name = "G",
            required = false,
            allowMultiple = false,
            originalModifiers = emptyList(),
            currentModifiers = emptyList(),
            onResult = { resultado = it },
        )
        advanceUntilIdle()

        assertEquals(false, resultado)
        assertEquals(motivo, repositoryError.value)
    }

    @Test
    fun `grupo aceptado sigue con sus modificadores como hasta hoy`() = runTest {
        coEvery { repository.updateModifierGroup("g", any()) } returns true
        coEvery { repository.updateModifier("g", any(), any()) } returns true
        coEvery { repository.addModifierToGroup("g", any()) } returns "m-nuevo"
        var resultado: Boolean? = null

        viewModel().updateModifierGroup(
            groupId = "g",
            name = "G",
            required = false,
            allowMultiple = false,
            originalModifiers = listOf(ArticleModifier(id = "m-viejo"), ArticleModifier(id = "m-uno")),
            currentModifiers = listOf(
                ArticlesViewModel.InlineModifier(id = "m-uno", name = "Uno", price = 1.0),
                ArticlesViewModel.InlineModifier(name = "Nuevo", price = 2.0),
            ),
            onResult = { resultado = it },
        )
        advanceUntilIdle()

        assertEquals(true, resultado)
        coVerify(exactly = 1) { repository.updateModifier("g", "m-viejo", """{"active":false}""") }
        coVerify(exactly = 1) { repository.updateModifier("g", "m-uno", any()) }
        coVerify(exactly = 1) { repository.addModifierToGroup("g", any()) }
    }
}
