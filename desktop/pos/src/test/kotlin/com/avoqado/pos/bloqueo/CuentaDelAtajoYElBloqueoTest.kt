package com.avoqado.pos.bloqueo

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.avoqado.escritorio.ConfiguracionDeAndroid
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.FechaDelCalendario
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import com.avoqado.pos.designsystem.components.AvoqadoDatePickerDialog
import com.avoqado.pos.designsystem.components.AvoqadoDropdownMenu
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.escritorio.BancoDeEscritorio
import com.avoqado.pos.escritorio.RaizDeEscritorio
import com.avoqado.pos.pos.presentation.checkout.CuentaDelAtajo
import com.avoqado.pos.reports.presentation.CustomDatePickerSection
import com.avoqado.pos.reservations.data.model.Reservation
import com.avoqado.pos.reservations.data.model.ReservationChannel
import com.avoqado.pos.reservations.data.model.ReservationStatus
import com.avoqado.pos.reservations.presentation.components.ActionSheetCenter
import com.avoqado.pos.reservations.presentation.components.ActionSheetItem
import com.avoqado.pos.reservations.presentation.detail.RescheduleConfirmSheet
import java.time.ZonedDateTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * hz:f240839f:D6: la cuenta de «Usar puntos» es otra ventana y sus toques no llegaban al reloj del bloqueo: la caja se bloqueaba con la cajera
 * usándola. Usarla cuenta como usar la caja; dejarla sola, no: ahí la caja sí se bloquea.
 */
@OptIn(ExperimentalTestApi::class)
class CuentaDelAtajoYElBloqueoTest {
    private val banco = BancoDeEscritorio("Avoqado POS cuenta del atajo")
    private lateinit var candado: CandadoDePantalla
    private var cerrada = 0

    @AfterTest fun soltar() = banco.soltar()

    /** El reloj va a mano, como en `AvisoDeComandaEnElPlanoRealTest`: la mesa trae uno de 30 s y con `autoAdvance` la prueba no acaba nunca. */
    private fun ComposeUiTest.cuadros() { mainClock.advanceTimeBy(500); waitForIdle() }

