package com.avoqado.pos.onlineorders.presentation

import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.onlineorders.domain.DesenlaceDeGuardado
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.RenglonDeGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlegoPagado
import java.math.BigDecimal
import java.time.Instant

/**
 * «Se prepara al llegar» (pedir sin caja prendida): lo PURO de la sección. La pantalla sólo lo pinta.
 * Un guardado nunca suena ni va a cocina: espera a que la clienta llegue y la caja toque «Ya llegó».
 */

/** La sección se ve con guardados en la lista o con su conteo (otra página), aunque `showTile` sea falso. */
fun seccionAlLlegarVisible(lista: ListaPorPagar?): Boolean =
    lista != null && (lista.alLlegar.isNotEmpty() || lista.counts.alLlegar > 0)

/**
 * Las notas de la sección. hz:a5bfc2b4:D1: los que se pidieron para la salida de una clase llevan la suya, y la de siempre sale si alguno
 * no es de salida (o si todavía no hay ninguno cargado). hz:be9ff982:D1: con alguno ya pagado en línea, ésa no manda cobrarlos.
 */
fun notasDeAlLlegar(guardados: List<GuardadoParaCaja>): List<String> = listOfNotNull(
    (if (guardados.any { it.orderId != null }) TextosPedidosEnLinea.NOTA_AL_LLEGAR_CON_PAGADOS else TextosPedidosEnLinea.NOTA_AL_LLEGAR)
        .takeIf { guardados.isEmpty() || guardados.any { it.salida == null } },
    TextosPedidosEnLinea.NOTA_DE_SALIDA.takeIf { guardados.any { it.salida != null } },
)

/** El filtro local: la misma regla que [filtrarFolios] (3 letras o más, sin tildes ni mayúsculas, por folio o nombre). */
fun filtrarGuardados(lista: List<GuardadoParaCaja>, texto: String): List<GuardadoParaCaja> {
    val nombre = normalizar(texto).trim()
    val folio = nombre.replace("-", "").replace(" ", "")
    if (folio.length < 3) return lista
    return lista.filter { normalizar(it.folio).contains(folio) || normalizar(it.nombre.orEmpty()).contains(nombre) }
}

/**
 * Lo que se ve con una búsqueda: lo cargado que coincide (nunca se pierde una coincidencia local) más lo que encontró el SERVIDOR,
 * sin repetir renglón (`clave`). Sin búsqueda (menos de 3 letras), la lista cargada tal cual.
 */
fun guardadosAVer(lista: ListaPorPagar?, coincidencias: ListaPorPagar?, texto: String): List<GuardadoParaCaja> {
    val cargados = lista?.alLlegar.orEmpty()
    val locales = filtrarGuardados(cargados, texto)
    if (locales === cargados || coincidencias == null) return locales
    val vistos = locales.mapTo(HashSet()) { it.clave }
    return locales + coincidencias.alLlegar.filter { vistos.add(it.clave) }
}

/** Codex r2: UN «Ya llegó» a la vez por pantalla. Su llave lleva el guardado (sólo su botón dice «Abriendo…»). */
internal const val LLAVE_YA_LLEGO = "ya-llego:"

fun llaveDeYaLlego(guardadoId: String) = LLAVE_YA_LLEGO + guardadoId

/** Mientras uno va en camino se apagan los demás «Ya llegó», «Cancelar pedido», «Cobrar $X» y el «Cobrar» de los folios. */
fun hayYaLlegoEnCurso(ocupados: Set<String>): Boolean = ocupados.any { it.startsWith(LLAVE_YA_LLEGO) }

/** «No encontramos»: sin red o con la copia del aparato (`guardadoHaceMin`) sólo el texto de sin conexión (Codex r3 #1). */
fun ayudaSinResultados(sinConexion: Boolean, lista: ListaPorPagar): String =
    if (sinConexion || lista.guardadoHaceMin != null) TextosPedidosEnLinea.SIN_RESULTADOS_SIN_CONEXION else TextosPedidosEnLinea.SIN_RESULTADOS_AYUDA

