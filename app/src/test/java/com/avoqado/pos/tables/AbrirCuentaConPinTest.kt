package com.avoqado.pos.tables

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.lan.Apertura
import com.avoqado.pos.core.data.lan.LanHubService
import com.avoqado.pos.core.data.lan.LeaseOutcome
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.PIN_SIN_RED
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.FloorPlanRepository
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.presentation.TableActionState
import com.avoqado.pos.tables.presentation.TablesViewModel
import com.avoqado.pos.tables.presentation.VentanaAbrirCuenta
import com.avoqado.pos.tables.presentation.esAvisoSinRed
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

private const val VENUE = "test-abrir-con-pin"

private fun ficha(n: Int, vararg cuentas: OpenCheckSummary) =
    DiningTable(id = "f$n", number = "Barra $n", capacity = 1, isTabSlot = true, openOrders = cuentas.toList())
private val ocupada = ficha(9, OpenCheckSummary(id = "o-luis", orderNumber = "ORD-9", name = "Luis"))

private val JsonObject.cuenta get() = getValue("localOrderId").jsonPrimitive.content
private val JsonObject.autorizacion get() = get("autorizacion")?.jsonPrimitive?.content

/** El plano de un mesero SIN `tables:update` en un negocio con «PIN de gerente» prendido, con todo lo de afuera simulado. */
private class PlanoSinPermiso {
    val mesas = MutableStateFlow(listOf(ficha(1), ficha(2)))
    val conRed = MutableStateFlow(true)
    val pinDeGerente = MutableStateFlow(true)
    var tienePermiso = false
    /** Quién usa la tablet y el sello de su sesión. */
    var persona = "mesero-A"
    var sello = 7L

    /** Cada teclado que se abrió: su llave y lo que leyó el gerente. El n-ésimo entrega «token-n». */
    val teclados = mutableListOf<Pair<String?, String?>>()
    var gerente: suspend () -> Boolean = { true }
    /** Lo que se le mandó a `ensure`: sucursal, token, cuenta y sello. */
    val pedidosDeFichas = mutableListOf<List<Any?>>()
    var alPedirFichas: () -> Result<Unit> = { mesas.value += ficha(3); Result.success(Unit) }
    var hubDice: (mesa: String) -> LeaseOutcome = { LeaseOutcome.NoHub }
    /** Antes de escribir, la apertura espera el candado del plano. */
    var alEsperarElPlano: () -> Unit = {}
    var discoLleno = false
    val enCola = mutableListOf<JsonObject>()
    val sesion = TableSession()

    private val repo = mockk<TableServiceRepository>(relaxed = true) {
        every { tables } returns mesas
        every { isLoading } returns MutableStateFlow(false)
        every { idVigente(any(), any()) } answers { secondArg() }
        every { tomarAvisoDeAperturasRechazadas(any()) } returns null
        coEvery { ensureTabSlots(any(), any(), any(), any()) } answers { pedidosDeFichas += args.take(4); alPedirFichas() }
        coEvery { markTableOccupiedLocally(any(), any(), any(), any(), any(), any()) } coAnswers {
            alEsperarElPlano()
            arg<(suspend (CachedPayloadEntity) -> Unit)?>(5)?.invoke(CachedPayloadEntity("tables:prueba", "prueba", "{}", 0L))
        }
    }
    private val cola = mockk<SyncOutbox>(relaxed = true) {
        every { nextLocalFolio(VENUE) } returns "LOCAL-001"
        coEvery { enqueue(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            if (discoLleno) throw IOException("disco lleno")
            assertEquals(SyncIntentTypes.OPEN_TABLE, secondArg<String>())
            enCola += thirdArg<JsonObject>()
            "i${enCola.size}"
        }
    }
    private val hub = mockk<LanHubService>(relaxed = true) {
        every { abrirApertura(any(), any(), any()) } answers { Apertura("ap-${firstArg<String>()}", firstArg(), secondArg(), thirdArg(), VENUE, 0L) }
        coEvery { esperarApertura(any(), any(), any()) } answers { hubDice(firstArg<Apertura>().tableId) }
    }
    private val almacen = mockk<SecureStorage>(relaxed = true) {
        every { venueId } returns VENUE
        every { userId } answers { persona }
        every { generacion } answers { sello }
        every { selectedStaffNameForCurrentVenue } returns "Ana"
    }
    private val red = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns conRed
        every { isServerReachable } returns conRed
    }
    private val roles = mockk<RoleManager>(relaxed = true) { every { canUpdateTables } answers { tienePermiso } }
    private val ajustes = mockk<TpvSettingsRepository> { every { managerPinOverrideEnabled } returns pinDeGerente }
    /** Sólo contesta por `tables:update`: con otro permiso, truena y no hay PIN. */
    private val coordinador = mockk<ManagerOverrideCoordinator> {
        coEvery { preauthorize("tables:update", any(), any()) } coAnswers { teclados += secondArg<String?>() to thirdArg<String?>(); gerente() }
        every { tomarPreautorizado("tables:update", any()) } answers { "token-${teclados.size}" }
    }