    private fun ComposeUiTest.enLaCaja(contenido: @Composable () -> Unit) {
        mainClock.autoAdvance = false
        banco.preparar()
        Escritorio.inyector.getInstance(SecureStorage::class.java)
            .saveLogin("ana", "ana@prueba.mx", "Ana", "López", "venue-a", "Local", "local", "OWNER", "a", "r")
        candado = Escritorio.inyector.getInstance(CandadoDePantalla::class.java)
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides RaizDeEscritorio, LocalLifecycleOwner provides RaizDeEscritorio, LocalEsEscritorio provides true,
                LocalCandado provides candado,
            ) {
                ConfiguracionDeAndroid(1280.dp, 800.dp) { AvoqadoTheme(darkTheme = false) { contenido() } }
            }
        }
        cuadros()
    }

    private fun ComposeUiTest.cuentaAbierta() {
        enLaCaja {
            CuentaDelAtajo("o1", "Lupita", "#ORD-1", cobrada = false, onCobrada = {}, cobroIniciado = false, onCobroIniciado = {},
                onCerrar = { cerrada++ })
        }
        // Sin red se queda quieta en «Reintentar»: se espera a verlo, con tope.
        val quieta = hasText("Reintentar")
        for (i in 1..200) { cuadros(); if (onAllNodes(quieta).fetchSemanticsNodes().isNotEmpty()) break; Thread.sleep(50) }
        onAllNodes(quieta).onFirst().assertExists()
    }

    private fun <T> campo(de: Any, nombre: String, usar: java.lang.reflect.Field.() -> T): T =
        de.javaClass.getDeclaredField(nombre).apply { isAccessible = true }.usar()

    /** Más de un minuto sin que nadie toque la caja y, con eso, lo que decide el candado cada segundo si el bloqueo está a 1 min. */
    private fun trasUnMinuto(hacer: () -> Unit): Boolean {
        val reloj = campo(candado, "reposo") { get(candado) as RelojDelReposo }
        campo(reloj, "desde") { set(reloj, SystemClock.elapsedRealtime() - 61_000) }
        hacer()
        return reloj.tic(enReposo(SenalesDeReposo(true, PantallaDelPos.ventanasAbiertas.value, false, false, 0, false)), minutos = 1)
    }

    @Test fun `sin tocar la cuenta la caja si se bloquea`() = runDesktopComposeUiTest(1280, 800) {
        cuentaAbierta()
        assertTrue(trasUnMinuto { cuadros() })
    }

    @Test fun `un clic, la rueda y una tecla en la cuenta reinician el reloj`() = runDesktopComposeUiTest(1280, 800) {
        cuentaAbierta()
        val ventana = onNode(isDialog())
        assertFalse(trasUnMinuto { ventana.performMouseInput { click(topCenter) }; cuadros() }, "un clic")
        assertFalse(trasUnMinuto { ventana.performMouseInput { scroll(120f) }; cuadros() }, "la rueda")
        onAllNodes(hasText("Reintentar") and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.RequestFocus)
        assertFalse(trasUnMinuto { ventana.performKeyInput { pressKey(Key.DirectionDown) }; cuadros() }, "una tecla")
    }

    @Test fun `oir el uso no se queda con el clic`() = runDesktopComposeUiTest(1280, 800) {
        cuentaAbierta()
        onAllNodes(hasClickAction()).onFirst().performClick() // la flecha «←» de la cuenta
        cuadros()
        assertEquals(1, cerrada)
    }

    /** hz:f240839f:D11: lo mismo en las ventanas que comparten los avisos, los menús, el calendario y las hojas de una cita. */
    private fun usarla(contenido: @Composable () -> Unit) = runDesktopComposeUiTest(1280, 800) {
        enLaCaja(contenido)
        val algo = onAllNodes(hasText("Toca aquí", substring = true), useUnmergedTree = true).onFirst().assertExists()
        assertTrue(trasUnMinuto { cuadros() }, "sola, la caja sí se bloquea")
        assertFalse(trasUnMinuto { algo.performMouseInput { click() }; cuadros() }, "un clic")
        onAllNodes(hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.RequestFocus)
        assertFalse(trasUnMinuto { onAllNodes(hasClickAction()).onFirst().performKeyInput { pressKey(Key.A) }; cuadros() }, "una tecla")
    }

    @Test fun `un aviso`() = usarla { AvoqadoAlertDialog({}, { TextButton({}) { Text("Entendido") } }, text = { Text("Toca aquí") }) }

    @Test fun `el calendario`() = usarla { AvoqadoDatePickerDialog({}, { TextButton({}) { Text("Listo") } }) { Text("Toca aquí") } }

    /** Abría el calendario de Android, que es una ventana sin oído (Codex r2 #3); ahora el de la casa, y «Hasta» sigue siendo el día completo. */
    @Test fun `el calendario de Informes`() = runDesktopComposeUiTest(1280, 800) {
        val zona = java.util.TimeZone.getTimeZone(VenueTimeZone.current)
        val fin = FechaDelCalendario.finDelDia(2026, 9, 15, zona)
        var hasta = 0L
        enLaCaja { CustomDatePickerSection(FechaDelCalendario.inicioDelDia(2026, 9, 1, zona), fin, {}, { hasta = it }, {}, {}) }
        onNodeWithText("Hasta").performClick()
        cuadros()
        val aceptar = onNodeWithText("Aceptar").assertExists()
        assertTrue(trasUnMinuto { cuadros() }, "solo, la caja sí se bloquea")
        assertFalse(trasUnMinuto { aceptar.performMouseInput { scroll(120f) }; cuadros() }, "el mouse")
        aceptar.performClick()
        cuadros()
        assertEquals(fin, hasta)
        aceptar.assertDoesNotExist()
    }

    /** Sale solo y no detiene el reloj (`dejaBloquear`): leer una comanda larga, sí (Codex r2 #1). */
    @Test fun `el aviso de una comanda que no salio`() = usarla {
        AvoqadoWarningToast("No salió la comanda", {}, subtitle = "Toca aquí", primaryLabel = "Volver a imprimir", onPrimary = {}, dejaBloquear = true)
    }

    @Test fun `un menu`() = usarla { Box { AvoqadoDropdownMenu(true, {}) { DropdownMenuItem({ Text("Toca aquí") }, {}) } } }

    @Test fun `la hoja de acciones de la agenda`() = usarla { ActionSheetCenter(listOf(ActionSheetItem("Toca aquí", onClick = {})), {}) }

    @Test fun `Reprogramar cita`() = usarla {
        val inicio = ZonedDateTime.parse("2026-12-26T10:00:00-06:00[America/Mexico_City]")
        val cita = Reservation(id = "r1", venueId = "venue-a", confirmationCode = "C1", cancelSecret = "s", status = ReservationStatus.CONFIRMED,
            channel = ReservationChannel.DASHBOARD, startsAt = "2026-12-26T16:00:00Z", endsAt = "2026-12-26T17:00:00Z", duration = 60,
            guestName = "Toca aquí", createdAt = "2026-12-26T15:00:00Z", updatedAt = "2026-12-26T15:00:00Z")
        RescheduleConfirmSheet(cita, "cita", inicio, inicio.plusHours(1), inicio.zone, isSubmitting = false, onConfirm = { _, _ -> }, onDismiss = {})
    }
}
