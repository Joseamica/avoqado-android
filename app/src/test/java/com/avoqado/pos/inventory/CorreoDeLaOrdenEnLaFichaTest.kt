package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.DesenlaceDelCorreo
import com.avoqado.pos.inventory.data.EN_DUDA_CORREO
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.SIN_CONEXION_CORREO
import com.avoqado.pos.inventory.data.model.CorreoAlProveedor
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.UltimoCorreo
import com.avoqado.pos.inventory.data.model.textoDeLaFicha
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.AvisoDeExito
import com.avoqado.pos.inventory.presentation.InventoryViewModel
import com.avoqado.pos.inventory.presentation.LEYENDO_LA_ORDEN
import com.avoqado.pos.inventory.presentation.LecturaDeLaFicha
import com.avoqado.pos.inventory.presentation.NO_SE_PUDO_LEER_LA_ORDEN
import com.avoqado.pos.inventory.presentation.SIN_CONEXION_ESTADO_DE_ORDEN
import com.avoqado.pos.scale.ScaleSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:99a60f18:D1 (founder, «A», como Square): «Enviar orden» sólo cambia el estado y DESPUÉS se pregunta «¿Mandar el pedido por
 * correo?». Qué pasó con el correo lo dice el SERVIDOR (15-dic): la ficha enseña la orden que él contesta y la tablet no lo deduce.
 * Al mandar se regresa la `revision` que enseñaba la ficha: con ella el SERVIDOR distingue el mismo envío de uno nuevo.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CorreoDeLaOrdenEnLaFichaTest {
    private val scheduler = TestCoroutineScheduler()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher(scheduler))

    private val repository = mockk<InventoryRepository>(relaxed = true)
    private var persona = "staff-1"

    private val correo = CorreoAlProveedor(correo = "compras@proveedor.mx", puedeMandar = true)
    private val borrador = PurchaseOrder(
        id = "po-1", venueId = "venue-a", supplierName = "Harinas del Centro", status = "DRAFT",
        createdAt = "", createdByName = "", updatedAt = "2026-12-09T18:00:00.000Z",
    )
    private val enviada = borrador.copy(status = "SENT", updatedAt = "2026-12-09T18:05:00.000Z", correoAlProveedor = correo)
    private val salio = UltimoCorreo("ENVIADO", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z")
    /** La orden como la contesta el SERVIDOR después de mandar el correo. */
    private val infoMandada = correo.copy(revision = 2, ultimo = salio, pudoLlegar = salio)
    private val yaMandada = enviada.copy(correoAlProveedor = infoMandada)
    /** Lo que se mandó en cada toque: versión, correo y la revisión que enseñaba la ficha. */
    private val toques = mutableListOf<Triple<String, String, Int>>()
    private var permisos: com.avoqado.pos.core.domain.RoleManager? = null

    private fun correoResponde(vararg desenlaces: DesenlaceDelCorreo) {
        val fila = ArrayDeque(desenlaces.toList())
        coEvery { repository.mandarCorreo(any(), any(), any(), any(), any()) } coAnswers {
            toques += Triple(secondArg<String>(), thirdArg<String>(), arg<Int>(3))
            fila.removeFirst()
        }
    }

    private fun viewModel(): InventoryViewModel {
        val factory = mockk<RefreshGateFactory>()
        every { factory.create(any(), any()) } returns RefreshGate(clock = { Duration.ZERO }, random = { 0.5 })
        every { repository.purchaseOrders } returns MutableStateFlow(emptyList())
        every { repository.stockCounts } returns MutableStateFlow(emptyList())
        every { repository.stockItems } returns MutableStateFlow(emptyList())
        every { repository.countableRawMaterials } returns MutableStateFlow(emptyList())
        every { repository.venueIdActual() } returns "venue-a"
        every { repository.personaEnSesion() } answers { persona }
        every { repository.selloDeSesion() } returns 7L
        coEvery { repository.leerOrden(any(), any()) } returns null
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", any(), any()) } returns Result.success(enviada)
        return InventoryViewModel(
            repository = repository,
            planManager = mockk<PlanManager>(relaxed = true),
            scaleSettingsRepository = mockk<ScaleSettingsRepository>(relaxed = true),
            stockRefresher = mockk<StockRefresher>(relaxed = true),
            refreshGateFactory = factory,
            borradores = mockk<BorradorDeConteoStore>(relaxed = true) {
                every { leer() } returns null
                every { cancelacionesPendientes() } returns emptyList()
            },
            connectivityMonitor = mockk<ConnectivityMonitor>().also {
                every { it.isConnected } returns MutableStateFlow(true)
                every { it.isServerReachable } returns MutableStateFlow(true)
            },
            inventoryCountSyncCoordinator = null,
            roleManager = permisos,
        )
    }

    private fun enviarOrden(vm: InventoryViewModel) {
        vm.selectPurchaseOrder(borrador)
        vm.updatePurchaseOrderStatus("po-1", "SENT")
    }

    @Test
    fun `P1 enviar orden no manda correo - pregunta con la version nueva`() = runTest(scheduler) {
        val vm = viewModel()

        enviarOrden(vm)

        val pregunta = vm.correoPorMandar.value
        assertNotNull(pregunta)
        assertEquals("compras@proveedor.mx", pregunta!!.correo)
        assertEquals("2026-12-09T18:05:00.000Z", pregunta.version)
        assertEquals(enviada, vm.selectedPurchaseOrder.value)
        coVerify(exactly = 0) { repository.mandarCorreo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 mandar - palomita, se cierra y la ficha enseña lo que contesto el servidor, sin otra consulta`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx", infoMandada))
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()

        assertNull(vm.correoPorMandar.value)
        assertEquals(AvisoDeExito("¡Correo enviado!", "compras@proveedor.mx"), vm.avisoDeExito.value)
        assertEquals(listOf(Triple("2026-12-09T18:05:00.000Z", "compras@proveedor.mx", 0)), toques)
        assertEquals(yaMandada, vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P1 sin confirmar - lo dice, ofrece reintentar y repite exactamente lo mismo`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.SinConfirmar, DesenlaceDelCorreo.Enviado("compras@proveedor.mx", infoMandada))
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()
        val enDuda = vm.correoPorMandar.value!!
        assertEquals(EN_DUDA_CORREO, enDuda.error)
        assertTrue(enDuda.reintentar && enDuda.enDuda)
        vm.mandarCorreo()

        assertEquals(1, toques.toSet().size)
        assertEquals(2, toques.size)
        assertNull(vm.correoPorMandar.value)
    }

    @Test
    fun `P1 ya enviado, mandarlo otra vez a proposito es otro envio`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx", infoMandada), DesenlaceDelCorreo.Enviado("compras@proveedor.mx", infoMandada))
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()

        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        vm.mandarCorreo()

        assertEquals(listOf(0, 2), toques.map { it.third })
    }

    @Test
    fun `P1 mientras se manda no se cierra, y si entra otra persona no pinta nada`() = runTest(scheduler) {
        val respuesta = CompletableDeferred<DesenlaceDelCorreo>()
        coEvery { repository.mandarCorreo(any(), any(), any(), any(), any()) } coAnswers { respuesta.await() }
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()
        vm.cerrarCorreo()
        assertTrue(vm.correoPorMandar.value!!.enviando)
        persona = "staff-2"
        respuesta.complete(DesenlaceDelCorreo.Enviado("compras@proveedor.mx", infoMandada))

        assertNull(vm.correoPorMandar.value)
        assertNull(vm.avisoDeExito.value)
    }

    @Test
    fun `P1 la orden cambio - se relee la ficha y el aviso lo dice sin reintentar`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.Rechazado("La orden cambió desde que la abriste. Ábrela de nuevo antes de mandarla."),
        )
        val releida = enviada.copy(updatedAt = "2026-12-09T18:10:00.000Z", notes = "editada en el panel")
        val vm = viewModel()
        enviarOrden(vm)
        coEvery { repository.leerOrden("po-1", any()) } returns releida

        vm.mandarCorreo()

        assertEquals(releida, vm.selectedPurchaseOrder.value)
        assertEquals(false, vm.correoPorMandar.value?.reintentar)
        vm.cerrarCorreo()
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        assertEquals("2026-12-09T18:10:00.000Z", vm.correoPorMandar.value?.version)
    }

    @Test
    fun `P2 sin correo que mandar - palomita de orden enviada y ninguna pregunta`() = runTest(scheduler) {
        val vm = viewModel()
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", any(), any()) } returns Result.success(
            enviada.copy(correoAlProveedor = CorreoAlProveedor(puedeMandar = false, motivo = "El proveedor no tiene correo.")),
        )

        enviarOrden(vm)

        assertNull(vm.correoPorMandar.value)
        assertEquals(AvisoDeExito("¡Orden enviada!", "Harinas del Centro"), vm.avisoDeExito.value)
    }

    @Test
    fun `P2 al abrir la ficha se queda con la orden del servidor entera, con su version y su correo (Codex r9 8)`() = runTest(scheduler) {
        val vm = viewModel()
        val delServidor = enviada.copy(updatedAt = "2026-12-09T19:00:00.000Z")
        coEvery { repository.leerOrden("po-1", any()) } returns delServidor

        vm.selectPurchaseOrder(enviada.copy(correoAlProveedor = null))

        assertEquals(delServidor, vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P2 al abrir la ficha no pisa una version mas nueva que ya tiene`() = runTest(scheduler) {
        val vm = viewModel()
        coEvery { repository.leerOrden("po-1", any()) } returns enviada.copy(updatedAt = "2026-12-09T17:00:00.000Z")

        vm.selectPurchaseOrder(enviada)

        assertEquals(enviada.copy(correoAlProveedor = correo.copy(puedeMandar = false)), vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P2 enviar orden sin red lo dice y no pregunta por el correo`() = runTest(scheduler) {
        val vm = viewModel()
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", any(), any()) } returns Result.failure(java.net.UnknownHostException("api"))

        enviarOrden(vm)

        assertEquals(SIN_CONEXION_ESTADO_DE_ORDEN, vm.errorMessage.value)
        assertNull(vm.correoPorMandar.value)
        assertEquals("DRAFT", vm.selectedPurchaseOrder.value?.status)
    }

    @Test
    fun `P2 un rechazo del servidor al enviar se lee tal cual`() = runTest(scheduler) {
        val motivo = "Esta orden del reorden está por enviar. Ábrela en el panel de Avoqado para revisarla y enviarla al proveedor."
        val vm = viewModel()
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", any(), any()) } returns Result.failure(Exception(motivo))

        enviarOrden(vm)

        assertEquals(motivo, vm.errorMessage.value)
    }

    @Test
    fun `P1 Codex r8 2 - cerrar en duda y volver a tocar dice que ya vio la duda - el servidor termina ese envio`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.SinConfirmar, DesenlaceDelCorreo.Enviado("compras@proveedor.mx", infoMandada))
        val vm = viewModel()
        enviarOrden(vm)
        // Al releer, la ficha ya dice «No sabemos si salió», con su revisión.
        val enDuda = UltimoCorreo("EN_DUDA", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z")
        coEvery { repository.leerOrden(any(), any()) } returns
            enviada.copy(correoAlProveedor = correo.copy(revision = 1, ultimo = enDuda, pudoLlegar = enDuda))
        vm.mandarCorreo()
        vm.cerrarCorreo()
        assertEquals("EN_DUDA", vm.selectedPurchaseOrder.value!!.correoAlProveedor!!.ultimo!!.estado)

        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        assertNull("la ventana no avisa, como Square", vm.correoPorMandar.value!!.error)
        vm.mandarCorreo()

        assertEquals(listOf(0, 1), toques.map { it.third })
        assertEquals("ENVIADO", vm.selectedPurchaseOrder.value!!.correoAlProveedor!!.ultimo!!.estado)
    }

    @Test
    fun `P1 Codex r11 6 - un reintento que ya no se puede repetir igual - no se confirmo, sin reintentar, y se relee la ficha`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.SinConfirmar,
            DesenlaceDelCorreo.Rechazado("No sabemos si salió el correo de tu primer intento, y ya no se puede repetir igual.", enDuda = true),
        )
        val releida = enviada.copy(updatedAt = "2026-12-09T18:10:00.000Z", notes = "editada en el panel")
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()
        coEvery { repository.leerOrden("po-1", any()) } returns releida

        vm.mandarCorreo()

        val c = vm.correoPorMandar.value!!
        assertEquals("No sabemos si salió el correo de tu primer intento, y ya no se puede repetir igual.", c.error)
        assertEquals(true, c.enDuda)
        assertEquals(false, c.reintentar)
        assertEquals(releida, vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P1 Codex r12 4 - tras un intento en duda, el no del reintento (sin permiso) no dice que no salio`() = runTest(scheduler) {
        // El 403 sólo dice que ESTE toque no pasó; el primero pudo llegarle al proveedor.
        correoResponde(
            DesenlaceDelCorreo.SinConfirmar,
            DesenlaceDelCorreo.Rechazado("No tienes permiso para esta acción."),
        )
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()

        vm.mandarCorreo()

        val c = vm.correoPorMandar.value!!
        assertEquals(true, c.enDuda)
        assertEquals(false, c.reintentar)
        assertEquals("No sabemos si salió el correo de tu primer intento. No tienes permiso para esta acción.", c.error)
    }

    @Test
    fun `P1 Codex r13 1 - enviado sin lo del correo en la respuesta - la ficha la relee`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx", info = null))
        val vm = viewModel()
        enviarOrden(vm)
        coEvery { repository.leerOrden(any(), any()) } returns yaMandada

        vm.mandarCorreo()

        assertEquals(yaMandada, vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P1 Codex r14 3 - una relectura que empezo antes del envio no borra Correo enviado`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx", infoMandada))
        val vieja = CompletableDeferred<PurchaseOrder?>()
        val vm = viewModel()
        enviarOrden(vm)
        coEvery { repository.leerOrden(any(), any()) } coAnswers { vieja.await() }
        vm.selectPurchaseOrder(enviada)
        vm.mandarCorreo()

        vieja.complete(enviada)

        assertEquals(yaMandada, vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P1 Codex r15 3 - de dos relecturas cruzadas gana la ultima que se pidio`() = runTest(scheduler) {
        val (primera, segunda) = List(2) { CompletableDeferred<PurchaseOrder?>() }
        val vm = viewModel()
        coEvery { repository.leerOrden(any(), any()) } coAnswers { primera.await() }
        vm.selectPurchaseOrder(enviada)
        coEvery { repository.leerOrden(any(), any()) } coAnswers { segunda.await() }
        vm.selectPurchaseOrder(enviada)

        segunda.complete(yaMandada)
        primera.complete(enviada)

        assertEquals(yaMandada, vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P1 la orden y el correo se ponen al dia cada uno por su lado`() = runTest(scheduler) {
        val editada = enviada.copy(updatedAt = "2026-12-09T19:00:00.000Z", notes = "editada en el panel")
        val respuesta = CompletableDeferred<PurchaseOrder?>()
        val vm = viewModel()
        coEvery { repository.leerOrden(any(), any()) } coAnswers { respuesta.await() }
        vm.selectPurchaseOrder(yaMandada)

        // Trae la orden nueva, leída antes de que el correo saliera.
        respuesta.complete(editada)

        assertEquals(editada.copy(correoAlProveedor = infoMandada), vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P1 Codex r18 6 - una lectura atrasada no vuelve a ofrecer Mandar en una orden ya recibida`() = runTest(scheduler) {
        val recibida = enviada.copy(
            status = "RECEIVED", updatedAt = "2026-12-09T19:00:00.000Z",
            correoAlProveedor = correo.copy(puedeMandar = false, motivo = "La orden ya se recibió completa."),
        )
        val (primera, segunda) = List(2) { CompletableDeferred<PurchaseOrder?>() }
        val vm = viewModel()
        coEvery { repository.leerOrden(any(), any()) } coAnswers { primera.await() }
        vm.selectPurchaseOrder(enviada)
        coEvery { repository.leerOrden(any(), any()) } coAnswers { segunda.await() }
        vm.selectPurchaseOrder(enviada)

        segunda.complete(recibida)
        primera.complete(enviada)
        assertEquals(recibida, vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P1 Codex r18 2 - al reabrir no se ofrece Mandar con la copia - hasta la lectura de ahora, con su revision`() = runTest(scheduler) {
        val lectura = CompletableDeferred<PurchaseOrder?>()
        val vm = viewModel()
        coEvery { repository.leerOrden(any(), any()) } coAnswers { lectura.await() }
        val copia = enviada.copy(correoAlProveedor = correo.copy(revision = 1, ultimo = salio.copy(estado = "EN_DUDA")))

        vm.selectPurchaseOrder(copia)
        assertEquals("EN_DUDA", vm.selectedPurchaseOrder.value!!.correoAlProveedor!!.ultimo!!.estado)
        assertEquals(false, vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!))

        lectura.complete(yaMandada)
        assertTrue(vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!))
        assertEquals(2, vm.correoPorMandar.value!!.revision)
    }

    @Test
    fun `P1 Codex r19 2 - la lectura de una apertura anterior no prende ni apaga Mandar por correo`() = runTest(scheduler) {
        val sinCorreo = enviada.copy(correoAlProveedor = CorreoAlProveedor(null, false, "El proveedor no tiene correo.", 0))
        val (primera, segunda) = List(2) { CompletableDeferred<PurchaseOrder?>() }
        val vm = viewModel()
        // Cancelada a medio guardar en el aparato, la lectura anterior todavía regresa lo que traía (Codex r20 #2).
        coEvery { repository.leerOrden(any(), any()) } coAnswers { runCatching { primera.await() }.getOrDefault(sinCorreo) }
        vm.selectPurchaseOrder(sinCorreo.copy(correoAlProveedor = null))
        coEvery { repository.leerOrden(any(), any()) } coAnswers { segunda.await() }
        vm.selectPurchaseOrder(sinCorreo.copy(correoAlProveedor = null))

        // La anterior contesta antes que la vigente: no dice nada de «Mandar por correo».
        primera.complete(enviada)
        assertNull(vm.selectedPurchaseOrder.value!!.correoAlProveedor)
        assertEquals(LecturaDeLaFicha.LEYENDO, vm.lecturaDeLaFicha.value)

        segunda.complete(enviada)
        assertEquals(enviada, vm.selectedPurchaseOrder.value)
        assertEquals(LecturaDeLaFicha.AL_DIA, vm.lecturaDeLaFicha.value)
    }

    @Test
    fun `P1 Codex r19 3 - si la ficha no se pudo leer lo dice y Reintentar trae Mandar por correo`() = runTest(scheduler) {
        val vm = viewModel()
        vm.selectPurchaseOrder(enviada)
        assertEquals(LecturaDeLaFicha.FALLO, vm.lecturaDeLaFicha.value)
        assertEquals(NO_SE_PUDO_LEER_LA_ORDEN, vm.avisoDeLectura(vm.selectedPurchaseOrder.value!!, vm.lecturaDeLaFicha.value))

        val lectura = CompletableDeferred<PurchaseOrder?>()
        coEvery { repository.leerOrden(any(), any()) } coAnswers { lectura.await() }
        vm.volverALeerLaFicha()
        assertEquals(LEYENDO_LA_ORDEN, vm.avisoDeLectura(vm.selectedPurchaseOrder.value!!, vm.lecturaDeLaFicha.value))

        lectura.complete(enviada)
        assertNull(vm.avisoDeLectura(vm.selectedPurchaseOrder.value!!, vm.lecturaDeLaFicha.value))
        assertTrue(vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!))
    }

    @Test
    fun `el aviso de lectura sale solo si falta leer para poder mandar el correo`() = runTest(scheduler) {
        val vm = viewModel()
        val copia = enviada.copy(correoAlProveedor = null)
        fun aviso(o: PurchaseOrder) = vm.avisoDeLectura(o, LecturaDeLaFicha.FALLO)

        listOf("SENT", "CONFIRMED", "SHIPPED", "PARTIAL").forEach { assertEquals(NO_SE_PUDO_LEER_LA_ORDEN, aviso(copia.copy(status = it))) }
        listOf("DRAFT", "RECEIVED", "CANCELLED").forEach { assertNull(aviso(copia.copy(status = it))) }
        assertNull("ya está el botón", aviso(enviada))
        assertNull("ya dice por qué no", aviso(enviada.copy(correoAlProveedor = correo.copy(puedeMandar = false, motivo = "El proveedor no tiene correo."))))
        assertNull(vm.avisoDeLectura(copia, LecturaDeLaFicha.AL_DIA))
    }

    @Test
    fun `P1 founder B - la ventana no avisa de un envio anterior, como Square - eso lo dice la ficha`() = runTest(scheduler) {
        val enDuda = UltimoCorreo("EN_DUDA", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z")
        val noSalio = UltimoCorreo("NO_SALIO", "compras@proveedor.mx", "2026-12-09T18:20:00.000Z")
        val vm = viewModel()

        listOf(
            correo.copy(revision = 2, ultimo = salio, pudoLlegar = salio),
            correo.copy(revision = 1, ultimo = enDuda, pudoLlegar = enDuda),
            correo.copy(revision = 4, ultimo = noSalio, pudoLlegar = salio),
        ).forEach { info ->
            assertTrue(vm.ofrecerCorreo(enviada.copy(correoAlProveedor = info)))
            assertNull(vm.correoPorMandar.value!!.error)
            assertEquals(info.revision, vm.correoPorMandar.value!!.revision)
            vm.cerrarCorreo()
        }
    }

    @Test
    fun `P1 Codex r14 4 - el no salio del servidor termina la duda - dice por que y la ficha queda al dia`() = runTest(scheduler) {
        val noSalio = UltimoCorreo("NO_SALIO", "compras@proveedor.mx", "2026-12-09T18:20:00.000Z")
        val info = correo.copy(revision = 3, ultimo = noSalio)
        correoResponde(DesenlaceDelCorreo.SinConfirmar, DesenlaceDelCorreo.NoSalio("El correo del proveedor no es válido.", info))
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()

        vm.mandarCorreo()

        val c = vm.correoPorMandar.value!!
        assertEquals("El correo del proveedor no es válido.", c.error)
        assertEquals(false, c.enDuda)
        assertEquals(false, c.reintentar)
        assertEquals(enviada.copy(correoAlProveedor = info), vm.selectedPurchaseOrder.value)
    }

    @Test
    fun `P2 sin red la peticion no salio - lo dice y ofrece reintentar, sin ponerlo en duda`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.NoSalio(SIN_CONEXION_CORREO, reintentar = true))
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()

        val c = vm.correoPorMandar.value!!
        assertEquals(SIN_CONEXION_CORREO, c.error)
        assertEquals(false, c.enDuda)
        assertEquals(true, c.reintentar)
    }

    @Test
    fun `P2 en duda y luego sin red - sigue en duda, nunca dice que no se mando`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.SinConfirmar, DesenlaceDelCorreo.NoSalio(SIN_CONEXION_CORREO, reintentar = true))
        val vm = viewModel()
        enviarOrden(vm)

        repeat(2) { vm.mandarCorreo() }

        val c = vm.correoPorMandar.value!!
        assertEquals(EN_DUDA_CORREO, c.error)
        assertTrue(c.enDuda && c.reintentar)
    }

    @Test
    fun `P2 Codex r10 4 - la ficha dice como termino el ultimo y, aparte, el que ya salio`() {
        val info = correo.copy(
            ultimo = UltimoCorreo("NO_SALIO", "pedidos@proveedor.mx", "2026-12-09T18:20:00.000Z"),
            pudoLlegar = UltimoCorreo("ENVIADO", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z"),
        )

        val lineas = info.textoDeLaFicha()!!.lines()

        assertEquals(2, lineas.size)
        assertTrue(lineas[0].startsWith("El correo a pedidos@proveedor.mx no salió"))
        assertTrue(lineas[1].startsWith("Ya se le había mandado a compras@proveedor.mx"))
        // Si el último sí salió, una sola línea.
        assertEquals(1, info.copy(ultimo = info.pudoLlegar).textoDeLaFicha()!!.lines().size)
        assertNull(correo.textoDeLaFicha())
    }

    @Test
    fun `P1 Codex r11 2 - si el ultimo no salio pero uno anterior quedo en duda, la ficha lo dice`() = runTest(scheduler) {
        val enDuda = UltimoCorreo("EN_DUDA", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z")
        val info = correo.copy(ultimo = UltimoCorreo("NO_SALIO", "compras@proveedor.mx", "2026-12-09T18:20:00.000Z"), pudoLlegar = enDuda)

        val lineas = info.textoDeLaFicha()!!.lines()
        assertEquals(2, lineas.size)
        assertTrue(lineas[1].startsWith("No sabemos si salió el correo a compras@proveedor.mx"))
        // El mismo intento en duda como último: una sola línea.
        assertEquals(1, info.copy(ultimo = enDuda).textoDeLaFicha()!!.lines().size)
    }

    @Test
    fun `P1 Codex r8 7 y r10 1 - enviar orden sin respuesta relee - si ya quedo enviada lo dice, pero no ofrece el correo`() = runTest(scheduler) {
        val vm = viewModel()
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", any(), any()) } returns Result.failure(java.net.SocketTimeoutException("lento"))
        coEvery { repository.leerOrden("po-1", 7L) } returns enviada

        enviarOrden(vm)

        assertNull(vm.errorMessage.value)
        assertEquals(enviada, vm.selectedPurchaseOrder.value)
        // Releída no prueba que nadie la cambiara antes de enviarse: la persona la ve en la ficha y la manda con «Mandar por correo».
        assertNull(vm.correoPorMandar.value)
        assertEquals("¡Orden enviada!", vm.avisoDeExito.value?.titulo)
    }

    @Test
    fun `P1 Codex r10 1 - sin version (la copia del aparato) enviar orden no ofrece el correo`() = runTest(scheduler) {
        val vm = viewModel()

        vm.selectPurchaseOrder(borrador.copy(updatedAt = null))
        vm.updatePurchaseOrderStatus("po-1", "SENT")

        assertEquals(enviada, vm.selectedPurchaseOrder.value)
        assertNull(vm.correoPorMandar.value)
        assertEquals("¡Orden enviada!", vm.avisoDeExito.value?.titulo)
        // Codex r11 7: no se preguntó, pero se puede: la palomita dice dónde mandarlo.
        assertEquals("Para mandársela por correo, toca «Mandar por correo»", vm.avisoDeExito.value?.subtitulo)
    }

    @Test
    fun `P1 Codex r8 7 - si al releer la orden ya no esta enviada (cancelada) se dice el error y no se ofrece el correo`() = runTest(scheduler) {
        val vm = viewModel()
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", any(), any()) } returns Result.failure(java.net.SocketTimeoutException("lento"))
        coEvery { repository.leerOrden("po-1", 7L) } returns enviada.copy(status = "CANCELLED")

        enviarOrden(vm)

        assertNotNull(vm.errorMessage.value)
        assertNull(vm.correoPorMandar.value)
        assertNull(vm.avisoDeExito.value)
    }

    @Test
    fun `P1 Codex r9 2 - enviar orden va con la version que se ve - si cambio en el panel, se relee y no se ofrece el correo`() = runTest(scheduler) {
        val vm = viewModel()
        val vista = borrador.copy(updatedAt = "2026-12-09T18:00:00.000Z")
        val cambiada = borrador.copy(updatedAt = "2026-12-09T18:04:00.000Z", total = 990000L)
        val motivo = "La orden cambió desde que la abriste. Revísala y vuelve a tocar «Enviar orden»."
        coEvery { repository.updatePurchaseOrderStatus("po-1", "SENT", any(), "2026-12-09T18:00:00.000Z") } returns
            Result.failure(com.avoqado.pos.inventory.data.OrdenCambiada(motivo))
        // Al abrir la ficha el servidor todavía tenía la que se ve; el panel la cambió después.
        coEvery { repository.leerOrden("po-1", 7L) } returnsMany listOf(vista, cambiada)

        vm.selectPurchaseOrder(vista)
        vm.updatePurchaseOrderStatus("po-1", "SENT")

        assertEquals(motivo, vm.errorMessage.value)
        assertEquals(cambiada, vm.selectedPurchaseOrder.value)
        assertNull(vm.correoPorMandar.value)
        assertNull(vm.avisoDeExito.value)
    }

    @Test
    fun `P1 Codex r8 10 - sin el permiso de editar inventario no se ofrece el correo`() = runTest(scheduler) {
        permisos = mockk(relaxed = true) { every { hasVenuePermission("inventory:update", any()) } returns false }
        val vm = viewModel()

        enviarOrden(vm)

        assertNull(vm.correoPorMandar.value)
        assertEquals(false, vm.puedeMandarCorreo)
        assertEquals(AvisoDeExito("¡Orden enviada!", "Harinas del Centro"), vm.avisoDeExito.value)
    }
}
