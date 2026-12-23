package com.avoqado.pos.tables

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationPage
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.PIN_SIN_RED
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.ServiceCoursesRepository
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableServiceRepository.TableOwnership
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.TableWaiter
import com.avoqado.pos.tables.domain.TextosDeMesaConPin
import com.avoqado.pos.tables.presentation.CUENTA_CERRADA
import com.avoqado.pos.tables.presentation.SigueElCobro
import com.avoqado.pos.tables.presentation.TableOrderViewModel
import com.avoqado.pos.tables.presentation.cobrarLaMesa
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val VENUE = "test-cobrar-ajena"
private val AJENA = TableOwnership(enforced = true, staffId = "beto", canManageAll = false)
private val MESA_5 = TableSession.Active(tableId = "mesa", tableNumber = "5", areaName = null, orderId = "cuenta-del-servidor", orderNumber = "1",
    version = 3, totalCents = 0, mode = TableSession.Mode.ORDERING, localOrderId = "cuenta-local")
private const val PIDE = "Cobrar la cuenta de la Mesa 5 (de Ana): $450.00"

/** La cuenta de Ana ($450) abierta en la tablet de Beto, sin `tables:pay-any`, en un negocio con «PIN de gerente» prendido. */
private class MesaDeAna {
    val propiedad = MutableStateFlow(AJENA)
    val pinDeGerente = MutableStateFlow(true)
    val conRed = MutableStateFlow(true)
    var sello = 7L
    /** Cada teclado que se abrió: su llave y lo que leyó el gerente. */
    val teclados = mutableListOf<Pair<String?, String?>>()
    var gerente: suspend () -> Boolean = { true }
    val sesion = TableSession()

    private val postres = ServiceCourseSnapshot("desserts", "Postres", "STANDARD", preparationVersion = 1)
    /** Lo que ya se pagó de los $450. */
    var abonadoCents = 0
    /** Lo que sigue «En espera de liberar». */
    var retenido = emptyList<PreparationLine>()
    fun conUnPostreRetenido() {
        retenido = listOf(PreparationLine(id = "k1", orderId = MESA_5.orderId, orderItemId = "r1", productName = "Flan", quantity = 2,
            serviceCourse = postres, preparation = PreparationCounts(HELD = 2)))
    }

