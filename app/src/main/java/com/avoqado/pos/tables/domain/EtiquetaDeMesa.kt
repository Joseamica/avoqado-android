package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary

private val PALABRA_MESA = Regex("^(mesa|table)(?!\\p{L})[\\s#:.\\-–]*", RegexOption.IGNORE_CASE)
private val DOS_LETRAS = Regex("\\p{L}{2}")

/**
 * Cómo se nombra una mesa en pantalla, comanda y ticket (hz:3a60856a:D4, 27-nov).
 * El número es texto libre: un plano puede tener «Mesa 1» y «Bar 1». Un número o código («5», «A1», «12B») lleva «Mesa»;
 * lo que ya trae una palabra («Bar 1», «Terraza 3») va tal cual; y nunca «Mesa Mesa 1». Igual que tableName() del DASHBOARD.
 */
fun etiquetaDeMesa(numero: String): String {
    val n = numero.trim()
    val sinPalabra = PALABRA_MESA.replace(n, "").ifBlank { n }
    return if (DOS_LETRAS.containsMatchIn(sinPalabra)) sinPalabra else "Mesa $sinPalabra"
}

/**
 * Cuenta con nombre (fichas de barra, 27-nov): cómo se llama una cuenta en pantalla e impresos. Una ficha dice el nombre de su
 * cuenta («Juan»); sin nombre (la abrió un POS viejo o la TPV), su número («Barra 7»). Una mesa del plano, lo de siempre: «Mesa 5».
 * Espejo del SERVIDOR `etiquetaDeCuenta`.
 */
fun etiquetaDeMesa(numero: String, esFicha: Boolean, nombreDeCuenta: String?): String =
    // Una mesa del plano se nombra con la regla de develop (hz:3a60856a:D4: «Bar 1» tal cual, «5» ⇒ «Mesa 5»).
    if (esFicha) nombreDeCuenta?.trim()?.takeIf { it.isNotEmpty() } ?: numero else etiquetaDeMesa(numero)

/** Ola 4: el código del SERVIDOR cuando la cuenta de Anular / Unir ya no estaba donde se eligió (HTTP 409 o el rechazo de la cola). */
const val ORDER_MOVED = "ORDER_MOVED"
const val CUENTA_CAMBIO_DE_LUGAR = "Esa cuenta cambió de lugar; vuelve a elegirla."

/** Ola 8: un Anular / Unir que quedó en la cola (no hecho todavía): aviso neutral, ni éxito ni error. */
const val SE_APLICARA_AL_SINCRONIZAR = "Se aplicará al sincronizar"

/** hz:14c40593:D4: lo que sólo va en línea espera a que la separación de su cuenta (o su «Deshacer») suba: no se le adelanta. */
const val ESPERA_A_QUE_SE_SINCRONICE = "Esta mesa tiene cambios sin sincronizar: espera a que se sincronicen."

/** hz:a3cf9914:D23: el mismo descuento sigue en el aire (el mesero salió de la mesa por la barra de abajo y volvió). */
const val DESCUENTO_EN_CAMINO = "Ese descuento todavía se está aplicando. Espera un momento."
/** hz:dcc82294:D4: lo mismo con un cobro por servicio. */
const val CARGO_EN_CAMINO = "Ese cobro todavía se está aplicando. Espera un momento."
/** hz:dcc82294:D6: lo mismo con mover, asignar, juntar, dividir por puesto, cancelar, la cortesía y los datos de la cuenta. */
const val CAMBIO_EN_CAMINO = "Ese cambio todavía se está guardando. Espera un momento."
/** hz:dcc82294:D6: la cuenta de un lote que faltaba cuando entró otra persona: no se manda, porque quedaría a su nombre. */
const val ENTRO_OTRA_PERSONA = "Entró otra persona antes de este cambio: no se hizo."

/**
 * hz:a3cf9914:D15: qué dice el botón de un descuento en «Disponibles» y si se puede tocar. [enLaCola] = los que ya esperan en la cola de la
 * cuenta; null = todavía no se lee (no se toca ninguno: podría ser el segundo).
 */
