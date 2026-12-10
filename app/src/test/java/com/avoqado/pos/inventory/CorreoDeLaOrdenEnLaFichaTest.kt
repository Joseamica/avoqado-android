package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.refresh.RefreshGate
import com.avoqado.pos.core.domain.refresh.RefreshGateFactory
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.DesenlaceDelCorreo
import com.avoqado.pos.inventory.data.InventoryRepository
import com.avoqado.pos.inventory.data.model.CorreoAlProveedor
import com.avoqado.pos.inventory.data.model.PurchaseOrder
import com.avoqado.pos.inventory.data.model.UltimoCorreo
import com.avoqado.pos.inventory.data.model.textoDeLaFicha
import com.avoqado.pos.inventory.domain.StockRefresher
import com.avoqado.pos.inventory.presentation.AvisoDeExito
import com.avoqado.pos.inventory.presentation.InventoryViewModel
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration

/**
 * hz:99a60f18:D1 (founder, «A», como Square): «Enviar orden» sólo cambia el estado y DESPUÉS se pregunta «¿Mandar el pedido por
 * correo?». Cada confirmación lleva su llave; «Reintentar» repite la misma (al proveedor no le llega dos veces) con la versión que se vio.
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
    private val llaves = mutableListOf<String>()
    private val versiones = mutableListOf<String>()
    private val correos = mutableListOf<String>()
    private var permisos: com.avoqado.pos.core.domain.RoleManager? = null

    private fun correoResponde(vararg desenlaces: DesenlaceDelCorreo) {
        val fila = ArrayDeque(desenlaces.toList())
        coEvery { repository.mandarCorreo(any(), any(), any(), any(), any()) } coAnswers {
            llaves += secondArg<String>()
            versiones += thirdArg<String>()
            correos += arg<String>(3)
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
        assertEquals(36, pregunta.llave.length)
        assertEquals(enviada, vm.selectedPurchaseOrder.value)
        coVerify(exactly = 0) { repository.mandarCorreo(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `P1 mandar - palomita y se cierra`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx"))
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()

        assertNull(vm.correoPorMandar.value)
        assertEquals(AvisoDeExito("¡Correo enviado!", "compras@proveedor.mx"), vm.avisoDeExito.value)
        assertEquals(listOf("2026-12-09T18:05:00.000Z"), versiones)
    }

    @Test
    fun `P1 reintentar repite la misma llave y la misma version`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.NoSalio("No sabemos si el correo salió.", reintentar = true),
            DesenlaceDelCorreo.Enviado("compras@proveedor.mx"),
        )
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()
        assertEquals("No sabemos si el correo salió.", vm.correoPorMandar.value?.error)
        assertTrue(vm.correoPorMandar.value!!.reintentar)
        vm.mandarCorreo()

        assertEquals(2, llaves.size)
        assertEquals(llaves[0], llaves[1])
        assertEquals(versiones[0], versiones[1])
        assertNull(vm.correoPorMandar.value)
    }

    @Test
    fun `P1 ahora no y volver a tocar es otra confirmacion - otra llave`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx"))
        val vm = viewModel()
        enviarOrden(vm)
        val primera = vm.correoPorMandar.value!!.llave

        vm.cerrarCorreo()
        assertNull(vm.correoPorMandar.value)
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)

        assertNotEquals(primera, vm.correoPorMandar.value!!.llave)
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
        respuesta.complete(DesenlaceDelCorreo.Enviado("compras@proveedor.mx"))

        assertNull(vm.correoPorMandar.value)
        assertNull(vm.avisoDeExito.value)
    }

    @Test
    fun `P1 la orden cambio - se relee la ficha y el aviso lo dice sin reintentar`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.NoSalio("La orden cambió desde que la abriste. Ábrela de nuevo antes de mandarla.", reintentar = false, ordenCambio = true),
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
    fun `P2 si ya se le mando, la pregunta lo dice`() = runTest(scheduler) {
        val vm = viewModel()
        vm.ofrecerCorreo(
            enviada.copy(
                correoAlProveedor = correo.copy(
                    ultimo = UltimoCorreo("ENVIADO", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z"),
                    pudoLlegar = UltimoCorreo("ENVIADO", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z"),
                ),
            ),
        )

        assertTrue(vm.correoPorMandar.value!!.yaSeLeMando!!.startsWith("Correo enviado a compras@proveedor.mx"))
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

        assertEquals(enviada, vm.selectedPurchaseOrder.value)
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
    fun `P1 Codex r8 1 - mandar lleva el correo que se vio`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx"))
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()

        assertEquals(listOf("compras@proveedor.mx"), correos)
    }

    @Test
    fun `P1 Codex r8 2 - cerrar tras un no sabemos y volver a tocar repite la misma llave`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.NoSalio("No sabemos si el correo salió.", reintentar = true),
            DesenlaceDelCorreo.Enviado("compras@proveedor.mx"),
        )
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()
        vm.cerrarCorreo()

        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        vm.mandarCorreo()

        assertEquals(2, llaves.size)
        assertEquals(llaves[0], llaves[1])
        // Ya salió: la siguiente confirmación es otra.
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        assertNotEquals(llaves[0], vm.correoPorMandar.value!!.llave)
    }

    @Test
    fun `P1 Codex r11 6 - un reintento que ya no se puede repetir igual - no se confirmo, sin reintentar, y se relee la ficha`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.NoSalio("No sabemos si el correo salió.", reintentar = true),
            DesenlaceDelCorreo.NoSalio("No sabemos si el correo de tu primer intento salió.", reintentar = false, ordenCambio = true, enDuda = true),
        )
        val releida = enviada.copy(updatedAt = "2026-12-09T18:10:00.000Z", notes = "editada en el panel")
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()
        assertEquals(true, vm.correoPorMandar.value?.enDuda)
        coEvery { repository.leerOrden("po-1", any()) } returns releida

        vm.mandarCorreo()

        val c = vm.correoPorMandar.value!!
        assertEquals(true, c.enDuda)
        assertEquals(false, c.reintentar)
        assertEquals(releida, vm.selectedPurchaseOrder.value)
        // La siguiente confirmación es otra (otra llave): la de antes ya no se puede repetir.
        vm.cerrarCorreo()
        vm.ofrecerCorreo(releida)
        assertNotEquals(llaves[0], vm.correoPorMandar.value!!.llave)
    }

    @Test
    fun `P1 Codex r12 4 - tras un intento en duda, el no del reintento (sin permiso) no dice que no salio`() = runTest(scheduler) {
        // El 403 sólo dice que ESTE toque no pasó; el primero pudo llegarle al proveedor.
        correoResponde(
            DesenlaceDelCorreo.NoSalio("No sabemos si el correo salió.", reintentar = true),
            DesenlaceDelCorreo.NoSalio("No tienes permiso para esta acción.", reintentar = false),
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
    fun `P1 Codex r13 1 - tras correo enviado, la siguiente ventana avisa aunque la ficha no se pudo releer`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx"))
        coEvery { repository.leerOrden(any(), any()) } returns null
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()

        assertTrue(vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!))

        assertTrue(vm.correoPorMandar.value!!.yaSeLeMando!!.endsWith("le llegará otra vez."))
    }

    @Test
    fun `P1 Codex r13 2 - al reabrir con el correo en duda, el no del siguiente toque sigue en duda y la llave se queda`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.NoSalio("No sabemos si el correo salió.", reintentar = true),
            DesenlaceDelCorreo.NoSalio("No tienes permiso para esta acción.", reintentar = false),
            DesenlaceDelCorreo.Enviado("compras@proveedor.mx"),
        )
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()
        vm.cerrarCorreo()
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)

        vm.mandarCorreo()

        val c = vm.correoPorMandar.value!!
        assertEquals(true, c.enDuda)
        assertEquals("No sabemos si salió el correo de tu primer intento. No tienes permiso para esta acción.", c.error)
        // Ya con permiso, es la MISMA confirmación: al proveedor no le llega otro.
        vm.cerrarCorreo()
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        vm.mandarCorreo()
        assertEquals(1, llaves.toSet().size)
    }

    @Test
    fun `P1 Codex r14 3 - una relectura que empezo antes del envio no borra Correo enviado`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.Enviado("compras@proveedor.mx"))
        val vieja = CompletableDeferred<PurchaseOrder?>()
        val vm = viewModel()
        enviarOrden(vm)
        coEvery { repository.leerOrden(any(), any()) } coAnswers { vieja.await() }
        vm.selectPurchaseOrder(enviada)
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        coEvery { repository.leerOrden(any(), any()) } returns null
        vm.mandarCorreo()

        vieja.complete(enviada)

        assertTrue(vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!))
        assertTrue(vm.correoPorMandar.value!!.yaSeLeMando!!.endsWith("le llegará otra vez."))
    }

    @Test
    fun `P1 Codex r14 4 - al reabrir, un no salio de la llave no se pinta en duda y la suelta`() = runTest(scheduler) {
        // Sin red la petición pudo no salir nunca; al volver, el SERVIDOR contesta por la LLAVE (todos sus intentos): no salió.
        correoResponde(
            DesenlaceDelCorreo.NoSalio("Sin conexión.", reintentar = true),
            DesenlaceDelCorreo.NoSalio("El correo del proveedor no es válido.", reintentar = false, deLaLlave = true),
        )
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()
        vm.cerrarCorreo()
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)

        vm.mandarCorreo()

        val c = vm.correoPorMandar.value!!
        assertEquals(false, c.enDuda)
        assertEquals("El correo del proveedor no es válido.", c.error)
        vm.cerrarCorreo()
        vm.ofrecerCorreo(vm.selectedPurchaseOrder.value!!)
        assertNotEquals(llaves[0], vm.correoPorMandar.value!!.llave)
    }

    @Test
    fun `P2 un no salio del servidor no esta en duda`() = runTest(scheduler) {
        correoResponde(DesenlaceDelCorreo.NoSalio("El correo del proveedor no existe.", reintentar = false))
        val vm = viewModel()
        enviarOrden(vm)

        vm.mandarCorreo()

        assertEquals(false, vm.correoPorMandar.value?.enDuda)
    }

    @Test
    fun `P1 Codex r10 3 - al repetir la misma confirmacion va con la misma llave`() = runTest(scheduler) {
        correoResponde(
            DesenlaceDelCorreo.NoSalio("No sabemos si el correo salió.", reintentar = true),
            DesenlaceDelCorreo.Enviado("compras@proveedor.mx"),
        )
        val vm = viewModel()
        enviarOrden(vm)
        vm.mandarCorreo()
        vm.cerrarCorreo()

        // La ficha ya trae el intento en duda de esta misma confirmación.
        val enDuda = UltimoCorreo("EN_DUDA", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z")
        vm.ofrecerCorreo(enviada.copy(correoAlProveedor = correo.copy(ultimo = enDuda, pudoLlegar = enDuda)))
        val pregunta = vm.correoPorMandar.value!!
        vm.mandarCorreo()

        assertEquals(llaves[0], llaves[1])
        // Es la misma confirmación: si ya le llegó, no se le manda otro (no «podría recibirlo dos veces»).
        assertTrue(pregunta.yaSeLeMando!!.endsWith("Si ya le llegó, no se le manda otro."))
    }

    @Test
    fun `P2 Codex r10 4 - la pregunta avisa del que ya salio aunque el ultimo no saliera`() = runTest(scheduler) {
        val vm = viewModel()
        vm.ofrecerCorreo(
            enviada.copy(
                correoAlProveedor = correo.copy(
                    ultimo = UltimoCorreo("NO_SALIO", "pedidos@proveedor.mx", "2026-12-09T18:20:00.000Z"),
                    pudoLlegar = UltimoCorreo("ENVIADO", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z"),
                ),
            ),
        )

        val aviso = vm.correoPorMandar.value!!.yaSeLeMando!!
        assertTrue(aviso.startsWith("Correo enviado a compras@proveedor.mx"))
        assertTrue(aviso.endsWith("le llegará otra vez."))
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
    fun `P1 Codex r11 2 - si el ultimo no salio pero uno anterior quedo en duda, la ficha y la pregunta lo dicen`() = runTest(scheduler) {
        val enDuda = UltimoCorreo("EN_DUDA", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z")
        val info = correo.copy(ultimo = UltimoCorreo("NO_SALIO", "compras@proveedor.mx", "2026-12-09T18:20:00.000Z"), pudoLlegar = enDuda)

        val lineas = info.textoDeLaFicha()!!.lines()
        assertEquals(2, lineas.size)
        assertTrue(lineas[1].startsWith("No sabemos si salió el correo a compras@proveedor.mx"))
        // El mismo intento en duda como último: una sola línea.
        assertEquals(1, info.copy(ultimo = enDuda).textoDeLaFicha()!!.lines().size)

        val vm = viewModel()
        vm.ofrecerCorreo(enviada.copy(correoAlProveedor = info))
        assertTrue(vm.correoPorMandar.value!!.yaSeLeMando!!.endsWith("podría recibirlo dos veces."))
    }

    @Test
    fun `P1 Codex r8 2 - si no se supo como termino el anterior, la pregunta avisa que podria recibirlo dos veces`() = runTest(scheduler) {
        val vm = viewModel()
        vm.ofrecerCorreo(
            enviada.copy(
                correoAlProveedor = correo.copy(
                    ultimo = UltimoCorreo("EN_DUDA", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z"),
                    pudoLlegar = UltimoCorreo("EN_DUDA", "compras@proveedor.mx", "2026-12-09T18:06:00.000Z"),
                ),
            ),
        )

        assertTrue(vm.correoPorMandar.value!!.yaSeLeMando!!.endsWith("podría recibirlo dos veces."))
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
