package com.avoqado.pos.kds.domain

import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.data.network.nuncaSalio
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.core.domain.textoDePlan
import com.avoqado.pos.kds.data.KdsHttpException
import com.avoqado.pos.printing.routing.StationInfo
import java.io.IOException

// Reglas PURAS de la pantalla de cocina (etapa 3, fase 3.3). Espejo EXACTO de `KDSReglas.swift` de avoqado-ios:
// mismos nombres, mismos casos, mismos textos. El servidor (fase 3.1) es la autoridad; esto sólo decide qué enseñar
// para no ofrecer lo que va a rechazar.

// MARK: - Prender la pantalla desde la tablet (espejo de `estadoDeCasilla` del dashboard, fase 3.2)

data class EntradaDeCasilla(
    /** `PrintConfig.kitchenDisplayOpenToClients`: la puerta de lanzamiento (fase 3.6). */
    val abiertaAClientes: Boolean,
    val esSuperadmin: Boolean,
    /** `RoleManager.canManagePrinters` — `printers:manage` (decisión D-B). */
    val puedeConfigurar: Boolean,
    /** `PlanManager.hasFeature("KITCHEN_DISPLAY")` — Pro (decisión D-A). */
    val tieneAccesoPro: Boolean,
    /** `StationInfo.hasKitchenDisplay`: EFECTIVO (casilla Y plan), tal como lo manda el servidor. */
    val prendida: Boolean,
)

enum class MotivoSoloApagar { PLAN, LANZAMIENTO }

/** Qué ve y qué puede hacer quien mira la pantalla de UNA estación. */
sealed interface EstadoDeCasilla {
    data object Oculta : EstadoDeCasilla
    data object SoloLectura : EstadoDeCasilla
    data object RequierePro : EstadoDeCasilla
    data class SoloApagar(val motivo: MotivoSoloApagar) : EstadoDeCasilla
    data class Editable(val soloAvoqado: Boolean) : EstadoDeCasilla
}

/**
 * El MISMO cuerpo que `estadoDeCasilla` del dashboard: prender pasa por la puerta de lanzamiento y por el plan; apagar
 * siempre se puede. ⚠️ En la tablet `prendida` llega EFECTIVA (casilla Y plan), así que `SoloApagar(PLAN)` no se alcanza
 * desde aquí: un negocio que bajó de plan ve `RequierePro` y apaga desde el dashboard. El caso se conserva para que el
 * espejo sea literal.
 */
fun estadoDeCasilla(e: EntradaDeCasilla): EstadoDeCasilla {
    if (e.esSuperadmin) return EstadoDeCasilla.Editable(soloAvoqado = !e.abiertaAClientes)
    if (!e.abiertaAClientes) {
        return if (e.prendida && e.puedeConfigurar) {
            EstadoDeCasilla.SoloApagar(MotivoSoloApagar.LANZAMIENTO)
        } else {
            EstadoDeCasilla.Oculta
        }
    }
    if (!e.puedeConfigurar) return EstadoDeCasilla.SoloLectura
    if (!e.tieneAccesoPro) {
        return if (e.prendida) EstadoDeCasilla.SoloApagar(MotivoSoloApagar.PLAN) else EstadoDeCasilla.RequierePro
    }
    return EstadoDeCasilla.Editable(soloAvoqado = false)
}

fun puedePrender(estado: EstadoDeCasilla, prendida: Boolean): Boolean = !prendida && estado is EstadoDeCasilla.Editable

fun puedeApagar(estado: EstadoDeCasilla, prendida: Boolean): Boolean =
    prendida && (estado is EstadoDeCasilla.Editable || estado is EstadoDeCasilla.SoloApagar)

// MARK: - Estaciones

/** Las que una tablet de cocina puede elegir. «No lleva comanda» no entra: nunca tiene pantalla. */
fun estacionesParaElegir(estaciones: List<StationInfo>): List<StationInfo> =
    estaciones.filter { it.active && it.sendsComanda }.sortedWith(compareBy<StationInfo>({ it.displayOrder }, { it.name }))

/** La estación guardada en ESTE aparato, si todavía existe y está activa. Si no, la tablet vuelve a preguntar. */
fun estacionElegida(guardada: String?, estaciones: List<StationInfo>): StationInfo? =
    guardada?.let { id -> estaciones.firstOrNull { it.id == id && it.active } }

