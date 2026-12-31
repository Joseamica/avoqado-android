package com.avoqado.pos.core.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.avoqado.pos.areatickets.data.IntentoDeVale
import com.avoqado.pos.areatickets.data.IssueAreaTicketLineRequest
import com.avoqado.pos.areatickets.data.ValeSinConfirmar
import com.avoqado.pos.payment.domain.PendientesDeTarjeta
import com.avoqado.pos.payment.domain.PersistenciaPreparacionDeMesa
import com.avoqado.pos.payment.domain.PreparacionDeMesa
import com.avoqado.pos.transactions.data.model.PendingCustomerAssignment
import com.avoqado.pos.core.domain.PlanSnapshot
import com.avoqado.pos.core.domain.retainNewestPlan
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SecureStorage @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /// Emitted when the session is wiped (e.g. a failed token refresh in the
    /// authenticator). Before, nothing observed this, so the UI stayed in the
    /// main scaffold with every request silently 401ing until a force-restart
    /// (zombie session). AppState collects this and flips isLoggedIn=false.
    /// Lleva la [generacion] que dejó el cierre: quien lo procese tarde (ya entró otra persona) no la apaga (D4, 29-oct).
    private val _sessionInvalidated = kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity = 1)
    val sessionInvalidated: kotlinx.coroutines.flow.SharedFlow<Long> = _sessionInvalidated

    /**
     * hz:77a30fe8:D8: por qué el SERVIDOR cerró la sesión («Esta sucursal está suspendida…»), para decirlo en «Iniciar sesión». Lo pone
     * quien renovaba, ANTES de cerrarla, y lo consume el aviso. En memoria: si la app muere en medio, sólo se pierde el texto.
     */
    @Volatile var motivoDelCierre: String? = null

    /**
     * El sello de sesión (D4, 29-oct): sube cada vez que cambia quién está adentro, al instalar una sesión (contraseña,
     * PIN, huella) y al cerrarla, y también al cambiar de sucursal (retiro con gerente, H5: una respuesta que salió en la
     * sucursal A no instala sus permisos en B, ni en A después de A → B → A). No sube al renovar las llaves. Una petición,
     * un aviso, un cierre o un intento de entrar que llegue con otra generación es de una sesión que ya no está: no
     * renueva, no reenvía, no instala y no cierra. Se muta bajo el candado de esta clase; vive en memoria y empieza en 0
     * con el proceso.
     */
    @Volatile
    var generacion: Long = 0L
        private set(value) {
            field = value
            flujoDeGeneracion?.value = value
        }

    /**
     * La misma [generacion] como flujo: lo que se pinta «para esta persona» se vuelve a pedir cuando cambia quién está
     * adentro. Se crea al pedirlo, no en el constructor: hay pruebas que arman esta clase sin constructor (`Unsafe`) y un
     * campo inicializado ahí quedaría nulo. Se crea y se actualiza bajo el mismo candado que sube la generación.
     */
    @Volatile
    private var flujoDeGeneracion: kotlinx.coroutines.flow.MutableStateFlow<Long>? = null

    val generacionDeSesion: kotlinx.coroutines.flow.StateFlow<Long>
        get() = flujoDeGeneracion ?: synchronized(this) {
            flujoDeGeneracion ?: kotlinx.coroutines.flow.MutableStateFlow(generacion).also { flujoDeGeneracion = it }
        }

    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "avoqado_secure_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    ).firmes(context)

    private val plainPrefs: SharedPreferences =
        context.getSharedPreferences("avoqado_prefs", Context.MODE_PRIVATE)

    /**
     * hz:4e87da3e:D3: el `sid` que el `init` no pudo cerrar en el disco; esta corrida no lo da por sesión abierta. Declarado ANTES
     * del `init`: Kotlin inicializa en orden y un `= null` después borraría lo que el `init` escribió.
     */
    @Volatile
    private var sidCerradoAlArrancar: String? = null

    /** hz:66afeac5:D6: la generación en que se empezó a cerrar una sesión que el disco no soltó (ver [cerradaSinGuardar]). Antes del `init`,
     *  por lo mismo que [sidCerradoAlArrancar] (Codex r2 #4). `Long?` y no -1: hay pruebas que arman esta clase sin constructor y un
     *  `Long` valdría 0, la generación inicial. */
    @Volatile
    private var cierreSinGuardar: Long? = null

    init {
        // hz:5e806e4b:D7 (Codex código r1 #2): la app murió a media entrada de otra persona, DESPUÉS de que el SERVIDOR dijo «esta
        // sesión la cerró un relevo» y ANTES de instalar a quien entraba. Si la sesión guardada es la que el SERVIDOR cerró, se cierra
        // al arrancar, como habría hecho `terminarRelevo`: nadie abre el candado con el PIN local de alguien que ya está fuera.
        prefs.getString(KEY_SID_RECHAZADO_POR_RELEVO, null)?.let { rechazado ->
            if (rechazado == com.avoqado.pos.bloqueo.sidDelToken(accessGuardado())) clearSession()
            // hz:4e87da3e:D3: si el disco no dejó cerrar (WINDOWS restaura lo anterior al fallar), en ESTA corrida tampoco se entra
            // como quien el SERVIDOR ya cerró: [isLoggedIn] la da por cerrada. El siguiente arranque vuelve a intentar el cierre.
            if (rechazado == com.avoqado.pos.bloqueo.sidDelToken(accessGuardado())) sidCerradoAlArrancar = rechazado
            soltarMarcaDeRelevoSiYaNoEsLaSesion()
        }
    }

    /**
     * La marca de [KEY_SID_RECHAZADO_POR_RELEVO] se borra sólo cuando la sesión guardada ya NO es la rechazada (se cerró, o entró
     * otra persona). Si el cierre no llegó al disco (WINDOWS restaura lo anterior al fallar una escritura), la marca se queda y el
     * siguiente arranque lo vuelve a intentar (Codex código r2 #1).
     */
    private fun soltarMarcaDeRelevoSiYaNoEsLaSesion() {
        val marca = prefs.getString(KEY_SID_RECHAZADO_POR_RELEVO, null) ?: return
        if (marca != com.avoqado.pos.bloqueo.sidDelToken(accessGuardado())) prefs.edit().remove(KEY_SID_RECHAZADO_POR_RELEVO).commit()
    }

    /** La llave que hay en el archivo, aunque una salida sin disco ya la dé por cerrada ([accessToken]): la marca del relevo se compara con ésta. */
    private fun accessGuardado(): String? = prefs.getString(KEY_ACCESS_TOKEN, null)

    fun readPendingCustomerAssignment(actorId: String, venueId: String, paymentId: String): PendingCustomerAssignment? =
        prefs.getString(customerAssignmentKey(actorId, venueId, paymentId), null)?.let {
            json.decodeFromString<PendingCustomerAssignment>(it)
        }

    fun writePendingCustomerAssignment(pending: PendingCustomerAssignment): Boolean =
        prefs.edit().putString(
            customerAssignmentKey(pending.actorId, pending.venueId, pending.paymentId), json.encodeToString(pending),
        ).commit()

    fun clearPendingCustomerAssignment(pending: PendingCustomerAssignment): Boolean =
        prefs.edit().remove(customerAssignmentKey(pending.actorId, pending.venueId, pending.paymentId)).commit()

    /** Un texto suelto por llave (preferencias del aparato, no dinero: `apply()`). `null` borra. */
    fun leerTexto(llave: String): String? = prefs.getString(llave, null)

    fun guardarTexto(llave: String, valor: String?) {
        val e = prefs.edit()
        if (valor == null) e.remove(llave) else e.putString(llave, valor)
        e.apply()
    }

    private fun customerAssignmentKey(actorId: String, venueId: String, paymentId: String) =
        "pendingCustomerAssignment.$actorId.$venueId.$paymentId"

    // MARK: - Session Data

    /**
     * hz:66afeac5:D6: un dato de la sesión. Tras una salida (o una entrada) que el disco no guardó, WINDOWS regresa la memoria a quien
     * estaba: aquí TODO se lee vacío junto, como tras una salida normal. A medias era peor: sin llave y con usuario, un 401 tardío volvía
     * a cerrar (Codex r2 #3); sin usuario y con sucursal, un movimiento de caja quedaba sin autor (Codex r3 #2). Se mira DESPUÉS de leer:
     * la lectura pudo esperar al disco que está fallando (Codex r4 #1).
     */
    private fun deLaSesion(llave: String): String? = prefs.getString(llave, null).takeUnless { cerradaSinGuardar() }

    /** Desde que una salida (o una entrada que falló) empieza a cerrarse y hasta la entrada siguiente, que sube la [generacion] otra vez. */
    private fun cerradaSinGuardar(): Boolean = cierreSinGuardar.let { it != null && generacion - it <= 1 }

    var userId: String?
        get() = deLaSesion(KEY_USER_ID)
        set(value) = prefs.edit().putString(KEY_USER_ID, value).apply()

    var userEmail: String?
        get() = deLaSesion(KEY_USER_EMAIL)
        set(value) = prefs.edit().putString(KEY_USER_EMAIL, value).apply()

    var userFirstName: String?
        get() = deLaSesion(KEY_USER_FIRST_NAME)
        set(value) = prefs.edit().putString(KEY_USER_FIRST_NAME, value).apply()

    var userLastName: String?
        get() = deLaSesion(KEY_USER_LAST_NAME)
        set(value) = prefs.edit().putString(KEY_USER_LAST_NAME, value).apply()

    var userRole: String?
        get() = deLaSesion(KEY_USER_ROLE)
        set(value) = prefs.edit().putString(KEY_USER_ROLE, value).apply()

    var venueId: String?
        get() = deLaSesion(KEY_VENUE_ID)
        set(value) = prefs.edit().putString(KEY_VENUE_ID, value).apply()

    var venueName: String?
        get() = deLaSesion(KEY_VENUE_NAME)
        set(value) = prefs.edit().putString(KEY_VENUE_NAME, value).apply()

    var venueSlug: String?
        get() = deLaSesion(KEY_VENUE_SLUG)
        set(value) = prefs.edit().putString(KEY_VENUE_SLUG, value).apply()

    var venueTimezone: String?
        get() = deLaSesion(KEY_VENUE_TIMEZONE)
        set(value) {
            prefs.edit().putString(KEY_VENUE_TIMEZONE, value).apply()
            com.avoqado.pos.core.util.VenueTimeZone.set(value)
        }

    var venueMode: String?
        get() = deLaSesion(KEY_VENUE_MODE)
        set(value) { prefs.edit().putString(KEY_VENUE_MODE, value).apply() }

    /**
     * «Calendario» en esta caja, POR SUCURSAL (hz:d3f49dab:D1): lo decide el negocio y llega con sus ajustes; aquí se guarda lo último
     * que se supo, para arrancar sin red. No se borra al cerrar sesión. Mientras la sucursal no diga nada vale lo que esta caja ya tenía
     * activado antes, cuando el interruptor era del aparato ([KEY_RESERVATIONS_ENABLED] a secas).
     */
    val reservationsEnabled: Boolean
        get() = venueId?.let { prefs.getBoolean("$KEY_RESERVATIONS_ENABLED.$it", prefs.getBoolean(KEY_RESERVATIONS_ENABLED, false)) } ?: false

    /** Con la sucursal que lo dijo, no la activa: en medio pudo cambiar (Codex código r1 #5). `false` = no se pudo escribir en el disco. */
    fun guardarCalendario(venueId: String, sale: Boolean): Boolean {
        val llave = "$KEY_RESERVATIONS_ENABLED.$venueId"
        // Sin cambio no se escribe: esto corre al volver a la app, en el hilo de la pantalla (Codex código r3 #2). Lo que no cupo en el
        // disco sí se repite: en la memoria ya se ve puesto.
        if (!calendarioSinDisco && prefs.contains(llave) && prefs.getBoolean(llave, !sale) == sale) return true
        return prefs.edit().putBoolean(llave, sale).commit().also { calendarioSinDisco = !it }
    }

    @Volatile private var calendarioSinDisco = false

    /**
     * Vales por área (AREA_TICKETS) — opt-in POR VENUE, apagado por defecto.
     *
     * 🔴 El tier NO alcanza como gate, y por eso existe esta bandera. `AREA_TICKETS` es PRO
     * y PRO es *blanket* en el server: TODO venue PRO lo recibe. Gatear sólo con
     * `PlanManager.hasFeature()` haría aparecer el escaneo de vales y las pantallas de
     * entrega en cada tienda retail y cada restaurante del parque — negocios que no tienen
     * áreas ni vales y para los que eso es puro ruido, o peor, un flujo que rompe el suyo.
     *
     * Peor todavía: `hasFeature()` **falla ABIERTO** por diseño (código desconocido → `true`,
     * para no dejar un POS inservible por un plan que no se pudo leer). Esa ley es correcta
     * para no bloquear ventas, y es exactamente la equivocada aquí: sin esta bandera, un
     * fallo al leer el plan encendería vales en todo el parque.
     *
     * Default `false` = el parque entero se comporta idéntico a hoy. Se enciende venue por
     * venue en la instalación. Mismo patrón que [reservationsEnabled].
     */
    var areaTicketsEnabled: Boolean
        get() = prefs.getBoolean(KEY_AREA_TICKETS_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_AREA_TICKETS_ENABLED, value).apply() }

    var areaTicketCheckoutId: String?
        get() = prefs.getString(KEY_AREA_TICKET_CHECKOUT_ID, null)
        set(value) = prefs.edit().putString(KEY_AREA_TICKET_CHECKOUT_ID, value).apply()

    var areaTicketCheckoutVenueId: String?
        get() = prefs.getString(KEY_AREA_TICKET_CHECKOUT_VENUE_ID, null)
        set(value) = prefs.edit().putString(KEY_AREA_TICKET_CHECKOUT_VENUE_ID, value).apply()

    var areaTicketCreateKey: String?
        get() = prefs.getString(KEY_AREA_TICKET_CREATE_KEY, null)
        set(value) = prefs.edit().putString(KEY_AREA_TICKET_CREATE_KEY, value).apply()

    var areaTicketMaterializeKey: String?
        get() = prefs.getString(KEY_AREA_TICKET_MATERIALIZE_KEY, null)
        set(value) = prefs.edit().putString(KEY_AREA_TICKET_MATERIALIZE_KEY, value).apply()

    /** 🔴 D2 (vales-ciclo): la llave de emisión de vales de [venueId]; ver [LlaveDeEmisionDeVales]. */
    fun llaveDeEmisionDeVales(venueId: String): String? = LlaveDeEmisionDeVales.leer(prefs, venueId)

    /** `true` sólo si la llave quedó en disco. */
    fun guardarLlaveDeEmisionDeVales(venueId: String, llave: String): Boolean = LlaveDeEmisionDeVales.guardar(prefs, venueId, llave)

    /** Suelta la llave de [venueId] (y lo que se mandó con ella); con [siEs], sólo si sigue siendo ésa. */
    fun soltarLlaveDeEmisionDeVales(venueId: String, siEs: String? = null): Boolean = LlaveDeEmisionDeVales.soltar(prefs, venueId, siEs)

    /** 🔴 D5: llave + lo que se manda, juntos en disco ANTES del POST. Ver [LlaveDeEmisionDeVales.guardar]. */
    internal fun guardarIntentoDeVale(venueId: String, llave: String, intento: IntentoDeVale) =
        LlaveDeEmisionDeVales.guardar(prefs, venueId, llave, intento)

    /** 🔴 D5: primera vez de [venueId] en este proceso. Ver [LlaveDeEmisionDeVales.alArrancar]. */
    fun revisarValeAMedias(venueId: String): Boolean = LlaveDeEmisionDeVales.alArrancar(prefs, venueId)

    fun valeSinConfirmar(venueId: String) = LlaveDeEmisionDeVales.valeSinConfirmar(prefs, venueId)

    /** 🔴 D5: ver [LlaveDeEmisionDeVales.mercanciaEnDuda]. */
    fun mercanciaDeValeEnDuda(venueId: String, lineas: List<IssueAreaTicketLineRequest>): Boolean =
        LlaveDeEmisionDeVales.mercanciaEnDuda(prefs, venueId, lineas)

    fun olvidarValeSinConfirmar(venueId: String, llave: String) = LlaveDeEmisionDeVales.olvidarSinConfirmar(prefs, venueId, llave)

    /** 🔴 D5: papel pendiente + olvidar el vale sin confirmar, juntos. Ver [LlaveDeEmisionDeVales.recuperado]. */
    fun valeRecuperado(venueId: String, llave: String, codigo: String): Boolean =
        LlaveDeEmisionDeVales.recuperado(prefs, venueId, llave, codigo)

    /** hz:fb957f68:D2: papel pendiente + soltar la llave que lo pidió, juntos. Ver [LlaveDeEmisionDeVales.confirmado]. */
    fun valeEmitido(venueId: String, llave: String, codigo: String): Boolean =
        LlaveDeEmisionDeVales.confirmado(prefs, venueId, llave, codigo)

    /** hz:fb957f68:D2: ver [ValesSinPapel]. */
    fun valesSinPapel(venueId: String): List<String> = ValesSinPapel.leer(prefs, venueId)

    /** Cuándo se atendió aquí por última vez (milisegundos), o null si no se sabe. */
    fun valeSinPapelAtendido(venueId: String, codigo: String): Long? = ValesSinPapel.atendidos(prefs, venueId)[codigo]

    /** Al cerrar su aviso con la X: pasa al final, para que el siguiente «Reimprimir» no se atore con el mismo. */
    fun dejarAlFinalValeSinPapel(venueId: String, codigo: String) {
        if (codigo in valesSinPapel(venueId)) ValesSinPapel.agregar(prefs, venueId, codigo)
    }

    fun olvidarValeSinPapel(venueId: String, codigo: String): Boolean =
        ValesSinPapel.quitar(prefs.edit(), prefs, venueId, codigo).commit()

    /** D12: registros de impresión pendientes (JSON de una lista). Sólo lectura: se escribe con [commitAreaTicketPrintRecords]. */
    val pendingAreaTicketPrintRecords: String?
        get() = prefs.getString(KEY_PENDING_AREA_TICKET_PRINT_RECORDS, null)

    /**
     * D12: la salida (papel o PDF) YA ocurrió. En UN `commit()` (síncrono, como `escribirPendientes`) se guarda la
     * lista y [codigoQueSalio] deja de estar pendiente en [venueId], sólo él: si la app muere justo después, al
     * volver NO ofrece reimprimir (sería un segundo papel) y el registro sigue en la lista.
     */
    fun commitAreaTicketPrintRecords(json: String?, venueId: String? = null, codigoQueSalio: String? = null): Boolean {
        val editor = prefs.edit()
        if (json == null) editor.remove(KEY_PENDING_AREA_TICKET_PRINT_RECORDS) else editor.putString(KEY_PENDING_AREA_TICKET_PRINT_RECORDS, json)
        if (venueId != null && codigoQueSalio != null) ValesSinPapel.quitar(editor, prefs, venueId, codigoQueSalio)
        return editor.commit()
    }

    /**
     * El cobro de vales abierto: no debe quedar huérfano por logout/cambio de venue. `venueId == null` consulta todos
     * (logout); con venue filtra el contexto actual (cambio de establecimiento).
     *
     * hz:fb957f68:D2: un papel que no salió NO cuenta. El vale ya está en el SERVIDOR, el papel no se sincroniza solo («Espera a
     * que se sincronice» no acababa nunca con la impresora descompuesta) y su código se queda en el aparato, en su sucursal.
     */
    fun areaTicketRecoveryCount(venueId: String? = null): Int =
        if (areaTicketCheckoutId != null && (venueId == null || areaTicketCheckoutVenueId == venueId)) 1 else 0

    /**
     * Plan tier for the active venue ("FREE"|"PRO"|"PREMIUM"|"ENTERPRISE"),
     * parsed from the venue-settings response. Null = unknown (old server or
     * not fetched yet) → PlanManager fails OPEN (no gates), matching today's
     * behavior exactly.
     */
    var planTier: String?
        get() = planSnapshot?.tier ?: prefs.getString(KEY_PLAN_TIER, null)
        set(value) = prefs.edit().putString(KEY_PLAN_TIER, value).apply()

    private val planRevision = mutableIntStateOf(0)

    /** Sube cada vez que cambia la foto del plan guardada (leerla dentro de un Composable lo vuelve a pintar). */
    val revisionDelPlan: Int
        get() = planRevision.intValue

    val planSnapshot: PlanSnapshot?
        get() {
            // Track reads from Composables, including gates accessed through ViewModel getters.
            planRevision.intValue
            return venueId?.let(::readPlanSnapshot)
        }

    private fun readPlanSnapshot(venueId: String): PlanSnapshot? =
        prefs.getString("planSnapshot.$venueId", null)?.let {
            runCatching { json.decodeFromString<PlanSnapshot>(it) }.getOrNull()
        }

    @Synchronized
    fun storePlanSnapshot(venueId: String, observed: PlanSnapshot?) {
        val previous = readPlanSnapshot(venueId)
        val next = retainNewestPlan(previous, observed) ?: return
        if (next != previous) {
            check(prefs.edit().putString("planSnapshot.$venueId", json.encodeToString(next)).commit()) {
                "Could not persist venue access"
            }
            planRevision.intValue += 1
        }
    }

    /** Colores de mesa por tiempo: `{ ajuste, tablesVersion }` de la sucursal, en el texto que arma `TableServiceRepository`. */
    fun coloresDeMesa(venueId: String): String? = prefs.getString("tableTimeColors.$venueId", null)

    /** Falla (no se traga) si no se pudo escribir: quien llama deja la versión de mesas desconocida. */
    fun guardarColoresDeMesa(venueId: String, json: String) {
        check(prefs.edit().putString("tableTimeColors.$venueId", json).commit()) { "No se pudieron guardar los colores de mesa" }
    }

    /**
     * Sucursales donde el servidor contestó que la merma no está en el plan (403 con `featureCode`).
     * Lo escribe y lo lee `BloqueoDeMermaPorPlan`; no se borra al cerrar sesión.
     */
    var venuesConMermaBloqueada: Set<String>
        get() = prefs.getStringSet(KEY_WASTE_PLAN_BLOCKED, emptySet())?.toSet() ?: emptySet()
        set(value) { prefs.edit().putStringSet(KEY_WASTE_PLAN_BLOCKED, value).apply() }

    /** Exempt venues (grandfathered legacy / demo) bypass all plan gates. */
    var planExempt: Boolean
        get() = planSnapshot?.exempt ?: prefs.getBoolean(KEY_PLAN_EXEMPT, false)
        set(value) { prefs.edit().putBoolean(KEY_PLAN_EXEMPT, value).apply() }

    /**
     * Último valor conocido del switch de PIN de autorización del venue activo.
     *
     * Decide si una acción sin permiso se ve con candado o se esconde. Default
     * false: un server viejo (campo ausente) se comporta exactamente como hoy.
     */
    var managerPinOverrideEnabled: Boolean
        get() = prefs.getBoolean(KEY_MANAGER_PIN_OVERRIDE_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_MANAGER_PIN_OVERRIDE_ENABLED, value).apply() }

    /**
     * Motivo obligatorio en los descuentos (encargo f998c8): el switch y la lista del negocio activo, guardados para que elegir un
     * motivo funcione sin red. Por VENUE: se borran al dejar la sucursal, como el PIN de encargado. La lista va una por renglón (el
     * SERVIDOR junta los espacios, así que un motivo nunca trae un salto de línea).
     */
    var discountReasonRequired: Boolean
        get() = prefs.getBoolean(KEY_DISCOUNT_REASON_REQUIRED, false)
        set(value) { prefs.edit().putBoolean(KEY_DISCOUNT_REASON_REQUIRED, value).apply() }

    var discountReasons: List<String>
        get() = prefs.getString(KEY_DISCOUNT_REASONS, null)?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
        set(value) { prefs.edit().putString(KEY_DISCOUNT_REASONS, value.joinToString("\n")).apply() }

    /** Last known switch for the active venue, cleared when leaving that venue. */
    var exchangesEnabled: Boolean
        get() = prefs.getBoolean(KEY_EXCHANGES_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_EXCHANGES_ENABLED, value).apply() }

    /** «Sólo saldo a favor» y si el servidor sabe darlo, de la sucursal activa; se borran al dejarla, como el «Cambio». */
    var storeCreditOnly: Boolean
        get() = prefs.getBoolean(KEY_STORE_CREDIT_ONLY, false)
        set(value) { prefs.edit().putBoolean(KEY_STORE_CREDIT_ONLY, value).apply() }
    /**
     * Codex POS r4 #2 y #3: el redondeo de efectivo vive en UNA sola llave por sucursal (`cash_rounding_mode_<venueId>`) y no hay copia
     * global: al arrancar se lee sólo la de la sucursal activa, así que cambiar de sucursal no depende de borrar nada. Se escribe con
     * `commit()`; con `false` la memoria de SharedPreferences ya trae el valor nuevo, así que quien llama lo publica igual y deja la
     * huella sin aplicar para reescribirlo en el siguiente sondeo (Codex POS r5 #1 y #2). En la llave, `""` = no redondea.
     */
    fun guardarModoDeRedondeo(venueId: String, modo: String?): Boolean =
        prefs.edit().putString(llaveDeRedondeo(venueId), modo ?: "").commit()

    /** La llave de la sucursal: null = nunca se guardó; `""` = no redondea. Las dos, para el cobro, son «sin redondeo». */
    fun modoDeRedondeoDeLaSucursal(venueId: String): String? = prefs.getString(llaveDeRedondeo(venueId), null)

    fun olvidarModoDeRedondeoDeLaSucursal(venueId: String): Boolean = prefs.edit().remove(llaveDeRedondeo(venueId)).commit()

    private fun llaveDeRedondeo(venueId: String) = "cash_rounding_mode_$venueId"
    /** `null` = el servidor no lo dijo (servidor anterior): la opción no aparece; `false` = sin llaves: sale en gris. */
    var storeCreditAvailable: Boolean?
        get() = if (prefs.contains(KEY_STORE_CREDIT_AVAILABLE)) prefs.getBoolean(KEY_STORE_CREDIT_AVAILABLE, false) else null
        set(value) {
            if (value == null) prefs.edit().remove(KEY_STORE_CREDIT_AVAILABLE).apply()
            else prefs.edit().putBoolean(KEY_STORE_CREDIT_AVAILABLE, value).apply()
        }

    /**
     * Permissions for the active venue (e.g. "reservations:create", "menu:read").
     * Server resolves these per-venue from role + custom overrides; client mirrors them
     * to gate UI affordances. See server lib/permissions.ts DEFAULT_PERMISSIONS.
     */
    /**
     * Cola DURABLE del cajón, POR VENUE (JSON): cierres, ingresos y retiros que el server todavía no
     * confirmó. Se guarda ANTES de intentar la red (Codex, 2ª auditoría): si el proceso muere entre
     * cerrar en local y encolar, el cierre no se pierde. Ver `CashDrawerRepository.reproducirPendientes`.
     */
    fun pendingDrawerOpsJson(venueId: String): String? = prefs.getString("pendingDrawerOps.$venueId", null)

    /**
     * 🔴 `commit()`, NO `apply()` (hallazgo M2). `apply()` escribe a disco de forma ASÍNCRONA: si
     * el proceso muere entre encolar y el flush, la intención —el fondo que el cajero acaba de
     * contar, o su retiro— se pierde, que es justo lo que esta cola existe para impedir. `commit()`
     * cuesta unos milisegundos en un camino que ya iba a tocar la red; la cola del cajón es lo
     * único de esta clase que se escribe en el camino del dinero.
     */
    fun setPendingDrawerOpsJson(venueId: String, value: String?) = guardarDelCajon("pendingDrawerOps.$venueId", value)

    /** El disco no guardó una marca del cajón ni al segundo intento ([guardarDelCajon]). */
    class NoSeGuardoEnDisco(llave: String) : IllegalStateException("No se pudo guardar «$llave» en el disco")

    /**
     * hz:211a4ce9:D3: la cola y las marcas del cajón se escriben con `commit()` y se USA su resultado. Si da `false` se intenta
     * una vez más; si vuelve a fallar, la memoria regresa a lo que había (en ANDROID, `SharedPreferences` ya trae el valor nuevo
     * aunque el disco no lo haya guardado; en WINDOWS `PreferenciasEnArchivo` ya lo regresa sola) y se lanza [NoSeGuardoEnDisco]:
     * quien llama no sigue como si se hubiera guardado. Así, en las dos, lo que se relee es lo que hay en el disco.
     */
    private fun guardarDelCajon(llave: String, valor: String?) {
        // Codex r1 #6: un valor anterior que no se puede descifrar no frena la escritura (quien lo lee ya lo trata como vacío).
        val antes = runCatching { prefs.getString(llave, null) }.getOrNull()
        if (prefs.edit().putString(llave, valor).commit()) return
        if (prefs.edit().putString(llave, valor).commit()) return
        prefs.edit().putString(llave, antes).commit()
        throw NoSeGuardoEnDisco(llave)
    }

    /**
     * Avisos de que una apertura terminó ADOPTANDO la caja de alguien más (hallazgo I1). Durable
     * por el mismo motivo que la cola: el cajero tiene que verlo aunque la app se reinicie antes.
     */
    fun drawerAdoptionNoticesJson(venueId: String): String? = prefs.getString("drawerAdoptionNotices.$venueId", null)
    fun setDrawerAdoptionNoticesJson(venueId: String, value: String?) {
        prefs.edit().putString("drawerAdoptionNotices.$venueId", value).commit()
    }

    /**
     * Alias de las cajas de ESTE aparato, POR VENUE (JSON): «id local de la caja → id que le dio el servidor» (efectivo sin
     * red en el turno correcto, 21-oct-2026). Un cobro guardado con el id local de su caja viaja con el del servidor. Durable
     * y con `commit()` por lo mismo que la cola del cajón: se escribe ANTES de reapuntar la cola, y si se perdiera, el cobro
     * subiría sin su caja. Ver `CashDrawerRepository.idDeCajaParaElServidor`.
     */
    fun drawerSessionAliasesJson(venueId: String): String? = prefs.getString("drawerSessionAliases.$venueId", null)
    fun setDrawerSessionAliasesJson(venueId: String, value: String?) = guardarDelCajon("drawerSessionAliases.$venueId", value)

    /**
     * Cajas que este aparato contó y cerró, pero cuyo cierre ya lo había firmado OTRO aparato (el servidor contestó 404 al
     * cierre, hz:de3ca3e4:D1), POR VENUE (JSON), con la marca de si el cajero ya vio el aviso. Aparte de Room: el historial
     * reescribe la fila de la caja con el corte del otro aparato, y la marca no puede irse con ella.
     */
    fun drawerClosedElsewhereJson(venueId: String): String? = prefs.getString("drawerClosedElsewhere.$venueId", null)
    fun setDrawerClosedElsewhereJson(venueId: String, value: String?) = guardarDelCajon("drawerClosedElsewhere.$venueId", value)

    /**
     * Cajas cuyo cierre el SERVIDOR confirmó con el 200 corto del reintento (sin importes ni movimientos), POR VENUE (JSON): su
     * corte sigue «por confirmar» hasta que el historial traiga el oficial (hz:de3ca3e4:D1). Aparte de la cola: el cierre ya salió.
     */
    fun drawerCortesPorVerificarJson(venueId: String): String? = prefs.getString("drawerCortesPorVerificar.$venueId", null)
    fun setDrawerCortesPorVerificarJson(venueId: String, value: String?) = guardarDelCajon("drawerCortesPorVerificar.$venueId", value)

    /**
     * «Llegó después» de las cajas cerradas, POR VENUE (JSON: id de la caja → lo que el SERVIDOR registró después de firmarla;
     * hz:de3ca3e4:D1, plan v12 §5). Aparte de Room: se reimprime sin red con lo último que dijo el servidor.
     */
    fun drawerLlegoDespuesJson(venueId: String): String? = prefs.getString("drawerLlegoDespues.$venueId", null)
    fun setDrawerLlegoDespuesJson(venueId: String, value: String?) = guardarDelCajon("drawerLlegoDespues.$venueId", value)

    var venuePermissions: List<String>
        get() {
            val raw = deLaSesion(KEY_VENUE_PERMISSIONS) ?: return emptyList()
            return try {
                json.decodeFromString(raw)
            } catch (_: Exception) {
                emptyList()
            }
        }
        set(value) {
            prefs.edit().putString(KEY_VENUE_PERMISSIONS, json.encodeToString(value)).apply()
        }

    /**
     * `true` sólo cuando [venuePermissions] es la lista vigente que calcula el SERVIDOR: la de `permisosDeLaSesion`, o la del
     * login / cambio de usuario / cambio de sucursal cuando su venue trae `permisosVigentes` (H3). Sin esa marca (servidor
     * viejo) esas listas pueden ser de antes de que existiera un permiso (retiro con gerente, r3 #4), y cerrar sesión la
     * apaga. Ver `puedeRetirar`.
     */
    var listaDePermisosVigente: Boolean
        get() = prefs.getBoolean(KEY_LISTA_DE_PERMISOS_VIGENTE, false) && !cerradaSinGuardar()   // ver [deLaSesion]
        set(value) { prefs.edit().putBoolean(KEY_LISTA_DE_PERMISOS_VIGENTE, value).apply() }

    /**
     * hz:a3cf9914:D28 (4c): `true` si [venuePermissions] la guardó una app que ya decide las secciones del POS (Inventario,
     * Transacciones, Caja) por sus casillas. Una lista guardada por la app de antes no las trae aunque el dueño no haya
     * quitado nada: sin esta marca cada sección decide por puesto, como antes (Codex 4c r1 #4). Depende de publicar el
     * SERVIDOR antes que la app, la regla de siempre.
     */
    var listaConSecciones: Boolean
        get() = prefs.getBoolean(KEY_LISTA_CON_SECCIONES, false) && !cerradaSinGuardar()   // ver [deLaSesion]
        set(value) { prefs.edit().putBoolean(KEY_LISTA_CON_SECCIONES, value).apply() }

    /** hz:e255fb63:D1: como [listaConSecciones], para la casilla del cajón: `true` si la guardó una app que ya la conoce. */
    var listaConCajon: Boolean
        get() = prefs.getBoolean(KEY_LISTA_CON_CAJON, false) && !cerradaSinGuardar()   // ver [deLaSesion]
        set(value) { prefs.edit().putBoolean(KEY_LISTA_CON_CAJON, value).apply() }

    /**
     * Guarda la lista vigente y su marca en UNA escritura, sólo si sigue siendo la sesión ([sello]) y la sucursal
     * ([venueId]) que mandaron la petición: una respuesta tardía no pisa los permisos de quien entró después (patrón D4).
     */
    @Synchronized
    fun guardarPermisosDeLaSesionSi(sello: Long, venueId: String, permisos: List<String>): Boolean {
        if (generacion != sello || this.venueId != venueId) return false
        // Codex 4c r2 #2: la copia de esta sucursal en [venuesList] es la que instala «Cambiar de sucursal» sin red: también se pone al día.
        fun copiaAlDia(v: StoredVenue) = v.permisosVigentes && v.listaConSecciones && v.listaConCajon && v.permissions.toSet() == permisos.toSet()
        fun yaValen() = listaDePermisosVigente && listaConSecciones && listaConCajon && permisos.toSet() == venuePermissions.toSet() &&
            venuesList.none { it.id == venueId && !copiaAlDia(it) }
        // La misma lista ya vigente no se vuelve a escribir: el sondeo de ajustes no toca el disco en cada vuelta.
        if (yaValen()) return true
        // Codex 4c r3 #3: la lista de la sesión y la copia de la sucursal van en UNA escritura del mismo archivo. Un apagón deja las dos
        // viejas o las dos nuevas: al reabrir sin red no regresa un permiso quitado por la que no alcanzó a guardarse.
        val sucursales = venuesList
        val editor = prefs.edit().putString(KEY_VENUE_PERMISSIONS, json.encodeToString(permisos))
            .putBoolean(KEY_LISTA_DE_PERMISOS_VIGENTE, true).putBoolean(KEY_LISTA_CON_SECCIONES, true)
            .putBoolean(KEY_LISTA_CON_CAJON, true)
        if (sucursales.any { it.id == venueId }) {
            val alDia = sucursales.map {
                if (it.id == venueId) it.copy(permissions = permisos, permisosVigentes = true, listaConSecciones = true, listaConCajon = true) else it
            }
            editor.putString(KEY_VENUES_LIST, json.encodeToString(alDia))
        }
        // Con `apply()` y releyendo, como [clearSession]: en ANDROID la pantalla no espera al disco (Codex r3 #3).
        editor.apply()
        if (yaValen()) return true
        // hz:66afeac5:D6: el disco no guardó la lista (WINDOWS deja en memoria la anterior, o una sin la marca de vigente): un permiso
        // quitado seguiría valiendo en esta caja. Se cierra la sesión, como el relevo que no se guarda.
        clearSession()
        return false
    }

    /**
     * El nombre vigente del puesto ([nombreDelPuesto]) en la copia de la sucursal, con las mismas guardas que [guardarPermisosDeLaSesionSi] y
     * sólo si el puesto sigue siendo [role]. Es un texto: si el disco no lo guarda, se queda el anterior.
     */
    @Synchronized
    fun guardarNombreDelPuestoSi(sello: Long, venueId: String, role: String, nombre: String) {
        if (generacion != sello || this.venueId != venueId || nombre.isBlank()) return
        val sucursales = venuesList
        if (sucursales.none { it.id == venueId && it.role == role && it.roleDisplayName != nombre }) return   // ya está: el sondeo no toca el disco
        venuesList = sucursales.map { if (it.id == venueId) it.copy(roleDisplayName = nombre) else it }
    }

    /** Ajustes sin secretos por negocio; "null" distingue un 404 de una caché que nunca existió. */
    fun leerAjustesDeTarjetas(venueId: String): String? = plainPrefs.getString("giftCardSettings.$venueId", null)

    fun guardarAjustesDeTarjetas(venueId: String, json: String?) {
        plainPrefs.edit().putString("giftCardSettings.$venueId", json ?: "null").apply()
    }

    // SharedPreferences puede cambiar en memoria incluso si commit() falla. Ese valor no autoriza un cobro.
    private var preparacionesDeMesaInciertas: MutableSet<String>? = null

    @Synchronized
    fun leerPreparacionDeMesa(venueId: String, orderId: String): PreparacionDeMesa? {
        val operador = checkNotNull(operadorDePreparacion(venueId, orderId, generacion)) { "Cambió la sesión de la mesa" }
        val planes = leerPreparacionesDeMesa(llaveDePreparacion(venueId, orderId))
        check(planes.none { (id, plan) -> id != operador && plan.intento != null }) {
            "Esta cuenta tiene un cobro pendiente de otro operador"
        }
        return planes[operador]
    }

    /**
     * Compara la revisión durable antes de guardar. Crear requiere [revisionEsperada] nula.
     * Un intento se guarda con el sello de quien lo autorizó, antes de pedir dinero al motor.
     */
    @Synchronized
    fun guardarPreparacionDeMesa(
        venueId: String,
        orderId: String,
        revisionEsperada: Long?,
        preparacion: PreparacionDeMesa,
        selloEsperado: Long = generacion,
    ): Boolean {
        val operador = operadorDePreparacion(venueId, orderId, selloEsperado) ?: return false
        val llave = llaveDePreparacion(venueId, orderId)
        val planes = runCatching { leerPreparacionesDeMesa(llave) }.getOrNull() ?: return false
        val anterior = planes[operador]
        if (anterior?.revision != revisionEsperada || revisionEsperada == Long.MAX_VALUE) return false
        if (planes.any { (id, plan) -> id != operador && plan.intento != null }) return false
        val intentoAnterior = anterior?.intento
        if (intentoAnterior != null && preparacion.intento != null) return false

        val siguiente = preparacion.copy(revision = (revisionEsperada ?: 0) + 1)
        if (!PersistenciaPreparacionDeMesa.esValido(operador, siguiente)) return false
        return confirmarPreparacionesDeMesa(llave, planes + (operador to siguiente))
    }

    @Synchronized
    fun retirarPreparacionDeMesa(
        venueId: String,
        orderId: String,
        revisionEsperada: Long,
        selloEsperado: Long = generacion,
    ): Boolean {
        val operador = operadorDePreparacion(venueId, orderId, selloEsperado) ?: return false
        val llave = llaveDePreparacion(venueId, orderId)
        val planes = runCatching { leerPreparacionesDeMesa(llave) }.getOrNull() ?: return false
        val anterior = planes[operador] ?: return false
        if (anterior.revision != revisionEsperada || anterior.revision == Long.MAX_VALUE ||
            anterior.intento != null || anterior.numerosAutorizados.isNotEmpty()
        ) return false
        // Quitamos su contenido y conservamos una revisión vacía para vetar escrituras de una pantalla vieja.
        val retirada = PreparacionDeMesa(revision = anterior.revision + 1, siguienteNumero = anterior.siguienteNumero)
        return confirmarPreparacionesDeMesa(llave, planes + (operador to retirada))
    }

    /**
     * H47 y H76: la cuenta [orderId] ya es de otro tamaño (se separó, se dividió o se juntó con otra, también desde el plano). La propina elegida
     * en «Pagar» y sin cobrar era del total de antes: se borra y su cobro la vuelve a preguntar. La de todos, no sólo la de quien está: pudo
     * entrar otra persona mientras contestaba el SERVIDOR (hz:dcc82294:D6). Con pagos preparados no se toca nada: ya cuentan con ella.
     */
    @Synchronized
    fun olvidarPropinaSinCobrar(venueId: String, orderId: String) {
        val llave = llaveDePreparacion(venueId, orderId)
        val planes = runCatching { leerPreparacionesDeMesa(llave) }.getOrNull() ?: return
        val sinPropina = planes.mapValues { (_, plan) ->
            if (plan.propinaPendienteCents > 0 && plan.pagos.isEmpty() && plan.intento == null) plan.copy(propinaPendienteCents = 0, revision = plan.revision + 1) else plan
        }
        if (sinPropina != planes) confirmarPreparacionesDeMesa(llave, sinPropina)
    }

    private fun operadorDePreparacion(venueId: String, orderId: String, sello: Long): String? =
        userId?.takeIf { it.isNotBlank() && generacion == sello && this.venueId == venueId && orderId.isNotBlank() }

    private fun llaveDePreparacion(venueId: String, orderId: String) = "preparacionMesa.${venueId.length}.$venueId.$orderId"

    private fun leerPreparacionesDeMesa(llave: String): Map<String, PreparacionDeMesa> {
        check(preparacionesDeMesaInciertas?.contains(llave) != true) { "No consta la escritura del plan de cobro" }
        return PersistenciaPreparacionDeMesa.leer(prefs.getString(llave, null))
    }

    private fun confirmarPreparacionesDeMesa(llave: String, planes: Map<String, PreparacionDeMesa>): Boolean {
        val guardado = runCatching {
            val editor = prefs.edit()
            editor.putString(llave, PersistenciaPreparacionDeMesa.escribir(planes)).commit()
        }.getOrDefault(false)
        if (!guardado) {
            val inciertas = preparacionesDeMesaInciertas ?: mutableSetOf<String>().also { preparacionesDeMesaInciertas = it }
            inciertas.add(llave)
        }
        return guardado
    }

    /** hz:66afeac5:D6: tras una salida que el disco no guardó (WINDOWS deja en memoria a quien salió), no hay llaves: nadie manda
     *  peticiones, abre el candado ni da la sesión por abierta con las de quien salió. La entrada siguiente sube la generación. */
    var accessToken: String?
        get() = deLaSesion(KEY_ACCESS_TOKEN)
        set(value) = prefs.edit().putString(KEY_ACCESS_TOKEN, value).apply()

    var refreshToken: String?
        get() = deLaSesion(KEY_REFRESH_TOKEN)
        set(value) = prefs.edit().putString(KEY_REFRESH_TOKEN, value).apply()

    /**
     * Los cobros con TARJETA cuyo desenlace NO consta (ver [PendientesDeTarjeta]): VARIOS a la vez desde el 25-sep.
     *
     * 🔴 Viven en disco a propósito: son lo único que impide un segundo cargo cuando la app
     * muere, el cajero cambia de pestaña, o se va a Transacciones a ver si el pago entró —
     * que es justo lo que hace la gente frente a la pantalla "Cobro sin confirmar". En RAM
     * esa ceremonia se evapora y el siguiente "Cobrar" arranca limpio, sin advertencia.
     *
     * Cada cobro se escribe ANTES del POST y se borra SÓLO cuando su desenlace consta (cobró o no
     * cobró), siempre que corresponda a la misma identidad.
     * **NO se limpia en `clearSession`**: un cobro sin confirmar no deja de existir porque
     * alguien cierre sesión o cambie de venue.
     *
     * La primera lectura migra la llave ÚNICA de versiones anteriores; si la migración no pudo escribirse, se lee igual
     * desde la llave vieja (nunca se pierde). `@Synchronized` como las escrituras: una lectura que migra en paralelo a
     * [persistPendingCardCharge] escribiría su lista vieja ENCIMA de la que ya trae el cobro nuevo, y ese pendiente se
     * perdería.
     */
    val pendingCardChargesJson: String?
        @Synchronized get() = prefs.getString(KEY_PENDING_CARD_CHARGES, null) ?: migrarLlaveUnica()

    /**
     * 🔴 La llave única vieja sólo se LEE aquí, una vez, para pasarla a la lista. Nadie la vuelve a escribir: con la lista
     * ya creada, un escritor que siguiera en la llave vieja escondería su pendiente y la venta siguiente cobraría sin freno.
     */
    private fun migrarLlaveUnica(): String? {
        val migrada = PendientesDeTarjeta.desdeLlaveUnica(
            prefs.getString(KEY_PENDING_CARD_CHARGE, null),
            prefs.getString(KEY_PENDING_CARD_CHARGE_CONTEXT, null),
        ) ?: return null
        // Si la escritura falla, la llave vieja no se borró en disco: se vuelve a migrar en la siguiente lectura.
        prefs.edit().putString(KEY_PENDING_CARD_CHARGES, migrada)
            .remove(KEY_PENDING_CARD_CHARGE).remove(KEY_PENDING_CARD_CHARGE_CONTEXT).commit()
        return migrada
    }

    /** Payment-only synchronous journal: no network authorization before a checked commit. */
    @Synchronized
    fun persistPendingCardCharge(requestId: String, orderId: String?, contextJson: String): Boolean =
        escribirPendientes { PendientesDeTarjeta.agregar(it, requestId, orderId, contextJson) }

    /**
     * H2 (26-sep): un cobro que SÍ pasó se MARCA en su lugar (o vuelve, marcado, si este proceso lo había soltado) y se queda
     * hasta el «Entendido» de ESE cobro: la venta siguiente, o reabrir la app, ya no lo callan.
     */
    @Synchronized
    fun persistCobroQueSiPaso(requestId: String, orderId: String?, contextJson: String, cobradoEn: Long): Boolean {
        // 🔴 hz:83064746:D5: si era una venta de mostrador, en el MISMO commit queda «esta venta ya la pagó una tarjeta». No hay instante
        // en que el aparato sepa del cobro y la venta se pueda cobrar otra vez, aunque la app muera aquí.
        val venta = PendientesDeTarjeta.ventaDe(contextJson)
        return escribirPendientes(ademas = { editor ->
            venta?.let {
                editor.putString(KEY_VENTAS_COBRADAS_CON_TARJETA, com.avoqado.pos.payment.domain.VentasCobradasConTarjeta.anotar(
                    ventasCobradasConTarjetaJson, requestId, it, PendientesDeTarjeta.creadoEn(contextJson) ?: cobradoEn))
            }
        }) { PendientesDeTarjeta.agregar(it, requestId, orderId, contextJson, cobrado = true, cobradoEn = cobradoEn) }
    }

    /**
     * hz:83064746:D5: [com.avoqado.pos.payment.domain.VentasCobradasConTarjeta]. En `commit()` y **NO se limpia en `clearSession`**:
     * una venta pagada sigue pagada aunque entre otra persona.
     */
    val ventasCobradasConTarjetaJson: String?
        @Synchronized get() = prefs.getString(KEY_VENTAS_COBRADAS_CON_TARJETA, null)

    /** hz:83064746:D5: su propio cobro ya aplicó ese pago a la venta. */
    @Synchronized
    fun olvidarVentaCobrada(requestId: String): Boolean = prefs.edit().putString(KEY_VENTAS_COBRADAS_CON_TARJETA,
        com.avoqado.pos.payment.domain.VentasCobradasConTarjeta.quitar(ventasCobradasConTarjetaJson, requestId)).commit()

    @Synchronized
    fun removePendingCardCharge(requestId: String) {
        escribirPendientes { PendientesDeTarjeta.quitar(it, requestId) }
    }

    /**
     * Tienda híbrida (R100): los cobros con tarjeta de la bandeja que este aparato ya dio por buenos y la lista del servidor aún no
     * cuenta (`FoliosCobradosConTarjeta`). En `commit()` y **NO se limpia en `clearSession`**, como la lista de cobros pendientes.
     * Toda escritura lee y escribe bajo ESTE candado: la escriben la bandeja y `TerminalPaymentService`.
     */
    val foliosCobradosConTarjetaJson: String?
        @Synchronized get() = prefs.getString(KEY_FOLIOS_COBRADOS_CON_TARJETA, null)

    @Synchronized
    fun escribirFoliosCobradosConTarjeta(nueva: (String?) -> String): Boolean =
        prefs.edit().putString(KEY_FOLIOS_COBRADOS_CON_TARJETA, nueva(foliosCobradosConTarjetaJson)).commit()

    /**
     * R100: un cobro con tarjeta que SÍ pasó sale de la lista de pendientes y, en el MISMO `commit`, deja su marca de la bandeja
     * ([marcas]). No hay instante en que el aparato no sepa de ese dinero: antes lo dice la lista, después la marca.
     */
    @Synchronized
    fun quitarCobroYAnotarFolio(requestId: String, marcas: (String?) -> String): Boolean =
        escribirPendientes(ademas = { it.putString(KEY_FOLIOS_COBRADOS_CON_TARJETA, marcas(foliosCobradosConTarjetaJson)) }) {
            PendientesDeTarjeta.quitar(it, requestId)
        }

    /**
     * D12 (final fix ronda 2, R2-1): los cobros NO efectivo que ESTE aparato confirmó sobre una orden y que la copia de «Pedidos»
     * todavía no aplicó (`orders.data.CuentasCobradasAqui`). En `commit()` y **NO se limpia en `clearSession`**, como la lista de
     * cobros pendientes.
     */
    val cuentasCobradasAquiJson: String?
        @Synchronized get() = prefs.getString(KEY_CUENTAS_COBRADAS_AQUI, null)

    @Synchronized
    fun escribirCuentasCobradasAqui(nueva: (String?) -> String): Boolean =
        prefs.edit().putString(KEY_CUENTAS_COBRADAS_AQUI, nueva(cuentasCobradasAquiJson)).commit()

    /**
     * R2-1: un cobro con tarjeta que SÍ pasó sale de la lista de pendientes y, en el MISMO `commit`, deja su marca para la copia de
     * «Pedidos» ([marcas]). Como [quitarCobroYAnotarFolio]: no hay instante en que el aparato sepa del cobro y la copia lo ofrezca.
     */
    @Synchronized
    fun quitarCobroYAnotarCuenta(requestId: String, marcas: (String?) -> String): Boolean =
        escribirPendientes(ademas = { it.putString(KEY_CUENTAS_COBRADAS_AQUI, marcas(cuentasCobradasAquiJson)) }) {
            PendientesDeTarjeta.quitar(it, requestId)
        }

    /**
     * La lista nueva, en UN commit. M-10: si la que había no se pudo leer, en ese MISMO commit se guarda tal cual en
     * [KEY_PENDING_CARD_CHARGES_ILEGIBLE] — antes se leía como vacía y la escritura siguiente la borraba de verdad.
     */
    private fun escribirPendientes(
        /** R100: otra llave que va en el MISMO commit (la marca de la bandeja). */
        ademas: (android.content.SharedPreferences.Editor) -> Unit = {},
        nueva: (String?) -> String,
    ): Boolean {
        val crudo = pendingCardChargesJson
        val editor = prefs.edit().putString(KEY_PENDING_CARD_CHARGES, nueva(crudo))
        ademas(editor)
        PendientesDeTarjeta.ilegible(crudo)?.let {
            android.util.Log.w("💳", "⚠️ La lista de cobros pendientes no se pudo leer (${it.length} caracteres): se respalda antes de escribir encima")
            editor.putString(KEY_PENDING_CARD_CHARGES_ILEGIBLE, it)
        }
        return editor.commit()
    }

    // MARK: - Biometric Data (NOT cleared on logout)

    private var solicitudesCargadas = false
    private var solicitudesConfirmadas: String? = null
    private var respaldoSolicitudesConfirmado: String? = null
    val giftCardRequestsJson: String?
        @Synchronized get() {
            if (!solicitudesCargadas) {
                solicitudesConfirmadas = prefs.getString(KEY_GIFT_CARD_REQUESTS, null)
                respaldoSolicitudesConfirmado = prefs.getString(KEY_GIFT_CARD_REQUESTS_ILEGIBLE, null)
                solicitudesCargadas = true
            }
            return solicitudesConfirmadas
        }
    @Synchronized
    fun escribirSolicitudesDeTarjeta(nueva: (String?) -> String?): Boolean {
        val raw = giftCardRequestsJson
        val siguiente = nueva(raw) ?: return false
        val editor = prefs.edit().putString(KEY_GIFT_CARD_REQUESTS, siguiente)
        val ilegible = com.avoqado.pos.giftcards.domain.SolicitudesDeTarjeta.ilegible(raw)
        ilegible?.let { editor.putString(KEY_GIFT_CARD_REQUESTS_ILEGIBLE, it) }
        if (!editor.commit()) return false
        solicitudesConfirmadas = siguiente
        if (ilegible != null) respaldoSolicitudesConfirmado = ilegible
        return true
    }

    /**
     * hz:655766e6:D1: los avisos «Cobro con saldo recuperado» que nadie ha visto (JSON del resolutor de tarjetas). Viven en disco
     * para que la app cerrada o «Cambiar usuario» no los borre antes de que alguien de la sucursal toque «Entendido».
     */
    val avisosDeSaldoRecuperadoJson: String? get() = prefs.getString(KEY_AVISOS_SALDO_RECUPERADO, null)
    fun escribirAvisosDeSaldoRecuperado(json: String): Boolean = prefs.edit().putString(KEY_AVISOS_SALDO_RECUPERADO, json).commit()

    var isBiometricLoginEnabled: Boolean
        get() = plainPrefs.getBoolean(KEY_BIOMETRIC_ENABLED, false)
        set(value) = plainPrefs.edit().putBoolean(KEY_BIOMETRIC_ENABLED, value).apply()

    var biometricRefreshToken: String?
        get() = prefs.getString(KEY_BIOMETRIC_REFRESH_TOKEN, null)
        set(value) = prefs.edit().putString(KEY_BIOMETRIC_REFRESH_TOKEN, value).apply()

    var biometricUserEmail: String?
        get() = prefs.getString(KEY_BIOMETRIC_USER_EMAIL, null)
        set(value) = prefs.edit().putString(KEY_BIOMETRIC_USER_EMAIL, value).apply()

    var biometricUserId: String?
        get() = prefs.getString(KEY_BIOMETRIC_USER_ID, null)
        set(value) = prefs.edit().putString(KEY_BIOMETRIC_USER_ID, value).apply()

    var biometricVenueId: String?
        get() = prefs.getString(KEY_BIOMETRIC_VENUE_ID, null)
        set(value) = prefs.edit().putString(KEY_BIOMETRIC_VENUE_ID, value).apply()

    // MARK: - Device Data

    var serialNumber: String
        get() {
            val existing = prefs.getString(KEY_SERIAL_NUMBER, null)
            if (existing != null) return existing
            val generated = "AVQD-${UUID.randomUUID().toString().replace("-", "").take(12).uppercase()}"
            prefs.edit().putString(KEY_SERIAL_NUMBER, generated).apply()
            return generated
        }
        set(value) = prefs.edit().putString(KEY_SERIAL_NUMBER, value).apply()

    var terminalId: String?
        get() = prefs.getString(KEY_TERMINAL_ID, null)
        set(value) = prefs.edit().putString(KEY_TERMINAL_ID, value).apply()

    var userPin: String?
        get() = prefs.getString(KEY_USER_PIN, null)
        set(value) = prefs.edit().putString(KEY_USER_PIN, value).apply()

    val selectedStaffIdForCurrentVenue: String?
        get() = if (vendiendoEsDeOtraSesion()) null else plainPrefs.getString(selectedStaffIdKey(), null)

    val selectedStaffNameForCurrentVenue: String?
        get() = if (vendiendoEsDeOtraSesion()) null else plainPrefs.getString(selectedStaffNameKey(), null)

    /**
     * hz:66afeac5:D6 (Codex r3 #1): «Vendiendo» y las llaves viven en dos archivos. Si se va la luz entre los dos (cambio por PIN), al
     * reabrir uno es de quien entraba y el otro de quien estaba: lo elegido en otra sesión no vale y vende quien está adentro. Sin dueño
     * guardado (una versión anterior de la app) vale, como siempre.
     */
    private fun vendiendoEsDeOtraSesion(): Boolean =
        plainPrefs.getString(KEY_VENDIENDO_LO_ELIGIO, null).let { it != null && it != userId }

    var calendarViewForCurrentVenue: String?
        get() = plainPrefs.getString(calendarViewKey(), null)
        set(value) {
            plainPrefs.edit().putString(calendarViewKey(), value).apply()
        }

    var showClassSessionsForCurrentVenue: Boolean
        get() = plainPrefs.getBoolean(showClassSessionsKey(), true)
        set(value) {
            plainPrefs.edit().putBoolean(showClassSessionsKey(), value).apply()
        }

    /** Plano en el POS (spec 2026-10-09 §4.2): la pestaña de área que se dejó abierta, por aparato y venue. */
    fun floorAreaTab(venueId: String): String? = plainPrefs.getString("${KEY_FLOOR_AREA_TAB_PREFIX}_$venueId", null)

    fun setFloorAreaTab(venueId: String, tabKey: String) {
        plainPrefs.edit().putString("${KEY_FLOOR_AREA_TAB_PREFIX}_$venueId", tabKey).apply()
    }

    /**
     * Sellos tardíos (spec §4.1): el último `stampsEnabled` que dijo el servidor para ESE venue (liga o consulta del
     * sello). Decide si una venta encolada sin red puede prometer «El sello se suma al sincronizar», también después de
     * reiniciar la app sin red. null = este aparato nunca lo supo ⇒ no se promete. No es dato personal: va en las
     * preferencias simples, como la pestaña del plano.
     */
    fun programaDeSellosActivo(venueId: String): Boolean? {
        val llave = "${KEY_PROGRAMA_DE_SELLOS_PREFIX}_$venueId"
        return if (plainPrefs.contains(llave)) plainPrefs.getBoolean(llave, false) else null
    }

    fun setProgramaDeSellosActivo(venueId: String, activo: Boolean) {
        plainPrefs.edit().putBoolean("${KEY_PROGRAMA_DE_SELLOS_PREFIX}_$venueId", activo).apply()
    }

    fun saveSelectedStaffForCurrentVenue(staffId: String, staffName: String) {
        val currentVenueId = venueId ?: return
        plainPrefs.edit()
            .putString(selectedStaffIdKey(currentVenueId), staffId)
            .putString(selectedStaffNameKey(currentVenueId), staffName)
            .putString(KEY_VENDIENDO_LO_ELIGIO, userId)
            .apply()
    }

    /**
     * D66 (13-nov, D3): «Vendiendo: X» es de la SESIÓN. Al entrar alguien (contraseña, huella o PIN) vende él en esta
     * sucursal, y se olvida lo que eligió la sesión anterior en TODAS: si no, entraba la cajera y el cobro salía a nombre
     * del gerente que ya se había ido. Elegir otro vendedor dentro de la sesión sigue siendo libre (`selectStaff`).
     * [venueId] es la sucursal a la que entra: se llama ANTES de [saveLogin], que guarda las llaves al final (hz:66afeac5:D6).
     */
    fun venderComoQuienEntra(venueId: String, staffId: String, staffName: String): Boolean {
        val editor = plainPrefs.edit()
        llavesDelVendedorElegido(plainPrefs.all.keys).forEach { editor.remove(it) }
        // hz:66afeac5:D6: espera al disco; quien entra sabe si «Vendiendo» quedó con él (en WINDOWS, si no, seguiría quien salió).
        return editor.putString(selectedStaffIdKey(venueId), staffId)
            .putString(selectedStaffNameKey(venueId), staffName)
            .putString(KEY_VENDIENDO_LO_ELIGIO, staffId)
            .commit()
    }

    fun clearSelectedStaffForCurrentVenue() {
        val currentVenueId = venueId ?: return
        plainPrefs.edit()
            .remove(selectedStaffIdKey(currentVenueId))
            .remove(selectedStaffNameKey(currentVenueId))
            .apply()
    }

    // MARK: - Venues List

    /**
     * Codex 4c r3 #3: vive en el archivo de la sesión ([prefs]), para que [guardarPermisosDeLaSesionSi] guarde la lista de la sesión y la
     * copia de su sucursal en un solo `commit`. Las versiones anteriores la guardaban en [plainPrefs]: se lee de ahí hasta que se escriba.
     */
    var venuesList: List<StoredVenue>
        get() {
            val raw = prefs.getString(KEY_VENUES_LIST, null) ?: plainPrefs.getString(KEY_VENUES_LIST, null) ?: return emptyList()
            return try {
                json.decodeFromString(raw)
            } catch (_: Exception) {
                emptyList()
            }
        }
        set(value) {
            prefs.edit().putString(KEY_VENUES_LIST, json.encodeToString(value)).apply()
        }

    /** Como [venuesList], esperando al disco: la entrada sabe si las sucursales de quien entra quedaron guardadas (hz:66afeac5:D6). */
    fun guardarSucursales(value: List<StoredVenue>, conPin: Boolean): Boolean =
        prefs.edit().putString(KEY_VENUES_LIST, json.encodeToString(value)).putBoolean(KEY_ENTRO_CON_PIN, conPin).commit()

    /**
     * hz:15ec4b14:D12: quien está entró con su PIN, que sólo abre esta sucursal. No se sabe si trabaja en otras (el SERVIDOR no lo dice, a
     * propósito): por eso «Más» lo explica al tocar «Sucursal», en vez de apagarla sin razón o de adivinar.
     */
    val entroConPin: Boolean get() = prefs.getBoolean(KEY_ENTRO_CON_PIN, false)

    /** Venue ACTUAL resuelto desde la lista (por venueId). Fuente robusta para
     *  la pantalla del cliente: el campo suelto `venueName` a veces viene vacío. */
    private val currentVenue: StoredVenue?
        get() = venueId?.let { id -> venuesList.firstOrNull { it.id == id } }

    /**
     * [userRole] como lo llama el negocio («Recepcionista»), hz:2d212ea6:D3. Sólo para PINTAR: lo que la app decide sale de [userRole].
     * Null con un servidor viejo o una sesión de antes de esta versión: quien pinta cae a su traducción.
     */
    val nombreDelPuesto: String?
        get() = userRole?.let { puesto -> currentVenue?.takeIf { it.role == puesto }?.roleDisplayName }

    /** Logo del venue ACTUAL (para la pantalla del cliente en reposo). Null si no tiene. */
    val venueLogo: String?
        get() = currentVenue?.logo

    /** Giro del venue ACTUAL (`Venue.type`). Sólo SUGIERE el modo de punto de venta. */
    val venueType: String?
        get() = currentVenue?.venueType

    // MARK: - Sucursal que no vende (hz:ddfcd1d0:D5, CEDIS fase 0)

    /**
     * De cada sucursal que este aparato conoce: ¿es almacén? ¿vende? Es un dato de la SUCURSAL, no de quien entra: se guarda por
     * id, se suma (nunca se reemplaza la lista) y sobrevive a salir, al relevo y a reiniciar, así que sirve sin red. Lo escriben el
     * login, el relevo por PIN y las tres renovaciones con lo que manda el SERVIDOR. Una sucursal sin dato vende, como antes.
     */
    private var marcasDeVenta: Map<String, MarcaDeSucursal>
        get() = plainPrefs.getString(KEY_MARCAS_DE_VENTA, null)
            ?.let { runCatching { JSON_DEL_CANDADO.decodeFromString<Map<String, MarcaDeSucursal>>(it) }.getOrNull() }
            .orEmpty()
        set(value) {
            plainPrefs.edit().putString(KEY_MARCAS_DE_VENTA, JSON_DEL_CANDADO.encodeToString(value)).apply()
        }

    /** Suma lo que dijo el SERVIDOR. Una marca sin el dato (servidor viejo) no borra la que ya se sabía. */
    @Synchronized
    fun anotarMarcas(marcas: List<MarcaDeSucursal>) {
        val conDato = marcas.filter { it.salesEnabled != null }
        if (conDato.isNotEmpty()) marcasDeVenta = marcasDeVenta + conDato.associateBy { it.venueId }
    }

    /** El aviso si [venueId] no vende; null = vende. */
    fun avisoSinVentasDe(venueId: String?): String? = avisoSinVentas(venueId?.let { marcasDeVenta[it] })

    /** El de la sucursal ACTUAL. */
    val avisoSinVentas: String?
        get() = avisoSinVentasDe(venueId)

    /** Nombre a mostrar del venue: el de la lista si el campo suelto viene vacío. */
    val venueDisplayName: String?
        get() = venueName?.takeIf { it.isNotBlank() } ?: currentVenue?.name

    var biometricVenuesList: List<StoredVenue>
        get() {
            val raw = plainPrefs.getString(KEY_BIOMETRIC_VENUES_LIST, null) ?: return emptyList()
            return try {
                json.decodeFromString(raw)
            } catch (_: Exception) {
                emptyList()
            }
        }
        set(value) {
            plainPrefs.edit().putString(KEY_BIOMETRIC_VENUES_LIST, json.encodeToString(value)).apply()
        }

    // MARK: - Login helpers

    val isLoggedIn: Boolean
        get() = accessToken != null && userId != null &&
            (sidCerradoAlArrancar == null || com.avoqado.pos.bloqueo.sidDelToken(accessToken) != sidCerradoAlArrancar)

    @Synchronized
    fun saveLogin(
        userId: String,
        email: String,
        firstName: String?,
        lastName: String?,
        venueId: String,
        venueName: String,
        venueSlug: String?,
        role: String?,
        accessToken: String,
        refreshToken: String,
        venueTimezone: String? = null,
        venuePermissions: List<String> = emptyList(),
        permisosVigentes: Boolean = false,
        verificadorDePin: com.avoqado.pos.bloqueo.VerificadorDePin? = null,
    ): Boolean {
        // UNA escritura (Codex bloqueo r1 #4): en disco queda la sesión anterior completa o la nueva completa, con su lista de permisos
        // y su marca (H3), y con el verificador del PIN de quien entra (relevo por PIN, [verificadorDePin]) o sin ninguno: una sesión
        // nueva nunca hereda el verificador de la anterior.
        val editor = prefs.edit()
            .conQuienEntra(userId, email, firstName, lastName, venueId, venueName, venueSlug, venueTimezone, role, venuePermissions, permisosVigentes)
            .remove(KEY_SUCURSAL_POR_LIGAR) // el login ya da un token de esta sucursal
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .putString(KEY_REFRESH_TOKEN, refreshToken)
            .remove(KEY_POR_ABRIR)
            .remove(KEY_SID_DE_ENTRADA)
            .conLasGuardadas(sesionesGuardadas.filter { it.staffId != userId })
        val sesion = com.avoqado.pos.bloqueo.sidDelToken(accessToken)?.let { com.avoqado.pos.bloqueo.SesionDelCandado(userId, venueId, it) }
        verificadorDePin?.takeIf { it.esDe(sesion) }?.let { editor.conElVerificador(it) }
        // Se espera al disco: quien instala sabe si quedó guardada. hz:66afeac5:D6: en WINDOWS una entrada que no se guarda deja en
        // memoria la sesión anterior (la de quien salió, si su salida tampoco se guardó); con `apply()` se daba por hecha.
        val guardada = editor.commit()
        com.avoqado.pos.core.util.VenueTimeZone.set(venueTimezone)
        // hz:66afeac5:D6: una entrada que no llegó al disco no queda abierta en memoria (en WINDOWS ahí sigue la sesión anterior). Se
        // marca ANTES de subir la generación: subirla despierta a quien pinta «para esta persona» (anuncios, QA en el aparato 14-dic).
        if (!guardada) cierreSinGuardar = generacion
        generacion++
        return guardada
    }

    /** Quién está en la pantalla y qué puede hacer. Sin verificador: una sesión nueva nunca hereda el de la anterior ([conElVerificador]). */
    private fun SharedPreferences.Editor.conQuienEntra(
        userId: String, email: String, firstName: String?, lastName: String?, venueId: String, venueName: String, venueSlug: String?,
        venueTimezone: String?, role: String?, venuePermissions: List<String>, permisosVigentes: Boolean,
    ): SharedPreferences.Editor = this
        .putString(KEY_USER_ID, userId)
        .putString(KEY_USER_EMAIL, email)
        .putString(KEY_USER_FIRST_NAME, firstName)
        .putString(KEY_USER_LAST_NAME, lastName)
        .putString(KEY_VENUE_ID, venueId)
        .putString(KEY_VENUE_NAME, venueName)
        .putString(KEY_VENUE_SLUG, venueSlug)
        .putString(KEY_VENUE_TIMEZONE, venueTimezone)
        .putString(KEY_USER_ROLE, role)
        .putString(KEY_VENUE_PERMISSIONS, json.encodeToString(venuePermissions))
        .putBoolean(KEY_LISTA_DE_PERMISOS_VIGENTE, permisosVigentes)
        .putBoolean(KEY_LISTA_CON_SECCIONES, true)   // la lista la calculó el SERVIDOR para esta app (4c)
        .putBoolean(KEY_LISTA_CON_CAJON, true)
        .remove(KEY_VERIFICADOR_DE_PIN)
        .remove(KEY_PIN_DE_LA_SESION)

    private fun SharedPreferences.Editor.conElVerificador(v: com.avoqado.pos.bloqueo.VerificadorDePin): SharedPreferences.Editor = this
        .putString(KEY_VERIFICADOR_DE_PIN, com.avoqado.pos.bloqueo.VerificadorDePin.escribir(v))
        .putString(
            KEY_PIN_DE_LA_SESION,
            JSON_DEL_CANDADO.encodeToString(
                com.avoqado.pos.bloqueo.PinDeLaSesion.serializer(),
                com.avoqado.pos.bloqueo.PinDeLaSesion(v.sid, v.pinVersion, tienePin = true),
            ),
        )

    // MARK: - Cada quien conserva su sesión (hz:45c542ef:D4)
    //
    // Al cambiar de persona sin internet (o con algo de la anterior sin subir), la que sale no pierde su sesión: se guarda aparte hasta que
    // sube lo suyo, con el mismo sello que tuvo en la pantalla. Lo de cada quien sale con SU llave. Quien entra sin internet todavía no tiene
    // sesión: lleva una llave que el SERVIDOR no conoce y la credencial con que se abre; el primer 401 la abre (`TokenRefreshAuthenticator`).

    /** Las sesiones de quienes ya no están en la pantalla y conservan algo por subir. A lo más una por persona. */
    val sesionesGuardadas: List<SesionGuardada>
        get() = prefs.getString(KEY_SESIONES_GUARDADAS, null)?.let { json.decodeFromString<List<SesionGuardada>>(it) } ?: emptyList()

    /** El sello de cada guardada, por persona. En memoria, como [generacion]: al reabrir la app ninguna petición de antes sigue viva. */
    private var sellosGuardados: Map<String, Long>? = null

    /** Los que se dan al reabrir la app bajan desde -1: la [generacion] sube desde 0 y nunca chocan. */
    private var ultimoSelloGuardado = 0L

    private fun selloGuardado(staffId: String): Long =
        sellosGuardados?.get(staffId) ?: (--ultimoSelloGuardado).also { sellosGuardados = sellosGuardados.orEmpty() + (staffId to it) }

    private fun SharedPreferences.Editor.conLasGuardadas(quedan: List<SesionGuardada>): SharedPreferences.Editor =
        if (quedan.isEmpty()) remove(KEY_SESIONES_GUARDADAS) else putString(KEY_SESIONES_GUARDADAS, json.encodeToString(quedan))

    private fun porAbrir(): PorAbrir? = prefs.getString(KEY_POR_ABRIR, null)?.let { json.decodeFromString<PorAbrir>(it) }

    /**
     * Con qué demuestra que fue ella lo que hace quien está en la pantalla mientras el SERVIDOR no le abre su sesión: si ya no se la abre
     * (le cambiaron el PIN), lo de la caja lo entrega otra persona y con esto queda a su nombre. `null` = tiene su sesión.
     */
    val firmaSinSesion: String? get() = porAbrir()?.credencial

    private fun deLaPantalla(): SesionGuardada? = userId?.let { SesionGuardada(it, accessToken, refreshToken, porAbrir()) }

    /** La sesión con que salió algo: la de la pantalla o una guardada. `null` = ya no está en esta caja. */
    @Synchronized
    fun sesionDe(sello: Long): SesionGuardada? =
        if (sello == generacion) deLaPantalla() else sesionesGuardadas.firstOrNull { selloGuardado(it.staffId) == sello }

    /** ¿La sesión que [staffId] tiene en esta caja, en la pantalla o guardada, sirve para algo de la sucursal [en]? */
    @Synchronized
    fun sirveLaDe(staffId: String, en: String?): Boolean =
        (deLaPantalla()?.takeIf { it.staffId == staffId } ?: sesionesGuardadas.firstOrNull { it.staffId == staffId })?.sirveEn(en) == true

    /**
     * Con qué sello sale lo que hizo [staffId]: el de su sesión, esté en la pantalla o guardada. Si no tiene ninguna en esta caja (o la fila
     * no dice de quién es), [siNo]: el de quien corre la pasada, como siempre. [en]: de qué sucursal es lo que sale; con una guardada de
     * otra el SERVIDOR lo rechazaría (hz:a50287d5:D1).
     */
    @Synchronized
    fun selloDe(staffId: String?, siNo: Long, en: String? = null): Long = when {
        staffId == null -> siNo
        staffId == userId -> generacion
        sesionesGuardadas.any { it.staffId == staffId && it.sirveEn(en) } -> selloGuardado(staffId)
        else -> siNo
    }

    /** ¿[staffId] tiene su sesión en esta caja, en la pantalla o guardada? */
    @Synchronized
    fun tieneSesion(staffId: String): Boolean = staffId == userId || sesionesGuardadas.any { it.staffId == staffId }

    /** Los sellos de las sesiones que ya se abrieron: con cualquiera de ellas el SERVIDOR abre la de alguien más de esta caja. */
    @Synchronized
    fun sellosConLlave(): List<Long> =
        listOfNotNull(generacion.takeIf { deLaPantalla()?.refresh != null }) +
            sesionesGuardadas.filter { it.refresh != null }.map { selloGuardado(it.staffId) }

    /** Entra [quien] sin internet. `false` = no entró y todo sigue igual: ya entró alguien más, falta ligar la sucursal o el disco no pudo. */
    @Synchronized
    fun entrarSinRed(
        sello: Long, quien: com.avoqado.pos.auth.data.model.UserData, credencial: String, verificador: com.avoqado.pos.bloqueo.VerificadorDePin?,
    ): Boolean {
        val suya = sesionesGuardadas.firstOrNull { it.staffId == quien.id && it.porAbrir == null }
            ?: SesionGuardada(quien.id, access = "$SIN_ABRIR${UUID.randomUUID()}", porAbrir = PorAbrir(credencial, quien.venues.firstOrNull()?.id ?: return false))
        return entrarYConservar(sello, quien, suya, verificador)
    }

    /** Entra [quien] con internet, con la sesión que el SERVIDOR le acaba de abrir, y quien sale conserva la suya. Igual que [entrarSinRed]. */
    @Synchronized
    fun entrarConSuSesion(
        sello: Long, quien: com.avoqado.pos.auth.data.model.UserData, access: String, refresh: String, verificador: com.avoqado.pos.bloqueo.VerificadorDePin?,
    ): Boolean = entrarYConservar(sello, quien, SesionGuardada(quien.id, access, refresh), verificador)

    private fun entrarYConservar(
        sello: Long, quien: com.avoqado.pos.auth.data.model.UserData, suya: SesionGuardada, verificador: com.avoqado.pos.bloqueo.VerificadorDePin?,
    ): Boolean {
        val venue = quien.venues.firstOrNull() ?: return false
        val sale = deLaPantalla()
        if (generacion != sello || sale == null || sale.staffId == quien.id || sucursalPorLigar()) return false
        // El candado de la pantalla se ata a un `sid`. Sin sesión todavía no hay: se le da uno, y se queda aunque después se abra.
        val sidDeEntrada = suya.porAbrir?.let { "local-${UUID.randomUUID()}" }
        val sid = sidDeEntrada ?: com.avoqado.pos.bloqueo.sidDelToken(suya.access)
        val guardada = escribirOTodoIgual { editor ->
            editor.conQuienEntra(
                quien.id, quien.email, quien.firstName, quien.lastName, venue.id, venue.name, venue.slug, venue.timezone, venue.role,
                venue.permisosPorGuardar, venue.permisosVigentes,
            )
            if (sid != null && verificador?.staffId == quien.id && verificador.venueId == venue.id) editor.conElVerificador(verificador.copy(sid = sid))
            editor.putString(KEY_ACCESS_TOKEN, suya.access).putString(KEY_REFRESH_TOKEN, suya.refresh)
                .putString(KEY_POR_ABRIR, suya.porAbrir?.let { json.encodeToString(it) })
                .putString(KEY_SID_DE_ENTRADA, sidDeEntrada)
                .conLasGuardadas(sesionesGuardadas.filter { it.staffId != quien.id } + sale)
        }
        if (!guardada) return false
        sellosGuardados = sellosGuardados.orEmpty() - quien.id + (sale.staffId to generacion)
        com.avoqado.pos.core.util.VenueTimeZone.set(venue.timezone)
        generacion++
        return true
    }

    /**
     * El SERVIDOR abrió la sesión de [credencial]: se guarda donde esté quien entró con ella. `false` = ya no está en esta caja, o el disco no
     * la aceptó: sigue por abrir y la próxima petición lo vuelve a intentar.
     */
    @Synchronized
    fun abrirSiSigue(credencial: String, accessToken: String, refreshToken: String): Boolean {
        if (porAbrir()?.credencial != credencial) {
            return cambiarGuardada({ it.porAbrir?.credencial == credencial }, ::escribirOTodoIgual) {
                it.copy(access = accessToken, refresh = refreshToken, porAbrir = null)
            }
        }
        return escribirOTodoIgual { it.putString(KEY_ACCESS_TOKEN, accessToken).putString(KEY_REFRESH_TOKEN, refreshToken).remove(KEY_POR_ABRIR) }
    }

    /** El SERVIDOR ya no acepta [credencial] (cambió su PIN o ya no trabaja aquí): se cierra la de la pantalla o se quita la guardada. */
    @Synchronized
    fun clearSessionSiSigueLaCredencial(credencial: String, motivo: String? = null): Boolean =
        if (porAbrir()?.credencial == credencial) cerrarPor(motivo) else cambiarGuardada({ it.porAbrir?.credencial == credencial }) { null }

    /**
     * Suelta la guardada de [staffId], que ya no tiene nada por subir. Devuelve su llave de renovación, para cerrarla también en el SERVIDOR;
     * `null` si nunca se abrió, si no había, si a alguien más le falta abrir la suya (puede estarse pidiendo con ésta ahora mismo) o si el
     * disco no lo aceptó (se suelta después).
     */
    @Synchronized
    fun soltarGuardada(staffId: String): String? {
        val suya = sesionesGuardadas.firstOrNull { it.staffId == staffId } ?: return null
        val otras = sesionesGuardadas - suya + listOfNotNull(deLaPantalla())
        if (suya.refresh != null && otras.any { it.porAbrir != null }) return null
        if (!cambiarGuardada({ it.staffId == staffId }, ::escribirOTodoIgual) { null }) return null
        return suya.refresh
    }

    /**
     * Cambia la guardada que cumple [cual], o la quita si [cambio] da `null`. `false` = no hay ninguna, o [escribir] no pudo. Sin [escribir] la
     * memoria manda aunque el disco falle: una llave que el SERVIDOR ya renovó no se regresa a la anterior, que ya no sirve.
     */
    private fun cambiarGuardada(
        cual: (SesionGuardada) -> Boolean,
        escribir: ((SharedPreferences.Editor) -> Unit) -> Boolean = { cambios -> prefs.edit().also(cambios).apply(); true },
        cambio: (SesionGuardada) -> SesionGuardada?,
    ): Boolean {
        val guardadas = sesionesGuardadas
        if (guardadas.none(cual)) return false
        return escribir { it.conLasGuardadas(guardadas.mapNotNull { g -> if (cual(g)) cambio(g) else g }) }
    }

    /** Un `commit` de [cambios]; si el disco no lo acepta, la memoria vuelve a como estaba (en ANDROID ya había cambiado). */
    private fun escribirOTodoIgual(cambios: (SharedPreferences.Editor) -> Unit): Boolean {
        val textos = LLAVES_DE_LA_ENTRADA.associateWith { prefs.getString(it, null) }
        val banderas = listOf(KEY_LISTA_DE_PERMISOS_VIGENTE, KEY_LISTA_CON_SECCIONES, KEY_LISTA_CON_CAJON).associateWith { prefs.getBoolean(it, false) }
        if (prefs.edit().also(cambios).commit()) return true
        prefs.edit().apply {
            textos.forEach { (llave, valor) -> if (valor == null) remove(llave) else putString(llave, valor) }
            banderas.forEach { (llave, valor) -> putBoolean(llave, valor) }
        }.commit()
        return false
    }

    /** La generación y el access, leídos juntos: con qué sesión sale una petición. */
    @Synchronized
    fun selloYAccess(): Pair<Long, String?> = generacion to accessToken

    /** El access de la sesión de [sello], esté en la pantalla o guardada; `null` = ya no está en esta caja. */
    @Synchronized
    fun accessSiSigue(sello: Long): String? = if (generacion == sello) accessToken else sesionDe(sello)?.access

    /** El refresh sólo si la sesión sigue siendo la de [sello] y la sucursal la de [venueId], leídos juntos (Codex código r1 #1). */
    @Synchronized
    fun refreshSiSigue(sello: Long, venueId: String): String? =
        if (generacion == sello && this.venueId == venueId) refreshToken?.takeIf { it.isNotBlank() } else null

    /**
     * El sello y la sucursal de la sesión, leídos juntos: [clearSession] no se cuela entre los dos (candado del modo, Codex b3 #1).
     * Tras una salida no hay sucursal aunque el disco no haya podido borrarla (WINDOWS revierte la memoria si el disco falla, b4 #1).
     */
    @Synchronized
    fun selloYSucursal(): Pair<Long, String?> = generacion to (if (generacion == selloDelCierre) null else venueId)

    /** La generación que dejó la última [clearSession]; -1 si en este proceso nadie ha salido. */
    private var selloDelCierre = -1L


    /** Corre [efecto] sólo si la sesión sigue siendo la de [sello], sin que nada se cuele entre mirar y hacer. */
    @Synchronized
    fun siSigueLaGeneracion(sello: Long, efecto: () -> Unit = {}): Boolean {
        if (generacion != sello) return false
        efecto()
        return true
    }

    /**
     * Instala la sesión de un intento de entrar ([efecto] hace el `saveLogin` y lo demás de ESE login) sólo si nadie
     * entró ni salió desde que empezó ([sello]). Devuelve la generación que quedó, para quien publique después; `null`
     * si se descartó.
     */
    @Synchronized
    fun instalarSiSigue(sello: Long, efecto: () -> Unit): Long? {
        if (generacion != sello) return null
        efecto()
        return generacion
    }

    /**
     * hz:5e806e4b:D7 (B′): cuántos relevos por PIN van en camino («Más › Cambiar usuario» y el candado con relevo). Sube antes de
     * mandar el PIN y baja al terminar de instalar, o de fallar. Contador y no sí/no: la X de un relevo baja SU cuenta y no apaga la
     * de otro que sigue en camino. En memoria y bajo el candado de esta clase; un `Int` (no un objeto) porque hay pruebas que arman
     * esta clase sin constructor.
     */
    private var relevosEnCurso: Int = 0

    /** La generación de la sesión que el SERVIDOR rechazó «por un relevo» mientras uno viajaba (ver [anotarRechazoPorRelevo]). */
    private var rechazadaPorRelevo: Long? = null

    @Synchronized
    fun empezarRelevo() {
        relevosEnCurso++
    }

    /**
     * El autenticador vio un 401 con `code: SESSION_SWITCHED_USER` en una petición que salió con [sello]. Con un relevo en curso
     * devuelve `true` (no se renueva ni se cierra: la consulta recibe su 401) y, si es de la sesión instalada, lo anota para
     * [terminarRelevo]. Sin relevo en curso, `false`: es la respuesta perdida del PIN y sigue el camino de hoy.
     */
    @Synchronized
    fun anotarRechazoPorRelevo(sello: Long?): Boolean {
        if (relevosEnCurso == 0) return false
        if (sello == null || sello == generacion) {
            // También en disco (Codex código r1 #2): si la app muere antes de terminar el relevo, al arrancar se cierra (ver `init`).
            // Si el disco no la acepta, se cierra YA, como hoy (r2 #1): nunca queda una sesión rechazada sin su marca.
            val sid = com.avoqado.pos.bloqueo.sidDelToken(accessToken)
            if (sid != null && !prefs.edit().putString(KEY_SID_RECHAZADO_POR_RELEVO, sid).commit()) {
                clearSessionSiSigueLaGeneracion(generacion)
                return true
            }
            rechazadaPorRelevo = generacion
        }
        return true
    }

    /**
     * Termina un relevo (B′ v3, punto 7). Al terminar el último, si el SERVIDOR ya rechazó por un relevo la sesión que sigue
     * instalada (no entró nadie: X, 5xx, respuesta perdida), se cierra como hoy en ese caso: la tablet no sigue operando como
     * alguien que el SERVIDOR ya cerró. Si entró alguien, la generación ya es otra y no se cierra nada. `true` = cerró.
     */
    @Synchronized
    fun terminarRelevo(): Boolean {
        if (relevosEnCurso > 0) relevosEnCurso--
        if (relevosEnCurso > 0) return false
        val rechazada = rechazadaPorRelevo ?: return false
        rechazadaPorRelevo = null
        val cerro = clearSessionSiSigueLaGeneracion(rechazada)
        // Después de cerrar (o de que entró otra persona): si la app muere en medio, al arrancar todavía se cierra.
        soltarMarcaDeRelevoSiYaNoEsLaSesion()
        return cerro
    }

    /** Cierra sólo si la sesión sigue siendo la de [sello]: un cierre que se quedó esperando no saca a quien entró. */
    @Synchronized
    fun clearSessionSiSigueLaGeneracion(sello: Long): Boolean {
        if (generacion != sello) return false
        clearSession()
        return true
    }

    @Synchronized
    fun updateTokens(accessToken: String, refreshToken: String) {
        // Una escritura: en WINDOWS cada una puede fallar sola y quedaba una llave nueva con la otra vieja (hz:b258abec:D1).
        prefs.edit().putString(KEY_ACCESS_TOKEN, accessToken).putString(KEY_REFRESH_TOKEN, refreshToken).apply()
    }

    /**
     * Guarda una sesión RENOVADA donde esté la que se mandó a renovar ([refreshUsado]): en la pantalla o guardada. Mientras la renovación
     * viajaba, otra persona pudo entrar con su PIN o cerrarse la sesión: pisarla dejaba el nombre y los permisos de B con
     * las llaves de A (Codex, D9 del Cambio, 29-oct). Comparar y escribir van bajo el mismo candado que [saveLogin] y
     * [clearSession].
     */
    @Synchronized
    fun updateTokensSiSigue(refreshUsado: String, accessToken: String, refreshToken: String): Boolean {
        if (this.refreshToken != refreshUsado) {
            return cambiarGuardada({ it.refresh == refreshUsado }) { it.copy(access = accessToken, refresh = refreshToken) }
        }
        updateTokens(accessToken, refreshToken)
        return true
    }

    /**
     * Compara la versión del PIN de una confirmación ([version], de la sesión [sid]) con la vigente y, si no quedó vieja, corre [efecto]
     * (destapar), bajo el MISMO candado con que la huella guarda la versión: entre comparar y abrir no se cuela una versión nueva (Codex
     * bloqueo r4). false = quedó vieja y no se corrió.
     */
    @Synchronized
    fun siLaVersionDelPinSigue(sid: String, version: String, efecto: () -> Unit): Boolean {
        val vigente = pinDeLaSesion?.takeIf { it.sid == sid }?.version
        if (com.avoqado.pos.bloqueo.versionMasNueva(vigente, version) != version) return false
        efecto()
        return true
    }

    /**
     * Cierra la sesión sólo si sigue siendo la de [refreshUsado]: un rechazo de la renovación que llega tarde no expulsa a quien entró
     * después con su PIN (Codex, D9 del Cambio r2, 29-oct). Si es una guardada, sólo se quita ésa. [motivo]: ver [motivoDelCierre].
     * [en]: la sucursal con que se pidió; si la caja ya está en otra, ese rechazo no es de donde está y no la cierra (hz:4c6cc82a:D19).
     */
    @Synchronized
    fun clearSessionSiSigue(refreshUsado: String?, motivo: String? = null, en: String? = null): Boolean =
        if (this.refreshToken == refreshUsado) (en == null || en == venueId) && cerrarPor(motivo) else refreshUsado != null && cambiarGuardada({ it.refresh == refreshUsado }) { null }

    /** El motivo va ANTES de cerrar: el cierre avisa a la pantalla (hz:77a30fe8:D8). */
    private fun cerrarPor(motivo: String?): Boolean {
        motivoDelCierre = motivo
        clearSession()
        return true
    }

    /** Igual, para una petición ya reintentada que vuelve 401: cierra sólo si la sesión sigue con el access con que
     *  salió [accessUsado]. Sin access no se sabe de quién es, y no se cierra. [sello]: con el que salió; si la caja ya se fue a otra
     *  sucursal, con el mismo access, ese «no» era de la anterior (hz:4c6cc82a:D19). */
    @Synchronized
    fun clearSessionSiSigueElAccess(accessUsado: String?, sello: Long? = null): Boolean {
        if (accessUsado == null) return false
        if (this.accessToken != accessUsado) return cambiarGuardada({ it.access == accessUsado }) { null }
        if (sello != null && sello != generacion) return false
        clearSession()
        return true
    }

    /**
     * Bajo el mismo candado que [guardarPermisosDeLaSesionSi] y subiendo la [generacion] (H5): un refresco de permisos de la
     * sucursal anterior no se cuela entre su comprobación y su escritura, ni instala su lista en la sucursal nueva.
     *
     * 🔴 hz:b258abec:D1: UNA escritura. En WINDOWS cada escritura que el disco no acepta regresa la memoria a lo de antes: con una por
     * dato podía quedar la sucursal nueva con el rol o los permisos de la anterior. `false` = no se cambió y la caja sigue completa
     * donde estaba, con su sello (lo que venía en camino sigue valiendo).
     */
    @Synchronized
    fun switchVenue(venue: StoredVenue): Boolean {
        // hz:66afeac5:D6 (Codex r2 #2 y r5 #1): un cambio que esperaba turno no se instala si la sesión ya se cerró (se haya guardado o
        // no el cierre): dejaba la sucursal puesta sin nadie adentro y, al subir la generación, la pantalla tiraba el aviso del cierre.
        if (userId == null) return false
        prefs.edit()
            .putString(KEY_VENUE_ID, venue.id)
            // hz:fa9f0001:D3: el token sigue en la anterior hasta que la liga salga (Codex r3 #7: en disco, sobrevive a un reinicio).
            .putString(KEY_SUCURSAL_POR_LIGAR, venue.id)
            .putString(KEY_VENUE_NAME, venue.name)
            .putString(KEY_VENUE_SLUG, venue.slug)
            .putString(KEY_VENUE_TIMEZONE, venue.timezone)
            .putString(KEY_USER_ROLE, venue.role)
            .putString(KEY_VENUE_PERMISSIONS, json.encodeToString(venue.permissions))
            .putBoolean(KEY_LISTA_DE_PERMISOS_VIGENTE, venue.permisosVigentes)
            .putBoolean(KEY_LISTA_CON_CAJON, venue.listaConCajon)
            .putBoolean(KEY_LISTA_CON_SECCIONES, venue.listaConSecciones)   // 4c: la marca viaja con su lista (Codex 4c r2 #3)
            // Bloqueo de pantalla (hz:5e806e4b): el verificador es de (persona, sucursal, sesión); en otra sucursal se vuelve a aprender.
            .remove(KEY_VERIFICADOR_DE_PIN)
            .remove(KEY_PIN_DE_LA_SESION)
            // Plan is per-venue: clear stale plan from the previous venue so we
            // fail OPEN until the new venue's settings (with plan) are fetched.
            .remove(KEY_PLAN_TIER)
            .remove(KEY_PLAN_EXEMPT)
            // El PIN de autorización también es POR VENUE. Se apaga hasta que
            // lleguen los ajustes de la nueva sucursal: heredar un ON ajeno pintaría
            // candados que ese local no activó, y al tocarlos saldría el 403 pelón.
            .remove(KEY_MANAGER_PIN_OVERRIDE_ENABLED)
            .remove(KEY_DISCOUNT_REASON_REQUIRED)
            .remove(KEY_DISCOUNT_REASONS)
            .remove(KEY_EXCHANGES_ENABLED)
            .remove(KEY_STORE_CREDIT_ONLY)
            .remove(KEY_STORE_CREDIT_AVAILABLE)
            .apply()
        // Releer dice si quedó sin esperar al disco en el hilo de pantalla de ANDROID (como [clearSession]).
        if (prefs.getString(KEY_VENUE_ID, null) != venue.id) return false
        com.avoqado.pos.core.util.VenueTimeZone.set(venue.timezone)
        generacion++
        return true
    }

    /**
     * hz:fa9f0001:D3 (dirección A): tras un cambio de sucursal el token sigue ligado a la anterior. `sync/intents` compara la sucursal de la
     * URL con la del token: la cola de Mesas no manda hasta que la liga salga bien ([marcarLigada]). En disco (Codex r3 #7): si la app se
     * reinicia sin internet, al volver la red se liga antes de mandar. Lo borran el login y la salida (su token ya es de su sucursal).
     */
    @Synchronized
    fun sucursalPorLigar(): Boolean = prefs.getString(KEY_SUCURSAL_POR_LIGAR, null).let { it != null && it == venueId }

    /** La liga de la sesión [sello] salió bien (el SERVIDOR devolvió y aquí se guardó el token de la sucursal vigente). */
    @Synchronized
    fun marcarLigada(sello: Long) {
        if (generacion == sello && sucursalPorLigar()) prefs.edit().remove(KEY_SUCURSAL_POR_LIGAR).apply()
    }

    fun saveBiometricCredentials(
        userId: String,
        email: String,
        venueId: String,
        refreshToken: String,
        venues: List<StoredVenue>,
    ) {
        biometricUserId = userId
        biometricUserEmail = email
        biometricVenueId = venueId
        biometricRefreshToken = refreshToken
        biometricVenuesList = venues
        isBiometricLoginEnabled = true
    }

    /**
     * La llave de la huella que el servidor ya rotó se guarda aunque la entrada se descarte: con la vieja, la siguiente
     * huella presentaría un refresh consumido y el servidor revocaría la sesión (Codex plan r1 #2). Sólo si la reserva
     * sigue siendo la que se mandó.
     */
    @Synchronized
    fun guardarRotadaDeLaHuellaSiSigue(enviado: String, nuevo: String): Boolean {
        if (biometricRefreshToken != enviado) return false
        biometricRefreshToken = nuevo
        return true
    }

    /** Entrar con huella también es instalar una sesión: sube el sello como [saveLogin]. */
    @Synchronized
    fun restoreBiometricSession(venue: StoredVenue?): Boolean {
        val restoredUserId = biometricUserId ?: return false
        val restoredVenue = venue ?: return false

        userId = restoredUserId
        userEmail = biometricUserEmail
        if (!switchVenue(restoredVenue)) return false   // Codex 4c r3 #4: la sucursal no se guardó, no se instala
        generacion++
        return true
    }

    @Synchronized
    fun clearSession() {
        // hz:66afeac5:D6: desde aquí nadie lee a quien sale, ni quien ya esperaba al disco (en WINDOWS, si falla, reintenta ~1.5 s; Codex
        // r4 #1). Luego se borra y, al final, se sube la generación y se avisa: quien despierta con el aviso (anuncios, pantallas «para
        // esta persona») ya no ve las llaves de quien salió (QA en el aparato, 14-dic).
        cierreSinGuardar = generacion
        prefs.edit()
            .remove(KEY_USER_ID)
            .remove(KEY_USER_EMAIL)
            .remove(KEY_USER_FIRST_NAME)
            .remove(KEY_USER_LAST_NAME)
            .remove(KEY_USER_ROLE)
            .remove(KEY_VENUE_ID)
            .remove(KEY_SUCURSAL_POR_LIGAR)
            .remove(KEY_VENUE_NAME)
            .remove(KEY_VENUE_SLUG)
            .remove(KEY_VENUE_TIMEZONE)
            .remove(KEY_VENUE_MODE)
            .remove(KEY_RESERVATIONS_ENABLED)
            // 🔴 Sin esta línea la bandera de vales SOBREVIVE al cambio de venue: se cambia de
            // la cremería a una tienda retail y la tienda hereda el flujo de vales. Es
            // exactamente el modo de falla que la bandera existe para evitar.
            .remove(KEY_AREA_TICKETS_ENABLED)
            // El contexto de recuperación de vales NO se borra aquí. El
            // logout normal está protegido, pero una expiración de token puede
            // invalidar la sesión de forma reactiva. Conservar checkout/llaves
            // y vale pendiente permite recuperarlos tras volver a iniciar.
            .remove(KEY_PLAN_TIER)
            .remove(KEY_PLAN_EXEMPT)
            .remove(KEY_EXCHANGES_ENABLED)
            .remove(KEY_DISCOUNT_REASON_REQUIRED)
            .remove(KEY_DISCOUNT_REASONS)
            .remove(KEY_STORE_CREDIT_ONLY)
            .remove(KEY_STORE_CREDIT_AVAILABLE)
            .remove(KEY_VENUE_PERMISSIONS)
            .remove(KEY_LISTA_DE_PERMISOS_VIGENTE)
            .remove(KEY_LISTA_CON_SECCIONES)
            .remove(KEY_LISTA_CON_CAJON)
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_POR_ABRIR)
            .remove(KEY_SID_DE_ENTRADA)
            .remove(KEY_TERMINAL_ID)
            // Bloqueo de pantalla (hz:5e806e4b): al cerrar sesión se borra el verificador. Los intentos fallidos se quedan: van ligados
            // a su `sid` y una sesión nueva no los lee.
            .remove(KEY_VERIFICADOR_DE_PIN)
            .remove(KEY_PIN_DE_LA_SESION)
            .apply()
        // hz:66afeac5:D6: en WINDOWS `apply()` guarda en el momento y, si el disco no lo acepta, la memoria vuelve a quien salió; en
        // ANDROID la memoria ya quedó vacía. Releer dice cuál pasó sin esperar al disco en el hilo de pantalla (Codex r2 #6).
        if (prefs.getString(KEY_ACCESS_TOKEN, null) == null && prefs.getString(KEY_USER_ID, null) == null) cierreSinGuardar = null
        generacion++
        selloDelCierre = generacion
        _sessionInvalidated.tryEmit(generacion)
    }

    // MARK: - Bloqueo de pantalla con PIN (hz:5e806e4b, bloqueo-final.md)

    /** El `sid` al que se ata el candado: el que se le dio a quien entró sin internet ([KEY_SID_DE_ENTRADA]) o el del token GUARDADO. */
    private fun sidDelCandado(): String? = prefs.getString(KEY_SID_DE_ENTRADA, null) ?: com.avoqado.pos.bloqueo.sidDelToken(accessToken)

    /** Quién tiene el aparato, con su [sidDelCandado]. null = sin sesión o token legacy sin `sid`. */
    val sesionDelCandado: com.avoqado.pos.bloqueo.SesionDelCandado?
        @Synchronized get() {
            val staff = userId ?: return null
            val venue = venueId ?: return null
            return com.avoqado.pos.bloqueo.SesionDelCandado(staff, venue, sidDelCandado() ?: return null)
        }

    /** El verificador local del PIN (nunca el PIN). Ver [com.avoqado.pos.bloqueo.VerificadorDePin]. */
    val verificadorDePin: com.avoqado.pos.bloqueo.VerificadorDePin?
        get() = com.avoqado.pos.bloqueo.VerificadorDePin.leer(prefs.getString(KEY_VERIFICADOR_DE_PIN, null))

    /** Lo último que el SERVIDOR dijo del PIN de la sesión guardada (versión y si tiene PIN). */
    val pinDeLaSesion: com.avoqado.pos.bloqueo.PinDeLaSesion?
        get() = leerDelCandado(KEY_PIN_DE_LA_SESION, com.avoqado.pos.bloqueo.PinDeLaSesion.serializer())

    /** Guarda [v] sólo si la sesión sigue siendo la de [sello] y [v] es de ella (una respuesta tardía no escribe). */
    @Synchronized
    fun guardarVerificadorDePinSi(sello: Long, v: com.avoqado.pos.bloqueo.VerificadorDePin): Boolean =
        generacion == sello && escribirVerificadorDePin(v)

    /**
     * Escribe [v] y su versión como la última de su sesión, en UN commit. El relevo por PIN no pasa por aquí: su verificador va en la
     * misma escritura que su sesión ([saveLogin]).
     */
    private fun escribirVerificadorDePin(v: com.avoqado.pos.bloqueo.VerificadorDePin): Boolean {
        if (!v.esDe(sesionDelCandado)) return false
        // Codex bloqueo r1 #1: si ya se conoce una versión MÁS NUEVA (la huella trajo el PIN cambiado o quitado), se queda con lo suyo
        // y este verificador queda «viejo»: una confirmación tardía no regresa la versión ni revive un PIN quitado.
        val previo = pinDeLaSesion?.takeIf { it.sid == v.sid }
        val pin = previo?.takeIf { com.avoqado.pos.bloqueo.versionMasNueva(it.version, v.pinVersion) != v.pinVersion }
            ?: com.avoqado.pos.bloqueo.PinDeLaSesion(v.sid, v.pinVersion, tienePin = true)
        return prefs.edit()
            .putString(KEY_VERIFICADOR_DE_PIN, com.avoqado.pos.bloqueo.VerificadorDePin.escribir(v))
            .putString(KEY_PIN_DE_LA_SESION, JSON_DEL_CANDADO.encodeToString(com.avoqado.pos.bloqueo.PinDeLaSesion.serializer(), pin))
            .commit()
    }

    /**
     * La huella de ajustes dice la versión del PIN y si tiene PIN: se aplica sólo si su sesión sigue siendo la de hoy ([sello]), igual
     * que la lista de permisos. Un campo null (el SERVIDOR no pudo leerlo) conserva lo que había.
     */
    @Synchronized
    fun guardarPinDeLaSesionSi(sello: Long, version: String?, tienePin: Boolean?): Boolean {
        if (generacion != sello) return false
        val sid = sidDelCandado() ?: return false
        val previo = pinDeLaSesion?.takeIf { it.sid == sid }
        // Codex bloqueo r1 #1: una huella que salió antes de un cambio ya conocido (versión más vieja) no toca nada.
        if (previo != null && version != null && com.avoqado.pos.bloqueo.versionMasNueva(previo.version, version) != version) return true
        val nuevo = com.avoqado.pos.bloqueo.PinDeLaSesion(sid, version ?: previo?.version, tienePin ?: previo?.tienePin)
        if (nuevo == previo) return true
        return prefs.edit()
            .putString(KEY_PIN_DE_LA_SESION, JSON_DEL_CANDADO.encodeToString(com.avoqado.pos.bloqueo.PinDeLaSesion.serializer(), nuevo))
            .commit()
    }

    val intentosDelCandado: com.avoqado.pos.bloqueo.IntentosDelCandado?
        get() = leerDelCandado(KEY_INTENTOS_DEL_CANDADO, com.avoqado.pos.bloqueo.IntentosDelCandado.serializer())

    fun guardarIntentosDelCandado(i: com.avoqado.pos.bloqueo.IntentosDelCandado) {
        prefs.edit()
            .putString(KEY_INTENTOS_DEL_CANDADO, JSON_DEL_CANDADO.encodeToString(com.avoqado.pos.bloqueo.IntentosDelCandado.serializer(), i))
            .commit()
    }

    /** El ajuste del bloqueo de ESTE aparato en [venueId], en texto (lo lee y escribe `TpvSettingsRepository`). */
    fun bloqueoDePantallaJson(venueId: String): String? = prefs.getString("$KEY_BLOQUEO_DE_PANTALLA_PREFIX.$venueId", null)

    fun guardarBloqueoDePantallaJson(venueId: String, json: String): Boolean =
        prefs.edit().putString("$KEY_BLOQUEO_DE_PANTALLA_PREFIX.$venueId", json).commit()

    private fun <T> leerDelCandado(llave: String, serializer: kotlinx.serialization.KSerializer<T>): T? =
        prefs.getString(llave, null)?.takeIf { it.isNotBlank() }?.let { runCatching { JSON_DEL_CANDADO.decodeFromString(serializer, it) }.getOrNull() }

    /** Borra la huella sólo si su llave sigue siendo la que mandó el intento que falló: un error que llega tarde no
     *  borra la que otro intento acaba de renovar (Codex plan r2 #5). */
    @Synchronized
    fun clearBiometricCredentialsSiSigue(enviado: String): Boolean {
        if (biometricRefreshToken != enviado) return false
        clearBiometricCredentials()
        return true
    }

    fun clearBiometricCredentials() {
        prefs.edit()
            .remove(KEY_BIOMETRIC_REFRESH_TOKEN)
            .remove(KEY_BIOMETRIC_USER_EMAIL)
            .remove(KEY_BIOMETRIC_USER_ID)
            .remove(KEY_BIOMETRIC_VENUE_ID)
            .apply()
        plainPrefs.edit()
            .remove(KEY_BIOMETRIC_ENABLED)
            .remove(KEY_BIOMETRIC_VENUES_LIST)
            .apply()
    }

    @Synchronized
    fun clearAll() {
        val solicitudes = giftCardRequestsJson
        val respaldo = respaldoSolicitudesConfirmado
        val avisosDeSaldo = avisosDeSaldoRecuperadoJson
        clearSession()
        clearBiometricCredentials()
        prefs.edit().clear().apply {
            solicitudes?.let { putString(KEY_GIFT_CARD_REQUESTS, it) }
            respaldo?.let { putString(KEY_GIFT_CARD_REQUESTS_ILEGIBLE, it) }
            avisosDeSaldo?.let { putString(KEY_AVISOS_SALDO_RECUPERADO, it) }
        }.commit()
        plainPrefs.edit().clear().apply()
    }

    companion object {
        /** Con qué empieza la llave de quien entró sin internet, hasta que el SERVIDOR abra su sesión (hz:45c542ef:D4). */
        internal const val SIN_ABRIR = "sin-abrir-"

        /** Las llaves del «Vendiendo» de cualquier sucursal (D66). */
        internal fun llavesDelVendedorElegido(llaves: Set<String>): List<String> =
            llaves.filter { it.startsWith("${KEY_SELECTED_STAFF_ID_PREFIX}_") || it.startsWith("${KEY_SELECTED_STAFF_NAME_PREFIX}_") }

        private const val KEY_GIFT_CARD_REQUESTS = "giftCardRequests"
        private const val KEY_AVISOS_SALDO_RECUPERADO = "avisosDeSaldoRecuperado"
        private const val KEY_GIFT_CARD_REQUESTS_ILEGIBLE = "giftCardRequestsIlegible"
        // Session
        private const val KEY_USER_ID = "userId"
        private const val KEY_USER_EMAIL = "userEmail"
        private const val KEY_USER_FIRST_NAME = "userFirstName"
        private const val KEY_USER_LAST_NAME = "userLastName"
        private const val KEY_USER_ROLE = "userRole"
        private const val KEY_VENUE_ID = "venueId"
        private const val KEY_SUCURSAL_POR_LIGAR = "sucursalPorLigar"
        private const val KEY_VENUE_NAME = "venueName"
        private const val KEY_VENUE_SLUG = "venueSlug"
        private const val KEY_VENUE_TIMEZONE = "venueTimezone"
        private const val KEY_VENUE_MODE = "venueMode"
        /** La llave ÚNICA de antes del 25-sep y su contexto: sólo los lee [migrarLlaveUnica]. */
        private const val KEY_PENDING_CARD_CHARGE = "pendingCardChargeRequestId"
        private const val KEY_PENDING_CARD_CHARGE_CONTEXT = "pendingCardChargeContext"
        private const val KEY_PENDING_CARD_CHARGES = "pendingCardCharges"
        private const val KEY_VENTAS_COBRADAS_CON_TARJETA = "ventasCobradasConTarjeta"
        private const val KEY_FOLIOS_COBRADOS_CON_TARJETA = "foliosCobradosConTarjeta"
        private const val KEY_CUENTAS_COBRADAS_AQUI = "cuentasCobradasAqui"
        /** M-10: el último blob de la lista que no se pudo leer, tal cual, para conciliar. No lo borra `clearSession`. */
        private const val KEY_PENDING_CARD_CHARGES_ILEGIBLE = "pendingCardChargesIlegible"
        private const val KEY_RESERVATIONS_ENABLED = "reservationsEnabled"
        private const val KEY_AREA_TICKETS_ENABLED = "areaTicketsEnabled"
        private const val KEY_AREA_TICKET_CHECKOUT_ID = "areaTicketCheckoutId"
        private const val KEY_AREA_TICKET_CHECKOUT_VENUE_ID = "areaTicketCheckoutVenueId"
        private const val KEY_AREA_TICKET_CREATE_KEY = "areaTicketCreateKey"
        private const val KEY_AREA_TICKET_MATERIALIZE_KEY = "areaTicketMaterializeKey"
        private const val KEY_PENDING_AREA_TICKET_PRINT_RECORDS = "pendingAreaTicketPrintRecords"
        private const val KEY_PLAN_TIER = "planTier"
        private const val KEY_PLAN_EXEMPT = "planExempt"
        private const val KEY_WASTE_PLAN_BLOCKED = "wastePlanBlockedVenues"
        private const val KEY_MANAGER_PIN_OVERRIDE_ENABLED = "managerPinOverrideEnabled"
        private const val KEY_EXCHANGES_ENABLED = "exchangesEnabled"
        private const val KEY_DISCOUNT_REASON_REQUIRED = "discountReasonRequired"
        private const val KEY_DISCOUNT_REASONS = "discountReasons"
        private const val KEY_STORE_CREDIT_ONLY = "storeCreditOnly"
        private const val KEY_STORE_CREDIT_AVAILABLE = "storeCreditAvailable"
        private const val KEY_VENUE_PERMISSIONS = "venuePermissions"
        private const val KEY_LISTA_DE_PERMISOS_VIGENTE = "listaDePermisosVigente"
        private const val KEY_LISTA_CON_SECCIONES = "listaConSecciones"
        private const val KEY_LISTA_CON_CAJON = "listaConCajon"
        private const val KEY_ACCESS_TOKEN = "accessToken"
        private const val KEY_REFRESH_TOKEN = "refreshToken"
        // Biometric
        private const val KEY_BIOMETRIC_ENABLED = "isBiometricLoginEnabled"
        private const val KEY_BIOMETRIC_REFRESH_TOKEN = "biometricRefreshToken"
        private const val KEY_BIOMETRIC_USER_EMAIL = "biometricUserEmail"
        private const val KEY_BIOMETRIC_USER_ID = "biometricUserId"
        private const val KEY_BIOMETRIC_VENUE_ID = "biometricVenueId"
        private const val KEY_BIOMETRIC_VENUES_LIST = "biometricVenuesList"
        // Device
        private const val KEY_SERIAL_NUMBER = "serialNumber"
        private const val KEY_TERMINAL_ID = "terminalId"
        private const val KEY_USER_PIN = "userPin"
        private const val KEY_VENUES_LIST = "venuesList"
        private const val KEY_ENTRO_CON_PIN = "entroConPin"
        private const val KEY_MARCAS_DE_VENTA = "marcasDeVenta"
        private const val KEY_SELECTED_STAFF_ID_PREFIX = "selectedStaffId"
        private const val KEY_SELECTED_STAFF_NAME_PREFIX = "selectedStaffName"
        private const val KEY_VENDIENDO_LO_ELIGIO = "vendiendoLoEligio"
        private const val KEY_CALENDAR_VIEW_PREFIX = "calendarView"
        private const val KEY_SHOW_CLASS_SESSIONS_PREFIX = "showClassSessions"
        private const val KEY_FLOOR_AREA_TAB_PREFIX = "floorAreaTab"
        private const val KEY_PROGRAMA_DE_SELLOS_PREFIX = "programaDeSellos"
        // Bloqueo de pantalla con PIN (hz:5e806e4b)
        private const val KEY_VERIFICADOR_DE_PIN = "verificadorDePin"
        private const val KEY_PIN_DE_LA_SESION = "pinDeLaSesion"

        // Cada quien conserva su sesión (hz:45c542ef:D4)
        private const val KEY_SESIONES_GUARDADAS = "sesionesGuardadas"
        private const val KEY_POR_ABRIR = "porAbrir"
        private const val KEY_SID_DE_ENTRADA = "sidDeEntrada"

        /** Todo el texto que escribe una entrada que conserva a quien sale: lo que se regresa si el disco no la aceptó. */
        private val LLAVES_DE_LA_ENTRADA get() = listOf(
            KEY_USER_ID, KEY_USER_EMAIL, KEY_USER_FIRST_NAME, KEY_USER_LAST_NAME, KEY_VENUE_ID, KEY_VENUE_NAME, KEY_VENUE_SLUG,
            KEY_VENUE_TIMEZONE, KEY_USER_ROLE, KEY_VENUE_PERMISSIONS, KEY_VERIFICADOR_DE_PIN, KEY_PIN_DE_LA_SESION,
            KEY_ACCESS_TOKEN, KEY_REFRESH_TOKEN, KEY_POR_ABRIR, KEY_SID_DE_ENTRADA, KEY_SESIONES_GUARDADAS,
        )
        /** hz:5e806e4b:D7: el `sid` de la sesión que el SERVIDOR cerró por un relevo que todavía no terminaba (ver `init`). */
        private const val KEY_SID_RECHAZADO_POR_RELEVO = "sidRechazadoPorRelevo"
        private const val KEY_INTENTOS_DEL_CANDADO = "intentosDelCandado"
        private const val KEY_BLOQUEO_DE_PANTALLA_PREFIX = "bloqueoDePantalla"
    }

    private fun selectedStaffIdKey(currentVenueId: String? = venueId): String {
        return "${KEY_SELECTED_STAFF_ID_PREFIX}_${currentVenueId ?: "global"}"
    }

    private fun selectedStaffNameKey(currentVenueId: String? = venueId): String {
        return "${KEY_SELECTED_STAFF_NAME_PREFIX}_${currentVenueId ?: "global"}"
    }

    private fun calendarViewKey(currentVenueId: String? = venueId): String {
        return "${KEY_CALENDAR_VIEW_PREFIX}_${currentVenueId ?: "global"}"
    }

    private fun showClassSessionsKey(currentVenueId: String? = venueId): String {
        return "${KEY_SHOW_CLASS_SESSIONS_PREFIX}_${currentVenueId ?: "global"}"
    }
}

