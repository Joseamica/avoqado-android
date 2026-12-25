package com.avoqado.pos.onlineorders

import com.avoqado.pos.onlineorders.domain.ConteosPorPagar
import com.avoqado.pos.onlineorders.domain.CursoresPorPagar
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.RenglonDeGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado
import com.avoqado.pos.onlineorders.domain.SalidaDeClase
import com.avoqado.pos.onlineorders.presentation.EntradaPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.ayudaSinResultados
import com.avoqado.pos.onlineorders.presentation.entradaDePedidosEnLinea
import com.avoqado.pos.onlineorders.presentation.filtrarGuardados
import com.avoqado.pos.onlineorders.presentation.nombreDelRenglon
import com.avoqado.pos.onlineorders.presentation.notasDeAlLlegar
import com.avoqado.pos.onlineorders.presentation.numeroDelMenu
import com.avoqado.pos.onlineorders.presentation.seccionAlLlegarVisible
import com.avoqado.pos.onlineorders.presentation.textoDeCambioDeTotal
import com.avoqado.pos.onlineorders.presentation.textoDeDesenlace
import com.avoqado.pos.onlineorders.presentation.textoDeYaLlego
import com.avoqado.pos.onlineorders.presentation.textoDelPagado
import com.avoqado.pos.onlineorders.presentation.guardadosAVer
import com.avoqado.pos.onlineorders.presentation.yaLlegoHabilitado
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Se prepara al llegar»: la lógica PURA de la sección (la pantalla sólo la pinta). */
class AlLlegarTest {

    private fun guardado(id: String = "g1", folio: String = "W4K7", nombre: String? = "Ana", desenlace: DesenlaceDeGuardado? = null) =
        GuardadoParaCaja(id, folio, nombre, 8400, emptyList(), null, null, null, desenlace)

    private fun lista(guardados: List<GuardadoParaCaja> = emptyList(), alLlegar: Int = guardados.size, showTile: Boolean = false) = ListaPorPagar(
        true, showTile, 30, ConteosPorPagar(0, 0, alLlegar), emptyList(), emptyList(), CursoresPorPagar(null, null), alLlegar = guardados,
    )

    @Test
    fun seccionSeVeConGuardadosAunqueShowTileSeaFalso() {
        assertTrue(seccionAlLlegarVisible(lista(listOf(guardado()), showTile = false)))
    }

    @Test
    fun seccionSeVeSoloConConteo() {
        assertTrue(seccionAlLlegarVisible(lista(alLlegar = 3)))
        assertFalse(seccionAlLlegarVisible(lista(alLlegar = 0)))
        assertFalse("showTile no cuenta guardados", seccionAlLlegarVisible(lista(showTile = true)))
        assertFalse(seccionAlLlegarVisible(null))
    }

    @Test
    fun laNotaDeLaSeccionDependeDeSiSonDeSalida() {
        val deSiempre = "Los pidieron antes de que abrieras caja. No van a cocina hasta que el cliente llegue y los cobres."
        val deSalida = "Los pidieron para cuando termine su clase: cóbralos cuando pasen y salen solos a su hora."
        val conSalida = guardado("g2").copy(salida = SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z"), "Yoga"))
        assertEquals(listOf(deSiempre), notasDeAlLlegar(listOf(guardado())))
        assertEquals(listOf(deSalida), notasDeAlLlegar(listOf(conSalida)))
        assertEquals("de los dos, las dos", listOf(deSiempre, deSalida), notasDeAlLlegar(listOf(conSalida, guardado())))
        assertEquals("sin ninguno cargado todavía, como hoy", listOf(deSiempre), notasDeAlLlegar(emptyList()))
    }

    @Test
    fun textosDeCambioDeTotal() {
        assertEquals(
            "Cambió desde la noche: ahora \$90.00 (era \$84.00; sus puntos ya se usaron en otra compra). ¿Cobrar \$90.00?",
            textoDeCambioDeTotal(ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), false)),
        )
        assertEquals(
            "Cambió desde la noche: ahora \$90.00 (era \$84.00; sus puntos ya se usaron en otra compra y su cupón ya no aplica). ¿Cobrar \$90.00?",
            textoDeCambioDeTotal(ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS", "CUPON"), false)),
        )
        assertEquals(
            "Cambió desde la noche: ahora \$90.00 (era \$84.00; cambió un precio). ¿Cobrar \$90.00?",
            textoDeCambioDeTotal(ResultadoYaLlego.CambioDeTotal("84.00", "90.00", emptyList(), false)),
        )
        assertEquals(
            "Su cuenta de cliente ya no está activa: ahora \$90.00 sin sus puntos. ¿Cobrar \$90.00?",
            textoDeCambioDeTotal(ResultadoYaLlego.CambioDeTotal("84.00", "90.00", listOf("PUNTOS"), true)),
        )
    }