fun textoDeYaLlego(ocupado: Boolean, sinConexion: Boolean): String = when {
    ocupado -> TextosPedidosEnLinea.ABRIENDO
    sinConexion -> TextosPedidosEnLinea.NECESITA_CONEXION
    else -> TextosPedidosEnLinea.YA_LLEGO
}

/** «Ya llegó» sólo con red, con permiso, sin otro toque en curso y en un guardado que sigue vivo (sin desenlace). */
fun yaLlegoHabilitado(g: GuardadoParaCaja, puede: Boolean, sinConexion: Boolean, ocupado: Boolean): Boolean =
    puede && !sinConexion && !ocupado && g.desenlace == null

/**
 * La etiqueta de la tarjeta; null = ninguna. hz:be9ff982:D1: uno ya pagado en línea dice cómo va su pago, también vencido (lo demás lo dice
 * [TextosPedidosEnLinea.VENCIO_PAGADO]); cancelado, sólo eso.
 */
fun etiquetaDe(g: GuardadoParaCaja): String? = when {
    g.desenlace == DesenlaceDeGuardado.CANCELADO -> TextosPedidosEnLinea.CANCELADO
    g.orderId != null -> if (g.pagado) TextosPedidosEnLinea.PAGADO else TextosPedidosEnLinea.CONFIRMANDO_PAGO_AL_LLEGAR
    g.desenlace == DesenlaceDeGuardado.VENCIDO -> TextosPedidosEnLinea.VENCIO
    else -> null
}

fun nombreDelRenglon(r: RenglonDeGuardado): String = r.nombre ?: TextosPedidosEnLinea.PRODUCTO_YA_NO_DISPONIBLE

/** El texto `antes`/`ahora` del SERVIDOR como dinero («90.00» → «$90.00»). Sólo para mostrar: lo que se reenvía es el texto tal cual. */
internal fun pesosDelServidor(texto: String): String =
    runCatching { formatMoney(BigDecimal(texto.trim()).toDouble()) }.getOrDefault("$$texto")

fun textoDeCambioDeTotal(c: ResultadoYaLlego.CambioDeTotal): String {
    val ahora = pesosDelServidor(c.ahora)
    if (c.fichaInactiva) return TextosPedidosEnLinea.fichaInactiva(ahora)
    val razones = c.quitar.mapNotNull { TextosPedidosEnLinea.RAZONES_DE_CAMBIO[it] }
    val razon = if (razones.isEmpty()) TextosPedidosEnLinea.CAMBIO_UN_PRECIO else razones.joinToString(" y ")
    return TextosPedidosEnLinea.cambioDeTotal(ahora, pesosDelServidor(c.antes), razon)
}

/**
 * El aviso de cada desenlace de «Ya llegó». null = no avisa: [ResultadoYaLlego.Cobrar] abre el cobro y el cambio de total va en su diálogo.
 * [ahora]: la hora del SERVIDOR, para decir cuándo sale uno que espera.
 */
fun textoDeDesenlace(r: ResultadoYaLlego, folio: String, ahora: Instant = Instant.now()): String? = when (r) {
    is ResultadoYaLlego.Cobrar, is ResultadoYaLlego.CambioDeTotal -> null
    is ResultadoYaLlego.Entregar -> if (r.enCero) TextosPedidosEnLinea.nadaPorCobrar(r.folio) else TextosPedidosEnLinea.YA_QUEDO_PAGADO
    is ResultadoYaLlego.EnEspera -> TextosPedidosEnLinea.pagadoSaleSola(r.sale?.let { cuandoSale(it, ahora) })
    ResultadoYaLlego.YaEntregado -> TextosPedidosEnLinea.YA_SE_ENTREGO
    ResultadoYaLlego.SeCancelo -> TextosPedidosEnLinea.SE_CANCELO
    ResultadoYaLlego.Vencido -> TextosPedidosEnLinea.VENCIO_COBRALO
    is ResultadoYaLlego.NoDisponible ->
        if (r.productos.isEmpty()) TextosPedidosEnLinea.UNO_YA_NO_DISPONIBLE else TextosPedidosEnLinea.yaNoHay(r.productos)
    ResultadoYaLlego.NoSePuede -> TextosPedidosEnLinea.NO_SE_PUEDE_CONVERTIR
    ResultadoYaLlego.Desconocido -> TextosPedidosEnLinea.noSeComoQuedo(folio)
    ResultadoYaLlego.YaNoEsta -> TextosPedidosEnLinea.YA_NO_ESTA_EN_LA_LISTA
    ResultadoYaLlego.SinRespuesta -> TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA
    ResultadoYaLlego.SinPermiso -> TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO
    is ResultadoYaLlego.Rechazo -> TextosPedidosEnLinea.noSePudoAbrir(folio)
    // Permisos 4e-1 (hz:1c2e2347:D7): el texto del SERVIDOR; pedir el PIN otra vez es de la pantalla.
    is ResultadoYaLlego.NoSirveElPin -> r.texto
}

