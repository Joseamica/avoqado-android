package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.tables.domain.soloDescuentosDeRenglon

/**
 * 9b (`hz:e5ee98bc:D13`): la mesa se cobró sin internet en esta tablet y su efectivo espera en la cola. También sale ya con internet y
 * el SERVIDOR lento o con error: ni éste ni [COBRO_AQUI_SIN_SUBIR] culpan a la conexión (hz:29f1cd57:D5).
 */
internal const val CUENTA_COBRADA_AQUI =
    "Esta cuenta ya está pagada: falta sincronizarla. Se envía sola, no la cobres otra vez."
internal const val SALDO_NO_RECUPERADO =
    "No se pudo recuperar el saldo completo de esta cuenta. Conéctate y reabre la cuenta antes de cobrar; tus productos siguen guardados."
internal const val CUENTA_SE_ACTUALIZA = "La cuenta se está actualizando. Intenta en un momento."
internal const val CAMBIOS_SIN_SINCRONIZAR = "Esta mesa tiene cambios sin sincronizar: cóbrala cuando se sincronicen."
/** hz:d8f737a3:D1: un rechazo no se sincroniza nunca: sale cuando un gerente lo marca resuelto. No se manda a esperar. */
internal const val MESA_CAMBIO_RECHAZADO =
    "Esta mesa tiene un cambio que el servidor rechazó: un gerente lo resuelve en Operaciones por revisar antes de cobrarla."
/** hz:14c40593:D4: se separó sin poder asegurar cuánto valía cada cuenta (el SERVIDOR no mandó sus partes, o ya tenía algo por subir). */
internal const val SEPARADA_POR_CONFIRMAR =
    "Esta cuenta se separó sin internet y falta confirmar su importe: cóbrala cuando vuelva la conexión."
/** hz:28d26371:D2: la marca de «Quitar» un cobro que sigue en la cola; la de «Aplicar» el mismo es su id a secas. */
internal const val QUITAR_POR_SINCRONIZAR = "quitar:"
internal const val PRE_CUENTA_CON_RECHAZO =
    "Esta mesa tiene un cambio que el servidor rechazó: un gerente lo resuelve en Operaciones por revisar antes de imprimir la precuenta."
internal const val PRE_CUENTA_CON_PENDIENTES = "Esta mesa tiene cambios sin sincronizar: la precuenta sale cuando se sincronicen."
internal const val PRE_CUENTA_SIN_CONEXION = "La cuenta no se pudo actualizar: la precuenta sale cuando vuelva la conexión."
/** Un efectivo rechazado se revisa como cobro (no tiene «Marcar resuelta»): el mismo aviso que ya usa «Pagar». */
internal fun motivoDeRechazo(hayCobro: Boolean): String = if (hayCobro) MESA_COBRO_POR_REVISAR else MESA_CAMBIO_RECHAZADO
internal fun avisoDePreCuentaConCambios(trabajo: com.avoqado.pos.core.data.sync.TrabajoSinResolver): String = when {
    trabajo.cobroRechazado -> MESA_COBRO_POR_REVISAR
    trabajo.rechazados > 0 -> PRE_CUENTA_CON_RECHAZO
    else -> PRE_CUENTA_CON_PENDIENTES
}
/** D45: un cobro de la cuenta que ESTE aparato guardó en la cola de COBROS y el SERVIDOR todavía no cuenta (la regla de la bandeja). */
internal const val MESA_COBRO_SIN_SINCRONIZAR = "Esperando que suba el pago anterior"
internal const val MESA_COBRO_POR_REVISAR =
    "Esta mesa tiene un cobro por revisar: no la vuelvas a cobrar todavía. Un gerente lo ve en Operaciones por revisar."
internal const val MESA_COBROS_SIN_LEER = "No se pudo revisar si esta mesa tiene cobros sin sincronizar. Intenta de nuevo."
/** D62: la cuenta que se quiere fusionar tiene un cobro en la cola de COBROS de ESTE aparato (la misma regla del D45). */
internal const val FUSIONAR_COBRO_SIN_SINCRONIZAR =
    "La cuenta que quieres fusionar tiene un cobro sin sincronizar: fusiónala cuando se sincronice."
internal const val FUSIONAR_COBRO_POR_REVISAR =
    "La cuenta que quieres fusionar tiene un cobro por revisar: un gerente lo resuelve en Operaciones por revisar antes de fusionarla."