internal fun botonDelDescuento(id: String, enLaCola: Set<String>?, enCurso: String?, aplicandoCupon: Boolean): Pair<String, Boolean> {
    val espera = enLaCola != null && id in enLaCola
    val texto = if (espera) SE_APLICARA_AL_SINCRONIZAR else if (enCurso == id) "Aplicando…" else "Aplicar"
    return texto to (enLaCola != null && !espera && enCurso == null && !aplicandoCupon)
}

/**
 * hz:a3cf9914:D28: lo que se mandó con el PIN del gerente y perdió la respuesta (no se sabe si el SERVIDOR lo hizo). Nunca va a la cola
 * (la cola lo subiría sin el PIN): aviso gris y la pantalla se recarga para enseñar cómo quedó.
 */
const val NO_SE_PUDO_CONFIRMAR = "No se pudo confirmar. Revisa la cuenta"

/** D20: cómo se nombra en el aviso una apertura rechazada: «Mesa 5» o la cuenta «Juan» (ficha de barra). */
fun nombreEnAvisoDeApertura(numero: String, esFicha: Boolean, nombreDeCuenta: String?): String =
    nombreDeCuenta?.trim()?.takeIf { esFicha && it.isNotEmpty() }?.let { "la cuenta «$it»" } ?: "«${etiquetaDeMesa(numero)}»"

/**
 * D20 (hz:0c7658c1:D20): el SERVIDOR rechazó la apertura sin red de [nombres] y su tarjeta salió del plano. Título y qué hacer, con el
 * tono de los rechazos del POS («Quedó en «Operaciones por revisar»: avísale a un encargado»). Null si no hay ninguna.
 */
fun avisoDeAperturasRechazadas(nombres: List<String>): Pair<String, String>? = when (nombres.size) {
    0 -> null
    1 -> "No se pudo abrir ${nombres.single()}" to
        "El servidor la rechazó al volver la conexión. Quedó en «Operaciones por revisar»: avísale a un encargado."
    else -> "No se pudieron abrir ${nombres.dropLast(1).joinToString(", ")} y ${nombres.last()}" to
        "El servidor las rechazó al volver la conexión. Quedaron en «Operaciones por revisar»: avísale a un encargado."
}

/** hz:14c40593:D4 (A7): el SERVIDOR rechazó la separación sin red de [nombres] y su tarjeta salió del plano: lo suyo sigue en la original. */
fun avisoDeSeparacionesRechazadas(nombres: List<String>): Pair<String, String> =
    (if (nombres.size == 1) "No se pudo separar ${nombres.single()}"
        else "No se pudieron separar ${nombres.dropLast(1).joinToString(", ")} y ${nombres.last()}") to
        "Lo que agregaste y cobraste se quedó en la cuenta original. Está en «Operaciones por revisar»: avísale a un gerente."

/** La etiqueta de la cuenta principal de la mesa; en una tarjeta de «Sin mesa» ([soloLaCuenta]), la de SU cuenta. */
val DiningTable.etiqueta: String get() = etiquetaDeMesa(number, isTabSlot, primaryCheck?.name)

/**
 * Una tarjeta de «Sin mesa»: la ficha con SÓLO esta cuenta (Arreglo #3). Toda acción que se dispare desde ella (abrir, Unir, Mover,
 * Asignar, Anular, Cortesía, pre-cuenta) lee `primaryCheck` y cae en este orderId, nunca en otra cuenta de la misma ficha.
 */
fun DiningTable.soloLaCuenta(check: OpenCheckSummary): DiningTable =
    copy(openOrders = listOf(check), currentOrder = currentOrder?.takeIf { it.id == check.id })

/** La mesa de la hoja: con [orderId] (una tarjeta de ficha), la ficha reducida a esa cuenta; si esa cuenta ya no está, ninguna. */
fun mesaSeleccionada(tables: List<DiningTable>, tableId: String?, orderId: String?): DiningTable? {
    val t = tables.firstOrNull { it.id == tableId } ?: return null
    if (orderId == null) return t
    return t.openOrders.firstOrNull { it.id == orderId }?.let { t.soloLaCuenta(it) }
}

