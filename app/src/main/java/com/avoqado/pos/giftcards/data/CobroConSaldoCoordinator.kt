package com.avoqado.pos.giftcards.data

import com.avoqado.pos.core.data.network.ErrorNotifier
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.giftcards.domain.*
import com.avoqado.pos.loyalty.data.conMontoDelServidor
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

sealed interface DesenlaceDeCobro {
    data class Cobrado(val cobro: CobroConSaldo) : DesenlaceDeCobro
    data class SaldoInsuficiente(val saldoDisponible: Double, val texto: String) : DesenlaceDeCobro
    /** [codigo] = el `code` del servidor (p. ej. `ORDER_CANCELLED_NO_NEW_CHARGE`: el folio venció con la hoja abierta). */
    data class Rechazado(val texto: String, val volverAIdentificar: Boolean = false, val codigo: String? = null) : DesenlaceDeCobro
    data class Reintentable(val texto: String, val retryAfterSeg: Int?) : DesenlaceDeCobro
    data class NoSalio(val texto: String) : DesenlaceDeCobro
    data object Incierto : DesenlaceDeCobro
}
enum class Recuperacion { RECUPERADA, CARRITO_OCUPADO, NO_SE_PUDO_SOLTAR, PENDIENTE_DE_CONFIRMAR }

