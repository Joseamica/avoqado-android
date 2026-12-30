package com.avoqado.pos.kds.domain

import com.avoqado.pos.kds.data.KdsHttpException
import com.avoqado.pos.kds.data.nombreDeProveedor

// Los botones de un pedido de reparto en la pantalla de cocina: «Repartidor», «No tengo este producto» y «Cancelar pedido». El
// SERVIDOR decide qué se puede y mueve el dinero; la app sólo lee sus campos. Necesitan internet a propósito: la app de reparto
// tiene que enterarse en ese momento, así que nada se guarda para después.

/** Quién recoge el pedido. Todo opcional: la app de reparto no siempre lo manda completo. */
data class Repartidor(
    val nombre: String? = null,
    val vehiculo: String? = null,
    val placas: String? = null,
    val telefono: String? = null,
    /** El PIN que pide el número anónimo del repartidor al contestar. */
    val pin: String? = null,
)

sealed interface EstadoRepartidor {
    data object Preguntando : EstadoRepartidor
    data class Asignado(val repartidor: Repartidor) : EstadoRepartidor
    data object SinAsignar : EstadoRepartidor
    data object NoDisponible : EstadoRepartidor
    data object SinConexion : EstadoRepartidor
    data object SinRespuesta : EstadoRepartidor
    data class Rechazado(val mensaje: String) : EstadoRepartidor
}

/**
 * Hoy sólo Uber dice quién recoge y deja cancelar un pedido ya aceptado; en otra app esos botones sólo dirían que no se puede.
 * En Rappi no se cancela desde aquí (founder, 20-oct-2026): docs/decisiones-de-producto/precedentes.md, «Cancelar un pedido de Rappi».
 */
fun esDeUber(comanda: KDSOrder): Boolean = comanda.impresionReparto?.proveedor == "UBER_EATS"

/** De quién es el pedido: su nombre y, abajo, su teléfono con el PIN. Se lee: la tablet de la cocina no llama. */
fun clienteDe(comanda: KDSOrder): String? = if (!esDeUber(comanda)) null
    else listOfNotNull(comanda.customerName, comanda.customerContact).joinToString("\n").ifEmpty { null }

/** Sin aceptar todavía, el botón es «No puedo»; con un producto en duda, el SERVIDOR no deja. */
fun sePuedeCancelar(comanda: KDSOrder, avisando: Set<String>): Boolean =
    esDeUber(comanda) && comanda.canCancelDelivery && !comanda.needsAcceptance && esperandoRetiro(comanda, avisando).isEmpty()

/** Qué se sabe después de pedir que quiten un producto. */
sealed interface RetiroRespuesta {
    /** El SERVIDOR confirma que la app de reparto lo quitó; [item], como quedó. */
    data class Retirado(val item: KDSOrderItem) : RetiroRespuesta
    /** Ya se le avisó y todavía no contesta: lo dice el renglón, con los mismos datos que trae el tablero. */
    data class EnCurso(val estado: String, val intentos: Int?, val canRetryAt: Long?) : RetiroRespuesta
    /** El SERVIDOR dijo que no, con su texto. */
    data class Rechazado(val mensaje: String) : RetiroRespuesta
    /** La app de reparto dijo que no. El texto lo pone la app: el del SERVIDOR trae pegado lo que contestó el proveedor, en inglés. */
    data class NoAceptado(val yaEstabaListo: Boolean) : RetiroRespuesta
    /** No salió del aparato: no hay red. */
    data object NoSalio : RetiroRespuesta
    /** Sin respuesta legible: no se afirma ni que sí ni que no. */
    data object Incierto : RetiroRespuesta
}

/** Qué dice y qué ofrece un renglón. */
sealed interface RetiroDeRenglon {
    data object Nada : RetiroDeRenglon
    data object SePuedePedir : RetiroDeRenglon
    data object Avisando : RetiroDeRenglon
    data object Esperando : RetiroDeRenglon
    data class SinConfirmar(val intento: Int) : RetiroDeRenglon
    data object NoAceptado : RetiroDeRenglon
}

