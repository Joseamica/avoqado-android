package com.avoqado.pos.pos.presentation.checkout

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.pos.data.ClassCheckoutSeed
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.presentation.cart.CartState
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.reservations.domain.ReservationsCapability
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    private val modo = MutableStateFlow(PosMode.RESTAURANT)
    private val aparato: PosModeManager = mockk { every { currentMode } returns modo }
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
        AnticipoDelClienteViewModel(api, red, { permisos }, VenueDateTimeFormatter(almacen), aparato, almacen)

    /** El cliente HTTP de verdad, con el interceptor que abriría «No tienes permiso» o el PIN de gerente. */
    private fun apiReal() = ReservationApi(
        almacen,
        OkHttpClient.Builder().addInterceptor(ForbiddenInterceptor(avisos, pinDeGerente)).build(),
        { server.url("/api/v1").toString().removeSuffix("/") },
    )

    private fun anticipo(cita: String = "cita-1", nombre: String? = "Ana", monto: String = "300", a: String = "2026-12-28T22:00:00.000Z") =
        AnticipoSinUsar(reservationId = cita, guestName = nombre, startsAt = a, amount = monto)

    private fun cuenta(orden: String = "orden-1", nombre: String? = "Ana", faltan: String = "500", productos: List<String> = listOf("corte")) =
        CuentaConAnticipo(orderId = orden, orderNumber = "RES-77", guestName = nombre, startsAt = "2026-12-28T16:00:00.000Z", productIds = productos, remaining = faltan)

    private fun renglon(producto: String, cuantos: Int = 1) = CartItem(type = CartItemType.ProductItem(producto), name = producto, unitPrice = 50000, quantity = cuantos)
    private val libre = CartItem(type = CartItemType.CustomAmount, name = "Otro importe", unitPrice = 80000)
    private fun ventaCon(vararg productos: String) = CartState(items = productos.map { renglon(it) })

    /** «Inscribir y cobrar»: los lugares de la clase quedan en la venta, ligada a la cita que se acaba de hacer. */
    private fun suClase(vararg mas: CartItem, inscritos: Int = 1, lugares: Int = inscritos) =
        CartState(items = listOf(renglon("clase", lugares)) + mas).conLaCita("cita-9", ClassCheckoutSeed.Seed("clase", inscritos))

    /** Lo que no es de una mesa se dice igual en cualquier aparato. */
    private fun textoDelAnticipo(a: AnticipoSinUsar, hora: String, puedeAbrir: Boolean) = textoDelAnticipo(a, hora, puedeAbrir, conMesas = true, cosa = "cita")
    private fun textoDeLaCuenta(c: CuentaConAnticipo, hora: String) = textoDeLaCuenta(c, hora, conMesas = true, cosa = "cita")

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

    /** Ronda 4, hallazgo 2: en Mostrador y en Citas no existe la pestaña «Mesas». */
    @Test fun `P1 la de una mesa dice en que aparato se cobra si este no esta en modo Mesas`() {
        val anticipo = anticipo().copy(isTableOrder = true)
        val cuenta = cuenta().copy(isTableOrder = true)
        val vm = vm(permisos = puede.copy(canRead = false))
        for (sinMesas in listOf(PosMode.RETAIL, PosMode.RESERVATIONS)) {
            modo.value = sinMesas
            assertEquals(
                "Ana trae $300.00 de anticipo de su cita de hoy a las 4:00 p. m. No le cobres aquí ese servicio: quítalo de esta venta, " +
                    "pide que marquen su llegada y cóbrale en Mesas, en un aparato que esté en ese modo, ya con el anticipo descontado.",
                vm.texto(anticipo),
            )
            assertEquals(
                "La cuenta de la cita de Ana de hoy a las 10:00 a. m. ya está abierta, con su anticipo descontado: faltan $500.00. " +
                    "Cóbrala en Mesas, en un aparato que esté en ese modo. Si su servicio está en esta venta, quítalo.",
                vm.texto(cuenta),
            )
            assertTrue("Cóbrala en Más › Cuentas (RES-77). " in vm.texto(cuenta()))
        }
        modo.value = PosMode.RESTAURANT
        assertTrue("cóbrale en Mesas, ya con" in vm.texto(anticipo))
        assertTrue("Cóbrala en Mesas. Si" in vm.texto(cuenta))
    }

    /** hz:b0318b41:D9: en un restaurante se reserva una mesa: ni «cita» ni «servicio». */
    @Test fun `en un restaurante dice reserva`() {
        every { almacen.venueType } returns "RESTAURANT"
        assertEquals("reserva", vm().cosa)
        assertEquals(
            "Ana trae $300.00 de anticipo de su reserva de hoy a las 4:00 p. m. Cóbrale desde su reserva y quita de esta venta lo que vayas a cobrarle ahí.",
            vm().texto(anticipo()),
        )
        val sinPermiso = vm(permisos = puede.copy(canRead = false))
        assertEquals(
            "Ana trae $300.00 de anticipo de su reserva de hoy a las 4:00 p. m. No le cobres aquí lo de su reserva: quítalo de esta venta, " +
                "pide que marquen su llegada y cóbrale en Mesas, ya con el anticipo descontado.",
            sinPermiso.texto(anticipo().copy(isTableOrder = true)),
        )
        assertEquals(
            "La cuenta de la reserva de Ana de hoy a las 10:00 a. m. ya está abierta, con su anticipo descontado: faltan $500.00. " +
                "Cóbrala en Mesas. Si algo de esa cuenta está en esta venta, quítalo.",
            vm().texto(cuenta().copy(isTableOrder = true)),
        )
        assertTrue(vm().texto(cuenta(faltan = "0")).startsWith("La reserva de Ana de hoy a las 10:00 a. m. ya se cobró. "))
        every { almacen.venueType } returns "SPA"
        assertEquals("cita", vm().cosa)
    }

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

    /** El SERVIDOR también contesta que no falta nada si ya se devolvió lo cobrado: sin la última frase, obedecer dejaba de cobrar esa parte. */
    @Test fun `P1 la cuenta ya cobrada lo dice, y que hacer si se la reembolsaron`() {
        for (cobrada in listOf("0", "0.00")) assertEquals(
            "La cita de Ana de hoy a las 10:00 a. m. ya se cobró. Si es la que estás cobrando, quítala de esta venta. " +
                "Si se la reembolsaron, cobra sólo lo que le devolvieron.",
            textoDeLaCuenta(cuenta(faltan = cobrada), "10:00 a. m."),
        )
        assertEquals(
            "La cita de este cliente de hoy a la 1:00 p. m. ya se cobró. Si es la que estás cobrando, quítala de esta venta. " +
                "Si se la reembolsaron, cobra sólo lo que le devolvieron.",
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

    private val masaje = AnticiposDeHoy(listOf(anticipo("masaje-sin-usar")), listOf(cuenta("masaje-abierto", productos = listOf("masaje"))))
    private val claseCobrada = cuenta("lugar-1", faltan = "0", productos = listOf("clase"))

    /** Ronda 3, hallazgo 2: quien inscribe a una clase leía «quítalo de esta venta» por OTRA clase, y quitaba la que sí debía cobrar. */
    @Test fun `P1 la venta que es nada mas su clase no avisa de ninguna`() {
        val todo = masaje.copy(cuentas = masaje.cuentas + claseCobrada)
        assertEquals(AnticiposDeHoy(), todo.paraLaVenta(suClase(), emptySet()))
        assertEquals("dos inscritos", AnticiposDeHoy(), todo.paraLaVenta(suClase(inscritos = 2), emptySet()))
        assertEquals("un lugar en cada renglón", AnticiposDeHoy(), todo.paraLaVenta(suClase(renglon("clase"), inscritos = 2, lugares = 1), emptySet()))
    }

    /** Ronda 4, hallazgo 1: con la clase en la venta se callaba el masaje que el cliente ya había pagado en parte, y se le cobraba completo. */
    @Test fun `P1 la clase con otro servicio avisa del anticipo sin usar y de la cuenta abierta`() {
        assertEquals(masaje, masaje.paraLaVenta(suClase(renglon("masaje")), emptySet()))
        val cobrado = AnticiposDeHoy(cuentas = listOf(cuenta(faltan = "0", productos = listOf("masaje"))))
        assertEquals("el masaje ya cobrado", cobrado, cobrado.paraLaVenta(suClase(renglon("masaje")), emptySet()))
    }

    /** Un importe libre no dice de qué es: puede ser el masaje. */
    @Test fun `P1 un importe libre junto a la clase tambien avisa`() {
        assertEquals(masaje, masaje.paraLaVenta(suClase(libre), emptySet()))
    }

    /** El yoga que se le está cobrando se debe, aunque ya haya pagado otro lugar: no se le pide quitarlo por llevar un shampoo. */
    @Test fun `P1 la clase con algo mas no dice que la clase ya se cobro`() {
        val pagada = AnticiposDeHoy(cuentas = listOf(claseCobrada))
        assertEquals(AnticiposDeHoy(), pagada.paraLaVenta(suClase(renglon("shampoo")), emptySet()))
    }

    /** «Agregar otro lugar» y la cantidad subida a 2: el lugar de más puede ser el que el cliente ya pagó. */
    @Test fun `P1 con mas lugares que los inscritos avisa, tambien de la clase ya cobrada`() {
        val todo = AnticiposDeHoy(listOf(anticipo()), listOf(claseCobrada))
        assertEquals(todo, todo.paraLaVenta(suClase(inscritos = 1, lugares = 2), emptySet()))
        assertEquals("repartidos en dos renglones", todo, todo.paraLaVenta(suClase(renglon("clase")), emptySet()))
        assertEquals("y con algo más", todo, todo.paraLaVenta(suClase(renglon("shampoo"), lugares = 2), emptySet()))
    }

    /** Un carrito guardado antes de que se anotara cuál era el producto de la cita: no se sabe, así que avisa. */
    @Test fun `el carrito viejo que no dice cual es su clase avisa`() {
        val todo = AnticiposDeHoy(listOf(anticipo()), listOf(claseCobrada))
        assertEquals(todo, todo.paraLaVenta(ventaCon("clase").copy(reservationId = "cita-9"), emptySet()))
    }

    /** El cliente ya pagó y llegó a su clase; el segundo lugar, en la misma clase y con el mismo producto, se debe completo. */
    @Test fun `P1 el segundo lugar en la misma clase se cobra sin aviso`() {
        val pagada = AnticiposDeHoy(cuentas = listOf(cuenta("lugar-1", faltan = "0", productos = listOf("clase"))))
        assertEquals(AnticiposDeHoy(), pagada.paraLaVenta(suClase(), emptySet()))
        assertEquals("sin su cita, la venta suelta de esa clase sí pregunta", pagada, pagada.paraLaVenta(ventaCon("clase"), emptySet()))
    }

    /** Cobrar una mesa trae esa cuenta a esta venta sin su cita. */
    @Test fun `la venta que ya es de esa cuenta no lleva su aviso`() {
        val todo = AnticiposDeHoy(cuentas = listOf(cuenta("orden-1"), cuenta("orden-2")))
        assertEquals(listOf("orden-2"), todo.paraLaVenta(CartState(), setOf("local-1", "orden-1")).cuentas.map { it.orderId })
        assertEquals(listOf("orden-1", "orden-2"), todo.paraLaVenta(CartState(), setOf("orden-9")).cuentas.map { it.orderId })
    }

    @Test fun `P1 la cuenta con saldo sale siempre y la cobrada solo con su producto en la venta`() {
        val todo = AnticiposDeHoy(cuentas = listOf(
            cuenta("con-saldo", faltan = "0.01"), cuenta("cobrada", faltan = "0", productos = listOf("corte", "barba")),
            cuenta("sin-productos", faltan = "0", productos = emptyList()),
        ))
        fun salen(vararg productos: String) = todo.paraLaVenta(ventaCon(*productos), emptySet()).cuentas.map { it.orderId }
        assertEquals(listOf("con-saldo", "cobrada"), salen("shampoo", "barba"))
        assertEquals(listOf("con-saldo"), salen("shampoo"))
        assertEquals(listOf("con-saldo"), salen())
    }

    /** Quien teclea «$800» en vez de tocar el servicio no se enteraba de que esa cita ya se había cobrado. Un paquete sí dice qué es. */
    @Test fun `P1 con un importe tecleado la cita ya cobrada tambien avisa`() {
        val cobrada = AnticiposDeHoy(cuentas = listOf(cuenta(faltan = "0")))
        val paquete = CartItem(type = CartItemType.CreditPack("p1"), name = "8 clases", unitPrice = 80000)
        fun avisa(vararg renglones: CartItem) = cobrada.paraLaVenta(CartState(items = renglones.toList()), emptySet()) == cobrada
        assertTrue(avisa(libre))
        assertTrue("junto a otro producto", avisa(renglon("shampoo"), libre))
        assertFalse("sólo otro producto", avisa(renglon("shampoo")))
        assertFalse("un paquete", avisa(paquete))
        // La segunda parte de una venta dividida: ese renglón lo pone la caja, y es de esta venta.
        val saldo = libre.copy(name = "Saldo pendiente")
        assertFalse("lo que falta de una venta dividida", avisa(saldo))
        assertTrue("y además un importe tecleado", avisa(saldo, libre))
        assertFalse("el carrito vacío", avisa())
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
                CuentaConAnticipo("orden-2", "RES-77", isTableOrder = true, "Ana", hora, listOf("corte", "barba"), "500"),
                // Sin los campos nuevos: sin folio, y como cuenta que no es de mesa.
                CuentaConAnticipo("orden-6", startsAt = hora, remaining = "0"),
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

    // MARK: - hz:0e9fdf20:D4 · lo que pagó al reservar en línea es un «depósito»

    @Test fun `lo que pago al reservar se llama deposito en todos los textos, y si el SERVIDOR no lo dice sigue siendo anticipo`() = runTest {
        for ((campo, palabra) in listOf(""","paidWhenBooking":true""" to "depósito", ""","paidWhenBooking":false""" to "anticipo", "" to "anticipo")) {
            server.enqueue(MockResponse().setBody(
                """{"deposits":[{"reservationId":"cita-1","guestName":"Ana","startsAt":"2026-12-28T22:00:00.000Z","amount":"300"$campo}],
                  "accounts":[{"reservationId":"cita-2","orderId":"orden-2","orderNumber":"RES-77","guestName":"Ana",
                    "startsAt":"2026-12-28T16:00:00.000Z","productIds":["corte"],"amount":"300","remaining":"500"$campo}]}""",
            ))
            val leidos = apiReal().unusedDeposits("ana").getOrThrow()
            assertEquals(
                "Ana trae $300.00 de $palabra de su cita de hoy a las 4:00 p. m. Cóbrale desde su cita y quita su servicio de esta venta.",
                textoDelAnticipo(leidos.sinUsar.single(), "4:00 p. m.", puedeAbrir = true),
            )
            assertEquals(
                "Ana trae $300.00 de $palabra de su cita de hoy a las 4:00 p. m. No le cobres aquí ese servicio: quítalo de esta venta, " +
                    "pide que marquen su llegada y cóbrale en Más › Cuentas, ya con el $palabra descontado.",
                textoDelAnticipo(leidos.sinUsar.single(), "4:00 p. m.", puedeAbrir = false),
            )
            assertEquals(
                "La cuenta de la cita de Ana de hoy a las 10:00 a. m. ya está abierta, con su $palabra descontado: faltan $500.00. " +
                    "Cóbrala en Más › Cuentas (RES-77). Si su servicio está en esta venta, quítalo.",
                textoDeLaCuenta(leidos.cuentas.single(), "10:00 a. m."),
            )
        }
    }
}