    fun viewModel() = TablesViewModel(repo, mockk(relaxed = true), sesion, mockk(relaxed = true), almacen, cola, hub,
        FloorPlanRepository(mockk(relaxed = true), mockk(relaxed = true)), roles, mockk(relaxed = true), mockk(relaxed = true),
        connectivityMonitor = red, ajustes = ajustes, coordinador = coordinador)
}

/** Permisos 4e-5 (hz:1c2e2347:D7): «+ Abrir cuenta» con el PIN de un gerente. La cuenta viaja siempre por la cola, con el PIN adentro. */
@OptIn(ExperimentalCoroutinesApi::class)
class AbrirCuentaConPinTest {
    @get:Rule val main = MainDispatcherRule()

    private val plano = PlanoSinPermiso()
    private lateinit var vm: TablesViewModel
    /** Cuántas veces se entró a una cuenta recién abierta. */
    private var entradas = 0

    /** Con la hoja de «+ Abrir cuenta» ya abierta. */
    private fun conLaHoja(prueba: suspend TestScope.() -> Unit) = runTest {
        vm = plano.viewModel()
        try { vm.empezarAbrirCuenta(); prueba() } finally { vm.viewModelScope.cancel() }
    }

    private fun TestScope.abrir(nombre: String = "Juan") {
        vm.hojaDeCuenta.nombre = nombre
        vm.abrirCuenta(nombre, 2) { entradas++ }
        advanceUntilIdle()
    }

    private fun rechazo(status: Int, code: String, message: String) = Result.failure<Unit>(HttpException(Response.error<Unit>(status,
        """{"success":false,"code":"$code","message":"$message"}""".toResponseBody("application/json".toMediaType()))))

    @Test fun `con permiso no pide PIN y el OPEN_TABLE es el de develop`() = conLaHoja {
        plano.tienePermiso = true
        abrir()
        assertEquals(emptyList<Any>(), plano.teclados)
        val enviado = plano.enCola.single()
        assertEquals(buildJsonObject {
            put("tableId", "f1"); put("covers", 2); put("localOrderId", enviado.cuenta); put("visitaNueva", true)
            put("customerName", "Juan"); put("folioLocal", "LOCAL-001"); put("meseroNombre", "Ana")
        }.toString(), enviado.toString())
        assertEquals(1, entradas)
    }

    @Test fun `sin permiso pide UN PIN con «Abrir la cuenta «Juan»» y encola su localOrderId con ese token`() = conLaHoja {
        abrir()
        val enviado = plano.enCola.single()
        assertEquals(listOf("mesa:abrir:${enviado.cuenta}" to "Abrir la cuenta «Juan»"), plano.teclados)
        assertEquals("token-1", enviado.autorizacion)
        assertEquals("la cuenta en pantalla es la que autorizó el gerente", enviado.cuenta, plano.sesion.current()!!.localOrderId)
        assertEquals(1, entradas)
        assertFalse(vm.hojaDeCuenta.abierta)
    }