fun retiroDelRenglon(item: KDSOrderItem, ahora: Long, avisando: Boolean): RetiroDeRenglon = when {
    item.removedAt != null -> RetiroDeRenglon.Nada
    avisando -> RetiroDeRenglon.Avisando
    item.lineActionState == "UNCERTAIN" && item.lineActionAttempts != null && item.canRetryAt != null && ahora >= item.canRetryAt ->
        RetiroDeRenglon.SinConfirmar(item.lineActionAttempts)
    item.lineActionState == "PENDING" || item.lineActionState == "UNCERTAIN" -> RetiroDeRenglon.Esperando
    item.lineActionState == "REJECTED" -> RetiroDeRenglon.NoAceptado
    item.canReportOutOfStock -> RetiroDeRenglon.SePuedePedir
    else -> RetiroDeRenglon.Nada
}

/** Los productos de la comanda que esperan que la app de reparto confirme (o que siguen avisándole desde este aparato). */
fun esperandoRetiro(comanda: KDSOrder, avisando: Set<String>): List<KDSOrderItem> =
    comanda.items.filter { it.removedAt == null && (it.id in avisando || it.lineActionState == "PENDING" || it.lineActionState == "UNCERTAIN") }

/** Algo de la comanda va en camino a la app de reparto: un producto por quitar o el pedido por cancelar. No sale en montón. */
fun esperaALaApp(comanda: KDSOrder, avisando: Set<String>): Boolean =
    comanda.id in avisando || esperandoRetiro(comanda, avisando).isNotEmpty()

/** Con el diálogo abierto, ¿lo que se va a confirmar sigue siendo lo que se ve en el tablero? */
fun sigueIgual(comanda: KDSOrder, visto: KDSOrderItem, intento: Int?, ahora: Long): Boolean {
    val hoy = comanda.items.firstOrNull { it.id == visto.id } ?: return false
    val esperado = if (intento == null) RetiroDeRenglon.SePuedePedir else RetiroDeRenglon.SinConfirmar(intento)
    return hoy.quantity == visto.quantity && retiroDelRenglon(hoy, ahora, avisando = false) == esperado
}

object TextosDeReparto {
    const val REPARTIDOR = "Repartidor"
    const val NO_TENGO = "No tengo este producto"
    const val QUITAR = "Quitar del pedido"
    const val REINTENTAR = "Reintentar"
    const val PREGUNTAR_OTRA_VEZ = "Volver a preguntar"
    const val INCIERTO = "No se pudo confirmar. La comanda dirá si se quitó."
    const val REPARTIDOR_SIN_CONEXION = "Sin conexión. Vuelve a preguntar cuando regrese la red."
    const val REPARTIDOR_NO_DISPONIBLE = "Esta app de reparto no dice quién recoge el pedido."

    /** El nombre de la app de reparto de la comanda («Uber Eats»). */
    fun app(comanda: KDSOrder): String = nombreDeProveedor(comanda.impresionReparto?.proveedor)
    fun repartidorDe(comanda: KDSOrder) = "Repartidor del pedido #${comanda.orderNumber}"
    fun preguntando(app: String) = "Preguntándole a $app…"
    fun sinAsignar(app: String) = "$app todavía no dice quién lo recoge."
    const val REPARTIDOR_SIN_RESPUESTA = "No se pudo saber quién lo recoge. Vuelve a preguntar."
    const val LISTA_DE_TODAS_FORMAS = "Marcar lista"
    fun listaSinConfirmar(app: String) = "$app no ha confirmado"
    fun listaSinConfirmarDetalle(items: List<KDSOrderItem>) =
        "Falta saber si quitó ${items.joinToString { renglon(it) }}. Si marcas lista la comanda, ya no podrás reintentarlo desde aquí."
    /** Se marcó lista sin saber que otra pantalla había pedido quitar un producto. */
    fun yaListaSinConfirmar(comanda: KDSOrder, items: List<KDSOrderItem>) =
        "#${comanda.orderNumber} · ${app(comanda)} no ha confirmado si quitó ${items.joinToString { renglon(it) }}. " +
            "Si hace falta reintentarlo, regresa la comanda desde «${TextosDeCocina.RECIENTES}»."

