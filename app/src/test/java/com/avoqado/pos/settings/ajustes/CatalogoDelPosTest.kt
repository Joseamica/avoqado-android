package com.avoqado.pos.settings.ajustes

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import com.avoqado.pos.bloqueo.AjusteDelBloqueo
import com.avoqado.pos.maquina.TEXTO_SIN_PERMISO
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import com.avoqado.pos.printing.presentation.PINES_DEL_CAJON
import com.avoqado.pos.printing.presentation.rolesConfigurables
import com.avoqado.pos.settings.domain.AjustesDelAparato
import com.avoqado.pos.settings.domain.Aspecto
import com.avoqado.pos.settings.domain.EnElPanelWeb
import com.avoqado.pos.settings.domain.PosMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogoDelPosTest {

    private val pagina = DestinoDeAjuste.Pagina({})
    private val contenidos = ContenidosDelPos(pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina, pagina)

    private fun ctx(
        esEscritorio: Boolean = false,
        esAdministrador: Boolean = true,
        puedeConfigurarMaquina: Boolean = true,
        venueSlug: String? = "x",
        impresorasGuardadas: Int = 2,
        rolesDeImpresoras: Set<String> = emptySet(),
        hayOtrasImpresoras: Boolean = true,
        hayImpresorasDelLocal: Boolean = true,
        puedeEditarImpresorasEnElPanel: Boolean = true,
        pantallaDelClienteDetectada: Boolean = true,
        barrasEscondidas: Boolean = false,
        modoActual: String = "Mostrador",
        bloqueoDePantalla: AjusteDelBloqueo = AjusteDelBloqueo(soportado = true),
        puedeCambiarBloqueo: Boolean = true,
        esTablet: Boolean = true,
        versionDeLaApp: String = "2.30.0",
        esSunmi: Boolean = false,
        delAparato: AjustesDelAparato = AjustesDelAparato(),
    ) = ContextoDeAjustes(
        esEscritorio, esAdministrador, puedeConfigurarMaquina, venueSlug, impresorasGuardadas, rolesDeImpresoras,
        hayOtrasImpresoras, hayImpresorasDelLocal, puedeEditarImpresorasEnElPanel,
        pantallaDelClienteDetectada, barrasEscondidas, modoActual, bloqueoDePantalla, puedeCambiarBloqueo,
        esTablet, versionDeLaApp, esSunmi, delAparato,
    )

    private fun catalogo(c: ContextoDeAjustes = ctx()) = catalogoDelPos(c, contenidos)

    private fun porId(c: ContextoDeAjustes, id: String) = catalogo(c).firstOrNull { it.id == id }

    @Test
    fun `administrador en ANDROID trae todo lo de hoy`() {
        val ids = catalogo().map { it.id }
        assertEquals(
            listOf(
                IdsDeAjustes.PROPINAS, IdsDeAjustes.IMPRESORAS, IdsDeAjustes.PANTALLA_DEL_CLIENTE,
                IdsDeAjustes.MODO, IdsDeAjustes.PERSONALIZAR_MENU, IdsDeAjustes.ESCONDER_BARRAS, IdsDeAjustes.BLOQUEO_DE_PANTALLA,
            ),
            ids.take(7),
        )
        assertEquals(
            listOf(
                IdsDeAjustes.ASPECTO, IdsDeAjustes.LADO_DEL_CARRITO, IdsDeAjustes.SONIDO_SIN_COBRO, IdsDeAjustes.ESCANER_CON_CAMARA,
                IdsDeAjustes.ACTUALIZAR_APP,
            ),
            ids.drop(7).take(5),
        )
        assertEquals(EnElPanelWeb.entries.map(IdsDeAjustes::panel).toSet(), ids.drop(12).toSet())
        assertEquals(12 + EnElPanelWeb.entries.size, ids.size)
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
    fun `lector de huellas sale en escritorio y no en ANDROID`() {
        assertNull(porId(ctx(esEscritorio = false), IdsDeAjustes.LECTOR_DE_HUELLAS))
        val l = porId(ctx(esEscritorio = true), IdsDeAjustes.LECTOR_DE_HUELLAS)
        assertNotNull(l)
        assertEquals("lector-de-huellas", l!!.id)
        assertEquals("Lector de huellas", l.titulo)
        assertEquals(SeccionDeAjustes.HARDWARE, l.seccion)
        assertNull("todos la abren: registrar y quitar piden la autorización adentro", l.razonNoDisponible)
    }

    @Test
    fun `el buscador encuentra el lector de huellas con huella`() {
        val id = IdsDeAjustes.LECTOR_DE_HUELLAS
        val pc = catalogo(ctx(esEscritorio = true))
        listOf("huella", "dedo", "lector", "biometrico", "biométrico", "Activar en esta caja", "Registrar huella", "Elige el lector")
            .forEach { assertTrue("«$it» no trae $id", trae(pc, it, id)) }
        assertFalse("en ANDROID no hay lector", trae(catalogo(ctx(esEscritorio = false)), "huella", id))
    }

    @Test
    fun `esconder barras solo en ANDROID`() {
        // En la PC no hay barras de Android ni fijar pantalla: la opción no hacía nada (hz:24296dac:D4).
        assertNotNull(porId(ctx(esEscritorio = false), IdsDeAjustes.ESCONDER_BARRAS))
        val pc = catalogo(ctx(esEscritorio = true))
        assertNull(pc.firstOrNull { it.id == IdsDeAjustes.ESCONDER_BARRAS })
        listOf("fijar", "Esconder barras", "salir de la app").forEach { texto ->
            assertTrue("«$texto» trae Esconder barras en la PC", buscar(pc, texto).none { it.id == IdsDeAjustes.ESCONDER_BARRAS })
        }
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
            IdsDeAjustes.MODO, IdsDeAjustes.PERSONALIZAR_MENU, IdsDeAjustes.BLOQUEO_DE_PANTALLA, IdsDeAjustes.MAQUINA_DE_EFECTIVO,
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
        val android = catalogo(ctx())
        listOf("fijar", "salir de la app").forEach { t ->
            assertTrue("«$t» no trae Esconder barras", buscar(android, t).any { it.id == IdsDeAjustes.ESCONDER_BARRAS })
        }
        trae("mesas", IdsDeAjustes.MODO)
        trae("menú", IdsDeAjustes.PERSONALIZAR_MENU)

        // los títulos reales de adentro de cada página (revisión de Task 2)
        trae("automáticamente", IdsDeAjustes.IMPRESORAS)
        trae("imprimir tickets automáticamente", IdsDeAjustes.IMPRESORAS)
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

        // los botones de «Configurar impresora» por su nombre exacto, y con palabras sueltas (Codex código r1 #5)
        trae("Imprimir página de prueba", IdsDeAjustes.IMPRESORAS)
        trae("Abrir cajón de dinero", IdsDeAjustes.IMPRESORAS)
        trae("impresión", IdsDeAjustes.IMPRESORAS)
        trae("cajon impresora", IdsDeAjustes.IMPRESORAS)
        trae("impresora cajon", IdsDeAjustes.IMPRESORAS)
        assertTrue(buscar(c, "cajon zzzz").isEmpty())

        // Codex código r2: los botones de «Configurar impresora» que faltaban
        trae("Eliminar impresora", IdsDeAjustes.IMPRESORAS)
        trae("Conectar", IdsDeAjustes.IMPRESORAS)
        trae("Desconectar", IdsDeAjustes.IMPRESORAS)
        trae("Comandas de la sucursal", IdsDeAjustes.IMPRESORAS)
        trae("Agregar %", IdsDeAjustes.PROPINAS)
        trae("Reloj checador", IdsDeAjustes.PERSONALIZAR_MENU)
    }

    /**
     * F8: cada botón, interruptor, opción y encabezado que se ve DENTRO de cada página, tal como lo escribiría quien busca
     * (sin «¿?», «↗» ni paréntesis). Sacados de su pantalla el 1-dic; los de relleno («Guardar», «Cancelar», «Agregar»,
     * «Ver más») y los estados («Responde», «No configurada») no van.
     */
    @Test
    fun `todo titulo de adentro de cada pagina se encuentra`() {
        val adentro = mapOf(
            IdsDeAjustes.PROPINAS to listOf(
                "Cómo se calcula", "Pantallas del cobro", "Pedir calificación", "Pedir propina", "Porcentajes sugeridos",
                "Agregar %",
            ),
            IdsDeAjustes.IMPRESORAS to listOf(
                // la lista
                "Otras impresoras", "Comandas de la sucursal", "Editar en el panel web", "Disponibles para agregar",
                "Buscar de nuevo", "Tickets y cajón de esta caja", "Imprimir prueba", "Abrir cajón",
                "No aparece tu impresora", "Dirección IP", "Puerto", "Agregar impresora",
                // «Configurar impresora»
                "Configurar impresora", "Conectar", "Desconectar", "Funciones", "Tickets", "Cocina", "Etiquetas",
                "Ancho de papel", "58mm", "80mm", "Recorrer a la derecha", "Tabla de acentos", "PC850", "PC437",
                "Impresión automática", "Imprimir tickets automáticamente", "Imprimir comandas automáticamente",
                "Abrir cajón en ventas de efectivo", "Conector del cajón", "Copias", "Imprimir página de prueba",
                "Abrir cajón de dinero", "Eliminar impresora",
            ),
            IdsDeAjustes.PANTALLA_DEL_CLIENTE to listOf(
                "El cliente elige propina y calificación", "Kiosco de llegadas", "Invertir pantallas",
                "Volver a la pantalla normal",
            ),
            IdsDeAjustes.MODO to listOf("Mostrador", "Mesas", "Citas"),
            IdsDeAjustes.PERSONALIZAR_MENU to listOf(
                "Cuentas", "Catálogo", "Clientes", "Presupuestos", "Reservaciones", "Caja", "Informes", "Reloj checador",
                "Pantalla de cocina", "Atención al cliente",
            ),
            IdsDeAjustes.ESCONDER_BARRAS to listOf("Fijar Avoqado en pantalla", "Salir de la app"),
            IdsDeAjustes.MAQUINA_DE_EFECTIVO to listOf(
                "IP de la máquina", "Probar conexión", "Emparejar esta PC con la máquina", "Desemparejar",
                "Lo que la máquina les debe a clientes", "Imprimir comprobante",
            ),
            IdsDeAjustes.BLOQUEO_DE_PANTALLA to listOf("Bloquear la pantalla con PIN", "Se bloquea después de", "5 min"),
            IdsDeAjustes.LECTOR_DE_HUELLAS to listOf(
                "Con huella en esta sucursal", "Registrar huella", "Quitar", "Activar en esta caja", "Elige el lector",
            ),
            IdsDeAjustes.ASPECTO to listOf("Como el sistema", "Claro", "Oscuro", "La pantalla del cliente no cambia"),
            IdsDeAjustes.LADO_DEL_CARRITO to listOf("Derecha", "Izquierda", "de qué lado va la cuenta"),
            IdsDeAjustes.SONIDO_SIN_COBRO to listOf("Sonar si no se cobra la tarjeta", "aviso rojo"),
            IdsDeAjustes.ESCANER_CON_CAMARA to listOf("Abrir el escáner con la cámara", "pistola"),
            IdsDeAjustes.ACTUALIZAR_APP to listOf("Versión instalada:", "Buscar actualización"),
        )
        // ANDROID no trae la máquina de efectivo ni el lector de huellas, y la PC no trae «Esconder barras» ni el escáner con cámara
        listOf(
            false to setOf(IdsDeAjustes.MAQUINA_DE_EFECTIVO, IdsDeAjustes.LECTOR_DE_HUELLAS),
            true to setOf(IdsDeAjustes.ESCONDER_BARRAS, IdsDeAjustes.ESCANER_CON_CAMARA),
        ).forEach { (escritorio, falta) ->
            val c = catalogo(ctx(esEscritorio = escritorio))
            val deLaTablet = c.filter { it.destino is DestinoDeAjuste.Pagina }.map { it.id }.toSet()
            assertEquals("falta una entrada de la tablet en la tabla", adentro.keys - falta, deLaTablet)
            deLaTablet.forEach { id ->
                adentro.getValue(id).forEach { t -> assertTrue("«$t» no trae $id", buscar(c, t).any { it.id == id }) }
            }
        }
    }

    private fun trae(c: List<EntradaDeAjuste>, texto: String, id: String) = buscar(c, texto).any { it.id == id }

    @Test
    fun `cada opcion de un selector se busca desde su lista`() {
        val c = catalogo()
        val opciones = PaperWidth.entries.map { it.displayName } + TablaDeAcentos.entries.map { it.etiqueta } +
            PINES_DEL_CAJON.map { it.second } + rolesConfigurables(emptySet()).map { it.displayName }
        opciones.forEach { assertTrue("«$it» no trae Impresoras", trae(c, it, IdsDeAjustes.IMPRESORAS)) }
        PosMode.entries.forEach { m ->
            assertTrue(trae(c, m.displayName, IdsDeAjustes.MODO))
            assertTrue(trae(c, m.description, IdsDeAjustes.MODO))
        }
        // Codex código r3: las dos opciones que no salían
        assertTrue(trae(c, "80mm 42 col", IdsDeAjustes.IMPRESORAS))
        assertTrue(trae(c, "Tabla de acentos Normal", IdsDeAjustes.IMPRESORAS))
    }

    @Test
    fun `Bar solo se busca si una impresora guardada ya lo trae`() {
        val sinBar = catalogo(ctx(rolesDeImpresoras = setOf(PrinterRole.RECEIPT.value, PrinterRole.KITCHEN.value)))
        val conBar = catalogo(ctx(rolesDeImpresoras = setOf(PrinterRole.RECEIPT.value, PrinterRole.BAR.value)))
        listOf("Funciones Bar", "bar").forEach { texto ->
            assertFalse("«$texto» lleva a Impresoras y ninguna impresora ofrece Bar", trae(sinBar, texto, IdsDeAjustes.IMPRESORAS))
            assertTrue("«$texto» no lleva a Impresoras con una impresora que ya tiene Bar", trae(conBar, texto, IdsDeAjustes.IMPRESORAS))
        }
    }

    @Test
    fun `Editar en el panel web solo lleva a Impresoras a quien lo ve`() {
        val frase = "Editar en el panel web"
        // Codex código r3: la cajera sin permiso ve «Pídele a tu gerente…», no el enlace
        val cajera = catalogo(ctx(esAdministrador = false, puedeEditarImpresorasEnElPanel = false))
        assertFalse(trae(cajera, frase, IdsDeAjustes.IMPRESORAS))
        assertTrue(trae(cajera, "Pídele a tu gerente", IdsDeAjustes.IMPRESORAS))
        // sin impresoras del panel no hay «Comandas de la sucursal» ni enlace, para nadie. («Comandas de la sucursal» suelto sí la trae:
        // «comandas» y «del local» se leen en otros textos de la página.)
        val sinDelLocal = catalogo(ctx(hayImpresorasDelLocal = false, puedeEditarImpresorasEnElPanel = true))
        assertFalse(trae(sinDelLocal, frase, IdsDeAjustes.IMPRESORAS))
        assertTrue(trae(catalogo(ctx(hayImpresorasDelLocal = true, puedeEditarImpresorasEnElPanel = true)), frase, IdsDeAjustes.IMPRESORAS))
    }

    @Test
    fun `Otras impresoras sale solo si hay otras guardadas y dice de que aparato`() {
        assertFalse(trae(catalogo(ctx(hayOtrasImpresoras = false)), "Otras impresoras", IdsDeAjustes.IMPRESORAS))
        assertTrue(trae(catalogo(ctx(hayOtrasImpresoras = true)), "Otras impresoras de este aparato", IdsDeAjustes.IMPRESORAS))
        assertTrue(
            trae(catalogo(ctx(esEscritorio = true, hayOtrasImpresoras = true)), "Otras impresoras de esta computadora", IdsDeAjustes.IMPRESORAS),
        )
    }

    @Test
    fun `bloqueo de pantalla solo si el aparato lo soporta y en su lugar de la seccion`() {
        assertNull(porId(ctx(bloqueoDePantalla = AjusteDelBloqueo(soportado = false)), IdsDeAjustes.BLOQUEO_DE_PANTALLA))
        // en ANDROID justo después de «Esconder barras»; en la PC, que no la trae, después de «Personalizar menú»
        listOf(false to IdsDeAjustes.ESCONDER_BARRAS, true to IdsDeAjustes.PERSONALIZAR_MENU).forEach { (escritorio, antes) ->
            val esteAparato = catalogo(ctx(esEscritorio = escritorio)).filter { it.seccion == SeccionDeAjustes.ESTE_APARATO }.map { it.id }
            assertEquals(IdsDeAjustes.BLOQUEO_DE_PANTALLA, esteAparato[esteAparato.indexOf(antes) + 1])
        }
        val b = porId(ctx(), IdsDeAjustes.BLOQUEO_DE_PANTALLA)!!
        assertEquals("Bloqueo de pantalla", b.titulo)
        assertEquals(Icons.Outlined.Lock, b.icono)
        // Quien no puede cambiarlo también lo abre: adentro lo ve en gris (como la hoja de hoy).
        assertNull(b.razonNoDisponible)
        assertNull(porId(ctx(puedeCambiarBloqueo = false), IdsDeAjustes.BLOQUEO_DE_PANTALLA)!!.razonNoDisponible)
    }

    @Test
    fun `valor del bloqueo`() {
        fun valor(a: AjusteDelBloqueo) = porId(ctx(bloqueoDePantalla = a), IdsDeAjustes.BLOQUEO_DE_PANTALLA)!!.valor
        assertEquals("Apagado", valor(AjusteDelBloqueo(prendido = false, minutos = 5, soportado = true)))
        assertEquals("Prendido · se bloquea a los 5 min", valor(AjusteDelBloqueo(prendido = true, minutos = 5, soportado = true)))
    }

    @Test
    fun `el buscador encuentra el bloqueo y solo la frase de permiso que ve quien mira`() {
        val id = IdsDeAjustes.BLOQUEO_DE_PANTALLA
        val admin = catalogo(ctx(puedeCambiarBloqueo = true))
        val cajera = catalogo(ctx(puedeCambiarBloqueo = false))
        listOf(admin, cajera).forEach { c ->
            listOf("bloqueo", "5 min", "Bloquear la pantalla con PIN", "sin internet", "kiosco nunca se tapan").forEach {
                assertTrue("«$it» no trae $id", trae(c, it, id))
            }
            AjusteDelBloqueo.MINUTOS.forEach { assertTrue("«$it min» no trae $id", trae(c, "$it min", id)) }
        }
        val deAdmin = "Sólo administradores, propietarios y superadmin pueden cambiar esto. En todos los planes."
        val deLosDemas = "Sólo un administrador o propietario puede cambiarlo. Pídeselo, o lo cambian desde el DASHBOARD."
        assertTrue(trae(admin, deAdmin, id))
        assertFalse(trae(admin, deLosDemas, id))
        assertFalse(trae(admin, "pídeselo", id))
        assertTrue(trae(cajera, deLosDemas, id))
        assertFalse(trae(cajera, deAdmin, id))
        assertFalse(trae(cajera, "superadmin", id))
    }

    // MARK: - Ajustes › Este aparato (bloque Rápido)

    @Test
    fun `cada pagina de este aparato dice que es de este aparato y lo busca el buscador`() {
        for (e in catalogo().filter { it.id in PAGINAS_DE_ESTE_APARATO }) {
            assertEquals(e.id, "Sólo en este aparato", e.alcance)
            assertTrue(e.id, e.palabras.contains("Sólo en este aparato"))
        }
        assertTrue("la prueba no prueba nada", catalogo().count { it.id in PAGINAS_DE_ESTE_APARATO } >= 7)
    }

    @Test
    fun `en WINDOWS dice esta computadora`() =
        assertTrue(catalogo(ctx(esEscritorio = true)).filter { it.id in PAGINAS_DE_ESTE_APARATO }.all { it.alcance == "Sólo en esta computadora" })

    @Test
    fun `huellas, maquina de efectivo y las que mezclan no llevan letrero`() =
        assertTrue(catalogo(ctx(esEscritorio = true)).filter { it.id !in PAGINAS_DE_ESTE_APARATO }.all { it.alcance == null })

    @Test
    fun `las ligas al panel no llevan letrero`() =
        assertTrue(catalogo().filter { it.destino is DestinoDeAjuste.Panel }.all { it.alcance == null })

    @Test
    fun `telefono no ofrece el lado del carrito`() = assertNull(porId(ctx(esTablet = false), IdsDeAjustes.LADO_DEL_CARRITO))

    @Test
    fun `WINDOWS no ofrece el escaner con camara`() = assertNull(porId(ctx(esEscritorio = true), IdsDeAjustes.ESCANER_CON_CAMARA))

    @Test
    fun `un aparato sin camara no ofrece el escaner con camara`() {
        assertNull(porId(ctx().copy(tieneCamara = false), IdsDeAjustes.ESCANER_CON_CAMARA))
        assertEquals("Prendido", porId(ctx(), IdsDeAjustes.ESCANER_CON_CAMARA)!!.valor)
    }

    @Test
    fun `los valores dicen lo de hoy y siguen a lo guardado`() {
        assertEquals("Como el sistema", porId(ctx(), IdsDeAjustes.ASPECTO)!!.valor)
        assertEquals("Derecha", porId(ctx(), IdsDeAjustes.LADO_DEL_CARRITO)!!.valor)
        assertEquals("Prendido", porId(ctx(), IdsDeAjustes.SONIDO_SIN_COBRO)!!.valor)
        assertEquals("Prendido", porId(ctx(), IdsDeAjustes.ESCANER_CON_CAMARA)!!.valor)
        val guardado = ctx(delAparato = AjustesDelAparato(Aspecto.OSCURO, carritoALaIzquierda = true, escanerConCamara = false, sonarSiNoSeCobra = false))
        assertEquals("Oscuro", porId(guardado, IdsDeAjustes.ASPECTO)!!.valor)
        assertEquals("Izquierda", porId(guardado, IdsDeAjustes.LADO_DEL_CARRITO)!!.valor)
        assertEquals("Apagado", porId(guardado, IdsDeAjustes.SONIDO_SIN_COBRO)!!.valor)
        assertEquals("Apagado", porId(guardado, IdsDeAjustes.ESCANER_CON_CAMARA)!!.valor)
    }

    @Test
    fun `actualizar dice la version y su tienda, Sunmi sin boton`() {
        val play = porId(ctx(), IdsDeAjustes.ACTUALIZAR_APP)!!
        assertEquals("Versión 2.30.0", play.descripcion)
        assertTrue(play.palabras.containsAll(listOf("Versión instalada:", "2.30.0", "Buscar actualización en Google Play")))
        assertTrue(porId(ctx(esEscritorio = true), IdsDeAjustes.ACTUALIZAR_APP)!!.palabras
            .containsAll(listOf("Buscar actualización en Microsoft Store", "Si no se abre, entra a apps.microsoft.com y busca Avoqado.")))
        val sunmi = porId(ctx(esSunmi = true), IdsDeAjustes.ACTUALIZAR_APP)!!
        assertTrue(sunmi.palabras.contains("Esta caja se actualiza desde la tienda de Sunmi."))
        assertFalse(sunmi.palabras.contains("Buscar actualización en Google Play"))
    }

    @Test
    fun `la pagina del escaner (solo ANDROID) se busca por lo que dice`() {
        val e = porId(ctx(), IdsDeAjustes.ESCANER_CON_CAMARA)!!
        assertTrue(e.palabras.containsAll(listOf(TextosDelAparato.ESCANER, TextosDelAparato.ESCANER_DESCRIPCION)))
    }

    @Test
    fun `ANDROID prueba Play y luego la web, WINDOWS la Store`() {
        assertEquals(listOf("market://details?id=com.avoqado.pos", "https://play.google.com/store/apps/details?id=com.avoqado.pos"), ligasDeLaTienda(false))
        assertEquals(listOf("https://apps.microsoft.com/detail/9PCZG05M3PVC"), ligasDeLaTienda(true))
    }

    @Test
    fun `esSunmi por el fabricante`() {
        assertTrue(esSunmi("SUNMI")); assertTrue(esSunmi(" sunmi ")); assertFalse(esSunmi("samsung"))
    }
}