/**
 * La etiqueta de una comanda en el tablero de `elegida`: nada si es suya; «Sin estación» si el servidor no la repartió
 * (sale en todas); el nombre de la otra estación si llegó porque esa ya no tiene pantalla activa.
 */
fun etiquetaDeEstacion(printStationId: String?, elegida: String, estaciones: List<StationInfo>): String? =
    when (printStationId) {
        elegida -> null
        null -> TextosDeCocina.SIN_ESTACION
        else -> estaciones.firstOrNull { it.id == printStationId }?.name ?: TextosDeCocina.SIN_ESTACION
    }

// MARK: - Tablero

/** El tope del servidor (`KDS_LIST_MAX` y `KDS_BUMP_BATCH_MAX`). */
const val TOPE_DEL_TABLERO = 100

/**
 * «Marcar todas listas»: nunca un delivery que nadie ha aceptado (terminarlo le diría «listo» a Uber), ni uno con un producto que
 * la app de reparto no ha confirmado si quitó (al salir se pierde el reintento: ésa se marca una por una, con su aviso).
 */
fun idsParaMarcarTodas(comandas: List<KDSOrder>, avisando: Set<String>): List<String> =
    comandas.filterNot { it.needsAcceptance || it.preparationVersion == 1 || esperaALaApp(it, avisando) }.map { it.id }.take(TOPE_DEL_TABLERO)

// MARK: - D17: la comanda con tiempos sale cuando la cocina termina

/**
 * La cocina ya terminó su parte de una comanda por producto (v1): ningún producto tiene algo retenido, pendiente ni
 * preparando. Espejo de `cocinaTermino` del SERVIDOR. Una comanda vieja (v0) o con un producto sin avance no cuenta, ni la que la caja
 * canceló y espera su «Enterado» (hz:0555ee15:D28).
 */
fun terminadaEnCocina(comanda: KDSOrder): Boolean =
    comanda.preparationVersion == 1 && !comanda.cancelNotice && comanda.items.isNotEmpty() &&
        comanda.items.all { item -> item.preparation?.let { it.unfinished == 0 } == true }

/**
 * Lo que el tablero ya no enseña (D17, founder 20-nov): lo que la cocina terminó pasa a «Recientes». Sólo si el SERVIDOR
 * hace lo mismo (`kitchenDoneVersion`): contra uno viejo, esconderla la dejaba sin «Deshacer» (Codex r1 #7).
 */
fun sinTerminadasEnCocina(comandas: List<KDSOrder>, capacidades: PreparationCapabilities): List<KDSOrder> =
    if (capacidades.kitchenDoneVersion >= 1) comandas.filterNot(::terminadaEnCocina) else comandas

// MARK: - hz:74e85c6b:D2: la comanda que llegó tarde a esta pantalla

private val KDSOrderItem.porPreparar: Int get() = if (removedAt != null) 0 else preparation?.let { it.PENDING + it.PREPARING } ?: 0

/** El letrero dura mientras falte preparar algo de lo que llegó tarde. Lo retenido no cuenta: eso no lo ha hecho nadie. */
fun llegoTarde(comanda: KDSOrder): Boolean =
    comanda.items.any { it.tardia && (it.porPreparar > 0 || it.preparation == null && it.removedAt == null) }

/**
 * Al volver internet, la copia del SERVIDOR reemplaza a la [tarjeta] que llegó tarde por el WiFi, y no sabe a qué hora se mandó (la suya es la
 * de cuando se sincronizó) ni que llegó tarde. Con tiempos, la marca va sólo en los productos que llegaron tarde.
 */
fun KDSOrder.comoLlegoTarde(tarjeta: KDSOrder): KDSOrder {
    val tarde = tarjeta.items.filter { it.tardia }.map { it.externalId }
    return copy(createdAt = minOf(createdAt, tarjeta.createdAt), items = items.map { it.copy(tardia = preparationVersion != 1 || it.externalId in tarde) })
}

/** Lo que «Terminar comanda» de una que llegó tarde no toca: sigue esperando que lo liberen. */
fun enEsperaDeLiberar(comanda: KDSOrder): Int = comanda.items.sumOf { if (it.removedAt != null) 0 else it.preparation?.HELD ?: 0 }

// MARK: - hz:6ee38407:D2 «Terminar comanda» (la del SERVIDOR, sólo con internet)

/** El botón es sólo este estado; el texto de cada gris lo pone la tarjeta. */
enum class BotonTerminar { OCULTO, GRIS_SIN_RED, GRIS_PENDIENTE, HABILITADO }

