package com.avoqado.pos.onlineorders.presentation

import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.onlineorders.domain.GuardadoParaCaja
import com.avoqado.pos.onlineorders.domain.ListaPorPagar
import com.avoqado.pos.onlineorders.domain.RenglonDeGuardado
import com.avoqado.pos.onlineorders.domain.ResultadoYaLlego
import java.math.BigDecimal

/**
 * «Se prepara al llegar» (pedir sin caja prendida): lo PURO de la sección. La pantalla sólo lo pinta.
 * Un guardado nunca suena ni va a cocina: espera a que la clienta llegue y la caja toque «Ya llegó».
 */

/** La sección se ve con guardados en la lista o con su conteo (otra página), aunque `showTile` sea falso. */
fun seccionAlLlegarVisible(lista: ListaPorPagar?): Boolean =
    lista != null && (lista.alLlegar.isNotEmpty() || lista.counts.alLlegar > 0)

/** El filtro local: la misma regla que [filtrarFolios] (3 letras o más, sin tildes ni mayúsculas, por folio o nombre). */
fun filtrarGuardados(lista: List<GuardadoParaCaja>, texto: String): List<GuardadoParaCaja> {
    val nombre = normalizar(texto).trim()
    val folio = nombre.replace("-", "").replace(" ", "")
    if (folio.length < 3) return lista
    return lista.filter { normalizar(it.folio).contains(folio) || normalizar(it.nombre.orEmpty()).contains(nombre) }
}

/**
 * Lo que se ve con una búsqueda: lo cargado que coincide (nunca se pierde una coincidencia local) más lo que encontró el SERVIDOR,
 * sin repetir `guardadoId`. Sin búsqueda (menos de 3 letras), la lista cargada tal cual.
 */
fun guardadosAVer(lista: ListaPorPagar?, coincidencias: ListaPorPagar?, texto: String): List<GuardadoParaCaja> {
    val cargados = lista?.alLlegar.orEmpty()
    val locales = filtrarGuardados(cargados, texto)
    if (locales === cargados || coincidencias == null) return locales
    val vistos = locales.mapTo(HashSet()) { it.guardadoId }
    return locales + coincidencias.alLlegar.filter { vistos.add(it.guardadoId) }
}

/** Codex r2: UN «Ya llegó» a la vez por pantalla. Su llave lleva el guardado (sólo su botón dice «Abriendo…»). */
internal const val LLAVE_YA_LLEGO = "ya-llego:"

fun llaveDeYaLlego(guardadoId: String) = LLAVE_YA_LLEGO + guardadoId

/** Mientras uno va en camino se apagan los demás «Ya llegó», «Revisar», «Cancelar pedido», «Cobrar $X» y el «Cobrar» de los folios. */
fun hayYaLlegoEnCurso(ocupados: Set<String>): Boolean = ocupados.any { it.startsWith(LLAVE_YA_LLEGO) }

/**
 * Codex r2 #6: la búsqueda no contestó; de lo que encontró antes se quita lo que la lista normal ya dice que cambió: su folio ya está en
 * «Por pagar»/«Por entregar» (otra caja lo convirtió), o la sección completa (sin más páginas) ya no lo trae.
 */
fun quitarLoYaConvertido(coincidencias: ListaPorPagar, lista: ListaPorPagar?): ListaPorPagar {
    if (lista == null || !lista.disponible) return coincidencias
    val folios = (lista.porPagar + lista.porEntregar).mapTo(HashSet()) { normalizar(it.orderNumber) }
    val enLaSeccion = lista.alLlegar.mapTo(HashSet()) { it.guardadoId }
    val completa = lista.nextCursors.alLlegar == null
    return coincidencias.copy(alLlegar = coincidencias.alLlegar.filter { g ->
        normalizar(g.folio) !in folios && (!completa || g.guardadoId in enLaSeccion)
    })
}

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

/** El aviso de cada desenlace de «Ya llegó». null = no avisa: [ResultadoYaLlego.Cobrar] abre el cobro y el cambio de total va en su diálogo. */
fun textoDeDesenlace(r: ResultadoYaLlego, folio: String): String? = when (r) {
    is ResultadoYaLlego.Cobrar, is ResultadoYaLlego.CambioDeTotal -> null
    is ResultadoYaLlego.Entregar -> if (r.enCero) TextosPedidosEnLinea.nadaPorCobrar(r.folio) else TextosPedidosEnLinea.YA_QUEDO_PAGADO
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
}

/** El diálogo «Cambió desde la noche»: el guardado y lo que contestó el SERVIDOR. */
data class CambioPendiente(val guardado: GuardadoParaCaja, val cambio: ResultadoYaLlego.CambioDeTotal)
