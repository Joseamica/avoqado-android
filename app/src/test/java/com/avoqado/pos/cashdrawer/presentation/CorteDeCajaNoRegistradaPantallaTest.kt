package com.avoqado.pos.cashdrawer.presentation

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.cashdrawer.AlmacenDelCierre
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.clienteDelCierre
import com.avoqado.pos.cashdrawer.data.CODIGO_CAJA_YA_ABIERTA
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.PendingDrawerOp
import com.avoqado.pos.cashdrawer.haceMinutos
import com.avoqado.pos.cashdrawer.sesionJson
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:ae1ef5f1:D7: con el corte ya en pantalla vuelve el internet y resulta que esa caja nunca quedó registrada. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class CorteDeCajaNoRegistradaPantallaTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val local = "1b4e28ba-2fa1-11d2-883f-0016d3cca427"
    private val dao = FakeCashDrawerDao().apply { runBlocking { insertSession(sesionLocal(local, openedAt = haceMinutos(120))) } }
    private val almacen = AlmacenDelCierre().apply {
        cola = Json.encodeToString(ListSerializer(PendingDrawerOp.serializer()), listOf(PendingDrawerOp("OPEN", local, 500_000, null, "ev-open", haceMinutos(120))))
    }
    @Volatile private var rutas = mapOf<String, Pair<Int, String>>()
    private val repo = cashDrawerRepo(dao = dao, client = clienteDelCierre(CopyOnWriteArrayList()) { rutas }, secureStorage = almacen.st)
    private val papeles = CopyOnWriteArrayList<String>()
    private val vm = CashDrawerViewModel(
        repository = repo,
        printerService = mockk<PrinterService>(relaxed = true) {
            every { getDefaultPrinter(PrinterRole.RECEIPT) } returns SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
            coEvery { sendPrintData(any(), any()) } coAnswers { papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1) }
        },
        roleManager = mockk(relaxed = true) { every { puedeOperarCajon } returns true },
        tpvSettingsRepository = mockk(relaxed = true),
        conectividad = mockk<ConnectivityMonitor>(relaxed = true).also {
            every { it.isConnected } returns MutableStateFlow(true)
            every { it.isServerReachable } returns MutableStateFlow(true)
        },
        permissionOverrideRepository = mockk(relaxed = true),
        comprobantes = mockk(relaxed = true),
        secureStorage = almacen.st,
    )

    private fun hasta(que: String, listo: () -> Boolean) = rule.waitUntil(que, 10_000) { rule.waitForIdle(); listo() }
    private fun esperar(texto: String) = hasta("salga «$texto»") { rule.onAllNodes(hasText(texto, substring = true)).fetchSemanticsNodes().isNotEmpty() }
    private fun noSale(texto: String) = assertTrue("sigue «$texto»", rule.onAllNodes(hasText(texto, substring = true)).fetchSemanticsNodes().isEmpty())

    private fun diceQueNuncaQuedoRegistrada() {
        esperar(CorteTicketBuilder.AVISO_CAJA_NO_REGISTRADA)
        esperar(CierreConFondo.NO_RETIRES_NO_REGISTRADA)
        esperar("Conteo real")
        noSale("Diferencia") // sus ventas van a la otra caja: aquí no hay nada que confirmar
        noSale("Sin conexión: este corte")
        noSale("Faltante")
        listOf(
            "Resumen de ventas", "Desglose por forma de pago", "Ventas en efectivo", "Efectivo esperado", "Entradas de efectivo", "Retiros de efectivo",
        ).forEach(::noSale)
    }

    @Test
    fun `el corte abierto, el papel y la tarjeta del Historial lo dicen antes y despues de Ya lo vi`() {
        rule.caja(vm)
        hasta("se vea la caja") { vm.currentSession.value?.id == local }
        rule.runOnIdle { vm.abrirHojaDeCierre() }
        rule.runOnIdle { vm.cerrarCaja(12_300, null, 2_300) }
        esperar("Entrega $100.00 al gerente")
        esperar("Sin conexión: este corte")

        rutas = mapOf(
            "/cash-drawer/open" to (409 to """{"success":false,"code":"$CODIGO_CAJA_YA_ABIERTA","message":"x"}"""),
            "/cash-drawer/current" to (200 to sesionJson("cmsrvcajabarra000000000001", openedAt = haceMinutos(60))),
        )
        runBlocking { repo.reproducirPendientes() }
        diceQueNuncaQuedoRegistrada()

        runBlocking { repo.descartarRechazada(repo.operacionesRechazadas().single().localKey) }
        diceQueNuncaQuedoRegistrada()

        vm.printCorte(local, tenders = emptyList(), venueName = "Un negocio")
        hasta("salga el papel") { papeles.isNotEmpty() }
        assertTrue(papeles.single(), papeles.single().contains("REGISTRADA: el negocio ya")) // sin acentos: la impresora elige su tabla
        assertFalse(papeles.single().contains("Faltante") || papeles.single().contains("Dif. por confirmar"))

        rule.runOnIdle { vm.clearPrintCorteResult() }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() } // sale del corte
        hasta("salga la lista") { rule.onAllNodes(hasText(CashDrawerSection.HISTORY.label)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(CashDrawerSection.HISTORY.label).performClick()
        esperar(CorteTicketBuilder.CAJA_NO_REGISTRADA)
        noSale("Diferencia")
        noSale("Faltante")
    }
}
