package com.avoqado.pos.customers

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.data.CustomersRepository
import com.avoqado.pos.customers.data.RechazoAlEditarCliente
import com.avoqado.pos.customers.data.model.ContactoOculto
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.customers.data.model.UpdateCustomerRequest
import com.avoqado.pos.customers.domain.AVISO_SIN_RED_CLIENTES
import com.avoqado.pos.customers.domain.AVISO_SOLO_POR_NOMBRE_SERVIDOR
import com.avoqado.pos.customers.domain.AVISO_SOLO_POR_NOMBRE_SIN_RED
import com.avoqado.pos.customers.domain.ContactoEditado
import com.avoqado.pos.customers.domain.avisoDeBusquedaEnGuardados
import com.avoqado.pos.customers.domain.cambiosDeContacto
import com.avoqado.pos.customers.domain.erroresDeContacto
import com.avoqado.pos.customers.domain.marcarNombresRepetidos
import com.avoqado.pos.customers.domain.tituloSinResultados
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.estimates.data.model.Estimate
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.net.UnknownHostException

/**
 * hz:e255fb63:D1: quien no tiene `customers:view-contact` recibe el teléfono y el correo en `null` con `contactoOculto` al lado. La app
 * dice «Teléfono oculto» y nunca lo confunde con «no tiene».
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContactoOcultoTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private lateinit var repository: CustomersRepository
    private val storage = mockk<SecureStorage>(relaxed = true)

    private val ana = Customer("ana", firstName = "Ana", contactoOculto = ContactoOculto(telefono = true, correo = true))

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        every { storage.venueId } returns "venue-1"
        every { storage.userId } returns "mesera"
        repository = CustomersRepository(storage, OkHttpClient())
        repository.baseUrl = server.url("/api/v1").toString().trimEnd('/')
    }

    @After
    fun tearDown() = server.shutdown()

    private fun lista(vararg clientes: String) =
        MockResponse().setBody("""{"data":[${clientes.joinToString(",")}],"meta":{"totalCount":${clientes.size}}}""")

    private val anaOculta =
        """{"id":"ana","firstName":"Ana","phone":null,"email":null,"contactoOculto":{"telefono":true,"correo":true},"nombreRepetido":true}"""

    // MARK: - Modelo

    @Test
    fun `P1 lo oculto se dice oculto y lo vacio sigue vacio`() = runBlocking {
        server.enqueue(lista(anaOculta, """{"id":"eva","firstName":"Eva"}""", """{"id":"leo","firstName":"Leo","phone":"+525511112222"}"""))

        val (oculta, vacia, visible) = repository.fetchCustomers().getOrThrow()

        assertEquals("Teléfono oculto", oculta.telefonoVisible)
        assertEquals("Correo oculto", oculta.correoVisible)
        assertEquals("Teléfono oculto", oculta.displayContact)
        assertTrue(oculta.nombreRepetido)
        // Un SERVIDOR de antes no manda ninguno de los dos campos: todo igual que hoy.
        assertNull(vacia.displayContact)
        assertNull(vacia.contactoOculto)
        assertFalse(vacia.nombreRepetido)
        assertEquals("+525511112222", visible.displayContact)
    }

    @Test
    fun `sólo el correo oculto se lee como correo, no como telefono`() {
        val c = Customer("c", firstName = "Ana", contactoOculto = ContactoOculto(correo = true))
        assertNull(c.telefonoVisible)
        assertEquals("Correo oculto", c.displayContact)
    }

    @Test
    fun `un presupuesto dice Telefono oculto en lugar de quitar el renglon`() {
        val json = Json { ignoreUnknownKeys = true }
        val p = json.decodeFromString<Estimate>("""{"id":"e","customerPhone":null,"contactoOculto":{"telefono":true,"correo":false}}""")
        assertEquals("Teléfono oculto", p.telefonoVisible)
        assertNull(p.correoVisible)
    }

    // MARK: - Editar

    @Test
    fun `P1 guardarle el telefono a quien no tenia y que vuelva oculto conserva que si tiene`() = runBlocking {
        server.enqueue(
            MockResponse().setBody("""{"customer":{"id":"eva","firstName":"Eva","phone":null,"email":null,"contactoOculto":{"telefono":true,"correo":false}}}"""),
        )

        val eva = repository.updateCustomer(Customer("eva", firstName = "Eva", nombreRepetido = true), UpdateCustomerRequest(phone = "5511112222"))
            .getOrThrow()

        assertEquals(ContactoOculto(telefono = true), eva.contactoOculto)
        assertTrue("el PUT no recalcula los nombres repetidos: se conserva", eva.nombreRepetido)
        assertEquals("Teléfono oculto", repository.clientesGuardados().single().telefonoVisible)
    }

    @Test
    fun `P1 el rechazo por contacto oculto se dice con el texto del SERVIDOR`() = runBlocking {
        val texto = "Este cliente ya tiene un teléfono guardado. Pídele a un gerente que lo cambie."
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"$texto","code":"CONTACTO_OCULTO"}"""))

        val e = repository.updateCustomer(ana, UpdateCustomerRequest(phone = "5511112222")).exceptionOrNull() as RechazoAlEditarCliente

        assertEquals(texto, e.message)
        assertTrue(e.contactoOculto)
        assertEquals("No tienes permiso para editar clientes.", repository.errorAlEditar(403, """{"error":"Forbidden"}"""))
    }

    @Test
    fun `P1 con PIN de gerente el rechazo por contacto oculto no se lee como falta de PIN`() = runTest {
        val texto = "Este cliente ya tiene un teléfono guardado. Pídele a un gerente que lo cambie."
        val repo = mockk<CustomersRepository>(relaxed = true)
        val override = mockk<ManagerOverrideCoordinator>(relaxed = true) { coEvery { preauthorize(any()) } returns true }
        val ajustes = mockk<TpvSettingsRepository>(relaxed = true) { every { managerPinOverrideEnabled } returns MutableStateFlow(true) }
        val rol = mockk<RoleManager>(relaxed = true) { every { canEditCustomers } returns false }
        coEvery { repo.updateCustomer(any(), any()) } returns Result.failure(RechazoAlEditarCliente(403, texto, contactoOculto = true))
        val vm = CustomersViewModel(repo, rol, override, ajustes)

        vm.onEditarTocado(ana)
        advanceUntilIdle()
        vm.guardarEdicion(ContactoEditado("Ana", "", "5511112222", "")) {}
        advanceUntilIdle()

        assertEquals(texto, vm.errorDeEdicion.value)
        assertEquals(ana, vm.clienteEnEdicion.value)
    }

    @Test
    fun `P1 guardar sin tocar lo oculto no manda el telefono ni el correo ni los exige`() {
        val editado = ContactoEditado("Ana María", "", "", "")
        assertEquals(emptyMap<Any, String>(), erroresDeContacto(ana, editado))
        assertEquals(UpdateCustomerRequest(firstName = "Ana María"), cambiosDeContacto(ana, editado))
    }

    // MARK: - Buscar sin red

    @Test
    fun `P1 sin red un telefono o un correo con clientes ocultos dice que solo se busca por nombre`() {
        for (texto in listOf("55 1111 2222", "2222", "ana@correo.mx")) {
            assertEquals(texto, AVISO_SOLO_POR_NOMBRE_SIN_RED, avisoDeBusquedaEnGuardados(texto, listOf(ana), sinRed = true))
            assertEquals(texto, AVISO_SOLO_POR_NOMBRE_SERVIDOR, avisoDeBusquedaEnGuardados(texto, listOf(ana), sinRed = false))
        }
        assertEquals("Sin conexión sólo puedes buscar por nombre", AVISO_SOLO_POR_NOMBRE_SIN_RED)
        // Por nombre sí se puede, y sin nadie oculto todo sigue como hoy.
        assertEquals(AVISO_SIN_RED_CLIENTES, avisoDeBusquedaEnGuardados("Ana", listOf(ana), sinRed = true))
        assertEquals(AVISO_SIN_RED_CLIENTES, avisoDeBusquedaEnGuardados("2222", listOf(Customer("x", phone = "55")), sinRed = true))
        assertEquals("No se encontraron clientes", tituloSinResultados(AVISO_SIN_RED_CLIENTES))
        assertEquals("No se encontraron clientes", tituloSinResultados(null))
        assertEquals("Busca por nombre", tituloSinResultados(AVISO_SOLO_POR_NOMBRE_SIN_RED))
    }

    @Test
    fun `P1 la lista sin red encuentra por nombre, dice que solo por nombre y marca a los que se llaman igual`() = runTest {
        val tocaya = Customer("tocaya", firstName = "ÁNA ", contactoOculto = ContactoOculto(telefono = true))
        val repo = mockk<CustomersRepository>(relaxed = true)
        every { repo.clientesGuardados() } returns listOf(ana, tocaya)
        coEvery { repo.buscarClientes(any()) } returns Result.failure(UnknownHostException("sin red"))
        val vm = CustomersViewModel(repo, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

        vm.onQueryChange("5511112222")
        advanceUntilIdle()
        assertEquals(AVISO_SOLO_POR_NOMBRE_SIN_RED, vm.avisoDeGuardados.value)
        assertEquals(emptyList<Customer>(), vm.customers.value)

        vm.onQueryChange("ana")
        advanceUntilIdle()
        assertEquals(AVISO_SIN_RED_CLIENTES, vm.avisoDeGuardados.value)
        assertEquals(listOf("ana" to true, "tocaya" to true), vm.customers.value.map { it.id to it.nombreRepetido })
    }

    @Test
    fun `los que se distinguen por su contacto no se marcan`() {
        val a = Customer("a", firstName = "Ana", phone = "+525511112222")
        val b = Customer("b", firstName = "Ana", phone = "+525533334444")
        assertEquals(listOf(a), marcarNombresRepetidos(listOf(a), listOf(a, b)))
        assertEquals(listOf(ana), marcarNombresRepetidos(listOf(ana), listOf(ana, Customer("eva", firstName = "Eva"))))
    }

    // MARK: - Lo guardado al cambiar de persona

    @Test
    fun `P1 lo que vio la gerente no lo ve la mesera que entra despues`() = runBlocking {
        every { storage.userId } returns "gerente"
        every { storage.venuePermissions } returns listOf("customers:read", "customers:view-contact")
        server.enqueue(lista("""{"id":"leo","firstName":"Leo","phone":"+525511112222"}"""))
        repository.fetchCustomers()
        assertEquals("+525511112222", repository.clientesGuardados().single().phone)

        every { storage.userId } returns "mesera"
        every { storage.venuePermissions } returns listOf("customers:read")

        val leo = repository.clientesGuardados().single()
        assertEquals("Leo", leo.firstName)
        assertNull(leo.phone)
        assertEquals("Teléfono oculto", leo.telefonoVisible)
        assertNull("no tenía correo", leo.correoVisible)
    }

    @Test
    fun `con un SERVIDOR que no oculta nada, cambiar de persona no tapa lo guardado`() = runBlocking {
        every { storage.userId } returns "gerente"
        every { storage.venuePermissions } returns listOf("customers:read")
        server.enqueue(lista("""{"id":"leo","firstName":"Leo","phone":"+525511112222"}"""))
        repository.fetchCustomers()
        every { storage.userId } returns "mesera"
        assertEquals("+525511112222", repository.clientesGuardados().single().phone)
    }

    @Test
    fun `P1 si el dueño buscó antes y a la mesera le llega uno oculto, se tapa lo que habia`() = runBlocking {
        every { storage.userId } returns "dueño"
        every { storage.venuePermissions } returns listOf("*:*")
        server.enqueue(lista("""{"id":"leo","firstName":"Leo","phone":"+525511112222"}"""))
        repository.fetchCustomers()
        every { storage.userId } returns "mesera"
        every { storage.venuePermissions } returns listOf("customers:read")
        server.enqueue(lista(anaOculta))
        repository.fetchCustomers("Ana")
        assertEquals(listOf("Teléfono oculto", "Teléfono oculto"), repository.clientesGuardados().map { it.telefonoVisible })
    }

    // MARK: - Recibo «al del cliente»

    @Test
    fun `P1 de quien elegimos se sabe si su contacto esta oculto, aunque no este guardado`() = runBlocking {
        server.enqueue(lista("""{"id":"otra","firstName":"Ana"}""", anaOculta))
        assertEquals(ContactoOculto(telefono = true, correo = true), repository.contactoOcultoDe("ana", "Ana"))
        val peticion = server.takeRequest()
        assertEquals("Ana", peticion.requestUrl!!.queryParameter("search"))
        // Ya guardado: no vuelve a preguntar.
        assertEquals(ContactoOculto(telefono = true, correo = true), repository.contactoOcultoDe("ana", "Ana"))
        assertNull(repository.contactoOcultoDe("otra", "Ana"))
        assertEquals(1, server.requestCount)
    }
}
