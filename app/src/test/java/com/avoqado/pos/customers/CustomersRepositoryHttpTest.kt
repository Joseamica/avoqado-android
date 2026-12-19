package com.avoqado.pos.customers

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.RechazoAlEditarCliente
import com.avoqado.pos.customers.data.model.CreateCustomerRequest
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.DescuentoDelCliente
import com.avoqado.pos.customers.data.model.PaginaDeClientes
import com.avoqado.pos.customers.data.model.UpdateCustomerRequest
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * «Dany no aparece» (14-oct): la app pedía `?limit=50`, el servidor lee `pageSize` (default 20) y la tablet sólo
 * recibía los 20 más nuevos. Dany era el #41. Ahora la búsqueda viaja al servidor y lo recibido se guarda para sin red.
 */
class CustomersRepositoryHttpTest {

    private lateinit var server: MockWebServer
    private lateinit var repository: CustomersRepository
    private val secureStorage = mockk<SecureStorage>(relaxed = true)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        every { secureStorage.venueId } returns "venue-1"
        repository = CustomersRepository(secureStorage, OkHttpClient())
        repository.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun lista(vararg ids: String) =
        ids.joinToString(prefix = """{"data":[""", postfix = """],"meta":{"totalCount":${ids.size}}}""") {
            """{"id":"$it","firstName":"N$it"}"""
        }

    private fun listaDe(total: Int, vararg ids: String) =
        ids.joinToString(prefix = """{"data":[""", postfix = """],"meta":{"totalCount":$total}}""") {
            """{"id":"$it","firstName":"N$it"}"""
        }