    fun sinConexion(app: String) = "Sin conexión: $app tiene que enterarse ahora. Inténtalo cuando regrese la red."
    fun renglon(item: KDSOrderItem) = "${item.quantity}x ${item.productName}"
    /** La app de reparto quita el renglón ENTERO: con «2x» se van los dos, y se dice antes. */
    fun quitarDetalle(item: KDSOrderItem, app: String) =
        "$app le avisará al cliente y " + (if (item.quantity > 1) "quitará los ${item.quantity} del pedido." else "lo quitará del pedido.") +
            " No se puede deshacer."
    fun reintentarDetalle(app: String) = "$app no confirmó si lo quitó. Si lo intentas otra vez, el cliente puede recibir dos avisos."
    fun avisando(app: String) = "Avisándole a $app…"
    fun esperando(app: String) = "Esperando que $app confirme…"
    fun sinConfirmar(app: String) = "$app no confirmó"
    fun noAceptado(app: String) = "$app no aceptó quitarlo"
    fun noAceptadoAviso(app: String) = "$app no aceptó quitarlo. Contacta al cliente o cancela el pedido."
    fun yaEstabaListo(app: String) = "El pedido ya se marcó listo: $app ya no deja quitar productos."
    fun retirado(app: String) = "Retirado · $app avisó al cliente"

    const val CANCELAR_PEDIDO = "Cancelar pedido"
    const val CANCELANDO = "Cancelando…"
    const val VOLVER = "Volver"
    fun cancelarTitulo(comanda: KDSOrder) = "¿Cancelar el pedido #${comanda.orderNumber}?"
    fun cancelarDetalle(app: String) = "$app lo cancelará y la venta deja de contar. No se puede deshacer."
    fun cancelado(comanda: KDSOrder) = "Pedido #${comanda.orderNumber} cancelado"
    /** Aceptar, rechazar o cancelar sin una respuesta que lo pruebe. */
    const val PEDIDO_SIN_CONFIRMAR = "No se pudo confirmar con la app de reparto. El tablero dirá cómo quedó el pedido."
    const val PEDIDO_SIN_CONEXION = "Sin conexión: la app de reparto tiene que enterarse ahora. Inténtalo cuando regrese la red."

    // «Me saturé»: hay un renglón por app conectada, así que cada texto dice de cuál habla (hz:8bb3aa34:D4).

    /** [restante]: lo que le falta a una pausa con reloj; sin reloj la puso el dueño desde el panel. */
    fun canal(canal: CanalReparto, restante: Long?): String {
        val app = nombreDeProveedor(canal.proveedor).replaceFirstChar { it.uppercase() }
        return when {
            !canal.pausado -> "$app · recibiendo pedidos"
            restante == null -> "$app · pausado por el administrador"
            restante > 0 -> "$app en pausa · se reanuda en %d:%02d".format(restante / 60_000, (restante / 1000) % 60)
            // Se acabó el reloj: el SERVIDOR la reabre en el siguiente minuto. Nadie la pausó desde el panel.
            else -> "$app · reanudando…"
        }
    }
    fun frenarTitulo(app: String) = "Frenar $app"
    fun frenarDetalle(app: String) = "Dejarás de recibir pedidos de $app. Se reanuda solo cuando pase el tiempo."
    /** No quedó frenada o reanudada. El «no» del SERVIDOR va con su texto; sin respuesta no se afirma nada: lo dice su renglón. */
    fun frenoFallido(app: String, e: Throwable): String = when {
        noLlego(e) -> sinConexion(app)
        // El «no» del SERVIDOR, o esta tablet ya no tiene sesión o sucursal: no salió y ya trae su texto.
        (e is KdsHttpException && e.status < 500) || e is IllegalStateException -> "$app. ${e.message}"
        else -> "$app. No se pudo confirmar. Con internet, su renglón dirá si está recibiendo pedidos."
    }
}
