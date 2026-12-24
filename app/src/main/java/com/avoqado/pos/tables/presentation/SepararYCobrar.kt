package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.payment.data.EfectivoDelPedido
import com.avoqado.pos.payment.domain.CancelacionDeCobro
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableSession

// MARK: - hz:14c40593:D4 · «Separar y cobrar»: lo que lo frena

internal const val ENVIA_ANTES_DE_DIVIDIR = "Envía o quita los productos pendientes antes de dividir"
internal const val ENVIA_ANTES_DE_MOVER = "Envía o quita los productos pendientes antes de mover"
/** Empieza como el aviso de «Pagar»: se quita solo cuando la cuenta ya no tiene nada en la cola. */
internal const val SEPARALA_AL_SINCRONIZAR = "Esta mesa tiene cambios sin sincronizar: sepárala cuando se sincronicen."
internal const val YA_TIENE_UN_COBRO = "Esta cuenta ya tiene un cobro registrado: ya no se puede separar."
internal const val SEPARAR_SIN_LEER = "No se pudo revisar si esta mesa tiene cambios sin sincronizar. Intenta de nuevo."

/** Lo que mueve el total o cierra la cuenta y todavía no sube: separarla antes repartiría importes que ya cambiaron. */
private val CAMBIAN_EL_REPARTO = setOf("APPLY_DISCOUNT", "COMP_ORDER", "APPLY_SERVICE_CHARGE", "CANCEL_ORDER", "SPLIT_BY_SEAT")

/** Lo que las colas de ESTE aparato guardan a nombre de la cuenta. [conTarjeta]: un cobro mandado a la terminal y sin desenlace. */
internal class EnLasColas(val filas: List<FilaDeLaOrden>, val efectivo: EfectivoDelPedido = EfectivoDelPedido.NINGUNO, val conTarjeta: Boolean = false) {
    val enCamino: List<FilaDeLaOrden> get() = filas.filter { it.estado != SyncIntentEntity.STATUS_REJECTED }
    /** Cuenta también el efectivo rechazado: ya se recibió. */
    val yaCobrada: Boolean get() = efectivo != EfectivoDelPedido.NINGUNO || filas.any { it.tipo == SyncIntentTypes.PAY_CASH }
    /** El efectivo que todavía va a subir, en cualquiera de las dos colas; el que ya se rechazó no cuenta. */
    val efectivoPorSubir: Boolean get() = efectivo == EfectivoDelPedido.EN_COLA || enCamino.any { it.tipo == SyncIntentTypes.PAY_CASH }
}

/**
 * Por qué no se puede separar la cuenta ahora; null = se puede. [porEnviar]: productos sin mandar (al pasar a la cuenta nueva se borrarían).
 * [colas] null = alguna no se pudo leer, que nunca quiere decir «no hay nada». PURA.
 */
internal fun motivoParaNoSeparar(porEnviar: Boolean, pagosPreparados: Boolean, cambioPorEntregar: Boolean, cheque: OrderDetail?,
    colas: EnLasColas?): String? = when {
    porEnviar -> ENVIA_ANTES_DE_DIVIDIR
    pagosPreparados -> MESA_CON_PAGOS_PREPARADOS
    cambioPorEntregar -> PRIMERO_ENTREGA_EL_CAMBIO
    cheque?.noSePuedeSeparar != null -> cheque.noSePuedeSeparar
    colas == null -> SEPARAR_SIN_LEER
    colas.enCamino.any { it.tipo in CAMBIAN_EL_REPARTO } -> SEPARALA_AL_SINCRONIZAR
    colas.yaCobrada -> YA_TIENE_UN_COBRO
    colas.conTarjeta -> CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA
    else -> null
}

/** Por qué «Separar en otra cuenta» sale en gris; null = se puede tocar. Uno se va y otro se queda: hacen falta dos productos. PURA. */
internal fun motivoDeSepararEnGris(productos: Int, cuentaSinLeer: Boolean, motivo: String?): String? = when (productos) {
    0 -> if (cuentaSinLeer) CUENTA_SIN_LEER_ESPERA else "Primero envía a cocina lo que quieras separar."
    1 -> "Necesitas al menos 2 productos: uno se va a la cuenta nueva y otro se queda en esta."
    else -> motivo
}

// MARK: - «Deshacer separación»: lo que la frena

internal const val ENVIA_ANTES_DE_DESHACER = "Envía o quita los productos pendientes antes de deshacer"
internal const val YA_SE_COBRO_DESPUES = "Ya se cobró después de separar: esta separación ya no se puede deshacer."
internal const val HUBO_CAMBIOS_DESPUES = "Hubo cambios después de separar: para deshacer, espera a que se sincronicen."
internal const val YA_NO_ESTA_EN_LA_MESA = "La cuenta de la que salió ya no está abierta en esta mesa."
internal const val YA_SE_SINCRONIZO = "Esta separación ya se sincronizó: para deshacer hace falta internet."