/** El del bloqueo de pantalla: de archivo y no del objeto, para que las pruebas que arman el almacén sin constructor lo tengan. */
private val JSON_DEL_CANDADO = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

/**
 * hz:ddfcd1d0:D5 · Lo que el SERVIDOR dice de una sucursal: si es almacén (`operationalRole = CEDIS`) y si vende. null = no lo
 * dijo (servidor viejo).
 */
@kotlinx.serialization.Serializable
data class MarcaDeSucursal(
    val venueId: String,
    val operationalRole: String? = null,
    val salesEnabled: Boolean? = null,
)

/** El aviso corto de una sucursal con las ventas apagadas (no almacén); la pantalla del cobro lo amplía con a quién pedirlo. */
const val AVISO_VENTAS_APAGADAS = "Esta sucursal tiene las ventas apagadas: aquí no se vende."

/** El texto que ve quien toca algo que cobra en una sucursal que no vende; null = vende (también sin dato, como antes). */
fun avisoSinVentas(marca: MarcaDeSucursal?): String? = when {
    marca?.salesEnabled != false -> null
    marca.operationalRole == "CEDIS" -> "Esta sucursal es un almacén: aquí no se vende."
    else -> AVISO_VENTAS_APAGADAS
}

@kotlinx.serialization.Serializable
data class StoredVenue(
    val id: String,
    val name: String,
    val slug: String? = null,
    val logo: String? = null,
    val role: String? = null,
    val timezone: String? = null,
    val permissions: List<String> = emptyList(),
    // Organización dueña del venue (para agrupar en el picker de traslados CEDIS).
    // Default null: el JSON ya persistido de sesiones viejas decodifica sin él.
    val organizationId: String? = null,
    // Giro del negocio. Espejo EXACTO del campo `venueType` de iOS.
    // Default null: el JSON ya persistido de sesiones viejas decodifica sin él.
    val venueType: String? = null,
    // La lista de [permissions] es la vigente del SERVIDOR (`VenueData.permisosVigentes`, H3). Default false: el JSON ya
    // persistido de sesiones viejas decodifica sin él y su lista sigue siendo de origen desconocido.
    val permisosVigentes: Boolean = false,
    // hz:a3cf9914:D28 (4c): la guardó una app que ya decide las secciones por casilla ([SecureStorage.listaConSecciones]).
    // Default false: la sucursal guardada por la app de antes decide por puesto hasta el siguiente login.
    val listaConSecciones: Boolean = false,
    // hz:e255fb63:D1: igual, para la casilla del cajón ([SecureStorage.listaConCajon]).
    val listaConCajon: Boolean = false,
    // [role] como lo llama el negocio (hz:2d212ea6:D3). Default null: el JSON ya persistido y un servidor viejo no lo traen.
    val roleDisplayName: String? = null,
) {
    val displayRole: String
        get() = roleDisplayName?.takeIf { it.isNotBlank() } ?: roleDisplayName(role) ?: "Staff"
}