/**
 * hz:be9ff982:D1: el aviso de cada desenlace de «Ya llegó» de uno ya pagado en línea, siempre con su folio: pueden ir varios a la vez. Ninguno
 * invita a cobrar. [conPin]: el PIN de gerente está prendido.
 */
fun textoDelPagado(r: ResultadoYaLlegoPagado, folio: String, conPin: Boolean): String = when (r) {
    ResultadoYaLlegoPagado.Entregar -> TextosPedidosEnLinea.YA_ESTA_PAGADO
    ResultadoYaLlegoPagado.YaEntregado -> TextosPedidosEnLinea.YA_SE_ENTREGO
    ResultadoYaLlegoPagado.SeCancelo -> TextosPedidosEnLinea.SE_CANCELO
    ResultadoYaLlegoPagado.Vencido -> TextosPedidosEnLinea.VENCIO_PAGADO
    ResultadoYaLlegoPagado.ConfirmandoPago -> TextosPedidosEnLinea.CONFIRMANDO_PAGO_VUELVE_A_TOCAR
    is ResultadoYaLlegoPagado.FaltaUnPago -> r.mensaje
    ResultadoYaLlegoPagado.YaNoEsta -> TextosPedidosEnLinea.YA_NO_ESTA_EN_LA_LISTA
    ResultadoYaLlegoPagado.Desconocido -> TextosPedidosEnLinea.noSeComoQuedoPagado(folio)
    ResultadoYaLlegoPagado.SinRespuesta -> TextosPedidosEnLinea.NO_SE_PUDO_CONFIRMAR_LLEGADA_DE_PAGADO
    ResultadoYaLlegoPagado.SinPermiso ->
        if (conPin) TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO_PAGADO_CON_PIN else TextosPedidosEnLinea.SIN_PERMISO_YA_LLEGO_PAGADO
    ResultadoYaLlegoPagado.Rechazo -> TextosPedidosEnLinea.noSePudoAbrir(folio)
    is ResultadoYaLlegoPagado.NoSirveElPin -> r.texto
}.let { if (folio in it) it else "${TextosPedidosEnLinea.folio(folio)} · $it" }

/** Permisos 4e-1 (hz:1c2e2347:D7): lo que lee el gerente en el teclado de «Ya llegó»: el total que se acepta y lo que se quita. */
internal fun motivoDeYaLlego(g: GuardadoParaCaja, totalAceptado: String?, quitar: List<String>?): String = TextosPedidosEnLinea.motivoYaLlego(
    g.folio,
    totalAceptado?.let(::pesosDelServidor) ?: formatoPesos(g.totalCents),
    quitar.orEmpty().distinct().sorted().mapNotNull { TextosPedidosEnLinea.BENEFICIO_QUE_SE_QUITA[it] },
)

/** El diálogo «Cambió desde la noche»: el guardado y lo que contestó el SERVIDOR. */
data class CambioPendiente(val guardado: GuardadoParaCaja, val cambio: ResultadoYaLlego.CambioDeTotal)
