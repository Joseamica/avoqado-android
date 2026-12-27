package com.avoqado.pos.reservations.presentation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * hz:ea4f509b:D6 · dirección B, Codex A2. Aquí no hay `createComposeRule`: el cableado de las pantallas se revisa en la fuente,
 * como en RebajaFijaTest.
 */
class PantallasDeReservasConInternetTest {

    private fun fuente(ruta: String) = File("src/main/java/com/avoqado/pos/$ruta").readText()

    /** A2 #3 y #4: la hoja de cancelar ya no se cierra sola (se llevaba el aviso); su botón sigue al estado real. */
    @Test
    fun `la hoja de cancelar no se cierra sola y su boton sigue al estado real`() {
        val hoja = fuente("reservations/presentation/detail/CancelReservationSheet.kt")
        assertFalse(hoja.contains("LaunchedEffect(yaNoSePuede)"))
        assertTrue(hoja.contains("ReservationStateMachine.canExecute(it.status, ReservationAction.CANCEL)"))
        assertTrue(hoja.contains("enabled = state.pendingAction == null && !yaNoSePuede"))
    }

    /** A2 #5: cerrar el aviso de «no sabemos si se creó» deja el formulario con todo lo escrito (el segundo «Crear» lleva la misma llave). */
    @Test
    fun `sin saber si se creo, cerrar el aviso conserva el formulario`() {
        val crear = fuente("reservations/presentation/create/CreateReservationScreen.kt")
        assertFalse(crear.contains("val cerrarAviso"))
        val dialogo = crear.substringAfter("aviso?.let { (titulo, texto) ->").substringBefore("\n    }\n")
        assertFalse("cerrar el aviso no cierra el formulario", dialogo.contains("onClose()"))
        assertTrue(dialogo.contains("onDismiss = leido"))
        assertFalse(crear.substringAfter("val leido = {").substringBefore("\n    }\n").contains("onClose()"))
        // Y mientras no se lea, nada cambia de pestaña (hz:dfe25992:D27).
        assertTrue(crear.contains("PantallaDelPos.guardandoAlta.value = noSeSale"))
    }

    /** A2 #4: «Reprogramar cita» se apaga cuando la reserva ya no se puede reagendar. */
    @Test
    fun `reprogramar se apaga cuando la reserva ya no se puede reagendar`() {
        val confirmar = fuente("reservations/presentation/detail/RescheduleConfirmSheet.kt")
        assertTrue(confirmar.contains("enabled = !isSubmitting && sePuede"))
        val ficha = fuente("reservations/presentation/detail/RescheduleSheet.kt")
        assertTrue(ficha.contains("sePuede = ReservationStateMachine.canExecute(reservation.status, ReservationAction.RESCHEDULE)"))
        val calendario = fuente("reservations/presentation/calendar/CalendarTabHost.kt")
        assertTrue(calendario.contains("sePuede = ReservationStateMachine.canExecute(reservation.status, ReservationAction.RESCHEDULE)"))
    }

    /** A2 #6: arrastrar en el calendario y fallar deja abierta la confirmación con su canal y su mensaje, y el aviso adentro. */
    @Test
    fun `el calendario conserva la confirmacion de reagendar si falla`() {
        val calendario = fuente("reservations/presentation/calendar/CalendarTabHost.kt")
        val alTerminar = calendario.substringAfter(") { success, error ->").substringBefore("onDismiss =")
        assertTrue("sólo el éxito cierra la confirmación", alTerminar.contains("if (success) {\n                        pendingReschedule = null"))
        assertTrue(calendario.contains("aviso = rescheduleAviso"))
        assertTrue(calendario.contains("avisoSinRed = rescheduleAvisoSinRed"))
        // hz:4088e050:D6: salvo si ya la habían movido: se cierra, se dice y el calendario enseña la de hoy.
        assertTrue(alTerminar.contains("error is ReservationRepository.YaLaMovieronException"))
    }

    /** #6 de A1: el alta vieja dice para quién y a qué hora era; Codex A3 #11: el nombre se pinta cuando llega (se LEE ahí). */
    @Test
    fun `operaciones por revisar ensenan para quien y a que hora era el alta vieja`() {
        val hoja = fuente("sync/presentation/QuarantineSheet.kt")
        assertTrue(hoja.contains("viewModel.reservationRequestLine(entry, nombresDeClientas)"))
        assertTrue(hoja.contains("val nombresDeClientas by viewModel.nombresDeClientes.collectAsState()"))
    }