/**
 * Rol del server → etiqueta en español, para cuando no se sabe cómo lo llama el negocio ([StoredVenue.roleDisplayName]). La usan el switcher de
 * sucursal y el bloque de identidad de "Más", para que el mismo rol no se llame
 * distinto según la pantalla.
 *
 * 🔴 Devuelve **null** cuando no hay rol guardado, y quien llama decide qué
 * decir. "No sé qué rol tienes" no es lo mismo que "eres Staff": esta pantalla
 * existe justo para contestar esa pregunta, así que inventar un rol ahí sería
 * peor que admitir el hueco. [StoredVenue.displayRole] conserva su "Staff"
 * histórico para no cambiar el switcher de sucursal.
 */
fun roleDisplayName(role: String?): String? {
    val normalized = role?.trim().orEmpty()
    if (normalized.isEmpty()) return null
    return when (normalized.uppercase()) {
        "SUPERADMIN" -> "Super Admin"
        "OWNER" -> "Propietario"
        "ADMIN" -> "Administrador"
        "MANAGER" -> "Gerente"
        "CASHIER" -> "Cajero"
        "WAITER" -> "Mesero"
        "KITCHEN" -> "Cocina"
        "HOST" -> "Anfitrión"
        "VIEWER" -> "Observador"
        "STAFF" -> "Staff"
        else -> normalized
    }
}

