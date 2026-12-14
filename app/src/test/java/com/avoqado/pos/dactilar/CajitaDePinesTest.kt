package com.avoqado.pos.dactilar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** La cajita de PINs de la caja (hz:45c542ef:D1): sólo el PIN de quien confirmó su dedo, por revisión de su huella. */
class CajitaDePinesTest {
    private val almacen = AlmacenEnMemoria()
    private val cajita = CajitaDePines(almacen)
    private val venue = "venue-1"

    private fun huella(staffVenueId: String = "sv-1", staffId: String = "st-1", revision: String = "rev-1") =
        HuellaDeLaSucursal(staffVenueId, staffId, "Cajera de prueba", "CASHIER", revision, ParametrosDactilares.FORMATO, listOf("AQ=="))

    @Test fun `pinDe con otra revision da null`() {
        cajita.guardarSiEsSuyo(venue, huella(revision = "rev-1"), "1234", QuienEntro.StaffVenue("sv-1"), almacen.epoca())

        assertEquals("1234", cajita.pinDe(venue, "sv-1", "rev-1"))
        assertNull("la huella se volvió a registrar: el PIN guardado ya no vale", cajita.pinDe(venue, "sv-1", "rev-2"))
        assertNull(cajita.pinDe(venue, "sv-otro", "rev-1"))
        assertNull(cajita.pinDe("venue-2", "sv-1", "rev-1"))
    }

    @Test fun `guardarSiEsSuyo guarda si es la misma persona y no si es otra o NoSe`() {
        val e = almacen.epoca()

        cajita.guardarSiEsSuyo(venue, huella(staffId = "st-1"), "1111", QuienEntro.Staff("st-1"), e)
        cajita.guardarSiEsSuyo(venue, huella("sv-2", "st-2"), "2222", QuienEntro.StaffVenue("sv-2"), e)
        cajita.guardarSiEsSuyo(venue, huella("sv-3", "st-3"), "3333", QuienEntro.Staff("st-otra"), e)
        cajita.guardarSiEsSuyo(venue, huella("sv-4", "st-4"), "4444", QuienEntro.StaffVenue("sv-otra"), e)
        cajita.guardarSiEsSuyo(venue, huella("sv-5", "st-5"), "5555", QuienEntro.NoSe, e)

        assertEquals("1111", cajita.pinDe(venue, "sv-1", "rev-1"))
        assertEquals("2222", cajita.pinDe(venue, "sv-2", "rev-1"))
        assertNull(cajita.pinDe(venue, "sv-3", "rev-1"))
        assertNull(cajita.pinDe(venue, "sv-4", "rev-1"))
        assertNull(cajita.pinDe(venue, "sv-5", "rev-1"))
    }

    @Test fun `guardarSiEsSuyo con otra epoca no escribe`() {
        val e = almacen.epoca()
        almacen.vaciar()

        cajita.guardarSiEsSuyo(venue, huella(), "1234", QuienEntro.Staff("st-1"), e)

        assertNull(cajita.pinDe(venue, "sv-1", "rev-1"))
        assertEquals("no quedó nada en el disco", emptyMap<String, String>(), almacen.datos)
    }

    @Test fun `guardar el PIN otra vez de la misma persona lo reemplaza, y la revision nueva manda`() {
        val e = almacen.epoca()
        cajita.guardarSiEsSuyo(venue, huella(revision = "rev-1"), "1111", QuienEntro.Staff("st-1"), e)
        cajita.guardarSiEsSuyo(venue, huella(revision = "rev-2"), "2222", QuienEntro.Staff("st-1"), e)

        assertNull(cajita.pinDe(venue, "sv-1", "rev-1"))
        assertEquals("2222", cajita.pinDe(venue, "sv-1", "rev-2"))
    }

    @Test fun `un PIN vacio no se guarda`() {
        cajita.guardarSiEsSuyo(venue, huella(), "", QuienEntro.Staff("st-1"), almacen.epoca())

        assertNull(cajita.pinDe(venue, "sv-1", "rev-1"))
    }

    @Test fun `quitar sólo quita esa revision, no la nueva`() {
        val e = almacen.epoca()
        cajita.guardarSiEsSuyo(venue, huella(revision = "rev-2"), "2222", QuienEntro.Staff("st-1"), e)

        cajita.quitar(venue, "sv-1", "rev-1")   // un rechazo tardío de la huella vieja
        assertEquals("2222", cajita.pinDe(venue, "sv-1", "rev-2"))

        cajita.quitar(venue, "sv-1", "rev-2")
        assertNull(cajita.pinDe(venue, "sv-1", "rev-2"))
    }

