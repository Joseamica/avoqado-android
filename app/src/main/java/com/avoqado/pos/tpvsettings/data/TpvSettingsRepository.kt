package com.avoqado.pos.tpvsettings.data

import android.util.Log
import com.avoqado.pos.core.domain.conMarcaDeCostos
import com.avoqado.pos.core.data.local.PreferencesDataStore
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiConstants
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.customerdisplay.CanonicalDeviceIdProvider
import com.avoqado.pos.customerdisplay.DisplayModeAction
import com.avoqado.pos.customerdisplay.DisplayModeAuthorityGate
import com.avoqado.pos.customerdisplay.DisplayModePrefs
import com.avoqado.pos.customerdisplay.DisplayModeRequestJournal
import com.avoqado.pos.customerdisplay.DisplayModeRequestStore
import com.avoqado.pos.customerdisplay.reconcileDisplayMode
import com.avoqado.pos.printing.receiptlayout.ReceiptFiscalEmisor
import com.avoqado.pos.printing.receiptlayout.ReceiptLegacyFiscal
import com.avoqado.pos.printing.receiptlayout.ReceiptText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Dónde pinta el POS el panel de promociones. Espejo EXACTO del enum
 * `PromotionPanelMode` del server (`schema.prisma`) y de iOS — un nombre que no
 * coincida falla en silencio.
 *
 * 🔴 `HIDDEN` es preferencia de LAYOUT del propio local (la eligió el dueño en
 * el dashboard y la puede revertir ahí), no un candado de plan. Por eso ésta sí
 * puede ocultar el panel sin explicar nada: el que lo apagó sabe dónde
 * prenderlo. El candado de TIER es otra cosa y siempre se ve (ver
 * `PromotionsPanel`).
 */
@Serializable
enum class PanelMode { HIDDEN, TAB, SIDE_PANEL }

/**
 * Ajuste de VENUE (no de terminal) que dice dónde va el panel de promociones en
 * cada una de las dos pantallas. Viaja en su propio objeto `promotions` del
 * payload de settings, al lado de `plan` — NO dentro de `settings`, que es por
 * terminal (ver `tpvSettings.mobile.controller.ts:147-150`).
 *
 * Defaults = los del server. Campo ausente (server viejo) ⇒ estos mismos
 * valores, nunca un crash.
 */
@Serializable
data class PromotionsPanelSettings(
    val panelCashier: PanelMode = PanelMode.TAB,
    val panelCustomer: PanelMode = PanelMode.SIDE_PANEL,
)

/**
 * Encabezado del ticket impreso (logo + identidad fiscal, estilo SoftRestaurant).
 * Espejo del bloque `receiptInfo` del payload de settings (founder, 2026-09-01).
 * Todo opcional: server viejo (campo ausente) o venue sin emisor fiscal ⇒ el
 * ticket sale como siempre.
 */
@Serializable
data class ReceiptInfo(
    val name: String? = null,
    val logoUrl: String? = null,
    val phone: String? = null,
    val address: String? = null,
    val city: String? = null,
    val state: String? = null,
    val zipCode: String? = null,
    val legalName: String? = null,
    val rfc: String? = null,
    val lugarExpedicion: String? = null,
    /** hz:41d22374:D3: régimen del emisor principal, «<clave> <nombre>»; null sin datos fiscales o con un SERVIDOR viejo. */
    val regimenFiscal: String? = null,
    /** Todos los emisores del venue con sus merchants: el ticket elige el de la cuenta que cobró. */
    val fiscalEmisors: List<ReceiptFiscalEmisor>? = null,
    val principalEmisorId: String? = null,
    /** Columnas legacy de Venue: la tercera fuente del RFC (spec § 5.6). */
    val legacy: ReceiptLegacyFiscal? = null,
) {
    /**
     * "Nápoles 47, Cuauhtémoc, Ciudad de México, CP 06600" — una línea; la
     * impresora la parte sola.
     *
     * 🔴 NO repite lo que la dirección ya dice. Medido en papel el 2026-09-01:
     * el `address` de un venue real ya venía completo —"Monte Himalaya 408,
     * Lomas de Chapultepec, Miguel Hidalgo, 11000 Ciudad de México, CDMX,
     * México"— y pegarle ciudad, estado y CP encima producía
     * "…México, Ciudad de México, Ciudad de México, CP 11000": tres renglones
     * de rollo desperdiciados diciendo lo mismo. La regla vive UNA vez, en el
     * intérprete (`ReceiptText.addressLine`), para que papel y pantalla no puedan divergir.
     */
    val addressLine: String?
        get() = ReceiptText.addressLine(address, city, state, zipCode)
}

/**
 * La receta del ticket tal como la manda el servidor (spec § 7.3). `blocks` se guarda CRUDO: el
 * parser tolerante decide al imprimir qué entiende esta versión de la app.
 */
@Serializable
data class ReceiptLayoutPayload(
    val schemaVersion: Int = 1,
    val revision: Int = 0,
    val blocks: JsonElement? = null,
)

/** Encabezado y receta del ticket de UNA sucursal, guardados JUNTOS: se escriben y se leen en pareja. */
@Serializable
data class ReceiptTicketCache(
    val info: ReceiptInfo? = null,
    val layout: ReceiptLayoutPayload? = null,
)

@Serializable
data class TpvSettings(
    val showReviewScreen: Boolean = true,
    val showTipScreen: Boolean = true,
    val showReceiptScreen: Boolean = true,
    val defaultTipPercentage: Int? = null,
    val tipSuggestions: List<Int> = listOf(10, 15, 20),
    val requirePinLogin: Boolean = true,
    val showVerificationScreen: Boolean = false,
    val requireVerificationPhoto: Boolean = false,
    val requireVerificationBarcode: Boolean = false,
    val enableShifts: Boolean = true,
    val kioskModeEnabled: Boolean = false,
    val kioskDefaultMerchantId: String? = null,
    val showQuickPayment: Boolean = true,
    val showOrderManagement: Boolean = true,
    val includeTaxInTipBase: Boolean = false,
    /**
     * 🔴 El server NO lo manda aquí dentro: viaja como `data.promotions`, hermano
     * de `settings`. Se copia a este objeto en `refreshSettingsForVenue` porque
     * es lo que la pantalla de cobro ya lee (y así el cache del disco lo
     * conserva para el arranque sin red). Nunca se parsea de `data.settings`.
     */
    val promotions: PromotionsPanelSettings = PromotionsPanelSettings(),
) {
    companion object {
        val DEFAULT = TpvSettings()
    }
}

/**
 * Navigation capabilities for this physical terminal.
 *
 * Kept separate from venue-wide TPV settings because a cremería station,
 * the main checkout and a café terminal can share a venue while opening
 * different workspaces.
 */
@Serializable
data class TerminalNavigationSettings(
    val terminalId: String? = null,
    val defaultWorkspace: String = STANDARD_POS,
    val canIssueAreaTickets: Boolean = false,
    val canCheckoutAreaTickets: Boolean = false,
    val canDeliverAreaTickets: Boolean = false,
    val fulfillmentAreaId: String? = null,
    val customerDisplayInverted: Boolean = false,
    /** Ver `DeviceTerminalSettingsDto.configurableSettings`. */
    val configurableSettings: List<String> = emptyList(),
    /**
     * Cómo se llama este aparato en el panel («Avoqado Windows 10 (2)»). Sale de la lista `terminals` del MISMO
     * response, por el id exacto de `deviceTerminal`: nunca se adivina por modelo ni se toma el de otra terminal.
     * null = no se sabe (primera vez sin red, server viejo): la pantalla dice «esta computadora» / «este aparato».
     */
    val terminalName: String? = null,
    /** «Menú del aparato»: categorías/menús visibles en la cuadrícula. null (o vacío) = todo. Ausente en cache/server viejo = null. */
    val visibleCategoryIds: List<String>? = null,
    val visibleMenuIds: List<String>? = null,
) {
    companion object {
        const val STANDARD_POS = "STANDARD_POS"
        const val AREA_OPERATIONS = "AREA_OPERATIONS"
        val DEFAULT = TerminalNavigationSettings()
    }
}

/**
 * Qué pasó al intentar guardar un ajuste en la ficha de este aparato.
 *
 * 🔴 Existe en vez de un `Boolean` porque la UI tiene que poder DECIR qué pasó: «sin conexión» y
 * «no tienes permiso» exigen mensajes distintos, y un interruptor que se mueve solo porque el
 * guardado falló es una mentira en pantalla (`.claude/rules/todo-funciona-sin-red.md`).
 */
sealed interface AjusteGuardado {
    /** Guardado en el servidor y reflejado en la app. */
    data object Ok : AjusteGuardado

    /** No hubo red. El ajuste NO cambió: este carril es online-only a propósito. */
    data object SinConexion : AjusteGuardado

    /** El servidor rechazó por permisos (403). El servidor decide quién puede (`tpv-settings:update`). */
    data object SinPermiso : AjusteGuardado

    /** Nunca hemos sincronizado: no sabemos qué ficha es este aparato, así que no se escribe nada. */
    data object SinFicha : AjusteGuardado

    /** El servidor dijo no por otra razón (ajuste no soportado por el aparato, validación…). */
    data class Rechazado(val codigo: Int) : AjusteGuardado
}