/**
 * hz:74e85c6b:D2: la que llegó tarde puede estar hecha con el papel, y sin internet cerrarla era producto por producto: se termina aquí mismo,
 * con los avances de siempre (`KDSViewModel.terminarComanda`). Con internet, la que ya es del SERVIDOR la termina él. La que llegó a tiempo no.
 */
fun seTerminaAqui(comanda: KDSOrder, sinConexion: Boolean): Boolean = (sinConexion || esLocal(comanda.id)) &&
    comanda.items.any { it.tardia } && comanda.items.any { it.porPreparar > 0 }

/**
 * Se enseña en una comanda con tiempos del SERVIDOR (regla C: una `lan:` no tiene id que terminar), sin reparto por aceptar, con algo
 * vigente sin terminar, a quien puede marcar listo y si el SERVIDOR lo sabe hacer. En gris sin red, o si algo de la comanda espera
 * sincronizarse: así un avance encolado nunca se reproduce encima del «Terminar». La excepción es [seTerminaAqui]. Con `cancelNotice` es el
 * mismo botón, que dice «Enterado».
 */
fun botonTerminar(comanda: KDSOrder, capacidades: PreparationCapabilities, puedeMarcarListo: Boolean, sinConexion: Boolean): BotonTerminar {
    if (seTerminaAqui(comanda, sinConexion)) return if (puedeMarcarListo && capacidades.enabled) BotonTerminar.HABILITADO else BotonTerminar.OCULTO
    val algoSinTerminar = comanda.items.any { it.removedAt == null && (it.preparation?.unfinished ?: 0) > 0 }
    if (comanda.preparationVersion != 1 || esLocal(comanda.id) || comanda.needsAcceptance || !(algoSinTerminar || comanda.cancelNotice) ||
        !puedeMarcarListo || !capacidades.enabled || capacidades.finishVersion < 1) return BotonTerminar.OCULTO
    if (sinConexion) return BotonTerminar.GRIS_SIN_RED
    if (comanda.items.any { it.pendingPreparation }) return BotonTerminar.GRIS_PENDIENTE
    return BotonTerminar.HABILITADO
}

/** Regla F: lo que «Terminar» no toca (retenido de un producto de varias estaciones: lo libera la caja en todas), por nombre. */
fun porLiberarEnCaja(comanda: KDSOrder): List<String> = comanda.items
    .filter { it.removedAt == null && (it.stationCount ?: 1) > 1 && (it.preparation?.HELD ?: 0) > 0 }.map { it.productName }.distinct()

// MARK: - KDS 3.6: los tiempos de una mesa

/** Los platillos de UN tiempo de la tarjeta. [tiempo] `null` = sin encabezado. */
data class GrupoDeTiempo(val tiempo: String?, val items: List<KDSOrderItem>)

/**
 * Los platillos agrupados por tiempo. Sin ningún tiempo ⇒ un grupo sin encabezado: la venta de mostrador se ve como
 * siempre. Con tiempos, lo que no trae va bajo «Inmediato» (el mismo nombre del «¡MARCHAR Inmediato!» del papel) y va
 * PRIMERO — es lo que la cocina prepara ya (QA 29-sep: salía al final si se agregaba al último); los demás tiempos, en el
 * orden en que aparece cada uno.
 */
fun gruposPorTiempo(items: List<KDSOrderItem>): List<GrupoDeTiempo> {
    if (items.any { it.serviceCourse != null }) {
        return items.groupBy { it.serviceCourse?.label ?: it.course ?: TextosDeCocina.INMEDIATO }
            .map { (name, rows) -> GrupoDeTiempo(name, rows) }
            .sortedBy { group -> group.items.minOf { item ->
                if (item.serviceCourse?.kind == "IMMEDIATE" || item.serviceCourse == null && item.course == null) Int.MIN_VALUE
                else item.serviceCourse?.sortOrder ?: Int.MAX_VALUE
            } }
    }
    if (items.none { it.course != null }) return listOf(GrupoDeTiempo(null, items))
    return items.groupBy { it.course ?: TextosDeCocina.INMEDIATO }.map { (tiempo, suyos) -> GrupoDeTiempo(tiempo, suyos) }
        .sortedByDescending { it.tiempo == TextosDeCocina.INMEDIATO }
}

// MARK: - Etapa 3 del KDS (3.5, D9): la mezcla por folio

