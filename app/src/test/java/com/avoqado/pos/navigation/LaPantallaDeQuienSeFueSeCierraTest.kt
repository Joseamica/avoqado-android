package com.avoqado.pos.navigation

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.data.network.EnCamino
import com.avoqado.pos.payment.domain.PaymentOverlayState
import kotlinx.coroutines.isActive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * hz:7f6c365e:D4: al entrar otra persona con su PIN la pantalla se monta de cero, pero la de quien se fue seguía viva por dentro: leía el
 * SERVIDOR con la sesión de quien entró y pedía autorización por su cuenta.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LaPantallaDeQuienSeFueSeCierraTest {

    class Pestana : ViewModel() {
        val viva get() = viewModelScope.isActive
    }

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var llave by mutableStateOf<String?>("ana")
    private var cambiandoDeSucursal = false
    private var cobrandoUnaMesa by mutableStateOf(false)
    private lateinit var nav: NavHostController
    private lateinit var deCobrar: Pestana

    @After fun soltar() {
        PantallaDelPos.cobroAbierto.value = false
        PantallaDelPos.haciendoUnCambio.value = false
        PaymentOverlayState.setPaying(false)
    }

    private fun pintar(actividad: ComponentActivity) = actividad.setContent {
        val pestanas = pestanasAbiertas(llave) { loQueHay(cambiandoDeSucursal) }
        llave?.let { ConSusPestanas(pestanas, it) { Pantalla() } }
    }

    @androidx.compose.runtime.Composable
    private fun Pantalla() {
        nav = rememberNavController()
        Scaffold { margen ->
            NavHostDelPos(navController = nav, startDestination = MainTab.CHECKOUT.route, modifier = Modifier.padding(margen)) {
                pestana(nav, MainTab.CHECKOUT.route) {
                    deCobrar = viewModel()
                    if (cobrandoUnaMesa) DisposableEffect(Unit) {
                        PaymentOverlayState.setPaying(true)
                        onDispose { PaymentOverlayState.setPaying(false) }
                    }
                    Text("Cobrar")
                }
                pestana(nav, MainTab.CALENDAR.route) { Text("Agenda") }
            }
        }
    }

    private fun montar(): Pestana {
        rule.runOnUiThread { pintar(rule.activity) }
        rule.onNodeWithText("Cobrar").assertExists()
        return deCobrar
    }

    private fun entra(quien: String?) {
        rule.runOnIdle { llave = quien }
        rule.waitForIdle()
    }

    private fun pasan(segundos: Long) {
        ShadowLooper.idleMainLooper(segundos, java.util.concurrent.TimeUnit.SECONDS)
        rule.waitForIdle()
    }

    @Test
    fun `P1 al entrar otra persona se cierra lo de quien se fue`() {
        val deAna = montar()

        entra("beto")

        assertFalse("«Cobrar» de quien se fue sigue trabajando", deAna.viva)
        assertNotSame(deAna, deCobrar)
        assertTrue(deCobrar.viva)
        rule.onNodeWithText("Cobrar").assertExists()
    }

    @Test
    fun `P1 tambien la pestana guardada que no se estaba viendo`() {
        val deAna = montar()
        rule.runOnIdle { nav.irAPestana(MainTab.CALENDAR.route) }
        rule.onNodeWithText("Agenda").assertExists()
        assertTrue("cambiar de pestaña no la cierra", deAna.viva)

        entra("beto")

        assertFalse(deAna.viva)
    }

    @Test
    fun `P1 al cerrar sesion se cierra y la siguiente empieza de cero`() {
        val deAna = montar()

        entra(null)
        assertFalse(deAna.viva)

        entra("ana")
        assertTrue(deCobrar.viva)
        assertNotSame(deAna, deCobrar)
    }

    @Test
    fun `P1 girar la tablet no cierra nada`() {
        val deAna = montar()

        rule.activityRule.scenario.recreate()
        rule.activityRule.scenario.onActivity(::pintar)
        rule.waitForIdle()

        rule.onNodeWithText("Cobrar").assertExists()
        assertSame(deAna, deCobrar)
        assertTrue(deAna.viva)
    }

    /** Medido en una tablet: el control de navegación de cada pantalla vieja se quedaba anotado en la Activity, con su carrito en memoria. */
    @Test
    fun `P1 cada cambio no deja otro control de navegacion anotado en la Activity`() {
        montar()
        val anotados = { rule.runOnIdle { (rule.activity.lifecycle as LifecycleRegistry).observerCount } }
        entra("beto")
        val conUnCambio = anotados()

        repeat(3) { entra("persona $it") }

        assertEquals(conUnCambio, anotados())
    }

    /** La comanda, el ticket o el borrador los termina la pantalla después de que contesta el SERVIDOR. */
    @Test
    fun `P1 con algo en camino primero termina y luego se cierra`() {
        val deAna = montar()

        EnCamino.contar { entra("beto") }

        assertTrue("se cortó lo que iba en camino", deAna.viva)
        pasan(61)
        assertFalse("nunca se cerró", deAna.viva)
        assertTrue("se cerró la de quien entró", deCobrar.viva)
    }

    @Test
    fun `P1 el cambio de sucursal lo termina la pantalla que lo pidio`() {
        val deAna = montar()

        cambiandoDeSucursal = true
        entra("ana en otra sucursal")

        assertTrue(deAna.viva)
        pasan(61)
        assertFalse(deAna.viva)
    }

    @Test
    fun `P1 un cobro abierto en Cobrar no se corta`() {
        val deAna = montar()
        PantallaDelPos.cobroAbierto.value = true

        entra("ana con otros permisos")

        pasan(61)
        assertTrue(deAna.viva)
    }

    /** La señal del cobro de una mesa la baja la propia pantalla al quitarse: se lee antes. */
    @Test
    fun `P1 el cobro de una mesa no se corta`() {
        cobrandoUnaMesa = true
        val deAna = montar()
        assertTrue(PaymentOverlayState.isPaying.value)

        entra("ana con otros permisos")

        pasan(61)
        assertTrue(deAna.viva)
    }

    @Test
    fun `P1 un cambio de producto abierto no se corta`() {
        val deAna = montar()
        PantallaDelPos.haciendoUnCambio.value = true

        entra("ana con otros permisos")

        assertTrue(deAna.viva)
    }
}