@Singleton
class TpvSettingsRepository internal constructor(
    private val secureStorage: SecureStorage,
    private val client: OkHttpClient,
    private val preferencesDataStore: PreferencesDataStore,
    private val displayModePrefs: DisplayModePrefs,
    private val displayModeJournal: DisplayModeRequestJournal,
    private val deviceIdProvider: CanonicalDeviceIdProvider,
    private val displayModeAuthorityGate: DisplayModeAuthorityGate,
    private val receiptLogoCache: com.avoqado.pos.printing.data.ReceiptLogoCache? = null,
    /** D5 · B2b: al leer el plan con el piloto apagado, se borran las fotos de mesas de ESA sucursal. */
    private val fotosDeMesas: com.avoqado.pos.core.data.sync.FotosDeMesas? = null,
    /**
     * Encargo ec5b28 (founder «A», 21-nov): ¿hay una venta a medias? La MISMA señal que ya usa el cambio de papel desde el
     * aparato (`PapelDelAparatoGateViewModel.ventaAMediasAhora`). null (pruebas viejas) = nunca hay venta a medias.
     */
    private val activeCartState: com.avoqado.pos.pos.data.ActiveCartState? = null,
    /** Varias cajas (hz:de3ca3e4:D1): aquí se guarda `deviceTerminal.caja`. null en pruebas viejas = no se guarda nada. */
    private val cajaDelAparatoStore: com.avoqado.pos.cashdrawer.data.CajaDelAparatoStore? = null,
    /** Con qué permisos entra sin internet quien está en la pantalla (hz:e255fb63:D1). */
    private val memoria: com.avoqado.pos.timeclock.data.MemoriaDelChecador? = null,
) {
    @Inject
    constructor(
        secureStorage: SecureStorage,
        client: OkHttpClient,
        preferencesDataStore: PreferencesDataStore,
        displayModePrefs: DisplayModePrefs,
        displayModeJournal: DisplayModeRequestStore,
        syncOutboxProvider: Provider<SyncOutbox>,
        displayModeAuthorityGate: DisplayModeAuthorityGate,
        receiptLogoCache: com.avoqado.pos.printing.data.ReceiptLogoCache,
        fotosDeMesas: com.avoqado.pos.core.data.sync.FotosDeMesas,
        activeCartState: com.avoqado.pos.pos.data.ActiveCartState,
        cajaDelAparatoStore: com.avoqado.pos.cashdrawer.data.CajaDelAparatoStore,
        memoria: com.avoqado.pos.timeclock.data.MemoriaDelChecador,
    ) : this(
        secureStorage = secureStorage,
        client = client,
        preferencesDataStore = preferencesDataStore,
        displayModePrefs = displayModePrefs,
        displayModeJournal = displayModeJournal,
        deviceIdProvider = CanonicalDeviceIdProvider { syncOutboxProvider.get().deviceId },
        displayModeAuthorityGate = displayModeAuthorityGate,
        receiptLogoCache = receiptLogoCache,
        fotosDeMesas = fotosDeMesas,
        activeCartState = activeCartState,
        cajaDelAparatoStore = cajaDelAparatoStore,
        memoria = memoria,
    )

    // `coerceInputValues`: un server NUEVO con un modo de panel que esta versión
    // de la app todavía no conoce cae al default del campo en vez de reventar el
    // parseo COMPLETO de settings. Fail-open: un valor desconocido no puede
    // dejar al local sin su configuración de terminal.
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val _settings = MutableStateFlow(TpvSettings.DEFAULT)
    val settings: StateFlow<TpvSettings> = _settings.asStateFlow()

    private val _terminalNavigation = MutableStateFlow(TerminalNavigationSettings.DEFAULT)
    val terminalNavigation: StateFlow<TerminalNavigationSettings> = _terminalNavigation.asStateFlow()

    /** Sube cada vez que un refresco del filtro (suave o carga completa) aplica bien, aunque el valor no cambie: las mesas
     *  con un menú elegido recargan `/menus` con él (cambian las categorías de SU menú sin cambiar la unión del aparato). */
    private val _generacionDelFiltro = MutableStateFlow(0L)
    val generacionDelFiltro: StateFlow<Long> = _generacionDelFiltro.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val receiptRequests = AtomicLong(0)
    private val receiptTicketMutex = Mutex()

    /**
     * Por sucursal y SÓLO en memoria (tras reiniciar el proceso, la primera respuesta manda): el número de
     * la petición más nueva que escribió cada campo, y el de la respuesta BUENA más nueva, traiga o no
     * campos del ticket.
     */
    private val receiptInfoSeq = mutableMapOf<String, Long>()
    private val receiptLayoutSeq = mutableMapOf<String, Long>()
    private val receiptOkSeq = mutableMapOf<String, Long>()

    /**
     * El ticket de [venueId]: la pareja guardada en el DISCO de esa sucursal, leída bajo el mismo candado
     * que la escribe. El que imprime lo pide con la sucursal activa; no depende de que en este proceso ya
     * haya corrido un refresh. Si el almacenamiento no se puede leer, sale con la canónica y lo que ya trae
     * la venta: un disco que falla no puede impedir imprimir.
     */
    suspend fun receiptTicketFor(venueId: String): ReceiptTicketCache = receiptTicketMutex.withLock {
        readReceiptTicket(venueId) ?: ReceiptTicketCache().also {
            Log.w("📦", "Ticket de $venueId sin datos guardados legibles: sale la canónica")
        }
    }

    /** null = el almacenamiento FALLÓ al leer (distinto de «no hay nada guardado»). */
    private suspend fun readReceiptTicket(venueId: String): ReceiptTicketCache? {
        val ticket = readStoredString(receiptTicketKey(venueId)) ?: return null
        val legacy = readStoredString(receiptInfoKey(venueId)) ?: return null
        return ticketFrom(mapOf(receiptTicketKey(venueId) to ticket.value, receiptInfoKey(venueId) to legacy.value), venueId)
    }

    /** Un valor leído del disco; `readStoredString` devuelve null si la LECTURA falló. */
    private class StoredString(val value: String?)

    private suspend fun readStoredString(key: String): StoredString? = try {
        StoredString(preferencesDataStore.getString(key).first())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("📦", "No se pudo leer $key: ${e.message}")
        null
    }

    /**
     * La pareja a partir de lo leído. La llave nueva manda (aunque traiga los dos campos vacíos: así una
     * negación no resucita lo viejo); si no está o es ilegible, el encabezado de la llave de la versión
     * anterior — el aparato recién actualizado no pierde su RFC en el primer ticket sin red.
     */
    private fun ticketFrom(values: Map<String, String?>, venueId: String): ReceiptTicketCache {
        values[receiptTicketKey(venueId)]?.let { cached ->
            runCatching { json.decodeFromString<ReceiptTicketCache>(cached) }
                .onFailure { Log.w("📦", "Ticket guardado ilegible: ${it.message}") }
                .getOrNull()
                ?.let { return it }
        }
        val legacyInfo = values[receiptInfoKey(venueId)]?.let { cached ->
            runCatching { json.decodeFromString<ReceiptInfo>(cached) }.getOrNull()
        }
        return ReceiptTicketCache(info = legacyInfo)
    }

    /**
     * UNA transacción de DataStore: parte de lo que HAY en el disco —si no se puede leer, DataStore lanza y
     * no se escribe nada—, aplica [change], guarda la pareja y retira la llave anterior. Devuelve si escribió.
     */
    private suspend fun writeReceiptTicket(venueId: String, change: (ReceiptTicketCache) -> ReceiptTicketCache): Boolean = try {
        preferencesDataStore.updateStrings(listOf(receiptTicketKey(venueId), receiptInfoKey(venueId))) { current ->
            val next = change(ticketFrom(current, venueId))
            mapOf(
                receiptTicketKey(venueId) to json.encodeToString(ReceiptTicketCache.serializer(), next),
                receiptInfoKey(venueId) to null,
            )
        }
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("📦", "No se pudo escribir el ticket de $venueId: ${e.message}")
        false
    }

    /**
     * Aplica lo que trajo UNA respuesta BUENA de [venueId], campo por campo: se escribe sólo lo que vino y
     * sólo si ninguna petición más nueva de esa sucursal ya escribió ese campo. Una respuesta sin nada no
     * escribe nada, pero sí cuenta como respuesta buena (una negación más vieja ya no aplica). Devuelve `true`
     * si el ENCABEZADO se aplicó (así el logo no se baja de una respuesta descartada).
     */
    private suspend fun applyReceiptResponse(venueId: String, seq: Long, info: ReceiptInfo?, layout: ReceiptLayoutPayload?): Boolean =
        receiptTicketMutex.withLock {
            receiptOkSeq[venueId] = maxOf(receiptOkSeq[venueId] ?: 0L, seq)
            val applyInfo = info != null && seq > (receiptInfoSeq[venueId] ?: 0L)
            val applyLayout = layout != null && seq > (receiptLayoutSeq[venueId] ?: 0L)
            if (!applyInfo && !applyLayout) return@withLock false
            val written = writeReceiptTicket(venueId) { stored ->
                ReceiptTicketCache(
                    info = if (applyInfo) info else stored.info,
                    layout = if (applyLayout) layout else stored.layout,
                )
            }
            if (written && applyInfo) receiptInfoSeq[venueId] = seq
            if (written && applyLayout) receiptLayoutSeq[venueId] = seq
            written && applyInfo
        }

    /**
     * Una negación real del servidor (403 y compañía) vacía el ticket de [venueId] — pero SÓLO si es más
     * nueva que toda respuesta buena de esa sucursal: si una petición posterior ya contestó bien, el aparato
     * sí tiene acceso y esta negación es información vencida. Cuando aplica, vacía los dos campos (no hay
     * nada que preservar: ninguna respuesta buena es más nueva) y ninguna respuesta más vieja puede volver a
     * escribirlos.
     */
    private suspend fun invalidateReceiptTicket(venueId: String, seq: Long) {
        receiptTicketMutex.withLock {
            if (seq < (receiptOkSeq[venueId] ?: 0L)) return@withLock
            receiptInfoSeq[venueId] = maxOf(receiptInfoSeq[venueId] ?: 0L, seq)
            receiptLayoutSeq[venueId] = maxOf(receiptLayoutSeq[venueId] ?: 0L, seq)
            // Si el disco falla aquí, lo guardado queda como estaba hasta la siguiente negación con red
            // (declarado en D18, igual que el resto de settings de `clearPersistedSettings`).
            writeReceiptTicket(venueId) { ReceiptTicketCache() }
        }
    }

    // Para la descarga del logo en segundo plano: no puede alargar el refresh
    // de settings (que la selección de venue espera) ni tumbar nada si falla.
    private val logoScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
    )

    private val _managerPinOverrideEnabled = MutableStateFlow(secureStorage.managerPinOverrideEnabled)

    /**
     * ¿El local activó el PIN de autorización de gerente? Decide si una acción
     * sin permiso se ve con candado o se esconde como hoy.
     */
    val managerPinOverrideEnabled: StateFlow<Boolean> = _managerPinOverrideEnabled.asStateFlow()

    private val _motivosDeDescuento = MutableStateFlow(
        com.avoqado.pos.pos.domain.MotivosDeDescuento(secureStorage.discountReasonRequired, secureStorage.discountReasons),
    )

    /** Motivo obligatorio en los descuentos (encargo f998c8): el switch y la lista del negocio, también sin red (guardados). */
    val motivosDeDescuento: StateFlow<com.avoqado.pos.pos.domain.MotivosDeDescuento> = _motivosDeDescuento.asStateFlow()

    /** hz:d3f49dab:D1: llegaron ajustes de la sucursal y ya están guardados: «Calendario» o el plan que lo incluye pudieron cambiar. Lo pone `AppState`. */
    @Volatile var alGuardarLosAjustes: (() -> Unit)? = null

    /**
     * «Activar reservas» en esta caja ya quedó en el SERVIDOR (hz:d3f49dab:D1). Vence los ajustes que venían en camino y olvida la huella:
     * si el dueño lo apaga en ese momento, la huella vuelve a ser la de antes y la caja creería que ya la tiene. `false` = ya es otra
     * sucursal: no se toca nada.
     */
    fun calendarioActivado(venueId: String): Boolean {
        synchronized(ticketLock) {
            if (secureStorage.venueId != venueId) return false
            refreshTicket.incrementAndGet()
            _isLoading.value = false
            secureStorage.guardarCalendario(venueId, true)
            appliedFingerprints.remove(venueId)
        }
        alGuardarLosAjustes?.invoke()
        return true
    }

    private val _exchangesEnabled = MutableStateFlow(secureStorage.exchangesEnabled)
    val exchangesEnabled: StateFlow<Boolean> = _exchangesEnabled.asStateFlow()

    /** «Sólo saldo a favor» de la sucursal; viaja en la misma fila que el «Cambio» (spec 2026-10-30 §5.1). */
    private val _storeCreditOnly = MutableStateFlow(secureStorage.storeCreditOnly)
    val storeCreditOnly: StateFlow<Boolean> = _storeCreditOnly.asStateFlow()

    /**
     * Redondeo de efectivo del negocio (venta exacta, ajuste de caja). Viaja en la misma fila que el PIN de gerente y se guarda
     * para cobrar sin red. `null` = el servidor no lo mandó (servidor viejo) o la sucursal se soltó ⇒ no se redondea. Codex POS r4 #3:
     * al arrancar se lee SÓLO la llave de la sucursal activa; sin ella, no se redondea.
     */
    private val _cashRoundingMode = MutableStateFlow(
        secureStorage.venueId?.let { com.avoqado.pos.payment.domain.modoDeRedondeoDe(secureStorage.modoDeRedondeoDeLaSucursal(it)) },
    )
    val cashRoundingMode: StateFlow<com.avoqado.pos.payment.domain.ModoDeRedondeo?> = _cashRoundingMode.asStateFlow()

    /** El SERVIDOR sabe dar saldo a favor (tiene las llaves). Apagado o servidor anterior: la opción sale en gris. */
    private val _storeCreditAvailable = MutableStateFlow(secureStorage.storeCreditAvailable)
    val storeCreditAvailable: StateFlow<Boolean?> = _storeCreditAvailable.asStateFlow()

    /**
     * Bloqueo de pantalla con PIN (hz:5e806e4b): el ajuste de ESTE aparato (`Terminal.screenLockEnabled/Minutes`). Se guarda por
     * sucursal para armar el candado sin red; llega por la huella de ajustes (~15 s) y lo cambia [guardarBloqueoDePantalla].
     */
    private val _bloqueoDePantalla = MutableStateFlow(
        secureStorage.venueId?.let { leerBloqueoDePantalla(it) } ?: com.avoqado.pos.bloqueo.AjusteDelBloqueo(),
    )
    val bloqueoDePantalla: StateFlow<com.avoqado.pos.bloqueo.AjusteDelBloqueo> = _bloqueoDePantalla.asStateFlow()

    private fun leerBloqueoDePantalla(venueId: String): com.avoqado.pos.bloqueo.AjusteDelBloqueo =
        runCatching {
            json.decodeFromString(com.avoqado.pos.bloqueo.AjusteDelBloqueo.serializer(), secureStorage.bloqueoDePantallaJson(venueId)!!)
        }.getOrNull() ?: com.avoqado.pos.bloqueo.AjusteDelBloqueo()

    private fun guardarBloqueoEnDisco(venueId: String, ajuste: com.avoqado.pos.bloqueo.AjusteDelBloqueo) {
        runCatching { secureStorage.guardarBloqueoDePantallaJson(venueId, json.encodeToString(com.avoqado.pos.bloqueo.AjusteDelBloqueo.serializer(), ajuste)) }
    }

    /** La sucursal cuyos ajustes hay en memoria. `@Volatile`: el poll refresca desde otro hilo (Task 4.1). */
    @Volatile private var loadedVenueId: String? = null

    /**
     * 🔴 BOLETO POR PETICIÓN (Task 4.1). Cada [refreshSettingsForVenue] toma el suyo al entrar y sólo escribe mientras siga
     * siendo el último Y la sesión siga en su sucursal. Lo suben también [clearCache] (logout, cambio de sucursal), la rama
     * sin sucursal de [refreshSettings] y un PATCH confirmado de [guardarPantallasDelCobro]: todo lo que volaba antes queda
     * vencido. Así ninguna respuesta de otra sesión, de otra sucursal o más vieja que la vigente pisa lo que lee el cobro
     * (en iOS esta familia costó tres rondas de Codex: `docs/audit/2026-10-18-pantalla-cliente-f2/codex-bloque-5-r3.md`).
     *
     * Las escrituras en memoria se comprueban y se hacen bajo [ticketLock] (el poll refresca desde otro hilo): ningún boleto
     * puede subir entre la comprobación y la escritura. Las de disco suspenden y no caben en el candado: se comprueban justo
     * antes y van a la llave de SU sucursal. El ticket impreso no usa este boleto: trae el suyo por sucursal ([receiptRequests]).
     */
    private val refreshTicket = AtomicLong(0)
    private val ticketLock = Any()

    /** La huella de ajustes de la última respuesta aplicada sin componentes fallidos, por sucursal y SÓLO en memoria. */
    private val appliedFingerprints = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val fingerprintRefresh = Mutex()

    /**
     * «Menú del aparato» D2: el refresco SUAVE del filtro convive con el completo sin pisarlo. [completoGen] sube al empezar
     * y al terminar cada [refreshSettingsForVenue]; [completosEnCurso] cuenta los que vuelan. Siempre bajo [ticketLock].
     */
    private var completoGen = 0L
    private var completosEnCurso = 0
    private val filtroRefresh = Mutex()

    fun getCurrentSettings(): TpvSettings = _settings.value

    /**
     * El poll anunció [fingerprint] como la huella de ajustes de [venueId]: si no es la de la última respuesta aplicada
     * completa, se refresca. Sólo en memoria (el arranque ya refresca). Con un refresco por huella en vuelo no se lanza otro:
     * el que vuela trae su propia huella y, si ya quedó vieja, el siguiente poll lo vuelve a pedir.
     * Sin red el refresco falla y se conserva el caché, como cualquier refresco; lo dispara el poll, nunca un cobro.
     */
    suspend fun refreshIfFingerprintChanged(venueId: String, fingerprint: String) {
        if (appliedFingerprints[venueId] == fingerprint) return
        if (!fingerprintRefresh.tryLock()) return
        try {
            refreshSettingsForVenue(venueId)
        } finally {
            fingerprintRefresh.unlock()
        }
    }

    suspend fun refreshSettings() {
        val venueId = secureStorage.venueId
        if (venueId != null) {
            refreshSettingsForVenue(venueId)
        } else {
            Log.d("📦", "No venue ID available, using defaults")
            synchronized(ticketLock) {
                refreshTicket.incrementAndGet()
                _settings.value = TpvSettings.DEFAULT
                _terminalNavigation.value = TerminalNavigationSettings.DEFAULT
                _isLoading.value = false
            }
        }
    }

    /**
     * hz:fa9f0001:D3: el cambio de sucursal pinta los ajustes guardados de [venueId] antes de ir a la red (la red va por detrás y,
     * con la sucursal ya cargada, sólo la refresca). No toma boleto: si ya salió un refresco más nuevo, no lo pisa.
     */
    suspend fun hidratarDelDisco(venueId: String) {
        if (secureStorage.venueId != venueId || loadedVenueId == venueId) return
        val sello = secureStorage.generacion // dirección A: la identidad del cambio, no sólo la sucursal
        val boleto = refreshTicket.get()
        try {
            seleccionarDelDisco(venueId, loadIncludeTaxInTipBaseOverride(venueId)) { write ->
                synchronized(ticketLock) {
                    (boleto == refreshTicket.get() && secureStorage.generacion == sello && secureStorage.venueId == venueId && loadedVenueId != venueId)
                        .also { if (it) write() }
                }
            }
        } catch (e: Exception) {
            Log.e("📦", "❌ No se pudieron leer los ajustes guardados de $venueId: ${e.message}")
        }
    }

    /**
     * El disco se lee ANTES de seleccionar, y selección e hidratación son UNA escritura: una petición vencida a medio leer no puede
     * dejar la sucursal marcada como cargada y en fábrica (la siguiente se saltaría la hidratación y, sin red, el cobro saldría con
     * DEFAULT; lección iOS #2). `false` = ya no era la vigente y no se escribió nada.
     */
    private suspend fun seleccionarDelDisco(venueId: String, localIncludeTaxOverride: Boolean?, siSigue: (() -> Unit) -> Boolean): Boolean {
        val (cachedSettings, cachedNavigation) = readLastKnownSettings(venueId)
        // Varias cajas: la caja guardada de esta sucursal, en memoria antes de que el cajón o un cobro la pidan.
        cajaDelAparatoStore?.cargar(venueId)
        // Codex POS r2 #3 y r4 #3: el modo de redondeo de ESTA sucursal, de su única llave (volver a ella sin red no lo apaga;
        // sin llave propia no se redondea, nunca se hereda el de otra).
        val cachedRounding = secureStorage.modoDeRedondeoDeLaSucursal(venueId)
        val cachedBloqueo = leerBloqueoDePantalla(venueId)
        return siSigue {
            loadedVenueId = venueId
            _bloqueoDePantalla.value = cachedBloqueo
            _settings.value = applyIncludeTaxOverride(cachedSettings ?: TpvSettings.DEFAULT, localIncludeTaxOverride)
            _terminalNavigation.value = cachedNavigation ?: TerminalNavigationSettings.DEFAULT
            _cashRoundingMode.value = com.avoqado.pos.payment.domain.modoDeRedondeoDe(cachedRounding)
        }
    }

    suspend fun refreshSettingsForVenue(venueId: String) {
        // Un poll que salió con la sesión anterior no toma boleto: vencería el refresco de la sucursal vigente.
        if (secureStorage.venueId != venueId) return
        val mine = synchronized(ticketLock) {
            _isLoading.value = true
            completoGen++
            completosEnCurso++
            refreshTicket.incrementAndGet()
        }
        fun stillCurrent() = mine == refreshTicket.get() && secureStorage.venueId == venueId
        fun whileCurrent(write: () -> Unit): Boolean = synchronized(ticketLock) { stillCurrent().also { if (it) write() } }

        // El número de ESTA petición: el ticket sólo acepta de ella lo que ninguna más nueva ya escribió.
        val receiptSeq = receiptRequests.incrementAndGet()
        // Varias cajas (I2 de la revisión de la Task 15): cuántas respuestas del sondeo había al SALIR la petición. Si llega otra
        // mientras viaja, la caja de esta respuesta ya es vieja y no la pisa.
        val respuestasDelSondeoAlPedir = cajaDelAparatoStore?.generacion(venueId)
        Log.d("📦", "Fetching settings for venue: $venueId")

        try {
            val localIncludeTaxOverride = loadIncludeTaxInTipBaseOverride(venueId)

            if (loadedVenueId != venueId && !seleccionarDelDisco(venueId, localIncludeTaxOverride, ::whileCurrent)) return

            // D4: el sello de quien manda la petición; si entra otra persona mientras viaja, su lista no se toca.
            val sello = secureStorage.generacion
            val token = secureStorage.accessToken
            if (token == null) {
                whileCurrent { _terminalNavigation.value = TerminalNavigationSettings.DEFAULT }
                return
            }
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/settings")
                .header("Authorization", "Bearer $token")
                .build()

            val response = withContext(Dispatchers.IO) {
                client.newCall(request).execute()
            }
            if (!response.isSuccessful) {
                Log.e("📦", "❌ Failed to fetch settings: ${response.code}")
                // 408 (timeout) y 429 (límite de peticiones) son de la RED, no del permiso: borrar
                // lo guardado ahí deja al siguiente arranque sin red sin receta y sin RFC. Y un 401 es de la SESIÓN, no del permiso
                // de la sucursal (hz:5e806e4b:D7, B′): la de quien salió en un «Cambiar usuario» o una que el autenticador ya cerró.
                // Nunca borra lo guardado ni pone fábrica; cerrar la sesión, si toca, lo decide sólo el autenticador.
                if (response.code in 400..499 && response.code != 401 && response.code != 408 && response.code != 429) {
                    // Una negación VIEJA (otra petición ya contestó después) no borra lo bueno ni pone fábrica.
                    val denied = whileCurrent {
                        _settings.value = applyIncludeTaxOverride(TpvSettings.DEFAULT, localIncludeTaxOverride)
                        // ec5b28: con venta a medias la navegación espera (la huella ya queda sin aplicar: el sondeo reintenta).
                        _terminalNavigation.value = conservarLaLlaveConVentaAMedias(TerminalNavigationSettings.DEFAULT)
                        appliedFingerprints.remove(venueId)
                    }
                    if (denied) clearPersistedSettings(venueId)
                    invalidateReceiptTicket(venueId, receiptSeq) // con su propio boleto por sucursal
                }
                return
            }

            val body = response.body?.string() ?: return
            val result = json.decodeFromString<VenueSettingsResponse>(body)
            // `"failed"` = «no pude leerlo, conserva lo que tenías» (spec §5.7.4). Sin el bloque (servidor viejo): como hoy.
            val status = result.data?.componentsStatus
            val panelFailed = status?.promotionsPanel == ComponentsStatusDto.FAILED

            // Encabezado y receta del ticket: SÓLO en el camino exitoso y sólo lo que vino. Un campo ausente (el servidor no
            // pudo resolverlo) conserva lo guardado; con `receipt` fallido no se escribe nada (puede traer media pareja), pero
            // la respuesta sigue contando como prueba de acceso frente a un 403 más viejo. Va antes de la guarda del boleto
            // porque trae el suyo por sucursal: lo de A se guarda en A aunque la sesión ya esté en B.
            val receiptFailed = status?.receipt == ComponentsStatusDto.FAILED
            val receiptInfo = result.data?.receiptInfo?.takeUnless { receiptFailed }
            val infoApplied = applyReceiptResponse(
                venueId,
                receiptSeq,
                receiptInfo,
                result.data?.receiptLayout?.takeUnless { receiptFailed },
            )
            // El logo se baja aparte y en segundo plano, y sólo si este encabezado es el vigente.
            if (infoApplied && receiptInfo != null) {
                receiptLogoCache?.let { cache -> logoScope.launch { cache.refresh(venueId, receiptInfo.logoUrl) } }
            }

            // Un 200 degradado (`success:false` o sin `data`) no trae el perfil del aparato: conserva lo que había, en memoria y
            // en disco. (`deviceTerminal` ausente CON data sí es legítimo: terminal desactivada.)
            if (!result.success || result.data == null) return

            // Varias cajas (hz:de3ca3e4:D1): la caja de ESTE aparato. Sin el campo (SERVIDOR viejo o aparato sin varias cajas) no se
            // toca nada y el aparato sigue en la principal, como hoy.
            result.data.deviceTerminal?.caja?.let { c ->
                cajaDelAparatoStore?.deAjustes(
                    venueId, c.id, c.nombre, c.ninguna, generacionAlPedir = respuestasDelSondeoAlPedir, efectiva = c.efectiva,
                )
            }

            // La lista vigente de permisos (r3 #4): sin el campo (servidor viejo) no se toca nada. Bajo el boleto (H4): una respuesta
            // más vieja que la vigente no repone un permiso que la nueva ya quitó; el sello y la sucursal los mira SecureStorage.
            result.data.permisosDeLaSesion?.conMarcaDeCostos(result.data.costosOcultos)?.let { lista ->
                var deQuien: String? = null
                whileCurrent {
                    val cambio = secureStorage.venuePermissions.toSet() != lista.toSet()
                    val quien = secureStorage.userId
                    if (secureStorage.guardarPermisosDeLaSesionSi(sello, venueId, lista) && cambio) deQuien = quien
                }
                // Si no, al volver a entrar con su PIN sin internet recuperaría lo que le acaban de quitar (Codex ANDROID r1 #1).
                deQuien?.let { withContext(Dispatchers.IO) { memoria?.ponerPermisosAlDia(venueId, it, lista) } }
            }

            // El nombre del puesto (hz:2d212ea6:D3): una caja que nunca cierra sesión también lo pone al día. Mismo boleto, sello y sucursal.
            result.data.puestoDeLaSesion?.let { p -> whileCurrent { secureStorage.guardarNombreDelPuestoSi(sello, venueId, p.role, p.nombre) } }

            // Bloqueo de pantalla (hz:5e806e4b): la versión del PIN y si tiene PIN son de la SESIÓN que pidió (el sello, como la lista
            // de permisos): una respuesta de otra sesión no toca el verificador. Omitidos (el SERVIDOR no pudo leerlos) = se conserva.
            if (result.data.sessionPinVersion != null || result.data.sessionHasPin != null) {
                whileCurrent { secureStorage.guardarPinDeLaSesionSi(sello, result.data.sessionPinVersion?.content, result.data.sessionHasPin) }
            }
            result.data.bloqueoDelAparato()?.let { bloqueo ->
                if (whileCurrent { _bloqueoDePantalla.value = bloqueo }) guardarBloqueoEnDisco(venueId, bloqueo)
            }

            val terminalNavigation = result.data.toTerminalNavigationSettings()
            // ec5b28 (founder «A», 21-nov): con venta a medias, lo que entra en la llave de la navegación se queda como estaba
            // (rehacerla borra el carrito y cierra el cobro) y la huella queda SIN aplicar, abajo: el sondeo reintenta cada
            // 15–20 s y el cambio entra solo en cuanto el carrito quede vacío. Sin venta a medias, igual que siempre.
            var navegacionEnEspera = false
            var navegacionAplicada = terminalNavigation
            if (!whileCurrent {
                    navegacionAplicada = conservarLaLlaveConVentaAMedias(terminalNavigation)
                    navegacionEnEspera = navegacionAplicada != terminalNavigation
                    _terminalNavigation.value = navegacionAplicada
                    _generacionDelFiltro.update { it + 1 }
                }
            ) return
            persistTerminalNavigation(venueId, navegacionAplicada)
            if (!stillCurrent()) return

            // Un journal legible O ilegible es una barrera: el settings legacy
            // no adopta ni empuja mientras la intención tipada puede estar
            // cruzando journal → preferencia → mudanza física → ACK.
            displayModeAuthorityGate.withAuthority {
                // El candado pudo esperar (y el empuje es HTTP): una respuesta vencida no adopta ni empuja.
                if (!stillCurrent()) return@withAuthority
                val hasRemoteDisplayBarrier = runCatching {
                    displayModeJournal.hasInFlight(venueId, deviceIdProvider.currentDeviceId())
                }.getOrDefault(true)
                if (!hasRemoteDisplayBarrier) {
                    val generation = displayModePrefs.generation.value
                    when (
                        val action = reconcileDisplayMode(
                            local = displayModePrefs.inverted.value,
                            dirty = displayModePrefs.dirty.value,
                            server = result.data?.deviceTerminal?.customerDisplayInverted,
                        )
                    ) {
                        is DisplayModeAction.Adopt -> displayModePrefs.adoptFromServer(action.value)
                        is DisplayModeAction.Push -> pushDisplayMode(
                            venueId = venueId,
                            terminalId = terminalNavigation.terminalId,
                            value = action.value,
                            generation = generation,
                        )
                        DisplayModeAction.Keep -> Unit
                    }
                }
            }

            var resolvedSettings = TpvSettings.DEFAULT
            var algoSinDisco = false // la huella no se da por recibida: el siguiente sondeo lo vuelve a escribir
            val applied = whileCurrent {
                // hz:d3f49dab:D1: fuera de `panelFailed`: si el SERVIDOR no lo pudo leer, el campo no viaja.
                // También se guarda si es igual: el de antes, del aparato, se borra al cerrar sesión.
                result.data?.calendarInPos?.let { if (!secureStorage.guardarCalendario(venueId, it)) algoSinDisco = true }
                // Missing/unsupported/stale responses preserve the last complete snapshot.
                if (status?.plan != ComponentsStatusDto.FAILED) secureStorage.storePlanSnapshot(venueId, result.data?.plan)
                // D5 · B2b: con el piloto apagado en el plan guardado, sus fotos de mesas se borran (mejor esfuerzo; nunca frena nada).
                runCatching { fotosDeMesas?.alLeerElPlan(venueId) }
                Log.d("📦", "Plan: tier=${result.data?.plan?.tier ?: "none"} exempt=${result.data?.plan?.exempt == true}")

                // PIN de autorización de gerente. Igual que el plan: SÓLO en el camino exitoso. El `catch` de red no lo
                // toca — un bache de WiFi no puede borrar lo bueno y dejar al piso sin la puerta del candado. Viaja en la
                // misma fila que el panel: si su lectura falló, el servidor manda `false` de relleno y se conserva el previo.
                if (!panelFailed) {
                    val overrideEnabled = result.data?.managerPinOverrideEnabled ?: false
                    _managerPinOverrideEnabled.value = overrideEnabled
                    secureStorage.managerPinOverrideEnabled = overrideEnabled
                    // f998c8: misma fila. Un servidor viejo no los manda ⇒ apagado y sin lista (lo de hoy: no se pide motivo).
                    val motivos = com.avoqado.pos.pos.domain.MotivosDeDescuento(
                        requerido = result.data?.discountReasonRequired ?: false,
                        lista = result.data?.discountReasons.orEmpty().map { it.trim() }.filter { it.isNotEmpty() },
                    )
                    _motivosDeDescuento.value = motivos
                    secureStorage.discountReasonRequired = motivos.requerido
                    secureStorage.discountReasons = motivos.lista
                    val exchangesEnabled = result.data?.exchangesEnabled ?: false
                    _exchangesEnabled.value = exchangesEnabled
                    secureStorage.exchangesEnabled = exchangesEnabled
                    val storeCreditOnly = result.data?.storeCreditOnly ?: false
                    _storeCreditOnly.value = storeCreditOnly
                    secureStorage.storeCreditOnly = storeCreditOnly
                    val storeCreditAvailable = result.data?.storeCreditAvailable
                    _storeCreditAvailable.value = storeCreditAvailable
                    secureStorage.storeCreditAvailable = storeCreditAvailable
                    val modoDeRedondeo = com.avoqado.pos.payment.domain.modoDeRedondeoDe(result.data?.cashRoundingMode)
                    // Codex POS r5 #1 y #2: con `commit()` en false, SharedPreferences YA tiene el valor nuevo en memoria; se publica
                    // igual para que pantalla y lectura de la sucursal coincidan en el proceso (cada cobro guarda su modo y el SERVIDOR
                    // valida contra ése). La huella queda sin aplicar (abajo): el siguiente sondeo lo vuelve a escribir.
                    if (!secureStorage.guardarModoDeRedondeo(venueId, modoDeRedondeo?.name)) {
                        algoSinDisco = true
                        Log.e("📦", "No se guardó en disco el redondeo de $venueId (${modoDeRedondeo?.name}); el sondeo reintenta")
                    }
                    _cashRoundingMode.value = modoDeRedondeo
                }

                // Panel de promociones: es de VENUE, así que aplica HAYA o NO una terminal activa. Fallido ⇒ el previo
                // (el servidor manda los defaults de relleno, que no son la verdad).
                val promotionsPanel = if (panelFailed) {
                    _settings.value.promotions
                } else {
                    result.data?.promotions ?: PromotionsPanelSettings()
                }
                if (result.data?.settings == null) Log.d("📦", "No active terminal, using defaults")
                resolvedSettings = applyIncludeTaxOverride(
                    base = (result.data?.settings ?: TpvSettings.DEFAULT).copy(promotions = promotionsPanel),
                    localOverride = localIncludeTaxOverride,
                )
                _settings.value = resolvedSettings

                // La huella sólo cuenta como aplicada si NINGÚN componente falló: si no, el siguiente poll reintenta.
                val fingerprint = result.data?.fingerprints?.settings
                if (fingerprint == null || status?.anyFailed == true || algunComponenteFallo(body) || navegacionEnEspera || algoSinDisco) {
                    appliedFingerprints.remove(venueId)
                } else {
                    appliedFingerprints[venueId] = fingerprint
                }
            }
            if (!applied) return
            alGuardarLosAjustes?.invoke()
            persistTpvSettings(venueId, resolvedSettings)
            Log.d("📦", "✅ Settings loaded (terminal: ${result.data?.activeTerminalId})")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(
                "📦",
                "⚠️ Settings sin servidor (${e.message}) — conservo la última configuración del local",
            )
        } finally {
            // El `finally` de una petición vencida no baja la bandera de la vigente.
            synchronized(ticketLock) {
                completoGen++
                completosEnCurso--
                if (mine == refreshTicket.get()) _isLoading.value = false
            }
        }
    }

    /**
     * Encargo ec5b28 (founder «A», 21-nov). Con venta a medias ([ActiveCartState.hasItems], la misma señal del cambio de papel
     * desde el aparato), lo que entra en la llave de la pantalla (`mainContentKey`: la terminal, `defaultWorkspace` y las tres
     * banderas de vales) se queda como está ahora:
     * - misma terminal: se conservan esas cinco y su área de vales (`fulfillmentAreaId` va con las banderas: un emisor no
     *   puede quedarse sin su área a media venta); lo demás (menú del aparato, nombre, pantalla del cliente…) entra;
     * - otra terminal o ninguna (desligada, 4xx): se conserva la navegación ENTERA; mezclar dos terminales no tiene sentido.
     * Sin venta a medias, [nueva] tal cual. Se llama bajo [ticketLock].
     */
    private fun conservarLaLlaveConVentaAMedias(nueva: TerminalNavigationSettings): TerminalNavigationSettings {
        if (activeCartState?.hasItems != true) return nueva
        val actual = _terminalNavigation.value
        val conservada = if (nueva.terminalId != actual.terminalId) {
            actual
        } else {
            nueva.copy(
                defaultWorkspace = actual.defaultWorkspace,
                canIssueAreaTickets = actual.canIssueAreaTickets,
                canCheckoutAreaTickets = actual.canCheckoutAreaTickets,
                canDeliverAreaTickets = actual.canDeliverAreaTickets,
                fulfillmentAreaId = actual.fulfillmentAreaId,
            )
        }
        if (conservada != nueva) Log.i("📦", "⏸️ Venta a medias: el cambio de papel o de terminal espera a que termine")
        return conservada
    }

    /**
     * D3 (Codex final #1): el servidor ya guardó el papel de ESTE aparato en los vales (la respuesta del PUT). Se aplica EN
     * EL MOMENTO, con la hoja todavía abierta y el carrito comprobado vacío: esperar otra consulta dejaba que la llave del
     * NavHost cambiara después, con una venta ya empezada, y la borrara. Un refresco completo que salió antes ya no puede
     * escribir encima el papel viejo: se le vence el boleto.
     */
    suspend fun aplicarPapelDeVales(
        venueId: String,
        terminalId: String,
        defaultWorkspace: String,
        canIssueAreaTickets: Boolean,
        canCheckoutAreaTickets: Boolean,
        canDeliverAreaTickets: Boolean,
        fulfillmentAreaId: String?,
    ) {
        val aplicado = synchronized(ticketLock) {
            val actual = _terminalNavigation.value
            if (secureStorage.venueId != venueId || loadedVenueId != venueId) return
            if (actual.terminalId != null && actual.terminalId != terminalId) return
            refreshTicket.incrementAndGet()
            _isLoading.value = false // el `finally` del refresco vencido ya no la baja
            actual.copy(
                terminalId = terminalId,
                defaultWorkspace = defaultWorkspace,
                canIssueAreaTickets = canIssueAreaTickets,
                canCheckoutAreaTickets = canCheckoutAreaTickets,
                canDeliverAreaTickets = canDeliverAreaTickets,
                fulfillmentAreaId = fulfillmentAreaId,
            ).also { _terminalNavigation.value = it }
        }
        persistTerminalNavigation(venueId, aplicado)
    }

    /**
     * Refresco SUAVE (cada 5 min, lo llama `RefrescoDelCatalogo`): pide `/settings` y cambia SÓLO `visibleCategoryIds` y
     * `visibleMenuIds`. Cualquier otra cosa (sin token, red, 4xx/5xx, cuerpo ilegible, `success:false`, sin `deviceTerminal`)
     * no toca nada: un `null`+`null` sólo limpia el filtro si viene DENTRO de un `deviceTerminal` legítimo. No corre junto a
     * un refresco completo y descarta su respuesta si uno empezó o terminó mientras volaba, o si cambió el negocio.
     */
    suspend fun refrescarFiltroDelAparato(venueId: String) {
        if (!filtroRefresh.tryLock()) return
        try {
            val token = secureStorage.accessToken ?: return
            val generacion = synchronized(ticketLock) {
                if (completosEnCurso > 0 || loadedVenueId != venueId || secureStorage.venueId != venueId) return
                completoGen
            }
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/settings")
                .header("Authorization", "Bearer $token")
                // Automático: un 403 no debe abrir el aviso global de permisos ni pedir PIN.
                .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.BACKGROUND_HEADER, "1")
                .build()
            val body = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { if (it.isSuccessful) it.body?.string() else null }
            } ?: return
            val result = json.decodeFromString<VenueSettingsResponse>(body)
            val data = result.data?.takeIf { result.success } ?: return
            val terminal = data.deviceTerminal
            // na5c51e4: el PIN de gerente también llega aquí, aunque no venga la terminal. Sólo si el servidor lo MANDÓ de verdad:
            // un servidor viejo que no trae el campo no lo apaga con el `false` de relleno, y si la lectura de esa fila falló
            // (`promotionsPanel: failed`) se conserva lo que había. El «Cambio» NO: va junto con «Sólo saldo a favor» y
            // aplicarlo solo dejaría reglas de devolución viejas (Codex r2 #5); ése sigue con el refresco completo.
            val fila = venueRowSiVino(body, data)
            val aplicado = synchronized(ticketLock) {
                if (completoGen != generacion || completosEnCurso > 0 || secureStorage.venueId != venueId || loadedVenueId != venueId) {
                    null
                } else {
                    // Sólo lo que se VE (Codex r4 #2): `clearCache` y este bloque comparten `ticketLock`, así que en memoria el PIN
                    // de otra sucursal no sobrevive al cambio; lo GUARDADO (una llave para todo el aparato) lo sigue escribiendo
                    // sólo el refresco completo, para que un proceso que muere a media mudanza no arranque B con el PIN de A.
                    fila.pin?.let { _managerPinOverrideEnabled.value = it }
                    terminal?.let {
                        _terminalNavigation.value.copy(
                            visibleCategoryIds = it.visibleCategoryIds,
                            visibleMenuIds = it.visibleMenuIds,
                        ).also { nav -> _terminalNavigation.value = nav; _generacionDelFiltro.update { g -> g + 1 } }
                    }
                }
            } ?: return
            // ponytail: el disco no cabe en el candado; si un completo arranca justo aquí, su propia escritura llega después.
            persistTerminalNavigation(venueId, aplicado)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("📦", "Filtro del aparato sin servidor (${e.message}) — conservo el último")
        } finally {
            filtroRefresh.unlock()
        }
    }

    /**
     * Empuja el modo de pantallas de ESTE equipo. Si falla no pasa nada malo:
     * la bandera `dirty` sigue puesta y se reintenta en el próximo refresh.
     */
    private suspend fun pushDisplayMode(
        venueId: String,
        terminalId: String?,
        value: Boolean,
        generation: Long,
    ) {
        val id = terminalId ?: return
        val token = secureStorage.accessToken ?: return
        runCatching {
            val request = Request.Builder()
                .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/terminals/$id/display-mode")
                .header("Authorization", "Bearer $token")
                .patch(
                    """{"customerDisplayInverted":$value}"""
                        .toRequestBody("application/json".toMediaType()),
                )
                .build()
            val response = withContext(Dispatchers.IO) { client.newCall(request).execute() }
            if (response.isSuccessful) {
                // Solo se marca sincronizado si el valor que acabamos de
                // empujar SIGUE siendo el vigente. Si el cajero tocó el
                // interruptor dos veces rápido antes de que esta respuesta
                // llegara, `markSynced()` aquí bajaría `dirty` sin que el
                // valor NUEVO haya llegado al server — y el siguiente refresh
                // lo revertiría.
                if (displayModePrefs.markSynced(generation, value)) {
                    Log.d("📦", "✅ Modo de pantallas sincronizado ($value)")
                } else {
                    Log.d(
                        "📦",
                        "↪️ El modo de pantallas cambió mientras se empujaba ($value) — no se marca sincronizado",
                    )
                }
            } else {
                Log.w("📦", "⚠️ El server rechazó el modo de pantallas: ${response.code}")
            }
        }.onFailure {
            Log.w("📦", "⚠️ Sin red para sincronizar el modo de pantallas — se reintenta después")
        }
    }

    suspend fun setIncludeTaxInTipBase(value: Boolean) {
        val venueId = secureStorage.venueId ?: GLOBAL_VENUE_KEY
        preferencesDataStore.setBoolean(includeTaxInTipBaseKey(venueId), value)
        _settings.update { it.copy(includeTaxInTipBase = value) }
    }

    /**
     * Guarda en la ficha de ESTE aparato un ajuste de las pantallas del cobro.
     *
     * Vive en el servidor, no en el aparato (decisión del founder, 2026-09-18): así sobrevive a
     * reinstalar la app y el dashboard ve lo mismo. El precio, declarado: **sin red no se puede
     * cambiar**, y el llamador tiene que decirlo — por eso esto devuelve `AjusteGuardado` y sólo
     * mueve el estado visible cuando el servidor confirmó.
     */
    suspend fun guardarPantallasDelCobro(
        showReviewScreen: Boolean? = null,
        showTipScreen: Boolean? = null,
        tipSuggestions: List<Int>? = null,
    ): AjusteGuardado {
        val venueId = secureStorage.venueId ?: return AjusteGuardado.SinFicha
        val terminalId = _terminalNavigation.value.terminalId ?: return AjusteGuardado.SinFicha
        val token = secureStorage.accessToken ?: return AjusteGuardado.SinPermiso

        val cambios = buildMap<String, String> {
            showReviewScreen?.let { put("showReviewScreen", it.toString()) }
            showTipScreen?.let { put("showTipScreen", it.toString()) }
            // El servidor valida el contenido (1 a 100, sin repetidos, máximo 6) y es la única
            // autoridad: repetir esas reglas aquí sólo crearía una segunda versión que se desfasa.
            tipSuggestions?.let { put("tipSuggestions", it.joinToString(",", "[", "]")) }
        }
        if (cambios.isEmpty()) return AjusteGuardado.Ok

        val cuerpo = cambios.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
        val request = Request.Builder()
            .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/terminals/$terminalId/settings")
            .header("Authorization", "Bearer $token")
            .patch(cuerpo.toRequestBody("application/json".toMediaType()))
            .build()

        val response = try {
            withContext(Dispatchers.IO) { client.newCall(request).execute() }
        } catch (error: IOException) {
            Log.w("📦", "Sin red al guardar las pantallas del cobro: ${error.message}")
            return AjusteGuardado.SinConexion
        }

        response.use {
            if (!it.isSuccessful) {
                Log.e("📦", "❌ El servidor rechazó el ajuste: ${it.code}")
                return if (it.code == 401 || it.code == 403) AjusteGuardado.SinPermiso else AjusteGuardado.Rechazado(it.code)
            }
        }

        // Sólo ahora: lo que se ve en pantalla es lo que el servidor ya guardó. El PATCH confirmado vence todo GET que
        // volaba (su respuesta puede ser de antes del cambio y lo revertiría); y si la sesión ya cambió de sucursal, la
        // memoria es de la otra: no se mezcla ni se guarda con la llave de ésta.
        var guardados: TpvSettings? = null
        synchronized(ticketLock) {
            // Sólo si la sesión sigue en esta sucursal: un PATCH de A que termina tras cambiar a B no vence el refresco de B.
            if (secureStorage.venueId == venueId) {
                refreshTicket.incrementAndGet()
                _isLoading.value = false
                guardados = _settings.updateAndGet { actuales ->
                    actuales.copy(
                        showReviewScreen = showReviewScreen ?: actuales.showReviewScreen,
                        showTipScreen = showTipScreen ?: actuales.showTipScreen,
                        tipSuggestions = tipSuggestions ?: actuales.tipSuggestions,
                    )
                }
                // Lo que hay en memoria ya no es la huella anterior: el siguiente poll con huella refresca.
                appliedFingerprints.remove(venueId)
            }
        }
        guardados?.let { persistTpvSettings(venueId, it) }
        return AjusteGuardado.Ok
    }

    /**
     * Bloqueo de pantalla con PIN (hz:5e806e4b): prende, apaga o cambia los minutos en la ficha de ESTE aparato. Sólo con red y sólo
     * OWNER/ADMIN/SUPERADMIN (lo decide el SERVIDOR). Devuelve null si quedó guardado; si no, lo que se le dice a la persona (un 403 con
     * su mensaje) y el interruptor se queda como estaba.
     */
    suspend fun guardarBloqueoDePantalla(prendido: Boolean? = null, minutos: Int? = null): String? {
        val venueId = secureStorage.venueId ?: return SIN_FICHA
        val terminalId = _terminalNavigation.value.terminalId ?: return SIN_FICHA
        val token = secureStorage.accessToken ?: return "Vuelve a iniciar sesión para continuar."
        val cuerpo = buildList {
            prendido?.let { add("\"screenLockEnabled\":$it") }
            minutos?.let { add("\"screenLockMinutes\":$it") }
        }.joinToString(",", "{", "}")
        val request = Request.Builder()
            .url("${ApiConstants.BASE_URL}/mobile/venues/$venueId/terminals/$terminalId/settings")
            .header("Authorization", "Bearer $token")
            // El 403 lo dice esta pantalla, con su mensaje: no el aviso global de permisos.
            .header(com.avoqado.pos.core.data.network.ForbiddenInterceptor.LOCAL_ERROR_HEADER, "1")
            .patch(cuerpo.toRequestBody("application/json".toMediaType()))
            .build()
        val response = try {
            withContext(Dispatchers.IO) { client.newCall(request).execute() }
        } catch (error: IOException) {
            Log.w("📦", "Sin red al guardar el bloqueo de pantalla: ${error.message}")
            return "Sin conexión: este ajuste se cambia con internet."
        }
        response.use {
            if (!it.isSuccessful) {
                val mensaje = runCatching {
                    org.json.JSONObject(it.body?.string().orEmpty()).optString("message").takeIf { m -> m.isNotBlank() }
                }.getOrNull()
                return when (it.code) {
                    403 -> mensaje ?: "Sólo un administrador o propietario puede cambiar el bloqueo de pantalla"
                    else -> mensaje ?: "No se pudo guardar (error ${it.code}). Intenta de nuevo."
                }
            }
        }
        var guardado: com.avoqado.pos.bloqueo.AjusteDelBloqueo? = null
        synchronized(ticketLock) {
            if (secureStorage.venueId == venueId) {
                refreshTicket.incrementAndGet()
                _isLoading.value = false
                guardado = _bloqueoDePantalla.updateAndGet { a ->
                    a.copy(prendido = prendido ?: a.prendido, minutos = minutos ?: a.minutos, soportado = true)
                }
                appliedFingerprints.remove(venueId)
            }
        }
        guardado?.let { guardarBloqueoEnDisco(venueId, it) }
        return null
    }

    fun clearCache() {
        synchronized(ticketLock) {
            // Vence todo refresco en vuelo: su respuesta es de la sesión que se está soltando.
            refreshTicket.incrementAndGet()
            _isLoading.value = false
            loadedVenueId = null
            appliedFingerprints.clear()
            _settings.value = TpvSettings.DEFAULT
            _terminalNavigation.value = TerminalNavigationSettings.DEFAULT
            // El del bloqueo de pantalla vuelve del disco de la sucursal que se cargue (hz:5e806e4b).
            _bloqueoDePantalla.value = com.avoqado.pos.bloqueo.AjusteDelBloqueo()
            // El switch es por venue: al soltar el cache no puede quedarse encendido el de la sucursal anterior. Tampoco
            // el GUARDADO, que es una sola llave para todo el aparato: la siguiente sucursal sin red lo heredaría.
            _managerPinOverrideEnabled.value = false
            secureStorage.managerPinOverrideEnabled = false
            _motivosDeDescuento.value = com.avoqado.pos.pos.domain.MotivosDeDescuento.APAGADO
            secureStorage.discountReasonRequired = false
            secureStorage.discountReasons = emptyList()
            _exchangesEnabled.value = false
            secureStorage.exchangesEnabled = false
            _storeCreditOnly.value = false
            secureStorage.storeCreditOnly = false
            _storeCreditAvailable.value = null
            secureStorage.storeCreditAvailable = null
            _cashRoundingMode.value = null
        }
    }

    /** Lo último guardado de [venueId] (ajustes, navegación); `null` = no hay o es ilegible. Sólo lee: no escribe nada. */
    private suspend fun readLastKnownSettings(venueId: String): Pair<TpvSettings?, TerminalNavigationSettings?> {
        val settings = preferencesDataStore.getString(tpvSettingsKey(venueId)).first()?.let { cached ->
            runCatching { json.decodeFromString<TpvSettings>(cached) }
                .onSuccess { Log.d("📦", "🗂️ TPV settings del cache para $venueId") }
                .onFailure { Log.w("📦", "Cache de TPV settings inválido: ${it.message}") }
                .getOrNull()
        }
        val navigation = preferencesDataStore.getString(terminalNavigationKey(venueId)).first()?.let { cached ->
            runCatching { json.decodeFromString<TerminalNavigationSettings>(cached) }
                .onSuccess { Log.d("📦", "🗂️ Perfil de terminal del cache para $venueId") }
                .onFailure { Log.w("📦", "Cache de terminal inválido: ${it.message}") }
                .getOrNull()
        }
        return settings to navigation
    }

    private suspend fun persistTpvSettings(venueId: String, settings: TpvSettings) {
        runCatching {
            preferencesDataStore.setString(
                tpvSettingsKey(venueId),
                json.encodeToString(TpvSettings.serializer(), settings),
            )
        }.onFailure { Log.w("📦", "No se pudo guardar cache de TPV settings: ${it.message}") }
    }

    private suspend fun persistTerminalNavigation(
        venueId: String,
        terminalNavigation: TerminalNavigationSettings,
    ) {
        runCatching {
            preferencesDataStore.setString(
                terminalNavigationKey(venueId),
                json.encodeToString(TerminalNavigationSettings.serializer(), terminalNavigation),
            )
        }.onFailure { Log.w("📦", "No se pudo guardar cache de terminal: ${it.message}") }
    }

    private suspend fun clearPersistedSettings(venueId: String) {
        runCatching {
            preferencesDataStore.removeString(tpvSettingsKey(venueId))
            preferencesDataStore.removeString(terminalNavigationKey(venueId))
            secureStorage.olvidarModoDeRedondeoDeLaSucursal(venueId)
        }.onFailure { Log.w("📦", "No se pudo invalidar el cache de terminal: ${it.message}") }
    }

    private suspend fun loadIncludeTaxInTipBaseOverride(venueId: String): Boolean? {
        return preferencesDataStore.getBooleanOrNull(includeTaxInTipBaseKey(venueId)).first()
    }

    private fun applyIncludeTaxOverride(base: TpvSettings, localOverride: Boolean?): TpvSettings {
        return localOverride?.let { base.copy(includeTaxInTipBase = it) } ?: base
    }

    private fun includeTaxInTipBaseKey(venueId: String): String {
        return "${KEY_INCLUDE_TAX_IN_TIP_BASE_PREFIX}_$venueId"
    }

    private fun tpvSettingsKey(venueId: String): String = "${KEY_TPV_SETTINGS_PREFIX}_$venueId"

    private fun terminalNavigationKey(venueId: String): String =
        "${KEY_TERMINAL_NAVIGATION_PREFIX}_$venueId"

    private fun receiptInfoKey(venueId: String): String = "${KEY_RECEIPT_INFO_PREFIX}_$venueId"

    private fun receiptTicketKey(venueId: String): String = "${KEY_RECEIPT_TICKET_PREFIX}_$venueId"

    companion object {
        private const val KEY_INCLUDE_TAX_IN_TIP_BASE_PREFIX = "include_tax_in_tip_base"
        private const val KEY_TPV_SETTINGS_PREFIX = "tpv_settings"
        private const val KEY_TERMINAL_NAVIGATION_PREFIX = "terminal_navigation"
        private const val KEY_RECEIPT_INFO_PREFIX = "receipt_info"
        private const val KEY_RECEIPT_TICKET_PREFIX = "receipt_ticket"
        private const val GLOBAL_VENUE_KEY = "global"
        private const val SIN_FICHA = "Este aparato aún no termina de sincronizar. Intenta en un momento."
    }
}