/** Prefijo del id sintético de una comanda que SÓLO está en este aparato (llegó por WiFi y el servidor aún no la manda). */
const val ID_LAN = "lan:"

fun esLocal(id: String): Boolean = id.startsWith(ID_LAN)

fun KdsTicketLocal.aKDSOrder(): KDSOrder = KDSOrder(
    id = ID_LAN + sourceKey,
    orderId = null,
    orderNumber = orderNumber,
    orderType = orderType,
    items = items,
    createdAt = recibidaEnMillis,
    status = KDSOrderStatus.NEW,
    sourceKey = sourceKey,
    printStationId = stationId,
    preparationVersion = if (items.any { it.serviceCourse?.preparationVersion == 1 }) 1 else 0,
    nota = nota,
)

/**
 * `servidor ∪ locales` por folio: la copia del servidor GANA (la local se descarta); las locales sin copia del servidor
 * se muestran con id `lan:<folio>`; los folios marcados LISTO sin red (`listaEnMillis != null`) NO se muestran aunque el
 * servidor los devuelva (hasta que deje de devolverlos o venzan las 12 h). Se llama en cada consulta buena, cuando llega
 * una comanda por WiFi y cuando falla la consulta (sin red se muestra lo guardado). PURA; espejo de `KDSReglas.juntarPorFolio`.
 */
fun juntarPorFolio(servidor: List<KDSOrder>, locales: List<KdsTicketLocal>): List<KDSOrder> {
    val listas = locales.filter { it.listaEnMillis != null }.map { it.sourceKey }.toSet()
    val delServidor = servidor.filterNot { it.sourceKey != null && it.sourceKey in listas }
    val foliosDelServidor = servidor.mapNotNull { it.sourceKey }.toSet()
    val soloLocales = locales.filter { it.listaEnMillis == null && it.sourceKey !in foliosDelServidor }.map { it.aKDSOrder() }
    return (delServidor + soloLocales).sortedBy { it.createdAt }
}

/**
 * hz:6ee38407:D2 regla D: los folios que sólo están en este aparato (llegaron por el WiFi, sin marcar LISTO) y que el SERVIDOR dice que
 * la cocina ya cerró en la última hora (`cerradasRecientes`). Esas copias se retiran: otra pantalla terminó la comanda.
 */
fun foliosLocalesCerrados(locales: List<KdsTicketLocal>, cerradasRecientes: Collection<String>): Set<String> {
    val cerradas = cerradasRecientes.toSet()
    return locales.filter { it.listaEnMillis == null && it.sourceKey in cerradas }.mapTo(mutableSetOf()) { it.sourceKey }
}

/**
 * hz:6ee38407:D4: las copias del WiFi que se ven (sin `listaEnMillis`) cuyo folio el SERVIDOR no devolvió en la última lectura. La
 * tablet pregunta por ellas en la vuelta del sondeo y el SERVIDOR contesta cuáles ya cerró, sin ventana de tiempo (la copia vive
 * 12 h y el barrido de las 4 a. m. cierra cientos a la vez). Hasta [max]: el SERVIDOR no acepta más por pregunta.
 */
fun foliosPorPreguntar(
    locales: List<KdsTicketLocal>,
    delServidor: List<KDSOrder>,
    inicio: Int = 0,
    max: Int = 100,
    maxCaracteres: Int = 6_000,
): List<String> {
    val devueltos = delServidor.mapNotNullTo(mutableSetOf()) { it.sourceKey }
    val candidatos = locales.filter { it.listaEnMillis == null && it.sourceKey !in devueltos }.map { it.sourceKey }.distinct()
    if (candidatos.isEmpty()) return emptyList()
    // Codex r1 #4: rota desde [inicio] (con más de [max] copias, las de atrás también se preguntan).
    val desde = Math.floorMod(inicio, candidatos.size)
    val enOrden = candidatos.drop(desde) + candidatos.take(desde)
    // Codex r1 #5: el SERVIDOR (Node) rechaza más de 16 KB de encabezado; los folios no pasan de [maxCaracteres] ya codificados.
    val pedidos = mutableListOf<String>()
    var largo = 0
    for (folio in enOrden) {
        largo += java.net.URLEncoder.encode(folio, "UTF-8").length + "&folios=".length
        if (largo > maxCaracteres || pedidos.size == max) break
        pedidos += folio
    }
    return pedidos
}

