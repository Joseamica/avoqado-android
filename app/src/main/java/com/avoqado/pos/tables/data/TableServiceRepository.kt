package com.avoqado.pos.tables.data

import android.util.Log
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.CargaDeFondo
import com.avoqado.pos.core.data.network.SelloDePeticion
import com.avoqado.pos.core.data.network.sinConfirmarTrasAutorizar
import com.avoqado.pos.core.data.sync.tipoDelPedido
import com.avoqado.pos.core.domain.printing.LetreroDeCocina
import com.avoqado.pos.core.domain.printing.NOTA_SIN_CONFIRMAR
import com.avoqado.pos.core.domain.printing.NotaDeHoy
import com.avoqado.pos.core.domain.printing.notaParaCocina
import com.avoqado.pos.tables.domain.etiquetaDeMesa
import com.avoqado.pos.tables.presentation.EN_EL_LOCAL
import com.avoqado.pos.tables.presentation.alguienEligioSuTipo
import com.avoqado.pos.tables.presentation.etiquetaDelTipoDeOrden
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TableServiceRepository"

/** hz:a3cf9914:D15: los renglones que acepta el SERVIDOR en `baseItemIds` (`TOPE_BASE_DE_LA_COLA` en sync.mobile.service.ts). */
private const val TOPE_BASE_DE_LA_COLA = 500

/**
 * Ola 8 (Codex r12 #3): cómo quedó un Anular / Unir. [AHORA]: el SERVIDOR contestó 2xx. [AL_SINCRONIZAR]: se guardó en la cola (detrás del
 * trabajo de la cuenta, o sin red); su resultado real llega con la cola, y si se rechaza, a la cuarentena. Sólo [AHORA] se anuncia como hecho.
 */
enum class Aplicado { AHORA, AL_SINCRONIZAR }

/** hz:d8f737a3:D3: cómo quedó editar la cuenta y, si el SERVIDOR lo aplicó ya, qué descuentos quitó por ser sólo de la clienta anterior. */
data class DetallesGuardados(
    val aplicado: Aplicado,
    val descuentosQuitados: List<String> = emptyList(),
    /** hz:2eb4740a:D14: por qué el SERVIDOR no movió lo ya enviado ([OrderDetailsResult.sentItemsKept]). */
    val seQuedoIgual: String? = null,
)

/** hz:14c40593:D4: cómo quedó separar y, si el SERVIDOR ya la hizo, la cuenta que nació (en la cola nace con la llave que se mandó). */
data class Separada(val aplicado: Aplicado, val creada: CuentaSeparada? = null)

/** hz:14c40593:D4: lo que se llevó la cuenta nueva y lo que dejó en la original, según lo que se veía al separar (centavos). */
data class ImportesAlSeparar(val importeCents: Int, val restoCents: Int, val sinAjustes: Boolean)

/**
 * Cobrada en el servidor: no se reabre (otro cobro es venta nueva). Cancelada o borrada NO cuentan: un abono cobrado sin red
 * que llega tarde la reabre (avoqado-server `estadoAlRecibirDinero`, `services/shared/orderBalance.ts`; Codex r7).
 */
private const val CUENTA_COBRADA = "COMPLETED"
private val CUENTA_ANULADA = setOf("CANCELLED", "DELETED")

/** hz:14c40593:D4: lo que se encola de una cuenta sin cambiar lo que debe. Separar sí lo cambia, y deja escrito el importe exacto. */
private val NO_CAMBIAN_EL_IMPORTE = setOf("MOVE_ORDER", "ASSIGN_ORDER", "UPDATE_DETAILS", "SPLIT_ORDER")

/**
 * ¿Cerrada para siempre a ojos del plano? Cobrada no se reabre (otro cobro es venta nueva). Anulada o borrada SÍ se reabre si
 * le llega un abono ya cobrado (Codex r7): en una mesa activa volvería a salir en /tables, en una archivada no, y ahí se
 * conserva. Sin esto, la mesa abierta sin red y anulada quedaba ocupada para siempre (Codex r2 de la iOS 1.15.5).
 */
internal fun cerradaParaElPlano(estado: String?, mesaActiva: Boolean): Boolean =
    estado == CUENTA_COBRADA || (estado in CUENTA_ANULADA && mesaActiva)

/**
 * TABLE_SERVICE (PRO) — floor-plan state + table lifecycle for the restaurant
 * mode. Thin wrapper over the /mobile table endpoints (which delegate to the
 * same TPV services, so status transitions match the terminal 1:1).
 *
 * Distinct from [TablesRepository] (the lightweight id/number list the
 * reservations table-picker uses) — this one carries live status, canvas
 * position and the open order per table.
 */