/**
 * 🔴 D2 (vales-ciclo): la llave de emisión de vales, POR NEGOCIO (`pendingAreaTicketIssueKey_<venueId>`), como la deduplica el
 * SERVIDOR (negocio + llave). Todo va con `commit()`: `apply()` cambia la memoria y escribe después sin avisar si el disco
 * falla (ANDROID), y en WINDOWS un disco que falla deja lo de antes. Aparte de [SecureStorage] para probarla sin el cifrado.
 */
internal object LlaveDeEmisionDeVales {
    /** La de versiones anteriores: una sola para todo el aparato. Nunca se escribe ni se borra. */
    private const val GLOBAL = "pendingAreaTicketIssueKey"
    private fun clave(venueId: String) = "${GLOBAL}_$venueId"
    private fun yaNoHereda(venueId: String) = "${GLOBAL}_sinHeredar_$venueId"

    /**
     * La llave de [venueId]. Si nunca tuvo, la global de una versión anterior (Codex r7 #1): puede ser la de un vale cuya
     * respuesta se perdió antes de actualizar y no dice de qué negocio era, así que la ve CADA negocio hasta que ése la suelta
     * ([soltar]). Dársela a uno solo (al primero que emitía o al activo al arrancar) fallaba cuando era otro (r8 #1, r9 #1-#3).
     */
    fun leer(prefs: SharedPreferences, venueId: String): String? = prefs.getString(clave(venueId), null)
        ?: prefs.getString(GLOBAL, null)?.takeUnless { prefs.getBoolean(yaNoHereda(venueId), false) }