internal const val FUSIONAR_COBROS_SIN_LEER = "No se pudo revisar si la cuenta que quieres fusionar tiene cobros sin sincronizar. Intenta de nuevo."

/**
 * D62 (Codex r1 del D45 #2): un abono de la cuenta ORIGEN en la cola de COBROS se queda con su llave (orderId = origen). Si se fusiona antes
 * de que suba, «Pagar» de la cuenta destino mira sólo las llaves del destino y ofrece su total con ese dinero ya recibido. En cola o por
 * revisar no se fusiona; sin poder leer la cola, tampoco (falla cerrado). PURA.
 */
internal fun motivoParaFusionar(efectivo: com.avoqado.pos.payment.data.EfectivoDelPedido?): String? = when (efectivo) {
    null -> FUSIONAR_COBROS_SIN_LEER
    com.avoqado.pos.payment.data.EfectivoDelPedido.POR_REVISAR -> FUSIONAR_COBRO_POR_REVISAR
    com.avoqado.pos.payment.data.EfectivoDelPedido.EN_COLA -> FUSIONAR_COBRO_SIN_SINCRONIZAR
    com.avoqado.pos.payment.data.EfectivoDelPedido.NINGUNO -> null
}

/**
 * Todas las llaves que este aparato le conoce a una cuenta: las de la memoria (la cuenta activa o estacionada) y, en disco, el id al que
 * lleva el borrador y los ids locales con que nació la cuenta antes de que su apertura subiera (`originalOrderIdsQ16`, que la promoción
 * guarda): un cobro guardado con el id local sigue contando tras reiniciar la app (Codex r1 #1). El borrador se lee en [disco], fuera del
 * hilo de la pantalla (Codex r2 #2). Truena si no se pudo leer.
 */
internal suspend fun llavesDeLaCuenta(borradores: com.avoqado.pos.tables.data.TableRoundDraftStore?, sesion: com.avoqado.pos.tables.data.TableSession,
    venueId: String, orderId: String, disco: kotlin.coroutines.CoroutineContext): Set<String> =
    sesion.idsParaPreCuenta(venueId, orderId) + kotlinx.coroutines.withContext(disco) {
        borradores?.loadResolved(venueId, orderId)?.let { (canonico, borrador) -> borrador.originalOrderIdsQ16.orEmpty() + canonico }
    }.orEmpty()

/**
 * D62: el efectivo de una cuenta (todas sus llaves, [llavesDeLaCuenta]) en la cola de COBROS, con la regla de la bandeja. Lo usan las DOS
 * entradas que fusionan cuentas: «Fusionar cuentas» de la cuenta y «Unir mesas» del plano (Codex r2 #1).
 * null = no se pudo leer (falla cerrado). Sin la cola inyectada, nada.
 */
