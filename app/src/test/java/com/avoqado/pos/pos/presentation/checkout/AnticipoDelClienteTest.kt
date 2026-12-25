package com.avoqado.pos.pos.presentation.checkout

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.domain.ReservationsCapability
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.TimeZone

/** hz:0e9fdf20:D1 (R16): la caja se entera de que el cliente ya dejó un anticipo de su cita de hoy, y nunca estorba la venta. */
class AnticipoDelClienteTest {

    @get:Rule val mainRule = MainDispatcherRule()

    private val almacen: SecureStorage = mockk(relaxed = true) {
        every { venueId } returns "v1"
        every { venueTimezone } returns "America/Mexico_City"
    }
    private val api: ReservationApi = mockk()
    private val red: ConnectivityMonitor = mockk { every { isOnline() } returns true }
    private val puede = ReservationsCapability(canRead = true, canCreate = false, canUpdate = false, canCancel = false)
    private val zonaDelAparato = TimeZone.getDefault()
    private lateinit var server: MockWebServer
    private val avisos = ErrorNotifier()
    private val pinDeGerente = mockk<ManagerOverrideCoordinator>()

    @Before fun abrir() { server = MockWebServer().apply { start() } }

    @After fun cerrar() {
        server.shutdown()
        TimeZone.setDefault(zonaDelAparato)
    }

    private fun vm(api: ReservationApi = this.api, permisos: ReservationsCapability = puede) =
        AnticipoDelClienteViewModel(api, red, { permisos }, VenueDateTimeFormatter(almacen))

    /** El cliente HTTP de verdad, con el interceptor que abriría «No tienes permiso» o el PIN de gerente. */
    private fun apiReal() = ReservationApi(
        almacen,
        OkHttpClient.Builder().addInterceptor(ForbiddenInterceptor(avisos, pinDeGerente)).build(),
        { server.url("/api/v1").toString().removeSuffix("/") },
    )

    private fun anticipo(cita: String = "cita-1", nombre: String? = "Ana", monto: String = "300", a: String = "2026-12-28T22:00:00.000Z") =
        AnticipoSinUsar(reservationId = cita, guestName = nombre, startsAt = a, serviceName = "Corte", amount = monto)

    // MARK: - El texto

    @Test fun `con permiso manda a cobrar desde su cita`() = assertEquals(
        "Ana trae $300.00 de anticipo de su cita de hoy a las 4:00 p. m. Cóbrale desde su cita y quita su servicio de esta venta.",
        textoDelAnticipo(anticipo(), "4:00 p. m.", puedeAbrir = true),
    )

    @Test fun `sin permiso manda con recepcion`() = assertEquals(
        "Ana trae $300.00 de anticipo de su cita de hoy a las 4:00 p. m. Pide a recepción que marque su llegada antes de cobrar.",
        textoDelAnticipo(anticipo(), "4:00 p. m.", puedeAbrir = false),
    )

    @Test fun `sin nombre es este cliente`() {
        for (sinNombre in listOf(null, "", " ")) {
            val texto = textoDelAnticipo(anticipo(nombre = sinNombre), "4:00 p. m.", puedeAbrir = true)
            assertTrue(texto, texto.startsWith("Este cliente trae $300.00 de anticipo de su cita"))
        }
    }

    @Test fun `el monto siempre lleva centavos, como el resto de la caja`() {
        fun monto(amount: String) = textoDelAnticipo(anticipo(monto = amount), "4:00 p. m.", true).substringAfter("trae ").substringBefore(" de")
        assertEquals("$300.00", monto("300"))
        assertEquals("$300.50", monto("300.5"))
        assertEquals("$1,250.00", monto("1250"))
        assertEquals("$4.35", monto("4.35"))
    }

    @Test fun `la una va en singular`() {
        assertTrue("a la 1:00 p. m." in textoDelAnticipo(anticipo(), "1:00 p. m.", true))
        assertTrue("a las 11:00 a. m." in textoDelAnticipo(anticipo(), "11:00 a. m.", true))
    }