    /** `true` sólo si [llave] quedó en disco. */
    fun guardar(prefs: SharedPreferences, venueId: String, llave: String): Boolean =
        prefs.edit().putString(clave(venueId), llave).commit() && prefs.getString(clave(venueId), null) == llave

    /**
     * Con [siEs] (el SERVIDOR contestó por esa llave), sólo si la de [venueId] sigue siendo ésa: una confirmación tardía no suelta
     * la de otra emisión (r7 #4), y lo que se mandó con ella se borra. Sin [siEs] («Vaciar»), D5: lo pedido sin respuesta NO se
     * tira en silencio; pasa a «sin confirmar» y sólo «Descartar» lo olvida (si no, el vale que sí salió quedaba ISSUED).
     */
    /** `true` = la soltó ESTA llamada y el disco lo guardó. */
    fun soltar(prefs: SharedPreferences, venueId: String, siEs: String? = null): Boolean {
        if (siEs != null && leer(prefs, venueId) != siEs) return false
        val editor = prefs.edit()
        if (siEs == null) editor.apartarSinConfirmar(prefs, venueId)
        return editor.sinLlave(venueId).commit()
    }

    private fun SharedPreferences.Editor.sinLlave(venueId: String): SharedPreferences.Editor =
        remove(clave(venueId)).remove(intentos(venueId)).putBoolean(yaNoHereda(venueId), true)