internal suspend fun efectivoDeLaCuentaEnColaDeCobros(
    cola: com.avoqado.pos.payment.data.CashPaymentRepository?,
    borradores: com.avoqado.pos.tables.data.TableRoundDraftStore?,
    sesion: com.avoqado.pos.tables.data.TableSession,
    venueId: String,
    orderId: String,
    disco: kotlin.coroutines.CoroutineContext,
): com.avoqado.pos.payment.data.EfectivoDelPedido? {
    cola ?: return com.avoqado.pos.payment.data.EfectivoDelPedido.NINGUNO
    return try {
        val estados = llavesDeLaCuenta(borradores, sesion, venueId, orderId, disco).map { cola.efectivoDelPedido(it) }
        when {
            com.avoqado.pos.payment.data.EfectivoDelPedido.POR_REVISAR in estados -> com.avoqado.pos.payment.data.EfectivoDelPedido.POR_REVISAR
            com.avoqado.pos.payment.data.EfectivoDelPedido.EN_COLA in estados -> com.avoqado.pos.payment.data.EfectivoDelPedido.EN_COLA
            else -> com.avoqado.pos.payment.data.EfectivoDelPedido.NINGUNO
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
}

/** D59: el SERVIDOR ya marcó la cuenta pagada (p. ej. la cobraron en la terminal, TPV › Mesas, mientras esta pantalla seguía abierta). */
internal const val MESA_YA_PAGADA = "Esta mesa ya se pagó: no la cobres otra vez."

/** hz:08ce1314:D1: «En partes iguales» con pagos preparados en «Pagar»: la misma regla que ahí esconde «Dividir cuenta». */
internal const val MESA_CON_PAGOS_PREPARADOS =
    "Hay pagos preparados sin registrar. Toca «Pagar» para registrarlos o quitarlos, y luego divide la cuenta."

internal sealed interface SaldoSinRed {
    /** [hayCobro]: hay al menos un `PAY_CASH` de la orden en la cola (también un cierre de $0). */
    /** [cargosCents] (hz:28d26371:D2): de [rondasCents], lo que ponen los cobros por servicio que esperan en la cola. */
    data class Conocido(val rondasCents: Int, val cobradoCents: Int, val hayCobro: Boolean, val cargosCents: Int = 0) : SaldoSinRed {
        val porPagarCents: Int get() = Math.subtractExact(rondasCents, cobradoCents).coerceAtLeast(0)
    }
    data class EnGris(val motivo: String) : SaldoSinRed
}

/**
 * D5 · B2a (7b): el saldo de una mesa abierta SIN internet, leído de disco. Es el ÚNICO número con el que se cobra una mesa
 * provisional (se reinicie o no la app): el que se lleva en memoria no decide. Todo es de esta tablet: el servidor nunca la vio. Rondas del borrador cuya fila sigue en la cola, valoradas como al mandarlas
 * ([valorRondaSinRedComprobado]), y el efectivo que sigue en la cola. Lo que no se puede asegurar queda en gris con su razón.
 *
 * hz:14c40593:D4 · También dice lo que debe cada cuenta separada, del SERVIDOR o no, mientras su separación espera en la cola. La última
 * fila que dice cuánto vale pone la base: la separación que creó la cuenta ([ids] trae su llave), lo que se llevó; una que salió de ella,
 * lo que quedó; esa misma ya deshecha, las dos juntas; su apertura, $0. Sólo se le suman las rondas de después (las de antes ya van
 * dentro) y sólo si nada de la cuenta se descuenta aparte. Y lo que se enseña ([aLaVistaCents]) tiene que sumar lo que se va a cobrar.
 *
 * hz:28d26371:D2 · Un cobro por servicio puesto a mano se suma con la cuenta del SERVIDOR ([ServiceChargeOption.importeSobre]): sobre todas
 * las rondas, también las de después, y cada cobro redondeado aparte; el mismo dos veces lo pone una. Junto a una separación, o detrás de un
 * abono (el SERVIDOR lo rechaza), sigue en gris.
 */
internal fun saldoDeMesaProvisional(rondas: Map<String, List<CartItem>>, filas: List<FilaDeLaOrden>, ids: Set<String> = emptySet(),
    aLaVistaCents: Int? = null): SaldoSinRed {
    val enCamino = setOf(SyncIntentEntity.STATUS_PENDING, SyncIntentEntity.STATUS_HELD)
    val tipos = setOf(SyncIntentTypes.OPEN_TABLE, SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH, SyncIntentTypes.APPLY_SERVICE_CHARGE)
    filas.filter { it.estado == SyncIntentEntity.STATUS_REJECTED }.takeIf { it.isNotEmpty() }?.let { rechazadas ->
        return SaldoSinRed.EnGris(motivoDeRechazo(rechazadas.any { it.tipo == SyncIntentTypes.PAY_CASH }))
    }
    val separaciones = filas.filter { it.tipo == "SPLIT_ORDER" }.associateBy { it.cuentaSeparada }
    // Un «Deshacer» sólo cuenta detrás de su separación y en la cuenta a la que regresa: si ésa ya subió, es un cambio más.
    fun diceCuantoVale(f: FilaDeLaOrden) = f.tipo == "SPLIT_ORDER" || f.deshace != null && f.deshace !in ids && f.deshace in separaciones
    // Dividir por puesto, juntar, mover, descuentos o cancelar: la cuenta ya no es la suma de lo que le registró esta tablet.
    if (filas.any { it.estado !in enCamino || it.tipo !in tipos && !diceCuantoVale(it) && !it.soloTipo }) return SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR)
    val ultima = filas.filter(::diceCuantoVale).maxByOrNull { it.seq }
    // Sin su apertura en la cola, el servidor ya pudo conocerla (B2b): espera al internet.
    if (ultima == null && filas.none { it.tipo == SyncIntentTypes.OPEN_TABLE }) return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
    val separacion = ultima?.deshace?.let { separaciones[it] } ?: ultima
    val base = when {
        separacion == null -> 0
        separacion !== ultima -> separacion.restoCents?.let { resto -> separacion.importeCents?.let { resto + it } }
        separacion.cuentaSeparada in ids -> separacion.importeCents
        else -> separacion.restoCents
    } ?: return SaldoSinRed.EnGris(SEPARADA_POR_CONFIRMAR)
    val rondasEnCola = filas.filter { it.tipo == SyncIntentTypes.ADD_ITEMS }
    val porSumar = rondasEnCola.filter { ultima == null || it.seq > ultima.seq }.map { it.id }
    // Una ronda en la cola sin su borrador no tiene precio que sumar.
    if (!rondas.keys.containsAll(porSumar)) return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
    // Un borrador sin fila (la app murió antes de encolarlo) se vuelve a encolar solo al abrir la cuenta (Codex r4 #3).
    if (!rondasEnCola.map { it.id }.containsAll(rondas.keys)) return SaldoSinRed.EnGris(CUENTA_SE_ACTUALIZA)
    // El SERVIDOR le aplica a la ronda el descuento y el servicio de la cuenta: aquí no se calculan.
    if (porSumar.isNotEmpty() && separacion?.sinAjustes == false) return SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR)
    val cobros = filas.filter { it.tipo == SyncIntentTypes.PAY_CASH }
    val cargos = filas.filter { it.tipo == SyncIntentTypes.APPLY_SERVICE_CHARGE }
    if (cargos.any { cargo -> cargo.cobro == null || ultima != null || cobros.any { it.seq < cargo.seq } }) return SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR)
    return try {
        val productos = porSumar.fold(base) { total, id -> Math.addExact(total, valorRondaSinRedComprobado(rondas.getValue(id))) }
        val cargosCents = cargos.sortedBy { it.seq }.mapNotNull { it.cobro }.distinctBy { it.id }
            .fold(0) { total, cobro -> Math.addExact(total, cobro.importeSobre(productos).also { require(it >= 0) }) }
        val vale = Math.addExact(productos, cargosCents)
        if (ultima != null && aLaVistaCents != vale) SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR)
        else SaldoSinRed.Conocido(
            rondasCents = vale,
            cobradoCents = cobros.fold(0) { total, fila -> Math.addExact(total, requireNotNull(fila.importeCents).also { require(it >= 0) }) },
            hayCobro = cobros.isNotEmpty(),
            cargosCents = cargosCents,
        )
    } catch (_: ArithmeticException) { SaldoSinRed.EnGris(SALDO_NO_RECUPERADO) }
      catch (_: IllegalArgumentException) { SaldoSinRed.EnGris(SALDO_NO_RECUPERADO) }
}

