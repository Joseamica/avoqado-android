package com.avoqado.pos.cashdrawer.data

import androidx.room.withTransaction
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.data.local.database.PaymentSyncStatus
import com.avoqado.pos.core.data.local.database.PendingPaymentDao
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Un cobro en efectivo que este aparato YA cobró y que sigue esperando a
 * reproducirse contra el server.
 *
 * @param orderId la orden a la que pertenece, si ya existía cuando se cobró. `null`
 *   en la venta de MOSTRADOR, que se cobra antes de que exista orden alguna.
 * @param totalCents el importe COMPLETO que entró al cajón, propina incluida — el
 *   mismo número con el que la fila entró al arqueo (`recordCashSale(total, …)`,
 *   donde `total = base + propina`). Ver [PendingCashSales].
 */
data class CobroSinReproducir(
    val orderId: String?,
    val totalCents: Int,
    /**
     * La llave del cobro: el id de `pending_payments` o, desde D5 · T, el del `PAY_CASH` de la cola de mesas (B0). Su pareja exacta en
     * el cajón la consume (rediseño r9). null = no la trae (intent de antes de B0, o pruebas).
     */
    val llave: String? = null,
)

/**
 * Una venta que el server confirma en ESTE sync y que llega **por primera vez**: ni es
 * una fila mía que adoptó su id ([CashDrawerRepository.promoteEvent]), ni una que un
 * sync anterior ya copió.
 *
 * 🔴 Es la prueba de que un cobro SÍ aterrizó. La cola dice "yo todavía no lo he
 * reproducido"; NO dice "el server no lo tiene". Cuando la respuesta se pierde después
 * del commit —medido en producción: 6 reintentos, cero deduplicaciones— las dos cosas
 * son ciertas a la vez, y la copia local tiene que ceder en vez de protegerse.
 *
 * @param orderId la orden con la que el server la registró, si la tiene. En la venta de
 *   mostrador es la orden que creó ÉL, un id que este aparato nunca vio.
 * @param totalCents el importe con propina, el mismo número que escribe el cajón
 *   (`postCashSaleToDrawer` suma `amount + tipAmount`).
 * @param deOtroCobro D23: la venta trae la llave de su cobro (`paymentIdempotencyKey`) y ninguna copia de este aparato la adoptó por
 *   esa llave. Toda copia `idDeLaVentaEnEfectivo(K)` es del cobro K, cuyo pago lleva K; así que esta venta no es ninguna de ellas y no
 *   puede reclamarlas. `false` = sin llave (servidor de antes de D23, no pudo leer el pago, o el pago no tiene llave): se adivina como
 *   siempre. Un `null` no prueba nada: un camino que no guardara K dejaría la copia sin dueño (Codex r2).
 */
data class VentaConfirmadaPorPrimeraVez(
    val orderId: String?,
    val totalCents: Int,
    val deOtroCobro: Boolean = false,
    /**
     * Codex POS r2 #2: el SERVIDOR dijo que su pago NO tiene llave (`paymentIdempotencyKey: null`, una liquidación del DASHBOARD). No
     * es la versión de ningún cobro de la cola: no reclama la copia de un cobro pendiente (por orden ni por importe). Campo ausente
     * (servidor viejo) = false, como hoy.
     */
    val sinLlave: Boolean = false,
) {
    companion object {
        /** Codex POS r3 #2: la venta del SERVIDOR leída de su fila, con la llave de su cobro tal como quedó en el cajón. */
        fun de(venta: CashDrawerEventEntity) = VentaConfirmadaPorPrimeraVez(
            orderId = venta.orderId,
            totalCents = venta.amountCents,
            deOtroCobro = venta.paymentIdempotencyKey != null,
            sinLlave = venta.paymentKeyKnown && venta.paymentIdempotencyKey == null,
        )
    }
}