@Singleton
class TableServiceRepository @Inject constructor(
    private val apiService: ApiService,
    private val payloadCache: com.avoqado.pos.core.data.local.PayloadCache,
    private val syncOutbox: com.avoqado.pos.core.data.sync.SyncOutbox,
    private val tableSession: TableSession,
    /** Quién puede liquidar un cheque ajeno (`tables:pay-any`) y quién puede liberar la mesa (`tables:update`, [clearTable]). */
    private val roleManager: com.avoqado.pos.core.domain.RoleManager,
    private val draftStore: TableRoundDraftStore,
    /** Colores de mesa por tiempo: el ajuste de la sucursal, guardado aparte del plano ([RegistroDeColores]). */
    private val secureStorage: com.avoqado.pos.core.data.local.SecureStorage,
    /** hz:0555ee15:D28: la hoja «CANCELADO» de la cocina. Hilt SIEMPRE la inyecta; opcional sólo por las pruebas que no la usan. */
    private val cancelacionEnPapel: com.avoqado.pos.core.domain.printing.CancelacionEnPapel? = null,
) {
    // MARK: - Offline fallback (Corte B2)

    /** Red caída/timeout — nunca un rechazo de negocio del server. */
    private fun isNetworkError(e: Throwable): Boolean = when (e) {
        is java.io.IOException -> true
        is retrofit2.HttpException -> e.code() in 502..504
        else -> false
    }

    /**
     * hz:dcc82294:D6: la sesión de mesas y la persona guardada. Las dos: al entrar otra persona se guarda primero su nombre, que es el que la
     * cola le pone a la fila, y la sesión de mesas se entera un instante después.
     */
    private fun quienToca(): Pair<Long, String?> = tableSession.contextoActual() to secureStorage.userId

    /**
     * Offline-first Corte B2: si la acción falló POR RED, se vuelve intent
     * (write-ahead al outbox) y la UI sigue como si hubiera funcionado —
     * offline es estado normal, no error. Los rechazos de NEGOCIO del server
     * (403/409/4xx) siguen propagándose tal cual.
     */
    private suspend fun <T> Result<T>.orQueueOffline(
        venueId: String,
        type: String,
        offlineValue: T,
        /** hz:6d7988af:D4: el id del intent; quien mandó una llave en el POST pasa la MISMA, para que el SERVIDOR reconozca el reenvío. */
        id: String = java.util.UUID.randomUUID().toString(),
        /** hz:14c40593:D4: separar guarda la cuenta nueva junto con su fila ([guardarSeparacion]). */
        encolar: suspend (kotlinx.serialization.json.JsonObject) -> Unit = { syncOutbox.enqueue(venueId, type, it, id = id) },
        /** hz:dcc82294:D6: quién y en qué sucursal lo tocó ([quienToca]). Si ya es otro, no se guarda: subiría a su nombre. */
        quien: Pair<Long, String?>? = null,
        payload: suspend kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): Result<T> = recoverCatching { e ->
        // hz:a3cf9914:D28: lo que se reenvió con el PIN del gerente y perdió la respuesta no se encola: la cola lo subiría sin el PIN, y
        // el SERVIDOR quizá ya lo hizo. Sube tal cual y la pantalla dice «No se pudo confirmar».
        fun yaEsOtro() = quien != null && quienToca() != quien
        if (!isNetworkError(e) || e.sinConfirmarTrasAutorizar() || yaEsOtro()) throw e
        val intent = kotlinx.serialization.json.buildJsonObject { payload() }
        if (type !in NO_CAMBIAN_EL_IMPORTE && "deshacerSeparacion" !in intent)
            (intent["localOrderId"] as? kotlinx.serialization.json.JsonPrimitive)?.let { importePorSincronizar(venueId, it.content) }
        if (yaEsOtro()) throw e // armarlo lee el disco: en esa espera también pudo entrar otra persona (hz:dcc82294:D6)
        encolar(intent)
        quedoEnLaFila(id)
        Log.w(TAG, "📴 $type sin red — encolado al outbox")
        offlineValue
    }

    /**
     * Ola 5 (Codex r9 #3): ¿[orderId] es una cuenta provisional (su `OPEN_TABLE` todavía no sube)? La de la sesión activa, o una que el plano
     * enseña como provisional (elegida desde el plano sin abrirla: Anular, Unir, Fusionar).
     */
    /**
     * Ola 7 (Codex r11): cómo sale una cuenta en Anular / Unir, decidido por la COLA y no por el plano (que puede ir atrás). Si algo de la
     * cola nombra la cuenta (su `OPEN_TABLE`, sus rondas…), va por la cola detrás de eso, con su id local en el campo local; si no, por
     * HTTP con el id del servidor. Sin poder leer la cola, por la cola. El id del servidor se resuelve DESPUÉS de mirar la cola: el acuse
     * guarda la liga antes de dejar de estar pendiente, así que «nada pendiente» siempre trae el id real (las dos lecturas no se cruzan).
     */
    private class Envio(val porCola: Boolean, val id: String, val local: Boolean)

    private suspend fun envioDe(venueId: String, elegido: String): Envio {
        val antes = idAlEnviar(venueId, elegido)
        val enCamino = try { syncOutbox.trabajoEnCamino(venueId, llavesEnLaCola(venueId, elegido) + antes) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { true }
        val real = idAlEnviar(venueId, elegido)
        return if (enCamino) Envio(true, elegido, local = real != elegido || esProvisional(elegido)) else Envio(false, real, false)
    }

    /**
     * hz:14c40593:D4 · Con qué ids pudo quedar en la cola lo de una cuenta: el suyo y las otras llaves que trae su última lectura guardada
     * ([OrderDetail.otrasLlaves], lo mismo que pregunta «Pagar»): la nueva, vista con su folio antes de que suba su separación, tiene su
     * efectivo con la llave con que nació aquí. Lee disco.
     */
    internal suspend fun llavesEnLaCola(venueId: String, orderId: String): Set<String> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            draftStore.loadResolved(venueId, orderId).second.cachedCheck?.otrasLlaves.orEmpty().toSet() + orderId
        }

    private fun esProvisional(orderId: String): Boolean {
        val session = tableSession.current()
        return (session?.isProvisional == true && session.orderId == orderId) ||
            _tables.value.any { t -> t.openOrders.any { it.id == orderId && it.isProvisional } }
    }

    /** Ola 6 (r10 r9 #3): el id con que se ENVÍA: si el acuse llegó mientras se revisaba (el efectivo, el lugar), el del SERVIDOR. */
    private suspend fun idAlEnviar(venueId: String, id: String): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { idDelServidor(venueId, id) }.takeIf { it.isNotBlank() } ?: id

    /** Ola 5/7: la cuenta tiene trabajo en la cola: su Anular / Unir va por la cola, detrás de él ([envioDe]). */
    internal class PorLaCola : java.io.IOException("La cuenta tiene trabajo en la cola: va por la cola, detrás de él")

    /**
     * hz:14c40593:D4 · Nada de una cuenta le gana a su separación: con un «Separar» (o un «Deshacer») suyo todavía en la cola, lo demás va
     * detrás aunque haya red. Lo que sólo va en línea ([admiteCola] = false) no llama y pide esperar. No pregunta [envioDe]: ahí la propia
     * ronda retenida ya cuenta como trabajo. Sin poder leer la cola, detrás.
     */
    private suspend fun detrasDeSuSeparacion(venueId: String, orderId: String, admiteCola: Boolean = true) {
        val enCamino = try { syncOutbox.separacionEnCamino(venueId, orderId) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { true }
        if (enCamino) throw if (admiteCola) PorLaCola() else IllegalStateException(com.avoqado.pos.tables.domain.ESPERA_A_QUE_SE_SINCRONICE)
        // hz:4df35876:D1: el envío sigue vivo al salir de la mesa. Si mientras se leía la cola entró otra persona, saldría con la sesión de ella.
        currentCoroutineContext()[FilaDeLaCola]?.let { if (it.quien != quienToca()) throw IllegalStateException(com.avoqado.pos.tables.domain.ENTRO_OTRA_PERSONA) }
    }

    /**
     * hz:dcc82294:D6 · Mover, asignar y los datos de la cuenta: gana el último. Con otro [tipo] igual de esta cuenta esperando en la cola, éste
     * va detrás aunque haya red; si se le adelantara, el viejo subiría después y ganaría. La cola ilegible ya la decidió
     * [detrasDeSuSeparacion], que va antes.
     */
    private suspend fun detrasDeOtroIgual(venueId: String, orderId: String, tipo: String) {
        if (hayOtroIgual(venueId, orderId, tipo)) throw PorLaCola()
    }

    private suspend fun hayOtroIgual(venueId: String, orderId: String, tipo: String): Boolean =
        try { syncOutbox.filasSinResolverDeLaOrden(venueId, setOf(orderId)).any { it.tipo == tipo &&
            it.estado != com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }

    /** El id de una cuenta abierta sin red en este aparato, aunque su apertura se acabe de confirmar: el SERVIDOR no la conoce por él. */
    private fun esIdLocal(orderId: String): Boolean = esProvisional(orderId) || tableSession.current()?.localOrderId == orderId

    /** orderId real, o localOrderId si es un id local ([esIdLocal]) o lo era al tocar ([eraLocal]: el mesero pudo salir ya de la mesa). */
    private fun kotlinx.serialization.json.JsonObjectBuilder.putOrderRef(orderId: String, eraLocal: Boolean = false) {
        if (eraLocal || esIdLocal(orderId)) {
            put("localOrderId", kotlinx.serialization.json.JsonPrimitive(orderId))
        } else {
            put("orderId", kotlinx.serialization.json.JsonPrimitive(orderId))
        }
    }

    /** Blob que espejamos a disco: mesas + regla de propiedad (Corte A offline). */
    @kotlinx.serialization.Serializable
    private data class TablesCacheBlob(
        val tables: List<DiningTable> = emptyList(),
        val enforced: Boolean = false,
        val staffId: String? = null,
        val canManageAll: Boolean = true,
        /** Plano en el POS (2026-10-09): la versión de estas mesas — lo guardado al día no se vuelve a bajar. */
        val tablesVersion: String? = null,
        val floorPlanVersion: String? = null,
        /** D8: las cuentas cobradas y soltadas sin red en este aparato (viajan con el plano, en la misma escritura). */
        val liberadasSinRed: List<LiberadaSinRed> = emptyList(),
        /** D8: la última respuesta buena de /tables dijo que el servidor entiende `OPEN_TABLE.visitaNueva`. */
        val servidorConVisitaNueva: Boolean = false,
        /** Codex r6 #5 y r7: la secuencia de la última apertura con nombre confirmada que una respuesta buena de /tables ya resolvió. */
        val ultimaConfirmadaVista: Long = 0,
    )

    /**
     * D8 (hz:033d44ca:D8, 16-nov-2026): una cuenta que ESTE aparato cobró por completo y soltó sin red. Su cobro y su «liberar mesa» van
     * en la cola de mesas; la mesa se ve libre en este plano y se le puede abrir otra cuenta (que sale DESPUÉS por la misma cola). Mientras
     * su trabajo siga en camino, una respuesta de /tables que aún la traiga no la vuelve a pintar. Si el SERVIDOR rechaza su cobro o su
     * «liberar», la marca se borra y la cuenta vuelve al plano desde [cuentas] (también sin red: el aparato ya sabe del rechazo).
     */
    @kotlinx.serialization.Serializable
    data class LiberadaSinRed(
        val tableId: String,
        /** Los ids de la cuenta (el local y el del servidor, si ya se conoce). */
        val ids: Set<String>,
        /** El intent `CLEAR_TABLE` que la soltó. */
        val clearIntentId: String,
        /** Las cuentas que se quitaron del plano, tal como estaban: se devuelven si se rechaza su cobro o su «liberar» (Codex r1 #4). */
        val cuentas: List<OpenCheckSummary> = emptyList(),
        val enMillis: Long = 0,
        /** La mesa como estaba, sin cuentas (Codex r4 #2): si después falta en el listado (la archivaron), se rearma para devolverlas. */
        val mesa: DiningTable? = null,
    )

    /**
     * Colores de mesa por tiempo: el ajuste y la versión de mesas con que se guardó. Se escribe ANTES que el plano; al arrancar, si su
     * versión no es la del plano guardado, la versión queda desconocida y la primera consulta vuelve a pedir /tables (así llega el ajuste).
     */
    @kotlinx.serialization.Serializable
    private data class RegistroDeColores(val ajuste: TableTimeColors? = null, val tablesVersion: String? = null)

    private val floorWrites = Mutex()
    @Volatile private var loadedVenueId: String? = null
    /** D26: la sucursal cuyas mesas están en [tables] (o se están cargando). */
    val sucursalCargada: String? get() = loadedVenueId
    /** D8: las marcas vivas de la sucursal cargada ([LiberadaSinRed]); se escriben siempre junto con el plano. */
    @Volatile private var liberadas: List<LiberadaSinRed> = emptyList()
    /** D8 (Codex r1 #6): sólo con un servidor que entiende la visita nueva se suelta una mesa sin red (uno viejo podría juntarlas). */
    @Volatile private var servidorConVisitaNueva: Boolean = false
    /** Codex r6 #5 y r7: hasta qué secuencia de la cola /tables ya resolvió las aperturas confirmadas; viaja con el plano. */
    @Volatile private var ultimaConfirmadaVista: Long = 0
    // Un GET /tables a la vez: dos en el aire pueden llegar al revés y la foto vieja pisar a la nueva.
    // ponytail: si un GET se cuelga, los demás esperan su timeout; cola por sucursal si algún día estorba.
    private val refrescos = Mutex()

    private val cacheJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /**
     * Un aviso para el plano que no es de ningún cambio que se tocó en la mesa (hz:14c40593:D4: el cobro que al subir quedó en otra cuenta).
     * Lo de los cambios lo deja [aunqueSalgaDeLaMesa]. Se queda en [TableSession.avisos] hasta que se termina de leer, en su sucursal.
     */
    fun avisarAlPlano(texto: String) = tableSession.avisos.dejar(AvisosDeMesa.Aviso(texto, AvisosDeMesa.Tipo.NEUTRAL, secureStorage.venueId))

    /**
     * D20 (hz:0c7658c1:D20): las mesas cuya apertura sin red rechazó el SERVIDOR y que ya salieron del plano. El plano las avisa UNA vez
     * ([tomarAvisoDeAperturasRechazadas]). Sólo en memoria: si la app muere antes, se pierde el aviso, no la evidencia (sigue en
     * «Operaciones por revisar»).
     */
    private val aperturasRechazadasPorAvisar = java.util.concurrent.ConcurrentLinkedQueue<PorAvisar>()
    private class PorAvisar(val venueId: String, val nombre: String, val separada: Boolean)
    /** Las ya avisadas (sucursal, cuenta): una foto del plano que no se pudo guardar no repite el aviso (Codex r1 #5). */
    private val avisadas: MutableSet<Pair<String, String>> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Sólo las de [venueId] (Codex r1 #8): las de otra sucursal se descartan. */
    fun tomarAvisoDeAperturasRechazadas(venueId: String?): Pair<String, String>? {
        val suyas = generateSequence { aperturasRechazadasPorAvisar.poll() }.filter { it.venueId == venueId }.toList()
        val nombres = suyas.map { it.nombre }
        // hz:14c40593:D4: si también se rechazó la mesa de la que salió, no hay original: todas «no se pudieron abrir».
        return if (suyas.isNotEmpty() && suyas.all { it.separada }) com.avoqado.pos.tables.domain.avisoDeSeparacionesRechazadas(nombres)
            else com.avoqado.pos.tables.domain.avisoDeAperturasRechazadas(nombres)
    }

    private val _tables = MutableStateFlow<List<DiningTable>>(emptyList())
    val tables: StateFlow<List<DiningTable>> = _tables.asStateFlow()

    private val _tableTimeColors = MutableStateFlow<TableTimeColors?>(null)
    /** Colores de mesa por tiempo de la sucursal cargada; null = sin colores (apagado, o un servidor que no los conoce). */
    val tableTimeColors: StateFlow<TableTimeColors?> = _tableTimeColors.asStateFlow()
    /** Lo último que se leyó o escribió en disco: si no cambia, no se vuelve a escribir. */
    @Volatile private var registroEnDisco: RegistroDeColores? = null

    /**
     * Lo marca el sondeo de la pantalla (`TablesVersionPoller`) con un 404 de /tables/version. Con él, un /tables sin versión es de un
     * servidor viejo y apaga los colores; sin él, un /tables sin versión puede ser del nuevo que no pudo calcularla, y se conservan.
     */
    @Volatile var servidorViejo: Boolean = false

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _falloSinMesas = MutableStateFlow<com.avoqado.pos.core.data.network.FalloDeLectura?>(null)
    /**
     * hz:133bb4b6:D2: la última carga de la sucursal falló y el aparato no tiene nada guardado de ella. Con esto la lista vacía
     * NO es «No hay mesas configuradas» (la sucursal puede tener mesas que nunca bajaron). Null: cargó, o hay algo guardado.
     */
    val falloSinMesas: StateFlow<com.avoqado.pos.core.data.network.FalloDeLectura?> = _falloSinMesas.asStateFlow()

    /**
     * Propiedad de mesa ("Solo el propietario puede modificar sus mesas").
     * El server manda el switch + si YO puedo saltármelo (tables:manage-all)
     * como siblings del listado de mesas. Default = regla apagada (histórico).
     */
    data class TableOwnership(
        val enforced: Boolean = false,
        val staffId: String? = null,
        val canManageAll: Boolean = true,
        /**
         * `tables:pay-any` — puedo LIQUIDAR el cheque de otro sin poder editarlo.
         *
         * No viene del payload del server (el blob `viewer` sólo trae
         * `canManageAllTables`): sale de la lista efectiva de permisos del login,
         * vía `RoleManager.canSettleAnyTable`. Por eso tampoco se cachea en disco
         * junto al plano — se recalcula, que es gratis y siempre está fresco.
         */
        val canPayAny: Boolean = false,
    ) {
        /** ¿Esta cuenta es intocable para mí? (la regla la refuerza el server; esto pinta la UI) */
        fun isLockedForMe(ownerId: String?): Boolean = enforced && !canManageAll && ownerId != null && ownerId != staffId

        /**
         * ¿No puedo ni COBRARLA?
         *
         * 🔴 Editar y cobrar dejaron de ser la misma pregunta. El server exime la
         * ruta de cobro de la propiedad de mesa con `tables:pay-any`
         * (`PAYMENT_OWNERSHIP_OVERRIDES`), así que el cajero liquida cualquier
         * cheque sin ganar el derecho a tocarlo. Mientras esto colgó de
         * `isLockedForMe`, la app le negaba el cobro que el server ya le concedía
         * — y el gate del cliente era lo único que bloqueaba.
         */
        fun isLockedForPayment(ownerId: String?): Boolean = isLockedForMe(ownerId) && !canPayAny
    }

    private val _ownership = MutableStateFlow(TableOwnership())
    val ownership: StateFlow<TableOwnership> = _ownership.asStateFlow()

    /** Plano en el POS (spec 2026-10-09 §4.1): versión de mesas de la última respuesta buena (o de la guardada). */
    @Volatile
    var tablesVersion: String? = null
        private set

    /**
     * La versión del plano que trajo esa misma respuesta de /tables. Es un flujo porque el armado del plano la observa: tras
     * un fallo parcial, /tables puede volver con la MISMA lista (no re-emite) y sólo cambia esta versión (auditoría Codex del
     * código, hallazgo 1). Se asigna ANTES que las mesas.
     */
    private val _floorPlanVersionFromTables = MutableStateFlow<String?>(null)
    val floorPlanVersionFromTablesFlow: StateFlow<String?> = _floorPlanVersionFromTables.asStateFlow()
    val floorPlanVersionFromTables: String? get() = _floorPlanVersionFromTables.value

    /**
     * Cambiar de sucursal vacía mesas, propiedad y VERSIONES antes de hidratar la nueva: la versión de A nunca se compara
     * con la de B. Siempre dentro de `floorWrites` (el Mutex no es reentrante: no lo tomes aquí).
     */
    private suspend fun mirarA(venueId: String) {
        if (loadedVenueId == venueId) return
        loadedVenueId = venueId
        _tables.value = emptyList()
        _falloSinMesas.value = null
        liberadas = emptyList()
        servidorConVisitaNueva = false
        ultimaConfirmadaVista = 0
        _ownership.value = TableOwnership()
        tablesVersion = null
        _floorPlanVersionFromTables.value = null
        _tableTimeColors.value = null
        registroEnDisco = null
        hydrateFromCache(venueId)
    }

    private suspend fun cachedFloor(venueId: String): TablesCacheBlob? {
        val cached = payloadCache.load(com.avoqado.pos.core.data.local.PayloadCache.TYPE_TABLES, venueId) ?: return null
        return cacheJson.decodeFromString(TablesCacheBlob.serializer(), cached.json)
    }

    /**
     * La cuenta provisional ya no retiene nada en este aparato: ascendida a la real, sin productos sin mandar, CADA ronda del
     * borrador confirmada por la cola (una ronda sin intent —la app murió antes de encolarla— retiene: sólo se vuelve a
     * encolar al abrir la cuenta) y la cola sin nada de ella. Devuelve las rondas que vio (para `sigueSuelta`) o null si
     * retiene. Las rondas sólo las poda la pantalla de la mesa; antes, la mesa cobrada sin red quedaba «Por sincronizar»
     * hasta abrirla. Si algo no se puede leer, retiene.
     * ponytail: el ACKED se purga a los 7 días (`ACKED_TTL_MS`); una ronda purgada antes de un refresco vuelve a retener, como antes.
     */
    private suspend fun rondasSiYaNoRetiene(venueId: String, checkId: String): Set<String>? = try {
        val (id, snapshot) = draftStore.loadResolved(venueId, checkId)
        snapshot.rounds.keys.takeIf {
            id != checkId && snapshot.pending.isEmpty() &&
                snapshot.rounds.keys.all { syncOutbox.observarEstado(it).first() == com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_ACKED } &&
                syncOutbox.trabajoSinResolverDeLaOrden(venueId, setOf(checkId, id)).intents == 0
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * Sin esperas, justo antes de guardar el plano: el borrador sigue como se revisó y nadie tiene la cuenta abierta en el
     * aparato (sólo la pantalla abierta le agrega productos). Entre esto y guardar no hay más esperas que la propia escritura.
     */
    private fun sigueSuelta(venueId: String, checkId: String, rondas: Set<String>): Boolean = try {
        val (id, snapshot) = draftStore.loadResolved(venueId, checkId)
        snapshot.pending.isEmpty() && snapshot.rounds.keys == rondas &&
            tableSession.current()?.idsDeLaOrden?.let { checkId in it || id in it } != true
    } catch (_: Exception) { false }

    /**
     * Estado de la cuenta real en el servidor ([cerradaParaElPlano] decide). Que falte en /tables no prueba que se cerró: una
     * mesa archivada no viene, ni una cuenta movida a ella (Codex r5 #2, r6). Sin respuesta, null (retiene).
     */
    private suspend fun estadoEnServidor(venueId: String, checkId: String): String? = try {
        apiService.getOrderDetailEnSegundoPlano(venueId, draftStore.loadResolved(venueId, checkId).first).order?.status
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /** Provisionales que ya no retenían nada ANTES del GET: sólo a éstas las puede soltar su respuesta (una respuesta vieja no). */
    private suspend fun sueltasAntesDelGet(venueId: String): Set<String> =
        (cachedFloor(venueId)?.tables ?: _tables.value).flatMap { it.openOrders }.filter { it.isProvisional }
            .map { it.id }.filterTo(mutableSetOf()) { rondasSiYaNoRetiene(venueId, it) != null }

    /**
     * hz:14c40593:D4 (A12): mientras su «Separar» siga en la cola, el SERVIDOR todavía cuenta en la original lo que aquí ya está en la cuenta
     * nueva: se queda lo que decía el plano, o la mesa lo sumaría dos veces. Sin poder leer la cola, lo que diga el SERVIDOR.
     */
    private suspend fun sinLoSeparadoAqui(venueId: String, fresh: List<DiningTable>, cached: List<DiningTable>): List<DiningTable> = try {
        val guardadas = cached.flatMap { it.openOrders }.filter { !it.isProvisional || it.importeSabido }
            .associateBy { if (it.isProvisional) idDelServidor(venueId, it.id) else it.id }
        val siguen = fresh.flatMap { it.openOrders }.filter { it.total != (guardadas[it.id] ?: it).total }.map { it.id }.filterTo(mutableSetOf()) { id ->
            syncOutbox.filasSinResolverDeLaOrden(venueId, setOf(id))
                .any { it.tipo == "SPLIT_ORDER" && it.estado != com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED }
        }
        if (siguen.isEmpty()) fresh else fresh.map { mesa ->
            mesa.copy(
                openOrders = mesa.openOrders.map { c -> guardadas[c.id]?.takeIf { c.id in siguen }
                    ?.let { c.copy(total = it.total, itemCount = it.itemCount, saldo = it.saldo) } ?: c },
                currentOrder = mesa.currentOrder?.let { o -> cached.mapNotNull { it.currentOrder }.firstOrNull { it.id == o.id && o.id in siguen } ?: o },
            )
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { fresh }

    /** An early GET cannot erase an OPEN_TABLE or its unsent products. */
    private suspend fun preserveLocalChecks(venueId: String, fresh: List<DiningTable>, cached: List<DiningTable>, sueltas: Set<String>): List<DiningTable> {
        val serverIds = fresh.flatMap { it.openOrders.map { check -> check.id } + listOfNotNull(it.currentOrder?.id) }.toSet()
        // Primero todo lo que espera (la cola); después, sin esperas hasta guardar, la última revisión de cada una.
        val candidatas = cached.flatMap { it.openOrders }.filter { it.isProvisional && it.id in sueltas }
            .mapNotNull { check -> rondasSiYaNoRetiene(venueId, check.id)?.let { check.id to it } }.toMap()
        val locals = cached.mapNotNull { table ->
            val checks = table.openOrders.filter { check ->
                if (!check.isProvisional) false else {
                    draftStore.loadResolved(venueId, check.id).first !in serverIds &&
                        candidatas[check.id]?.let { sigueSuelta(venueId, check.id, it) } != true
                }
            }
            if (checks.isEmpty()) null else table.id to table.copy(openOrders = checks, currentOrder = null)
        }.toMap()
        val merged = fresh.map { table ->
            val local = locals[table.id] ?: return@map table
            table.copy(status = "OCCUPIED", openOrders = table.openOrders + local.openOrders)
        }
        val freshIds = fresh.map { it.id }.toSet()
        return merged + locals.values.filter { it.id !in freshIds }
    }

    /** D20: una apertura sin red que murió: las rondas de su borrador al revisarla y la operación rechazada que sigue a la vista (null = ya no). */
    private class AperturaMuerta(val rondas: Set<String>, val rechazada: String?)

    /**
     * D20 (hz:0c7658c1:D20): las provisionales (del plano o de una cuenta soltada sin red, D8) cuya apertura murió: la cola no tiene
     * NADA suyo en camino y el borrador no las liga a una cuenta del SERVIDOR (un `OPEN_TABLE` aceptado deja la liga ANTES de
     * marcarse ACKED, así que se lee la cola primero y la liga después; Codex r1 #2). O sea: el
     * SERVIDOR rechazó su apertura, o el gerente ya descartó ese rechazo. Una ronda del borrador sin fila en la cola (la app murió antes
     * de encolarla) retiene, como en [rondasSiYaNoRetiene] (Codex r1 #1). Un «liberar» (`CLEAR_TABLE`) pendiente no retiene: sólo
     * suelta la mesa, que es lo mismo que hace esto. Lo que no se puede leer, vive.
     */
    private suspend fun aperturasMuertas(venueId: String, antes: List<DiningTable>, marcas: List<LiberadaSinRed>): Map<String, AperturaMuerta> =
        (antes.flatMap { it.openOrders } + (marcas + liberadas).flatMap { it.cuentas })
            .filter { it.isProvisional }.map { it.id }.distinct()
            .mapNotNull { id -> aperturaMuerta(venueId, id)?.let { id to it } }.toMap()

    private suspend fun aperturaMuerta(venueId: String, id: String): AperturaMuerta? = try {
        // Ya ligada, nunca muere (la liga no se borra): ni se lee la cola.
        if (draftStore.loadResolved(venueId, id).first != id) null else aperturaSinLiga(venueId, id)
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    private suspend fun aperturaSinLiga(venueId: String, id: String): AperturaMuerta? {
        val trabajo = syncOutbox.trabajoSinResolverDeLaOrden(venueId, setOf(id))
        val (resuelta, snapshot) = draftStore.loadResolved(venueId, id)
        return if (trabajo.enCamino == 0 && resuelta == id && snapshot.pending.isEmpty() &&
            snapshot.rounds.keys.all { syncOutbox.observarEstado(it).first() != null })
            AperturaMuerta(snapshot.rounds.keys, listOf(com.avoqado.pos.core.data.sync.SyncIntentTypes.OPEN_TABLE, "SPLIT_ORDER").firstOrNull { it in trabajo.tipos })
        else null
    }

    /**
     * D20: justo antes de guardar, sin más esperas que la escritura (Codex r1 #4), quita del plano las aperturas muertas que nadie
     * tiene abiertas en el aparato ni cambiaron de borrador ([sigueSuelta]). Una mesa que sólo se rearmaba por ellas (el SERVIDOR ya
     * no la trae) se va con ellas. Devuelve el plano y las cuentas que quitó.
     */
    private fun sinAperturasMuertas(venueId: String, tables: List<DiningTable>, delServidor: Set<String>,
        muertas: Map<String, AperturaMuerta>): Pair<List<DiningTable>, Set<String>> {
        val quitar = muertas.filter { (id, m) -> sigueSuelta(venueId, id, m.rondas) }.keys
        if (quitar.isEmpty()) return tables to quitar
        return tables.map { sinCuentas(it, quitar) }
            .filter { it.id in delServidor || it.openOrders.isNotEmpty() || it.currentOrder != null } to quitar
    }

    /** D20: cómo se llama en el aviso la cuenta [id] que estaba en [antes] o en una marca D8 de [marcas]; null si no se sabe. */
    private fun nombreDeLaApertura(id: String, separada: Boolean, antes: List<DiningTable>, marcas: List<LiberadaSinRed>): String? {
        val enElPlano = antes.firstOrNull { t -> t.openOrders.any { it.id == id } }
        val marca = if (enElPlano == null) marcas.firstOrNull { m -> m.cuentas.any { it.id == id } } else null
        val mesa = enElPlano ?: marca?.let { m -> antes.firstOrNull { it.id == m.tableId } } ?: return null
        val cuentas = enElPlano?.openOrders ?: marca?.cuentas.orEmpty()
        val cuenta = cuentas.first { it.id == id }
        if (separada) return "«${com.avoqado.pos.tables.domain.etiquetaDeCuenta(
            com.avoqado.pos.tables.domain.etiquetaDeMesa(mesa.number, mesa.isTabSlot, cuenta.name), cuentas, setOf(id))}»"
        return com.avoqado.pos.tables.domain.nombreEnAvisoDeApertura(mesa.number, mesa.isTabSlot, cuenta.name)
    }

    // MARK: - hz:c17d3715:D1 · de qué mesa es una operación por revisar

    /** Cada cuenta abierta → cómo se llama: «Mesa 5» o, en una ficha de barra, «Juan». */
    private fun nombresDe(mesas: List<DiningTable>): Map<String, String> = mesas.flatMap { mesa ->
        mesa.openOrders.map { it.id to com.avoqado.pos.tables.domain.etiquetaDeMesa(mesa.number, mesa.isTabSlot, it.name) }
    }.toMap()

    private val serieDeNombres = kotlinx.serialization.builtins.MapSerializer(
        kotlinx.serialization.serializer<String>(), kotlinx.serialization.serializer<String>())

    private suspend fun nombresGuardados(venueId: String): Map<String, String> =
        payloadCache.load(com.avoqado.pos.core.data.local.PayloadCache.TYPE_NOMBRES_POR_REVISAR, venueId)
            ?.let { cacheJson.decodeFromString(serieDeNombres, it.json) }.orEmpty()

    /**
     * La cuenta que sale del plano (otra caja la cobró) con algo suyo en la cola conserva su nombre: es justo la que el gerente tiene
     * que ubicar en «Operaciones por revisar». Nunca estorba al plano: si algo falla, la operación sale sin mesa.
     */
    private suspend fun guardarNombresPorRevisar(venueId: String, antes: List<DiningTable>, ahora: List<DiningTable>) {
        val siguen = nombresDe(ahora).keys
        val fuera = nombresDe(antes) - siguen
        if (fuera.isEmpty()) return
        try {
            // Por su id del SERVIDOR: la que se abrió sin red sigue en el plano con él, y si luego se mueve diría la mesa vieja (auditoría r1 #1).
            val salieron = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { fuera.mapKeys { idDelServidor(venueId, it.key) } } - siguen
            if (salieron.isEmpty()) return
            val guardados = nombresGuardados(venueId)
            val nombres = (guardados + salieron).let { todos -> todos.filterKeys(syncOutbox.conAlgoSinResolver(venueId, todos.keys)::contains) }
            if (nombres != guardados) payloadCache.save(com.avoqado.pos.core.data.local.PayloadCache.TYPE_NOMBRES_POR_REVISAR, venueId,
                cacheJson.encodeToString(serieDeNombres, nombres))
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "Sin nombres por revisar: ${e.message}") }
    }

    /**
     * De qué mesa o cuenta es cada operación de [payloads] (su id → lo que se mandó): donde está hoy en el plano, o como se llamaba al salir
     * de él; si no se conoce, la mesa del `tableId`. La que no se sabe no viene: nunca se adivina. No dice si la cuenta sigue abierta, porque
     * el aparato no siempre lo sabe (auditorías r2 y r3): por eso la pantalla la pone junto a la hora en que se hizo.
     */
    suspend fun nombresDeOperaciones(venueId: String, payloads: Map<String, String>): Map<String, String> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (payloads.isEmpty()) return@withContext emptyMap()
            try {
                val mesas = cachedFloor(venueId)?.tables.orEmpty()
                val enElPlano = nombresDe(mesas)
                val guardados = nombresGuardados(venueId)
                payloads.mapNotNull { (id, json) ->
                    val campos = runCatching { cacheJson.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject }.getOrNull()
                        ?.mapNotNull { (k, v) -> (v as? kotlinx.serialization.json.JsonPrimitive)?.let { k to it.content } }.orEmpty()
                    campos.filter { (k, _) -> k.endsWith("orderId", ignoreCase = true) }
                        .mapNotNull { (_, v) -> idDelServidor(venueId, v).let { real -> enElPlano[real] ?: enElPlano[v] ?: guardados[real] } }
                        .ifEmpty { campos.filter { (k, _) -> k == "tableId" }.mapNotNull { (_, v) -> mesas.firstOrNull { it.id == v } }
                            .map { com.avoqado.pos.tables.domain.etiquetaDeMesa(it.number, it.isTabSlot, null) } }
                        .distinct().takeIf { it.isNotEmpty() }?.let { id to it.joinToString(" y ") }
                }.toMap()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyMap() }
        }

    suspend fun refresh(venueId: String): Result<List<DiningTable>> {
        // Se anota al pedirlo, sin esperar candados: tras esperar, ya puede estar activa otra sucursal (Codex r5 #1).
        val alPedirlo = loadedVenueId
        return refrescos.withLock { runCatching {
        val (sueltas, marcas) = floorWrites.withLock {
            // Si mientras esperaba su turno el plano cambió a otra sucursal, este refresco ya no aplica: no la vuelve a activar.
            check(loadedVenueId == alPedirlo || loadedVenueId == venueId) { "La sucursal cambió" }
            mirarA(venueId); sueltasAntesDelGet(venueId) to liberadas
        }
        // D8: cómo estaba el trabajo de cada cuenta soltada ANTES del GET (una respuesta pedida antes de que suba no la suelta).
        val estadoDeMarcas = marcas.associateWith { estadoDeLaMarca(venueId, it) }
        // Codex r6 #5: las aperturas confirmadas ANTES del GET quedan resueltas por su respuesta (la trae o ya se cerró). Sin leerlas, como antes.
        // r7 / r8 #3: sólo las de ficha confirmadas desde la última vista (todas, por páginas; no el historial), fuera del hilo de pantalla.
        val confirmadasAntes = try { syncOutbox.aperturasConNombreConfirmadas(venueId, ultimaConfirmadaVista) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        _isLoading.value = true
        try {
            val response = apiService.getTables(venueId, enFondo = if (CargaDeFondo.activa()) "1" else null)
            // Fuera del candado del plano: es una consulta de red por cuenta suelta (casi siempre ninguna).
            val mesasActivas = response.data.map { it.id }.toSet()
            val mesaDe = (cachedFloor(venueId)?.tables ?: _tables.value).flatMap { t -> t.openOrders.map { it.id to t.id } }.toMap()
            val cerradas = sueltas.filterTo(mutableSetOf()) {
                cerradaParaElPlano(estadoEnServidor(venueId, it), mesaActiva = mesaDe[it]?.let { mesa -> mesa in mesasActivas } == true)
            }
            floorWrites.withLock {
                check(loadedVenueId == venueId) { "La sucursal cambió" }
                val conVisitaNueva = response.capabilities?.openTableNewVisit == true
                val antes = cachedFloor(venueId)?.tables ?: _tables.value
                val (conMarcas, vivas) = aplicarMarcas(venueId,
                    preserveLocalChecks(venueId, sinLoSeparadoAqui(venueId, response.data, antes), antes, cerradas),
                    // Una marca escrita mientras tanto (otro cobro soltado durante el GET) se conserva tal cual. Codex r2 #4: si este
                    // servidor ya no anuncia la visita nueva (lo regresaron a una versión vieja), ninguna marca sigue: lo soltado se
                    // vuelve a ver como hoy y la siguiente cuenta de esa mesa se abre como siempre.
                    liberadas.associateWith { if (!conVisitaNueva) EstadoDeMarca.ANULADA else estadoDeMarcas[it] ?: EstadoDeMarca.EN_CAMINO })
                // Codex r5 #5: la cuenta con nombre cuya tarjeta no alcanzó a guardarse (el SERVIDOR aún no la conoce) no se pierde.
                val conPendientes = conAperturasPendientes(venueId, conMarcas, vivas, ligadasA = confirmadasAntes.orEmpty())
                // D20: la cola se lee DESPUÉS del GET (Codex r2 #3 y #4: lo encolado o descartado mientras viajaba cuenta). Su respuesta
                // no cambia nada: el SERVIDOR nunca tuvo una apertura rechazada.
                val muertas = aperturasMuertas(venueId, antes, marcas)
                val (tables, quitadas) = sinAperturasMuertas(venueId, conPendientes, mesasActivas, muertas)
                val vistas = maxOf(ultimaConfirmadaVista, confirmadasAntes?.maxOfOrNull { it.seq } ?: 0)
                val ownership = TableOwnership(response.settings?.enforceTableOwnership == true,
                    response.viewer?.staffId, response.viewer?.canManageAllTables ?: true, roleManager.canSettleAnyTable)
                // Con cuentas provisionales la lista no está reconciliada: sin versión, la siguiente vuelta vuelve a pedir
                // /tables, como antes del poller.
                // D8: con una cuenta soltada sin red escondida, tampoco (la siguiente vuelta debe volver a mirar).
                val versionGuardada = if (vivas.isNotEmpty() || tables.any { t -> t.openOrders.any { it.isProvisional } }) null else response.tablesVersion
                // Colores de mesa por tiempo: con ajuste se guarda; un servidor nuevo (con versión) sin ajuste no los conoce; sin versión
                // se conserva, salvo que el sondeo ya sepa que el servidor es viejo.
                val ajuste = response.settings?.tableTimeColors
                    ?: if (response.tablesVersion != null || servidorViejo) null else _tableTimeColors.value
                // El ajuste va ANTES que el plano. Si no se pudo guardar, el plano conserva su versión anterior (la que acompaña al
                // ajuste que sí está en disco) y en memoria la versión queda desconocida: la siguiente consulta vuelve a pedir /tables.
                val ajusteGuardado = guardarColores(venueId, RegistroDeColores(ajuste, versionGuardada))
                val versionEnDisco = if (ajusteGuardado) versionGuardada else cachedFloor(venueId)?.tablesVersion
                // Espejo en disco ANTES de pintar, con su versión (plano en el POS, spec 2026-10-09 §4.1): si el proceso
                // muere aquí, lo que el mesero vio ya está guardado y su versión también.
                payloadCache.save(com.avoqado.pos.core.data.local.PayloadCache.TYPE_TABLES, venueId,
                    cacheJson.encodeToString(TablesCacheBlob.serializer(), TablesCacheBlob(tables, ownership.enforced, ownership.staffId,
                        ownership.canManageAll, versionEnDisco, response.floorPlanVersion, vivas, conVisitaNueva, vistas)))
                _tableTimeColors.value = ajuste
                liberadas = vivas
                servidorConVisitaNueva = conVisitaNueva
                ultimaConfirmadaVista = vistas
                tablesVersion = if (ajusteGuardado) versionGuardada else null
                _floorPlanVersionFromTables.value = response.floorPlanVersion
                // D20: lo que salió por su apertura rechazada se avisa una vez (después de guardar), si su rechazo sigue por revisar
                // (Codex r1 #7: si el gerente ya lo descartó, no se le manda a buscarlo). Antes de pintar: el plano lo toma al cambiar.
                quitadas.filter { muertas.getValue(it).rechazada != null && avisadas.add(venueId to it) }.forEach { id ->
                    val separada = muertas.getValue(id).rechazada == "SPLIT_ORDER"
                    nombreDeLaApertura(id, separada, antes, marcas)?.let { aperturasRechazadasPorAvisar += PorAvisar(venueId, it, separada) }
                }
                _falloSinMesas.value = null
                _tables.value = tables
                _ownership.value = ownership
                guardarNombresPorRevisar(venueId, antes, tables)
                tables
            }
        } finally {
            if (loadedVenueId == venueId) _isLoading.value = false
        }
    }.onFailure {
        Log.e(TAG, "❌ refresh failed: ${it.message}")
        floorWrites.withLock { if (loadedVenueId == venueId) {
            hydrateFromCache(venueId); devolverRechazadas(venueId); reponerAperturas(venueId)
            // hz:133bb4b6:D2: sin nada guardado de esta sucursal, la lista vacía es «no se pudo cargar», no «no hay mesas».
            val nadaGuardado = try { cachedFloor(venueId) == null } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { true }
            _falloSinMesas.value = if (_tables.value.isEmpty() && nadaGuardado) com.avoqado.pos.core.data.network.FalloDeLectura.de(it) else null
        } }
    } }
    }

    /**
     * Persist the check pointer before ordering; status alone cannot reopen a table after restart. [cuenta]: la apertura sin red ya
     * encolada que NO se activó (Codex código r2 H3); sin ella, la sesión activa.
     */
    suspend fun markTableOccupiedLocally(tableId: String, covers: Int? = null, scopedVenueId: String? = loadedVenueId,
        cuenta: TableSession.Active? = null,
        /** La hora (ms) que viaja en el OPEN_TABLE encolado: la tarjeta cuenta desde ella hasta que el servidor mande la suya. */
        abiertaEnMillis: Long? = null,
        /**
         * D16 (hz:0c7658c1:D16): encola el `OPEN_TABLE` con esta tarjeta en UNA transacción (`SyncOutbox.enqueue(tarjetaDelPlano)`).
         * Corre con [floorWrites] tomado (siempre candado → base, como todo lo que escribe el plano): ninguna escritura del plano se
         * mete entre la lectura de [_tables] y la transacción. Si falla, no queda nada: ni la fila ni la tarjeta.
         */
        encolarCon: (suspend (com.avoqado.pos.core.data.local.database.CachedPayloadEntity) -> Unit)? = null) = floorWrites.withLock {
        val venueId = checkNotNull(scopedVenueId) { "No hay sucursal seleccionada" }
        check(loadedVenueId == venueId) { "La sucursal cambió" }
        val session = cuenta ?: checkNotNull(tableSession.current()) { "No hay cuenta abierta" }
        check(session.tableId == tableId && session.isProvisional)
        check(_tables.value.any { it.id == tableId }) { "No se pudo guardar la mesa en este aparato" }
        val abiertaLocalEn = abiertaEnMillis?.let { java.time.Instant.ofEpochMilli(it).toString() }
        // hz:0dc01bdd:D11: «Sin comensales» viaja como 0, pero la cuenta queda sin número: ni «0 personas» ni un solo asiento.
        val check = OpenCheckSummary(session.orderId, session.orderNumber, covers?.takeIf { it > 0 }, version = session.version,
            name = session.nombreDeCuenta, waiterId = _ownership.value.staffId, waiterName = session.meseroNombre?.takeIf { session.esFicha },
            // Una cuenta sin mesa enseña su hora desde el toque (en una mesa del plano, como hoy: sin hora hasta que suba).
            createdAt = if (session.esFicha) abiertaLocalEn ?: java.time.Instant.now().toString() else null, isProvisional = true,
            abiertaLocalEn = abiertaLocalEn)
        val tables = _tables.value.map { table ->
            if (table.id != tableId) table else table.copy(status = "OCCUPIED", openOrders = table.openOrders.filterNot { it.id == check.id } + check)
        }
        guardarPlano(venueId, tables, encolarCon)
    }

    /** Guarda y pinta el plano, siempre con [floorWrites] tomado; con [encolarCon], en la misma escritura que una fila de la cola. */
    private suspend fun guardarPlano(venueId: String, tables: List<DiningTable>,
        encolarCon: (suspend (com.avoqado.pos.core.data.local.database.CachedPayloadEntity) -> Unit)?) {
        val json = cacheJson.encodeToString(TablesCacheBlob.serializer(), TablesCacheBlob(tables, _ownership.value.enforced, _ownership.value.staffId,
            _ownership.value.canManageAll, tablesVersion, floorPlanVersionFromTables, liberadas, servidorConVisitaNueva, ultimaConfirmadaVista))
        if (encolarCon != null) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            // Lo escrito y la pantalla no se separan: una cancelación tras el commit dejaría el plano viejo en memoria, y la siguiente
            // apertura lo guardaría encima de esta tarjeta (D16 r5 #1).
            encolarCon(payloadCache.fila(com.avoqado.pos.core.data.local.PayloadCache.TYPE_TABLES, venueId, json))
            _tables.value = tables // sólo después de que la escritura confirmó
        } else {
            payloadCache.saveDurable(com.avoqado.pos.core.data.local.PayloadCache.TYPE_TABLES, venueId, json)
            _tables.value = tables
        }
    }

    // MARK: - D8 · la mesa cobrada sin red queda libre en este aparato

    /**
     * EN_CAMINO: sigue escondida. RECHAZADA: el SERVIDOR rechazó algo de la cuenta (su cobro, su apertura, una ronda o su «liberar»):
     * el aparato ya no puede probar que se cerró y la cuenta vuelve; con /tables manda el servidor (Codex r2 #3: nunca se le contradice).
     * RESUELTA: nada sin resolver; con /tables manda el servidor y sin ella sigue escondida. ANULADA: el servidor dejó de anunciar la
     * visita nueva (Codex r2 #4).
     */
    internal enum class EstadoDeMarca { EN_CAMINO, RECHAZADA, RESUELTA, ANULADA }

    /** Si no se puede leer, EN_CAMINO: lo que ya se soltó no reaparece por un fallo de disco. */
    private suspend fun estadoDeLaMarca(venueId: String, marca: LiberadaSinRed): EstadoDeMarca = try {
        val trabajo = syncOutbox.trabajoSinResolverDeLaOrden(venueId, marca.ids)
        val liberar = syncOutbox.observarEstado(marca.clearIntentId).first()
        when {
            // Codex r3 #1: un «liberar» rechazado tampoco prueba que la cuenta se cerró (el cobro pudo entrar como parcial): vuelve, y con
            // la siguiente respuesta de /tables manda el servidor (una cuenta pagada ya no viene).
            trabajo.rechazados > 0 || liberar == com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED ->
                EstadoDeMarca.RECHAZADA
            trabajo.enCamino > 0 || liberar == com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_PENDING ||
                liberar == com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_HELD -> EstadoDeMarca.EN_CAMINO
            else -> EstadoDeMarca.RESUELTA
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { EstadoDeMarca.EN_CAMINO }

    /**
     * Con una respuesta de /tables: esconde las cuentas EN_CAMINO SÓLO en la mesa de su marca (Codex r2 #2: si otra caja la movió de
     * mesa, allá se ve ocupada, que es la verdad), y de lo demás manda el servidor. Lo único que se devuelve desde la copia es una cuenta
     * PROVISIONAL de una marca RECHAZADA o ANULADA que el servidor no trae en ninguna mesa (no la conoce): la del servidor llega sola.
     */
    private fun aplicarMarcas(venueId: String, tables: List<DiningTable>, estados: Map<LiberadaSinRed, EstadoDeMarca>):
        Pair<List<DiningTable>, List<LiberadaSinRed>> {
        val vivas = estados.filterValues { it == EstadoDeMarca.EN_CAMINO }.keys.toList()
        val aDevolver = estados.filterValues { it == EstadoDeMarca.RECHAZADA || it == EstadoDeMarca.ANULADA }.keys
        val escondidas = tables.map { table ->
            // La provisional pudo recibir su id del servidor DESPUÉS de soltarse (su OPEN_TABLE ya subió): se esconde con los dos.
            val ids = vivas.filter { it.tableId == table.id }.flatMap { it.ids }.let { ids -> ids + ids.map { idDelServidor(venueId, it) } }.toSet()
            sinCuentas(table, ids)
        }
        val enElServidor = escondidas.flatMap { t -> t.openOrders.map { it.id } + listOfNotNull(t.currentOrder?.id) }.toSet()
        return devolver(venueId, escondidas, aDevolver) { cuenta ->
            cuenta.isProvisional && cuenta.id !in enElServidor && idDelServidor(venueId, cuenta.id) !in enElServidor
        } to vivas
    }

    /**
     * Las cuentas quitadas de [marcas] que pasan [cual] vuelven a su mesa (sin duplicar la que ya está ahí). Si su mesa ya no viene en el
     * listado (Codex r4 #2: la archivaron desde el panel), se rearma desde la copia de la marca, como hace [preserveLocalChecks] con una
     * provisional.
     */
    private fun devolver(venueId: String, tables: List<DiningTable>, marcas: Collection<LiberadaSinRed>,
        cual: (OpenCheckSummary) -> Boolean): List<DiningTable> {
        fun conLasSuyas(table: DiningTable): DiningTable {
            var t = table
            marcas.filter { it.tableId == table.id }.flatMap { it.cuentas }.filter(cual).forEach { cuenta ->
                val real = idDelServidor(venueId, cuenta.id)
                if (t.openOrders.none { it.id == cuenta.id || it.id == real }) t = t.copy(status = "OCCUPIED", openOrders = t.openOrders + cuenta)
            }
            return t
        }
        val ids = tables.map { it.id }.toSet()
        val rearmadas = marcas.filter { it.tableId !in ids }.mapNotNull { it.mesa }.distinctBy { it.id }
            .map { conLasSuyas(it.copy(openOrders = emptyList(), currentOrder = null)) }.filter { it.openOrders.isNotEmpty() }
        return tables.map(::conLasSuyas) + rearmadas
    }

    /**
     * D8 (Codex r1 #4, r2 #1): sin respuesta del servidor, la cola ya puede saber que se rechazó trabajo de una cuenta soltada: vuelve al
     * plano desde la copia guardada (la del servidor también: sin red no hay otra fuente) y la marca se borra, en una escritura a disco.
     * Lo llaman el refresco fallido, la entrada al plano, el sondeo sin respuesta y el aviso de un rechazo de la cola.
     */
    suspend fun reconciliarMarcasSinRed(venueId: String) = floorWrites.withLock {
        if (loadedVenueId == venueId) devolverRechazadas(venueId)
    }

    /** Siempre dentro de `floorWrites`. */
    private suspend fun devolverRechazadas(venueId: String) {
        val rechazadas = liberadas.filter { estadoDeLaMarca(venueId, it) == EstadoDeMarca.RECHAZADA }
        if (rechazadas.isEmpty()) return
        // Codex r3 #2: nunca una cuenta que el plano ya trae en alguna mesa (otra caja la movió y un refresco ya la puso allá).
        val enElPlano = _tables.value.flatMap { t -> t.openOrders.map { it.id } + listOfNotNull(t.currentOrder?.id) }.toSet()
        val tables = devolver(venueId, _tables.value, rechazadas) { cuenta ->
            cuenta.id !in enElPlano && idDelServidor(venueId, cuenta.id) !in enElPlano
        }
        val nuevas = liberadas - rechazadas.toSet()
        payloadCache.saveDurable(com.avoqado.pos.core.data.local.PayloadCache.TYPE_TABLES, venueId,
            cacheJson.encodeToString(TablesCacheBlob.serializer(), TablesCacheBlob(tables, _ownership.value.enforced, _ownership.value.staffId,
                _ownership.value.canManageAll, null, floorPlanVersionFromTables, nuevas, servidorConVisitaNueva, ultimaConfirmadaVista)))
        tablesVersion = null
        liberadas = nuevas
        _tables.value = tables
    }

    private fun idDelServidor(venueId: String, id: String): String =
        try { draftStore.loadResolved(venueId, id).first } catch (_: Exception) { id }

    /** El id con que el SERVIDOR conoce hoy a [id] (el de la apertura sin red, si su `OPEN_TABLE` ya subió); si no, el mismo. Lee disco. */
    fun idVigente(venueId: String, id: String): String = idDelServidor(venueId, id)

    /** Codex r5 #3: ¿este aparato cobró y soltó sin red la cuenta [orderId] (su marca D8 sigue viva)? Lee disco. */
    fun cuentaSoltadaSinRed(venueId: String, orderId: String): Boolean {
        val marcas = liberadas
        if (loadedVenueId != venueId || marcas.isEmpty()) return false
        val real = idDelServidor(venueId, orderId)
        return marcas.any { orderId in it.ids || real in it.ids }
    }

    /**
     * Codex r5 #5: la app pudo morir entre guardar el `OPEN_TABLE` de una cuenta con nombre y guardar su tarjeta: la cola la conserva y el
     * plano no. Cada apertura con nombre que [tables] no trae (por su id local ni por el del servidor) y que no se soltó aquí ([marcas])
     * vuelve a su ficha como la dejó [markTableOccupiedLocally]. Las mesas del plano no cambian. Si la cola no se puede leer, [tables] tal cual.
     * - [confirmadas] (sin respuesta de /tables, r6 #5): también las ya confirmadas, con su id del servidor, posteriores a la última que
     *   una respuesta buena resolvió ([ultimaConfirmadaVista]). Todo en IO (r7).
     * - r6 R3: si se perdió el acuse y /tables ya trae en esa ficha una cuenta del servidor con el mismo nombre que no es de otra apertura,
     *   ésa es la real: no se agrega la provisional.
     */
    private suspend fun conAperturasPendientes(venueId: String, tables: List<DiningTable>, marcas: List<LiberadaSinRed>,
        /** Las confirmadas que se rearman (sólo sin respuesta de /tables). */
        confirmadas: List<com.avoqado.pos.core.data.sync.AperturaPendiente> = emptyList(),
        /** Otras aperturas confirmadas que sólo cuentan para saber qué cuenta del servidor ya es de alguna (R3). */
        ligadasA: List<com.avoqado.pos.core.data.sync.AperturaPendiente> = emptyList(),
    ): List<DiningTable> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        // r7: sólo aperturas de ficha (con nombre): ningún borrador de mesas del plano ni del historial ya resuelto.
        val aperturas = try {
            syncOutbox.aperturasPendientes(venueId).filter { it.nombre != null } + confirmadas
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return@withContext tables }
        val ligadas = (aperturas + ligadasA).mapNotNullTo(mutableSetOf()) { a ->
            a.localOrderId?.let { l -> idDelServidor(venueId, l).takeIf { it != l } }
        } // las cuentas del servidor que ya son de alguna apertura (o que una provisional ya tomó)
        var result = tables
        for (a in aperturas) {
            val local = a.localOrderId ?: continue
            val real = idDelServidor(venueId, local)
            if (a.confirmada && real == local) continue // sin la liga del acuse no se sabe su id
            val ids = setOf(local, real)
            if (result.any { t -> t.openOrders.any { it.id in ids } || t.currentOrder?.id in ids } || marcas.any { m -> m.ids.any { it in ids } }) continue
            val ficha = result.firstOrNull { it.id == a.tableId }?.takeIf { it.isTabSlot } ?: continue
            if (!a.confirmada) {
                val gemela = ficha.openOrders.firstOrNull { !it.isProvisional && it.name == a.nombre && it.id !in ligadas }
                if (gemela != null) { ligadas += gemela.id; continue }
            }
            val check = OpenCheckSummary(if (a.confirmada) real else local, a.folio ?: "LOCAL", a.covers, name = a.nombre,
                waiterId = _ownership.value.staffId, waiterName = a.mesero,
                createdAt = java.time.Instant.ofEpochMilli(a.creadaEnMillis).toString(), isProvisional = !a.confirmada)
            result = result.map { if (it.id == ficha.id) it.copy(status = "OCCUPIED", openOrders = it.openOrders + check) else it }
        }
        result
    }

    /** Siempre dentro de `floorWrites`: [conAperturasPendientes] sobre el plano cargado; si rearmó alguna, se guarda antes de pintarla. */
    private suspend fun reponerAperturas(venueId: String) {
        if (loadedVenueId != venueId) return
        val confirmadas = try { syncOutbox.aperturasConNombreConfirmadas(venueId, ultimaConfirmadaVista) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { emptyList() }
        val tables = conAperturasPendientes(venueId, _tables.value, liberadas, confirmadas)
        if (tables == _tables.value) return
        payloadCache.saveDurable(com.avoqado.pos.core.data.local.PayloadCache.TYPE_TABLES, venueId,
            cacheJson.encodeToString(TablesCacheBlob.serializer(), TablesCacheBlob(tables, _ownership.value.enforced, _ownership.value.staffId,
                _ownership.value.canManageAll, null, floorPlanVersionFromTables, liberadas, servidorConVisitaNueva, ultimaConfirmadaVista)))
        tablesVersion = null
        _tables.value = tables
    }

    /** La mesa sin las cuentas [ids] (lista y puntero); si ya no le queda ninguna, libre. */
    private fun sinCuentas(table: DiningTable, ids: Set<String>): DiningTable {
        if (ids.isEmpty() || (table.openOrders.none { it.id in ids } && table.currentOrder?.id !in ids)) return table
        val restantes = table.openOrders.filterNot { it.id in ids }
        val puntero = table.currentOrder?.takeIf { it.id !in ids }
        val libre = restantes.isEmpty() && puntero == null && table.status == "OCCUPIED"
        return table.copy(openOrders = restantes, currentOrder = puntero, status = if (libre) "AVAILABLE" else table.status)
    }

    /** D8: el `CLEAR_TABLE` que [clearTable] acaba de encolar sin red, por `venue|mesa|cuenta` (sólo en memoria: lo usa el mismo cobro). */
    private val clearEncolado = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun llaveDelLiberar(venueId: String, tableId: String, orderId: String) = "$venueId|$tableId|$orderId"

    /**
     * D8: tras un cobro COMPLETO cuyo «liberar mesa» ([clearTable]) quedó en la cola sin red, quita la cuenta del plano de este aparato
     * junto con su marca, en UNA escritura a disco, si [soltarSinRed] (quien llama comprobó que todo el dinero de la cuenta va por la cola
     * de mesas) y el SERVIDOR anunció la visita nueva. Si el «liberar» fue en línea, o algo falla, `false`: la mesa queda como antes.
     */
    suspend fun soltarTrasCobroSinRed(venueId: String, tableId: String, orderId: String, idsDeLaCuenta: Set<String>,
        soltarSinRed: suspend () -> Boolean): Boolean {
        val intentId = clearEncolado.remove(llaveDelLiberar(venueId, tableId, orderId)) ?: return false
        return try { servidorConVisitaNueva && soltarSinRed() && soltarEnElPlano(venueId, tableId, idsDeLaCuenta, intentId) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Log.e(TAG, "❌ No se pudo soltar la mesa en el plano: ${e.message}"); false }
    }

    private suspend fun soltarEnElPlano(venueId: String, tableId: String, idsDeLaCuenta: Set<String>, clearIntentId: String): Boolean =
        floorWrites.withLock {
            if (loadedVenueId != venueId) return@withLock false
            val mesa = _tables.value.firstOrNull { it.id == tableId } ?: return@withLock false
            // El id con que la conoce el plano puede ser el local o el del servidor: se juntan los dos.
            val ids = idsDeLaCuenta + idsDeLaCuenta.map { idDelServidor(venueId, it) } +
                mesa.openOrders.filter { idDelServidor(venueId, it.id) in idsDeLaCuenta }.map { it.id }
            if (!servidorConVisitaNueva) return@withLock false
            // Codex r4 #1: la cuenta puede venir sólo como puntero (`currentOrder`, sin `openOrders`): también se guarda su copia.
            val delPuntero = mesa.currentOrder?.takeIf { o -> o.id in ids && mesa.openOrders.none { it.id == o.id } }?.let { o ->
                OpenCheckSummary(id = o.id, orderNumber = o.orderNumber, covers = o.covers, total = o.total, itemCount = o.itemCount,
                    version = o.version, waiterId = o.waiter?.id, waiterName = o.waiter?.name, createdAt = o.createdAt)
            }
            val marca = LiberadaSinRed(tableId, ids, clearIntentId, cuentas = mesa.openOrders.filter { it.id in ids } + listOfNotNull(delPuntero),
                enMillis = System.currentTimeMillis(), mesa = mesa.copy(openOrders = emptyList(), currentOrder = null))
            val tables = _tables.value.map { if (it.id == tableId) sinCuentas(it, ids) else it }
            val nuevas = liberadas.filterNot { it.clearIntentId == clearIntentId } + marca
            // Sin versión: la siguiente vuelta del sondeo vuelve a pedir /tables (lo guardado ya no es la foto del servidor).
            payloadCache.saveDurable(com.avoqado.pos.core.data.local.PayloadCache.TYPE_TABLES, venueId,
                cacheJson.encodeToString(TablesCacheBlob.serializer(), TablesCacheBlob(tables, _ownership.value.enforced, _ownership.value.staffId,
                    _ownership.value.canManageAll, null, floorPlanVersionFromTables, nuevas, servidorConVisitaNueva, ultimaConfirmadaVista)))
            tablesVersion = null
            liberadas = nuevas
            _tables.value = tables
            true
        }

    /**
     * D8: ¿este aparato soltó sin red una cuenta de [tableId] cuyo trabajo sigue en camino? Entonces la cuenta nueva de esa mesa se abre
     * POR LA COLA (detrás de su cobro y su «liberar»), aunque haya red, como visita nueva (`OPEN_TABLE.visitaNueva`: el SERVIDOR nunca la
     * mete en otra cuenta de la mesa). Si no, se abre como siempre.
     */
    fun abrirComoVisitaNueva(venueId: String, tableId: String): Boolean =
        loadedVenueId == venueId && servidorConVisitaNueva && liberadas.any { it.tableId == tableId }

    private suspend fun hydrateFromCache(venueId: String) {
        if (_tables.value.isNotEmpty()) return
        runCatching {
            val blob = cachedFloor(venueId) ?: return
            val registro = leerColores(venueId)
            registroEnDisco = registro
            _tableTimeColors.value = registro?.ajuste
            // Sin registro, o con el de otra versión (el plano no alcanzó a guardarse, o la app se actualizó): versión desconocida.
            tablesVersion = blob.tablesVersion?.takeIf { it == registro?.tablesVersion }
            _floorPlanVersionFromTables.value = blob.floorPlanVersion
            liberadas = blob.liberadasSinRed
            servidorConVisitaNueva = blob.servidorConVisitaNueva
            ultimaConfirmadaVista = blob.ultimaConfirmadaVista
            _tables.value = blob.tables
            _ownership.value = TableOwnership(blob.enforced, blob.staffId, blob.canManageAll, roleManager.canSettleAnyTable)
        }.onFailure { Log.e(TAG, "❌ Cache de mesas corrupto: ${it.message}") }
    }

    /** Si no se puede leer, como si no hubiera: sin colores y la versión desconocida. */
    private suspend fun leerColores(venueId: String): RegistroDeColores? = try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { secureStorage.coloresDeMesa(venueId) }
            ?.let { cacheJson.decodeFromString(RegistroDeColores.serializer(), it) }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /** true si en disco quedó [registro] (ya estaba, o se escribió). */
    private suspend fun guardarColores(venueId: String, registro: RegistroDeColores): Boolean {
        if (registro == registroEnDisco) return true
        return try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                secureStorage.guardarColoresDeMesa(venueId, cacheJson.encodeToString(RegistroDeColores.serializer(), registro))
            }
            registroEnDisco = registro
            true
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            Log.e(TAG, "❌ No se guardaron los colores de mesa: ${e.message}")
            false
        }
    }

    /** Plano en el POS: pinta lo guardado al entrar, antes de tocar la red (sólo si no hay mesas en memoria). */
    suspend fun hydrate(venueId: String) = floorWrites.withLock {
        if (loadedVenueId != venueId) mirarA(venueId) else hydrateFromCache(venueId)
        devolverRechazadas(venueId)
        reponerAperturas(venueId)
    }

    /**
     * Cuenta con nombre: pide al SERVIDOR más fichas de barra libres (sólo cuando no queda ninguna; él también reabastece al abrir).
     * Permisos 4e-5 (hz:1c2e2347:D7): con [autorizacion], el PIN del gerente atado a la cuenta que se va a abrir ([localOrderId]) y a la
     * sesión que lo pidió ([sello]): los dos son obligatorios con él. Sin [autorizacion], la petición de siempre.
     */
    suspend fun ensureTabSlots(
        venueId: String, autorizacion: String? = null, localOrderId: String? = null, sello: Long? = null,
    ): Result<Unit> = runCatching {
        if (autorizacion == null) apiService.ensureTabSlots(venueId)
        else {
            val cuerpo = EnsureTabSlotsRequest(autorizacion, checkNotNull(localOrderId))
            val r = apiService.ensureTabSlotsEsperando(venueId, cuerpo, SelloDePeticion(checkNotNull(sello)))
            check(r.success) { "El SERVIDOR no confirmó las fichas" }
        }
        Unit
    }

    /** Opens a table (reuses its active order or creates an empty one). Returns the order. */
    suspend fun openTable(venueId: String, tableId: String, covers: Int): Result<OpenedOrder> = runCatching {
        val response = apiService.openTable(venueId, tableId, OpenTableRequest(covers))
        response.data?.order ?: error("Respuesta sin orden")
    }.onFailure { Log.e(TAG, "❌ openTable failed: ${it.message}") }

    /** Full check (items + modifiers + send times) for the table order panel. */
    suspend fun getOrderDetail(venueId: String, orderId: String): Result<OrderDetail> = runCatching {
        val response = if (CargaDeFondo.activa()) apiService.getOrderDetailEnSegundoPlano(venueId, orderId) else apiService.getOrderDetail(venueId, orderId)
        response.order ?: error("Respuesta sin orden")
    }.onFailure { Log.e(TAG, "❌ getOrderDetail failed: ${it.message}") }

    /**
     * hz:39c8d06e:D1: la cuenta abierta, pedida sola cada 10 s para ver si OTRO aparato la cambió (un descuento desde la TPV). En segundo
     * plano: un 403 no abre el PIN de gerente. Sin respuesta, `null`: la pantalla se queda con lo que tiene.
     */
    suspend fun cuentaEnSegundoPlano(venueId: String, orderId: String): OrderDetail? = try {
        apiService.getOrderDetailEnSegundoPlano(venueId, orderId).order?.takeIf { it.id == orderId }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * D87 (16-nov): tras un cobro completo, ¿el SERVIDOR ya tiene cobrada ESTA cuenta? «Liberar mesa» también se rechaza cuando
     * ya se pagó y OTRA cuenta de la mesa todavía debe (cuenta aparte, «Separar en otra cuenta»). Se pregunta por la cuenta misma,
     * en segundo plano (un 403 no abre el PIN): el plano no lo prueba (una provisional local conservada o una cuenta movida a otra
     * mesa lo confunden; Codex r1). Sin respuesta (o un id local que el servidor no conoce), `false`: como antes.
     */
    suspend fun cuentaCobradaEnServidor(venueId: String, orderId: String): Boolean = try {
        apiService.getOrderDetailEnSegundoPlano(venueId, orderId).order?.takeIf { it.id == orderId }?.status == CUENTA_COBRADA
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }

    /** Appends a round to the open order. 409 = stale version → caller refreshes and retries. [PorLaCola] = espera a la separación de su cuenta. */
    suspend fun addRound(
        venueId: String,
        orderId: String,
        items: List<AddOrderItemRequest>,
        version: Int,
    ): Result<UpdatedOrder> = runCatching {
        detrasDeSuSeparacion(venueId, orderId)
        val response = apiService.addOrderItems(venueId, orderId, AddItemsRequest(items, version))
        response.data ?: error("Respuesta sin orden")
    }.onFailure { Log.e(TAG, "❌ addRound failed: ${it.message}") }

    /** Pays the FULL order in cash (amount/tip in cents) — the server marks it PAID. */
    suspend fun payOrderCash(venueId: String, orderId: String, amountCents: Int, tipCents: Int): Result<Unit> = runCatching {
        apiService.payOrderCash(venueId, orderId, PayCashRequest(amount = amountCents, tip = tipCents))
        Unit
    }.onFailure { Log.e(TAG, "❌ payOrderCash failed: ${it.message}") }

    /** "Mover": moves the OPEN check to another table (source freed, target occupied). D19: sin red queda [Aplicado.AL_SINCRONIZAR]. */
    suspend fun moveOrder(venueId: String, orderId: String, targetTableId: String): Result<Aplicado> =
        aunqueSalgaDeLaMesa(venueId, orderId, "MOVE_ORDER", siNo = "No se pudo mover la cuenta") { quien, eraLocal ->
            runCatching {
                detrasDeSuSeparacion(venueId, orderId)
                detrasDeOtroIgual(venueId, orderId, "MOVE_ORDER")
                apiService.moveOrder(venueId, orderId, MoveOrderRequest(targetTableId))
                Aplicado.AHORA
            }.orQueueOffline(venueId, "MOVE_ORDER", Aplicado.AL_SINCRONIZAR, quien = quien) {
                putOrderRef(orderId, eraLocal)
                put("targetTableId", kotlinx.serialization.json.JsonPrimitive(targetTableId))
            }.onFailure { Log.e(TAG, "❌ moveOrder failed: ${it.message}") }
        }

    /** "Asignar": reassigns the OPEN check to another waiter (tips/corte follow). D24: sin red queda [Aplicado.AL_SINCRONIZAR]. */
    suspend fun assignOrder(venueId: String, orderId: String, staffId: String): Result<Aplicado> =
        aunqueSalgaDeLaMesa(venueId, orderId, "ASSIGN_ORDER", siNo = "No se pudo asignar la cuenta") { quien, eraLocal ->
            runCatching {
                detrasDeSuSeparacion(venueId, orderId)
                detrasDeOtroIgual(venueId, orderId, "ASSIGN_ORDER")
                apiService.assignOrder(venueId, orderId, AssignOrderRequest(staffId))
                Aplicado.AHORA
            }.orQueueOffline(venueId, "ASSIGN_ORDER", Aplicado.AL_SINCRONIZAR, quien = quien) {
                putOrderRef(orderId, eraLocal)
                put("staffId", kotlinx.serialization.json.JsonPrimitive(staffId))
            }.onFailure { Log.e(TAG, "❌ assignOrder failed: ${it.message}") }
        }

    /** Menús del venue con su horario y cuál aplica ahora. Cache-first al fallar red. */
    suspend fun getMenus(venueId: String, enFondo: Boolean = false): Result<MenusPayload> = runCatching {
        val payload = apiService.getMenus(venueId, if (enFondo) "1" else null).data ?: MenusPayload()
        payloadCache.save(
            com.avoqado.pos.core.data.local.PayloadCache.TYPE_MENUS,
            venueId,
            cacheJson.encodeToString(MenusPayload.serializer(), payload),
        )
        payload
    }.recoverCatching { e ->
        // De fondo un error no cambia nada: ni caché ni nada (se reintenta en el siguiente refresco).
        if (enFondo) throw e
        // Sin red: los menús cacheados siguen sirviendo (horarios se evalúan local).
        val cached = payloadCache.load(com.avoqado.pos.core.data.local.PayloadCache.TYPE_MENUS, venueId)
            ?: throw e
        Log.w(TAG, "⚠️ getMenus sin red — usando cache (hace ${cached.ageMinutes} min)")
        cacheJson.decodeFromString(MenusPayload.serializer(), cached.json)
    }.onFailure { Log.e(TAG, "❌ getMenus failed: ${it.message}") }

    /** Catálogo de cobros por servicio del venue. Cache-first al fallar red. */
    suspend fun getServiceCharges(venueId: String, enFondo: Boolean = false): Result<List<ServiceChargeOption>> = runCatching {
        val charges = apiService.getServiceCharges(venueId, if (enFondo) "1" else null).data
        payloadCache.save(
            "service_charges",
            venueId,
            cacheJson.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(ServiceChargeOption.serializer()),
                charges,
            ),
        )
        charges
    }.recoverCatching { e ->
        cobrosGuardados(venueId) ?: throw e
    }.onFailure { Log.e(TAG, "❌ getServiceCharges failed: ${it.message}") }

    /** La última lista de cobros por servicio que bajó este aparato; null = nunca bajó, o no se puede leer. */
    suspend fun cobrosGuardados(venueId: String): List<ServiceChargeOption>? = payloadCache.load("service_charges", venueId)?.let {
        runCatching { cacheJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(ServiceChargeOption.serializer()), it.json) }.getOrNull()
    }

    /** Aplica un cobro por servicio a la cuenta (SUMA al total). */
    /**
     * Aplica un cobro por servicio. hz:6d7988af:D4, la misma llave: el POST lleva la llave del toque y, si falla por red, la cola lo
     * encola con ESE id. Si el POST sí entró y se perdió la respuesta, el SERVIDOR ve su recibo y el reenvío no vuelve a poner el
     * cargo, aunque la cajera ya lo haya quitado (como Square y Stripe: una llave por operación).
     * hz:95925cb6:D12: dice si el SERVIDOR ya lo puso o quedó en la cola.
     * hz:28d26371:D2: la fila lleva también [visto], lo que valía al tocarlo. Sólo lo lee este aparato, para decir cuánto debe la mesa
     * (`saldoDeMesaProvisional`); el SERVIDOR lee `serviceChargeId` y lo valora él. Una cuenta abierta sin red va directo a la cola.
     */
    suspend fun applyServiceCharge(venueId: String, orderId: String, serviceChargeId: String, visto: ServiceChargeOption? = null): Result<Aplicado> =
        aunqueSalgaDeLaMesa(venueId, orderId, serviceChargeId, com.avoqado.pos.tables.domain.CARGO_EN_CAMINO, "No se pudo aplicar el cobro") { _, _ ->
            mandarCargo(venueId, orderId, serviceChargeId, visto)
        }

    private suspend fun mandarCargo(venueId: String, orderId: String, serviceChargeId: String, visto: ServiceChargeOption?): Result<Aplicado> {
        // Antes de leer la cola: mientras se lee, la apertura puede subir y el id dejar de verse local.
        val eraLocal = esIdLocal(orderId)
        val quien = quienToca()
        // Como [mandarDescuento]: si ya espera en la cola de esta cuenta, otro toque no crea otro; sin poder leerla no se manda (podría ser el segundo).
        try {
            syncOutbox.filasSinResolverDeLaOrden(venueId, setOf(orderId))
                .firstOrNull { it.tipo == "APPLY_SERVICE_CHARGE" && it.estado != "REJECTED" && it.cobro?.id == serviceChargeId }
                ?.let { quedoEnLaFila(it.id); return Result.success(Aplicado.AL_SINCRONIZAR) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return Result.failure(e) }
        val toque = java.util.UUID.randomUUID().toString()
        val enLinea: Result<Aplicado> = runCatching {
            if (eraLocal) throw PorLaCola()
            detrasDeSuSeparacion(venueId, orderId)
            apiService.applyServiceCharge(venueId, orderId, ApplyServiceChargeRequest(serviceChargeId, llaveDelCanje(toque, syncOutbox.deviceId)))
            Aplicado.AHORA
        }
        // Si mientras tanto entró otra persona o cambió la sucursal, no se guarda: subiría a su nombre (como [mandarDescuento]).
        val resultado = enLinea.orQueueOffline(venueId, "APPLY_SERVICE_CHARGE", Aplicado.AL_SINCRONIZAR, id = toque, quien = quien) {
            putOrderRef(orderId, eraLocal)
            put("serviceChargeId", kotlinx.serialization.json.JsonPrimitive(serviceChargeId))
            visto?.let { cobro ->
                fun texto(valor: String) = kotlinx.serialization.json.JsonPrimitive(valor)
                put("cobro", kotlinx.serialization.json.buildJsonObject {
                    put("id", texto(cobro.id)); put("name", texto(cobro.name)); put("type", texto(cobro.type))
                    put("value", kotlinx.serialization.json.JsonPrimitive(cobro.value))
                })
            }
        }
        return resultado.onFailure { Log.e(TAG, "❌ applyServiceCharge failed: ${it.message}") }
    }

    /** Permisos 4e-5 (hz:1c2e2347:D7): el mismo cobro con el PIN de un gerente, hasta [hastaCentavos]. Nunca se encola ([cortesiaEnLinea]). */
    suspend fun cargoEnLinea(
        venueId: String, orderId: String, serviceChargeId: String, hastaCentavos: Int, autorizacion: String, sello: Long,
    ): Result<Unit> = aunqueSalgaDeLaMesa(venueId, orderId, serviceChargeId, com.avoqado.pos.tables.domain.CARGO_EN_CAMINO, "No se pudo aplicar el cobro") { _, _ ->
        runCatching {
            val r = apiService.applyServiceCharge(venueId, orderId,
                ApplyServiceChargeRequest(serviceChargeId, autorizacion = autorizacion, hastaCentavos = hastaCentavos),
                errorLocal = "1", sello = SelloDePeticion(sello))
            check(r.success) { "El SERVIDOR no confirmó el cobro por servicio" }
        }
    }

    /** Quita un cobro por servicio aplicado. */
    suspend fun removeServiceCharge(venueId: String, orderId: String, orderServiceChargeId: String): Result<Unit> =
        soloEnLinea(venueId, orderId, orderServiceChargeId, "No se pudo quitar el cobro") { apiService.removeServiceCharge(venueId, orderId, orderServiceChargeId) }

    /** Recompensas: saldo de puntos del cliente adjunto al cheque. */
    suspend fun getCustomerLoyalty(venueId: String, customerId: String, orderId: String?): Result<CustomerLoyalty> = runCatching {
        apiService.getCustomerLoyalty(venueId, customerId, orderId).data
            ?: error("Respuesta sin datos de lealtad")
    }.onFailure { Log.e(TAG, "❌ getCustomerLoyalty failed: ${it.message}") }

    /** Canjea puntos como descuento en la cuenta abierta. */
    /**
     * Canjea [points] mandando lo que enseñó el diálogo ([expectedDiscountAmount]): el SERVIDOR sólo canjea exactamente eso; si la
     * cuenta cambió contesta 409 `LOYALTY_OFFER_CHANGED` y no quema nada (candado de la oferta, D18 12-nov). Un rechazo 4xx llega como
     * [CanjeRechazado] con su código y mensaje; lo aplicado, con lo que el SERVIDOR aplicó de verdad.
     */
    suspend fun redeemLoyaltyPoints(
        venueId: String, orderId: String, customerId: String, points: Int, expectedDiscountAmount: Double,
        /** D39: el canje sube la versión: el de una respuesta perdida no se vuelve a canjear con la cuenta de antes. Mesas, desde hz:4df35876:D1. */
        expectedVersion: Int? = null,
        /** D39 r10: el intento del canje (sólo Pedidos). Viaja como la llave del SERVIDOR si el aparato tiene identidad UUID. */
        operationId: String? = null,
    ): Result<RedeemPointsData> = runCatching {
        detrasDeSuSeparacion(venueId, orderId, admiteCola = false)
        val llave = llaveDelCanje(operationId, syncOutbox.deviceId)
        try {
            apiService.redeemLoyaltyPoints(venueId, orderId, RedeemPointsRequest(customerId, points, expectedDiscountAmount, expectedVersion, llave)).data
                ?: error("Respuesta del canje sin datos")
        } catch (e: retrofit2.HttpException) {
            if (e.code() !in 400..499) throw e
            val transitorio = com.avoqado.pos.payment.data.OrderRepository.esTransitorio(e)
            throw canjeRechazadoDe(runCatching { e.response()?.errorBody()?.string() }.getOrNull(), conLlave = llave != null, transitorio = transitorio)
        }
    }.onFailure { Log.e(TAG, "❌ redeemLoyaltyPoints failed: ${it.message}") }

    /**
     * "Fusionar cuentas": vuelca [sourceOrderId] en [orderId] y cierra el origen.
     * Sin red cae al outbox: el reducer resuelve ambos cheques y valida propiedad
     * de mesa en los DOS — absorber el cheque de otro mesero es modificar el suyo.
     * hz:b7db38c8:D1, la misma llave (como [applyServiceCharge]): si la unión sí entró y se perdió la respuesta, el reenvío recibe ese
     * mismo desenlace y ya no sale «1 operación necesita revisión».
     */
    suspend fun mergeOrders(venueId: String, destinoElegido: String, origenElegido: String,
        /** Ola 4: dónde estaban el destino y el origen al elegirlos; el SERVIDOR rechaza con `ORDER_MOVED` si cambiaron. */
        esperadoElegido: EsperadoDeUnir? = null,
        /** hz:14c40593:D4: «Deshacer separación»: el origen regresa a la cuenta de la que salió, como si no se hubiera separado. */
        deshacerSeparacion: Boolean = false,
    ): Result<Aplicado> = aunqueSalgaDeLaMesa(venueId, destinoElegido, "MERGE_ORDERS",
        siNo = if (deshacerSeparacion) "No se pudo deshacer la separación" else "No se pudo fusionar") { quien, _ ->
        // Ola 7 (r11): la COLA decide para las dos cuentas: si cualquiera tiene trabajo en camino (su apertura, una ronda), la unión sale
        // por la cola detrás de él (nunca «la cuenta origen no tiene artículos»), con el id local en su campo local; si no, HTTP con los
        // ids del servidor. El origen de `esperado` es el mismo id que se manda.
        val destino = envioDe(venueId, destinoElegido)
        val origen = envioDe(venueId, origenElegido)
        val porCola = destino.porCola || origen.porCola
        val esperado = esperadoElegido?.copy(origenes = esperadoElegido.origenes.map {
            if (it.orderId == origenElegido) it.copy(orderId = origen.id) else it
        })
        val toque = java.util.UUID.randomUUID().toString()
        runCatching {
        if (porCola) throw PorLaCola()
        apiService.mergeOrders(venueId, destino.id, MergeOrdersRequest(origen.id, porCuenta = true, esperado = esperado,
            httpOperation = llaveDelCanje(toque, syncOutbox.deviceId), deshacerSeparacion = true.takeIf { deshacerSeparacion }))
        Aplicado.AHORA
    }.orQueueOffline(venueId, "MERGE_ORDERS", Aplicado.AL_SINCRONIZAR, id = toque, quien = quien, encolar = {
        syncOutbox.enqueue(venueId, "MERGE_ORDERS", it, id = toque)
        // Detrás de su separación, que tampoco ha subido: aquí la cuenta ya es la de antes. Si ya subió, las dos esperan al SERVIDOR.
        if (deshacerSeparacion && origen.local) regresaron(venueId, destino.id, origen.id)
    }) {
        put(if (destino.local) "localOrderId" else "orderId", kotlinx.serialization.json.JsonPrimitive(destino.id))
        // Ola 5 (r9 #3): el origen local va en su campo local (el SERVIDOR lo traduce con el mapa de aperturas).
        put(if (origen.local) "sourceLocalOrderId" else "sourceOrderId", kotlinx.serialization.json.JsonPrimitive(origen.id))
        put("porCuenta", kotlinx.serialization.json.JsonPrimitive(true)) // la misma marca que en línea (Codex r5 #1)
        esperado?.let { put("esperado", cacheJson.encodeToJsonElement(EsperadoDeUnir.serializer(), it)) }
        if (deshacerSeparacion) put("deshacerSeparacion", kotlinx.serialization.json.JsonPrimitive(true))
    }.onSuccess { secureStorage.olvidarPropinaSinCobrar(venueId, destinoElegido) }
        .onFailure { Log.e(TAG, "❌ mergeOrders failed: ${it.message}") }
    }

    /**
     * "Dividir por puesto": un cheque por asiento (atómico en el server).
     *
     * Sin red cae al outbox como SPLIT_BY_SEAT con un id local POR ASIENTO:
     * crea N cheques de golpe y cada uno puede recibir un cobro después, así que
     * un solo id local no alcanzaría para saber a cuál aterriza cada pago. Los
     * asientos que el server no llegue a crear (el más bajo se queda en la
     * cuenta original) simplemente no se mapean.
     */
    suspend fun splitOrderBySeat(venueId: String, orderId: String, seats: List<Int>): Result<Aplicado> =
        aunqueSalgaDeLaMesa(venueId, orderId, "SPLIT_BY_SEAT", siNo = "No se pudo dividir por puesto") { quien, eraLocal ->
            runCatching {
                detrasDeSuSeparacion(venueId, orderId)
                if (tipoVaDetras(venueId, orderId)) throw PorLaCola() // el SERVIDOR le copia a cada cuenta el tipo que tenga en ese momento
                apiService.splitOrderBySeat(venueId, orderId)
                syncOutbox.anotarHechoEnLinea(venueId, "SPLIT_BY_SEAT", orderId)
                Aplicado.AHORA
            }.orQueueOffline(venueId, "SPLIT_BY_SEAT", Aplicado.AL_SINCRONIZAR, quien = quien) {
                putOrderRef(orderId, eraLocal)
                put(
                    "seatLocalOrderIds",
                    kotlinx.serialization.json.buildJsonObject {
                        seats.forEach { seat ->
                            put(seat.toString(), kotlinx.serialization.json.JsonPrimitive(java.util.UUID.randomUUID().toString()))
                        }
                    },
                )
            }.onSuccess { secureStorage.olvidarPropinaSinCobrar(venueId, orderId) }
                .onFailure { Log.e(TAG, "❌ splitOrderBySeat failed: ${it.message}") }
        }

    /**
     * hz:14c40593:D4 · Separar por la cola: la cuenta [nueva] existe en este aparato hasta que su separación suba. En orden:
     *  1. su borrador, con los renglones que se lleva; sin fila ni se enseña ni se cobra;
     *  2. en UNA escritura, la fila y el plano: su tarjeta y la original ya sin lo que se fue (si no, la mesa lo sumaría dos veces);
     *  3. la original deja de enseñarlo ([seFueron]).
     */
    private suspend fun guardarSeparacion(venueId: String, orderId: String, nueva: String, renglones: List<OrderDetailItem>,
        payload: kotlinx.serialization.json.JsonObject) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        val autor = secureStorage.userId
        val sesion = tableSession.current()?.takeIf { orderId in it.idsDeLaOrden } ?: error("La cuenta cambió. Vuelve a abrirla.")
        val (original, borrador) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { draftStore.loadResolved(venueId, orderId) }
        val leida = borrador.cachedCheck ?: OrderDetail(original)
        val suyas = sesion.idsDeLaOrden + original
        val origen = _tables.value.firstOrNull { it.id == sesion.tableId }?.openOrders?.firstOrNull { it.id in suyas }
        val folio = syncOutbox.nextLocalFolio(venueId)
        // Hereda mesero y comensales; el cliente y la nota no, igual que en el SERVIDOR (el nombre, sólo si es el de la cuenta de barra).
        // Sin `version`: ésta no salió de ninguna lectura del SERVIDOR.
        val cheque = com.avoqado.pos.tables.domain.soloEstos(OrderDetail(nueva, orderNumber = folio, status = leida.status,
            paymentStatus = leida.paymentStatus, customerName = leida.customerName.takeIf { sesion.esFicha }, covers = leida.covers ?: origen?.covers,
            // hz:0dc01bdd:D1: el SERVIDOR aplica antes el tipo que sigue por subir y la nueva nace con él.
            orderType = tipoDelPedido(syncOutbox.tiposElegidos(venueId, suyas + listOfNotNull(leida.separadaDe?.newLocalOrderId)),
                borrador.elTipoVisto.hasta, borrador.elTipoVisto.tipo), discountAmount = leida.discountAmount, discounts = leida.discounts,
            serviceChargeAmount = leida.serviceChargeAmount, serviceCharges = leida.serviceCharges, waiter = leida.waiter,
            promotions = leida.promotions, addedTaxAmount = leida.addedTaxAmount, conAjustes = leida.conAjustes), renglones)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            draftStore.save(venueId, nueva, emptyList(), emptyMap(), cachedCheck = cheque, separadaDe = original)
        }
        // La tarjeta de la original trae lo que el aparato leyó del SERVIDOR, no sus rondas «Por sincronizar».
        val contados = renglones.filter { r -> leida.items.any { it.id == r.id } }
        val seVa = com.avoqado.pos.tables.domain.soloEstos(leida, contados)
        fun sinLoQueSeVa(total: Double) = Math.round(maxOf(0.0, total - seVa.total) * 100) / 100.0
        val ahora = java.time.Instant.now().toString()
        val tarjeta = OpenCheckSummary(nueva, folio, cheque.covers, cheque.total, renglones.size, name = sesion.nombreDeCuenta.takeIf { sesion.esFicha },
            waiterId = origen?.waiterId ?: leida.waiter?.id, waiterName = origen?.waiterName ?: leida.waiter?.name,
            createdAt = ahora.takeIf { sesion.esFicha }, isProvisional = true, abiertaLocalEn = ahora, importeSabido = !cheque.importePorConfirmar)
        floorWrites.withLock {
            check(loadedVenueId == venueId) { "La sucursal cambió" }
            check(_tables.value.any { it.id == sesion.tableId }) { "No se pudo guardar la mesa en este aparato" }
            val tables = _tables.value.map { mesa ->
                if (mesa.id != sesion.tableId) mesa else mesa.copy(status = "OCCUPIED",
                    openOrders = mesa.openOrders.map { if (it.id !in suyas) it else
                        it.copy(total = sinLoQueSeVa(it.total), itemCount = maxOf(0, it.itemCount - contados.size), saldo = null) } + tarjeta,
                    currentOrder = mesa.currentOrder?.let { o -> if (o.id !in suyas) o else o.copy(total = sinLoQueSeVa(o.total),
                        itemCount = maxOf(0, o.itemCount - contados.size), items = o.items.filterNot { i -> contados.any { it.id == i.id } }) })
            }
            guardarPlano(venueId, tables) { fila ->
                syncOutbox.enqueue(venueId, "SPLIT_ORDER", payload, expectedActorStaffId = autor, tarjetaDelPlano = fila)
            }
        }
        seFueron(venueId, orderId, nueva, renglones)
    }

    /**
     * hz:14c40593:D4: lo que va a entrar a la cola cambia lo que debe [orderId]. Si es una separada aquí, su tarjeta decía cuánto: vuelve a
     * «Por sincronizar». Antes de encolarlo: si la app muere en medio, falta un importe, nunca sobra uno viejo. [trasAbono] (A12): fue un
     * abono y se sabe cuánto falta, así que dice eso; también la cuenta del SERVIDOR, que lo dice con su `saldo`.
     */
    suspend fun importePorSincronizar(venueId: String, orderId: String, trasAbono: SaldoDeLaCuenta? = null) = floorWrites.withLock {
        fun cambia(c: OpenCheckSummary) = c.id == orderId && (c.importeSabido || trasAbono != null && !c.isProvisional)
        if (loadedVenueId != venueId || _tables.value.none { mesa -> mesa.openOrders.any(::cambia) }) return@withLock
        guardarPlano(venueId, _tables.value.map { mesa ->
            mesa.copy(openOrders = mesa.openOrders.map { when {
                !cambia(it) -> it
                trasAbono == null -> it.copy(importeSabido = false)
                // Su `total` es lo que se cobra ([switchToCheck]); el `saldo` sólo dice que ya tiene un abono. Nadie resta uno del otro.
                it.isProvisional -> it.copy(total = trasAbono.restante, saldo = trasAbono)
                else -> it.copy(saldo = trasAbono)
            } })
        }, encolarCon = null)
    }

    /** Lo que se fue a la cuenta [nueva] deja de enseñarse en [orderId]. Si el disco no deja, la siguiente lectura del SERVIDOR lo corrige. */
    private suspend fun seFueron(venueId: String, orderId: String, nueva: String, renglones: List<OrderDetailItem>) {
        val refs = renglones.flatMapTo(mutableSetOf()) { listOfNotNull(it.id, it.externalId) }
        runCatching {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                draftStore.cambiarSeparados(venueId, orderId) { it + (nueva to refs) }
            }
        }.onFailure { Log.e(TAG, "❌ No se guardó lo que se fue de la cuenta: ${it.message}") }
    }

    /**
     * Lo contrario de [guardarSeparacion] y [seFueron]: lo de la cuenta [nueva] se vuelve a enseñar en [orderId] y su tarjeta sale del plano.
     * Corre con la fila ya guardada: si el disco no deja, el SERVIDOR lo corrige al sincronizar.
     */
    private suspend fun regresaron(venueId: String, orderId: String, nueva: String) = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        runCatching {
            val vista = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val siguenFuera = draftStore.cambiarSeparados(venueId, orderId) { it - nueva }.values.flatten().toSet()
                draftStore.loadResolved(venueId, orderId).second.cachedCheck?.let { com.avoqado.pos.tables.domain.laCuentaALaVista(it, siguenFuera) }
            }?.takeIf { !it.importePorConfirmar }
            floorWrites.withLock {
                if (loadedVenueId != venueId) return@withLock
                guardarPlano(venueId, _tables.value.map { mesa ->
                    val sin = sinCuentas(mesa, setOf(nueva))
                    if (vista == null) sin else sin.copy(
                        openOrders = sin.openOrders.map { if (it.id != vista.id) it else it.copy(total = vista.total, itemCount = vista.items.size) },
                        currentOrder = sin.currentOrder?.let { o -> if (o.id != vista.id) o else o.copy(total = vista.total, itemCount = vista.items.size,
                            items = vista.items.map { TableOrderItem(it.id, it.productName.orEmpty(), it.quantity, it.unitPrice, it.total, it.course,
                                it.serviceCourse, it.orderPromotionId, it.externalId, it.isCortesia, it.cortesiaReason) }) })
                }, encolarCon = null)
            }
        }.onFailure { Log.e(TAG, "❌ No se guardó lo que regresó a la cuenta: ${it.message}") }
    }

    /**
     * Separa artículos en una cuenta NUEVA de la misma mesa (Square). hz:14c40593:D4: [newLocalOrderId] es la llave de la cuenta nueva, la
     * misma por HTTP y por la cola: si la directa sí entró y se perdió la respuesta, el SERVIDOR reconoce el reenvío y no crea otra; y un
     * cobro posterior sobre ella aterriza ahí y no en la original (igual que abrir mesa). Si la original tiene trabajo en la cola, va
     * detrás de él ([envioDe], como [mergeOrders]).
     */
    suspend fun splitOrder(venueId: String, orderId: String, renglones: List<OrderDetailItem>, newLocalOrderId: String,
        importes: ImportesAlSeparar? = null): Result<Separada> {
        val itemIds = renglones.map { it.id }
        val origen = envioDe(venueId, orderId)
        return runCatching {
            // Un producto «Por sincronizar» sólo tiene la llave de su ronda, y la directa sólo conoce ids del SERVIDOR.
            if (origen.porCola || itemIds.any(RondaConLlave::esLlave)) throw PorLaCola()
            val creada = apiService.splitOrder(venueId, origen.id, SplitOrderRequest(itemIds, newLocalOrderId)).data?.created
            syncOutbox.anotarHechoEnLinea(venueId, "SPLIT_ORDER", origen.id)
            seFueron(venueId, origen.id, newLocalOrderId, renglones)
            Separada(Aplicado.AHORA, creada)
        }.orQueueOffline(venueId, "SPLIT_ORDER", Separada(Aplicado.AL_SINCRONIZAR),
            encolar = { guardarSeparacion(venueId, orderId, newLocalOrderId, renglones, it) }) {
            put(if (origen.local) "localOrderId" else "orderId", kotlinx.serialization.json.JsonPrimitive(origen.id))
            put("itemRefs", kotlinx.serialization.json.buildJsonArray {
                itemIds.forEach { id ->
                    add(kotlinx.serialization.json.buildJsonObject {
                        put(if (RondaConLlave.esLlave(id)) "externalId" else "id", kotlinx.serialization.json.JsonPrimitive(id))
                    })
                }
            })
            put("newLocalOrderId", kotlinx.serialization.json.JsonPrimitive(newLocalOrderId))
            // Sólo los lee este aparato (`saldoDeMesaProvisional`): el SERVIDOR valora él mismo lo que se separa.
            importes?.let {
                put("importeCents", kotlinx.serialization.json.JsonPrimitive(it.importeCents))
                put("restoCents", kotlinx.serialization.json.JsonPrimitive(it.restoCents))
                put("sinAjustes", kotlinx.serialization.json.JsonPrimitive(it.sinAjustes))
            }
        }.onFailure { Log.e(TAG, "❌ splitOrder failed: ${it.message}") }
    }

    /**
     * Aplica un descuento de catálogo (scope ORDER) a la cuenta abierta.
     *
     * D4 (hz:f34960c5:D4): uno que pide la aprobación de un gerente ([pideAprobacion]) NUNCA se encola: sin red no hay PIN y la cola
     * lo subiría sin aprobar. Si la red falla, el fallo sube tal cual (la pantalla lo dice); en línea, el 403 `overridable` abre el
     * teclado del PIN en el `ForbiddenInterceptor` y reintenta.
     * hz:95925cb6:D12: dice si el SERVIDOR ya lo aplicó o quedó en la cola.
     *
     * hz:a3cf9914:D23: la misma llave, como [applyServiceCharge]: si el POST sí entró y se perdió la respuesta, el SERVIDOR ve su recibo y el
     * reenvío de la cola no lo da otra vez.
     */
    suspend fun applyOrderDiscount(
        venueId: String,
        orderId: String,
        discountId: String,
        /** true = lo autoriza el SERVIDOR con un PIN (D4 con aprobación; D6 sin «Aplicar descuentos»): sin red no se encola. */
        pideAprobacion: Boolean = false,
        /** f998c8: el motivo que eligió la caja. Viaja en el cuerpo y, sin red, en el payload de `APPLY_DISCOUNT` (opcional). */
        motivo: com.avoqado.pos.pos.domain.MotivoElegido? = null,
        /**
         * hz:a3cf9914:D15: los renglones que el mesero VEÍA al tocar (id del SERVIDOR o el `externalId` de lo enviado sin red). Sólo viaja en
         * la cola: una cortesía que sube después cubre ésos y no lo que otra caja agregó. En línea no hace falta: se aplica en el momento.
         */
        baseItemIds: List<String> = emptyList(),
    ): Result<Aplicado> = aunqueSalgaDeLaMesa(venueId, orderId, discountId, com.avoqado.pos.tables.domain.DESCUENTO_EN_CAMINO, "No se pudo aplicar el descuento") { _, _ ->
        mandarDescuento(venueId, orderId, discountId, pideAprobacion, motivo, baseItemIds)
    }

    /**
     * La barra de abajo cierra la mesa con el SERVIDOR colgado («atrás» no deja): el envío termina igual y, si falla, queda en la cola; al
     * volver, otro toque no manda otro mientras el primero siga en el aire. Descuentos; desde hz:dcc82294:D4, cobros por servicio; desde
     * hz:dcc82294:D6, todo lo de la cuenta que se encola menos «Separar» (su ventana tapa la barra); y desde hz:4df35876:D1, lo que va sólo en línea.
     *
     * Lo que no se pudo ([siNo] y el motivo), no se supo o quedó en la cola se deja SIEMPRE en [TableSession.avisos]: la mesa lo dice y lo quita al
     * leerse; si se cerró o nadie la ve, lo dice el plano. Con la pantalla ya cerrada, quien llamó no sigue (regresaría al plano desde otra pantalla
     * o soltaría la cuenta que el mesero volvió a abrir). Lo que tenga que pasar siempre va en [envio].
     *
     * [envio] recibe lo que era cierto al tocar: quién y en qué sucursal, y si la cuenta todavía era sólo de este aparato ([putOrderRef]).
     */
    private suspend fun <T> aunqueSalgaDeLaMesa(venueId: String, orderId: String, id: String,
        enCamino: String = com.avoqado.pos.tables.domain.CAMBIO_EN_CAMINO, siNo: String,
        /** La mesa que se tocó, por si su cuenta ya no está en el plano (la cobró otra caja). */ etiqueta: String? = null,
        envio: suspend (quien: Pair<Long, String?>, eraLocal: Boolean) -> Result<T>): Result<T> {
        val quien = quienToca()
        val eraLocal = esIdLocal(orderId)
        val mesa = etiquetaDe(orderId, etiqueta)?.let { "$it: " }.orEmpty()
        val gesto = Triple(venueId, orderId, id)
        if (!enElAire.add(gesto)) return Result.failure(IllegalStateException(enCamino))
        val fila = FilaDeLaCola(quien)
        val resultado = try {
            withContext(kotlinx.coroutines.NonCancellable + fila) { envio(quien, eraLocal) }
        } finally { enElAire.remove(gesto) }
        val e = resultado.exceptionOrNull()
        val aviso = when {
            // Sin respuesta y sin guardarse en la cola (entró otra persona, o pedía el PIN), o la contestó un intermediario: no se sabe si se hizo.
            e != null && (isNetworkError(e) || e.sinConfirmarTrasAutorizar() || e is CanjeRechazado && e.transitorio ||
                e is retrofit2.HttpException && com.avoqado.pos.payment.data.OrderRepository.esTransitorio(e)) ->
                com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR to AvisosDeMesa.Tipo.NEUTRAL
            e != null -> com.avoqado.pos.core.data.network.ServerErrorText.humanizeCancelacionDeCuenta(e, siNo)
                .let { if (it == siNo) siNo else "$siNo: $it" } to AvisosDeMesa.Tipo.RECHAZO
            fila.id != null -> com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR to AvisosDeMesa.Tipo.EN_LA_COLA
            else -> null
        }
        aviso?.let { (texto, tipo) ->
            tableSession.avisos.dejar(AvisosDeMesa.Aviso(mesa + texto, tipo, venueId, orderId, currentCoroutineContext()[kotlinx.coroutines.Job], fila.id))
        }
        currentCoroutineContext().ensureActive()
        return resultado
    }

    private fun etiquetaDe(orderId: String, siNoEsta: String? = null): String? =
        _tables.value.etiquetaDe(orderId) ?: siNoEsta ?: tableSession.current()?.takeIf { orderId in it.idsDeLaOrden }?.etiqueta

    private fun List<DiningTable>.etiquetaDe(orderId: String): String? =
        firstNotNullOfOrNull { t -> t.openOrders.firstOrNull { it.id == orderId }?.let { etiquetaDeMesa(t.number, t.isTabSlot, it.name) } }

    /** hz:4df35876:D1: ¿un cambio de esta cuenta sigue en el aire, aunque la pantalla que lo mandó ya se cerró? «Pagar» lo espera. */
    fun hayAlgoEnElAire(venueId: String, ids: Set<String>): Boolean = enElAire.any { it.first == venueId && it.second in ids }

    /** hz:4df35876:D1: lo que va sólo en línea a propósito (nunca a la cola) también termina y dice qué pasó si el MESERO sale de la mesa. */
    private suspend fun soloEnLinea(venueId: String, orderId: String, id: String, siNo: String, etiqueta: String? = null, envio: suspend () -> Unit): Result<Unit> =
        aunqueSalgaDeLaMesa(venueId, orderId, id, siNo = siNo, etiqueta = etiqueta) { _, _ ->
            runCatching { detrasDeSuSeparacion(venueId, orderId, admiteCola = false); envio() }.onFailure { Log.e(TAG, "❌ $siNo: ${it.message}") }
        }

    /** La fila de la cola donde quedó lo que manda [aunqueSalgaDeLaMesa]: su aviso se quita cuando ELLA se resuelve, no cuando la cola se vacía. [quien] = quién tocó. */
    private class FilaDeLaCola(val quien: Pair<Long, String?>, @Volatile var id: String? = null) : kotlin.coroutines.AbstractCoroutineContextElement(FilaDeLaCola) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<FilaDeLaCola>
    }
    private suspend fun quedoEnLaFila(id: String) { currentCoroutineContext()[FilaDeLaCola]?.id = id }

    private val enElAire = java.util.concurrent.ConcurrentHashMap.newKeySet<Triple<String, String, String>>()

    private suspend fun mandarDescuento(venueId: String, orderId: String, discountId: String, pideAprobacion: Boolean,
        motivo: com.avoqado.pos.pos.domain.MotivoElegido?, baseItemIds: List<String>): Result<Aplicado> {
        val eraLocal = esIdLocal(orderId)
        val quien = quienToca()
        // hz:a3cf9914:D23: un gesto, una llave. Si ese descuento ya espera en la cola de esta cuenta, otro toque no crea otro; sin poder leer
        // la cola no se manda (podría ser el segundo).
        try {
            syncOutbox.descuentosEnLaCola(venueId, setOf(orderId)).entries.firstOrNull { it.value == discountId }
                ?.let { quedoEnLaFila(it.key); return Result.success(Aplicado.AL_SINCRONIZAR) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { return Result.failure(e) }
        val toque = java.util.UUID.randomUUID().toString()
        // Una cuenta abierta sin red todavía no existe en el SERVIDOR: directo a la cola, detrás de su apertura (como el manual). Mandada con
        // su id local, el SERVIDOR contesta 403 y el mesero leía «No tienes permiso» (auditoría r3 #1).
        val enLinea: Result<Aplicado> = if (eraLocal) Result.failure(java.io.IOException("Cuenta abierta sin red: va detrás de su apertura en la cola")) else runCatching {
            detrasDeSuSeparacion(venueId, orderId, admiteCola = !pideAprobacion)
            apiService.applyOrderDiscount(
                venueId,
                orderId,
                ApplyOrderDiscountRequest(discountId, reason = motivo?.motivo, reasonComment = motivo?.comentario,
                    httpOperation = llaveDelCanje(toque, syncOutbox.deviceId)),
            )
            Aplicado.AHORA
        }
        // Si mientras tanto entró otra persona o cambió la sucursal, no se guarda: subiría a su nombre.
        val resultado = if (pideAprobacion) enLinea else enLinea.orQueueOffline(venueId, "APPLY_DISCOUNT", Aplicado.AL_SINCRONIZAR, id = toque, quien = quien) {
            putOrderRef(orderId, eraLocal)
            put("discountId", kotlinx.serialization.json.JsonPrimitive(discountId))
            // Viaja también VACÍA (con la cuenta sin leer, el SERVIDOR no regala lo que la caja no veía); con más del tope no viaja: la
            // rechazaría, y queda como antes.
            val base = baseItemIds.filter { it.isNotBlank() }.distinct()
            if (base.size <= TOPE_BASE_DE_LA_COLA)
                put("baseItemIds", kotlinx.serialization.json.JsonArray(base.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            // f998c8: ADITIVO. Sin motivo el payload queda byte a byte igual (un servidor viejo lo ignora).
            motivo?.let { m ->
                put("reason", kotlinx.serialization.json.JsonPrimitive(m.motivo))
                m.comentario?.let { put("reasonComment", kotlinx.serialization.json.JsonPrimitive(it)) }
            }
        }
        return resultado.onFailure { Log.e(TAG, "❌ applyOrderDiscount failed: ${it.message}") }
    }

    /**
     * Encargo 7133e3 (hz:0555ee15:D2): «Descuento manual» (% o fijo) en la cuenta de MESAS, con los candados de MOSTRADOR (el SERVIDOR
     * pide `discounts:apply`; sin él, el PIN del gerente lo pone el `ForbiddenInterceptor` y reenvía el MISMO cuerpo).
     *
     * 🔴 La [manual].llave viaja en el POST y en el intent: si el POST sí aterrizó y se perdió la respuesta, la cola sube la misma llave
     * y el SERVIDOR contesta la fila que ya existe (la trampa D21 de la TPV no se repite aquí).
     *
     * [encolarSinRed] = quien lo da no necesita PIN (sin red no hay PIN: la cola lo subiría sin autorizar). Una cuenta abierta sin red
     * en este aparato ([provisional]) todavía no existe en el SERVIDOR: va directo a la cola, detrás de su apertura y sus rondas.
     */
    suspend fun applyManualOrderDiscount(
        venueId: String,
        orderId: String,
        manual: DescuentoManualDeMesa,
        motivo: com.avoqado.pos.pos.domain.MotivoElegido?,
        encolarSinRed: Boolean,
        provisional: Boolean,
    ): Result<DesenlaceDelManual> = aunqueSalgaDeLaMesa(venueId, orderId, "manual", com.avoqado.pos.tables.domain.DESCUENTO_EN_CAMINO,
        "No se pudo aplicar el descuento") { quien, eraLocal ->
        val enLinea: Result<DesenlaceDelManual> = if (provisional && encolarSinRed) {
            Result.failure(java.io.IOException("Cuenta abierta sin red: el descuento va detrás de su apertura en la cola"))
        } else {
            runCatching {
                detrasDeSuSeparacion(venueId, orderId, admiteCola = encolarSinRed)
                apiService.applyManualOrderDiscount(
                    venueId,
                    orderId,
                    ApplyManualOrderDiscountRequest(
                        type = manual.type,
                        value = manual.value,
                        name = manual.name.ifBlank { null },
                        llave = manual.llave,
                        reason = motivo?.motivo,
                        reasonComment = motivo?.comentario,
                    ),
                )
                DesenlaceDelManual.APLICADO
            }
        }
        val resultado = if (!encolarSinRed) enLinea else enLinea.orQueueOffline(venueId, "APPLY_DISCOUNT", DesenlaceDelManual.GUARDADO_SIN_RED, quien = quien) {
            putOrderRef(orderId, eraLocal)
            put("manual", payloadDelManual(manual))
            motivo?.let { m ->
                put("reason", kotlinx.serialization.json.JsonPrimitive(m.motivo))
                m.comentario?.let { put("reasonComment", kotlinx.serialization.json.JsonPrimitive(it)) }
            }
        }
        resultado.onFailure { Log.e(TAG, "❌ applyManualOrderDiscount failed: ${it.message}") }
    }

    /**
     * hz:9520ac8a:D2: pone un cupón (por su código) en la cuenta abierta. 🔴 NUNCA se encola: el SERVIDOR lo valida contra su contador de
     * usos y la compra mínima, y sin red no hay con qué. Si la respuesta se pierde, el segundo toque recibe «Este cupón ya está en la cuenta»
     * y la pantalla relee la cuenta; nunca se pone dos veces.
     */
    suspend fun applyOrderCoupon(venueId: String, orderId: String, codigo: String): Result<Unit> =
        soloEnLinea(venueId, orderId, "COUPON", "No se pudo aplicar el cupón") {
            apiService.applyOrderCoupon(venueId, orderId, ApplyOrderCouponRequest(codigo.trim().uppercase()))
        }

    /** D4: ¿el fallo fue de red? (para decir «necesita internet» en vez de un error genérico). */
    fun esFalloDeRed(e: Throwable): Boolean = isNetworkError(e)

    /** Quita un descuento aplicado de la cuenta. */
    suspend fun removeOrderDiscount(venueId: String, orderId: String, orderDiscountId: String): Result<Unit> =
        soloEnLinea(venueId, orderId, orderDiscountId, "No se pudo quitar el descuento") { apiService.removeOrderDiscount(venueId, orderId, orderDiscountId) }

    /**
     * Lo mismo desde «Cuentas», que tiene su tope y su «en duda» (como [voidItem]): el de Mesas no se deja cortar (hz:2eb4740a:D15, medido: 36 s).
     * [sello]: la sesión de quien lo tocó. Si mientras tanto entra otra persona, no sale a nombre de ella.
     */
    suspend fun quitarDescuentoDesdeCuentas(venueId: String, orderId: String, orderDiscountId: String, sello: Long): Result<Unit> = runCatching {
        detrasDeSuSeparacion(venueId, orderId, admiteCola = false)
        apiService.removeOrderDiscount(venueId, orderId, orderDiscountId, SelloDePeticion(sello))
        Unit
    }.onFailure { Log.e(TAG, "❌ quitarDescuentoDesdeCuentas: ${it.message}") }

    /**
     * "Cortesía en la cuenta": comps EVERY line of the open order with one reason. hz:95925cb6:D2: dice si se aplicó ya o quedó en la cola.
     *
     * [baseItemIds] (hz:1c2e2347:D7): los renglones que la caja VEÍA, con la forma de [applyOrderDiscount]. Sólo viaja en la cola: al subir,
     * el SERVIDOR regala ésos y no lo que otra caja agregó mientras tanto. `null` (el lote del plano, que no los tiene a la vista): como antes.
     */
    suspend fun compWholeOrder(venueId: String, orderId: String, reason: String, baseItemIds: List<String>? = null): Result<Aplicado> =
        aunqueSalgaDeLaMesa(venueId, orderId, "COMP_ORDER", siNo = "No se pudo dar la cortesía") { quien, eraLocal ->
        runCatching {
            detrasDeSuSeparacion(venueId, orderId)
            apiService.compWholeOrder(venueId, orderId, CompItemRequest(reason))
            Aplicado.AHORA
        }.orQueueOffline(venueId, "COMP_ORDER", Aplicado.AL_SINCRONIZAR, quien = quien) {
            putOrderRef(orderId, eraLocal)
            put("reason", kotlinx.serialization.json.JsonPrimitive(reason))
            val base = baseItemIds?.filter { it.isNotBlank() }?.distinct()
            // hz:1c2e2347:D7: lo dividido por puesto y sin subir sigue a la vista. Con la lista, el SERVIDOR lo hallaría en otra cuenta y
            // rechazaría toda la cortesía: va sin ella, como antes. Una división rechazada no movió nada. Lo que se fue con «Separar» ya no
            // está a la vista (hz:14c40593:D4): con la lista, lo que agregó otra caja se cobra.
            if (base != null && base.size <= TOPE_BASE_DE_LA_COLA && syncOutbox.filasSinResolverDeLaOrden(venueId, setOf(orderId)).none {
                    it.tipo == "SPLIT_BY_SEAT" && it.estado != com.avoqado.pos.core.data.local.database.SyncIntentEntity.STATUS_REJECTED })
                put("baseItemIds", kotlinx.serialization.json.JsonArray(base.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        }.onFailure { Log.e(TAG, "❌ compWholeOrder failed: ${it.message}") }
    }

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7): "Cortesía en la cuenta" con el PIN de un gerente, que vio esta [version] y hasta [hastaCentavos].
     * 🔴 NUNCA se encola (la cola la subiría sin el PIN): sin respuesta, falla y quien llama relee la cuenta. Con otra sesión que [sello] no
     * sale.
     */
    suspend fun cortesiaEnLinea(
        venueId: String, orderId: String, reason: String, version: Int, hastaCentavos: Int, autorizacion: String, sello: Long,
    ): Result<Unit> = aunqueSalgaDeLaMesa(venueId, orderId, "COMP_ORDER", siNo = "No se pudo dar la cortesía") { _, _ ->
        runCatching {
            val cuerpo = CompItemRequest(reason, autorizacion, version, hastaCentavos)
            val r = apiService.compWholeOrderEsperando(venueId, orderId, cuerpo, SelloDePeticion(sello))
            check(r.success) { "El SERVIDOR no confirmó la cortesía" }
        }
    }

    /**
     * Detalles del cheque: nombre/notas/comensales/cliente (null = sin cambio). hz:d8f737a3:D3: dice si el SERVIDOR lo aplicó ya
     * ([Aplicado.AHORA], con lo que quitó al cambiar la clienta) o quedó en la cola ([Aplicado.AL_SINCRONIZAR]).
     *
     * hz:0dc01bdd:D1 y hz:15ec4b14:D25: el tipo de pedido y la nota se escriben en la cola ANTES de tocar la red ([alGuardarse]): de ahí los leen
     * la comanda y la pantalla, se salga el mesero de la mesa o se cierre la app.
     *
     * [esperarTurno] (hz:2eb4740a:D14): detrás de la ronda que va en camino. Ya «en el aire»: si el mesero sale de la mesa mientras espera, sale igual.
     */
    suspend fun updateOrderDetails(venueId: String, orderId: String, request: OrderDetailsRequest, alGuardarse: suspend () -> Unit = {},
        customerGroupId: String? = null, esperarTurno: (suspend () -> Unit)? = null): Result<DetallesGuardados> {
        val cambios = (cacheJson.encodeToJsonElement(OrderDetailsRequest.serializer(), request) as kotlinx.serialization.json.JsonObject)
            .filterValues { it !is kotlinx.serialization.json.JsonNull } +
            // hz:2eb4740a:D14: sólo a la cola, de donde lo vuelve a leer esta tablet; el SERVIDOR sabe solo el grupo de su cliente.
            listOfNotNull(customerGroupId?.let { "customerGroupId" to kotlinx.serialization.json.JsonPrimitive(it) })
        suspend fun mandar() = apiService.updateOrderDetails(venueId, orderId, request).data
            .let { DetallesGuardados(Aplicado.AHORA, it?.removedDiscounts.orEmpty().map { d -> d.name }, it?.sentItemsKept) }
        // Con el tipo o la nota, otro toque no espera al primero: los dos van a la cola en su orden y gana el último.
        if (request.orderType != null || request.notes != null) return elegirElTipo(venueId, orderId, cambios, alGuardarse, ::mandar)
        // hz:dcc82294:D6: el freno es por lo que cambia: con la red lenta, el nombre y en seguida los comensales salen los dos.
        return aunqueSalgaDeLaMesa(venueId, orderId, "UPDATE_DETAILS ${cambios.keys.sorted()}", siNo = "No se pudo actualizar la cuenta") { quien, eraLocal ->
            esperarTurno?.invoke()
            runCatching {
                detrasDeSuSeparacion(venueId, orderId)
                detrasDeOtroIgual(venueId, orderId, "UPDATE_DETAILS")
                mandar()
            }.orQueueOffline(venueId, "UPDATE_DETAILS", DetallesGuardados(Aplicado.AL_SINCRONIZAR), quien = quien) {
                putOrderRef(orderId, eraLocal)
                cambios.forEach { (k, v) -> put(k, v) }
            }.onFailure { Log.e(TAG, "❌ updateOrderDetails failed: ${it.message}") }
        }
    }

    private suspend fun elegirElTipo(venueId: String, orderId: String, cambios: Map<String, kotlinx.serialization.json.JsonElement>,
        alGuardarse: suspend () -> Unit, mandar: suspend () -> DetallesGuardados): Result<DetallesGuardados> {
        val id = java.util.UUID.randomUUID().toString()
        return aunqueSalgaDeLaMesa(venueId, orderId, "UPDATE_DETAILS $id", siNo = "No se pudo actualizar la cuenta") { quien, eraLocal ->
            var directo = false
            when (val fin = RondaConLlave.enviar(
                guardarRetenido = {
                    guardandoTipo.withLock {
                        // Con algo más que el tipo, también detrás de un nombre por subir: se le adelantaría y el viejo le ganaría (Codex r1 de D25).
                        directo = !eraLocal && !tipoVaDetras(venueId, orderId) &&
                            (cambios.keys == setOf("orderType") || !hayOtroIgual(venueId, orderId, "UPDATE_DETAILS"))
                        syncOutbox.enqueue(venueId, "UPDATE_DETAILS", kotlinx.serialization.json.buildJsonObject {
                            putOrderRef(orderId, eraLocal)
                            cambios.forEach { (k, v) -> put(k, v) }
                        }, id = id, retenido = directo, expectedActorStaffId = quien.second)
                    }
                    alGuardarse()
                },
                enLinea = { runCatching {
                    if (!directo) throw PorLaCola()
                    if (quienToca() != quien) throw IllegalStateException(com.avoqado.pos.tables.domain.ENTRO_OTRA_PERSONA) // saldría con la sesión de ella
                    mandar()
                } },
                soltar = { syncOutbox.soltar(venueId, id) },
                descartar = { syncOutbox.elTipoYaNoEspera(orderId); syncOutbox.descartar(venueId, id) },
                esErrorDeRed = { isNetworkError(it) && !it.sinConfirmarTrasAutorizar() }, // con el PIN del gerente nada va a la cola (D28)
                confirmar = { syncOutbox.elTipoYaNoEspera(orderId); syncOutbox.confirmar(venueId, id) },
            )) {
                is RondaConLlave.Desenlace.Enviada -> Result.success(fin.valor)
                RondaConLlave.Desenlace.Encolada -> { quedoEnLaFila(id); Result.success(DetallesGuardados(Aplicado.AL_SINCRONIZAR)) }
                is RondaConLlave.Desenlace.Rechazada -> Result.failure(fin.error)
                is RondaConLlave.Desenlace.NoSeGuardo -> Result.failure(IllegalStateException("No se pudo guardar en este aparato. Libera espacio e inténtalo otra vez."))
            }.onFailure { Log.e(TAG, "❌ updateOrderDetails (tipo) failed: ${it.message}") }
        }
    }

    /** hz:0dc01bdd:D1: se llama justo antes de pedir una cuenta fuera de la mesa; va con ella a [tipoElegidoAqui]. null = no se pudo leer la cola. */
    suspend fun alPedirLaCuenta(venueId: String): com.avoqado.pos.core.data.sync.AlPedirLaCuenta? =
        try { syncOutbox.alPedirLaCuenta(venueId) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * hz:0dc01bdd:D1: el tipo de la cuenta que se eligió en este aparato y que la lectura pedida en [alPedir] todavía no trae (la misma regla que en
     * la mesa); null = manda lo leído, o no se pudo leer. Sin [alPedir] no se sabe qué traía: vale lo elegido aquí.
     */
    suspend fun tipoElegidoAqui(venueId: String, orderId: String, alPedir: com.avoqado.pos.core.data.sync.AlPedirLaCuenta?): String? =
        tipoElegidoDesde(venueId, orderId) { alPedir?.leidaHasta(it) ?: 0 }

    private suspend fun tipoElegidoDesde(venueId: String, orderId: String, leidaHasta: (List<com.avoqado.pos.core.data.sync.TipoElegido>) -> Long): String? = try {
        val nacioComo = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { draftStore.load(venueId, orderId).cachedCheck?.separadaDe?.newLocalOrderId }
        syncOutbox.tiposElegidos(venueId, setOfNotNull(orderId, nacioComo))
            .let { com.avoqado.pos.core.data.sync.tipoDelPedido(it, leidaHasta(it), leido = null) }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /**
     * hz:15ec4b14:D25: la nota de una cuenta fuera de su mesa (Cuentas), con la misma regla: la escrita aquí que [leida], pedida en [alPedir],
     * todavía no trae; si no hay, la leída. `null` = sin nota.
     */
    suspend fun notaDeLaCuenta(venueId: String, orderId: String, leida: String?, alPedir: com.avoqado.pos.core.data.sync.AlPedirLaCuenta?): String? =
        notaParaCocina(notaEscritaAqui(venueId, orderId, leida) { alPedir?.leidaHasta(it) ?: 0 })

    /**
     * Cómo le dice la cocina a una cuenta que nadie tiene abierta (Más › «Servicio y entregas»): «Mesa 5 · Para llevar» y su nota. Con UNA lectura
     * del SERVIDOR, con tope; sin él, con el plano y la cuenta guardados en este aparato. Encima, lo elegido y lo escrito aquí. Lo que no se sabe
     * no se dice, salvo la nota: [NOTA_SIN_CONFIRMAR] (hz:15ec4b14:D25 y hz:0dc01bdd:D14).
     */
    suspend fun letreroAhora(venueId: String, orderId: String): LetreroDeCocina {
        val lectura = cuentaDelServidor(venueId, orderId)
        val nota = if (lectura != null) notaLeida(venueId, orderId, lectura) else notaGuardada(venueId, orderId)
        val mesa: String?
        val tipo: String?
        if (lectura?.first?.status == "CANCELLED") { // se juntó en otra o se canceló: su mesa ya no es ésa (Opus r1)
            mesa = null
            tipo = null
        } else if (lectura != null) {
            val cuenta = lectura.first
            // Sin `tableNumber` (un SERVIDOR de antes), la del plano.
            mesa = if (cuenta.esDeMesa == false) null else cuenta.etiqueta ?: cuenta.tableNumber?.let(::etiquetaDeMesa) ?: etiquetaGuardada(venueId, orderId)
            tipo = tipoElegidoAqui(venueId, orderId, lectura.second) ?: cuenta.orderType?.takeIf { cuenta.alguienEligioSuTipo() }
        } else {
            mesa = etiquetaGuardada(venueId, orderId)
            val visto = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { draftStore.load(venueId, orderId) }.elTipoVisto }
                catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
            tipo = tipoElegidoDesde(venueId, orderId) { visto?.hasta ?: 0 } ?: visto?.tipo
        }
        return LetreroDeCocina(
            etiqueta = listOfNotNull(mesa, etiquetaDelTipoDeOrden(null, tipo).takeIf { it != EN_EL_LOCAL }).joinToString(" · ").ifEmpty { null },
            nota = if (nota == null) NOTA_SIN_CONFIRMAR else nota.texto)
    }

    /** La del plano de este aparato, aunque nadie haya abierto «Mesas» desde que se prendió la app. */
    private suspend fun etiquetaGuardada(venueId: String, orderId: String): String? {
        val ids = setOf(orderId, idAlEnviar(venueId, orderId))
        ids.firstNotNullOfOrNull { etiquetaDe(it) }?.let { return it }
        val enDisco = try { cachedFloor(venueId)?.tables.orEmpty() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return null }
        return ids.firstNotNullOfOrNull { enDisco.etiquetaDe(it) }
    }

    /**
     * La nota de una cuenta fuera de la mesa, con el detalle abierto en Cuentas ([enPantalla], pedido en [alPedir]). Sin el SERVIDOR no se sabe
     * cuál de las dos lecturas de esta caja es la más nueva: van las dos, y la cocina no se queda sin una alergia que aquí ya se vio (Codex, r2).
     */
    suspend fun notaAhora(venueId: String, orderId: String, enPantalla: String?, alPedir: com.avoqado.pos.core.data.sync.AlPedirLaCuenta?): String? {
        notaDelServidor(venueId, orderId)?.let { return it.texto }
        return listOfNotNull(notaGuardada(venueId, orderId)?.texto, notaDeLaCuenta(venueId, orderId, enPantalla, alPedir))
            .distinct().joinToString(" · ").ifEmpty { null }
    }

    private suspend fun notaGuardada(venueId: String, orderId: String): NotaDeHoy? {
        val guardada = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { draftStore.load(venueId, orderId) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { return null }
        val (leida, hasta) = guardada.laNotaVista
        val nota = notaParaCocina(notaEscritaAqui(venueId, orderId, leida) { hasta })
        // Sin leer del SERVIDOR, sólo se sabe que no tiene si nació aquí: sus rondas están guardadas.
        val seSabe = nota != null || guardada.cachedCheck != null || guardada.tipoVisto != null || guardada.rounds.isNotEmpty() || guardada.pending.isNotEmpty()
        return if (seSabe) NotaDeHoy(nota) else null
    }

    /** La que tiene el SERVIDOR, con lo escrito aquí que todavía no le llega. `null` = no contestó a tiempo, o no pudo decir de esta cuenta. */
    suspend fun notaDelServidor(venueId: String, orderId: String): NotaDeHoy? = cuentaDelServidor(venueId, orderId)?.let { notaLeida(venueId, orderId, it) }

    private suspend fun notaLeida(venueId: String, orderId: String, lectura: Pair<OrderDetail, com.avoqado.pos.core.data.sync.AlPedirLaCuenta?>): NotaDeHoy =
        NotaDeHoy(if (lectura.first.status == "CANCELLED") null else notaDeLaCuenta(venueId, orderId, lectura.first.specialRequests, lectura.second))

    /** La cuenta como la tiene el SERVIDOR, y cómo iba la cola al pedirla. `null` = no contestó a tiempo, o no pudo decir de esta cuenta. */
    private suspend fun cuentaDelServidor(venueId: String, orderId: String): Pair<OrderDetail, com.avoqado.pos.core.data.sync.AlPedirLaCuenta?>? {
        val alPedir = alPedirLaCuenta(venueId)
        val id = idAlEnviar(venueId, orderId)
        val respuesta = try { kotlinx.coroutines.withTimeoutOrNull(1_500L) { apiService.getOrderDetailEnSegundoPlano(venueId, id) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        return respuesta?.order?.takeIf { it.id == id }?.let { it to alPedir }
    }

    private suspend fun notaEscritaAqui(venueId: String, orderId: String, leida: String?,
        leidaHasta: (List<com.avoqado.pos.core.data.sync.TipoElegido>) -> Long): String? = try {
        val nacioComo = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { draftStore.load(venueId, orderId).cachedCheck?.separadaDe?.newLocalOrderId }
        syncOutbox.notasEscritas(venueId, setOfNotNull(orderId, nacioComo)).let { tipoDelPedido(it, leidaHasta(it), leida) }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { leida }

    /** Dos toques seguidos: el segundo tiene que ver la fila del primero. */
    private val guardandoTipo = Mutex()

    /** hz:0dc01bdd:D1: con otro tipo de la cuenta por subir, o su separación, va detrás: directo, el de antes llegaría después y le ganaría. */
    private suspend fun tipoVaDetras(venueId: String, orderId: String): Boolean = try {
        syncOutbox.separacionEnCamino(venueId, orderId) || syncOutbox.tiposElegidos(venueId, llavesEnLaCola(venueId, orderId)).any { !it.confirmado }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { true }

    /** "Dar de cortesía": comps one line of the open order (stays on the check, costs 0). */
    suspend fun compItem(venueId: String, orderId: String, itemId: String, reason: String, etiqueta: String? = null): Result<Unit> =
        soloEnLinea(venueId, orderId, "ITEM $itemId", "No se pudo dar de cortesía", etiqueta) { apiService.compOrderItem(venueId, orderId, itemId, CompItemRequest(reason)) }

    /** «Anular producto»: quita UN renglón enviado. Sólo en línea, como la cortesía (no se encola). Devuelve la versión nueva. */
    suspend fun voidItem(venueId: String, orderId: String, itemId: String, reason: String, version: Int? = null): Result<Int?> = runCatching {
        detrasDeSuSeparacion(venueId, orderId, admiteCola = false)
        apiService.voidOrderItem(venueId, orderId, itemId, VoidItemRequest(reason, version)).data?.version
    }.onFailure { Log.e(TAG, "❌ voidItem failed: ${it.message}") }

    /** Lo mismo desde Mesas: termina y dice qué pasó aunque se salga (hz:4df35876:D1). El mismo producto no se regala y se cancela a la vez. */
    suspend fun voidItemDeLaMesa(venueId: String, orderId: String, itemId: String, reason: String,
        /** hz:0555ee15:D28: la cuenta que se veía al tocar: de ella sale la hoja de la cocina (después de cancelarlo ya no trae el producto). */
        vista: OrderDetail? = null): Result<Int?> =
        aunqueSalgaDeLaMesa(venueId, orderId, "ITEM $itemId", siNo = "No se pudo cancelar el producto") { _, _ ->
            val mesa = etiquetaDe(orderId) ?: "Cuenta"
            voidItem(venueId, orderId, itemId, reason).also { r ->
                val papel = cancelacionEnPapel ?: return@also
                val cuenta = vista ?: return@also
                val item = cuenta.items.firstOrNull { it.id == itemId } ?: return@also
                val error = r.exceptionOrNull()
                when {
                    error == null -> papel.producto(venueId, cuenta, item, mesa)
                    isNetworkError(error) || error.sinConfirmarTrasAutorizar() -> papel.productoEnDuda(venueId, cuenta, item, mesa)
                }
            }
        }

    /** Lo mismo sin respuesta y sin cola (con el PIN del gerente, o ya entró otra persona): se le pregunta al SERVIDOR si quedó cancelada. */
    private fun preguntarSiSeCancelo(venueId: String, orderId: String, mesa: String?, error: Throwable) {
        if (isNetworkError(error) || error.sinConfirmarTrasAutorizar()) cancelacionEnPapel?.cuenta(venueId, orderId, mesa ?: "Cuenta", enDuda = true)
    }

    /** La mesa de cada cuenta que se fue a la cola para cancelarse: al subir, el plano ya no la trae. Sólo en memoria: sin ella, la hoja dice «Cuenta». */
    private val mesaDeLaCancelada = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** hz:0555ee15:D28: «Cancelar cuenta» se fue a la cola (sin internet o con la respuesta perdida) y el SERVIDOR ya la aceptó. */
    suspend fun cuentaCanceladaPorLaCola(venueId: String, orderId: String) {
        val llave = mesaDeLaCancelada.keys.firstOrNull { it == orderId || idAlEnviar(venueId, it) == orderId } // abierta sin internet: la llave es la de aquí
        avisarACocina(venueId, orderId, llave?.let { mesaDeLaCancelada.remove(it) })
    }

    /** hz:0555ee15:D28: el SERVIDOR ya canceló la cuenta. [mesa] se lee ANTES de cancelarla: después la mesa ya está libre. */
    private fun avisarACocina(venueId: String, orderId: String, mesa: String?) {
        val de = mesa ?: "Cuenta"
        cancelacionEnPapel?.cuenta(venueId, orderId, de) {
            tableSession.avisos.dejar(AvisosDeMesa.Aviso("$de: ${com.avoqado.pos.core.domain.printing.CancelacionEnPapel.NO_SE_PUDO}", AvisosDeMesa.Tipo.NEUTRAL, venueId))
        }
    }

    /**
     * El canje desde Mesas, igual que [voidItemDeLaMesa]. Pedidos llama a [redeemLoyaltyPoints]: tiene su tope y su «en duda».
     *
     * Con la respuesta perdida, otro canje sólo entra sobre la cuenta ya releída, con la primera recompensa y el saldo nuevo a la vista: el SERVIDOR
     * compara [version]. Por eso no guarda ni repite el intento anterior (Codex r3: repetirlo gastaba puntos que ya nadie había elegido).
     */
    suspend fun redeemLoyaltyPointsDeLaMesa(venueId: String, orderId: String, customerId: String, points: Int, expectedDiscountAmount: Double,
        /** La de la cuenta que enseñó la ventana. */ version: Int): Result<RedeemPointsData> =
        aunqueSalgaDeLaMesa(venueId, orderId, "REDEEM", siNo = "No se pudo canjear los puntos") { _, _ ->
            redeemLoyaltyPoints(venueId, orderId, customerId, points, expectedDiscountAmount, version)
        }

    /** "Anular cuenta": cancels the table's open order (server releases the table). */
    suspend fun cancelarEnLinea(
        venueId: String, orderId: String, reason: String,
        /** Permisos 4e-2 (hz:1c2e2347:D7): el token del PIN del gerente; con él, un 403 vuelve aquí y no abre el teclado viejo. */
        autorizacion: String? = null,
        /** La sesión que pidió el PIN: con otra, la petición no sale. */
        sello: Long? = null,
    ): Result<Unit> {
        val mesa = etiquetaDe(orderId)
        return runCatching {
        val r = apiService.cancelOrderEsperando(venueId, orderId, CancelOrderRequest(reason, autorizacion = autorizacion),
            errorLocal = autorizacion?.let { "1" }, sello = sello?.let { com.avoqado.pos.core.data.network.SelloDePeticion(it) })
        check(r.success) { "El SERVIDOR no confirmó la cancelación" }
        syncOutbox.anotarHechoEnLinea(venueId, "CANCEL_ORDER", orderId)
        avisarACocina(venueId, orderId, mesa)
        }.onFailure { preguntarSiSeCancelo(venueId, orderId, mesa, it) }
    }

    suspend fun cancelOrder(venueId: String, elegida: String, reason: String,
        /** Ola 4: dónde estaba la cuenta al elegirla; el SERVIDOR la rechaza con `ORDER_MOVED` si cambió (también en la cola). */
        esperado: EsperadoDeAnular? = null,
    ): Result<Aplicado> = aunqueSalgaDeLaMesa(venueId, elegida, "CANCEL_ORDER", siNo = "No se pudo cancelar la cuenta") { quien, _ ->
        // hz:14c40593:D4: el efectivo que el SERVIDOR rechazó ya está en la caja y sólo la cuenta dice de qué fue. Sin poder leer la cola, por ella.
        val efectivoRechazado = try { syncOutbox.trabajoSinResolverDeLaOrden(venueId, llavesEnLaCola(venueId, elegida)).cobroRechazado }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false }
        if (efectivoRechazado) return@aunqueSalgaDeLaMesa Result.failure(IllegalStateException(com.avoqado.pos.tables.presentation.MESA_COBRO_POR_REVISAR))
        // Ola 7: la cola decide (r11): con trabajo de la cuenta en camino, por la cola detrás de él; si no, HTTP con el id del servidor.
        val envio = envioDe(venueId, elegida)
        val mesa = etiquetaDe(elegida)
        runCatching {
        if (envio.porCola) throw PorLaCola()
        apiService.cancelOrder(venueId, envio.id, CancelOrderRequest(reason, esperado))
        syncOutbox.anotarHechoEnLinea(venueId, "CANCEL_ORDER", envio.id)
        avisarACocina(venueId, envio.id, mesa)
        Aplicado.AHORA
    }.orQueueOffline(venueId, "CANCEL_ORDER", Aplicado.AL_SINCRONIZAR, quien = quien) {
        mesa?.let { mesaDeLaCancelada[envio.id] = it }
        put(if (envio.local) "localOrderId" else "orderId", kotlinx.serialization.json.JsonPrimitive(envio.id))
        put("reason", kotlinx.serialization.json.JsonPrimitive(reason))
        esperado?.let { put("esperado", cacheJson.encodeToJsonElement(EsperadoDeAnular.serializer(), it)) }
    }.onFailure { Log.e(TAG, "❌ cancelOrder failed: ${it.message}"); preguntarSiSeCancelo(venueId, envio.id, mesa, it) }
    }

    /**
     * Releases the table (the server rejects clearing a table with an unpaid order).
     *
     * D75 (hz:8024bc1c:D75): sin red, el intent lleva también la cuenta que este aparato quiso soltar ([orderId]). Así, si la mesa
     * abierta sin red terminó en cuenta aparte (D51/D71) y la que debe es OTRA, el SERVIDOR lo da por hecho sin tocar la mesa en vez
     * de dejar una «operación por revisar». La cuenta no vuelve el intent trabajo de esa cuenta ([SyncOutbox.tocaLaOrden]).
     *
     * Permisos 4e-5 (hz:1c2e2347:D7): sin `tables:update` no se pide ni se encola: la mesa la suelta el SERVIDOR al saldarse la cuenta, y
     * quien la abrió con el PIN de un gerente termina sin otro PIN. Sólo se le pregunta si la cuenta ya se cobró; sin respuesta, éxito,
     * como al encolar.
     */
    suspend fun clearTable(venueId: String, tableId: String, orderId: String): Result<Unit> = runCatching {
        clearEncolado.remove(llaveDelLiberar(venueId, tableId, orderId))
        if (roleManager.canUpdateTables) apiService.clearTable(venueId, tableId)
        else cuentaEnSegundoPlano(venueId, idAlEnviar(venueId, orderId))
            ?.let { check(it.status == CUENTA_COBRADA) { "La cuenta todavía debe" } }
        Unit
    }.recoverCatching { e ->
        if (!isNetworkError(e)) throw e
        // D8: se recuerda el intent para que [soltarTrasCobroSinRed] lo ligue a la marca de la mesa.
        clearEncolado[llaveDelLiberar(venueId, tableId, orderId)] = syncOutbox.enqueue(venueId, "CLEAR_TABLE",
            kotlinx.serialization.json.buildJsonObject {
                put("tableId", kotlinx.serialization.json.JsonPrimitive(tableId))
                putOrderRef(orderId)
            })
        Log.w(TAG, "📴 CLEAR_TABLE sin red — encolado al outbox")
        Unit
    }.onFailure { Log.e(TAG, "❌ clearTable failed: ${it.message}") }
}

/** 7133e3: el `manual` del intent `APPLY_DISCOUNT` (los mismos nombres que el POST; el nombre vacío no viaja). */
internal fun payloadDelManual(m: DescuentoManualDeMesa): kotlinx.serialization.json.JsonObject =
    kotlinx.serialization.json.buildJsonObject {
        put("type", kotlinx.serialization.json.JsonPrimitive(m.type))
        put("value", kotlinx.serialization.json.JsonPrimitive(m.value))
        if (m.name.isNotBlank()) put("name", kotlinx.serialization.json.JsonPrimitive(m.name))
        put("llave", kotlinx.serialization.json.JsonPrimitive(m.llave))
    }
