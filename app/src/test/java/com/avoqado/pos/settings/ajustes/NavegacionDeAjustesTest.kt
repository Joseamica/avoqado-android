package com.avoqado.pos.settings.ajustes

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import com.avoqado.pos.settings.domain.GrupoDelPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val S = Nivel.Secciones
private val H = SeccionDeAjustes.HARDWARE

private fun pagina(id: String, seccion: SeccionDeAjustes = H) = EntradaDeAjuste(
    id = id, seccion = seccion, titulo = id, descripcion = "",
    icono = Icons.Filled.Info, destino = DestinoDeAjuste.Pagina(contenido = {}),
)

private fun liga(id: String, url: String = "https://x", seccion: SeccionDeAjustes = H) = EntradaDeAjuste(
    id = id, seccion = seccion, titulo = id, descripcion = "",
    icono = Icons.Filled.Info, destino = DestinoDeAjuste.Panel(url),
)

class NavegacionDeAjustesTest {

    @Test
    fun `ancha en la raiz elige la primera seccion`() =
        assertEquals(
            Distribucion(
                Columna.ListaDeSecciones(SeccionDeAjustes.COBRO),
                Columna.RenglonesDe(SeccionDeAjustes.COBRO, null),
            ),
            distribucion(listOf(S), ancha = true, primera = SeccionDeAjustes.COBRO),
        )

    @Test
    fun `ancha dentro de una seccion la marca en la izquierda`() =
        assertEquals(
            Distribucion(Columna.ListaDeSecciones(H), Columna.RenglonesDe(H, null)),
            distribucion(listOf(S, Nivel.Seccion(H)), true, SeccionDeAjustes.COBRO),
        )

