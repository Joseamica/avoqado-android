package com.avoqado.pos.settings

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.avoqado.pos.auth.data.SwitchUserResult
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** «Cambiar usuario» se abre desde Más y desde la barra de abajo con esta misma pieza: el freno de la venta a medias va dentro. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CambiarUsuarioTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val pasos = mutableListOf<String>()
    private val vm = mockk<MoreMenuViewModel>(relaxed = true) {
        every { currentVenueId } returns null
        coEvery { switchUser(any(), any()) } returns SwitchUserResult.Success("st-2", "Ana", "CASHIER")
    }
    private var motivo by mutableStateOf<String?>(null)
    private var preguntas = 0

    private fun abrir() {
        rule.setContent {
            AvoqadoTheme {
                CambiarUsuario(
                    motivoParaNoCambiar = { preguntas++; motivo },
                    onEntro = { pasos += "entró" },
                    onCerrar = { pasos += "cerró" },
                    viewModel = vm,
                )
            }
        }
        rule.waitForIdle()
    }

    @After fun soltar() { PantallaDelPos.guardandoAlta.value = false }

    private fun teclear(pin: String) = pin.forEach { rule.onNodeWithText("$it").performClick() }

    @Test
    fun `con un cobro a medias sale el aviso y no el teclado`() {
        motivo = "Termina el cobro a medias antes de cambiar de usuario."
        abrir()
        rule.onNodeWithText("Venta a medias").assertExists()
        rule.onNodeWithText("Termina el cobro a medias antes de cambiar de usuario.").assertExists()
        rule.onNodeWithText("Teclea tu PIN para tomar el aparato con tus permisos.").assertDoesNotExist()

        rule.onNodeWithText("Entendido").performClick()
        assertEquals(listOf("cerró"), pasos)
        coVerify(exactly = 0) { vm.switchUser(any(), any()) }
    }

    @Test
    fun `sin freno sale el teclado y al entrar primero cierra y luego avisa`() {
        abrir()
        teclear("1234")
        rule.onNodeWithText("Cambiar").performClick()
        rule.waitForIdle()
        assertEquals(listOf("cerró", "entró"), pasos)
        coVerify(exactly = 1) { vm.switchUser("1234", null) }
    }

    @Test
    fun `con el PIN mal se queda abierto y dice por que`() {
        coEvery { vm.switchUser(any(), any()) } returns SwitchUserResult.Error("PIN incorrecto")
        abrir()
        teclear("9999")
        rule.onNodeWithText("Cambiar").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("PIN incorrecto").assertExists()
        assertEquals(emptyList<String>(), pasos)
    }

    @Test
    fun `el freno se pregunta una vez, al abrir - si cambia a media captura no tira el PIN`() {
        abrir()
        motivo = "Ahora sí hay algo"
        rule.waitForIdle()
        rule.onNodeWithText("Teclea tu PIN para tomar el aparato con tus permisos.").assertExists()
        assertEquals(1, preguntas)
    }

    /** hz:94a235df:D7: con «Crear producto» o «Crear cliente» guardando, las iniciales no hacen nada, como las pestañas. */
    @Test
    fun `con un alta guardandose no sale el teclado ni se pregunta nada`() {
        PantallaDelPos.guardandoAlta.value = true
        abrir()

        rule.onNodeWithText("Teclea tu PIN para tomar el aparato con tus permisos.").assertDoesNotExist()
        assertEquals(listOf("cerró"), pasos)
        assertEquals(0, preguntas)
    }
}