// MARK: - Errores: sin red es un ESTADO, no un error rojo

/** [deDeshacer]: el porqué de un «Deshacer»; en la barra del tablero se quita al cambiar de estación. */
data class AvisoDeCocina(val texto: String, val esError: Boolean, val deDeshacer: Boolean = false)

enum class AccionDeCocina(val sinRed: String, val generico: String) {
    LISTO("Sin conexión: la comanda sigue pendiente. Márcala cuando vuelva la red.", "No se pudo marcar la comanda como lista."),
    // D17 (Codex r18 #6): sin respuesta no se sabe si el servidor alcanzó a regresarla; no se afirma que no.
    DESHACER("Sin conexión: no se pudo confirmar si la comanda regresó. Revisa el tablero cuando vuelva la red.", "No se pudo regresar la comanda."),
    MARCAR_TODAS("Sin conexión: las comandas siguen pendientes. Inténtalo cuando vuelva la red.", "No se pudieron marcar las comandas."),
    RECIENTES("Sin conexión: no se pueden ver las recientes. Inténtalo cuando vuelva la red.", "No se pudieron cargar las recientes."),
    PANTALLA("Sin conexión: la pantalla no cambió. Inténtalo cuando vuelva la red.", "No se pudo cambiar la pantalla."),
}

/** Códigos con que el servidor rechaza PRENDER una pantalla (fase 3.1, `assertPuedePrenderPantalla`). */
const val RECHAZO_NO_LANZADA = "KITCHEN_DISPLAY_NOT_RELEASED"
const val RECHAZO_REQUIERE_PRO = "KITCHEN_DISPLAY_REQUIRES_PRO"

/** Sin red o sin servidor (un 502-504 del proxy no dice nada del negocio). */
fun esSinRed(error: Throwable): Boolean = error is IOException || (error is KdsHttpException && error.status in 502..504)

/** Seguro no le llegó a nadie: no conectó, o la sesión venció y sin red no se pudo renovar (el SERVIDOR la regresó sin hacer nada). */
internal fun noLlego(e: Throwable): Boolean = nuncaSalio(e) || e is SesionSinRenovar

/** @param plan el plan que trae la pantalla de cocina (`PlanManager.requiredTierLabel("KITCHEN_DISPLAY")`). */
fun avisoDeFallo(error: Throwable, accion: AccionDeCocina, plan: String = PlanTier.PRO.displayLabel): AvisoDeCocina = when {
    esSinRed(error) -> AvisoDeCocina(accion.sinRed, esError = false)
    error is KdsHttpException && error.codigo == RECHAZO_NO_LANZADA -> AvisoDeCocina(TextosDeCocina.NO_LANZADA, esError = false)
    error is KdsHttpException && error.codigo == RECHAZO_REQUIERE_PRO -> AvisoDeCocina(TextosDeCocina.requierePlan(plan), esError = false)
    error is KdsHttpException -> AvisoDeCocina(error.message ?: accion.generico, esError = true)
    else -> AvisoDeCocina(accion.generico, esError = true)
}

// MARK: - Textos (los MISMOS en `KDSReglas.swift`; los de la casilla, los del dashboard 3.2)