@Serializable
internal data class VenueSettingsResponse(
    val success: Boolean = true,
    val data: VenueSettingsData? = null,
)

@Serializable
data class PuestoDeLaSesion(val role: String = "", val nombre: String = "")

@Serializable
internal data class VenueSettingsData(
    val settings: TpvSettings? = null,
    val activeTerminalId: String? = null,
    val deviceTerminal: DeviceTerminalSettingsDto? = null,
    /** Las terminales del venue; sólo se lee el nombre de la de [deviceTerminal]. */
    val terminals: List<TerminalDelVenueDto> = emptyList(),
    val plan: VenuePlanDto? = null,
    /**
     * Panel de promociones. Es de VENUE (`VenueSettings`), no de terminal — por
     * eso viaja aquí y no dentro de `settings`. Ausente (server viejo) ⇒ null ⇒
     * el repositorio aplica los defaults.
     */
    val promotions: PromotionsPanelSettings? = null,
    /**
     * PIN de autorización de gerente. Es de VENUE, no de terminal — por eso vive
     * aquí y no dentro de `settings`. Default false: un server viejo (campo
     * ausente) se comporta exactamente como hoy.
     */
    val managerPinOverrideEnabled: Boolean = false,
    /** Motivo obligatorio en los descuentos (encargo f998c8). Ausente (servidor viejo) ⇒ null ⇒ no se pide motivo, como hoy. */
    @Serializable(with = com.avoqado.pos.transactions.data.model.BooleanTolerante::class)
    val discountReasonRequired: Boolean? = null,
    /** La lista de motivos del negocio. Ausente ⇒ null ⇒ vacía. */
    val discountReasons: List<String>? = null,
    /** Venue-owned switch; absent or null on older servers means disabled. */
    val exchangesEnabled: Boolean? = null,
    /** Saldo a favor (aditivo, de VENUE): «Sólo saldo a favor». Ausente ⇒ null ⇒ como hoy (apagado). */
    @Serializable(with = com.avoqado.pos.transactions.data.model.BooleanTolerante::class)
    val storeCreditOnly: Boolean? = null,
    /** Saldo a favor (aditivo): el SERVIDOR sabe dar saldo (sus dos llaves). Ausente ⇒ null ⇒ no disponible. */
    @Serializable(with = com.avoqado.pos.transactions.data.model.BooleanTolerante::class)
    val storeCreditAvailable: Boolean? = null,
    /** «Calendario» en las cajas de la sucursal (hz:d3f49dab:D1). Ausente (nadie decidió, SERVIDOR viejo) ⇒ null ⇒ se conserva el de la caja. */
    @Serializable(with = com.avoqado.pos.transactions.data.model.BooleanTolerante::class)
    val calendarInPos: Boolean? = null,
    /** Redondeo de efectivo del negocio: `OFF`/`DOWN`/`NEAREST`/`UP`. Ausente (servidor viejo) ⇒ null ⇒ no se redondea. */
    val cashRoundingMode: String? = null,
    /** Permisos vigentes de quien pide (retiro con gerente). Ausente (servidor viejo) ⇒ null ⇒ no se toca la lista guardada. */
    val permisosDeLaSesion: List<String>? = null,
    /** Quien pide no ve costos (hz:e255fb63:D1). Ausente ⇒ null ⇒ se ven, como siempre. */
    @Serializable(with = com.avoqado.pos.transactions.data.model.BooleanTolerante::class)
    val costosOcultos: Boolean? = null,
    /** El puesto de quien pide, como lo llama el negocio (hz:2d212ea6:D3). Ausente (servidor viejo) ⇒ null ⇒ se conserva el guardado. */
    val puestoDeLaSesion: PuestoDeLaSesion? = null,
    /**
     * Encabezado del ticket impreso. Ausente (server viejo) ⇒ null ⇒ el ticket
     * sale sin encabezado fiscal, como hoy.
     */
    val receiptInfo: ReceiptInfo? = null,
    /** La receta del ticket. Ausente (server viejo o fallo al resolverla) ⇒ se conserva la guardada. */
    val receiptLayout: ReceiptLayoutPayload? = null,
    /** Qué componente no se pudo LEER (`"failed"`: conserva lo que tenías). Ausente (server viejo) ⇒ todo como hoy. */
    val componentsStatus: ComponentsStatusDto? = null,
    /** La huella de estos ajustes, leída por el servidor ANTES del cuerpo; la compara la del poll. */
    val fingerprints: SettingsFingerprintsDto? = null,
    /** Bloqueo de pantalla con PIN (hz:5e806e4b), SÓLO para este aparato. Ausente (servidor viejo) ⇒ no se ofrece. */
    val screenLockEnabled: Boolean? = null,
    val screenLockMinutes: Int? = null,
    /**
     * `"<id de StaffVenue>:<pinVersion>"` de quien tiene la sesión. Se lee como primitivo para que un número no tumbe el parseo de
     * TODOS los ajustes. Ausente = el SERVIDOR no pudo leerlo: se conserva lo guardado.
     */
    val sessionPinVersion: kotlinx.serialization.json.JsonPrimitive? = null,
    val sessionHasPin: Boolean? = null,
) {
    /**
     * El ajuste del bloqueo de ESTE aparato, venga en `deviceTerminal` o al lado. null = se conserva lo que había: el SERVIDOR no lo
     * pudo leer (`screenLock: failed`) o no reconoció al aparato en esta petición (`not_applicable`; también pasa si no viajó su
     * identidad). Sin el campo y sin `componentsStatus.screenLock` es un SERVIDOR viejo, que no conoce el candado ni su ruta de destape:
     * el candado se apaga y se quita solo, como en una instalación nueva con ese servidor (Codex bloqueo r1 #7).
     */
    fun bloqueoDelAparato(): com.avoqado.pos.bloqueo.AjusteDelBloqueo? {
        val prendido = deviceTerminal?.screenLockEnabled ?: screenLockEnabled
            ?: return if (componentsStatus?.screenLock == null) com.avoqado.pos.bloqueo.AjusteDelBloqueo() else null
        val minutos = (deviceTerminal?.screenLockMinutes ?: screenLockMinutes)
            ?.takeIf { it in com.avoqado.pos.bloqueo.AjusteDelBloqueo.MINUTOS }
            ?: com.avoqado.pos.bloqueo.AjusteDelBloqueo.MINUTOS_DE_FABRICA
        return com.avoqado.pos.bloqueo.AjusteDelBloqueo(prendido, minutos, soportado = true)
    }
}