    // ── 🔴 D5 (vales-ciclo): el vale a medias. Lo que se mandó vive y muere con su llave. ──────────────────────────────────

    /** Tope de contenidos distintos con una misma llave: un sexto no se podría recuperar, así que no se manda. */
    const val TOPE_DE_INTENTOS = 5
    private fun intentos(venueId: String) = "pendingAreaTicketIssueAttempts_$venueId"
    private fun sinConfirmar(venueId: String) = "valeSinConfirmar_$venueId"
    private val json = Json { ignoreUnknownKeys = true }
    private val listaDeIntentos = ListSerializer(IntentoDeVale.serializer())

    enum class Guardado { SI, NO, TOPE }

    private fun leerIntentos(prefs: SharedPreferences, venueId: String): List<IntentoDeVale> =
        prefs.getString(intentos(venueId), null)?.let { runCatching { json.decodeFromString(listaDeIntentos, it) }.getOrNull() }
            ?: emptyList()

    /**
     * Llave + [intento] en UN `commit()` y relectura, ANTES del POST. Un contenido distinto con la misma llave se AGREGA: nunca se
     * pisa el que pudo crear el vale (Codex r1 #3). Si la llave guardada es otra (o es la global de una versión anterior), los
     * intentos empiezan de cero.
     */
    fun guardar(prefs: SharedPreferences, venueId: String, llave: String, intento: IntentoDeVale): Guardado {
        val previos = if (prefs.getString(clave(venueId), null) == llave) leerIntentos(prefs, venueId) else emptyList()
        val todos = if (previos.any { it.mismoQue(intento) }) previos else previos + intento
        if (todos.size > TOPE_DE_INTENTOS) return Guardado.TOPE
        val texto = json.encodeToString(listaDeIntentos, todos)
        val ok = prefs.edit().putString(clave(venueId), llave).putString(intentos(venueId), texto).commit() &&
            prefs.getString(clave(venueId), null) == llave && prefs.getString(intentos(venueId), null) == texto
        return if (ok) Guardado.SI else Guardado.NO
    }