object TextosDeCocina {
    const val SIN_CONEXION = "Sin conexión: la pantalla se pone al día cuando vuelva la red"
    /** «Listo» sin respuesta de una que ya no se ve aquí: pudo terminarse, cancelarse o quedar en otra página. */
    const val LISTO_SIN_CONFIRMAR = "No se pudo confirmar «Listo». Revisa el tablero y «Recientes»."
    /** 3.5, D11: sin internet pero con el receptor del WiFi vivo — la pantalla sigue recibiendo. */
    const val SIN_INTERNET_CON_WIFI = "Sin internet: recibiendo por el WiFi del local"
    /** Mientras llega la config por primera vez: nunca se afirma «no hay estaciones» antes de saberlo. */
    const val CARGANDO = "Cargando estaciones…"
    const val SIN_ESTACION = "Sin estación"
    /** 3.6: el encabezado de los platillos sin tiempo en una mesa con tiempos. */
    const val INMEDIATO = "Inmediato"
    const val ELEGIR_TITULO = "¿Qué estación es esta pantalla?"
    const val ELEGIR_DETALLE = "Cada pantalla enseña sólo las comandas de su estación. Se guarda en este aparato."
    const val ELEGIDA_YA_NO_EXISTE = "La estación que tenías elegida ya no existe o se desactivó. Elige otra."
    const val SIN_ESTACIONES = "No hay estaciones para elegir. Créalas en el dashboard, en Impresoras y estaciones › Estaciones."
    const val CON_PANTALLA = "Con pantalla"
    const val SIN_PANTALLA = "Sin pantalla"
    const val SOLO_QUIEN_CONFIGURA = "Sólo quien configura impresoras puede prenderla: el gerente, el administrador o el dueño."
    fun requierePlan(plan: String) = textoDePlan(plan) { "La pantalla de cocina es del plan $it." }
    const val PIDE_MEJORAR = "Pídele al dueño que mejore el plan."
    const val SOLO_AVOQADO_INSIGNIA = "Sólo Avoqado"
    const val SOLO_AVOQADO = "Sólo Avoqado la ve: la pantalla todavía no está abierta a clientes."
    const val PILOTO = "Avoqado la prendió como prueba. Puedes apagarla."
    const val NO_LANZADA = "La pantalla de cocina todavía no está disponible para clientes. Pídele a Avoqado que la active."
    const val CAMBIAR_ESTACION = "Cambiar de estación"
    const val LISTO = "Listo"
    const val RECIENTES = "Recientes"
    const val RECIENTES_LEYENDO = "Leyendo…"
    const val RECIENTES_DETALLE = "Lo que se marcó como listo en la última hora"
    const val RECIENTES_VACIO = "Nada se marcó como listo en la última hora."
    const val DESHACER = "Deshacer"
    const val MARCAR_TODAS = "Marcar todas listas"
    const val MARCAR_TODAS_TITULO = "¿Marcar todas como listas?"
    const val SIN_COMANDAS = "Sin comandas pendientes"
    const val AJUSTES_TITULO = "Configuración de cocina"
    const val SONIDO = "Sonido al llegar una comanda"
    const val SONIDO_DETALLE = "Suena cuando entra una comanda nueva"
    const val LETRA_GRANDE = "Letra grande"
    const val LETRA_GRANDE_DETALLE = "Agranda el texto de las comandas"
    const val PRENDER = "Prender pantalla"
    const val APAGAR = "Apagar pantalla"
    const val SIN_IMPRESORA_AL_PRENDER = "Como no tiene impresora, sólo saldrán en papel si la pantalla no contesta."
    const val APAGAR_SIN_IMPRESORA = "Las comandas dejan de llegar a la pantalla y vuelven a salir en la impresora de cocina de la caja."
    const val ENTENDIDO = "Entendido"
    fun avisosPorLeer(n: Int) = if (n == 1) "Hay 1 aviso más" else "Hay $n avisos más"
    const val CANCELAR = "Cancelar"
    /** hz:74e85c6b:D2: se mandó cuando esta pantalla no estaba; puede que ya la hayan hecho con el papel. */
    const val LLEGO_TARDE = "Llegó tarde · revisa si ya se preparó"
    private fun quedanEnEspera(n: Int) = if (n == 1) "Queda 1 en espera de liberar." else "Quedan $n en espera de liberar."
    fun terminarTardeDetalle(enEspera: Int) = "Lo pendiente y lo que se está preparando queda listo." + if (enEspera == 0) "" else " " + quedanEnEspera(enEspera)
    fun terminadaTarde(enEspera: Int) = if (enEspera == 0) COMANDA_TERMINADA else "Listo. " + quedanEnEspera(enEspera)
    // hz:6ee38407:D2 «Terminar comanda»
    const val TERMINAR_COMANDA = "Terminar comanda"
    const val ENTERADO = "Enterado"
    const val ENTERADO_SIN_RED = "Sin conexión: quítala cuando regrese la red"
    const val TERMINAR_SIN_RED = "Sin conexión: márcala producto por producto o espera a que regrese la red"
    const val TERMINAR_PENDIENTE = "Espera a que se sincronice"
    const val TERMINAR_DETALLE = "Todo lo que falta queda listo, también lo que espera su tiempo."
    const val TERMINAR = "Terminar"
    const val COMANDA_TERMINADA = "Comanda terminada"
    const val TERMINAR_INCIERTO = "No se pudo confirmar. Revisa el tablero cuando vuelva la red."
    const val TERMINAR_CAMBIO = "La comanda cambió. Revisa el tablero."
    /** #6: un avance de una comanda cuyo «Terminar» va al SERVIDOR (también desde «Servicio y entregas» del mismo aparato). */
    const val TERMINANDO = "Se está terminando esta comanda. Espera la respuesta."
    /** La mesa si la tiene («Mesa 3», como la píldora de la tarjeta); si no, su folio como el encabezado («#123»). */
    fun terminarTitulo(comanda: KDSOrder) =
        "¿Terminar la comanda de ${comanda.orderType.takeIf { it.startsWith("Mesa ") } ?: "#${comanda.orderNumber}"}?"
    fun cajaTieneQueLiberar(nombres: List<String>) = "La caja todavía tiene que liberar: ${nombres.joinToString(", ")}"

