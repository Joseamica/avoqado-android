package com.avoqado.pos.escritorio

import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.sync.SyncOutbox
import kotlin.test.Test
import kotlin.test.assertEquals

/** El banco deja apagada la cola de su prueba: si no, le truena a otra cuando vuelve la red y su carpeta ya no existe. */
class BancoDeEscritorioTest {
    @Test fun `al soltar el banco, la cola de esa prueba queda apagada`() {
        val banco = BancoDeEscritorio("avoqado-banco")
        banco.preparar()
        val cola = Escritorio.inyector.getInstance(SyncOutbox::class.java)
        val prendida = SyncOutbox::class.java.getDeclaredField("started").apply { isAccessible = true }
        cola.start("venue-a")
        assertEquals(true, prendida.get(cola))
        banco.soltar()
        assertEquals(false, prendida.get(cola))
    }
}