/** La clave con que se selecciona en «Acciones»: una tarjeta de ficha por su cuenta; una mesa del plano por su id, como hoy. */
fun DiningTable.claveDeSeleccion(): String = if (isTabSlot) primaryCheck?.id ?: id else id

/** Mover nunca ofrece fichas como destino (para eso está Unir). */
fun destinosDeMover(tables: List<DiningTable>, origen: String? = null): List<DiningTable> =
    tables.filter { it.isAvailable && !it.isTabSlot && it.id != origen }

/** La ficha libre de menor número («Barra 2» antes que «Barra 10») que no esté en [apartadas]. */
fun elegirFicha(tables: List<DiningTable>, apartadas: Set<String>): DiningTable? =
    tables.filter { it.isTabSlot && it.isAvailable && it.id !in apartadas }
        .minWithOrNull(compareBy<DiningTable> { Regex("\\d+").find(it.number)?.value?.toIntOrNull() ?: Int.MAX_VALUE }.thenBy { it.number }.thenBy { it.id })

/**
 * hz:14c40593:D4: el nombre de la cuenta [ids] en la barra y en su cobro. La primera de la mesa sigue siendo «Mesa 4»; las demás llevan su
 * lugar, «Mesa 4 - 2», «Mesa 4 - 3» (nunca «Mesa 4 - 1»). La misma regla que la TPV.
 */
fun etiquetaDeCuenta(etiqueta: String, cuentas: List<OpenCheckSummary>, ids: Set<String>): String {
    val lugar = cuentas.indexOfFirst { it.id in ids } + 1
    return if (lugar < 2) etiqueta else "$etiqueta - $lugar"
}

/**
 * El folio que distingue a cada cuenta cuya etiqueta se repite («Juan» y «Juan»): los últimos 4 dígitos, o los que hagan falta si esos
 * también coinciden (Codex r6 #9: la secuencia de folios es global, «ORD-10007» y «ORD-20007»). Sin repetir, null. Tarjetas y Unir.
 */
fun foliosQueDistinguen(tables: List<DiningTable>): List<String?> {
    val porEtiqueta = tables.groupBy { it.etiqueta }
    return tables.map { t ->
        val grupo = porEtiqueta.getValue(t.etiqueta).takeIf { it.size > 1 } ?: return@map null
        val folio = t.primaryCheck?.orderNumber ?: return@map null
        val otros = grupo.mapNotNull { it.primaryCheck?.orderNumber }.filter { it != folio }
        var n = minOf(4, folio.length)
        while (n < folio.length && otros.any { it.takeLast(n) == folio.takeLast(n) }) n++
        "#${folio.takeLast(n)}"
    }
}

/**
 * Los botones de «¿En qué mesa se queda la cuenta?» de Unir (Codex r5 #9): la etiqueta de cada una y, si se repite («Juan» y «Juan»), su
 * lugar y folio, como las tarjetas («Juan · Barra 1 · #0001»). Las que no se repiten, igual que hoy.
 */
fun etiquetasParaElegir(tables: List<DiningTable>): List<String> = tables.zip(foliosQueDistinguen(tables)) { t, folio ->
    if (folio == null) t.etiqueta else listOfNotNull(t.etiqueta, t.number.takeIf { t.isTabSlot }, folio).joinToString(" · ")
}

/**
 * H58: lo que dice «Cancelar cuenta» ya hecho. [cuentas] = las de su mesa ANTES de cancelar, como las ve este aparato (con lo de la cola). Si
 * le queda otra, la mesa sigue ocupada: se nombra la cuenta, como en la barra, sin «liberada».
 */
fun avisoDeCuentaCancelada(etiqueta: String, cuentas: List<OpenCheckSummary>, ids: Set<String>): String =
    if (cuentas.any { it.id !in ids }) "Cuenta cancelada — ${etiquetaDeCuenta(etiqueta, cuentas, ids)}" else "Cuenta cancelada — $etiqueta liberada"
