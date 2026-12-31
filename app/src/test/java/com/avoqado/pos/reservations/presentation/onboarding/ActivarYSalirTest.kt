package com.avoqado.pos.reservations.presentation.onboarding

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.navigation.NavHostDelPos
import com.avoqado.pos.navigation.cierraDesde
import com.avoqado.pos.navigation.irAPestana
import com.avoqado.pos.navigation.pestana
import com.avoqado.pos.reservations.data.ReservationApi
import com.avoqado.pos.settings.domain.CambioDeModo
import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.settings.domain.PosModeManager
import com.avoqado.pos.settings.domain.ResultadoDelCambio
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:d3f49dab:D1 (Codex código r3 #1): con la navegación de verdad, quien se va mientras se activa no pierde la venta que empezó. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ActivarYSalirTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val respuesta = CompletableDeferred<Result<Unit>>()
    private val cambio: CambioDeModo = mockk { coEvery { cambiar(any(), any()) } returns ResultadoDelCambio.Cambiado }
    private val ajustes: TpvSettingsRepository = mockk { every { calendarioActivado(any()) } returns true }
    private lateinit var nav: NavHostController
    private lateinit var vm: ActivateReservationsViewModel

    private fun abrir() {
        val storage: SecureStorage = mockk(relaxed = true) {
            every { planSnapshot } returns null; every { planTier } returns "PRO"; every { planExempt } returns false; every { venueId } returns "spa"
        }
        val modo: PosModeManager = mockk(relaxed = true) { every { currentMode } returns MutableStateFlow(PosMode.RETAIL) }
        val api: ReservationApi = mockk { coEvery { ponerCalendarioEnLasCajas() } coAnswers { respuesta.await() } }
        vm = ActivateReservationsViewModel(storage, PlanManager(storage), modo, cambio, api, ajustes)
        rule.setContent {
            nav = rememberNavController()
            NavHostDelPos(navController = nav, startDestination = "cobrar", modifier = Modifier) {
                pestana(nav, "cobrar") { Text("Venta") }
                pestana(nav, "mas") { Text("Menú") }
                composable("activar") { esta -> ActivateReservationsScreen(onActivated = { nav.cierraDesde(esta) }, onBack = {}, viewModel = vm) }
            }
        }
        ir("mas")
        rule.runOnUiThread { nav.navigate("activar") }
        rule.waitForIdle()
    }

    private fun boton() = rule.onNode(hasText("Activar reservas") and hasClickAction())
    private fun activar() {
        abrir()
        boton().performClick()
        rule.onNodeWithText("Activando...").assertExists()
    }

    private fun ir(ruta: String) = rule.runOnUiThread { nav.irAPestana(ruta) }.also { rule.waitForIdle() }
    private fun contesta() = rule.runOnUiThread { respuesta.complete(Result.success(Unit)) }.also { rule.waitForIdle() }

    @Test
    fun `si se queda ahi, cambia el modo y cierra su pantalla`() {
        activar()
        contesta()
        coVerify(exactly = 1) { cambio.cambiar(PosMode.RESERVATIONS, false) }
        assertEquals("mas", rule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `si fue a Cobrar y volvio antes de la respuesta, queda activado y no cambia el modo`() {
        activar()
        ir("cobrar")
        ir("mas")
        rule.onNodeWithText("Activando...").assertExists()
        contesta()
        verify { ajustes.calendarioActivado("spa") }
        coVerify(exactly = 0) { cambio.cambiar(any(), any()) }
        assertEquals("mas", rule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `si contesta mientras la pantalla se esta yendo tampoco cambia el modo ni cierra Cobrar`() {
        activar()
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { nav.irAPestana("cobrar") }
        rule.mainClock.advanceTimeByFrame()
        assertTrue("se fue en cuanto tocó, no al acabar la animación", vm.seFue)
        rule.runOnUiThread { respuesta.complete(Result.success(Unit)) }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        coVerify(exactly = 0) { cambio.cambiar(any(), any()) }
        assertEquals("cobrar", rule.runOnIdle { nav.currentDestination?.route })
    }

    @Test
    fun `el boton que ya se esta yendo no activa nada`() {
        abrir()
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { nav.irAPestana("cobrar") }
        rule.mainClock.advanceTimeByFrame()
        boton().performClick()
        rule.mainClock.autoAdvance = true
        contesta()
        assertEquals(false, vm.state.value.isActivating)
        verify(exactly = 0) { ajustes.calendarioActivado(any()) }
    }
}