    @Test
    fun `P1 pide pageSize 50, no limit, y manda la busqueda tal cual la escribio el cajero`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista("c1")))

        repository.fetchCustomers(search = "+52 81 2944 0042")

        val url = server.takeRequest().requestUrl!!
        assertEquals("/api/v1/mobile/venues/venue-1/customers", url.encodedPath)
        assertEquals("50", url.queryParameter("pageSize"))
        assertNull(url.queryParameter("limit"))
        assertEquals("+52 81 2944 0042", url.queryParameter("search"))
        assertEquals("createdAt", url.queryParameter("sortBy"))
        assertEquals("desc", url.queryParameter("sortOrder"))
    }

    @Test
    fun `sin texto no manda search`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista("c1")))

        repository.fetchCustomers()

        assertNull(server.takeRequest().requestUrl!!.queryParameter("search"))
    }

    @Test
    fun `lo recibido queda guardado para buscar sin red, sin repetir clientes`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista("c1", "c2")))
        server.enqueue(MockResponse().setBody(listaDe(total = 7, "c2", "c3")))

        repository.fetchCustomers()
        repository.fetchCustomers(search = "n")

        assertEquals(listOf("c1", "c2", "c3"), repository.clientesGuardados().map { it.id })
    }

    @Test
    fun `5a el cliente trae su descuento (o no), con campos desconocidos, y la lista en memoria lo conserva`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"data":[
                {"id":"c1","firstName":"Cecilia","campoNuevo":1,
                 "descuentoDelCliente":{"discountId":"d1","name":"Socia","type":"FIXED_AMOUNT","value":10,"maxDiscountAmount":null,"otro":true}},
                {"id":"c2","firstName":"Sin","descuentoDelCliente":null},
                {"id":"c3","firstName":"Viejo"}
                ],"meta":{"totalCount":3}}""",
            ),
        )

        val recibidos = repository.fetchCustomers().getOrThrow()
        val guardados = repository.clientesGuardados().associateBy { it.id }

        assertEquals(DescuentoDelCliente("d1", "Socia", "FIXED_AMOUNT", 10.0, null), recibidos[0].descuentoDelCliente)
        assertNull(recibidos[1].descuentoDelCliente)
        assertNull(recibidos[2].descuentoDelCliente)
        assertEquals("d1", guardados.getValue("c1").descuentoDelCliente?.discountId)
    }

    @Test
    fun `P1 al cambiar de sucursal los guardados de la otra no aparecen`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista("c1")))
        repository.fetchCustomers()

        every { secureStorage.venueId } returns "venue-2"

        assertEquals(emptyList<String>(), repository.clientesGuardados().map { it.id })
    }

    @Test
    fun `P1 una respuesta tardia de la sucursal anterior no borra ni ensucia los guardados de la nueva`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista("c1")).setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody(lista("c2")))

        // La búsqueda de la sucursal 1 sale y se queda en vuelo…
        val tardia = launch(Dispatchers.Default) { repository.fetchCustomers() }
        server.takeRequest()
        // …el cajero cambia a la sucursal 2 y ahí sí le contestan.
        every { secureStorage.venueId } returns "venue-2"
        repository.fetchCustomers()
        tardia.join()

        assertEquals(listOf("c2"), repository.clientesGuardados().map { it.id })
    }

    @Test
    fun `P1 una busqueda cancelada no se lee como fallo, se relanza la cancelacion`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista("c1")).setHeadersDelay(500, TimeUnit.MILLISECONDS))
        var resultado: Result<PaginaDeClientes>? = null

        val busqueda = launch(Dispatchers.Default) { resultado = repository.buscarClientes("Dan") }
        server.takeRequest() // ya salió: el cajero siguió tecleando
        busqueda.cancelAndJoin()

        assertTrue(busqueda.isCancelled)
        assertNull("una búsqueda cancelada no devuelve un «fallo» que se pinte como sin red", resultado)
    }

    // Auditoría A #10: el total que dice el servidor ya no se tira.
    @Test
    fun `P1 lee cuantos clientes cumplen la busqueda en todo el negocio y si el servidor topo`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1"}],"meta":{"totalCount":120,"pageSize":50,"currentPage":1,"totalPages":3,"hasNextPage":true,"hasPrevPage":false}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1"}],"meta":{"totalCount":6200,"searchCapped":true}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1"}],"pagination":{"total":7}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1"}]}"""))

        assertEquals(PaginaDeClientes(listOf(Customer(id = "c1")), total = 120, busquedaTopada = false), repository.buscarClientes("a").getOrThrow())
        assertEquals(PaginaDeClientes(listOf(Customer(id = "c1")), total = 6200, busquedaTopada = true), repository.buscarClientes("a").getOrThrow())
        assertEquals(7, repository.buscarClientes("a").getOrThrow().total)
        assertNull("servidor viejo sin total: no se inventa", repository.buscarClientes("a").getOrThrow().total)
    }

    // Auditoría B (B3): con más de 5000 coincidencias el servidor topa. `meta.totalCount` = las ALCANZABLES (5000, para
    // que el dashboard no ofrezca páginas vacías) y `meta.totalMatches` = el conteo EXACTO. La tablet dice el exacto.
    @Test
    fun `P1 busqueda topada dice el total exacto totalMatches, no las 5000 alcanzables`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1"}],"meta":{"totalCount":5000,"totalMatches":6200,"searchCapped":true}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1"}],"meta":{"totalCount":5000,"searchCapped":true}}"""))

        assertEquals(PaginaDeClientes(listOf(Customer(id = "c1")), total = 6200, busquedaTopada = true), repository.buscarClientes("a").getOrThrow())
        assertEquals(
            "sin totalMatches (servidor que no lo manda) queda el alcanzable, y sigue topada",
            PaginaDeClientes(listOf(Customer(id = "c1")), total = 5000, busquedaTopada = true),
            repository.buscarClientes("a").getOrThrow(),
        )
    }

    @Test
    fun `fetchCustomers sigue devolviendo la lista para quien solo la necesita (reservas)`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista("c1", "c2")))

        assertEquals(listOf("c1", "c2"), repository.fetchCustomers().getOrThrow().map { it.id })
    }

    // MARK: - Editar cliente (26-oct-2026)

    @Test
    fun `P1 editar hace PUT a la ruta del cliente, manda solo lo cambiado y conserva visitas y gasto`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"message":"Cliente actualizado","customer":{"id":"c1","firstName":"Ana","lastName":null,"phone":"+527351748538","email":null}}""",
            ),
        )
        val original = Customer(id = "c1", phone = "+527351748538", totalVisits = 1, totalSpent = 65.0)

        val resultado = repository.updateCustomer(original, UpdateCustomerRequest(firstName = "Ana")).getOrThrow()

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/api/v1/mobile/venues/venue-1/customers/c1", request.requestUrl!!.encodedPath)
        assertEquals("""{"firstName":"Ana"}""", request.body.readUtf8())
        assertEquals("Ana", resultado.firstName)
        assertEquals(1, resultado.totalVisits)
        assertEquals(65.0, resultado.totalSpent!!, 0.0)
        // Queda guardado para buscar sin red.
        assertEquals("Ana", repository.clientesGuardados().single().firstName)
    }

    // D4: la búsqueda del carrito sale, se edita el cliente y la respuesta (con el nombre viejo) llega después.
    @Test
    fun `P1 una busqueda que salio antes de editar no regresa el nombre viejo a lo guardado`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1","firstName":"Viejo"}]}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("""{"customer":{"id":"c1","firstName":"Ana"}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1","firstName":"Otro"}]}"""))

        val tardia = launch(Dispatchers.Default) { repository.fetchCustomers() }
        server.takeRequest() // ya salió con el dato viejo
        repository.updateCustomer(Customer(id = "c1", firstName = "Viejo"), UpdateCustomerRequest(firstName = "Ana")).getOrThrow()
        tardia.join()
        assertEquals("Ana", repository.clientesGuardados().single().firstName)

        // Una búsqueda que sale DESPUÉS de guardar sí actualiza.
        repository.fetchCustomers()
        assertEquals("Otro", repository.clientesGuardados().single().firstName)
    }

    // Codex r1 #1: el alta salió, se editó el mismo cliente y la respuesta del alta llegó al último.
    @Test
    fun `P1 un alta que contesta despues de editar al cliente no regresa el dato viejo`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"customer":{"id":"c1","firstName":"Viejo"}}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("""{"customer":{"id":"c1","firstName":"Ana"}}"""))

        val alta = launch(Dispatchers.Default) { repository.createCustomer(CreateCustomerRequest(firstName = "Viejo")) }
        server.takeRequest()
        repository.updateCustomer(Customer(id = "c1", firstName = "Viejo"), UpdateCustomerRequest(firstName = "Ana")).getOrThrow()
        alta.join()

        assertEquals("Ana", repository.clientesGuardados().single().firstName)
    }

    // Codex r1 #3: con la memoria llena, lo editado entra igual para buscarlo sin red.
    @Test
    fun `P1 con la memoria llena el cliente editado entra igual`() = runBlocking {
        server.enqueue(MockResponse().setBody(lista(*Array(CustomersRepository.TOPE_GUARDADOS) { "c$it" })))
        repository.fetchCustomers()
        server.enqueue(MockResponse().setBody("""{"customer":{"id":"fuera","firstName":"Ana"}}"""))

        repository.updateCustomer(Customer(id = "fuera"), UpdateCustomerRequest(firstName = "Ana")).getOrThrow()

        val guardados = repository.clientesGuardados()
        assertEquals("Ana", guardados.first { it.id == "fuera" }.firstName)
        assertEquals("sigue el tope: sale el más viejo", CustomersRepository.TOPE_GUARDADOS, guardados.size)
        assertTrue(guardados.none { it.id == "c0" })
    }

    @Test
    fun `los repetidos se traducen por codigo, no por el texto en ingles`() {
        assertEquals(
            "Ese teléfono ya es de otro cliente.",
            repository.errorAlEditar(400, """{"message":"Customer with phone 5512345678 already exists","code":"CUSTOMER_PHONE_TAKEN"}"""),
        )
        assertEquals(
            "Ese correo ya es de otro cliente.",
            repository.errorAlEditar(400, """{"message":"Customer with email a@b.mx already exists","code":"CUSTOMER_EMAIL_TAKEN"}"""),
        )
        assertEquals("No tienes permiso para editar clientes.", repository.errorAlEditar(403, """{"error":"Forbidden"}"""))
        assertEquals("Este cliente ya no existe en el negocio.", repository.errorAlEditar(404, "{}"))
        assertEquals("No se pudo guardar el cliente. Intenta de nuevo.", repository.errorAlEditar(500, "<html>"))
        // Un 400 de validación dice QUÉ dato está mal (el servidor ya lo manda en español).
        assertEquals(
            "El correo no es válido",
            repository.errorAlEditar(400, """{"message":"Error de validación: email: El correo no es válido"}"""),
        )
    }

    // hz:fee4d2f0:D1: el dueño eliminó a «Ana» en el panel. La tablet la tenía guardada; la siguiente búsqueda con red que la
    // cubre entera ya no la trae, así que tampoco debe salir sin red ni en la lista instantánea mientras contesta el servidor.
    @Test
    fun `D1 una busqueda completa que ya no trae a un guardado que cumple el texto lo olvida`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"ana","firstName":"Ana"},{"id":"beto","firstName":"Beto"}],"meta":{"totalCount":2}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[],"meta":{"totalCount":0}}"""))

        repository.fetchCustomers()
        repository.fetchCustomers(search = "ana").getOrThrow()

        assertEquals(listOf("beto"), repository.clientesGuardados().map { it.id })
    }

    @Test
    fun `D1 una busqueda incompleta o topada no olvida a nadie`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"ana","firstName":"Ana"}],"meta":{"totalCount":1}}"""))
        // 60 cumplen y sólo vinieron 50 (aquí ninguno es Ana): no se puede saber si Ana sigue.
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"x","firstName":"Anabel"}],"meta":{"totalCount":60}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[],"meta":{"totalCount":5000,"totalMatches":0,"searchCapped":true}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[]}""")) // servidor viejo: sin total

        repository.fetchCustomers()
        repository.fetchCustomers(search = "ana").getOrThrow()
        repository.fetchCustomers(search = "ana").getOrThrow()
        repository.fetchCustomers(search = "ana").getOrThrow()

        assertTrue(repository.clientesGuardados().any { it.id == "ana" })
    }

    @Test
    fun `D1 un alta que entro despues de que salio la busqueda no se olvida`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[],"meta":{"totalCount":0}}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("""{"customer":{"id":"ana","firstName":"Ana"}}"""))

        val tardia = launch(Dispatchers.Default) { repository.fetchCustomers(search = "ana") }
        server.takeRequest() // salió antes de que existiera Ana
        repository.createCustomer(CreateCustomerRequest(firstName = "Ana")).getOrThrow()
        tardia.join()

        assertEquals(listOf("ana"), repository.clientesGuardados().map { it.id })
    }

    @Test
    fun `D1 editar una ficha eliminada dice que fue eliminada y la olvida`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"ana","firstName":"Ana"}],"meta":{"totalCount":1}}"""))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Este cliente fue eliminado.","code":"CUSTOMER_DELETED"}"""))
        repository.fetchCustomers()

        val error = repository.updateCustomer(Customer(id = "ana", firstName = "Ana"), UpdateCustomerRequest(firstName = "Anita"))
            .exceptionOrNull() as RechazoAlEditarCliente

        assertEquals("Este cliente fue eliminado.", error.message)
        assertTrue(error.yaNoExiste)
        assertEquals(emptyList<String>(), repository.clientesGuardados().map { it.id })
    }

    // Codex r1 H5: «Actualizar» salió con Ana, el dueño la eliminó, editarla dio 409 y la tablet la olvidó; luego llega aquel GET.
    @Test
    fun `D1 una busqueda que salio antes de olvidarla no la regresa`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"ana","firstName":"Ana"}],"meta":{"totalCount":1}}""").setHeadersDelay(500, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"Este cliente fue eliminado.","code":"CUSTOMER_DELETED"}"""))

        var pintada: List<String>? = null
        var total: Int? = -1
        val tardia = launch(Dispatchers.Default) {
            val pagina = repository.buscarClientes().getOrThrow()
            pintada = pagina.clientes.map { it.id }
            total = pagina.total
        }
        server.takeRequest()
        repository.updateCustomer(Customer(id = "ana", firstName = "Ana"), UpdateCustomerRequest(firstName = "Anita"))
        tardia.join()

        assertEquals(emptyList<String>(), repository.clientesGuardados().map { it.id })
        assertEquals("tampoco la pinta (Codex r2 H5)", emptyList<String>(), pintada)
        assertEquals("ni la cuenta (Codex r3 H8)", 0, total)
    }

    // Codex r1 H5: una respuesta vieja que llega mientras otra búsqueda completa va en camino no la protege de olvidarse.
    @Test
    fun `D1 un dato viejo que llega antes que la busqueda completa no se salva de olvidarse`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"ana","firstName":"Ana"}],"meta":{"totalCount":1}}""").setHeadersDelay(300, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("""{"data":[],"meta":{"totalCount":0}}""").setHeadersDelay(900, TimeUnit.MILLISECONDS))

        val vieja = launch(Dispatchers.Default) { repository.fetchCustomers() }
        server.takeRequest()
        val completa = launch(Dispatchers.Default) { repository.fetchCustomers(search = "ana") }
        server.takeRequest()
        vieja.join()
        completa.join()

        assertEquals(emptyList<String>(), repository.clientesGuardados().map { it.id })
    }

    // Codex r2 H7: el dueño cambió «Ana» a «Anna». La búsqueda «ana» (vieja) la olvida; la de «anna», que salió después, sí la guarda.
    @Test
    fun `D1 olvidar por una busqueda vieja no tira la respuesta de una mas nueva`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1","firstName":"Ana"}],"meta":{"totalCount":1}}"""))
        server.enqueue(MockResponse().setBody("""{"data":[],"meta":{"totalCount":0}}""").setHeadersDelay(900, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"c1","firstName":"Anna"}],"meta":{"totalCount":1}}""").setHeadersDelay(1500, TimeUnit.MILLISECONDS))
        repository.fetchCustomers()

        val vieja = launch(Dispatchers.Default) { repository.fetchCustomers(search = "ana") }
        server.takeRequest()
        server.takeRequest()
        val nueva = launch(Dispatchers.Default) { repository.fetchCustomers(search = "anna") }
        server.takeRequest()
        vieja.join()
        nueva.join()

        assertEquals(listOf("Anna"), repository.clientesGuardados().map { it.firstName })
    }
}