    private val repo = mockk<TableServiceRepository>(relaxed = true) {
        every { tables } returns MutableStateFlow(emptyList())
        every { ownership } returns propiedad
        coEvery { getOrderDetail(VENUE, any()) } answers { Result.success(OrderDetail(id = secondArg(), total = 450.0,
            preBillBalance = PreBillBalance(45_000, abonadoCents, 45_000 - abonadoCents), version = 3, waiter = TableWaiter("ana", "Ana"),
            items = listOf(OrderDetailItem(id = "r1", productName = "Flan", quantity = 2, course = "Postres", serviceCourse = postres)))) }
    }
    private val cola = mockk<SyncOutbox>(relaxed = true) {
        every { acks } returns MutableSharedFlow()
        every { pendingCount } returns MutableStateFlow(0)
        coEvery { trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
    }
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns VENUE
        every { userId } returns "beto"
        every { generacion } answers { sello }
    }
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns conRed
        every { isServerReachable } returns conRed
        every { sinRespuesta } returns MutableStateFlow(false)
    }
    private val cursos = mockk<ServiceCoursesRepository>(relaxed = true) {
        every { courses } returns MutableStateFlow(ServiceCourseSnapshot.DEFAULTS)
        every { notice } returns MutableStateFlow(null)
        coEvery { guardarPreparacion(any(), any()) } returns true
    }
    private val cocina = mockk<KitchenPreparationRepository>(relaxed = true) {
        every { negotiated(VENUE) } returns true
        every { can(PreparationAction.RELEASE) } returns true
        coEvery { savedPage(VENUE, any(), any(), any()) } answers { PreparationPage(1, retenido, retenido.size, false) }
        coEvery { localPage(any(), any(), any(), any(), any()) } returns null
        coEvery { merge(VENUE, any(), false) } answers { secondArg() }
        // Como la de verdad: lo que se libera deja de estar retenido en ese momento.
        coEvery { act(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers { retenido.also { retenido = emptyList() } }
    }
    private val ajustes = mockk<TpvSettingsRepository> { every { managerPinOverrideEnabled } returns pinDeGerente }
    /** Sólo contesta por `tables:pay-any`: con otro permiso, truena y no hay PIN. */
    private val coordinador = mockk<ManagerOverrideCoordinator> {
        coEvery { preauthorize("tables:pay-any", any(), any()) } coAnswers { teclados += secondArg<String?>() to thirdArg<String?>(); gerente() }
        every { tomarPreautorizado("tables:pay-any", any()) } answers { "token-${teclados.size}" }
    }

    /** Con [cuenta] ya abierta y leída del SERVIDOR. */
    fun viewModel(cuenta: TableSession.Active = MESA_5): TableOrderViewModel {
        sesion.start(cuenta, VENUE)
        return TableOrderViewModel(repository = repo, tableSession = sesion,
            printConfigRepository = mockk<PrintConfigRepository>(relaxed = true) { every { getCurrentConfig() } returns PrintConfig() },
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true), secureStorage = almacen, syncOutbox = cola,
            productsRepository = mockk(relaxed = true), connectivityMonitor = red, timeEntryRepository = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true), comandasPendientesStore = mockk(relaxed = true), serviceCoursesRepository = cursos,
            preparacion = cocina, ajustes = ajustes, coordinador = coordinador).also { it.loadCheck() }
    }
}

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): «Cobrar» en la mesa de otro mesero con el PIN de un gerente. El cobro no lleva token: el SERVIDOR lo
 * guarda al darlo, para esa cuenta y esa persona. Aquí sólo se decide si se entra a cobrar.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CobrarMesaAjenaConPinTest {
    @get:Rule val main = MainDispatcherRule()

    private val mesa = MesaDeAna()
    private lateinit var vm: TableOrderViewModel
    /** Cuántas veces se entró a cobrar. */
    private var entradas = 0

    private fun conLaCuenta(cuenta: TableSession.Active = MESA_5, prueba: suspend TestScope.() -> Unit) = runTest {
        vm = mesa.viewModel(cuenta)
        advanceUntilIdle()
        try { prueba() } finally { vm.viewModelScope.cancel() }
    }

    /** Lo que hace la pantalla viva en cuanto ve la marca. */
    private fun TestScope.pantalla() { advanceUntilIdle(); if (vm.usarCobroAutorizado()) entradas++ }

    private fun TestScope.tocaCobrar() { cobrarLaMesa(vm) { entradas++ }; pantalla() }

    @Test fun `mesa propia o con tables pay-any - cobra sin PIN`() {
        val sinCandado = listOf(AJENA.copy(staffId = "ana"), AJENA.copy(canPayAny = true), AJENA.copy(canManageAll = true), AJENA.copy(enforced = false))
        for (propiedad in sinCandado) { mesa.propiedad.value = propiedad; conLaCuenta { tocaCobrar() } }
        assertEquals(emptyList<Any>(), mesa.teclados)
        assertEquals(sinCandado.size, entradas)
    }

    /** El importe es el que devolvió el SERVIDOR: lo que está sin mandar en la pantalla no se suma. Y la llave, con el id que él conoce. */
    @Test fun `mesa ajena con el PIN prendido - pide «Cobrar la cuenta de la Mesa 5 (de Ana)» con su total y entra a cobrar`() = conLaCuenta {
        vm.addCustomAmount("Sin mandar", 12_000)
        tocaCobrar()
        assertEquals(listOf("cuenta:cobrar-ajena:cuenta-del-servidor" to PIDE), mesa.teclados)
        assertEquals(1, entradas)
        assertNull(vm.actionMessage.value)
    }

    @Test fun `en una cuenta sin mesa pide «Cobrar la cuenta «Juan» (de Ana)»`() {
        val juan = MESA_5.copy(tableNumber = "Barra 7", esFicha = true, nombreDeCuenta = "Juan")
        conLaCuenta(juan) { tocaCobrar() }
        assertEquals("Cobrar la cuenta «Juan» (de Ana): $450.00", mesa.teclados.single().second)
        assertEquals("Cobrar la cuenta de Barra 7 (de Ana): $450.00", TextosDeMesaConPin.cobrarAjena(juan.copy(nombreDeCuenta = null), "Ana", 45_000))
        assertEquals("Cobrar la cuenta de Bar 1 (de Ana): $450.00", TextosDeMesaConPin.cobrarAjena(MESA_5.copy(tableNumber = "Bar 1"), "Ana", 45_000))
    }

    @Test fun `con un abono - el gerente lee lo que falta por cobrar`() {
        mesa.abonadoCents = 20_000
        conLaCuenta { tocaCobrar() }
        assertEquals("Cobrar la cuenta de la Mesa 5 (de Ana): $250.00", mesa.teclados.single().second)
    }

    /** También si el cobro se cerró sin cobrar, si apagaron «PIN de gerente» o si se fue la red: el SERVIDOR ya lo anotó. */
    @Test fun `el segundo «Cobrar» en la misma mesa no pide otro PIN`() = conLaCuenta {
        tocaCobrar()
        vm.cerrarCobroDeMesa()
        tocaCobrar()
        mesa.pinDeGerente.value = false
        mesa.conRed.value = false
        tocaCobrar()
        assertEquals(1, mesa.teclados.size)
        assertEquals(3, entradas)
        assertNull(vm.actionMessage.value)
        assertNull(vm.mensajeSinRed.value)
    }

    @Test fun `tras cobrar una parte y volver a la cuenta, el cobro no se abre solo y «Cobrar» entra sin teclado`() = conLaCuenta {
        tocaCobrar()
        mesa.abonadoCents = 20_000
        vm.cerrarCobroDeMesa()
        pantalla()
        assertEquals("ya se ve el abono", 25_000, vm.payableTotalCents)
        assertEquals("no se abre solo", 1, entradas)
        tocaCobrar()
        assertEquals(2, entradas)
        assertEquals(1, mesa.teclados.size)
    }

    @Test fun `cancela - no entra`() = conLaCuenta {
        mesa.gerente = { false }
        tocaCobrar()
        assertEquals(1, mesa.teclados.size)
        assertEquals(0, entradas)
        assertNull("canceló: ni aviso", vm.actionMessage.value)
        mesa.gerente = { true }
        tocaCobrar()
        assertEquals("puede volver a intentar", 1, entradas)
    }

    @Test fun `sin red - lo dice y no entra`() = conLaCuenta {
        mesa.conRed.value = false
        tocaCobrar()
        assertEquals("en gris, no como falla", PIN_SIN_RED, vm.mensajeSinRed.value)
        assertEquals(0, mesa.teclados.size)
        assertEquals(0, entradas)
    }

    @Test fun `apagado - el aviso de hoy`() = conLaCuenta {
        mesa.pinDeGerente.value = false
        tocaCobrar()
        assertEquals("Mesa de Ana — pídele que la cobre él", vm.actionMessage.value)
        assertTrue(vm.actionIsError.value)
        assertEquals(0, mesa.teclados.size)
        assertEquals(0, entradas)
    }

    /** Otra caja la cobró y la cerró con la cuenta en pantalla: el toque no se pierde callado. */
    @Test fun `la cuenta ya se cerró - lo dice, sin teclado`() = conLaCuenta {
        mesa.sesion.clear()
        vm.autorizarCobroAjeno()
        advanceUntilIdle()
        assertEquals(CUENTA_CERRADA, vm.blockedNotice.value)
        assertEquals(0, mesa.teclados.size)
    }

    @Test fun `doble toque - un teclado`() = conLaCuenta {
        val gerente = CompletableDeferred<Boolean>()
        mesa.gerente = { gerente.await() }
        repeat(2) { tocaCobrar() }
        assertEquals(1, mesa.teclados.size)
        gerente.complete(true)
        pantalla()
        assertEquals(1, entradas)
    }

    private val deJuan = OpenCheckSummary(id = "cuenta-de-juan", orderNumber = "2", waiterName = "Ana")
    private val deAntes = OpenCheckSummary(id = MESA_5.orderId, orderNumber = "1", waiterName = "Ana")

    @Test fun `cambia la cuenta o la persona mientras el gerente teclea - no entra`() {
        fun alTeclear(cual: String, cambia: () -> Unit) {
            val gerente = CompletableDeferred<Boolean>()
            mesa.gerente = { gerente.await() }
            mesa.teclados.clear()
            conLaCuenta {
                tocaCobrar()
                assertEquals(cual, 1, mesa.teclados.size)
                cambia()
                advanceUntilIdle()
                gerente.complete(true)
                pantalla()
                assertEquals(cual, 0, entradas)
                assertFalse(cual, vm.cobroAjenoAutorizado())
            }
        }
        alTeclear("otra cuenta de la mesa") { vm.switchToCheck(deJuan) }
        alTeclear("otra cuenta y de regreso") { vm.switchToCheck(deJuan); vm.switchToCheck(deAntes) }
        alTeclear("otra cuenta, por fuera del selector") { mesa.sesion.start(MESA_5.copy(orderId = "cuenta-de-juan", localOrderId = null), VENUE) }
        alTeclear("salió al plano") { assertTrue(vm.exitToFloor()) }
        alTeclear("otra persona") { mesa.sello++ }
    }

    @Test fun `cambia la cuenta o la persona con la cuenta ya autorizada - el siguiente «Cobrar» pide otro PIN`() {
        fun yaAutorizada(cual: String, cambia: () -> Unit) {
            mesa.teclados.clear()
            entradas = 0
            conLaCuenta {
                tocaCobrar()
                assertEquals(cual, 1, entradas)
                cambia()
                pantalla()
                assertFalse(cual, vm.cobroAjenoAutorizado())
                assertEquals("$cual: no se abre solo", 1, entradas)
                tocaCobrar()
                assertEquals(cual, 2, mesa.teclados.size)
            }
        }
        yaAutorizada("otra cuenta de la mesa") { vm.switchToCheck(deJuan) }
        yaAutorizada("otra cuenta y de regreso") { vm.switchToCheck(deJuan); vm.switchToCheck(deAntes) }
        yaAutorizada("otra persona") { mesa.sello++ }
    }

    /** El PIN ya regresó y todavía no hay pantalla que lo use (se está rehaciendo): si entra otra persona, no le sirve ni después. */
    @Test fun `cambia la persona con el PIN ya puesto - la marca no abre nada`() = conLaCuenta {
        cobrarLaMesa(vm) { entradas++ }
        advanceUntilIdle()
        mesa.sello++
        assertFalse(vm.usarCobroAutorizado())
        mesa.sello--
        pantalla()
        assertEquals(0, entradas)
    }
}