    @Test
    fun textosDeDesenlace() {
        val f = "W4K7"
        assertEquals("Este pedido venció: cóbralo como venta nueva", textoDeDesenlace(ResultadoYaLlego.Vencido, f))
        assertEquals("Este pedido se canceló", textoDeDesenlace(ResultadoYaLlego.SeCancelo, f))
        assertEquals("Ya no hay Café americano, Pan: cóbralo como venta nueva", textoDeDesenlace(ResultadoYaLlego.NoDisponible(listOf("Café americano", "Pan")), f))
        assertEquals("Uno de los productos ya no está disponible", textoDeDesenlace(ResultadoYaLlego.NoDisponible(emptyList()), f))
        assertEquals("No se puede pasar a cuenta: cóbralo como venta nueva", textoDeDesenlace(ResultadoYaLlego.NoSePuede, f))
        assertEquals("No sé cómo quedó el pedido W4K7: revisa con el gerente antes de cobrar", textoDeDesenlace(ResultadoYaLlego.Desconocido, f))
        assertEquals("Este pedido ya se entregó", textoDeDesenlace(ResultadoYaLlego.YaEntregado, f))
        assertEquals("Folio W4K7: no hay nada por cobrar", textoDeDesenlace(ResultadoYaLlego.Entregar("o1", "W4K7", enCero = true), f))
        assertEquals("Ya quedó pagado: entrégalo", textoDeDesenlace(ResultadoYaLlego.Entregar("o1", "W4K7", enCero = false), f))
        assertEquals("Este pedido ya no está en la lista", textoDeDesenlace(ResultadoYaLlego.YaNoEsta, f))
        assertEquals(
            "No se pudo confirmar si ya llegó: vuelve a tocar «Ya llegó» o búscalo en «Por pagar»",
            textoDeDesenlace(ResultadoYaLlego.SinRespuesta, f),
        )
        assertEquals("Tu puesto ya no puede cobrar pedidos en línea", textoDeDesenlace(ResultadoYaLlego.SinPermiso, f))
        assertEquals("No se pudo abrir el pedido W4K7: intenta de nuevo", textoDeDesenlace(ResultadoYaLlego.Rechazo("Mensaje del servidor"), f))
        assertNull("Cobrar abre el cobro, no avisa", textoDeDesenlace(ResultadoYaLlego.Cobrar("o1", "W4K7"), f))
        assertNull("el cambio de total va en su diálogo", textoDeDesenlace(ResultadoYaLlego.CambioDeTotal("84.00", "90.00", emptyList(), false), f))
    }

    @Test
    fun unoEnEsperaDiceCuandoSaleYNuncaQueSeEntregue() {
        val r = ResultadoYaLlego.EnEspera(Instant.parse("2026-12-24T14:45:00Z"))
        assertEquals("Pagado · sale sola a las 08:45", textoDeDesenlace(r, "W4K7", Instant.parse("2026-12-24T14:10:00Z")))
        assertEquals("Pagado · sale sola mañana a las 08:45", textoDeDesenlace(r, "W4K7", Instant.parse("2026-12-23T14:10:00Z")))
        assertEquals("Pagado · sale sola el 24 dic a las 08:45", textoDeDesenlace(r, "W4K7", Instant.parse("2026-12-22T14:10:00Z")))
        assertEquals("sin saber la hora", "Pagado · sale sola a su hora", textoDeDesenlace(ResultadoYaLlego.EnEspera(null), "W4K7"))
    }

    @Test
    fun renglonSinNombre() {
        assertEquals("Producto ya no disponible", nombreDelRenglon(RenglonDeGuardado(nombre = null, cantidad = 1, nota = null, extras = emptyList())))
        assertEquals("Pan", nombreDelRenglon(RenglonDeGuardado(nombre = "Pan", cantidad = 1, nota = null, extras = emptyList())))
    }