/**
 * Los cobros en efectivo que este aparato YA cobró y que el server TODAVÍA no ha
 * visto.
 *
 * 🔴 Para qué existe: `CASH_SALE` es un tipo del que el server es dueño, así que el
 * sync del cajón borra las copias locales que no vengan confirmadas (si no, la misma
 * venta suma dos veces). Pero una venta cobrada SIN RED todavía no puede venir
 * confirmada: su cobro está esperando en una cola. Borrarla en esa ventana le
 * desaparece al cajero dinero que sí está en el cajón, y encima justo cuando abre la
 * pantalla de caja para cerrar su turno.
 *
 * Esto NO es una inferencia sobre "qué tan nueva se ve" una venta: es la cola,
 * diciendo que el cobro sigue pendiente. Mientras un cobro esté aquí, el gemelo del
 * server no existe **por construcción**, así que conservar la copia local no puede
 * duplicar nada. En cuanto se reproduce, deja de aparecer y el siguiente sync la
 * borra como siempre.
 *
 * Las DOS colas cuentan, porque un cobro sin red cae en una o en la otra:
 *  - **outbox de intents** (`PAY_CASH`) cuando la mesa nació provisional; el
 *    `localOrderId` del payload (o `orderId`, la mesa del servidor por la cola, B1) es el MISMO id con el que la venta entró
 *    al cajón, y desde B0 el id del intent es la llave del cobro: tiene pareja exacta como la otra cola (D5 · T).
 *  - **`pending_payments`** cuando la orden ya existía, o cuando fue un cobro de
 *    mostrador y el POST falló.
 *
 * 🔴 `FAILED` NO cuenta a propósito. Un cobro fallido es ambiguo: puede haber
 * aterrizado en el server ("Order is already paid" es un 400 permanente) o no. Ante
 * la duda se mantiene el comportamiento de hoy —borrar la copia local—, que deja al
 * cajero con un SOBRANTE aparente en vez de con un faltante: nadie acusa a nadie de
 * un dinero que le sobra. Además esos cobros ya son visibles en cuarentena.
 *
 * 🔴 **Sólo el EFECTIVO protege.** Un cobro declarado a mano (terminal ajena,
 * transferencia) también se encola, pero nunca entró al cajón —`recordCashSale` se
 * corta en seco cuando hay `manualMethod`— así que no puede salvar ninguna fila. Si
 * lo dejáramos entrar, una tarjeta pendiente de $300 protegería una venta en efectivo
 * de $300 que el server sí tiene, y esos $300 se contarían dos veces.
 *
 * ## Por qué el monto, y no sólo la orden
 *
 * Espejo de `avoqado-ios/CashDrawer/Services/PendingCashSales.swift` (commit
 * `f85f4c6`). El pareo por `orderId` solo dejaba fuera justo al flujo más común de
 * una tienda en apagón: la venta de MOSTRADOR se cobra antes de que exista orden, así
 * que su fila del cajón nace con `orderId = null`. Sin nada con qué emparejarse, se
 * borraba aunque su `PAY_CASH` siguiera en el outbox: 500000 en pantalla donde el
 * cajón tenía 530000.
 *
 * 🔴 Son **CINCO** los sitios de `PaymentFlowViewModel` que registran la venta sin
 * orden, no cuatro — el mensaje de `82fda27` y su reporte listaban cuatro cada uno, y
 * ni siquiera los mismos. La cuenta se saca por FIRMA, nunca de memoria ni por número
 * de línea (que se mueve con cada edición); el desglose por flujo está en el KDoc de
 * `PaymentFlowViewModel.recordCashSale`:
 *
 * ```
 * grep -cE '^ +recordCashSale\(total(, null)?\)$' PaymentFlowViewModel.kt   # → 5 (de 10 sitios)
 * ```
 *
 * ⚠️ **Divergencia deliberada contra iOS, y a favor de Android:** allá TODO se parea
 * por monto; aquí el `orderId`, cuando existe, gana primero. La orden es un HECHO y el
 * monto una heurística, así que usar la heurística donde hay identidad sería
 * degradarse a propósito. El monto es la única salida para la fila que no tiene orden.
 */