/** Lo que sólo se ve con la pantalla: girar o irse con el teclado abierto, y el aviso de lo que falta liberar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w900dp-h1000dp")
class CobrarMesaAjenaConPinEnPantallaTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val mesa = MesaDeAna()
    private lateinit var vm: TableOrderViewModel
    private var enLaMesa by mutableStateOf(true)
    private var pantallas = 0
    private val entro = mutableListOf<String>()

    @After fun soltar() = vm.viewModelScope.cancel()

    /** Lo que `TableOrderScreen` hace con «Cobrar» y «Partes iguales»: antes de abrir el cobro sale el aviso de lo que falta liberar. */
    @Composable private fun LaCuenta() {
        val esta = remember { ++pantallas }
        val alcance = rememberCoroutineScope()
        fun abrirElCobro() { alcance.launch { if (!vm.avisarSinLiberar()) entro += "pantalla $esta" } }
        Button(onClick = { cobrarLaMesa(vm) { abrirElCobro() } }) { Text("Cobrar") }
        Button(onClick = { cobrarLaMesa(vm) { alcance.launch { if (!vm.avisarSinLiberar(paraDividir = true)) entro += "partes iguales" } } }) { Text("Partes iguales") }
        SigueElCobro(vm, abrirElCobro = { abrirElCobro() }, partesIguales = { entro += "partes iguales" })
    }

    private fun abrir() {
        vm = mesa.viewModel()
        val app: @Composable () -> Unit = { AvoqadoTheme { if (enLaMesa) LaCuenta() } }
        rule.setContent(app)
        // La pantalla que nace al girar se pinta desde su `onCreate`, igual que `MainActivity`.
        rule.activity.application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks by mockk(relaxed = true) {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) =
                    (activity as ComponentActivity).setContent(content = app)
            },
        )
        rule.waitForIdle()
    }

    private fun toca(boton: String) {
        rule.onNodeWithText(boton).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }

    @Test fun `con un tiempo retenido - un PIN, «Cobrar sin liberar» y entra`() {
        mesa.conUnPostreRetenido()
        abrir()
        toca("Cobrar")
        assertEquals("primero el aviso", emptyList<String>(), entro)
        toca("Cobrar sin liberar")
        assertEquals(listOf("pantalla 1"), entro)
        assertEquals(1, mesa.teclados.size)
    }

    /** Hoy en una mesa ajena no se puede liberar y ese botón no sale. Si un día sale, tampoco pide otro PIN. */
    @Test fun `con un tiempo retenido - un PIN, «Liberar y cobrar» y entra`() {
        mesa.conUnPostreRetenido()
        mesa.propiedad.value = mockk(relaxed = true) { every { isLockedForMe(any()) } returns false; every { isLockedForPayment(any()) } returns true }
        abrir()
        toca("Cobrar")
        toca("Liberar y cobrar")
        rule.waitUntil { entro.isNotEmpty() }
        assertEquals(listOf("pantalla 1"), entro)
        assertEquals(1, mesa.teclados.size)
    }

    @Test fun `con la ventana de lo retenido abierta entra otra persona - «Cobrar sin liberar» pide otro PIN y no abre el cobro`() {
        mesa.conUnPostreRetenido()
        abrir()
        toca("Cobrar")
        mesa.sello++
        val gerente = CompletableDeferred<Boolean>()
        mesa.gerente = { gerente.await() }
        toca("Cobrar sin liberar")
        assertEquals("el teclado, no el cobro", 2 to emptyList<String>(), mesa.teclados.size to entro.toList())
        rule.runOnIdle { gerente.complete(true) }
        rule.waitForIdle()
        assertEquals("con el PIN entra, sin repetir la ventana", listOf("pantalla 1"), entro)
    }

    @Test fun `«Partes iguales» de la ventana de dividir en la mesa propia - divide como siempre, sin teclado`() {
        mesa.propiedad.value = AJENA.copy(staffId = "ana")
        abrir()
        toca("Partes iguales")
        assertEquals(0 to listOf("partes iguales"), mesa.teclados.size to entro.toList())
    }

    /** Se abre «Dividir» en la mesa propia y, con esa ventana (o «Acciones») abierta, la cuenta pasa a otro mesero. */
    @Test fun `«Partes iguales» de la ventana de dividir cuando la mesa ya es de otro - pide PIN, no divide`() {
        mesa.propiedad.value = AJENA.copy(staffId = "ana")
        abrir()
        rule.runOnIdle { mesa.propiedad.value = AJENA }
        val gerente = CompletableDeferred<Boolean>()
        mesa.gerente = { gerente.await() }
        toca("Partes iguales")
        assertEquals("el teclado, no la división", 1 to emptyList<String>(), mesa.teclados.size to entro.toList())
        rule.runOnIdle { gerente.complete(true) }
        rule.waitForIdle()
        assertEquals("con el PIN se abre el cobro normal: desde ahí se divide", listOf("pantalla 1"), entro)
    }

    @Test fun `la ventana de lo retenido abierta desde «Partes iguales» - en la mesa propia divide como siempre, sin teclado`() {
        mesa.propiedad.value = AJENA.copy(staffId = "ana")
        mesa.conUnPostreRetenido()
        abrir()
        toca("Partes iguales")
        assertEquals("primero el aviso", emptyList<String>(), entro)
        toca("Cobrar sin liberar")
        assertEquals(0 to listOf("partes iguales"), mesa.teclados.size to entro.toList())
    }

    /** Ana la dejó abierta y entra Beto. Con el PIN se abre el cobro normal: desde ahí se divide. */
    @Test fun `la ventana de lo retenido abierta desde «Partes iguales» y entra otra persona - pide PIN, no divide`() {
        mesa.propiedad.value = AJENA.copy(staffId = "ana")
        mesa.conUnPostreRetenido()
        abrir()
        toca("Partes iguales")
        rule.runOnIdle { mesa.propiedad.value = AJENA; mesa.sello++ }
        val gerente = CompletableDeferred<Boolean>()
        mesa.gerente = { gerente.await() }
        toca("Cobrar sin liberar")
        assertEquals("el teclado, no la división", 1 to emptyList<String>(), mesa.teclados.size to entro.toList())
        rule.runOnIdle { gerente.complete(true) }
        rule.waitForIdle()
        assertEquals(listOf("pantalla 1"), entro)
    }

    @Test fun `girar con el teclado abierto y poner el PIN - entra a cobrar una vez, desde la pantalla nueva`() {
        val gerente = CompletableDeferred<Boolean>()
        mesa.gerente = { gerente.await() }
        abrir()
        toca("Cobrar")
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        rule.runOnIdle { gerente.complete(true) }
        rule.waitForIdle()
        assertEquals(listOf("pantalla 2"), entro)
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        assertEquals("girar otra vez no lo repite", listOf("pantalla 2"), entro)
        toca("Cobrar")
        assertEquals("girar no es irse: sigue autorizada", listOf("pantalla 2", "pantalla 3"), entro)
        assertEquals(1, mesa.teclados.size)
    }

    @Test fun `salir y volver a entrar a la mesa pide otro PIN`() {
        abrir()
        toca("Cobrar")
        rule.runOnIdle { enLaMesa = false }
        rule.waitForIdle()
        rule.runOnIdle { enLaMesa = true }
        rule.waitForIdle()
        assertEquals("no se abre solo", listOf("pantalla 1"), entro)
        toca("Cobrar")
        assertEquals(2 to listOf("pantalla 1", "pantalla 2"), mesa.teclados.size to entro.toList())
    }

    /** Por la barra de abajo la cuenta sobrevive sin pantalla: su ViewModel es el mismo al volver. */
    @Test fun `salir de la mesa con el teclado abierto, poner el PIN y volver a entrar - no se abre el cobro`() {
        val gerente = CompletableDeferred<Boolean>()
        mesa.gerente = { gerente.await() }
        abrir()
        toca("Cobrar")
        rule.runOnIdle { enLaMesa = false }
        rule.waitForIdle()
        rule.runOnIdle { gerente.complete(true) }
        rule.waitForIdle()
        rule.runOnIdle { enLaMesa = true }
        rule.waitForIdle()
        assertEquals(emptyList<String>(), entro)
        toca("Cobrar")
        assertEquals("el siguiente «Cobrar» pide otro PIN y entra", 2 to listOf("pantalla 2"), mesa.teclados.size to entro.toList())
    }
}