    fun sinPantalla(estacion: String) = "$estacion no tiene pantalla de cocina"
    fun prenderPara(estacion: String) = "Prender pantalla para $estacion"
    fun prenderTitulo(estacion: String) = "¿Prender la pantalla de $estacion?"
    fun prenderDetalle(estacion: String) =
        "Las comandas de $estacion van a aparecer en la pantalla de cocina, empezando por las que lleguen desde ahora."
    fun conImpresora(impresora: String) = "También siguen saliendo en la impresora $impresora."
    fun apagarTitulo(estacion: String) = "¿Apagar la pantalla de $estacion?"
    fun apagarConImpresora(impresora: String) =
        "Las comandas dejan de llegar a la pantalla y siguen saliendo en la impresora $impresora."
    fun apagarEstacion(estacion: String) = "Apagar la pantalla de $estacion"
    fun prendida(estacion: String) = "Pantalla de $estacion prendida"
    fun apagada(estacion: String) = "Pantalla de $estacion apagada"
    fun vacioDe(estacion: String) = "Las comandas nuevas de $estacion aparecen aquí"
    fun marcarTodasDetalle(n: Int, estacion: String) =
        if (n == 1) "La comanda de $estacion sale de la pantalla. Si te equivocas, la regresas desde «Recientes»."
        else "Las $n comandas de $estacion salen de la pantalla. Si te equivocas, las regresas desde «Recientes»."
    /**
     * Título y detalle de «Marcar todas listas». Si alguna comanda se queda en la pantalla, dice cuántas entran y cuáles son
     * (hz:f9598584:D11). Sin «2 de 5»: el tablero viene por páginas de hasta 100 y ese total mentiría.
     */
    fun preguntaMarcarTodas(comandas: List<KDSOrder>, estacion: String, avisando: Set<String>): Pair<String, String> {
        val n = idsParaMarcarTodas(comandas, avisando).size
        return when {
            n == comandas.size -> MARCAR_TODAS_TITULO to marcarTodasDetalle(n, estacion)
            // Una en duda también trae «Listo»: decir «las que traen el botón» sería falso.
            comandas.any { esperaALaApp(it, avisando) } -> (if (n == 1) "¿Marcar 1 comanda como lista?" else "¿Marcar $n comandas como listas?") to
                "Las que esperan respuesta de la app de reparto se quedan en la pantalla. Si te equivocas, las regresas desde «$RECIENTES»."
            n == 1 -> "¿Marcar 1 comanda como lista?" to
                "Es la que trae el botón «$LISTO». El resto se queda en la pantalla. Si te equivocas, la regresas desde «$RECIENTES»."
            else -> "¿Marcar $n comandas como listas?" to
                "Son las que traen el botón «$LISTO». El resto se queda en la pantalla. Si te equivocas, las regresas desde «$RECIENTES»."
        }
    }
    fun marcarN(n: Int) = if (n == 1) "Marcar 1 lista" else "Marcar $n listas"

    /**
     * «100+» al llegar al tope del servidor: sin `X-Total-Count` la tablet no distingue 100 exactas de más de 100, y
     * se prefiere decir de más que esconder comandas en silencio (con exactamente 100 también dice «100+»).
     */
    fun pendientes(n: Int): String = when {
        n >= TOPE_DEL_TABLERO -> "$TOPE_DEL_TABLERO+ pendientes"
        n == 1 -> "1 pendiente"
        else -> "$n pendientes"
    }
}

/** Priority is independent from age and acknowledgment; keep the original clock. */
fun priorizarUrgentes(orders: List<KDSOrder>): List<KDSOrder> = orders.sortedWith(
    compareByDescending<KDSOrder> { it.items.any { item -> item.preparation?.urgent == true } }
        .thenBy { it.createdAt }.thenBy { it.id })