    @Test
    fun entradaAbiertaConSoloGuardados() {
        assertEquals(
            EntradaPedidosEnLinea.ABIERTA,
            entradaDePedidosEnLinea(puedeLeer = true, tienePlan = false, hayPedidosAbiertos = false, hayAlLlegar = true),
        )
        val soloVencido = lista(listOf(guardado(desenlace = DesenlaceDeGuardado.VENCIDO)), alLlegar = 0)
        assertEquals(
            EntradaPedidosEnLinea.ABIERTA,
            entradaDePedidosEnLinea(puedeLeer = true, tienePlan = false, hayPedidosAbiertos = false, hayAlLlegar = seccionAlLlegarVisible(soloVencido)),
        )
        assertEquals(
            EntradaPedidosEnLinea.TEASER,
            entradaDePedidosEnLinea(puedeLeer = true, tienePlan = false, hayPedidosAbiertos = false, hayAlLlegar = false),
        )
    }

    @Test
    fun yaLlegoGrisSinRed() {
        assertEquals("Necesita conexión", textoDeYaLlego(ocupado = false, sinConexion = true))
        assertEquals("Abriendo…", textoDeYaLlego(ocupado = true, sinConexion = false))
        assertEquals("Ya llegó", textoDeYaLlego(ocupado = false, sinConexion = false))
        assertFalse(yaLlegoHabilitado(guardado(), puede = true, sinConexion = true, ocupado = false))
        assertFalse(yaLlegoHabilitado(guardado(desenlace = DesenlaceDeGuardado.VENCIDO), puede = true, sinConexion = false, ocupado = false))
        assertFalse(yaLlegoHabilitado(guardado(), puede = false, sinConexion = false, ocupado = false))
        assertFalse(yaLlegoHabilitado(guardado(), puede = true, sinConexion = false, ocupado = true))
        assertTrue(yaLlegoHabilitado(guardado(), puede = true, sinConexion = false, ocupado = false))
    }

    @Test
    fun insigniaSumaAlLlegar() {
        assertEquals(6, numeroDelMenu(1, 2, 0, alLlegar = 3))
    }

    @Test
    fun filtroLocalSinAcentosPorNombreYFolio() {
        val gs = listOf(guardado("g1", "W4K7", "José"), guardado("g2", "W9P2", "Luis"))
        assertEquals(listOf("g1"), filtrarGuardados(gs, "jose").map { it.guardadoId })
        assertEquals(listOf("g2"), filtrarGuardados(gs, "w9p").map { it.guardadoId })
        assertEquals("con menos de 3 no filtra", 2, filtrarGuardados(gs, "jo").size)
    }

    @Test
    fun sinRedOConCopiaVieja_noEncontramosNoSugiereVentaNormal() {
        val enVivo = lista()
        assertEquals(TextosPedidosEnLinea.SIN_RESULTADOS_AYUDA, ayudaSinResultados(sinConexion = false, enVivo))
        // Codex r3 #1: sin red, o con la lista de la copia del aparato, nunca «cóbralo como venta normal».
        assertEquals(TextosPedidosEnLinea.SIN_RESULTADOS_SIN_CONEXION, ayudaSinResultados(sinConexion = true, enVivo))
        assertEquals(TextosPedidosEnLinea.SIN_RESULTADOS_SIN_CONEXION, ayudaSinResultados(sinConexion = false, enVivo.copy(guardadoHaceMin = 5)))
        assertFalse(TextosPedidosEnLinea.SIN_RESULTADOS_SIN_CONEXION.contains("venta normal"))
    }

    @Test
    fun noEncontramos_nuncaSugiereVentaNormal() {
        // Rumbo A (Codex r5): la búsqueda puede ser vieja (lista sin el guardado nuevo, folio recién convertido, búsqueda que falló):
        // ningún texto de «No encontramos» invita a cobrarlo como venta normal.
        assertFalse(TextosPedidosEnLinea.SIN_RESULTADOS_AYUDA.contains("venta normal"))
        assertFalse(TextosPedidosEnLinea.SIN_RESULTADOS_AYUDA.contains("Cobrar"))
    }

    // MARK: - hz:be9ff982:D1: los ya pagados en línea