/**
 * Bloqueo de pantalla (hz:5e806e4b): cualquier componente `"failed"` —también uno que esta versión no conoce, como la lectura de la
 * versión del PIN— deja la huella SIN aplicar, para que el sondeo la vuelva a pedir. PURA.
 */
internal fun algunComponenteFallo(body: String): Boolean = runCatching {
    val data = (Json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject)?.get("data") as? kotlinx.serialization.json.JsonObject
    val status = data?.get("componentsStatus") as? kotlinx.serialization.json.JsonObject
    status?.values?.any { (it as? kotlinx.serialization.json.JsonPrimitive)?.content == ComponentsStatusDto.FAILED } == true
}.getOrDefault(false)

/** Espejo de `componentsStatus` del servidor (spec §5.7.4): `"ok"`, `"failed"` o `"not_applicable"` por componente. */
@Serializable
internal data class ComponentsStatusDto(
    val receipt: String? = null,
    val plan: String? = null,
    /** Cubre la fila entera de `VenueSettings`: el panel de promociones Y `managerPinOverrideEnabled`. */
    val promotionsPanel: String? = null,
    val customerDisplay: String? = null,
    /** Bloqueo de pantalla (hz:5e806e4b): `failed` = conserva el ajuste; ausente (SERVIDOR viejo) o `not_applicable` = no aplica. */
    val screenLock: String? = null,
) {
    val anyFailed: Boolean
        get() = listOf(receipt, plan, promotionsPanel, customerDisplay).any { it == FAILED }

    companion object {
        const val FAILED = "failed"
    }
}