    @Test fun `si no hay fichas, ensure lleva el mismo PIN y no se pide otro`() = conLaHoja {
        plano.mesas.value = listOf(ocupada)
        abrir()
        val enviado = plano.enCola.single()
        assertEquals(listOf(listOf(VENUE, "token-1", enviado.cuenta, 7L)), plano.pedidosDeFichas)
        assertEquals("token-1", enviado.autorizacion)
        assertEquals("mesa:abrir:${enviado.cuenta}", plano.teclados.single().first)
    }

    @Test fun `el Hub niega la ficha y se prueba la siguiente - mismo PIN y misma cuenta`() = conLaHoja {
        plano.mesas.value = listOf(ficha(1), ficha(2), ficha(3))
        plano.hubDice = { if (it == "f3") LeaseOutcome.NoHub else LeaseOutcome.Taken("Caja 2") }
        abrir()
        val enviado = plano.enCola.single()
        assertEquals("f3", enviado.getValue("tableId").jsonPrimitive.content)
        assertEquals("mesa:abrir:${enviado.cuenta}", plano.teclados.single().first)
        assertEquals("token-1", enviado.autorizacion)
    }

    @Test fun `el disco falla al guardar - el siguiente toque usa el mismo PIN`() = conLaHoja {
        plano.discoLleno = true
        abrir()
        assertTrue(vm.actionState.value is TableActionState.Error)
        assertEquals(0, plano.enCola.size)
        plano.discoLleno = false
        abrir()
        val enviado = plano.enCola.single()
        assertEquals("mesa:abrir:${enviado.cuenta}", plano.teclados.single().first)
        assertEquals("token-1", enviado.autorizacion)
        assertEquals(1, entradas)
    }

    @Test fun `cancela el teclado - la hoja sigue abierta con el nombre`() = conLaHoja {
        plano.gerente = { false }
        abrir()
        assertEquals("sin aviso de error", TableActionState.Idle, vm.actionState.value)
        assertTrue(vm.hojaDeCuenta.abierta)
        assertEquals("Juan", vm.hojaDeCuenta.nombre)
        assertEquals(0, plano.enCola.size)
        plano.gerente = { true }
        abrir()
        assertEquals("el gerente que llega después sí la abre", "token-2", plano.enCola.single().autorizacion)
    }

    @Test fun `sin red lo dice y no abre el teclado`() = conLaHoja {
        plano.conRed.value = false
        abrir()
        assertEquals(TableActionState.Error(PIN_SIN_RED), vm.actionState.value)
        assertTrue("sin red es un estado normal: va en gris", esAvisoSinRed(vm.actionState.value))
        assertEquals(0, plano.teclados.size + plano.enCola.size)
        assertTrue(vm.hojaDeCuenta.abierta)
    }

    @Test fun `con «PIN de gerente» apagado y sin permiso sale el aviso de hoy, sin teclado`() = conLaHoja {
        plano.pinDeGerente.value = false
        abrir()
        assertEquals(TableActionState.Error(TablesViewModel.SIN_PERMISO_PARA_ABRIR_CUENTA), vm.actionState.value)
        assertEquals(0, plano.teclados.size + plano.enCola.size)
    }

    @Test fun `cierra la hoja con el teclado abierto - no se abre ninguna cuenta`() = conLaHoja {
        val gerente = CompletableDeferred<Boolean>()
        plano.gerente = { gerente.await() }
        abrir()
        assertEquals("«Abriendo...» desde el toque", TableActionState.Working, vm.actionState.value)
        vm.cerrarAbrirCuenta()
        gerente.complete(true)
        advanceUntilIdle()
        assertEquals(0, plano.enCola.size)
        assertEquals(TableActionState.Idle, vm.actionState.value)
        assertNull(plano.sesion.current())
        assertFalse(vm.hojaDeCuenta.abierta || vm.hojaDeCuenta.porEntrar)
        assertEquals(0, entradas)
    }

    @Test fun `doble toque en «Abrir» - un PIN y una cuenta`() = conLaHoja {
        val gerente = CompletableDeferred<Boolean>()
        plano.gerente = { gerente.await() }
        abrir()
        abrir()
        gerente.complete(true)
        advanceUntilIdle()
        assertEquals(1, plano.teclados.size)
        assertEquals(1, plano.enCola.size)
        assertEquals(1, entradas)
    }

