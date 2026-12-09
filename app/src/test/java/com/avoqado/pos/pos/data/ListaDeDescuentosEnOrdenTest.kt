package com.avoqado.pos.pos.data

import com.avoqado.pos.pos.data.model.Discount
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:3f9045b4:D2 (Codex r3 y r4): cada consulta de la lista se publica sólo si ninguna más nueva ya publicó. Una vieja que llega
 * tarde no pisa la lista, y una nueva que se cancela o falla no tira la buena que ya llegó.
 */
class ListaDeDescuentosEnOrdenTest {
    private val repo = DiscountsRepository(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
    private fun lista(id: String) = listOf(Discount(id = id, name = id, value = 5.0))

    @Test fun `la vieja que llega tarde no pisa a la nueva`() {
        val vieja = repo.siguienteNumero()
        val nueva = repo.siguienteNumero()
        assertTrue(repo.publicar(nueva, lista("nueva")))
        assertFalse(repo.publicar(vieja, lista("vieja")))
        assertEquals("nueva", repo.discounts.value.single().id)
    }

    @Test fun `una nueva que se cancela no tira la buena que ya llego`() {
        val buena = repo.siguienteNumero()
        repo.siguienteNumero() // la de la ficha del producto, cancelada: nunca publica
        assertTrue(repo.publicar(buena, lista("buena")))
        assertEquals("buena", repo.discounts.value.single().id)
    }

    @Test fun `al cambiar de negocio lo que venia en camino ya no se publica`() {
        val enCamino = repo.siguienteNumero()
        repo.clearCache()
        assertFalse(repo.publicar(enCamino, lista("otro negocio")))
        assertTrue(repo.discounts.value.isEmpty())
    }
}
