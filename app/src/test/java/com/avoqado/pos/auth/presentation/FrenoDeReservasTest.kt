package com.avoqado.pos.auth.presentation

import com.avoqado.pos.bloqueo.EstadoDelCandado
import com.avoqado.pos.bloqueo.aceptaPin
import com.avoqado.pos.reservations.data.ReservationActionsRetrier.Salida
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:ea4f509b:D6 (founder, 7-dic: «Subir primero y luego salir») · Lo que dice la salida cuando lo de reservas no pudo subir: de
 * qué son los cambios (en «Ventas › Pendientes» no salen) y que «Reintentar» los sube.
 */
class FrenoDeReservasTest {

    @Test fun `P1 sin red con un cambio de reservas`() {
        assertEquals(
            "Sin conexión: hay 1 cambio de reservas por subir. Se sube solo al volver el internet; toca «Reintentar» para subirlo y cerrar sesión.",
            textoDelFrenoDeReservas(total = 1, deReservas = 1, como = Salida.SIN_RED, antesDe = "cerrar sesión"),
        )
    }

    @Test fun `P1 sin red con varios y con otras operaciones`() {
        assertEquals(
            "Sin conexión: hay 4 cambios por subir (2 de reservas). Se suben solos al volver el internet; toca «Reintentar» para subirlos y cambiar de establecimiento.",
            textoDelFrenoDeReservas(total = 4, deReservas = 2, como = Salida.SIN_RED, antesDe = "cambiar de establecimiento"),
        )
    }

    @Test fun `P2 con red pero el SERVIDOR no lo acepto todavia`() {
        assertEquals(
            "No se pudo subir: hay 1 cambio de reservas por subir y el servidor no lo aceptó todavía. Toca «Reintentar» en un momento para subirlo y cerrar sesión.",
            textoDelFrenoDeReservas(total = 1, deReservas = 1, como = Salida.TERMINO, antesDe = "cerrar sesión"),
        )
    }

    @Test fun `P1 con la peticion todavia en camino no dice Sin conexion`() {
        // Codex r4 #8.
        assertEquals(
            "Todavía se están subiendo: hay 2 cambios de reservas por subir. Toca «Reintentar» en un momento para subirlos y cerrar sesión.",
            textoDelFrenoDeReservas(total = 2, deReservas = 2, como = Salida.SUBIENDO, antesDe = "cerrar sesión"),
        )
    }

    @Test fun `P1 mientras sube lo de reservas el candado no acepta PIN`() {
        // Codex r4 #7: otra persona entraba con su PIN a media subida y lo de reservas salía con su sesión.
        assertTrue(aceptaPin(EstadoDelCandado(), ocupado = false))
        assertFalse(aceptaPin(EstadoDelCandado(), ocupado = true))
        assertFalse(aceptaPin(EstadoDelCandado(enviando = true), ocupado = false))
    }
}