    /** Codex A3 #6: mientras dice «Guardando…», ni la X ni el «atrás» cierran el formulario (cerrarlo y recapturar daba dos folios). */
    @Test
    fun `crear no se cierra mientras guarda`() {
        val crear = fuente("reservations/presentation/create/CreateReservationScreen.kt")
        assertTrue(crear.contains("navEnabled = !isSubmitting"))
        // Con un resultado sin leer tampoco sale otro: «Entendido» borraría el del segundo (hz:dfe25992:D27, r12).
        assertTrue(crear.contains("primaryActionEnabled = canSubmit && !isSubmitting && result == null && editLoaded"))
        assertTrue(crear.contains("BackHandler(enabled = isSubmitting) {}"))
    }

    /** Codex A5 #7: mientras dice «Guardando…» todo el formulario va apagado (la relectura de la duda lo reemplaza entero). */
    @Test
    fun `crear y editar apagan todo el formulario mientras guarda`() {
        val crear = fuente("reservations/presentation/create/CreateReservationScreen.kt")
        val renglones = crear.split(Regex("""\n\s+PickerRow\(\n""")).drop(1).map { it.substringBefore("onClick =") }
        assertTrue("los cuatro renglones: Cliente, Servicio, Fecha y hora, Detalles", renglones.size == 4)
        renglones.forEach { assertTrue("renglón sin apagar mientras guarda: $it", it.contains("!isSubmitting")) }
    }

    /** Codex A3 #9: si el calendario no sabe si se guardó, la confirmación sigue a la reserva releída («Llegó» apaga el botón). */
    @Test
    fun `el calendario usa la reserva releida para su confirmacion`() {
        val calendario = fuente("reservations/presentation/calendar/CalendarTabHost.kt")
        assertTrue(calendario.contains("(error as? ReservationRepository.AvisoConReserva)?.current?.let { releida ->"))
    }

    /** hz:ea4f509b:D6, opción A (8-dic): la comanda de la llegada sale una vez, como en producción; la ficha no la reimprime. */
    @Test
    fun `la ficha no ofrece Reimprimir comanda`() {
        val ficha = fuente("reservations/presentation/detail/ReservationDetailScreen.kt")
        assertFalse(ficha.contains("reimprimirComanda"))
        assertFalse(ficha.contains("Reimprimir comanda"))
    }

    /** hz:d4b40380:D7: el motivo se guardaba y nadie lo pintaba. Las dos vistas ponen el aviso en lugar de la cuadrícula. */
    @Test
    fun `el calendario pinta por que esta vacio, en Dia y en Semana`() {
        listOf("CalendarDayView", "CalendarWeekView").forEach { vista ->
            val fuente = fuente("reservations/presentation/calendar/$vista.kt")
            assertTrue(vista, fuente.contains("if (sinLeer != null) {"))
            assertTrue(vista, fuente.contains("CalendarioSinLeer(sinLeer, cargando = state.isLoading, onReintentar = onReintentar)"))
        }
        val pantalla = fuente("reservations/presentation/calendar/CalendarTabHost.kt")
        assertTrue("el botón es un toque: su PIN de gerente sí sale", pantalla.split("onReintentar = { viewModel.refresh() }").size == 4)
        assertTrue(pantalla.contains("takeIf { state.faltanSoloClases }"))
        assertTrue("sólo con la pantalla a la vista", pantalla.contains("repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.mantenerAlDia() }"))
        assertFalse("sin otro pedido al volver a la pestaña", pantalla.contains("ON_RESUME"))
        // hz:d4b40380:D10: con red, una línea con «Actualizar»; sin red, la hora va en la franja «Sin conexión» que ya estaba.
        assertTrue(pantalla.contains("state.sinActualizarDesde?.takeIf { isOnline }?.let {"))
        assertTrue(pantalla.contains("state.leidoDesde?.let {"))
    }

    @Test
    fun `los textos del calendario sin leer nunca dicen que no hay citas`() {
        com.avoqado.pos.reservations.presentation.calendar.FalloDelCalendario.entries.forEach {
            val t = com.avoqado.pos.reservations.presentation.calendar.textosDelCalendarioSinLeer(it)
            assertFalse(t.titulo, "${t.titulo} ${t.texto}".contains(Regex("no hay|sin citas|vac[ií]o", RegexOption.IGNORE_CASE)))
        }
    }
}