    /**
     * La PRIMERA vez que este proceso usa [venueId]: lo que se pidió en la vez anterior de la app y nunca se confirmó pasa a «sin
     * confirmar», con SU llave, y el negocio queda sin llave viva (lo siguiente sale con otra). `true` si hay uno.
     */
    fun alArrancar(prefs: SharedPreferences, venueId: String): Boolean {
        val editor = prefs.edit()
        if (editor.apartarSinConfirmar(prefs, venueId)) editor.sinLlave(venueId).commit()
        return valeSinConfirmar(prefs, venueId) != null
    }

    /**
     * Lo pedido con la llave viva de [venueId] y sin respuesta pasa a «sin confirmar» con SU llave, en el MISMO `commit()` que suelta la
     * llave (hz:fb957f68:D2, Codex r2 #1: en dos, WINDOWS podía perder las dos cosas y salía otro vale). `true` si había.
     */
    private fun SharedPreferences.Editor.apartarSinConfirmar(prefs: SharedPreferences, venueId: String): Boolean {
        val llave = prefs.getString(clave(venueId), null)
        val pedidos = leerIntentos(prefs, venueId)
        if (llave == null || pedidos.isEmpty()) return false
        // ponytail: ya hay uno sin confirmar ⇒ no se pisa; mientras exista, «Emitir vale» no deja pedir otro (④).
        if (prefs.getString(sinConfirmar(venueId), null) == null) {
            putString(sinConfirmar(venueId), json.encodeToString(ValeSinConfirmar.serializer(), ValeSinConfirmar(llave, pedidos)))
        }
        return true
    }