// MARK: - D5 · B2b (piloto `MESAS_SIN_RED`): mesa del SERVIDOR cobrada sin internet en la tablet que la tomó

internal const val TOMADA_EN_OTRA_TABLET = "Esta mesa la tomó otro aparato: cóbrala ahí o cuando vuelva el internet."
internal const val SIN_CUENTA_COMPLETA =
    "Este aparato no alcanzó a ver la cuenta completa antes de quedarse sin internet: cóbrala cuando vuelva la conexión."
/** Sin foto, con efectivo de esta tablet en la cola: no se sabe si cubrió todo, así que no se ofrece cobrar otra vez. */
internal const val COBRO_AQUI_SIN_SUBIR =
    "Ya se cobró aquí y falta sincronizarlo: se envía solo. Si falta algo, cóbralo cuando se sincronice."

/** B3 (visto 1): la cuenta de la pantalla ya se cerró (su cobro y su liberación subieron). */
internal const val CUENTA_CERRADA = "Esta cuenta ya se cerró. Regresa al plano."
/** D68 #6: pagada y el plano ya trae la mesa libre (el SERVIDOR la liberó al subir el cobro): no se le pide liberarla otra vez. */
internal const val CUENTA_PAGADA_MESA_LIBRE = "Esta cuenta ya está pagada y la mesa ya quedó libre. Regresa al plano."
/** La cuenta pagada con la mesa todavía ocupada (o el plano sin leer): la salida es liberarla o ir a otra cuenta. */
internal const val CUENTA_PAGADA_LIBERA_LA_MESA = "Esta cuenta ya está pagada. Libera la mesa o cámbiate a otra cuenta."

