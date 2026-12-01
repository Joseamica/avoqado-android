package com.avoqado.pos.settings.ajustes

import com.avoqado.pos.maquina.TEXTO_SIN_PERMISO
import com.avoqado.pos.settings.domain.EnElPanelWeb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogoDelPosTest {

    private val pagina = DestinoDeAjuste.Pagina({})
    private val contenidos = ContenidosDelPos(pagina, pagina, pagina, pagina, pagina, pagina, pagina)

    private fun ctx(
        esEscritorio: Boolean = false,
        esAdministrador: Boolean = true,
        puedeConfigurarMaquina: Boolean = true,
        venueSlug: String? = "x",
        impresorasGuardadas: Int = 2,
        pantallaDelClienteDetectada: Boolean = true,
        barrasEscondidas: Boolean = false,
        modoActual: String = "Mostrador",
    ) = ContextoDeAjustes(
        esEscritorio, esAdministrador, puedeConfigurarMaquina, venueSlug,
        impresorasGuardadas, pantallaDelClienteDetectada, barrasEscondidas, modoActual,
    )

    private fun catalogo(c: ContextoDeAjustes = ctx()) = catalogoDelPos(c, contenidos)

    private fun porId(c: ContextoDeAjustes, id: String) = catalogo(c).firstOrNull { it.id == id }

    @Test
    fun `administrador en ANDROID trae todo lo de hoy`() {
        val ids = catalogo().map { it.id }
        assertEquals(
            listOf(
                IdsDeAjustes.PROPINAS, IdsDeAjustes.IMPRESORAS, IdsDeAjustes.PANTALLA_DEL_CLIENTE,
                IdsDeAjustes.MODO, IdsDeAjustes.PERSONALIZAR_MENU, IdsDeAjustes.ESCONDER_BARRAS,
            ),
            ids.take(6),
        )
        assertEquals(EnElPanelWeb.entries.map(IdsDeAjustes::panel).toSet(), ids.drop(6).toSet())
        assertEquals(6 + EnElPanelWeb.entries.size, ids.size)
    }

    @Test
    fun `cajero no ve ninguna liga de administrador ni por el buscador`() {
        val c = catalogo(ctx(esAdministrador = false))
        val soloAdmin = EnElPanelWeb.entries.filter { it.soloAdministradores }
        assertTrue("el enum ya no tiene ligas de administrador: la prueba no prueba nada", soloAdmin.isNotEmpty())
        soloAdmin.forEach { x ->
            val id = IdsDeAjustes.panel(x)
            assertFalse("$id lo ve un cajero", c.any { it.id == id })
            assertFalse("$id sale en el buscador de un cajero", buscar(c, x.etiqueta).any { it.id == id })
        }
        // lo que no es de administrador sí se ve
        EnElPanelWeb.entries.filter { !it.soloAdministradores }.forEach { x ->
            assertTrue(c.any { it.id == IdsDeAjustes.panel(x) })
        }
    }

    @Test
    fun `maquina de efectivo solo en escritorio`() {
        assertNull(porId(ctx(esEscritorio = false), IdsDeAjustes.MAQUINA_DE_EFECTIVO))
        val m = porId(ctx(esEscritorio = true), IdsDeAjustes.MAQUINA_DE_EFECTIVO)
        assertNotNull(m)
        assertEquals(SeccionDeAjustes.ESTE_APARATO, m!!.seccion)
        assertNull(m.razonNoDisponible)
    }

    @Test
    fun `maquina sin permiso va en gris con la razon de hoy`() {
        val m = porId(ctx(esEscritorio = true, puedeConfigurarMaquina = false), IdsDeAjustes.MAQUINA_DE_EFECTIVO)!!
        assertEquals(TEXTO_SIN_PERMISO, m.razonNoDisponible)
    }

    @Test
    fun `sin sucursal no hay ligas al panel`() {
        listOf(null, "", "   ").forEach { slug ->
            assertTrue(catalogo(ctx(venueSlug = slug)).none { it.id.startsWith("panel:") })
        }
    }

    @Test
    fun `lo de la tablet va antes que sus ligas en cada seccion`() {
        val c = catalogo(ctx(esEscritorio = true))
        SeccionDeAjustes.entries.forEach { s ->
            val deLaSeccion = c.filter { it.seccion == s }
            val primeraLiga = deLaSeccion.indexOfFirst { it.destino is DestinoDeAjuste.Panel }
            val ultimaPagina = deLaSeccion.indexOfLast { it.destino is DestinoDeAjuste.Pagina }
            if (primeraLiga >= 0 && ultimaPagina >= 0) {
                assertTrue("en ${s.titulo} hay una página después de una liga", ultimaPagina < primeraLiga)
            }
        }
        // y lo de la tablet cae en la sección de hoy
        assertEquals(SeccionDeAjustes.COBRO, c.first { it.id == IdsDeAjustes.PROPINAS }.seccion)
        assertEquals(SeccionDeAjustes.HARDWARE, c.first { it.id == IdsDeAjustes.IMPRESORAS }.seccion)
        assertEquals(SeccionDeAjustes.HARDWARE, c.first { it.id == IdsDeAjustes.PANTALLA_DEL_CLIENTE }.seccion)
        listOf(
            IdsDeAjustes.MODO, IdsDeAjustes.PERSONALIZAR_MENU, IdsDeAjustes.ESCONDER_BARRAS, IdsDeAjustes.MAQUINA_DE_EFECTIVO,
        ).forEach { id -> assertEquals(SeccionDeAjustes.ESTE_APARATO, c.first { it.id == id }.seccion) }
    }

    @Test
    fun `valores de hoy`() {
        assertEquals("Ninguna", valorDeImpresoras(0))
        assertEquals("1 guardada", valorDeImpresoras(1))
        assertEquals("3 guardadas", valorDeImpresoras(3))

        val c = ctx(impresorasGuardadas = 1, pantallaDelClienteDetectada = true, barrasEscondidas = true, modoActual = "Mesas")
        assertEquals("1 guardada", porId(c, IdsDeAjustes.IMPRESORAS)!!.valor)
        assertEquals("Detectada", porId(c, IdsDeAjustes.PANTALLA_DEL_CLIENTE)!!.valor)
        assertEquals("Activado", porId(c, IdsDeAjustes.ESCONDER_BARRAS)!!.valor)
        assertEquals("Mesas", porId(c, IdsDeAjustes.MODO)!!.valor)

        val d = ctx(impresorasGuardadas = 0, pantallaDelClienteDetectada = false, barrasEscondidas = false)
        assertEquals("Ninguna", porId(d, IdsDeAjustes.IMPRESORAS)!!.valor)
        assertEquals("No detectada", porId(d, IdsDeAjustes.PANTALLA_DEL_CLIENTE)!!.valor)
        assertEquals("Desactivado", porId(d, IdsDeAjustes.ESCONDER_BARRAS)!!.valor)
        assertNull(porId(d, IdsDeAjustes.PROPINAS)!!.valor)
        assertNull(porId(d, IdsDeAjustes.PERSONALIZAR_MENU)!!.valor)
    }

    @Test
    fun `cada liga cae en la seccion de su grupo y dice que es del panel`() {
        val ligas = catalogo().filter { it.destino is DestinoDeAjuste.Panel }
        assertEquals(EnElPanelWeb.entries.size, ligas.size)
        EnElPanelWeb.entries.forEach { x ->
            val e = ligas.first { it.id == IdsDeAjustes.panel(x) }
            assertEquals(SeccionDeAjustes.de(x.grupo), e.seccion)
            assertEquals(x.etiqueta, e.titulo)
            assertEquals(x.subtitulo + " · en el panel web", e.descripcion)
            assertEquals(x.url("x"), (e.destino as DestinoDeAjuste.Panel).url)
            assertNull(e.razonNoDisponible)
        }
    }

    @Test
    fun `ids unicos`() {
        val ids = catalogo(ctx(esEscritorio = true)).map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `el buscador encuentra lo de adentro de cada pagina`() {
        val c = catalogo(ctx(esEscritorio = true))
        fun trae(texto: String, id: String) =
            assertTrue("«$texto» no trae $id", buscar(c, texto).any { it.id == id })

        trae("calificación", IdsDeAjustes.PROPINAS)
        trae("estrellas", IdsDeAjustes.PROPINAS)
        trae("invertir", IdsDeAjustes.PANTALLA_DEL_CLIENTE)
        trae("comanda", IdsDeAjustes.IMPRESORAS)
        trae("cajón", IdsDeAjustes.IMPRESORAS)
        trae("quickpay", IdsDeAjustes.MAQUINA_DE_EFECTIVO)
        trae("mesas", IdsDeAjustes.MODO)
        trae("fijar", IdsDeAjustes.ESCONDER_BARRAS)
        trae("menú", IdsDeAjustes.PERSONALIZAR_MENU)

        // los títulos reales de adentro de cada página (revisión de Task 2)
        trae("automáticamente", IdsDeAjustes.IMPRESORAS)
        trae("imprimir recibos automáticamente", IdsDeAjustes.IMPRESORAS)
        trae("copias", IdsDeAjustes.IMPRESORAS)
        trae("conector del cajón", IdsDeAjustes.IMPRESORAS)
        trae("recorrer a la derecha", IdsDeAjustes.IMPRESORAS)
        trae("bluetooth", IdsDeAjustes.IMPRESORAS)
        trae("usb", IdsDeAjustes.IMPRESORAS)
        trae("puerto", IdsDeAjustes.IMPRESORAS)
        trae("cómo se calcula", IdsDeAjustes.PROPINAS)
        trae("elige propina", IdsDeAjustes.PANTALLA_DEL_CLIENTE)
        trae("kiosco", IdsDeAjustes.PANTALLA_DEL_CLIENTE)
        trae("les debe a clientes", IdsDeAjustes.MAQUINA_DE_EFECTIVO)
        trae("salir de la app", IdsDeAjustes.ESCONDER_BARRAS)

        // los botones de «Configurar impresora» por su nombre exacto, y con palabras sueltas (Codex código r1 #5)
        trae("Imprimir página de prueba", IdsDeAjustes.IMPRESORAS)
        trae("Abrir cajón de dinero", IdsDeAjustes.IMPRESORAS)
        trae("impresión", IdsDeAjustes.IMPRESORAS)
        trae("cajon impresora", IdsDeAjustes.IMPRESORAS)
        trae("impresora cajon", IdsDeAjustes.IMPRESORAS)
        assertTrue(buscar(c, "cajon zzzz").isEmpty())
    }
}