    /** D5 (Codex r6): ¿hay un vale de esta mercancía pedido sin respuesta (en curso o sin confirmar) en [venueId]? */
    fun mercanciaEnDuda(prefs: SharedPreferences, venueId: String, lineas: List<IssueAreaTicketLineRequest>): Boolean =
        (leerIntentos(prefs, venueId) + (valeSinConfirmar(prefs, venueId)?.intentos ?: emptyList())).any { it.mismaMercanciaQue(lineas) }

    fun valeSinConfirmar(prefs: SharedPreferences, venueId: String): ValeSinConfirmar? =
        prefs.getString(sinConfirmar(venueId), null)
            ?.let { runCatching { json.decodeFromString(ValeSinConfirmar.serializer(), it) }.getOrNull() }
            ?.takeIf { it.intentos.isNotEmpty() }

    /**
     * «Recuperar» confirmó el vale de [llave]: en UN `commit()` queda su papel pendiente ([ValesSinPapel]) y se olvida el vale sin
     * confirmar (Codex r3 #1: con dos escrituras sueltas, en WINDOWS una podía fallar y perderse el papel, o quedar el registro y
     * salir el original dos veces). `false` = no quedó; no se imprime, y la memoria vuelve a lo que decía el disco (r4 #3).
     */
    fun recuperado(prefs: SharedPreferences, venueId: String, llave: String, codigo: String): Boolean =
        valeSinConfirmar(prefs, venueId)?.llave == llave &&
            ValesSinPapel.agregar(prefs, venueId, codigo, listOf(sinConfirmar(venueId))) { remove(sinConfirmar(venueId)) }

    /**
     * hz:fb957f68:D2 (Codex r1 #1 y #5): el SERVIDOR confirmó el vale de [llave] recién pedido: su papel queda pendiente y su llave
     * se suelta en UN `commit()`. `false` = no quedó: la llave sigue y el reintento trae el MISMO vale. Como [soltar], si la llave ya
     * es otra no la toca.
     */
    fun confirmado(prefs: SharedPreferences, venueId: String, llave: String, codigo: String): Boolean {
        val esEsa = leer(prefs, venueId) == llave
        return ValesSinPapel.agregar(prefs, venueId, codigo, listOf(clave(venueId), intentos(venueId))) {
            if (esEsa) sinLlave(venueId)
        }
    }

    /** Recuperado o descartado: se olvida, sólo si sigue siendo el de [llave]. */
    fun olvidarSinConfirmar(prefs: SharedPreferences, venueId: String, llave: String): Boolean {
        if (valeSinConfirmar(prefs, venueId)?.llave != llave) return false
        return prefs.edit().remove(sinConfirmar(venueId)).commit()
    }
}

/**
 * hz:45c542ef:D4 · La sesión de una persona en esta caja ([SecureStorage.sesionesGuardadas]). Sin [refresh] y con [porAbrir], entró sin internet
 * y el SERVIDOR todavía no se la abre: su [access] es un texto que él no conoce, así cada petición suya se trata como una llave vencida.
 */
@kotlinx.serialization.Serializable
data class SesionGuardada(val staffId: String, val access: String?, val refresh: String? = null, val porAbrir: PorAbrir? = null) {
    /** De qué sucursal es. */
    val sucursal: String? get() = porAbrir?.venueId ?: com.avoqado.pos.bloqueo.sucursalDelToken(access)

    fun sirveEn(venueId: String?): Boolean = venueId.isNullOrBlank() || sucursal.let { it == null || it == venueId }
}

/** Con qué abre el SERVIDOR la sesión de quien entró sin internet, sin que nadie vuelva a poner su PIN, y en qué sucursal. */
@kotlinx.serialization.Serializable
data class PorAbrir(val credencial: String, val venueId: String)