/**
 * D68 #6 (prueba final del 13-nov, K-C): tras subir el cobro y liberarse la mesa sola, la cuenta abierta decía «Libera la mesa» con la
 * mesa ya libre. Sólo se afirma «ya quedó libre» si el plano LEÍDO del servidor la trae sin ninguna cuenta abierta y la cuenta no es
 * provisional (sin red el plano no lo sabe); con la duda, el texto de siempre. PURA.
 */
internal fun textoDeCuentaYaPagada(mesaEnElPlano: com.avoqado.pos.tables.data.DiningTable?, provisional: Boolean): String =
    if (!provisional && mesaEnElPlano != null && !mesaEnElPlano.hasOpenCheck) CUENTA_PAGADA_MESA_LIBRE else CUENTA_PAGADA_LIBERA_LA_MESA
/** B3 C7: una cuenta en $0 (cortesía total) sin internet. */
internal const val CUENTA_EN_CERO_SIN_RED = "Esta cuenta está en \$0.00: ciérrala cuando vuelva la conexión."

private fun sinInternet(que: String) = "Esta cuenta tiene $que: sin internet no se cobra aquí. Cóbrala cuando vuelva la conexión."

/**
 * (c) La cuenta es simple: sin abonos, sin descuento de cuenta, sin cargo por servicio, sin IVA aparte y abierta. Null = simple. Un descuento
 * de un solo renglón no le quita lo simple: su importe no depende de lo que se agregue después (hz:3d4be3d8:D3).
 */
internal fun motivoCuentaNoSimple(d: com.avoqado.pos.tables.data.OrderDetail): String? = motivoCerradaOConAbonos(d) ?: when {
    !d.soloDescuentosDeRenglon() -> sinInternet("descuento de cuenta")
    d.serviceCharges.isNotEmpty() || d.serviceChargeAmount != 0.0 -> sinInternet("cargo por servicio")
    d.addedTaxAmount != 0.0 -> sinInternet("IVA aparte")
    else -> null
}

/** Null = abierta y sin un solo pago: lo único que se le pide a una cuenta para separarla con su importe (hz:14c40593:D4). */
internal fun motivoCerradaOConAbonos(d: com.avoqado.pos.tables.data.OrderDetail): String? = when {
    d.status in setOf("CANCELLED", "COMPLETED", "DELETED") || d.paymentStatus == "PAID" -> "Esta cuenta ya está cerrada en el servidor."
    d.payments.isNotEmpty() || (d.cobrosConSaldo ?: 0) > 0 || (d.preBillBalance?.totalPaidCents ?: 0) != 0 || d.esCuentaDeTarjetas -> sinInternet("abonos")
    else -> null
}

/**
 * D5 · B2b (decisión A, Codex b2b-r2 #1): la huella de una cuenta leída. Con la versión de la orden (el servidor la sube en cada
 * cambio), `id#v<versión>`; sin ella, id + total + pagado + renglones ordenados, en centavos. Una relectura idéntica da la misma.
 */
internal fun huellaDeCuenta(d: com.avoqado.pos.tables.data.OrderDetail): String = d.version?.let { "${d.id}#v$it" } ?: buildString {
    fun c(x: Double) = Math.round(x * 100)
    append(d.id).append('|').append(c(d.total)).append('|').append(d.payments.sumOf { c(it.amount) })
    d.items.sortedBy { it.id }.forEach { append('|').append(it.id).append(':').append(it.quantity).append(':').append(c(it.total)) }
}

/**
 * D5 · B2b: el saldo sin red de una mesa del servidor = FOTO limpia + rondas propias posteriores (valoradas con su borrador) −
 * efectivo propio posterior, en cualquier estado de la cola salvo rechazo. Todo lo que no se puede asegurar queda en gris con su
 * razón (promesa v5 y R5-1). [filas]: las de la orden posteriores a la foto (cualquier estado) más las sin resolver, con `seq`.
 */
