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
        AnticipoSinUsar(reservationId = cita, guestName = nombre, startsAt = a, amount = monto)

    private fun cuenta(cita: String = "cita-1", orden: String = "orden-1", nombre: String? = "Ana", faltan: String = "500", productos: List<String> = listOf("corte")) =
        CuentaConAnticipo(reservationId = cita, orderId = orden, orderNumber = "RES-77", guestName = nombre, startsAt = "2026-12-28T16:00:00.000Z", productIds = productos, remaining = faltan)

    private fun deHoy(vararg sinUsar: AnticipoSinUsar) = Result.success(AnticiposDeHoy(sinUsar.toList()))
    private val AnticipoDelClienteViewModel.citas get() = deHoy.value.sinUsar.map { it.reservationId }

    // MARK: - El texto

    @Test fun `con permiso manda a cobrar desde su cita`() = assertEquals(
        "Ana trae $300.00 de anticipo de su cita de hoy a las 4:00 p. m. Cóbrale desde su cita y quita su servicio de esta venta.",
        textoDelAnticipo(anticipo(), "4:00 p. m.", puedeAbrir = true),
    )

    /** hallazgo 1: marcar la llegada no basta, porque esta venta sigue cobrando el servicio completo. */
    @Test fun `P1 sin permiso manda a quitarlo de la venta y cobrarlo en Cuentas`() = assertEquals(
        "Ana trae $300.00 de anticipo de su cita de hoy a las 5:00 p. m. No le cobres aquí ese servicio: quítalo de esta venta, " +
            "pide que marquen su llegada y cóbrale en Más › Cuentas, ya con el anticipo descontado.",
        textoDelAnticipo(anticipo(), "5:00 p. m.", puedeAbrir = false),
    )

    /** Ronda 3, hallazgo 1: «Cuentas» enseña la de una mesa, pero ahí no se cobra. */
    @Test fun `P1 sin permiso y con mesa manda a cobrarlo en Mesas`() = assertEquals(
        "Ana trae $300.00 de anticipo de su cita de hoy a las 5:00 p. m. No le cobres aquí ese servicio: quítalo de esta venta, " +
            "pide que marquen su llegada y cóbrale en Mesas, ya con el anticipo descontado.",
        textoDelAnticipo(anticipo().copy(isTableOrder = true), "5:00 p. m.", puedeAbrir = false),
    )

    @Test fun `con permiso el texto es el mismo aunque la cita tenga mesa`() = assertEquals(
        textoDelAnticipo(anticipo(), "4:00 p. m.", puedeAbrir = true),
        textoDelAnticipo(anticipo().copy(isTableOrder = true), "4:00 p. m.", puedeAbrir = true),
    )

    @Test fun `P1 la cuenta con saldo dice de que cita es, cuanto falta y donde se cobra`() {
        fun texto(faltan: String, nombre: String? = "Ana") = textoDeLaCuenta(cuenta(faltan = faltan, nombre = nombre), "10:00 a. m.")
        assertEquals(
            "La cuenta de la cita de Ana de hoy a las 10:00 a. m. ya está abierta, con su anticipo descontado: faltan $500.00. " +
                "Cóbrala en Más › Cuentas (RES-77). Si su servicio está en esta venta, quítalo.",
            texto("500"),
        )
        for (sinFolio in listOf(null, "", " ")) assertEquals(
            "La cuenta de la cita de Ana de hoy a las 10:00 a. m. ya está abierta, con su anticipo descontado: faltan $500.00. " +
                "Cóbrala en Más › Cuentas. Si su servicio está en esta venta, quítalo.",
            textoDeLaCuenta(cuenta().copy(orderNumber = sinFolio), "10:00 a. m."),
        )
        assertEquals(
            "La cuenta de la cita de Ana de hoy a la 1:00 p. m. ya está abierta, con su anticipo descontado: faltan $500.00. " +
                "Cóbrala en Mesas. Si su servicio está en esta venta, quítalo.",
            textoDeLaCuenta(cuenta().copy(isTableOrder = true), "1:00 p. m."),
        )
        assertTrue(texto("1250.5"), "faltan $1,250.50. " in texto("1250.5"))
        assertTrue(texto("0.35"), "faltan $0.35. " in texto("0.35"))
        for (sinNombre in listOf(null, "", " ")) assertTrue(texto("500", sinNombre).startsWith("La cuenta de la cita de este cliente de hoy a las 10:00 a. m. ya está abierta, "))
    }

    @Test fun `P1 la cuenta ya cobrada lo dice`() {
        for (cobrada in listOf("0", "0.00")) assertEquals(
            "La cita de Ana de hoy a las 10:00 a. m. ya se cobró. Si es la que estás cobrando, quítala de esta venta.",
            textoDeLaCuenta(cuenta(faltan = cobrada), "10:00 a. m."),
        )
        assertEquals(
            "La cita de este cliente de hoy a la 1:00 p. m. ya se cobró. Si es la que estás cobrando, quítala de esta venta.",
            textoDeLaCuenta(cuenta(faltan = "0", nombre = null).copy(isTableOrder = true), "1:00 p. m."),
        )
    }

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
            val deLaCuenta = vm().texto(cuenta().copy(startsAt = anticipo().startsAt)).substringAfter("a las ").substringBefore(" ya está")
            vm().texto(anticipo()).substringAfter("a las ").substringBefore(" Cóbrale").also { assertEquals(it, deLaCuenta) }
        }
        assertEquals("4:00 p. m.", hora("America/Mexico_City"))
        assertEquals("2:00 p. m.", hora("America/Tijuana"))
        assertEquals("5:00 p. m.", hora("America/Cancun"))
    }

    // MARK: - Cuándo sale

    @Test fun `cambia de cliente con la primera consulta en el aire y solo queda lo del segundo`() = runTest {
        val deAna = CompletableDeferred<Result<AnticiposDeHoy>>()
        // La respuesta tardía llega aunque la consulta ya se haya cancelado.
        coEvery { api.unusedDeposits("ana") } coAnswers { withContext(NonCancellable) { deAna.await() } }
        coEvery { api.unusedDeposits("luis") } returns deHoy(anticipo("cita-luis", "Luis"))
        val vm = vm()

        vm.preguntar("ana")
        vm.preguntar("luis")
        assertEquals(listOf("cita-luis"), vm.citas)
        deAna.complete(deHoy(anticipo("cita-ana")))

        assertEquals(listOf("cita-luis"), vm.citas)
    }

    @Test fun `al quitar o cambiar al cliente el aviso del anterior se va al instante`() = runTest {
        coEvery { api.unusedDeposits("ana") } returns Result.success(AnticiposDeHoy(listOf(anticipo()), listOf(cuenta("cita-2"))))
        coEvery { api.unusedDeposits("luis") } coAnswers { CompletableDeferred<Result<AnticiposDeHoy>>().await() }
        val vm = vm()
        for (otro in listOf("luis", null)) {
            vm.preguntar("ana")
            assertEquals(listOf(1, 1), vm.deHoy.value.run { listOf(sinUsar.size, cuentas.size) })
            vm.preguntar(otro)
            assertEquals(AnticiposDeHoy(), vm.deHoy.value)
        }
    }

    /** Volver de su cita, o empezar otra venta con ella: la caja pinta lo último que contestó el SERVIDOR. */
    @Test fun `el mismo cliente vuelve a preguntar y lo de antes se cambia por lo nuevo`() = runTest {
        val yaConCuenta = AnticiposDeHoy(cuentas = listOf(cuenta()))
        coEvery { api.unusedDeposits("ana") } returnsMany listOf(deHoy(anticipo()), Result.success(yaConCuenta), deHoy())
        val vm = vm()

        vm.preguntar("ana")
        assertEquals(listOf("cita-1"), vm.citas)
        vm.preguntar("ana")
        assertEquals(yaConCuenta, vm.deHoy.value)
        vm.preguntar("ana")
        assertEquals(AnticiposDeHoy(), vm.deHoy.value)
        coVerify(exactly = 3) { api.unusedDeposits("ana") }
    }

    // MARK: - Qué toca decir en esta venta

    /** Ronda 3, hallazgo 2: quien inscribe a una clase leía «quítalo de esta venta» por OTRA clase, y quitaba la que sí debía cobrar. */
    @Test fun `P1 la venta que ya es de una cita no avisa de ninguna, ni de la suya ni de otra`() {
        val todo = AnticiposDeHoy(listOf(anticipo("cita-1"), anticipo("cita-2")), listOf(cuenta("cita-3"), cuenta("cita-4", faltan = "0")))
        for (suya in listOf("cita-1", "cita-3", "cita-4", "cita-9")) assertEquals(suya, AnticiposDeHoy(), todo.paraLaVenta(suya, emptySet(), setOf("corte")))
        assertEquals(todo, todo.paraLaVenta(null, emptySet(), setOf("corte")))
    }

    /** El cliente ya pagó y llegó a su clase; el segundo lugar, en la misma clase y con el mismo producto, se debe completo. */
    @Test fun `P1 el segundo lugar en la misma clase se cobra sin aviso`() {
        val pagada = AnticiposDeHoy(cuentas = listOf(cuenta("lugar-1", faltan = "0", productos = listOf("clase"))))
        assertEquals(AnticiposDeHoy(), pagada.paraLaVenta("lugar-2", emptySet(), setOf("clase")))
        assertEquals("sin su cita, la venta suelta de esa clase sí pregunta", pagada, pagada.paraLaVenta(null, emptySet(), setOf("clase")))
    }

    /** Cobrar una mesa trae esa cuenta a esta venta sin su cita. */
    @Test fun `la venta que ya es de esa cuenta no lleva su aviso`() {
        val todo = AnticiposDeHoy(cuentas = listOf(cuenta("cita-1", "orden-1"), cuenta("cita-2", "orden-2")))
        assertEquals(listOf("orden-2"), todo.paraLaVenta(null, setOf("local-1", "orden-1"), emptySet()).cuentas.map { it.orderId })
        assertEquals(listOf("orden-1", "orden-2"), todo.paraLaVenta(null, setOf("orden-9"), emptySet()).cuentas.map { it.orderId })
    }

    @Test fun `P1 la cuenta con saldo sale siempre y la cobrada solo con su producto en la venta`() {
        val todo = AnticiposDeHoy(cuentas = listOf(
            cuenta("con-saldo", "o1", faltan = "0.01"), cuenta("cobrada", "o2", faltan = "0", productos = listOf("corte", "barba")),
            cuenta("sin-productos", "o3", faltan = "0", productos = emptyList()),
        ))
        fun citas(vararg productos: String) = todo.paraLaVenta(null, emptySet(), productos.toSet()).cuentas.map { it.reservationId }
        assertEquals(listOf("con-saldo", "cobrada"), citas("shampoo", "barba"))
        assertEquals(listOf("con-saldo"), citas("shampoo"))
        assertEquals(listOf("con-saldo"), citas())
    }

    // MARK: - Nunca estorba

    @Test fun `sin red no se pregunta, y lo que ya se sabia de ese cliente se queda tambien si la lectura falla`() = runTest {
        val sabido = AnticiposDeHoy(listOf(anticipo()), listOf(cuenta("cita-2")))
        coEvery { api.unusedDeposits("ana") } returnsMany listOf(Result.success(sabido), Result.failure(java.net.SocketTimeoutException("timeout")))
        val vm = vm()
        every { red.isOnline() } returns false
        vm.preguntar("ana")
        assertEquals(AnticiposDeHoy(), vm.deHoy.value)
        coVerify(exactly = 0) { api.unusedDeposits(any()) }

        every { red.isOnline() } returns true
        repeat(2) { vm.preguntar("ana") }
        assertEquals(sabido, vm.deHoy.value)
        every { red.isOnline() } returns false
        vm.preguntar("ana")
        assertEquals(sabido, vm.deHoy.value)
        coVerify(exactly = 2) { api.unusedDeposits(any()) }
    }

    @Test fun `la peticion va de fondo a la sucursal de la sesion y trae los datos`() = runTest {
        server.enqueue(MockResponse().setBody(
            """{"deposits":[{"reservationId":"cita-1","guestName":null,"startsAt":"2026-12-28T22:00:00.000Z","amount":"300","campoNuevo":1}]}""",
        ))

        val leidos = apiReal().unusedDeposits("ana").getOrThrow()

        // Un SERVIDOR anterior no trae `accounts`: ninguna cuenta, y lo demás igual.
        assertEquals(AnticiposDeHoy(listOf(AnticipoSinUsar("cita-1", startsAt = "2026-12-28T22:00:00.000Z", amount = "300"))), leidos)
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

        assertEquals(listOf("cita-5"), apiReal().unusedDeposits("ana").getOrThrow().sinUsar.map { it.reservationId })
    }

    @Test fun `P1 lee a la vez el anticipo sin usar y las cuentas, y se salta la que no se puede leer`() = runTest {
        val hora = "2026-12-25T23:00:00.000Z"
        server.enqueue(MockResponse().setBody(
            """{"deposits":[{"reservationId":"cita-1","startsAt":"2026-12-28T22:00:00.000Z","amount":"300","isTableOrder":true},
                {"reservationId":"cita-0","startsAt":"2026-12-28T22:00:00.000Z","amount":"300","isTableOrder":null}],
              "accounts":[
                {"reservationId":"cita-2","orderId":"orden-2","orderNumber":"RES-77","isTableOrder":true,"guestName":"Ana","startsAt":"$hora",
                 "serviceName":"Corte","productIds":["corte","barba"],"amount":"300","remaining":"500"},
                {"reservationId":"cita-3","orderId":"orden-3","startsAt":"$hora","productIds":["corte"],"amount":"300","remaining":"N/A"},
                {"reservationId":"cita-4","orderId":"orden-4","startsAt":"$hora","productIds":["corte"],"amount":"300","remaining":null},
                {"reservationId":"cita-5","startsAt":"$hora","productIds":["corte"],"amount":"300","remaining":"500"},
                {"reservationId":"cita-7","orderId":"orden-7","startsAt":"mañana","productIds":["corte"],"amount":"300","remaining":"500"},
                "otra cosa",
                {"reservationId":"cita-6","orderId":"orden-6","guestName":null,"startsAt":"$hora","productIds":[],"amount":"300","remaining":"0"}
              ]}""",
        ))

        val leidos = apiReal().unusedDeposits("ana").getOrThrow()

        assertEquals(listOf("cita-1" to true, "cita-0" to null), leidos.sinUsar.map { it.reservationId to it.isTableOrder })
        assertEquals(
            listOf(
                CuentaConAnticipo("cita-2", "orden-2", "RES-77", isTableOrder = true, "Ana", hora, listOf("corte", "barba"), "500"),
                // Sin los campos nuevos: sin folio, y como cuenta que no es de mesa.
                CuentaConAnticipo("cita-6", "orden-6", startsAt = hora, remaining = "0"),
            ),
            leidos.cuentas,
        )
    }

    @Test fun `sin cuentas o con cuentas que no son una lista, lo demas se lee igual`() = runTest {
        for (cuentas in listOf("[]", "null", "{}", "\"otra cosa\"")) {
            server.enqueue(MockResponse().setBody(
                """{"deposits":[{"reservationId":"cita-1","startsAt":"2026-12-28T22:00:00.000Z","amount":"300"}],"accounts":$cuentas}""",
            ))
            val leidos = apiReal().unusedDeposits("ana").getOrThrow()
            assertEquals(cuentas, listOf(1, 0), listOf(leidos.sinUsar.size, leidos.cuentas.size))
        }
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
        vm.preguntar("ana")
        assertEquals(AnticiposDeHoy(), vm.deHoy.value)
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
