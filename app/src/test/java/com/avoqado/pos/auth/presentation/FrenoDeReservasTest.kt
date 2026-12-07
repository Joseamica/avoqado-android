package com.avoqado.pos.auth.presentation

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:ea4f509b:D6 (founder, 7-dic: «Subir primero y luego salir») · Lo que dice la salida cuando lo de reservas no pudo subir: de
 * qué son los cambios (en «Ventas › Pendientes» no salen) y que «Reintentar» los sube.
 */
class FrenoDeReservasTest {

    @Test fun `P1 sin red con un cambio de reservas`() {
        assertEquals(
            "Sin conexión: hay 1 cambio de reservas por subir. Se sube solo al volver el internet; toca «Reintentar» para subirlo y cerrar sesión.",
            textoDelFrenoDeReservas(total = 1, deReservas = 1, sinRed = true, antesDe = "cerrar sesión"),
        )
    }

    @Test fun `P1 sin red con varios y con otras operaciones`() {
        assertEquals(
            "Sin conexión: hay 4 cambios por subir (2 de reservas). Se suben solos al volver el internet; toca «Reintentar» para subirlos y cambiar de establecimiento.",
            textoDelFrenoDeReservas(total = 4, deReservas = 2, sinRed = true, antesDe = "cambiar de establecimiento"),
        )
    }

    @Test fun `P2 con red pero el SERVIDOR no lo acepto todavia`() {
        assertEquals(
            "No se pudo subir: hay 1 cambio de reservas por subir y el servidor no lo aceptó todavía. Toca «Reintentar» en un momento para subirlo y cerrar sesión.",
            textoDelFrenoDeReservas(total = 1, deReservas = 1, sinRed = false, antesDe = "cerrar sesión"),
        )
    }
}