@Singleton class CobroConSaldoCoordinator @Inject constructor(
    private val repo: GiftCardsRepository,
    private val store: SolicitudesDeTarjetaStore,
    private val secureStorage: SecureStorage,
    private val cobrosLocales: CobrosLocalesDeLaCuenta,
    /** Tienda híbrida (A1): la marca «aquí ya se cobró con saldo» de un folio, en el mismo disco que las de tarjeta. */
    private val foliosCobrados: com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta =
        com.avoqado.pos.onlineorders.data.FoliosCobradosConTarjeta(secureStorage),
    /** D12 (final fix ronda 2, R2-1): la marca «aquí ya se cobró» de la copia de «Pedidos». Hilt (y Guice) siempre la pasan. */
    private val cuentasCobradas: com.avoqado.pos.orders.data.CuentasCobradasAqui? = null,
) {
    private val mutex = Mutex()
    private val entregasPendientes = kotlinx.coroutines.flow.MutableStateFlow<Map<String, String>>(emptyMap())
    private val destinosDeEntrega = mutableMapOf<String, () -> Boolean>()
    val pendienteDeConfirmar = entregasPendientes.asStateFlow()
    fun entregaPendienteDelNegocio(): String? = entregasPendientes.value.entries.firstOrNull { it.value == secureStorage.venueId }?.key
    fun confirmarEntrega(llave: String): Boolean {
        val venue = entregasPendientes.value[llave] ?: return false
        if (venue != secureStorage.venueId) return false
        if (destinosDeEntrega[llave]?.invoke() != true) {
            val s = SolicitudesDeTarjeta.reservas(secureStorage.giftCardRequestsJson)
                .firstOrNull { it.llave == llave && it.venueId == venue } ?: return false
            store.devolverEntrega(s)
            destinosDeEntrega.remove(llave); entregasPendientes.value -= llave
            return false
        }
        if (!store.confirmarEntrega(llave)) return false
        destinosDeEntrega.remove(llave); entregasPendientes.value -= llave
        return true
    }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val porRecuperar = store.solicitudes.map { rows -> rows.filter { it.venueId == secureStorage.venueId && it.porRecuperar } }
    val porTerminar = store.solicitudes.map { rows -> rows.filter { it.venueId == secureStorage.venueId && it.porTerminar } }
    fun cuentaTrabada(orderId: String?): Boolean = orderId != null && secureStorage.venueId?.let { venue ->
        store.delNegocio(venue).any { it.tipo == "GIFT_CARD_REDEEM" && it.orderId == orderId && it.mandado && !it.porTerminar && !it.porRecuperar }
    } == true

    suspend fun cobrar(venueId: String, orderId: String, prueba: PruebaDeTarjeta, montoCents: Int,
        propinaCents: Int, foto: FotoDeLaVenta? = null, vaciarCarrito: (() -> Unit)? = null,
        deMostrador: Boolean = foto != null, deFolio: Boolean = false, cajaDelCobro: String? = null): DesenlaceDeCobro = exclusivo {
        if (secureStorage.venueId != venueId || montoCents <= 0 || propinaCents < 0) return@exclusivo DesenlaceDeCobro.NoSalio(TextosDeTarjetas.SIN_RED)
        if (cuentaTrabada(orderId)) return@exclusivo DesenlaceDeCobro.NoSalio(TextosDeTarjetas.COMPROBANDO_COBRO)
        if (cobrosLocales.hayPendiente(venueId, orderId)) return@exclusivo DesenlaceDeCobro.NoSalio(TextosDeTarjetas.COBRO_SIN_SINCRONIZAR)
        val llave = UUID.randomUUID().toString()
        val cuerpo = cuerpo(llave, prueba, montoCents, propinaCents, JsonObject(emptyMap()), cajaDelCobro)
        val s = SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = llave, venueId = venueId,
            creadaEn = System.currentTimeMillis(), orderId = orderId, cuerpo = cuerpo,
            foto = foto?.let { json.encodeToString(FotoDeLaVenta.serializer(), it) }, deMostrador = deMostrador,
            iniciadoPor = secureStorage.userId, iniciadoPorNombre = nombreDelAutor(), deFolio = deFolio)
        preparar(s, vaciarCarrito, null)
    }

    suspend fun cobrarNuevaCuenta(venueId: String, cuentaJson: JsonObject, foto: FotoDeLaVenta,
        prueba: PruebaDeTarjeta, montoCents: Int, propinaCents: Int, vaciarCarrito: () -> Unit,
        regresarAlCarrito: (FotoDeLaVenta) -> Boolean): DesenlaceDeCobro {
        return cobrarNuevaCuenta(venueId, cuentaJson, foto, prueba, montoCents, propinaCents, vaciarCarrito, { true }, regresarAlCarrito = regresarAlCarrito)
    }

    suspend fun cobrarNuevaCuenta(venueId: String, cuentaJson: JsonObject, foto: FotoDeLaVenta,
        prueba: PruebaDeTarjeta, montoCents: Int, propinaCents: Int, vaciarCarrito: () -> Unit,
        destinoVigente: () -> Boolean, cajaDelCobro: String? = null, regresarAlCarrito: (FotoDeLaVenta) -> Boolean): DesenlaceDeCobro = exclusivo {
        if (secureStorage.venueId != venueId || montoCents <= 0 || propinaCents < 0) return@exclusivo DesenlaceDeCobro.NoSalio(TextosDeTarjetas.SIN_RED)
        val llave = UUID.randomUUID().toString()
        val s = SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = llave, venueId = venueId,
            creadaEn = System.currentTimeMillis(), cuerpo = cuerpo(llave, prueba, montoCents, propinaCents, cuentaJson, cajaDelCobro),
            nuevaCuenta = true, foto = json.encodeToString(FotoDeLaVenta.serializer(), foto), deMostrador = true,
            iniciadoPor = secureStorage.userId, iniciadoPorNombre = nombreDelAutor())
        preparar(s, vaciarCarrito, regresarAlCarrito, destinoVigente)
    }

    private fun nombreDelAutor() = listOfNotNull(secureStorage.userFirstName, secureStorage.userLastName).joinToString(" ")

    /** [cajaDelCobro]: varias cajas (hz:de3ca3e4:D1), la caja del aparato al empezar el cobro; null = no viaja. */
    private fun cuerpo(llave: String, prueba: PruebaDeTarjeta, monto: Int, propina: Int, cuenta: JsonObject, cajaDelCobro: String? = null): String = buildJsonObject {
        cuenta.filterKeys { it !in setOf("externalId", "tableId", "isOfflineReplay") }.forEach { (k,v) -> put(k,v) }
        put("idempotencyKey", llave); put("proof", prueba.aJson())
        put("amount", monto / 100.0); put("tip", propina / 100.0)
        secureStorage.userId?.let { put("iniciadoPor", it) }
        nombreDelAutor().takeIf { it.isNotBlank() }?.let { put("iniciadoPorNombre", it) }
        cajaDelCobro?.takeIf { it.isNotBlank() }?.let { put("cajaDelCobro", it) }
    }.toString()

    private suspend fun preparar(s: SolicitudDeTarjeta, vaciar: (() -> Unit)?, entregar: ((FotoDeLaVenta) -> Boolean)?, destinoVigente: () -> Boolean = { true }): DesenlaceDeCobro {
        if (secureStorage.venueId != s.venueId) return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.SIN_RED)
        if (!store.enVueloDeEsteProceso.add(s.llave)) return DesenlaceDeCobro.Incierto
        try {
            if (!store.guardar(s)) return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_GUARDAR)
            if (!store.marcarMandado(s.llave)) {
                store.quitar(s.llave)
                return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.NO_SE_PUDO_PREPARAR_EL_COBRO)
            }
            vaciar?.invoke()
            return enviar(s.copy(mandado = true), entregar, destinoVigente = destinoVigente)
        } finally { store.enVueloDeEsteProceso.remove(s.llave) }
    }

    /**
     * [alConfirmar] (hz:655766e6:D1, auditor r1 #1): lo llama [confirmar] con el cobro ANTES de soltar la duda del disco; el resolutor
     * guarda ahí el aviso «Cobro con saldo recuperado». Así no hay instante en que no quede ni la duda ni el aviso. Vive sólo durante
     * esta llamada, dentro de [exclusivo] (un cobro o una consulta a la vez).
     */
    private var alConfirmarEstaConsulta: ((CobroConSaldo) -> Unit)? = null
    suspend fun resolver(llave: String, destinoVigente: () -> Boolean = { true },
        alConfirmar: ((CobroConSaldo) -> Unit)? = null, entregar: ((FotoDeLaVenta) -> Boolean)? = null): DesenlaceDeCobro = exclusivo {
        val venue = secureStorage.venueId ?: return@exclusivo DesenlaceDeCobro.Incierto
        if (!store.enVueloDeEsteProceso.add(llave)) return@exclusivo DesenlaceDeCobro.Incierto
        alConfirmarEstaConsulta = alConfirmar
        try {
            val s = store.delNegocio(venue).firstOrNull { it.llave == llave && it.tipo == "GIFT_CARD_REDEEM" }
                ?: return@exclusivo DesenlaceDeCobro.Incierto
            if (!s.mandado || s.porTerminar || s.porRecuperar) return@exclusivo DesenlaceDeCobro.Incierto
            consultar(s, entregar, destinoVigente)
        } finally { alConfirmarEstaConsulta = null; store.enVueloDeEsteProceso.remove(llave) }
    }

    /**
     * hz:655766e6:D1: llave → (sucursal, usuario) de los cobros en duda que el SERVIDOR no dejó revisar (403: la sesión no tiene
     * `giftCards:redeem`). Sólo en memoria: el sondeo de 5 s lo vuelve a marcar tras reabrir. Lo usa la franja de Cobrar.
     */
    private val sinPermiso = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Pair<String, String?>>>(emptyMap())
    val llavesSinPermiso = sinPermiso.asStateFlow()
    fun sinPermisoParaRevisar(venueId: String?, usuario: String?, llaves: Set<String>? = null): Boolean = venueId != null &&
        sinPermiso.value.any { (llave, quien) -> quien == (venueId to usuario) && (llaves == null || llave in llaves) }

    private suspend fun consultar(s: SolicitudDeTarjeta, entregar: ((FotoDeLaVenta) -> Boolean)?,
        destinoVigente: () -> Boolean): DesenlaceDeCobro {
        val quienPregunta = secureStorage.userId // auditor r1 #3: la marca es de quien preguntó, aunque a media petición entre otra
        // 🔴 hz:a029cb6b:D26 (Codex r1 #1): un combo no se reenvía, así que «no encontré el cobro» no basta para soltar la venta (el primer
        // envío puede seguir en camino). Se CIERRA la llave: o contesta el cobro, o garantiza que ya no se hará.
        val r = if (llevaCombo(s)) cerrarOAcreditar(s) else repo.recuperarCobro(s.venueId, s.llave)
        // Auditor r1 #2: sólo el 403 de permisos (sin código o PERMISSION_DENIED, como `texto`); otro 403 trae su propio motivo.
        val faltaPermiso = r is Respuesta.Rechazo && r.fallo.http == 403 && (r.fallo.code == null || r.fallo.code == "PERMISSION_DENIED")
        sinPermiso.value = if (faltaPermiso) sinPermiso.value + (s.llave to (s.venueId to quienPregunta)) else sinPermiso.value - s.llave
        return consultado(s, r, entregar, destinoVigente)
    }
    /** Codex r2 #6: un SERVIDOR sin la ruta de cierre (404) no cierra nada, pero su consulta sí acredita un cobro hecho. Sin cobro, sigue en duda. */
    private suspend fun cerrarOAcreditar(s: SolicitudDeTarjeta): Respuesta<CobroConSaldo?> {
        val cierre = repo.cerrarCobro(s.venueId, s.llave)
        if (cierre !is Respuesta.Rechazo || cierre.fallo.http != 404) return cierre
        val hallado = repo.recuperarCobro(s.venueId, s.llave)
        return if (hallado is Respuesta.Ok && hallado.valor == null) Respuesta.SinRespuesta else hallado
    }
    private suspend fun consultado(s: SolicitudDeTarjeta, r: Respuesta<CobroConSaldo?>, entregar: ((FotoDeLaVenta) -> Boolean)?,
        destinoVigente: () -> Boolean): DesenlaceDeCobro = when (r) {
        is Respuesta.Ok -> r.valor?.let { confirmar(s,it) } ?: sinCobroEnElServidor(s, entregar, destinoVigente)
        // Un 404 del cierre (SERVIDOR sin esa ruta) no cerró nada: con un combo sigue en duda.
        is Respuesta.Rechazo -> if (r.fallo.http == 404 && !llevaCombo(s)) sinCobroEnElServidor(s, entregar, destinoVigente) else DesenlaceDeCobro.Incierto
        Respuesta.SinRespuesta -> DesenlaceDeCobro.Incierto
    }

    /**
     * El SERVIDOR no tiene cobro con esta llave. Hoy se reenvía con los mismos bytes. 🔴 Con un premio combo la llave ya quedó CERRADA
     * (D26, [consultar]) y (Codex r2 #1, hz:ca384958:D3)
     * la recuperación sólo CONFIRMA, nunca reenvía (nadie volvió a tocar «Pagar»): el premio no se gastó y la venta vuelve al carrito con
     * él (o queda por recuperar si no hay carrito que la reciba), como un rechazo.
     */
    private suspend fun sinCobroEnElServidor(s: SolicitudDeTarjeta, entregar: ((FotoDeLaVenta) -> Boolean)?,
        destinoVigente: () -> Boolean): DesenlaceDeCobro {
        if (!llevaCombo(s)) return enviar(s, entregar, destinoVigente = destinoVigente)
        if (entregar == null || secureStorage.venueId != s.venueId) store.dejarPorRecuperar(s.llave)
        else if (soltarYEntregar(s, { true }, entregar, destinoVigente) in setOf(Recuperacion.NO_SE_PUDO_SOLTAR, Recuperacion.PENDIENTE_DE_CONFIRMAR))
            return DesenlaceDeCobro.Rechazado(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR)
        return DesenlaceDeCobro.Rechazado(TextosDeTarjetas.COMBO_NO_SE_COBRO, false, COMBO_NO_SALIO)
    }

    /** La venta nueva lleva un premio combo: su cuerpo trae `stampRewardVersion` (sólo viaja con un combo, `versionSiEsCombo`). */
    private fun llevaCombo(s: SolicitudDeTarjeta): Boolean = s.nuevaCuenta && s.orderId == null && runCatching {
        (json.parseToJsonElement(s.cuerpo) as? JsonObject)?.get("stampRewardVersion")?.let { it is JsonPrimitive && it.isString }
    }.getOrNull() == true

    private suspend fun enviar(s: SolicitudDeTarjeta, entregar: ((FotoDeLaVenta) -> Boolean)?, consultarReuso: Boolean = true, destinoVigente: () -> Boolean = { true }): DesenlaceDeCobro {
        repeat(3) { intento ->
            // La sesión que manda es la actual; el cuerpo sigue siendo el del primer guardado (Q110).
            if (secureStorage.venueId != s.venueId || !secureStorage.isLoggedIn) return DesenlaceDeCobro.Incierto
            if (System.currentTimeMillis() < (store.reenviarDesde(s.llave) ?: 0L)) return DesenlaceDeCobro.Incierto
            val r = if (s.nuevaCuenta) repo.cobrarNuevaCuenta(s.venueId, s.cuerpo)
                else s.orderId?.let { repo.cobrar(s.venueId, it, s.cuerpo) } ?: return DesenlaceDeCobro.Incierto
            when (r) {
                is Respuesta.Ok -> return confirmar(s, r.valor)
                Respuesta.SinRespuesta -> return DesenlaceDeCobro.Incierto
                is Respuesta.Rechazo -> {
                    val f = r.fallo
                    if (f.code == "IDEMPOTENCY_KEY_REUSED") {
                        if (!consultarReuso) return DesenlaceDeCobro.Incierto
                        return when (val hallado = repo.recuperarCobro(s.venueId, s.llave)) {
                            // Codex r2 #1: con un combo nunca se reenvía; la llave sigue y se vuelve a consultar.
                            is Respuesta.Ok -> hallado.valor?.let { confirmar(s,it) }
                                ?: if (llevaCombo(s)) DesenlaceDeCobro.Incierto else enviar(s, entregar, false, destinoVigente)
                            else -> DesenlaceDeCobro.Incierto
                        }
                    }
                    if (f.code == "ORDER_PAYMENT_CONFLICT" && intento < 2) return@repeat
                    if (f.http == 429 && !store.aplazarReenvio(s.llave,
                        System.currentTimeMillis() + (f.retryAfterSeg ?: 0).coerceAtLeast(0) * 1000L)) return DesenlaceDeCobro.Incierto
                    if (esReintentable(f.http, f.code) && f.code != "ORDER_PAYMENT_CONFLICT")
                        return DesenlaceDeCobro.Reintentable(texto(f), f.retryAfterSeg)
                    // Tarjeta de sellos fase 1: el servidor recalculó OTRO monto para el premio y no debitó ni gastó nada. Se dice cuánto
                    // descuenta AHORA y la venta vuelve al carrito con ese monto; el siguiente intento sale con una llave nueva.
                    val premioAhora = f.premioAhora?.takeIf { f.code == "STAMP_REWARD_AMOUNT_CHANGED" }
                    // Ronda 1, C4: el monto corregido se guarda en la FOTO de la venta (también la que queda «por recuperar»), antes de
                    // soltarla o de dejarla por recuperar; el premio sigue siendo «producto gratis» con sus partes.
                    val sConPremio = if (premioAhora != null && s.nuevaCuenta && s.orderId == null) conPremioCorregido(s, premioAhora) else s
                    val rechazo = if (f.code == "GIFT_CARD_INSUFFICIENT_BALANCE") DesenlaceDeCobro.SaldoInsuficiente(f.saldoDisponible ?: 0.0, texto(f))
                        else if (premioAhora != null) DesenlaceDeCobro.Rechazado(TextosDeTarjetas.premioCambio(premioAhora), false, f.code)
                        else DesenlaceDeCobro.Rechazado(texto(f), f.code in setOf("GIFT_CARD_PHONE_PROOF_INVALID", "GIFT_CARD_PROOF_EXPIRED", "GIFT_CARD_PROOF_INVALID"), f.code)
                    if (s.nuevaCuenta && s.orderId == null) {
                        if (entregar == null || secureStorage.venueId != s.venueId) store.dejarPorRecuperar(s.llave)
                        else if (soltarYEntregar(sConPremio, { true }, entregar, destinoVigente) in setOf(Recuperacion.NO_SE_PUDO_SOLTAR, Recuperacion.PENDIENTE_DE_CONFIRMAR))
                            return DesenlaceDeCobro.Rechazado(TextosDeTarjetas.NO_SE_PUDO_RECUPERAR)
                    } else if (s.deMostrador && s.orderId != null) store.dejarPorTerminar(s.llave, s.orderId, s.orderNumber, null)
                    else store.quitar(s.llave)
                    return rechazo
                }
            }
        }
        return DesenlaceDeCobro.Incierto
    }

    private fun confirmar(s: SolicitudDeTarjeta, cobro: CobroConSaldo): DesenlaceDeCobro {
        val r = if (s.nuevaCuenta) cobro.copy(externalIdDeLaCuenta = externalIdDeCuentaConSaldo(s.llave)) else cobro
        // D12 (final fix ronda 2, R2-1): TODO positivo de saldo pasa por aquí (cobro directo, consulta, reuso de la llave y el resolutor,
        // que no pasa por la pantalla). La copia de «Pedidos» se entera ANTES de soltar la solicitud, que es lo que hasta ahora la deja gris.
        if (cuentasCobradas?.anotar(com.avoqado.pos.orders.data.CuentaCobradaAqui(llave = "saldo:${s.llave}", venueId = s.venueId,
                orderId = r.orderId, pagada = r.orderRemaining <= 0.0, saldoCents = (r.orderRemaining * 100).roundToInt().takeIf { it > 0 },
                conSaldo = true)) == false) {
            android.util.Log.e("🎁", "❌ No se pudo guardar en disco la marca de un cobro con saldo de regalo")
        }
        // A1: la marca del folio va ANTES de soltar la llave (directo, «Reintentar» o el resolutor al volver): no hay instante en que
        // el aparato no sepa de ese dinero. Idempotente por la llave. Codex r1 #3: si el disco no la acepta, la llave NO se suelta: sigue
        // frenando otro cobro de la cuenta (`cuentaTrabada`) y el resolutor vuelve a confirmar y a intentar la marca.
        if (s.deFolio && s.orderId != null) {
            val montoCents = (r.amount * 100).roundToInt().toLong()
            val restaCents = (r.orderRemaining * 100).roundToInt().toLong()
            if (!foliosCobrados.anotar(com.avoqado.pos.onlineorders.data.FolioCobradoConTarjeta(orderId = s.orderId,
                    montoCents = montoCents, saldoAntesCents = restaCents + montoCents, enMs = System.currentTimeMillis(),
                    venueId = s.venueId, requestId = s.llave, esFolio = true, conSaldo = true))) {
                android.util.Log.e("🎁", "❌ No se pudo guardar en disco que un folio se cobró con saldo") // sin datos: guardia de secretos
                return DesenlaceDeCobro.Cobrado(r)
            }
        }
        alConfirmarEstaConsulta?.invoke(r.copy(deFolio = s.deFolio)) // hz:655766e6:D1: el aviso, antes de soltar la duda
        if (s.deMostrador && r.orderRemaining > 0) {
            store.dejarPorTerminar(s.llave, r.orderId, r.orderNumber, (r.orderRemaining * 100).roundToInt())
        } else store.quitar(s.llave)
        return DesenlaceDeCobro.Cobrado(r)
    }
    suspend fun recuperarVenta(llave: String, carritoVacio: () -> Boolean,
        restaurar: (FotoDeLaVenta) -> Boolean): Recuperacion = recuperarVenta(llave, carritoVacio, { true }, restaurar)
    suspend fun recuperarVenta(llave: String, carritoVacio: () -> Boolean,
        destinoVigente: () -> Boolean, restaurar: (FotoDeLaVenta) -> Boolean): Recuperacion {
        if (!mutex.tryLock()) return Recuperacion.NO_SE_PUDO_SOLTAR
        return try { withContext(NonCancellable) {
            val s = secureStorage.venueId?.let { v -> store.delNegocio(v).firstOrNull { it.llave == llave && it.porRecuperar && it.nuevaCuenta && it.orderId == null } }
                ?: return@withContext Recuperacion.NO_SE_PUDO_SOLTAR
            soltarYEntregar(s, carritoVacio, restaurar, destinoVigente)
        } } finally { mutex.unlock() }
    }
    /**
     * Ronda 1, C4: la foto de la venta con el monto que dijo el SERVIDOR para el premio ([premioAhora], pesos), válido sólo para ESA
     * cuenta. Se guarda también en la fila durable; si no se pudo guardar, la venta sigue como estaba (el reintento da otro 409, sin dinero).
     */
    private fun conPremioCorregido(s: SolicitudDeTarjeta, premioAhora: Double): SolicitudDeTarjeta {
        val foto = s.foto?.let { runCatching { json.decodeFromString(FotoDeLaVenta.serializer(), it) }.getOrNull() } ?: return s
        val premio = foto.pendingStampReward ?: return s
        val estado = foto.aCartState() // la misma cuenta que va a volver al carrito: su base (con descuentos y cupón) ata la corrección
        val corregida = json.encodeToString(
            FotoDeLaVenta.serializer(),
            foto.copy(pendingStampReward = premio.conMontoDelServidor(premioAhora, estado.items, estado.baseDelPremioCents)),
        )
        return if (store.corregirFoto(s.llave, corregida)) s.copy(foto = corregida) else s
    }
    private fun soltarYEntregar(s: SolicitudDeTarjeta, vacio: () -> Boolean, entregar: (FotoDeLaVenta) -> Boolean, destinoVigente: () -> Boolean): Recuperacion {
        val foto = s.foto?.let { runCatching { json.decodeFromString(FotoDeLaVenta.serializer(), it) }.getOrNull() }
            ?: return Recuperacion.NO_SE_PUDO_SOLTAR
        if (!vacio()) { store.dejarPorRecuperar(s.llave); return Recuperacion.CARRITO_OCUPADO }
        if (!store.reservarEntrega(s.llave)) { store.dejarPorRecuperar(s.llave); return Recuperacion.NO_SE_PUDO_SOLTAR }
        if (!entregar(foto)) {
            store.devolverEntrega(s)
            return Recuperacion.CARRITO_OCUPADO
        }
        if (!store.confirmarEntrega(s.llave)) {
            destinosDeEntrega[s.llave] = destinoVigente
            entregasPendientes.value += s.llave to s.venueId
            return Recuperacion.PENDIENTE_DE_CONFIRMAR
        }
        return Recuperacion.RECUPERADA
    }
    private suspend fun exclusivo(bloque: suspend () -> DesenlaceDeCobro): DesenlaceDeCobro {
        if (!mutex.tryLock()) return DesenlaceDeCobro.NoSalio(TextosDeTarjetas.COMPROBANDO_COBRO)
        return try { withContext(NonCancellable) { bloque() } } finally { mutex.unlock() }
    }
    companion object {
        /** Código local (no del SERVIDOR): la venta con combo no tiene cobro en el SERVIDOR y volvió al carrito sin reenviarse. */
        const val COMBO_NO_SALIO = "COMBO_NO_SALIO"
        /** El texto de un rechazo del SERVIDOR al mover saldo (cobrar o regresarlo). */
        internal fun texto(f: FalloDeTarjeta): String = when {
            f.http == 403 && f.code == "VENUE_SALES_DISABLED" -> ErrorNotifier.VENTAS_APAGADAS
            // Sólo es «falta de permiso» el 403 sin código (llega en inglés) o PERMISSION_DENIED. Los demás 403 traen su motivo
            // (mesa de otro, tarjetas apagadas, plan, PIN que no cubre el descuento) y se dice tal cual.
            f.http == 403 && (f.code == null || f.code == "PERMISSION_DENIED" || f.message.isNullOrBlank()) ->
                TextosDeTarjetas.SIN_PERMISO_COBRAR
            f.code == null && f.http == 400 && f.message == "Order is already paid" -> TextosDeTarjetas.CUENTA_YA_PAGADA
            f.code == null && f.http == 404 -> TextosDeTarjetas.CUENTA_NO_ENCONTRADA
            else -> f.message ?: TextosDeTarjetas.SIN_RED
        }

        // Contrato 1b Q94: sólo red/5xx, 429 y los dos conflictos nombrados conservan llave.
        fun esReintentable(status: Int?, code: String?): Boolean = status == null || status >= 500 || status == 429 ||
            code in setOf("ORDER_PAYMENT_CONFLICT", "ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE")
    }
}
