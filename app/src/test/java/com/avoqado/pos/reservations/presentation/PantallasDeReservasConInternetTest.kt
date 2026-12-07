package com.avoqado.pos.reservations.presentation

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * hz:ea4f509b:D6 · dirección A, Codex A1. Aquí no hay `createComposeRule`: el cableado de las pantallas se revisa en la fuente,
 * como en RebajaFijaTest.
 */
class PantallasDeReservasConInternetTest {

    private fun fuente(ruta: String) = File("src/main/java/com/avoqado/pos/$ruta").readText()

    /** #7: otra recepción ya la canceló («Ya estaba así»): la hoja se cierra y su botón no queda vivo sin hacer nada. */
    @Test
    fun `la hoja de cancelar se cierra cuando la reserva ya no se puede cancelar`() {
        val hoja = fuente("reservations/presentation/detail/CancelReservationSheet.kt")
        assertTrue(hoja.contains("ReservationStateMachine.canExecute(it.status, ReservationAction.CANCEL)"))
        assertTrue(hoja.contains("LaunchedEffect(yaNoSePuede) { if (yaNoSePuede) onDismiss() }"))
        assertTrue(hoja.contains("enabled = state.pendingAction == null && !yaNoSePuede"))
    }

    /** #8: sin saber si se creó, cerrar el aviso cierra el formulario: un segundo «Crear» a ciegas haría otro folio. */
    @Test
    fun `sin saber si se creo, cerrar el aviso cierra el formulario`() {
        val crear = fuente("reservations/presentation/create/CreateReservationScreen.kt")
        val cerrar = crear.substringAfter("val cerrarAviso: () -> Unit = {").substringBefore("\n    }\n")
        assertTrue("cerrar el aviso de «No sabemos si se creó» cierra el formulario", cerrar.contains("onClose()"))
        assertTrue(crear.contains("onDismiss = cerrarAviso"))
        assertTrue(crear.contains("PrimaryButton(text = \"Entendido\", onClick = cerrarAviso)"))
    }

    /** #6: el alta vieja dice para quién y a qué hora era, para buscarla en la agenda. */
    @Test
    fun `operaciones por revisar ensenan para quien y a que hora era el alta vieja`() {
        val hoja = fuente("sync/presentation/QuarantineSheet.kt")
        assertTrue(hoja.contains("viewModel.reservationRequestLine(entry)"))
    }
}
