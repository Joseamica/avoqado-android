package com.avoqado.pos.reservations.presentation.waitlist

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.avoqado.pos.reservations.data.model.WaitlistEntry
import com.avoqado.pos.reservations.data.model.WaitlistStatus
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:446f6f48:D5 · RECEPCIÓN toca «Agregar» y el SERVIDOR tarda o dice que no: cuántas altas salen y qué queda en la hoja. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1280dp-h800dp-land-mdpi")
class WaitlistPantallaTest {

    @get:Rule val rule = createComposeRule()

    /** Una por cada alta que salió; la prueba la contesta cuando quiere. */
    private val altas = mutableListOf<CompletableDeferred<Result<WaitlistEntry>>>()
    private val vm = WaitlistViewModel(
        repository = mockk(relaxed = true) {
            every { changes } returns MutableSharedFlow()
            coEvery { fetchEntries(any()) } returns Result.success(emptyList())
            coEvery { addEntry(any()) } coAnswers { CompletableDeferred<Result<WaitlistEntry>>().also { altas += it }.await() }
        },
        customersRepository = mockk(relaxed = true) { coEvery { fetchCustomers() } returns Result.success(emptyList()) },
        secureStorage = mockk(relaxed = true) { every { venueTimezone } returns "America/Mexico_City" },
    )

    /** El botón de la hoja: mientras manda, la ruedita ocupa el lugar de su texto. */
    private fun agregar() = rule.onNode(
        hasClickAction() and (hasTextExactly("Agregar") or hasAnyDescendant(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))),
    )

    private fun abrirLaHojaYEscribir(nombre: String) {
        rule.setContent { WaitlistScreen(onClose = {}, onPromote = {}, viewModel = vm) }
        rule.onNode(hasText("Agregar a la lista de espera") and hasClickAction()).performClick()
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(nombre)
    }

    private fun contestar(respuesta: Result<WaitlistEntry>) {
        altas.last().complete(respuesta)
        rule.waitForIdle()
    }

    @Test
    fun `D5 - mientras manda, tocar Agregar otra vez no manda otra alta, y al quedar la hoja se cierra`() {
        abrirLaHojaYEscribir("Ana")

        repeat(3) { agregar().performClick() }
        rule.waitForIdle()
        assertEquals(1, altas.size)
        agregar().assertIsNotEnabled()

        contestar(
            Result.success(
                WaitlistEntry(
                    id = "w9", venueId = "v", guestName = "Ana", desiredStartAt = "2026-12-23T18:00:00Z",
                    status = WaitlistStatus.WAITING, position = 1, createdAt = "...", updatedAt = "...",
                ),
            ),
        )
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun `D5 - si falla lo dice, y la hoja sigue con el nombre escrito y el boton vivo`() {
        abrirLaHojaYEscribir("Ana")
        agregar().performClick()

        contestar(Result.failure(IllegalStateException("La lista de espera esta llena")))
        rule.onNodeWithText("No se pudo agregar").assertExists()
        rule.onNodeWithText("La lista de espera esta llena").assertExists()
        rule.onNodeWithText("Entendido").performClick()
        rule.onNodeWithText("No se pudo agregar").assertDoesNotExist()

        rule.onNodeWithText("Ana").assertExists()
        agregar().assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(2, altas.size)
    }
}