/**
 * Por qué no se puede deshacer la separación ahora; null = se puede. [loDiceElServidor]: su motivo (p. ej. la otra ya se cobró). [llaves]:
 * los ids de la cuenta separada. [colas]: lo de las DOS cuentas; null = alguna no se pudo leer. Por la cola sólo detrás de su propia
 * separación, si es lo último de las dos; sin nada en camino, lo decide el SERVIDOR. PURA.
 */
internal fun motivoParaNoDeshacer(porEnviar: Boolean, pagosPreparados: Boolean, cambioPorEntregar: Boolean, loDiceElServidor: String?,
    llaves: Set<String>, colas: EnLasColas?, hayRed: Boolean): String? {
    val ultima = colas?.enCamino?.maxByOrNull { it.seq }
    fun esLaSuya(f: FilaDeLaOrden) = f.tipo == "SPLIT_ORDER" && f.cuentaSeparada in llaves
    return when {
        porEnviar -> ENVIA_ANTES_DE_DESHACER
        pagosPreparados -> MESA_CON_PAGOS_PREPARADOS
        cambioPorEntregar -> PRIMERO_ENTREGA_EL_CAMBIO
        loDiceElServidor != null -> loDiceElServidor
        colas == null -> SEPARAR_SIN_LEER
        colas.yaCobrada -> YA_SE_COBRO_DESPUES
        colas.conTarjeta -> CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA
        colas.filas.any { esLaSuya(it) && it !in colas.enCamino } -> MESA_CAMBIO_RECHAZADO
        ultima == null -> YA_SE_SINCRONIZO.takeUnless { hayRed }
        else -> HUBO_CAMBIOS_DESPUES.takeUnless { esLaSuya(ultima) }
    }
}

// MARK: - «Cancelar cuenta»: lo que la frena

/** El texto del SERVIDOR (`MENSAJE_CUENTA_CON_PAGOS`), tal cual. */
internal const val CUENTA_CON_PAGOS_SIN_CANCELAR =
    "Esta cuenta ya tiene pagos registrados y ya no se puede cancelar. Si hay que devolver dinero, alguien con permiso lo hace con Reembolso en el POS o en el panel."

/**
 * H57: por qué «Cancelar cuenta» sale en gris; null = lo decide el SERVIDOR. Con efectivo de la cuenta por subir, la cancelación llegaría
 * detrás de él, el SERVIDOR la rechazaría siempre y alguien tendría que revisarla. El que ya se rechazó lo dice el toque. PURA.
 *
 * hz:14c40593:D14: el cobro POR REVISAR pasa a propósito. Es la salida de una cuenta cuyo cobro nunca entró; si entra después, el SERVIDOR la
 * reabre con el dinero a la vista.
 */
internal fun motivoParaNoCancelar(colas: EnLasColas?): String? = CUENTA_CON_PAGOS_SIN_CANCELAR.takeIf { colas?.efectivoPorSubir == true }

/**
 * H73: por qué a la cuenta que RECIBE no se le junta otra, con «Fusionar cuentas» o con «Unir» del plano; null = se puede. La unión llegaría
 * detrás de su efectivo: el SERVIDOR la rechazaría y «Ya pagada» volvería a «Pagar» mientras tanto. PURA.
 */
internal fun motivoParaNoRecibirOtra(colas: EnLasColas?): String? = MESA_COBRO_SIN_SINCRONIZAR.takeIf { colas?.efectivoPorSubir == true }

/**
 * hz:14c40593:D14: por qué desde el plano no se regala la cuenta ni un producto suyo; null = se manda. Lo mismo que frena la cortesía dentro de
 * la cuenta: con efectivo sin subir el SERVIDOR todavía no lo conoce y regalaría lo ya cobrado. [colas] null = no se pudo leer: tampoco sale. PURA.
 */
internal fun motivoParaNoRegalar(colas: EnLasColas?): String? = when {
    colas == null -> MESA_COBROS_SIN_LEER
    colas.efectivoPorSubir -> MESA_COBRO_SIN_SINCRONIZAR
    colas.yaCobrada -> MESA_COBRO_POR_REVISAR
    else -> null
}

/**
 * H47 y H76: la cuenta [orden] ya es de otro tamaño (se separó, se dividió por puesto o se juntó con otra, también desde el plano). La propina
 * elegida en «Pagar» y sin cobrar era del total de antes: se borra y su cobro la vuelve a preguntar. Con pagos preparados no se toca nada: ya
 * cuentan con ella.
 */
internal fun SecureStorage.olvidarPropinaSinCobrar(vId: String, orden: String) {
    runCatching {
        val plan = leerPreparacionDeMesa(vId, orden)?.takeIf { it.propinaPendienteCents > 0 && it.pagos.isEmpty() } ?: return
        guardarPreparacionDeMesa(vId, orden, plan.revision, plan.copy(propinaPendienteCents = 0))
    }
}

/**
 * La pantalla guarda una copia de la sesión: cuando el ViewModel la cambia de cuenta se lo dice con esto y, con [cobrar], le pide abrir su
 * cobro. Vive en el ViewModel: si se gira el aparato a media separación, lo recoge la pantalla nueva.
 */
internal class CambioDeCuenta(val sesion: TableSession.Active, val cobrar: Boolean)