    @Test
    fun `ancha dentro de una pagina muestra a sus vecinos`() =
        assertEquals(
            Distribucion(Columna.RenglonesDe(H, "impresoras"), Columna.Pagina("impresoras")),
            distribucion(listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras")), true, SeccionDeAjustes.COBRO),
        )

    @Test
    fun `estrecha muestra solo el ultimo nivel`() {
        assertEquals(
            Distribucion(null, Columna.ListaDeSecciones(null)),
            distribucion(listOf(S), false, SeccionDeAjustes.COBRO),
        )
        assertEquals(
            Distribucion(null, Columna.RenglonesDe(H, null)),
            distribucion(listOf(S, Nivel.Seccion(H)), false, SeccionDeAjustes.COBRO),
        )
        assertEquals(
            Distribucion(null, Columna.Pagina("impresoras")),
            distribucion(listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras")), false, SeccionDeAjustes.COBRO),
        )
    }

    @Test
    fun `la misma pila se dibuja en ancha y estrecha sin perder el ultimo nivel`() {
        val pilas = listOf(
            listOf(S, Nivel.Seccion(H)),
            listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras")),
        )
        for (pila in pilas) {
            assertEquals(
                distribucion(pila, ancha = true, primera = SeccionDeAjustes.COBRO).derecha,
                distribucion(pila, ancha = false, primera = SeccionDeAjustes.COBRO).derecha,
            )
        }
        assertEquals(Columna.ListaDeSecciones(null), distribucion(listOf(S), false, SeccionDeAjustes.COBRO).derecha)
    }

    @Test
    fun `regresar sube un nivel y desde la raiz sale`() {
        assertEquals(
            listOf(S, Nivel.Seccion(H)),
            listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras")).regresar(),
        )
        assertEquals(listOf(S), listOf(S, Nivel.Seccion(H)).regresar())
        assertNull(listOf(S).regresar())
    }

    @Test
    fun `irAHermana cambia la pagina`() =
        assertEquals(
            listOf(S, Nivel.Seccion(H), Nivel.Pagina("pantalla-del-cliente")),
            listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras")).irAHermana("pantalla-del-cliente"),
        )

    @Test
    fun `pilaHacia arma el camino completo`() =
        assertEquals(
            listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras")),
            pilaHacia(pagina("impresoras")),
        )

    @Test
    fun `anchaPara usa 840 dp`() {
        assertTrue(anchaPara(840))
        assertFalse(anchaPara(839))
    }

    @Test
    fun `renglonesDe pone lo de la tablet antes que las ligas`() {
        val a = liga("a")
        val b = pagina("b")
        val c = liga("c")
        assertEquals(listOf(b, a, c), renglonesDe(listOf(a, b, c), H))
    }

    @Test
    fun `renglonesDe solo trae la seccion pedida`() {
        val cobro = pagina("cobro", SeccionDeAjustes.COBRO)
        val hw = pagina("hw")
        assertEquals(listOf(hw), renglonesDe(listOf(cobro, hw), H))
    }

    @Test
    fun `seccionesVisibles respeta el orden y omite las vacias`() =
        assertEquals(
            listOf(SeccionDeAjustes.COBRO, SeccionDeAjustes.PLAN),
            seccionesVisibles(
                listOf(pagina("plan", SeccionDeAjustes.PLAN), pagina("cobro", SeccionDeAjustes.COBRO)),
            ),
        )

    @Test
    fun `SeccionDeAjustes de traduce cada grupo del panel`() {
        assertEquals(SeccionDeAjustes.HARDWARE, SeccionDeAjustes.de(GrupoDelPanel.OPERACION))
        assertEquals(SeccionDeAjustes.NEGOCIO, SeccionDeAjustes.de(GrupoDelPanel.NEGOCIO))
        assertEquals(SeccionDeAjustes.COBRO, SeccionDeAjustes.de(GrupoDelPanel.COBRO))
        assertEquals(SeccionDeAjustes.CATALOGO, SeccionDeAjustes.de(GrupoDelPanel.CATALOGO))
        assertEquals(SeccionDeAjustes.PERSONAL, SeccionDeAjustes.de(GrupoDelPanel.PERSONAL))
        assertEquals(SeccionDeAjustes.PLAN, SeccionDeAjustes.de(GrupoDelPanel.PLAN))
        assertEquals("Hardware y aparatos", SeccionDeAjustes.HARDWARE.titulo)
    }

    @Test
    fun `accionAlTocar una liga abre el enlace desde cualquier lugar`() {
        val pila = listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras"))
        val l = liga("web", "https://x")
        assertEquals(AccionDeAjuste.AbrirEnlace("https://x"), accionAlTocar(l, pila, deVecinos = true))
        assertEquals(AccionDeAjuste.AbrirEnlace("https://x"), accionAlTocar(l, pila, deVecinos = false))
    }

    @Test
    fun `accionAlTocar una entrada no disponible no hace nada`() {
        val pila = listOf(S, Nivel.Seccion(H))
        assertEquals(
            AccionDeAjuste.Nada,
            accionAlTocar(pagina("p").copy(razonNoDisponible = "Requiere plan Pro"), pila, deVecinos = false),
        )
        assertEquals(
            AccionDeAjuste.Nada,
            accionAlTocar(liga("l").copy(razonNoDisponible = "Requiere plan Pro"), pila, deVecinos = true),
        )
    }

    @Test
    fun `accionAlTocar una pagina desde vecinos cambia a la hermana`() {
        val pila = listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras"))
        assertEquals(
            AccionDeAjuste.Navegar(listOf(S, Nivel.Seccion(H), Nivel.Pagina("pantalla-del-cliente"))),
            accionAlTocar(pagina("pantalla-del-cliente"), pila, deVecinos = true),
        )
    }

    @Test
    fun `accionAlTocar una pagina fuera de vecinos arma el camino completo`() =
        assertEquals(
            AccionDeAjuste.Navegar(listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras"))),
            accionAlTocar(pagina("impresoras"), listOf(S), deVecinos = false),
        )

    @Test
    fun `combinar quita la liga que una pagina reemplaza`() {
        val base = listOf(liga("panel:A"), liga("panel:B"))
        val x = pagina("X").copy(reemplaza = "panel:A")
        assertEquals(listOf("panel:B", "X"), combinar(base, listOf(x)).map { it.id })
    }

    @Test
    fun `combinar sin reemplazos deja la base y agrega los extras`() {
        val base = listOf(liga("panel:A"), liga("panel:B"))
        val extras = listOf(pagina("X"), pagina("Y"))
        assertEquals(listOf("panel:A", "panel:B", "X", "Y"), combinar(base, extras).map { it.id })
    }

    @Test
    fun `la pila se guarda y se lee igual`() {
        val pilas = listOf(
            listOf(S),
            listOf(S, Nivel.Seccion(H)),
            listOf(S, Nivel.Seccion(H), Nivel.Pagina("impresoras")),
            listOf(S, Nivel.Seccion(SeccionDeAjustes.ESTE_APARATO), Nivel.Pagina("panel:con:dos:puntos")),
        )
        for (p in pilas) assertEquals(p, pilaDesdeTexto(p.aTexto()))
    }

    @Test
    fun `un texto ilegible no es una pila`() {
        assertNull(pilaDesdeTexto(emptyList()))
        assertNull(pilaDesdeTexto(listOf("basura")))
        assertNull(pilaDesdeTexto(listOf("S", "sec:NO_EXISTE")))
        assertNull(pilaDesdeTexto(listOf("S", "pag:")))
        assertNull(pilaDesdeTexto(listOf("sec:HARDWARE")))
        assertNull(pilaDesdeTexto(listOf("S", "pag:impresoras")))
        assertNull(pilaDesdeTexto(listOf("S", "sec:HARDWARE", "pag:a", "pag:b")))
    }
}
