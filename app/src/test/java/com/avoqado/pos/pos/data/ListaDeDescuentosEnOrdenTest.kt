package com.avoqado.pos.pos.data

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.pos.data.model.Discount
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:3f9045b4:D2 (Codex r3 a r5): una respuesta del SERVIDOR se publica si es de la sucursal actual y ninguna más nueva ya publicó;
 * la copia del disco nunca le gana a una respuesta real; al cambiar de sucursal lo de la anterior no entra.
 */
class ListaDeDescuentosEnOrdenTest {
    private var sucursal = "A"
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } answers { sucursal } }
    private val repo = DiscountsRepository(storage, mockk(relaxed = true), mockk(relaxed = true))
    private fun lista(id: String) = listOf(Discount(id = id, name = id, value = 5.0))

    @Test fun `la vieja que llega tarde no pisa a la nueva`() {
        val vieja = repo.siguienteNumero()
        val nueva = repo.siguienteNumero()
        assertTrue(repo.publicar(nueva, "A", lista("nueva")))
        assertFalse(repo.publicar(vieja, "A", lista("vieja")))
        assertEquals("nueva", repo.discounts.value.single().id)
    }

    @Test fun `una nueva que se cancela no tira la buena que ya llego`() {
        val buena = repo.siguienteNumero()
        repo.siguienteNumero() // la de la ficha del producto, cancelada: nunca publica
        assertTrue(repo.publicar(buena, "A", lista("buena")))
        assertEquals("buena", repo.discounts.value.single().id)
    }

    @Test fun `la copia guardada nunca le gana a una respuesta del servidor`() {
        val delServidor = repo.siguienteNumero()
        repo.siguienteNumero() // otra consulta falla y lee el disco
        assertTrue(repo.publicar(delServidor, "A", lista("actual")))
        assertFalse(repo.publicarCopiaGuardada("A", lista("guardada")))
        assertEquals("actual", repo.discounts.value.single().id)
    }

    @Test fun `sin nada del servidor la copia guardada llena la lista y una respuesta despues la reemplaza`() {
        val n = repo.siguienteNumero()
        assertTrue(repo.publicarCopiaGuardada("A", lista("guardada")))
        assertTrue(repo.publicar(n, "A", lista("actual")))
        assertEquals("actual", repo.discounts.value.single().id)
    }

    @Test fun `al cambiar de sucursal lo de la anterior no entra y lo de la nueva si`() {
        val deA = repo.siguienteNumero()
        val deB = repo.siguienteNumero()
        sucursal = "B"
        repo.clearCache()
        assertFalse(repo.publicar(deA, "A", lista("de A")))
        assertTrue(repo.publicar(deB, "B", lista("de B")))
        assertEquals("de B", repo.discounts.value.single().id)
    }

    @Test fun `al salir de A con lista vacia del servidor, B sin red si usa su copia guardada`() {
        assertTrue(repo.publicar(repo.siguienteNumero(), "A", emptyList()))
        repo.clearCache()
        sucursal = "B"
        assertTrue(repo.publicarCopiaGuardada("B", lista("guardada de B")))
    }

    @Test fun `A, B y de vuelta a A, la respuesta vieja de A no entra si ya publico B`() {
        val viejaDeA = repo.siguienteNumero()
        sucursal = "B"
        repo.clearCache()
        assertTrue(repo.publicar(repo.siguienteNumero(), "B", lista("de B")))
        sucursal = "A"
        repo.clearCache()
        assertFalse(repo.publicar(viejaDeA, "A", lista("vieja de A")))
    }

    @Test fun `hz9520ac8a D4 la lista de la caja nunca trae un premio de referidos, aunque venga de una copia vieja`() {
        assertTrue(Discount(id = "promo", name = "promo", value = 5.0).esDeLaListaGeneral)
        assertFalse(Discount(id = "p", name = "p", value = 5.0, source = "REFERRAL_TIER").esDeLaListaGeneral)
        assertFalse(Discount(id = "apagado", name = "a", value = 5.0, active = false).esDeLaListaGeneral)
    }
}