    private fun pagado(orderId: String = "o1", folio: String = "W4K7") = guardado(folio = folio).copy(guardadoId = null, orderId = orderId, pagado = true)

    @Test
    fun `P1 con alguno pagado la nota ya no dice que se les cobre`() {
        val conPagados = "Los pidieron antes de que abrieras caja. No van a cocina hasta que el cliente llegue."
        val deSalida = "Los pidieron para cuando termine su clase: cóbralos cuando pasen y salen solos a su hora."
        val conSalida = guardado("g2").copy(salida = SalidaDeClase(Instant.parse("2026-12-24T15:00:00Z"), "Yoga"))
        assertEquals(listOf(conPagados), notasDeAlLlegar(listOf(pagado())))
        assertEquals("también mientras el banco confirma", listOf(conPagados), notasDeAlLlegar(listOf(pagado().copy(pagado = false))))
        assertEquals(listOf(conPagados), notasDeAlLlegar(listOf(guardado(), pagado())))
        assertEquals(listOf(conPagados, deSalida), notasDeAlLlegar(listOf(conSalida, pagado())))
    }

    /** Los mismos en la TPV. Ninguno invita a cobrar. */
    @Test
    fun `P1 los textos de cada desenlace de un pagado`() {
        fun texto(r: ResultadoYaLlegoPagado, conPin: Boolean = false) = textoDelPagado(r, "W4K7", conPin)
        assertEquals("Folio W4K7 · Ya está pagado: entrégalo", texto(ResultadoYaLlegoPagado.Entregar))
        assertEquals("Folio W4K7 · Este pedido ya se entregó", texto(ResultadoYaLlegoPagado.YaEntregado))
        assertEquals("Folio W4K7 · Este pedido se canceló", texto(ResultadoYaLlegoPagado.SeCancelo))
        assertEquals("Folio W4K7 · Venció: el dueño lo devuelve o lo marca entregado desde el panel. No lo cobres.", texto(ResultadoYaLlegoPagado.Vencido))
        assertEquals(
            "Folio W4K7 · Confirmando el pago: espera unos segundos y vuelve a tocar «Ya llegó». No lo cobres.",
            texto(ResultadoYaLlegoPagado.ConfirmandoPago),
        )
        assertEquals("el del SERVIDOR, tal cual", "Folio W4K7 · Le falta un pago.", texto(ResultadoYaLlegoPagado.FaltaUnPago("Le falta un pago.")))
        assertEquals("Folio W4K7 · Este pedido ya no está en la lista", texto(ResultadoYaLlegoPagado.YaNoEsta))
        // Los que ya dicen cuál es no lo repiten.
        assertEquals("No sé cómo quedó el pedido W4K7: no lo cobres y revisa con el gerente", texto(ResultadoYaLlegoPagado.Desconocido))
        assertEquals("Folio W4K7 · No se pudo confirmar si ya llegó: vuelve a tocar «Ya llegó» o búscalo en «Por entregar»", texto(ResultadoYaLlegoPagado.SinRespuesta))
        assertEquals("No se pudo abrir el pedido W4K7: intenta de nuevo", texto(ResultadoYaLlegoPagado.Rechazo))
        assertEquals("Folio W4K7 · Ese PIN ya no autoriza esta acción", texto(ResultadoYaLlegoPagado.NoSirveElPin("Ese PIN ya no autoriza esta acción")))
        assertEquals(
            "Folio W4K7 · Tu puesto ya no puede recibir pedidos en línea: toca «Ya llegó» otra vez y un gerente pone su PIN",
            texto(ResultadoYaLlegoPagado.SinPermiso, conPin = true),
        )
        assertEquals("sin el PIN de gerente el botón ya no está", "Folio W4K7 · Tu puesto ya no puede recibir pedidos en línea", texto(ResultadoYaLlegoPagado.SinPermiso))
    }

    @Test
    fun `P1 dos renglones con el mismo folio no se confunden al buscar`() {
        val cargados = lista(listOf(guardado("g1"), pagado("o1")))
        val delServidor = lista(listOf(pagado("o1"), pagado("o2"), guardado("g1"), guardado("g2")))
        assertEquals(listOf("g:g1", "p:o1", "p:o2", "g:g2"), guardadosAVer(cargados, delServidor, "w4k7").map { it.clave })
    }
}
