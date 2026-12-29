package com.avoqado.pos.pos.presentation.checkout

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 🔴 DINERO (hz:f240839f:D18). Al cambiar de pestaña, «Cobrar» y «Mesas» conviven ~700 ms. «Pagar» tocado en ese rato pone la mesa en PAYING y
 * «Cobrar», que ya se iba, la regresaba al piso: el cobro seguía con el importe y sin la cuenta.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MesaPegadaSoloAlFrenteTest {
    @get:Rule val rule = createComposeRule()

    private val vida = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
    private var mesa by mutableStateOf<String?>(null)
    private val sueltas = mutableListOf<String?>()

    private fun cobrarCon(estado: Lifecycle.State) {
        rule.runOnUiThread { vida.lifecycle.currentState = estado }
        rule.setContent { CompositionLocalProvider(LocalLifecycleOwner provides vida) { SoltarLaMesaPegada(mesa) { sueltas += mesa } } }
        rule.waitForIdle()
    }

    private fun pasaA(estado: Lifecycle.State) = rule.runOnUiThread { vida.lifecycle.currentState = estado }

    @Test fun `P1 la que se va no suelta la mesa que se empieza a cobrar en Mesas`() {
        cobrarCon(Lifecycle.State.RESUMED)
        sueltas.clear()
        // Así queda la pantalla que sale: STARTED si es la de inicio, CREATED si no.
        for (saliendo in listOf(Lifecycle.State.STARTED, Lifecycle.State.CREATED)) {
            pasaA(saliendo)
            rule.runOnUiThread { mesa = "mesa en PAYING $saliendo" }
            rule.waitForIdle()
        }
        assertEquals(emptyList<String?>(), sueltas)
    }

    @Test fun `al llegar la suelta sin esperar a que termine el cambio de pantalla`() {
        mesa = "pegada"
        cobrarCon(Lifecycle.State.STARTED)
        assertEquals(listOf<String?>("pegada"), sueltas)
    }

    @Test fun `al frente suelta la que se quede pegada`() {
        cobrarCon(Lifecycle.State.RESUMED)
        sueltas.clear()
        rule.runOnUiThread { mesa = "pegada" }
        rule.waitForIdle()
        assertEquals(listOf<String?>("pegada"), sueltas)
    }

    @Test fun `si regresa a media salida suelta la que quedo pegada`() {
        cobrarCon(Lifecycle.State.RESUMED)
        pasaA(Lifecycle.State.STARTED)
        rule.runOnUiThread { mesa = "pegada" }
        rule.waitForIdle()
        sueltas.clear()
        pasaA(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        assertEquals(listOf<String?>("pegada"), sueltas)
    }
}
