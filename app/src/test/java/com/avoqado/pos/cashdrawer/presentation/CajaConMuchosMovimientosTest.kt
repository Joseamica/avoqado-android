package com.avoqado.pos.cashdrawer.presentation

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.avoqado.pos.cashdrawer.FakeCashDrawerDao
import com.avoqado.pos.cashdrawer.cashDrawerRepo
import com.avoqado.pos.cashdrawer.cashDrawerSecureStorageConCola
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.eventoLocal
import com.avoqado.pos.cashdrawer.llamadaFalsa
import com.avoqado.pos.cashdrawer.sesionLocal
import com.avoqado.pos.core.domain.RoleManager
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:14c40593:D16: con miles de ventas en efectivo, Más › Caja congelaba la tableta (se pintaban todos los movimientos de golpe) y
 * mientras tanto decía «Efectivo esperado $0.00» junto a las ventas ya sumadas.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h900dp")
class CajaConMuchosMovimientosTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Room tarda: con la [compuerta] puesta, ya entregó los movimientos y todavía no la suma del esperado. */
    private class DaoLento : FakeCashDrawerDao() {
        @Volatile var compuerta: CompletableDeferred<Unit>? = null
        @Volatile var esperando = 0

        /** Una pausa de verdad, como la de la base: sin ella, quien lee y publica no deja ver lo de en medio. */
        override suspend fun getOpenSession(venueId: String, cajaId: String?) = super.getOpenSession(venueId, cajaId).also { yield() }

        override suspend fun sumEventsByType(sessionId: String, type: String): Int {
            compuerta?.let { esperando++; it.await() }
            return super.sumEventsByType(sessionId, type)
        }
    }

    private val dao = DaoLento()
    private val hora = System.currentTimeMillis() - 10 * 3_600_000L

    private fun conCaja(vararg movimientos: CashDrawerEventEntity) = runBlocking {
        dao.insertSession(sesionLocal("srv-1", hora, startingAmountCents = 10_000))
        movimientos.forEach { dao.insertEvent(it) }
    }

    private fun movimiento(n: Int, tipo: String = "CASH_SALE", centavos: Int = 100) = eventoLocal("e$n", "srv-1", tipo, centavos, createdAt = hora + n * 1_000L)

    private fun ventas(cuantas: Int) = Array(cuantas) { movimiento(it + 1) }

    private fun pantalla(puedeVer: Boolean = true): CashDrawerViewModel {
        val almacen = cashDrawerSecureStorageConCola()
        val sinRed = mockk<OkHttpClient> {
            every { newCall(any()) } answers { llamadaFalsa().also { every { it.execute() } throws IOException("sin red") } }
        }
        return CashDrawerViewModel(
            repository = cashDrawerRepo(dao = dao, client = sinRed, secureStorage = almacen),
            printerService = mockk(relaxed = true),
            roleManager = mockk<RoleManager>(relaxed = true) {
                every { puedeOperarCajon } returns true
                every { hasVenuePermission(PERMISO_VER_ESPERADO, ROLES_VER_ESPERADO) } returns puedeVer
            },
            tpvSettingsRepository = mockk(relaxed = true),
            conectividad = mockk(relaxed = true),
            permissionOverrideRepository = mockk(relaxed = true),
            comprobantes = mockk(relaxed = true),
            secureStorage = almacen,
        )
    }

    private fun hasta(que: String, listo: () -> Boolean) = rule.waitUntil(que, 20_000) { rule.waitForIdle(); listo() }
    private fun cuantos(texto: String) = rule.onAllNodes(hasText(texto)).fetchSemanticsNodes().size
    private fun esperar(texto: String) = hasta("salga «$texto»") { cuantos(texto) > 0 }
    private fun lista() = rule.onNode(hasScrollToNodeAction())
    private fun alto(texto: String) = rule.onNodeWithText(texto).fetchSemanticsNode().boundsInRoot.top

    // MARK: - Sólo se pintan los movimientos que caben

    private fun soloExistenLosQueCaben() {
        esperar("Venta en efectivo")
        val filas = cuantos("Venta en efectivo")
        assertTrue("con 3,000 movimientos existen $filas filas a la vez", filas < 60)
    }

    @Test
    fun `en tablet con miles de movimientos solo existen las filas que caben`() {
        conCaja(*ventas(3_000))
        rule.caja(pantalla())
        soloExistenLosQueCaben()
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun `en telefono con miles de movimientos solo existen las filas que caben`() {
        conCaja(*ventas(3_000))
        rule.caja(pantalla(), isTablet = false)
        rule.onNodeWithText(CashDrawerSection.CURRENT.label).performClick()
        soloExistenLosQueCaben()
    }

    /** Lo mismo que antes: del más nuevo al más viejo, y al fondo se llega deslizando, con su «Reimprimir» y lo rechazado. */
    @Test
    fun `se ven en el mismo orden y deslizando se llega al mas viejo`() {
        conCaja(
            movimiento(1, "PAY_OUT", 7_700), movimiento(2, "PAY_IN_NO_REGISTRADA", 8_800),
            *Array(300) { movimiento(it + 3) },
            movimiento(400, "PAY_IN", 1_100), movimiento(401, "CASH_SALE", 2_200),
        )
        rule.caja(pantalla())
        esperar("+\$22.00")
        assertTrue("el más nuevo va arriba", alto("+\$22.00") < alto("+\$11.00"))
        assertTrue("los movimientos van debajo de su título", alto("Movimientos") < alto("+\$22.00"))
        // Fondo $100 + ventas $322 + entradas $11 − retiros $77. Lo rechazado no cuenta.
        rule.onNodeWithText("\$356.00").assertIsDisplayed()
        rule.onNodeWithText("\$322.00").assertIsDisplayed()

        lista().performScrollToNode(hasContentDescription("Reimprimir retiro"))
        rule.onNodeWithText("Retiro de efectivo").assertIsDisplayed()
        rule.onNodeWithText("Entrada no registrada").assertIsDisplayed()
        assertTrue("el más viejo es el último", alto("\$88.00") < alto("-\$77.00"))

        lista().performScrollToNode(hasText("Efectivo esperado"))
        rule.onNode(hasText("Corte parcial") and hasClickAction()).assertIsDisplayed()
    }

    @Test
    fun `sin permiso siguen sin verse el esperado ni el importe de las ventas`() {
        conCaja(*ventas(300), movimiento(301, "PAY_IN", 1_100))
        rule.caja(pantalla(puedeVer = false))
        esperar("+\$11.00")
        assertEquals(0, cuantos("Efectivo esperado"))
        assertTrue("la venta sí sale (hz:99e19f75:D28)", cuantos("Venta en efectivo") > 0)
        assertEquals("cada una sin su importe", cuantos("Venta en efectivo"), cuantos(CierreDelDiaPorCaja.SE_REVELA))
        assertEquals(0, cuantos("+\$1.00"))
        rule.onNodeWithText("Las ventas en efectivo salen sin importe. El total se revela al cerrar la caja.").assertIsDisplayed()
    }

    // MARK: - Mientras no se sabe el esperado, no se dice $0.00

    @Test
    fun `mientras se calcula el esperado no se ensena una caja en ceros ni que no hay caja`() {
        conCaja(*ventas(50))
        val compuerta = CompletableDeferred<Unit>().also { dao.compuerta = it }
        rule.caja(pantalla())
        hasta("se esté calculando") { dao.esperando > 0 }

        assertEquals("«Efectivo esperado» sin saberlo", 0, cuantos("Efectivo esperado"))
        assertEquals("un \$0.00 sin saberlo", 0, cuantos("\$0.00"))
        assertEquals("con «Retiro» se avisaría contra un esperado en cero", 0, cuantos("Retiro"))
        assertEquals("sí hay caja abierta", 0, cuantos("No hay caja abierta"))
        assertEquals(0, cuantos("Abrir caja"))
        rule.onNodeWithText("Cargando la caja…").assertIsDisplayed()

        dao.compuerta = null
        compuerta.complete(Unit)
        esperar("Efectivo esperado")
        rule.onNodeWithText("\$150.00").assertIsDisplayed()
    }

    @Test
    fun `sin caja abierta se sigue diciendo que no hay`() {
        rule.caja(pantalla())
        esperar("No hay caja abierta")
        assertEquals(0, cuantos("Cargando la caja…"))
        rule.onNode(hasText("Abrir caja") and hasClickAction()).assertIsDisplayed()
    }

    /** La caja se abrió desde un cobro y se vuelve a entrar: mientras se lee no se dice que no hay, ni se ofrece abrir otra. */
    @Test
    fun `al volver con la caja abierta desde un cobro no se dice que no hay caja`() {
        val vm = pantalla()
        rule.caja(vm)
        esperar("No hay caja abierta")
        hasta("termine de entrar") { !vm.isLoading.value }

        conCaja(*ventas(50))
        val compuerta = CompletableDeferred<Unit>().also { dao.compuerta = it }
        vm.loadCurrentSession()
        hasta("se esté calculando") { dao.esperando > 0 }
        rule.onNodeWithText("Cargando la caja…").assertIsDisplayed()
        assertEquals("sí hay caja abierta", 0, cuantos("No hay caja abierta"))
        assertEquals("se podría abrir otra", 0, cuantos("Abrir caja"))

        dao.compuerta = null
        compuerta.complete(Unit)
        esperar("Efectivo esperado")
    }

    /** Entra una venta con la caja a la vista: las ventas y el esperado cambian juntos, nunca uno sin el otro. */
    @Test
    fun `al entrar otra venta las ventas y el esperado cambian juntos`() {
        conCaja(*ventas(50))
        val vm = pantalla()
        rule.caja(vm)
        esperar("\$150.00")
        hasta("termine de entrar") { !vm.isLoading.value }

        runBlocking { dao.insertEvent(movimiento(51, centavos = 5_000)) }
        val antes = dao.esperando
        val compuerta = CompletableDeferred<Unit>().also { dao.compuerta = it }
        vm.loadCurrentSession()
        hasta("se esté calculando") { dao.esperando > antes }
        rule.onNodeWithText("\$150.00").assertIsDisplayed()
        rule.onNodeWithText("\$50.00").assertIsDisplayed()

        dao.compuerta = null
        compuerta.complete(Unit)
        esperar("\$200.00")
        assertEquals("ventas de antes con el esperado nuevo", 0, cuantos("\$150.00"))
    }

    /** Con miles de movimientos la relectura tarda: la que ya iba en camino no puede volver a enseñar abierta la caja recién cerrada. */
    @Test
    fun `una relectura en camino no revive la caja recien cerrada`() {
        conCaja(*ventas(50))
        val vm = pantalla()
        hasta("cargue la caja") { vm.currentSession.value != null && !vm.isLoading.value }
        val vistas = CopyOnWriteArrayList<CashDrawerSessionEntity?>()
        val alcance = CoroutineScope(Dispatchers.Main.immediate)
        alcance.launch { vm.currentSession.collect { vistas += it } }
        vm.abrirHojaDeCierre()

        val antes = dao.esperando
        val compuerta = CompletableDeferred<Unit>().also { dao.compuerta = it }
        vm.loadCurrentSession()
        hasta("la relectura vaya a la mitad") { dao.esperando > antes }
        dao.compuerta = null // sólo se queda esperando la relectura; el cierre suma sin espera
        val cierre = alcance.async { vm.closeSession(15_000, null) }
        hasta("el cierre quede guardado") { dao.sessions["srv-1"]?.status == "CLOSED" }
        // El cierre llega a quitar la caja de la pantalla (o se queda esperando a la relectura) antes de que ésta siga.
        runCatching { rule.waitUntil(2_000) { rule.waitForIdle(); vm.currentSession.value == null } }
        compuerta.complete(Unit)
        hasta("termine el cierre") { cierre.isCompleted && !vm.isLoading.value }

        assertNotNull("sí se cerró", runBlocking { cierre.await() })
        alcance.cancel()
        assertEquals("ya no hay caja a la vista", null, vm.currentSession.value)
        assertEquals("la caja cerrada volvió a salir: $vistas", listOf("srv-1", null), vistas.map { it?.id })
    }
}