    @Test fun `dos cuentas seguidas - dos PIN y dos localOrderId`() = conLaHoja {
        abrir()
        vm.empezarAbrirCuenta()
        assertEquals("la hoja sale en blanco", "", vm.hojaDeCuenta.nombre)
        abrir("Ana")
        val (juan, ana) = plano.enCola
        assertNotEquals(juan.cuenta, ana.cuenta)
        assertEquals(listOf("token-1", "token-2"), listOf(juan.autorizacion, ana.autorizacion))
        assertEquals(listOf("mesa:abrir:${juan.cuenta}" to "Abrir la cuenta «Juan»", "mesa:abrir:${ana.cuenta}" to "Abrir la cuenta «Ana»"), plano.teclados)
    }

    @Test fun `cerrar la hoja sin abrir y empezar otra pide otro PIN para otra cuenta`() = conLaHoja {
        plano.discoLleno = true
        abrir()
        vm.cerrarAbrirCuenta()
        plano.discoLleno = false
        vm.empezarAbrirCuenta()
        abrir("Ana")
        assertEquals("el gerente autorizó la de Juan, no la de Ana", 2, plano.teclados.size)
        assertNotEquals(plano.teclados[0].first, plano.teclados[1].first)
        assertEquals("token-2", plano.enCola.single().autorizacion)
    }

    @Test fun `cambia la persona - pide otro PIN`() = conLaHoja {
        plano.discoLleno = true
        abrir()
        plano.discoLleno = false
        plano.persona = "mesero-B"; plano.sello++
        abrir()
        assertEquals(2, plano.teclados.size)
        assertEquals("token-2", plano.enCola.single().autorizacion)
    }

    // MARK: - El SERVIDOR rechaza, o entra otra sesión a media apertura

    @Test fun `ensure dice que el PIN no sirve - sale su texto y el siguiente toque pide otro`() = conLaHoja {
        plano.mesas.value = listOf(ocupada)
        val conFichas = plano.alPedirFichas
        plano.alPedirFichas = { rechazo(403, "AUTORIZACION_NO_SIRVE", "La autorización ya no sirve. Pide otra.") }
        abrir()
        assertEquals(TableActionState.Error("La autorización ya no sirve. Pide otra."), vm.actionState.value)
        plano.alPedirFichas = conFichas
        abrir()
        assertEquals("es la misma cuenta, con otro PIN", 1, plano.teclados.map { it.first }.distinct().size)
        assertEquals(listOf("token-1", "token-2"), plano.pedidosDeFichas.map { it[1] })
        assertEquals("token-2", plano.enCola.single().autorizacion)
    }

    @Test fun `otro rechazo de ensure no gasta el PIN`() = conLaHoja {
        plano.mesas.value = listOf(ocupada)
        val conFichas = plano.alPedirFichas
        // El segundo trae ese código, pero no es un 403: no habla del PIN.
        for (codigo in listOf("OTRA_COSA", "AUTORIZACION_NO_SIRVE")) {
            plano.alPedirFichas = { rechazo(409, codigo, "Intenta de nuevo.") }
            abrir()
            assertEquals(TableActionState.Error("Intenta de nuevo."), vm.actionState.value)
        }
        plano.alPedirFichas = conFichas
        abrir()
        assertEquals(1, plano.teclados.size)
        assertEquals("token-1", plano.enCola.single().autorizacion)
    }

    /** Un 200 vuelve como éxito aunque la sesión haya cambiado durante el viaje, y `SesionCambiada` parece falta de red: ninguno abre ni avisa. */
    @Test fun `entra otra sesión mientras contesta ensure - no se encola nada ni se toca la pantalla`() {
        val respuestas = listOf(plano.alPedirFichas, { Result.failure<Unit>(SesionCambiada()) }, { rechazo(403, "OTRA_COSA", "No es tuya.") })
        for (permiso in listOf(false, true)) for (respuesta in respuestas) {
            plano.tienePermiso = permiso // con el permiso tampoco: la cuenta nacería a nombre de quien entró
            plano.mesas.value = listOf(ocupada)
            plano.alPedirFichas = { plano.sello++; respuesta() }
            conLaHoja { abrir(); nadaSeAbrio() }
        }
    }