@Serializable
internal data class SettingsFingerprintsDto(val settings: String? = null)

/** Lo de la fila del negocio que el refresco suave puede aplicar; `null` = no vino o no es de fiar (no se toca). */
internal data class FilaDelNegocioSuave(val pin: Boolean?)

/**
 * na5c51e4: qué trae DE VERDAD la respuesta. El DTO pone `false` donde falta un campo; aquí se mira el cuerpo crudo para no
 * apagar el PIN con el relleno de un servidor viejo. Con la fila del negocio fallida (`promotionsPanel: failed`), nada.
 */
internal fun venueRowSiVino(body: String, data: VenueSettingsData): FilaDelNegocioSuave {
    if (data.componentsStatus?.promotionsPanel == ComponentsStatusDto.FAILED) return FilaDelNegocioSuave(null)
    val crudo = runCatching {
        (Json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject)?.get("data") as? kotlinx.serialization.json.JsonObject
    }.getOrNull() ?: return FilaDelNegocioSuave(null)
    fun booleano(llave: String): Boolean? =
        (crudo[llave] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
    return FilaDelNegocioSuave(pin = booleano("managerPinOverrideEnabled"))
}

@Serializable
internal data class DeviceTerminalSettingsDto(
    val id: String,
    val defaultWorkspace: String = TerminalNavigationSettings.STANDARD_POS,
    val canIssueAreaTickets: Boolean = false,
    val canCheckoutAreaTickets: Boolean = false,
    val canDeliverAreaTickets: Boolean = false,
    val fulfillmentAreaId: String? = null,
    val customerDisplayInverted: Boolean = false,
    /**
     * Qué ajustes puede cambiar ESTE aparato desde Más > Configuración. La lista la manda el
     * SERVIDOR (`device-capabilities.service.ts`) a propósito: si viviera aquí codificada, el día
     * que un tipo de aparato gane o pierda un ajuste habría que publicar un APK. Ausente (server
     * viejo) ⇒ vacía ⇒ no se ofrece nada, que es exactamente el comportamiento de hoy.
     */
    val configurableSettings: List<String> = emptyList(),
    val visibleCategoryIds: List<String>? = null,
    val visibleMenuIds: List<String>? = null,
    /** Bloqueo de pantalla con PIN (hz:5e806e4b). */
    val screenLockEnabled: Boolean? = null,
    val screenLockMinutes: Int? = null,
    /** Varias cajas (hz:de3ca3e4:D1): la caja de este aparato. Ausente = SERVIDOR viejo o aparato sin varias cajas. */
    val caja: CajaDeAjustesDto? = null,
)

/** `deviceTerminal.caja`: la principal llega con `id` null; «Ninguna» con `ninguna` true. */
@Serializable
internal data class CajaDeAjustesDto(
    val id: String? = null,
    val nombre: String = "Caja principal",
    val ninguna: Boolean = false,
    val efectiva: Boolean = true,
    val fichaNombre: String? = null,
)

@Serializable
internal data class TerminalDelVenueDto(
    val id: String? = null,
    val name: String? = null,
)

internal fun VenueSettingsData?.toTerminalNavigationSettings(): TerminalNavigationSettings {
    val terminal = this?.deviceTerminal ?: return TerminalNavigationSettings.DEFAULT
    return TerminalNavigationSettings(
        terminalId = terminal.id,
        defaultWorkspace = terminal.defaultWorkspace,
        canIssueAreaTickets = terminal.canIssueAreaTickets,
        canCheckoutAreaTickets = terminal.canCheckoutAreaTickets,
        canDeliverAreaTickets = terminal.canDeliverAreaTickets,
        fulfillmentAreaId = terminal.fulfillmentAreaId,
        customerDisplayInverted = terminal.customerDisplayInverted,
        configurableSettings = terminal.configurableSettings,
        terminalName = terminals.firstOrNull { it.id == terminal.id }?.name?.trim()?.takeIf { it.isNotEmpty() },
        visibleCategoryIds = terminal.visibleCategoryIds,
        visibleMenuIds = terminal.visibleMenuIds,
    )
}

/**
 * Optional plan block in the venue-settings response. Every field defaults so
 * old servers (field absent) and partial payloads parse fine → fail-open.
 */
internal typealias VenuePlanDto = com.avoqado.pos.core.domain.PlanSnapshot