    @Test fun `la hora es la del negocio, no la del aparato`() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        val hora = { zona: String ->
            every { almacen.venueTimezone } returns zona
            vm().texto(anticipo()).substringAfter("a las ").substringBefore(" Cóbrale")
        }
        assertEquals("4:00 p. m.", hora("America/Mexico_City"))
        assertEquals("2:00 p. m.", hora("America/Tijuana"))
        assertEquals("5:00 p. m.", hora("America/Cancun"))
    }

    // MARK: - Cuándo sale

    @Test fun `cambia de cliente con la primera consulta en el aire y solo queda lo del segundo`() = runTest {
        val deAna = CompletableDeferred<Result<List<AnticipoSinUsar>>>()
        // La respuesta tardía llega aunque la consulta ya se haya cancelado.
        coEvery { api.unusedDeposits("ana") } coAnswers { withContext(NonCancellable) { deAna.await() } }
        coEvery { api.unusedDeposits("luis") } returns Result.success(listOf(anticipo("cita-luis", "Luis")))
        val vm = vm()

        vm.preguntar("ana", null)
        vm.preguntar("luis", null)
        assertEquals(listOf("cita-luis"), vm.anticipos.value.map { it.reservationId })
        deAna.complete(Result.success(listOf(anticipo("cita-ana"))))

        assertEquals(listOf("cita-luis"), vm.anticipos.value.map { it.reservationId })
    }

    @Test fun `al quitar o cambiar al cliente el aviso del anterior se va al instante`() = runTest {
        coEvery { api.unusedDeposits("ana") } returns Result.success(listOf(anticipo()))
        coEvery { api.unusedDeposits("luis") } coAnswers { CompletableDeferred<Result<List<AnticipoSinUsar>>>().await() }
        val vm = vm()

        vm.preguntar("ana", null)
        assertEquals(1, vm.anticipos.value.size)
        vm.preguntar("luis", null)
        assertEquals(emptyList<AnticipoSinUsar>(), vm.anticipos.value)

        vm.preguntar("ana", null)
        assertEquals(1, vm.anticipos.value.size)
        vm.preguntar(null, null)
        assertEquals(emptyList<AnticipoSinUsar>(), vm.anticipos.value)
    }

    @Test fun `la venta que ya es de esa cita no lleva su aviso y la de otra cita si`() = runTest {
        coEvery { api.unusedDeposits("ana") } returns Result.success(listOf(anticipo("cita-1"), anticipo("cita-2")))
        val vm = vm()

        vm.preguntar("ana", "cita-1")
        assertEquals(listOf("cita-2"), vm.anticipos.value.map { it.reservationId })
        vm.preguntar("ana", "cita-9")
        assertEquals(listOf("cita-1", "cita-2"), vm.anticipos.value.map { it.reservationId })
    }

    @Test fun `volver de su cita vuelve a preguntar y el anticipo ya usado desaparece`() = runTest {
        coEvery { api.unusedDeposits("ana") } returnsMany listOf(Result.success(listOf(anticipo())), Result.success(emptyList()))
        val vm = vm()

        vm.preguntar("ana", null)
        assertEquals(1, vm.anticipos.value.size)
        vm.preguntar("ana", null)

        assertEquals(emptyList<AnticipoSinUsar>(), vm.anticipos.value)
        coVerify(exactly = 2) { api.unusedDeposits("ana") }
    }

    // MARK: - Ya se atendió en su cita, y su servicio sigue en esta venta

    private val YA_SE_ATENDIO = "El anticipo de Ana ya se atendió en su cita. Si su servicio se cobra ahí, quítalo de esta venta."
    private val CORTE = mapOf("corte" to 1, "shampoo" to 2)

    /** Una venta con productos y con el aviso de su anticipo; [luego] es lo que contesta la API al volver de la cita. */
    private fun conElAviso(luego: List<Result<List<AnticipoSinUsar>>>, nombre: String = "Ana", piezas: Map<String, Int> = CORTE): AnticipoDelClienteViewModel {
        coEvery { api.unusedDeposits("ana") } returnsMany (listOf(Result.success(listOf(anticipo(nombre = nombre)))) + luego)
        return vm().apply {
            carrito("venta-1", piezas)
            preguntar("ana", null)
            assertNull(yaSeAtendio.value)
        }
    }
    private val vacia = Result.success(emptyList<AnticipoSinUsar>())
    private val fallo = Result.failure<List<AnticipoSinUsar>>(java.net.SocketTimeoutException("timeout"))

    @Test fun `P1 se atendio en su cita y su servicio sigue en la venta - lo dice, y volver a preguntar no lo quita`() = runTest {
        val vm = conElAviso(listOf(vacia, vacia, fallo))
        vm.preguntar("ana", null)
        assertEquals(emptyList<AnticipoSinUsar>(), vm.anticipos.value)
        assertEquals(YA_SE_ATENDIO, vm.yaSeAtendio.value)
        repeat(2) { vm.preguntar("ana", null) }
        assertEquals(YA_SE_ATENDIO, vm.yaSeAtendio.value)

        val sinNombre = conElAviso(listOf(vacia), nombre = " ")
        sinNombre.preguntar("ana", null)
        assertEquals("El anticipo de este cliente ya se atendió en su cita. Si su servicio se cobra ahí, quítalo de esta venta.", sinNombre.yaSeAtendio.value)
    }

    @Test fun `P1 una lectura fallida o sin red no es una lista vacia - sigue el aviso de antes`() = runTest {
        val vm = conElAviso(listOf(fallo))
        vm.preguntar("ana", null)
        assertEquals(1, vm.anticipos.value.size)
        assertNull(vm.yaSeAtendio.value)
        every { red.isOnline() } returns false
        vm.preguntar("ana", null)
        assertEquals(1, vm.anticipos.value.size)
        assertNull(vm.yaSeAtendio.value)
    }

    /** Un anticipo que no se puede leer se salta, pero si no queda ninguno legible no se afirma que ya no hay. */
    @Test fun `P1 una lista con puros anticipos ilegibles es un fallo, no una lista vacia`() = runTest {
        server.enqueue(MockResponse().setBody("""{"deposits":[{"reservationId":"cita-1","startsAt":"2026-12-28T22:00:00.000Z","amount":"N/A"}]}"""))
        server.enqueue(MockResponse().setBody("""{"deposits":[]}"""))
        assertTrue(apiReal().unusedDeposits("ana").isFailure)
        assertEquals(emptyList<AnticipoSinUsar>(), apiReal().unusedDeposits("ana").getOrThrow())
    }

    @Test fun `otro cliente no lo hereda, ni el mismo cuando vuelve`() = runTest {
        coEvery { api.unusedDeposits("luis") } returns vacia
        for (otro in listOf("luis", null)) {
            val vm = conElAviso(listOf(vacia, vacia))
            vm.preguntar("ana", null)
            assertEquals(YA_SE_ATENDIO, vm.yaSeAtendio.value)
            vm.preguntar(otro, null)
            assertNull(vm.yaSeAtendio.value)
            vm.preguntar("ana", null)
            assertNull(vm.yaSeAtendio.value)
        }
    }

    /** Lo que vio la venta de antes no es de ésta: aquí nunca hubo aviso. */
    @Test fun `una venta nueva con el mismo cliente empieza de cero`() = runTest {
        val vm = conElAviso(listOf(vacia))
        vm.carrito("venta-2", CORTE)
        vm.preguntar("ana", null)
        assertEquals(emptyList<AnticipoSinUsar>(), vm.anticipos.value)
        assertNull(vm.yaSeAtendio.value)
    }

    @Test fun `se va al quitar un producto, al vaciar el carrito y con otra venta, y agregar no lo quita`() = runTest {
        val conGel = CORTE + ("gel" to 1)
        for ((venta, piezas) in listOf(
            "venta-1" to conGel - "corte", "venta-1" to conGel + ("shampoo" to 1), "venta-1" to emptyMap(), "venta-2" to conGel,
        )) {
            val vm = conElAviso(listOf(vacia, vacia))
            vm.preguntar("ana", null)
            vm.carrito("venta-1", conGel)
            assertEquals(YA_SE_ATENDIO, vm.yaSeAtendio.value)
            vm.carrito(venta, piezas)
            assertNull("$venta $piezas", vm.yaSeAtendio.value)
            // Volver a ponerlo, o preguntar otra vez, no lo revive.
            vm.carrito(venta, conGel)
            vm.preguntar("ana", null)
            assertNull(vm.yaSeAtendio.value)
        }
    }

    @Test fun `no sale con el carrito vacio, ni si nunca hubo anticipo, ni en la venta de esa misma cita`() = runTest {
        val sinProductos = conElAviso(listOf(vacia), piezas = emptyMap())
        sinProductos.preguntar("ana", null)
        assertNull(sinProductos.yaSeAtendio.value)

        val laDeSuCita = conElAviso(listOf(Result.success(listOf(anticipo())), vacia))
        repeat(2) { laDeSuCita.preguntar("ana", "cita-1") }
        assertNull(laDeSuCita.yaSeAtendio.value)

        coEvery { api.unusedDeposits("luis") } returns vacia
        val nunca = vm().apply { carrito("venta-1", CORTE) }
        repeat(2) { nunca.preguntar("luis", null) }
        assertNull(nunca.yaSeAtendio.value)
    }

    /** Deshicieron su llegada: el anticipo vuelve a estar sin usar. */
    @Test fun `si el anticipo vuelve a estar sin usar, regresa el aviso de siempre`() = runTest {
        val vm = conElAviso(listOf(vacia, Result.success(listOf(anticipo()))))
        repeat(2) { vm.preguntar("ana", null) }
        assertEquals(1, vm.anticipos.value.size)
        assertNull(vm.yaSeAtendio.value)
    }

    // MARK: - Nunca estorba

    @Test fun `sin red no se pregunta y lo que ya se sabia de ese cliente se queda`() = runTest {
        coEvery { api.unusedDeposits("ana") } returns Result.success(listOf(anticipo()))
        val vm = vm()
        every { red.isOnline() } returns false
        vm.preguntar("ana", null)
        assertEquals(emptyList<AnticipoSinUsar>(), vm.anticipos.value)
        coVerify(exactly = 0) { api.unusedDeposits(any()) }

        every { red.isOnline() } returns true
        vm.preguntar("ana", null)
        every { red.isOnline() } returns false
        vm.preguntar("ana", null)
        assertEquals(1, vm.anticipos.value.size)
        coVerify(exactly = 1) { api.unusedDeposits(any()) }
    }

    @Test fun `la peticion va de fondo a la sucursal de la sesion y trae los datos`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"deposits":[{"reservationId":"cita-1","guestName":null,"startsAt":"2026-12-28T22:00:00.000Z","serviceName":null,"amount":"300","campoNuevo":1}]}""",
        ))

        val leidos = apiReal().unusedDeposits("ana").getOrThrow()

        assertEquals(listOf(AnticipoSinUsar("cita-1", null, "2026-12-28T22:00:00.000Z", null, "300")), leidos)
        val peticion = server.takeRequest()
        assertEquals("GET", peticion.method)
        assertEquals("/api/v1/mobile/venues/v1/customers/ana/unused-deposits", peticion.path)
        assertEquals("1", peticion.getHeader(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test fun `un anticipo ilegible se salta y los demas si se avisan`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"deposits":[
                {"reservationId":"cita-1","startsAt":"2026-12-28T22:00:00.000Z","amount":"N/A"},
                {"reservationId":"cita-2","startsAt":"mañana","amount":"300"},
                {"reservationId":"cita-3","startsAt":"2026-12-28T22:00:00.000Z","amount":null},
                "otra cosa",
                {"reservationId":"cita-5","startsAt":"2026-12-28T22:00:00.000Z","amount":"300"}
            ]}""",
        ))

        assertEquals(listOf("cita-5"), apiReal().unusedDeposits("ana").getOrThrow().map { it.reservationId })
    }

    @Test fun `un 403, un 500 o una respuesta ilegible no ensenan nada ni el aviso de permisos`() = runTest {
        val sinPermiso = """{"error":"Forbidden","message":"Permission 'orders:create' required","required":"orders:create","overridable":true}"""
        for (respuesta in listOf(
            MockResponse().setResponseCode(403).setBody(sinPermiso),
            MockResponse().setResponseCode(500),
            MockResponse().setResponseCode(404).setBody("{}"),
            MockResponse().setBody("<html>"),
            MockResponse().setBody("{}"),
        )) {
            server.enqueue(respuesta)
            assertTrue("$respuesta", apiReal().unusedDeposits("ana").isFailure)
        }
        assertEquals("cada una llegó al servidor, una vez", 5, server.requestCount)
        assertNull(avisos.forbiddenError.value)
        verify { pinDeGerente wasNot Called }

        coEvery { api.unusedDeposits("ana") } returns Result.failure(IllegalStateException("500"))
        val vm = vm()
        vm.preguntar("ana", null)
        assertEquals(emptyList<AnticipoSinUsar>(), vm.anticipos.value)
    }

    @Test fun `con el servidor mudo se rinde a los 5 segundos`() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val desde = System.nanoTime()

        assertTrue(apiReal().unusedDeposits("ana").isFailure)

        assertEquals(1, server.requestCount)
        val segundos = (System.nanoTime() - desde) / 1_000_000_000.0
        assertTrue("tardó $segundos s", segundos < 7)
    }
}