    @Test fun `entra otra sesión mientras contesta el Hub o se espera el plano - no se encola nada ni se toca la pantalla`() {
        plano.hubDice = { plano.sello++; LeaseOutcome.NoHub }
        conLaHoja { abrir(); nadaSeAbrio() }
        plano.hubDice = { LeaseOutcome.NoHub }
        plano.alEsperarElPlano = { plano.sello++ }
        conLaHoja { abrir(); nadaSeAbrio() }
    }

    private fun nadaSeAbrio() {
        assertEquals(0, plano.enCola.size)
        assertEquals("ni aviso ni «Abriendo...» para siempre", TableActionState.Idle, vm.actionState.value)
        assertNull(plano.sesion.current())
        assertFalse(vm.hojaDeCuenta.porEntrar)
        assertEquals(0, entradas)
    }

    // MARK: - El botón

    @Test fun `muestraAbrirCuenta - con permiso, sin permiso y PIN prendido, y sin permiso y PIN apagado`() {
        fun seMuestra(permiso: Boolean, pin: Boolean): Boolean {
            plano.tienePermiso = permiso; plano.pinDeGerente.value = pin
            val subject = plano.viewModel()
            return try { subject.muestraAbrirCuenta.value } finally { subject.viewModelScope.cancel() }
        }
        assertEquals(listOf(true, true, false), listOf(seMuestra(true, false), seMuestra(false, true), seMuestra(false, false)))
    }

    @Test fun `el botón aparece y se va solo cuando el dueño prende o apaga «PIN de gerente»`() = conLaHoja {
        val visto = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.muestraAbrirCuenta.collect { visto += it } } // como la pantalla
        for (pin in listOf(false, true)) { plano.pinDeGerente.value = pin; advanceUntilIdle() }
        assertEquals("prendido, apagado y prendido", listOf(true, false, true), visto)
        plano.tienePermiso = true
        plano.pinDeGerente.value = false; advanceUntilIdle()
        assertTrue("con el permiso no depende del PIN", vm.muestraAbrirCuenta.value)
    }
}

/** Girar la tableta rehace la pantalla y el teclado del gerente sigue: la hoja también, con lo escrito, y entra a la cuenta la pantalla nueva. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w900dp-h1000dp")
class AbrirCuentaConPinAlGirarTest {
    @get:Rule val rule = createComposeRule()

    private val plano = PlanoSinPermiso()
    private val vm = plano.viewModel()
    private var pantalla by mutableIntStateOf(1)
    private val entro = mutableListOf<String>()

    @After fun soltar() = vm.viewModelScope.cancel()

    @Test fun `girar con el teclado del gerente abierto conserva la hoja y abre la cuenta desde la pantalla nueva`() {
        val gerente = CompletableDeferred<Boolean>()
        plano.gerente = { gerente.await() }
        rule.setContent {
            AvoqadoTheme { key(pantalla) { val esta = pantalla; VentanaAbrirCuenta(vm, onAbierta = { entro += "pantalla $esta" }) } }
        }
        rule.runOnIdle { vm.empezarAbrirCuenta(); vm.hojaDeCuenta.comensales = 4 }
        rule.onNode(hasSetTextAction()).performTextInput("Juan")
        rule.runOnIdle { assertEquals("Juan", vm.hojaDeCuenta.nombre) }
        rule.onNodeWithText("Abrir").performSemanticsAction(SemanticsActions.OnClick) // el toque por coordenadas no atina dentro de una hoja
        rule.onNodeWithText("Abriendo...").assertExists()

        rule.runOnIdle { pantalla = 2 }
        rule.onNode(hasSetTextAction()).assertTextContains("Juan")
        rule.onNodeWithText("4").assertExists()
        rule.onNodeWithText("Abriendo...").assertIsNotEnabled()

        rule.runOnIdle { gerente.complete(true) }
        rule.waitForIdle()
        assertEquals(listOf("pantalla 2"), entro)
        assertEquals("4", plano.enCola.single().getValue("covers").jsonPrimitive.content)
        rule.onNodeWithText("Abrir cuenta").assertDoesNotExist()
    }
}