internal fun saldoDeMesaDelServidor(
    foto: com.avoqado.pos.core.data.sync.FotoDeMesa?,
    rondas: Map<String, List<CartItem>>,
    filas: List<FilaDeLaOrden>,
    recuperando: Boolean,
    tomadaAqui: Boolean,
    ultimaCuenta: com.avoqado.pos.tables.data.OrderDetail?,
    cobroFueraDeLaCola: Boolean,
): SaldoSinRed {
    val enCamino = setOf(SyncIntentEntity.STATUS_PENDING, SyncIntentEntity.STATUS_HELD)
    val cuentan = enCamino + SyncIntentEntity.STATUS_ACKED
    val dinero = setOf(SyncIntentTypes.ADD_ITEMS, SyncIntentTypes.PAY_CASH)
    filas.filter { it.estado == SyncIntentEntity.STATUS_REJECTED }.takeIf { it.isNotEmpty() }?.let { rechazadas ->
        return SaldoSinRed.EnGris(motivoDeRechazo(rechazadas.any { it.tipo == SyncIntentTypes.PAY_CASH }))
    }
    // Otro cambio sin subir (descuento, dividir, juntar…) o un cobro en otra cola: la cuenta ya no es foto + lo propio.
    if (filas.any { it.estado in enCamino && it.tipo !in dinero && !it.soloTipo } || cobroFueraDeLaCola)
        return SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR)
    if (foto == null) return SaldoSinRed.EnGris(when {
        filas.any { it.tipo == SyncIntentTypes.PAY_CASH && it.estado in enCamino } -> COBRO_AQUI_SIN_SUBIR
        !tomadaAqui -> TOMADA_EN_OTRA_TABLET
        else -> ultimaCuenta?.let(::motivoCuentaNoSimple) ?: SIN_CUENTA_COMPLETA
    })
    if (!tomadaAqui) return SaldoSinRed.EnGris(TOMADA_EN_OTRA_TABLET)
    // La foto sólo vale si es la última cuenta que esta tablet leyó con éxito: si después leyó otra (un descuento del panel) y no
    // pudo borrar la foto, aquí no se usa (no depende del borrado).
    if (ultimaCuenta == null || huellaDeCuenta(ultimaCuenta) != huellaDeCuenta(foto.detalle))
        return SaldoSinRed.EnGris(ultimaCuenta?.let(::motivoCuentaNoSimple) ?: SIN_CUENTA_COMPLETA)
    if (recuperando) return SaldoSinRed.EnGris(CUENTA_SE_ACTUALIZA)
    val (posteriores, previas) = filas.partition { it.seq > foto.seq }
    // Algo de antes de la foto sigue sin subir: la foto no lo contiene y no se sabe cuánto suma.
    if (previas.any { it.estado in enCamino && !it.soloTipo }) return SaldoSinRed.EnGris(CAMBIOS_SIN_SINCRONIZAR)
    val renglones = foto.detalle.items.mapNotNull { it.externalId }
    fun enLaFoto(llave: String) = renglones.any { it.startsWith("sync:$llave:") }
    val rondasPosteriores = posteriores.filter { it.tipo == SyncIntentTypes.ADD_ITEMS && it.estado in cuentan }
    // Una ronda posterior sin borrador, vieja (re-encolada, A3) o ya presente en la foto no se puede sumar con certeza.
    if (rondasPosteriores.any { it.id !in rondas || it.id in foto.llavesPrevias || enLaFoto(it.id) }) return SaldoSinRed.EnGris(SALDO_NO_RECUPERADO)
    // Codex r4 #3: una ronda del borrador sin fila (la app murió antes de encolarla) aún no suma. La que el gerente marcó resuelta ya
    // no está en el borrador (D29).
    val conFila = filas.map { it.id }.toSet()
    if (rondas.keys.any { it !in conFila && !enLaFoto(it) }) return SaldoSinRed.EnGris(CUENTA_SE_ACTUALIZA)
    val cobros = posteriores.filter { it.tipo == SyncIntentTypes.PAY_CASH && it.estado in cuentan }
    return try {
        SaldoSinRed.Conocido(
            rondasCents = rondasPosteriores.fold(foto.detalle.total.aCentavos().also { require(it >= 0) }) { total, fila ->
                Math.addExact(total, valorRondaSinRedComprobado(rondas.getValue(fila.id)))
            },
            cobradoCents = cobros.fold(0) { total, fila -> Math.addExact(total, requireNotNull(fila.importeCents).also { require(it >= 0) }) },
            hayCobro = cobros.isNotEmpty(),
        )
    } catch (_: ArithmeticException) { SaldoSinRed.EnGris(SALDO_NO_RECUPERADO) }
      catch (_: IllegalArgumentException) { SaldoSinRed.EnGris(SALDO_NO_RECUPERADO) }
}