    @Test fun `quitar no toca a las demas personas`() {
        val e = almacen.epoca()
        cajita.guardarSiEsSuyo(venue, huella("sv-1", "st-1"), "1111", QuienEntro.Staff("st-1"), e)
        cajita.guardarSiEsSuyo(venue, huella("sv-2", "st-2"), "2222", QuienEntro.Staff("st-2"), e)

        cajita.quitar(venue, "sv-1", "rev-1")

        assertNull(cajita.pinDe(venue, "sv-1", "rev-1"))
        assertEquals("2222", cajita.pinDe(venue, "sv-2", "rev-1"))
    }

    @Test fun `podar borra lo que no esta o tiene otra revision`() {
        val e = almacen.epoca()
        cajita.guardarSiEsSuyo(venue, huella("sv-1", "st-1", "rev-1"), "1111", QuienEntro.Staff("st-1"), e)
        cajita.guardarSiEsSuyo(venue, huella("sv-2", "st-2", "rev-1"), "2222", QuienEntro.Staff("st-2"), e)
        cajita.guardarSiEsSuyo(venue, huella("sv-3", "st-3", "rev-1"), "3333", QuienEntro.Staff("st-3"), e)

        cajita.podar(venue, mapOf("sv-1" to "rev-1", "sv-2" to "rev-9"))   // sv-3 ya no está; sv-2 cambió de revisión

        assertEquals("1111", cajita.pinDe(venue, "sv-1", "rev-1"))
        assertNull(cajita.pinDe(venue, "sv-2", "rev-1"))
        assertNull(cajita.pinDe(venue, "sv-3", "rev-1"))
    }

    @Test fun `podar sin cambios no escribe, y podar todo deja la llave borrada`() {
        val e = almacen.epoca()
        cajita.guardarSiEsSuyo(venue, huella(), "1234", QuienEntro.Staff("st-1"), e)
        val escrituras = almacen.escrituras

        cajita.podar(venue, mapOf("sv-1" to "rev-1"))
        assertEquals(escrituras, almacen.escrituras)

        cajita.podar(venue, emptyMap())
        assertNull(almacen.leer(LlavesDactilares.pines(venue)))
    }

    @Test fun `vaciar el almacen vacia la cajita`() {
        cajita.guardarSiEsSuyo(venue, huella(), "1234", QuienEntro.Staff("st-1"), almacen.epoca())

        almacen.vaciar()

        assertNull(cajita.pinDe(venue, "sv-1", "rev-1"))
    }

    @Test fun `la cajita sobrevive a cerrar y abrir la app`() {
        cajita.guardarSiEsSuyo(venue, huella(), "1234", QuienEntro.Staff("st-1"), almacen.epoca())

        assertEquals("1234", CajitaDePines(almacen).pinDe(venue, "sv-1", "rev-1"))
    }

    @Test fun `con el almacen que no guarda no lanza ni deja un PIN a medias`() {
        almacen.guarda = false

        cajita.guardarSiEsSuyo(venue, huella(), "1234", QuienEntro.Staff("st-1"), almacen.epoca())
        cajita.quitar(venue, "sv-1", "rev-1")
        cajita.podar(venue, emptyMap())

        almacen.guarda = true
        assertNull(cajita.pinDe(venue, "sv-1", "rev-1"))
    }

    @Test fun `lo ilegible en el almacen es una cajita vacia, no una excepcion, y se puede volver a llenar`() {
        almacen.datos[LlavesDactilares.pines(venue)] = "esto no es json {"

        assertNull(cajita.pinDe(venue, "sv-1", "rev-1"))
        cajita.quitar(venue, "sv-1", "rev-1")
        cajita.podar(venue, emptyMap())
        cajita.guardarSiEsSuyo(venue, huella(), "1234", QuienEntro.Staff("st-1"), almacen.epoca())

        assertEquals("1234", cajita.pinDe(venue, "sv-1", "rev-1"))
    }

    @Test fun `un almacen que lanza no lanza hacia los teclados`() {
        val roto = object : AlmacenDactilar {
            override fun leer(llave: String): String? = error("DPAPI no puede leer")
            override fun escribir(llave: String, valor: String?): Boolean = error("DPAPI no puede escribir")
            override fun epoca(): Long = error("DPAPI no puede leer")
            override fun vaciar() = error("DPAPI no puede escribir")
        }
        val c = CajitaDePines(roto)

        assertNull(c.pinDe(venue, "sv-1", "rev-1"))
        c.guardarSiEsSuyo(venue, huella(), "1234", QuienEntro.Staff("st-1"), 0L)
        c.quitar(venue, "sv-1", "rev-1")
        c.podar(venue, emptyMap())
    }
}
