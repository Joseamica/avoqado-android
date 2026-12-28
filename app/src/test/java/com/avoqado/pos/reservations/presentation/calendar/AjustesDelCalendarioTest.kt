package com.avoqado.pos.reservations.presentation.calendar

import android.app.Application
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.reservations.data.ClassSessionRepository
import com.avoqado.pos.reservations.data.ReservationRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** hz:0e9fdf20:D4: «Guardar» de «Ajustes del calendario» pide las citas una sola vez, ya con la vista y los filtros que quedaron. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1280dp")
class AjustesDelCalendarioTest {
    @get:Rule val rule = createComposeRule()

    /** Desde, hasta y si pidió todos los estados. */
    private val pedidas = mutableListOf<Triple<String, String, Boolean>>()

    private fun pasaASemanaYCambiaLasCanceladas(antes: Boolean) {
        val reservas = mockk<ReservationRepository>()
        every { reservas.changes } returns MutableSharedFlow()
        coEvery { reservas.fetchCalendar(any(), any(), any(), any(), any()) } answers {
            pedidas += Triple(firstArg(), secondArg(), arg(4))
            Result.success(emptyList())
        }
        val clases = mockk<ClassSessionRepository>()
        every { clases.changes } returns MutableSharedFlow()
        coEvery { clases.fetchList(any(), any(), any(), any()) } returns Result.success(emptyList())
        val almacen = mockk<SecureStorage>(relaxed = true)
        every { almacen.venueTimezone } returns "America/Mexico_City"
        every { almacen.calendarViewForCurrentVenue } returns null
        val red = mockk<ConnectivityMonitor>(relaxed = true)
        every { red.isConnected } returns MutableStateFlow(true)
        every { red.isServerReachable } returns MutableStateFlow(true)
        val vm = CalendarViewModel(reservas, clases, almacen, red)
        vm.setShowCancelled(antes)
        rule.setContent { AvoqadoTheme { CalendarSettingsSheet(onClose = {}, viewModel = vm) } }
        rule.waitForIdle()
        pedidas.clear()

        rule.onNode(hasText("Semana") and isSelectable()).performScrollTo().performClick()
        rule.onAllNodes(isToggleable())[5].performScrollTo().performClick() // «Mostrar reservas canceladas», tras los cinco estados
        rule.onNodeWithText("Guardar").performClick()
        rule.waitForIdle()

        assertEquals("canceladas", !antes, vm.state.value.showCancelled)
        val (desde, hasta, todosLosEstados) = pedidas.single()
        assertNotEquals("la semana", desde, hasta)
        assertEquals(!antes, todosLosEstados)
    }

    @Test fun `P1 al prender las canceladas y cambiar la vista sale una sola consulta, con ellas`() = pasaASemanaYCambiaLasCanceladas(antes = false)

    @Test fun `P1 al apagarlas y cambiar la vista sale una sola consulta, sin ellas`() = pasaASemanaYCambiaLasCanceladas(antes = true)
}