@Singleton
class PendingCashSales @Inject constructor(
    private val intentDao: SyncIntentDao,
    private val pendingPaymentDao: PendingPaymentDao,
    /** null sólo en pruebas con DAOs falsos (sin transacción). Hilt, y Guice en Windows, inyectan siempre la base real. */
    private val database: AvoqadoDatabase? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Los cobros EN EFECTIVO de ESTA caja que siguen esperando a reproducirse, de las
     * DOS colas.
     *
     * Es una LISTA y no un conjunto a propósito: cada cobro pendiente protege UNA
     * fila del cajón y sólo una. Dos cobros del mismo monto protegen dos filas; uno
     * solo no puede proteger dos, o el barrido dejaría vivo un duplicado y el cajero
     * cerraría con un faltante inventado.
     *
     * 🔴 **La ventana de la caja NO es un adorno** ([desdeMillis]). Sin cota, un cobro
     * que quedó atorado ayer —o uno hecho con la caja cerrada— pareaba por monto una
     * venta de HOY que el server ya confirmó, la copia local sobrevivía y el arqueo
     * pedía ese dinero dos veces. Es la misma fuga que cerró `729b0a8` ("el retiro de
     * ayer no se cuela a hoy"), reabierta por otra puerta, y se cierra con el mismo
     * criterio: `createdAt >= session.openedAt`, que es la MISMA ventana con la que el
     * server calcula su esperado — cliente y server no pueden divergir por
     * construcción.
     *
     * 🔴 **La banda de duda del reloj se suma UNA vez, ANTES de partir en dos colas.**
     * Las dos quedan acotadas por CONSTRUCCIÓN y no por repetir el filtro en dos sitios,
     * que es como se olvida uno de los dos y la fuga sigue viva por la puerta de al lado.
     * Ver [TOLERANCIA_DE_RELOJ_MILLIS].
     *
     * @param desdeMillis `openedAt` de la caja del server, **en el reloj del server**.
     *   `0` = el server no lo dijo, o sea SIN COTA (ver
     *   `CashDrawerRepository.ventanaDeLaCaja`, que explica por qué el fallback correcto
     *   es `0` y jamás `now`).
     */
    suspend fun sinReproducir(venueId: String, desdeMillis: Long): List<CobroSinReproducir> {
        val desde = desdeMillis + TOLERANCIA_DE_RELOJ_MILLIS
        return deLaColaDeCobros(venueId, desde) + deLosIntentsDelOutbox(venueId, desde)
    }

    /**
     * `pending_payments`: el cobro que ya tenía orden, o el de mostrador cuyo POST
     * falló.
     *
     * 🔴 El SQL sólo ACOTA (por local); quien DECIDE es este filtro en Kotlin, que es
     * donde los tests lo fijan. Si alguien afloja la consulta, el dinero sigue
     * protegido aquí. Al revés no: un filtro que vive únicamente en un `@Query` no lo
     * ejercita ninguna prueba de esta suite.
     */
    private suspend fun deLaColaDeCobros(venueId: String, desdeMillis: Long): List<CobroSinReproducir> =
        pendingPaymentDao.forVenue(venueId)
            .filter { it.syncStatus in COLA_VIVA }
            .filter { it.method == METODO_EFECTIVO }
            .filter { it.createdAt >= desdeMillis }
            .map {
                CobroSinReproducir(
                    orderId = it.orderId?.takeIf(String::isNotBlank),
                    // El arqueo suma el total CON propina, así que el monto que parea
                    // tiene que sumarla también o nunca coincidiría con la fila. Y su redondeo de efectivo: al cajón entró $40.00.
                    totalCents = it.amountCents + it.tipCents + it.cashRoundingCents,
                    llave = it.id,
                )
            }

    /**
     * 🔴 D2, rediseño r9 (Codex r9 #2) y Codex r11 #2: la pareja exacta de las copias locales [copias] de una caja (id de la venta del
     * cajón → llave `K`), para cada cobro de efectivo PURO de [cajas] que todavía puede subir ([todaviaPuedeSubir]), sin la ventana de
     * la caja. Cada uno protege EXACTAMENTE su venta (`idDeLaVentaEnEfectivo(K)`) mientras el servidor no la reclame.
     *
     * 🔴 D5 · T (Codex b1-r1 #2): de las DOS colas. El efectivo de una mesa va como `PAY_CASH` en la cola de mesas, cuyo id ES la
     * llave del cobro desde B0. Cuenta el PENDING sin retención Q15 (el retenido no sale solo y puede haber aterrizado; el REJECTED,
     * como el FAILED de la otra cola, no protege: ante la duda, sobrante y nunca faltante), de una de [cajas] según su payload y de
     * efectivo puro (sin `method` ni `tenderTypeId`). Ningún `PAY_CASH` pasa por HELD.
     *
     * Arranca de las copias: sin copias no se lee nada. Los ids del cajón son el UUID v3 de la llave y no se pueden invertir, así que se
     * leen los cobros vivos de ESAS cajas, en tandas de [TANDA_DE_COBROS_VIVOS], y se recorren TODAS (antes se truncaba a los 500 más
     * recientes del negocio y una copia vieja quedaba sin pareja: sobrante falso). Sólo se guardan las parejas de las copias.
     */
    suspend fun paresExactos(venueId: String, cajas: Collection<String>, copias: Set<String>): Map<String, String> {
        if (copias.isEmpty() || cajas.isEmpty()) return emptyMap()
        // Codex r12 #1: TODAS las tandas en UNA lectura transaccional (como iOS). Sueltas, el replay podía subir K entre una y otra:
        // la segunda ya no lo veía y la fusión borraba su copia (sobrante falso).
        return enTransaccion {
            val pares = mutableMapOf<String, String>()
            var despuesDe = Long.MIN_VALUE
            var despuesDeId = ""
            while (true) {
                val tanda = pendingPaymentDao.cobrosDeEfectivoVivos(venueId, cajas.toList(), despuesDe, despuesDeId, TANDA_DE_COBROS_VIVOS)
                for (cobro in tanda) {
                    if (!todaviaPuedeSubir(cobro) || cobro.method != METODO_EFECTIVO || cobro.tenderTypeId != null) continue
                    val venta = CashDrawerRepository.idDeLaVentaEnEfectivo(cobro.id)
                    if (venta in copias) pares[venta] = cobro.id
                }
                if (tanda.size < TANDA_DE_COBROS_VIVOS || pares.size == copias.size) break
                despuesDe = tanda.last().createdAt
                despuesDeId = tanda.last().id
            }
            // D5 · T: la cola de mesas, en la MISMA lectura transaccional (el replay no puede subir K entre una cola y otra).
            if (pares.size < copias.size) for (cobro in intentDao.pendingPayloads(venueId, SyncIntentTypes.PAY_CASH)) {
                val caja = cajaDelPayload(cobro.payloadJson) ?: continue
                if (cobro.id.isBlank() || cobro.q15Reason != null || caja !in cajas || !esEfectivoPuro(cobro.payloadJson)) continue
                val venta = CashDrawerRepository.idDeLaVentaEnEfectivo(cobro.id)
                if (venta in copias) pares[venta] = cobro.id
            }
            pares
        }
    }

    private suspend fun <T> enTransaccion(bloque: suspend () -> T): T =
        if (database == null) bloque() else database.withTransaction { bloque() }

    /** Un `PAY_CASH` declarado a mano (`method`) o con un tipo del catálogo (`tenderTypeId`) no es efectivo puro (mismo criterio que la otra cola). */
    private fun esEfectivoPuro(payloadJson: String): Boolean = runCatching {
        val obj = json.parseToJsonElement(payloadJson) as JsonObject
        obj["method"] == null && obj["tenderTypeId"] == null
    }.getOrDefault(false)

    /**
     * El `PAY_CASH` del outbox trae el importe partido en `amountCents` y `tipCents`
     * (ver `PaymentFlowViewModel.recordCashPaymentForOrder`), que sumados son
     * exactamente lo que entró al cajón.
     */
    private suspend fun deLosIntentsDelOutbox(venueId: String, desdeMillis: Long): List<CobroSinReproducir> =
        intentDao.pendingPayloads(venueId, SyncIntentTypes.PAY_CASH)
            .filter { it.createdAt >= desdeMillis }
            .mapNotNull { pendiente ->
            runCatching {
                val obj = json.parseToJsonElement(pendiente.payloadJson) as JsonObject
                // Un cobro declarado a mano no entra al cajón, así que tampoco puede
                // proteger una fila (mismo criterio que la otra cola).
                if (obj["method"] != null) return@runCatching null
                val total = (obj["amountCents"]?.jsonPrimitive?.intOrNull ?: 0) +
                    (obj["tipCents"]?.jsonPrimitive?.intOrNull ?: 0) +
                    (obj["cashRoundingCents"]?.jsonPrimitive?.intOrNull ?: 0)
                if (total <= 0) return@runCatching null
                CobroSinReproducir(
                    // D5 · T: la mesa del servidor por la cola (B1) trae `orderId` en vez de `localOrderId`.
                    orderId = (obj["localOrderId"]?.jsonPrimitive?.contentOrNull ?: obj["orderId"]?.jsonPrimitive?.contentOrNull)
                        ?.takeIf(String::isNotBlank),
                    totalCents = total,
                    // D5 · T: su id es la llave (B0). Si la pasada exacta lo usa, lo consume y ya no protege otra fila.
                    llave = pendiente.id.takeIf(String::isNotBlank),
                )
            }.getOrNull()
        }

    /**
     * 🔴 BARRERA DEL CIERRE (efectivo sin red en el turno correcto, 21-oct-2026): la caja de cada cobro de esta sucursal que
     * TODAVÍA PUEDE SUBIR, una entrada por cobro, de las dos colas. El cierre encolado de una caja espera mientras su caja
     * aparezca aquí (`CashDrawerRepository`, [elCierreEspera]).
     *
     * Cuenta lo que la cola o una persona todavía pueden mandar ([todaviaPuedeSubir]): pendientes, en envío, reservados sin
     * decidir y retenidos por precio (Q16, se sueltan solos). NO cuenta el rechazo definitivo (FAILED, Review Focus #2) ni lo
     * que ya nunca va a salir (un «no se cobró» guardado como evidencia): esperarlos detendría el cierre sin razón.
     * Todos los métodos cuentan, no sólo efectivo: el turno firma las ventas de todos.
     */
    suspend fun cajasDeCobrosPorSubir(venueId: String): List<String> =
        pendingPaymentDao.forVenue(venueId).filter { todaviaPuedeSubir(it) }.mapNotNull { it.cashDrawerSessionId?.takeIf(String::isNotBlank) } +
            intentDao.pendingPayloads(venueId, SyncIntentTypes.PAY_CASH).mapNotNull { cajaDelPayload(it.payloadJson) }

    /**
     * 🔴 vc-r3-final #2 (regla del mercado C): cuántos cobros de [cajaDelCobro] SIN caja (sin `cashDrawerSessionId`; los de antes de
     * abrir) cobrados en [desdeMillis, hastaMillis) todavía pueden subir, de las dos colas. El cierre de esa caja los espera: el SERVIDOR
     * los suma a la caja que abrió después («antes de abrir») sólo si llegan ANTES de que cierre; después del cierre ya no, y el corte
     * firmaba un sobrante falso. «Ninguna» no es de ninguna caja. El rechazo definitivo (FAILED) y lo que espera a una persona no
     * cuentan ([todaviaPuedeSubir]); del outbox, sólo lo PENDIENTE sin marca. Todos los métodos, como [cajasDeCobrosPorSubir].
     */
    suspend fun cobrosSinCajaPorSubir(venueId: String, cajaDelCobro: String, desdeMillis: Long, hastaMillis: Long): Int {
        fun esDeLaCaja(caja: String?) = (caja?.takeIf { it.isNotBlank() } ?: CAJA_PRINCIPAL) == cajaDelCobro
        fun enVentana(t: Long) = t >= desdeMillis && t < hastaMillis
        val deLaCola = pendingPaymentDao.forVenue(venueId).count {
            todaviaPuedeSubir(it) && it.cashDrawerSessionId.isNullOrBlank() && enVentana(it.createdAt) && esDeLaCaja(it.cajaDelCobro)
        }
        val deMesas = intentDao.pendingPayloads(venueId, SyncIntentTypes.PAY_CASH).count { p ->
            p.q15Reason == null && cajaDelPayload(p.payloadJson) == null && enVentana(p.createdAt) &&
                esDeLaCaja(runCatching { (json.parseToJsonElement(p.payloadJson) as JsonObject)["cajaDelCobro"]?.jsonPrimitive?.contentOrNull }.getOrNull())
        }
        return deLaCola + deMesas
    }

    /**
     * Task 16 (hz:de3ca3e4:D1): lo que ESTE aparato cobró en efectivo SIN caja (sin `cashDrawerSessionId`) desde [desdeMillis] en la
     * caja [cajaDelCobro] (`PRINCIPAL` o el id; una fila sin caja anotada, de antes de varias cajas, cuenta como la principal) y que
     * sigue en sus colas. Es la línea «Este aparato ya cobró…» de la hoja «Abrir caja» cuando el SERVIDOR no contesta. Devuelve
     * (centavos, hora del primero) o null si no hay nada. Sólo efectivo puro (ni tipos del catálogo ni métodos a mano).
     */
    suspend fun efectivoSinCajaDeHoy(venueId: String, cajaDelCobro: String, desdeMillis: Long): Pair<Int, Long>? {
        fun esDeLaCaja(caja: String?) = (caja?.takeIf { it.isNotBlank() } ?: CAJA_PRINCIPAL) == cajaDelCobro
        var cents = 0
        var desde: Long? = null
        fun sumar(total: Int, hora: Long) {
            if (total <= 0) return
            cents += total
            desde = desde?.let { minOf(it, hora) } ?: hora
        }
        pendingPaymentDao.forVenue(venueId)
            .filter { todaviaPuedeSubir(it) && it.method == METODO_EFECTIVO && it.tenderTypeId == null }
            .filter { it.cashDrawerSessionId.isNullOrBlank() && it.createdAt >= desdeMillis && esDeLaCaja(it.cajaDelCobro) }
            .forEach { sumar(it.amountCents + it.tipCents + it.cashRoundingCents, it.createdAt) }
        intentDao.pendingPayloads(venueId, SyncIntentTypes.PAY_CASH)
            .filter { it.createdAt >= desdeMillis && it.q15Reason == null && cajaDelPayload(it.payloadJson) == null }
            .forEach { pendiente ->
                runCatching {
                    val obj = json.parseToJsonElement(pendiente.payloadJson) as JsonObject
                    if (obj["method"] != null || obj["tenderTypeId"] != null) return@runCatching
                    if (!esDeLaCaja(obj["cajaDelCobro"]?.jsonPrimitive?.contentOrNull)) return@runCatching
                    sumar(
                        (obj["amountCents"]?.jsonPrimitive?.intOrNull ?: 0) + (obj["tipCents"]?.jsonPrimitive?.intOrNull ?: 0) +
                            (obj["cashRoundingCents"]?.jsonPrimitive?.intOrNull ?: 0),
                        pendiente.createdAt,
                    )
                }
            }
        return desde?.let { cents to it }
    }

    /**
     * La poda del alias (`CashDrawerRepository.aliasTrasPodar`): toda caja que nombra algo que todavía se puede mandar — los
     * cobros en cualquier estado menos SYNCED (FAILED incluido: el gerente lo reintenta, Codex r3 #4) y los `PAY_CASH` /
     * `OPEN_TABLE` pendientes del outbox.
     */
    suspend fun cajasReferenciadas(venueId: String): Set<String> = buildSet {
        pendingPaymentDao.forVenue(venueId).filter { it.syncStatus != PaymentSyncStatus.SYNCED.name }
            .mapNotNullTo(this) { it.cashDrawerSessionId?.takeIf(String::isNotBlank) }
        for (tipo in listOf(SyncIntentTypes.PAY_CASH, SyncIntentTypes.OPEN_TABLE)) {
            intentDao.pendingPayloads(venueId, tipo).mapNotNullTo(this) { cajaDelPayload(it.payloadJson) }
        }
    }

    companion object {
        /**
         * 🔴 **CUÁNTO DESFASE DE RELOJ SE TOLERA EN LA VENTANA DE LA CAJA: 5 MINUTOS,
         * Y HACIA ADELANTE.**
         *
         * `createdAt >= openedAt` suena a una comparación de fechas. No lo es: compara
         * **DOS RELOJES DISTINTOS**. El `openedAt` lo escribe el SERVER; el `createdAt`
         * de un cobro encolado lo estampa este APARATO
         * (`System.currentTimeMillis()`). Nadie los sincroniza, así que "¿este cobro es
         * de ESTA caja?" no se puede contestar con precisión de segundos.
         *
         * Las dos direcciones, medidas con \$5,300.00 de verdad en el cajón:
         *
         * ```
         *  APARATO ADELANTADO 5 min → un cobro atorado de 3 min ANTES de abrir queda
         *      estampado 2 min DESPUÉS, entra en la ventana y protege una copia local
         *      de una venta que el server YA confirmó → 560000 en pantalla.
         *      **FALTANTE de $300**: la dirección que hace que acusen a un cajero.
         *  APARATO ATRASADO 5 min → un cobro legítimo queda estampado antes de la
         *      apertura, se cae de la ventana y su venta se suelta → 520000.
         *      **SOBRANTE de $300**: nadie acusa a nadie por dinero que le sobra.
         * ```
         *
         * 🔑 **Por eso el margen va hacia ADELANTE (`openedAt + tolerancia`) y no hacia
         * atrás.** Hacia adelante ESTRECHA la ventana: el sello que cae dentro de la
         * banda de duda ya no alcanza para proteger, y el caso ADELANTADO deja de
         * inventar el faltante (530000, que es lo que hay). Hacia atrás la ENSANCHA:
         * dejaría entrar todavía MÁS cobros de antes de abrir, o sea que empuja en la
         * dirección del faltante y ni siquiera saca al caso medido, que ya estaba
         * dentro. Ante la duda se elige siempre el lado que no acusa a nadie, aunque
         * cueste un sobrante — el mismo criterio con el que `FAILED` no protege.
         *
         * ⚠️ **Lo que esto CUESTA, declarado:** una venta cobrada sin red en los
         * primeros 5 minutos de la caja, con el reloj perfecto, se queda sin protección
         * y deja sobrante. Sólo muerde cuando el server confirma OTRA venta en el mismo
         * payload — si no confirma ninguna, el guard de `tiposABorrar` ya impide barrer.
         *
         * ⚠️ **Y lo que NO arregla:** un desfase MAYOR que la tolerancia devuelve el
         * faltante. Un margen lo bastante ancho para tapar cualquier reloj dejaría
         * entrar cobros de verdad viejos, que es la fuga que la ventana vino a cerrar.
         * Cinco minutos cubren un reloj sin NTP; media hora ya es un aparato mal
         * configurado y eso se arregla en el aparato, no aflojando el arqueo. Anclado
         * con su número en `CashDrawerRelojDesfasadoTest`.
         *
         * 🔴 Se espeja por VALOR EXACTO con iOS (`PendingCashSales.toleranciaDeReloj`,
         * 5 min). Moverlo —o darle la vuelta al signo— en un repo y no en el otro
         * devuelve el defecto del 2026-08-16: la misma caja dando dos arqueos distintos
         * según el aparato.
         */
        internal const val TOLERANCIA_DE_RELOJ_MILLIS = 5 * 60_000L

        /** El campo del payload de un intent (`PAY_CASH`, `OPEN_TABLE`) con la caja de la venta. Mismo nombre que la columna. */
        internal const val CAMPO_DE_LA_CAJA = "cashDrawerSessionId"

        /** La caja que trae el payload de un intent, o `null` si no la trae (intent de antes) o no se puede leer. */
        internal fun cajaDelPayload(payloadJson: String): String? = runCatching {
            ((Json.parseToJsonElement(payloadJson) as? JsonObject)?.get(CAMPO_DE_LA_CAJA) as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()

        /**
         * ¿Este cobro todavía puede subir? Lo decide si espera el cierre de su caja. PENDIENTE o en envío, salvo que esté
         * retenido para siempre (sólo la espera de precio Q16 se suelta sola); reservado SIN decidir (una persona puede decir
         * «sí se cobró»). FAILED, SYNCED y lo que una persona ya decidió no: nunca van a salir solos.
         */
        internal fun todaviaPuedeSubir(fila: com.avoqado.pos.core.data.local.database.PendingPaymentEntity): Boolean = when (fila.syncStatus) {
            PaymentSyncStatus.PENDING.name, PaymentSyncStatus.SYNCING.name ->
                fila.q15Reason == null || fila.q15Reason == com.avoqado.pos.payment.data.ConciliacionDelCobro.PRICE_PROOF_PENDING
            PaymentSyncStatus.EN_VUELO.name -> fila.q15Reason == null
            else -> false
        }

        /** Un cobro que sigue vivo en la cola. `FAILED` (cuarentena) queda fuera. */
        private val COLA_VIVA = setOf(PaymentSyncStatus.PENDING.name, PaymentSyncStatus.SYNCING.name)

        /** Agregado 5 y Codex r11 #2: de cuántos en cuántos lee la pareja exacta los cobros vivos de la caja (recorre todas las tandas). */
        internal const val TANDA_DE_COBROS_VIVOS = 500

        /** El nombre con el que `CashPaymentRepository` guarda el efectivo. */
        private const val METODO_EFECTIVO = "CASH"

        /**
         * 🔴 Las filas del cajón que el barrido NO puede borrar: las que siguen
         * esperando en una cola.
         *
         * @param ventasLocales las copias locales de `CASH_SALE` de esta caja que el
         *   server NO confirmó (las confirmadas ya se filtraron fuera por quien llama).
         * @param cobrosSinReproducir lo que devolvió [sinReproducir].
         * @param ventasConfirmadasPorPrimeraVez las ventas que el server trae en ESTE
         *   sync y que no son filas mías renombradas — ver
         *   [VentaConfirmadaPorPrimeraVez].
         *
         * 🔴 **Pasada 0 — lo que el server YA cubre deja de ser candidato.** La cola
         * dice "yo todavía no lo he reproducido", no "el server no lo tiene": cuando la
         * respuesta se pierde después del commit, las dos cosas son ciertas a la vez.
         * Cada venta que el server confirma por primera vez RECLAMA una copia local
         * —por orden si la hay, si no por monto y de la más VIEJA hacia adelante— y una
         * fila reclamada ya no se puede proteger. Sin esto, la copia local se salvaba
         * por error junto a la fila del server y la MISMA venta sumaba dos veces:
         * 560000 en pantalla con 530000 en el cajón, que es la dirección que acusa a
         * una persona de robar.
         *
         * De la más VIEJA hacia adelante porque la que el server ya tiene es la que se
         * cobró primero; la reciente es la que sigue esperando. Es el espejo exacto de
         * la pasada de protección, que va de la más reciente hacia atrás.
         *
         * Después, sobre lo que quedó, las dos pasadas de siempre:
         *
         *  1. **Identidad.** Un cobro nombrado con la MISMA orden que la fila es un
         *     hecho, no una inferencia: gana sobre cualquier pareo por monto y CONSUME
         *     ese cobro, para que no pueda además salvar a otra fila.
         *  2. **Monto, de la más reciente hacia atrás.** Es lo único que le queda a la
         *     venta de mostrador. Si dos ventas comparten monto, la que sigue esperando
         *     en la cola es la última cobrada — la más vieja ya se reprodujo y el server
         *     ya la tiene.
         *
         * Cada cobro se consume al usarse: proteger de más reintroduce el doble conteo
         * que el barrido vino a evitar. Sin cobros pendientes se comporta como antes de
         * que este archivo existiera: no protege nada.
         *
         * 🔴 **Pasada exacta (rediseño r9, Codex r9 #2 y r10 #2), antes que las otras dos.** [paresExactos] = id de la
         * venta del cajón → llave de SU cobro, para cada cobro de efectivo puro que todavía puede subir y es de esta caja.
         * Esa venta se conserva mientras el servidor no la haya reclamado (pasada 0), SIN la ventana de 5 minutos: la
         * pareja es por identidad, no por monto, así que no reabre la fuga que cerró la ventana. Y consume su cobro, para
         * que no proteja además otra fila. Las ventas sin llave siguen con la ventana.
         */
        fun ventasProtegidas(
            ventasLocales: List<CashDrawerEventEntity>,
            cobrosSinReproducir: List<CobroSinReproducir>,
            ventasConfirmadasPorPrimeraVez: List<VentaConfirmadaPorPrimeraVez> = emptyList(),
            paresExactos: Map<String, String> = emptyMap(),
            /**
             * 🔴 Codex r14 A1: las ventas locales que NACIERON mientras viajaba la petición de esta respuesta (no estaban en su foto).
             * La respuesta no las conocía: no las puede borrar. Se conservan salvo que la respuesta traiga su reemplazo (pasada 0), y
             * consumen su cobro pendiente (por llave, orden o importe) para no proteger además otra fila.
             */
            nacidasDuranteLaPeticion: Set<String> = emptySet(),
        ): Set<String> {
            if (ventasLocales.isEmpty()) return emptySet()
            val deLaMasRecienteHaciaAtras = ventasLocales.sortedByDescending { it.createdAt }
            val deLaMasViejaHaciaAdelante = deLaMasRecienteHaciaAtras.asReversed()

            // Pasada 0: el server ya las tiene. Primero por orden (identidad), y sólo
            // las que no encontraron orden compiten por monto — el mismo orden con el
            // que se decide la protección, para que las dos listas no se contradigan.
            val reclamadas = mutableSetOf<String>()
            // 🔴 D23 (F2): una venta con la llave de su cobro que ninguna copia adoptó no es la copia de ningún cobro de este
            // aparato: la venta de otro aparato del mismo importe (o de la misma mesa) ya no se lleva la copia de un cobro mío que
            // sigue en la cola, tenga o no pareja exacta. Las filas que no son copia de un cobro (sin llave, de antes) y las ventas
            // sin llave siguen como siempre.
            fun puedeReclamar(confirmada: VentaConfirmadaPorPrimeraVez, copia: CashDrawerEventEntity) = copia.id !in reclamadas &&
                !(confirmada.deOtroCobro && CashDrawerRepository.esCopiaDeUnCobro(copia.id)) &&
                // Codex POS r2 #2: la protección por llave va ANTES de cualquier pareo: una venta sin llave no se lleva la copia de un
                // cobro que sigue en la cola (su K vive en [paresExactos]).
                !(confirmada.sinLlave && copia.id in paresExactos)
            val sinOrdenQueParear = mutableListOf<VentaConfirmadaPorPrimeraVez>()
            for (confirmada in ventasConfirmadasPorPrimeraVez) {
                val orderId = confirmada.orderId?.takeIf(String::isNotBlank)
                val porOrden = orderId?.let { buscada ->
                    deLaMasViejaHaciaAdelante.firstOrNull { puedeReclamar(confirmada, it) && it.orderId == buscada }
                }
                if (porOrden != null) reclamadas += porOrden.id else sinOrdenQueParear += confirmada
            }
            // 🔴 Redondeo de efectivo: por monto se reclama PRIMERO una copia sin pareja exacta y sólo después la de un cobro que sigue
            // por subir (su llave la protege). Con el redondeo muchas ventas quedan en $40.00 justos: la de otra caja ya no se lleva la
            // venta tecleada que espera en la cola si hay otra copia de ese importe que nadie protege.
            val porLlaveAlFinal = compareBy<CashDrawerEventEntity> { it.id in paresExactos }
            for (confirmada in sinOrdenQueParear) {
                val porMonto = deLaMasViejaHaciaAdelante.sortedWith(porLlaveAlFinal).firstOrNull {
                    puedeReclamar(confirmada, it) && it.amountCents == confirmada.totalCents
                }
                if (porMonto != null) reclamadas += porMonto.id
            }

            val pendientes = cobrosSinReproducir.toMutableList()
            val protegidas = mutableSetOf<String>()

            for (venta in deLaMasRecienteHaciaAtras) {
                val llave = paresExactos[venta.id] ?: continue
                if (venta.id in reclamadas) continue
                protegidas += venta.id
                pendientes.indexOfFirst { it.llave == llave }.takeIf { it >= 0 }?.let { pendientes.removeAt(it) }
            }
            for (venta in deLaMasRecienteHaciaAtras) {
                if (venta.id !in nacidasDuranteLaPeticion || venta.id in reclamadas || venta.id in protegidas) continue
                protegidas += venta.id
                val orderId = venta.orderId?.takeIf(String::isNotBlank)
                val i = orderId?.let { o -> pendientes.indexOfFirst { it.orderId == o } }?.takeIf { it >= 0 }
                    ?: pendientes.indexOfFirst { it.totalCents == venta.amountCents }.takeIf { it >= 0 }
                i?.let { pendientes.removeAt(it) }
            }
            if (pendientes.isEmpty()) return protegidas

            for (venta in deLaMasRecienteHaciaAtras) {
                if (venta.id in reclamadas) continue
                val orderId = venta.orderId?.takeIf(String::isNotBlank) ?: continue
                val i = pendientes.indexOfFirst { it.orderId == orderId }
                if (i >= 0) {
                    pendientes.removeAt(i)
                    protegidas += venta.id
                }
            }

            for (venta in deLaMasRecienteHaciaAtras) {
                if (venta.id in reclamadas || venta.id in protegidas) continue
                val i = pendientes.indexOfFirst { it.totalCents == venta.amountCents }
                if (i >= 0) {
                    pendientes.removeAt(i)
                    protegidas += venta.id
                }
            }
            return protegidas
        }
    }
}
