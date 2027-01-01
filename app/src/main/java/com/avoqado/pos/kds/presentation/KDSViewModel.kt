package com.avoqado.pos.kds.presentation

import android.content.Context
import android.media.RingtoneManager
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.data.KdsHttpException
import com.avoqado.pos.kds.data.KdsPrefs
import com.avoqado.pos.kds.data.KdsTicketsLocalesStore
import com.avoqado.pos.kds.data.ReceptorDeComandas
import com.avoqado.pos.kds.data.nombreDeProveedor
import com.avoqado.pos.kds.domain.AccionDeCocina
import com.avoqado.pos.kds.domain.AvisoDeCocina
import com.avoqado.pos.kds.domain.CanalReparto
import com.avoqado.pos.kds.domain.EntradaDeCasilla
import com.avoqado.pos.kds.domain.EstadoDeCasilla
import com.avoqado.pos.kds.domain.EstadoRepartidor
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.KdsTicketLocal
import com.avoqado.pos.kds.domain.RetiroRespuesta
import com.avoqado.pos.kds.domain.TextosDeCocina
import com.avoqado.pos.kds.domain.TextosDeReparto
import com.avoqado.pos.kds.domain.avisoDeFallo
import com.avoqado.pos.kds.domain.comoLlegoTarde
import com.avoqado.pos.kds.domain.enEsperaDeLiberar
import com.avoqado.pos.kds.domain.esDeUber
import com.avoqado.pos.kds.domain.esperandoRetiro
import com.avoqado.pos.kds.domain.esLocal
import com.avoqado.pos.kds.domain.seTerminaAqui
import com.avoqado.pos.kds.domain.sinTerminadasEnCocina
import com.avoqado.pos.kds.domain.esSinRed
import com.avoqado.pos.kds.domain.estacionElegida
import com.avoqado.pos.kds.domain.estacionesParaElegir
import com.avoqado.pos.kds.domain.estadoDeCasilla
import com.avoqado.pos.kds.domain.idsParaMarcarTodas
import com.avoqado.pos.kds.domain.foliosLocalesCerrados
import com.avoqado.pos.kds.domain.foliosPorPreguntar
import com.avoqado.pos.kds.domain.juntarPorFolio
import com.avoqado.pos.printing.data.ComandaPrinter
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Provider

private const val TAG = "🍳 KDS-VM"

/** M4: ventana en la que un LISTO recién confirmado protege su comanda de un sondeo viejo que la traiga de vuelta. */
private const val VENTANA_BUMP_RECIENTE_MS = 15_000L

/** hz:74e85c6b:D2: las comandas atrasadas llegan en montón: suena la primera, y otra vez si siguen llegando pasado este tiempo. */
private const val ENTRE_SONIDOS_DE_TARDIAS_MS = 10_000L

/** Ajustes de ESTA tablet (se guardan en [KdsPrefs]). «Auto-completar» se quitó: nadie cierra por tiempo (spec §7). */
data class KDSSettings(
    val soundEnabled: Boolean = true,
    val largeFontEnabled: Boolean = false,
)

/**
 * QA del conjunto 2 (21-nov): la cabecera cuenta lo que la pantalla ENSEÑA, no sólo lo que dijo la última lectura del servidor: una
 * comanda que llegó por el WiFi del local (todavía sin servidor) suma, y una que la cocina terminó aquí (también sin red) resta. Antes
 * decía «1–2 de 2» con una sola tarjeta.
 */
internal fun rangoDeComandas(paging: KDSViewModel.BoardPaging, visibles: Int): String {
    val total = paging.total?.let { maxOf(paging.offset + visibles, it - paging.count + visibles) }
    return "${paging.offset + (if (visibles == 0) 0 else 1)}–${paging.offset + visibles} de ${total ?: "—"} comandas"
}

/** Qué enseña la pantalla de cocina (spec 2026-09-27 §4 «Tablet» y §7). Espejo de `VistaDeCocina` de iOS. */
sealed interface VistaDeCocina {
    /** Sin estación elegida — o la guardada ya no existe o se desactivó, y se dice. */
    data class ElegirEstacion(val estaciones: List<StationInfo>, val laGuardadaYaNoExiste: Boolean) : VistaDeCocina

    /** La estación no tiene pantalla (efectiva): se explica y, si se puede, se ofrece prenderla. */
    data class SinPantalla(val estacion: StationInfo, val estado: EstadoDeCasilla) : VistaDeCocina

    /** El tablero de la estación. */
    data class Tablero(val estacion: StationInfo, val estado: EstadoDeCasilla) : VistaDeCocina
}

@HiltViewModel
class KDSViewModel @Inject constructor(
    private val kdsRepository: KDSRepository,
    // El MISMO despachador que usan mesas y vales: ruteo, fallbacks y la regla de que un guard de configuración jamás
    // va delante de la impresión.
    private val comandaDispatcher: ComandaDispatcher,
    // Para el ticket de EMPAQUE, que no pasa por el ruteo.
    private val comandaPrinter: ComandaPrinter,
    private val printConfigRepository: PrintConfigRepository,
    // El deviceId del outbox, NO uno nuevo (regla de offline-first).
    private val syncOutbox: Provider<SyncOutbox>,
    private val prefs: KdsPrefs,
    private val roleManager: RoleManager,
    private val planManager: PlanManager,
    @ApplicationContext private val appContext: Context,
    // Etapa 3 del KDS (3.5): el WiFi del local. Los dos viven fuera del ViewModel (D8).
    private val receptor: ReceptorDeComandas,
    private val ticketsLocales: KdsTicketsLocalesStore,
    private val preparationRepository: com.avoqado.pos.kds.data.KitchenPreparationRepository? = null,
    private val preparationDelivery: com.avoqado.pos.kds.data.PreparationDeliveryService? = null,
    // La pieza que imprime los pedidos de reparto desde cualquier pantalla; null = la propia de este ViewModel.
    impresionCompartida: com.avoqado.pos.kds.data.ImpresionDeComandasDeReparto? = null,
) : ViewModel() {

    private val impresion = impresionCompartida ?: com.avoqado.pos.kds.data.ImpresionDeComandasDeReparto(
        kdsRepository, comandaDispatcher, printConfigRepository, syncOutbox, com.avoqado.pos.kds.data.AvisosDeReparto(),
    )

    data class BoardPaging(val offset: Int = 0, val total: Int? = null, val nextOffset: Int? = null, val loading: Boolean = false, val count: Int = 0)
    private val _boardPaging = MutableStateFlow(BoardPaging())
    val boardPaging = _boardPaging.asStateFlow()
    private var boardOffset = 0
    fun nextBoardPage() { _boardPaging.value.nextOffset?.let { boardOffset = it; viewModelScope.launch { refrescarTablero() } } }
    fun previousBoardPage() { boardOffset = maxOf(0, _boardPaging.value.offset - 100); viewModelScope.launch { refrescarTablero() } }

    /** El plan que trae la pantalla de cocina, con el nombre que manda el servidor. */
    val planDeCocina: String get() = planManager.requiredTierLabel("KITCHEN_DISPLAY") ?: "Pro"
    val tierDeCocina: com.avoqado.pos.core.domain.PlanTier? get() = planManager.requiredTier("KITCHEN_DISPLAY")

    // MARK: - Estado

    private val _vista = MutableStateFlow<VistaDeCocina>(VistaDeCocina.ElegirEstacion(emptyList(), laGuardadaYaNoExiste = false))
    val vista: StateFlow<VistaDeCocina> = _vista.asStateFlow()

    /** Las comandas pendientes de la estación, en orden de llegada (como las manda el servidor). */
    private val _comandas = MutableStateFlow<List<KDSOrder>>(emptyList())
    val comandas: StateFlow<List<KDSOrder>> = _comandas.asStateFlow()

    private val _recientes = MutableStateFlow<List<KDSOrder>>(emptyList())
    val recientes: StateFlow<List<KDSOrder>> = _recientes.asStateFlow()

    /** I2: si la ÚLTIMA lectura de Recientes falló, qué se le dice — la hoja lo pinta en vez de afirmar que no hay
     *  nada. `null` cuando la última lectura sí funcionó (aunque haya salido vacía de verdad). */
    private val _recientesNoLeidas = MutableStateFlow<AvisoDeCocina?>(null)
    val recientesNoLeidas: StateFlow<AvisoDeCocina?> = _recientesNoLeidas.asStateFlow()

    /**
     * D17 (Codex r14 y r15): por qué no se pudo «Deshacer», DENTRO de la hoja de «Recientes» y debajo de ESA comanda (detrás de
     * la hoja o arriba de la lista no se ve). Sólo la respuesta de un toque de la hoja abierta ahora: una que llega después de
     * cerrarla y volver a abrir no se pinta como si acabara de pasar (`aperturaDeRecientes`).
     */
    private val _avisoDeRecientes = MutableStateFlow<Map<String, AvisoDeCocina>>(emptyMap())
    val avisoDeRecientes: StateFlow<Map<String, AvisoDeCocina>> = _avisoDeRecientes.asStateFlow()

    /**
     * D17 (rediseño tras Codex r19): la hoja de «Recientes» vive AQUÍ, no en la pantalla. Abierta = `estacionDeLaHoja` no nula.
     * `aperturaDeRecientes` sube al abrir y al cerrar (el porqué de un toque sólo entra a SU apertura); `lecturaDeRecientes` sube con
     * cada lectura (sólo se publica la última, y sólo si la hoja sigue abierta en esa estación).
     */
    private val _recientesAbierta = MutableStateFlow(false)
    val recientesAbierta: StateFlow<Boolean> = _recientesAbierta.asStateFlow()

    /**
     * D17 (tercer rediseño tras Codex r20, como Toast): un «Deshacer» a la vez. Mientras va al SERVIDOR, los botones de la hoja se
     * apagan y «Recientes» no se vuelve a abrir; al confirmarse la hoja se CIERRA y la comanda regresa al tablero. Así ninguna
     * lectura ni otro toque se cruza con él.
     */
    private val _deshaciendo = MutableStateFlow(false)
    val deshaciendo: StateFlow<Boolean> = _deshaciendo.asStateFlow()
    private var aperturaDeRecientes = 0
    private var lecturaDeRecientes = 0
    private var estacionDeLaHoja: String? = null

    /** Cambiar la vista (otra estación, elegir estación, pantalla apagada) cierra la hoja abierta de otra estación. */
    private fun ponerVista(v: VistaDeCocina) {
        val antes = (_vista.value as? VistaDeCocina.Tablero)?.estacion?.id
        _vista.value = v
        if (estacionDeLaHoja != null && (v as? VistaDeCocina.Tablero)?.estacion?.id != estacionDeLaHoja) cerrarRecientes()
        // Codex r20: el porqué de un «Deshacer» de Cocina no se queda en la barra de Barra.
        if ((v as? VistaDeCocina.Tablero)?.estacion?.id != antes) _avisos.value = _avisos.value.filterNot { it.deDeshacer }
    }

    private fun lecturaVigente(lectura: Int, estacionId: String) = lectura == lecturaDeRecientes && estacionDeLaHoja == estacionId

    /** D17: la hoja de «Recientes» se está leyendo (no enseña «nada se marcó» ni filas de otra apertura). */
    private val _recientesLeyendo = MutableStateFlow(false)
    val recientesLeyendo: StateFlow<Boolean> = _recientesLeyendo.asStateFlow()

    /** Sin red: el tablero se queda con lo que tenía y lo DICE (neutro, nunca rojo). */
    private val _sinConexion = MutableStateFlow(false)
    val sinConexion: StateFlow<Boolean> = _sinConexion.asStateFlow()

    /** Un mensaje que la cocina TIENE que leer: barra fija hasta «Entendido». */
    private val _avisos = MutableStateFlow<List<AvisoDeCocina>>(emptyList())
    /** La barra enseña uno a la vez, el más viejo; cada uno se queda hasta que lo leen («Entendido») o deja de ser cierto. */
    val avisos: StateFlow<List<AvisoDeCocina>> = _avisos.asStateFlow()

    private val _repartidor = MutableStateFlow<Pair<KDSOrder, EstadoRepartidor>?>(null)
    /** El diálogo «Repartidor»: de qué comanda y qué se sabe. `null` = cerrado. */
    val repartidor: StateFlow<Pair<KDSOrder, EstadoRepartidor>?> = _repartidor.asStateFlow()

    private var preguntaPorElRepartidor: kotlinx.coroutines.Job? = null

    private val _exito = MutableStateFlow<String?>(null)
    val exito: StateFlow<String?> = _exito.asStateFlow()

    private val _cambiandoPantalla = MutableStateFlow(false)
    val cambiandoPantalla: StateFlow<Boolean> = _cambiandoPantalla.asStateFlow()

    private val _settings = MutableStateFlow(KDSSettings(soundEnabled = prefs.sonido, largeFontEnabled = prefs.letraGrande))
    val settings: StateFlow<KDSSettings> = _settings.asStateFlow()

    private val _canalesReparto = MutableStateFlow<List<CanalReparto>>(emptyList())
    val canalesReparto: StateFlow<List<CanalReparto>> = _canalesReparto.asStateFlow()

    /** La config con que se armó la vista: nombres de estaciones e impresoras para los textos de la pantalla. */
    private val _config = MutableStateFlow(PrintConfig())
    val config: StateFlow<PrintConfig> = _config.asStateFlow()

    /** «Cambiar de estación» a mano: el sondeo no puede regresar a la guardada mientras se elige. */
    private var eligiendoAMano = false
    /** Lo que ya se veía, por FOLIO (o id si no tiene): la copia `lan:` que el servidor reemplaza es la MISMA comanda — no suena dos veces. */
    private var previousOrderIds: Set<String> = emptySet()
    /** hz:15ec4b14:D25: la nota con que se vio cada comanda la última vez. */
    private var notasVistas: Map<String, String?> = emptyMap()
    private var hasLoadedFromAPI = false

    /** M4: ids marcados LISTO hace poco → cuándo. Ver `bumpsVigentes()`. */
    private val bumpsRecientes = mutableMapOf<String, Long>()
    /**
     * hz:6ee38407:D2 N6: comandas que ESTA pantalla terminó → la revisión de cada fila al quedar Listo (la de la respuesta, o la
     * que se mandó si no vino). Si una lectura la trae con una revisión más nueva, otra pantalla la deshizo: la protección de M4
     * ya no la esconde.
     */
    private val revisionesDeTerminar = mutableMapOf<String, Map<String, Int>>()

    // Etapa 3 del KDS (3.5, D9): las dos fuentes de la mezcla por folio.
    private var delServidor: List<KDSOrder> = emptyList()
    /**
     * D17 (Codex r4 D4): las comandas con tiempos que la proyección local ya dio por terminadas. La primera pintura de cada
     * `publicar` (con lo que dice el servidor o la foto) no las vuelve a enseñar un instante antes de leer la proyección.
     */
    private var ocultasPorTerminadas: Set<String> = emptySet()
    /**
     * Codex r5 #3: hasta la primera proyección de este ViewModel (al abrir la app, también sin red) no se sabe qué comandas con
     * tiempos terminó la cocina: la primera pintura no las enseña y aparecen al leer la proyección (milisegundos), en vez de
     * enseñar un instante una que ya estaba lista.
     */
    private var proyeccionLeida = false
    /** Codex 3.6 (#2): la estación de la que viene [delServidor] (lectura buena o foto del aparato); `null` = nada todavía. */
    private var estacionDelServidor: String? = null
    private var locales: List<KdsTicketLocal> = emptyList()
    /**
     * hz:74e85c6b:D2: las tarjetas que llegaron tarde por el WiFi, por folio, mientras la app siga abierta: su hora y su letrero pasan a la copia
     * del SERVIDOR ([comoLlegoTarde]). Sólo las que aquí se vieron primero por el WiFi: la que ya estaba por internet no llegó tarde.
     */
    private val tardias = mutableMapOf<String, KDSOrder>()
    private var sonoUnaTardia: Job? = null
    /**
     * hz:74e85c6b:D2 (Codex código r1 #8): las que acaban de llegar tarde, con tiempos y sin leer todavía qué le falta a cada una AQUÍ, por folio →
     * si suenan al aparecer. Su cancelación o su «Listo» pudieron llegar antes que ellas: no se enseñan ni suenan hasta saberlo.
     */
    private val porLeer = mutableMapOf<String, Boolean>()
    /** hz:74e85c6b:D2: folios de un solo «Listo» que esta pantalla terminó con internet: si su copia llega después por el WiFi, no reviven. */
    private val terminadasEnLinea = mutableSetOf<String>()
    /** hz:6ee38407:D4 (Codex r1 #4): desde qué copia sigue la pregunta de folios en la próxima vuelta. */
    private var inicioDeFolios = 0
    private var localesJob: Job? = null
    private var estacionObservada: String? = null
    /** Sólo mientras `mientrasSeVe()` corre: el receptor NO puede acusar con la pantalla cerrada (D8). */
    private var pantallaVisible = false
    /**
     * Codex 3.6 (#6), espejo de iOS m1: cada apertura del tablero suma uno. El `finally` de una apertura que tardó en
     * desenrollarse (una lectura colgada no se cancela a medias) sólo apaga si sigue siendo la vigente.
     */
    private var aperturas = 0

    /** D11: sin internet pero recibiendo por el WiFi — la banda lo dice distinto. */
    val recibiendoPorWifi: StateFlow<Boolean> get() = receptor.activo

    /** «Entendido»: sólo el que se estaba leyendo. */
    fun cerrarAviso(leido: AvisoDeCocina? = _avisos.value.firstOrNull()) { _avisos.value = _avisos.value.filterNot { it == leido } }

    fun cerrarExito() { _exito.value = null }

    // MARK: - Sondeo (sólo mientras la pantalla se ve)

    /**
     * 🔴 Lo llama `KDSScreen` desde un `LaunchedEffect`: el sondeo vive MIENTRAS la pantalla está a la vista y se cancela
     * al cerrarla. Antes arrancaba en `init` y este ViewModel —atado al menú «Más»— seguía pidiendo comandas cada 10 s
     * con la pantalla cerrada, en cada aparato donde alguien la abrió una vez.
     */
    suspend fun mientrasSeVe() {
        // Al volver a abrir la pantalla se regresa a la estación guardada: este ViewModel vive con «Más», y un «Cambiar
        // de estación» que se cerró sin elegir no puede dejarla atorada en el selector.
        eligiendoAMano = false
        // M3: este ViewModel sigue vivo con la pantalla cerrada, así que sin esto lo que llegó mientras tanto sonaba
        // como «comanda nueva». El primer tablero de ESTA apertura es la línea base — nunca suena.
        hasLoadedFromAPI = false
        aperturas++
        val mia = aperturas
        pantallaVisible = true
        val openingVenue = kdsRepository.venueIdActual()
        viewModelScope.launch {
            if (openingVenue != null && aperturas == mia) {
                preparationRepository?.refreshCapabilities(openingVenue)
            }
        }
        try {
            refrescar()
            var vuelta = 0
            while (true) {
                delay(10_000)
                vuelta++
                // La config cada minuto en CUALQUIER vista (¿prendieron o apagaron la pantalla desde el dashboard?): el
                // tablero aparece a lo más un minuto después; prenderla desde esta tablet refresca al instante. Entre
                // vueltas, sólo las comandas (no hace nada fuera del tablero).
                if (vuelta % 6 == 0) {
                    // D17 (Codex r1 #9): el interruptor «La cocina puede liberar» se prende en el DASHBOARD con el tablero
                    // abierto; sin esto «Liberar» no aparecía hasta reabrir la pantalla.
                    kdsRepository.venueIdActual()?.let { preparationRepository?.refreshCapabilities(it) }
                    refrescar()
                } else refrescarTablero(conCerradas = true)
                fetchCanalesReparto()
            }
        } finally {
            // Al cerrar la pantalla el receptor se apaga: una comanda acusada aquí sin nadie mirando sería una comanda perdida.
            // Si ya se apagó en el acto ([alOcultarse]) y quizá volvió a abrirse, esta apertura ya no es la vigente.
            if (aperturas == mia) {
                pantallaVisible = false
                sincronizarReceptor()
            }
        }
    }

    /**
     * Codex 3.6 (#6): `ON_STOP` y cerrar el tablero apagan el receptor EN EL ACTO. La lectura del tablero puede quedarse
     * colgada hasta 30 s con el internet caído y el WiFi vivo, y mientras tanto el `finally` de [mientrasSeVe] no corre: el
     * receptor seguía acusando sin nadie mirando y la caja no imprimía. Espejo de iOS (m1 de la T9).
     */
    fun alOcultarse() {
        aperturas++
        pantallaVisible = false
        // D17 (Codex r20 y r21): al ocultarse (Inicio, pantalla apagada, minimizar en WINDOWS, salir de la cocina) se cierra
        // «Recientes»: al volver no reaparece sola con lo de antes.
        cerrarRecientes()
        preparationDelivery?.setDisplayedKeys(null, emptySet())
        sincronizarReceptor()
    }

    /** Relee la config (cache-first), decide qué enseñar y, si es tablero, trae sus comandas (con los folios cerrados, #7). */
    internal suspend fun refrescar() {
        val venueId = kdsRepository.venueIdActual() ?: return
        // Cache-first: primero lo que el aparato ya sabe, sin esperar a la red…
        _config.value = printConfigRepository.getCurrentConfig()
        if (!eligiendoAMano && _config.value.version.isNotEmpty()) ponerVista(vistaPara(prefs.estacion(venueId)))
        sincronizarReceptor()
        // …y luego la verdad del servidor.
        printConfigRepository.refresh(venueId)
        _config.value = printConfigRepository.getCurrentConfig()
        if (!eligiendoAMano) ponerVista(vistaPara(prefs.estacion(venueId)))
        sincronizarReceptor()
        // En el tablero sólo el fetch de comandas decide si hay red (abajo); fuera de él, si nunca vio la config
        // (`version` vacía = sin red desde que se instaló: se dice, en vez de afirmar que no hay estaciones).
        if (_vista.value !is VistaDeCocina.Tablero) _sinConexion.value = _config.value.version.isEmpty()
        refrescarTablero(conCerradas = true)
    }

    private fun vistaPara(guardada: String?): VistaDeCocina {
        val config = _config.value
        val elegida = estacionElegida(guardada, config.stations)
            ?: return VistaDeCocina.ElegirEstacion(
                estacionesParaElegir(config.stations),
                laGuardadaYaNoExiste = guardada != null && config.version.isNotEmpty(),
            )
        val estado = estadoDeCasilla(
            EntradaDeCasilla(
                abiertaAClientes = config.kitchenDisplayOpenToClients,
                esSuperadmin = roleManager.role == "SUPERADMIN",
                puedeConfigurar = roleManager.canManagePrinters,
                tieneAccesoPro = planManager.hasFeature("KITCHEN_DISPLAY"),
                prendida = elegida.hasKitchenDisplay,
            ),
        )
        return if (elegida.hasKitchenDisplay) VistaDeCocina.Tablero(elegida, estado) else VistaDeCocina.SinPantalla(elegida, estado)
    }

    /**
     * @param conCerradas hz:6ee38407:D2 #7: la primera lectura de cada vuelta del sondeo (en la página que se esté viendo) pide los
     * folios que la cocina cerró; cambiar de página o releer tras una acción no (le cuestan al SERVIDOR).
     */
    private suspend fun refrescarTablero(conCerradas: Boolean = false) {
        val numero = ++lecturas
        val tablero = _vista.value as? VistaDeCocina.Tablero ?: return
        val venueId = kdsRepository.venueIdActual()
        if (estacionDelServidor != tablero.estacion.id) {
            boardOffset = 0; _boardPaging.value = BoardPaging()
            // Codex r6 #3: lo que la proyección de OTRA estación dejó no vale aquí; la primera pintura vuelve a esperar a la suya.
            ocultasPorTerminadas = emptySet()
            proyeccionLeida = false
            // Codex r7 #3: una proyección de la estación anterior que siga en vuelo ya no puede marcar ésta como leída.
            preparationEpoch++
        }
        val requestedOffset = boardOffset
        _boardPaging.value = _boardPaging.value.copy(loading = true)
        // hz:6ee38407:D4: en la vuelta del sondeo pregunta por sus copias del WiFi que el SERVIDOR no le devolvió la última vez; en la
        // primera lectura de la estación, por todas (Codex r1 #3). Va rotando por si son más de las que caben (r1 #4).
        val devueltas = if (estacionDelServidor == tablero.estacion.id) delServidor else emptyList()
        val folios = if (conCerradas) foliosPorPreguntar(locales, devueltas, inicioDeFolios) else emptyList()
        inicioDeFolios += folios.size
        val lectura = kdsRepository.fetchBoardPage(tablero.estacion.id, requestedOffset, conCerradas, folios)
        // Codex 3.6 (#7): si mientras tanto eligieron OTRA estación (o cambió la sucursal), esta respuesta es de la anterior:
        // no se pinta bajo el encabezado nuevo, ni se guarda como su foto, ni retira copias locales. La nueva trae la suya.
        val sigue = (_vista.value as? VistaDeCocina.Tablero)?.estacion?.id == tablero.estacion.id &&
            kdsRepository.venueIdActual() == venueId && boardOffset == requestedOffset
        if (!sigue) return
        lectura.fold(
            onSuccess = { page ->
                // hz:6ee38407:D2 regla D: otra pantalla terminó una comanda que aquí sólo estaba por el WiFi: no se vuelve a pintar.
                val cerradas = foliosLocalesCerrados(locales, page.cerradasRecientes)
                if (cerradas.isNotEmpty()) locales = locales.filterNot { it.sourceKey in cerradas }
                // Con la red lenta puede llegar después de una más nueva, y la desharía: de ella sólo valen los folios cerrados.
                if (numero < cuentaDesde && estacionDelServidor == tablero.estacion.id) { // lo que se ve es de ESTA estación
                    if (cerradas.isNotEmpty()) publicar(desdeServidor = false)
                    ticketsLocales.retirarPendientes(page.cerradasRecientes)
                    return
                }
                // Si salió antes de que el SERVIDOR confirmara algo de reparto, todavía no lo trae: se le vuelve a poner encima.
                confirmados = confirmados.filter { it.trasLectura >= numero }
                val nuevas = confirmados.fold(page.items) { lista, c -> c.ponerEn(lista) }
                cuentaDesde = numero
                _boardPaging.value = BoardPaging(requestedOffset, page.total, page.nextOffset, count = page.items.size)
                if (numero > ultimaSinRed) { // si no, la última pregunta falló: ésta sólo contestó tarde
                    _sinConexion.value = false
                    quitarAvisosDeSinConexion(venueId)
                }
                // M4: un sondeo que arrancó ANTES de un LISTO puede traer todavía esa comanda — se ignora mientras
                // el bump está en vuelo, o hasta que el servidor confirme que ya no la manda.
                olvidarBumpsConfirmadosPorElServidor(nuevas)
                soltarTerminadasQueRegresaron(nuevas)
                terminadasEnLinea -= nuevas.filterNot { it.id in bumpsVigentes() }.mapNotNull { it.sourceKey }.toSet() // la regresaron
                val antes = delServidor
                delServidor = nuevas
                estacionDelServidor = tablero.estacion.id
                guardarFoto()
                publicar(desdeServidor = true)
                // Después de publicar: la cocina ve el pedido primero, el papel sale enseguida.
                viewModelScope.launch { impresion.imprimirPendientes(delServidor.filterNot { it.id in bumpsVigentes() }) }
                // Ronda 1: la copia del servidor gana también en el disco. La local pendiente de estos folios sobra; si se
                // quedara, al terminarla en línea (aquí u otra pantalla) el servidor deja de mandarla y resucitaba.
                // I1 (revisión T8): también los de la lectura ANTERIOR — si la copia del WiFi llegó después de la lectura
                // que traía su folio y se terminó antes de la siguiente, un folio que el servidor devolvía y ya no devuelve
                // está terminado. (El tope de 100 sólo deja fuera folios viejos, cuyas copias ya se retiraron.)
                // R3-5: los folios cerrados se borran del disco POR FOLIO, aunque su copia del WiFi todavía no haya salido del disco
                // (si sale después, Room ya no la tiene).
                // «Un solo jefe»: un reenvío por WiFi de un folio cerrado puede volver a aparecer hasta la siguiente lectura buena,
                // que lo vuelve a borrar (aceptado; D4).
                ticketsLocales.retirarPendientes((antes + nuevas).mapNotNull { it.sourceKey }.toSet() + page.cerradasRecientes)
            },
            onFailure = { e ->
                if (numero >= cuentaDesde) { // si no, una más nueva ya contestó o viene en camino: ésta no dice nada
                    boardOffset = _boardPaging.value.offset
                    _boardPaging.value = _boardPaging.value.copy(loading = false)
                    if (esSinRed(e)) { _sinConexion.value = true; ultimaSinRed = maxOf(ultimaSinRed, numero) }
                }
                // Se CONSERVA lo que ya se veía y se sigue mezclando con lo local: sin red la cocina trabaja con eso (D9).
                // Codex 3.6 (#2): abrir sin internet (tablet reiniciada: proceso y ViewModel nuevos) arranca con la última
                // lista buena del servidor guardada en el aparato (≤ 12 h). Sin ella, lo que el servidor devolvía —y cuya
                // copia local ya se retiró— no estaba en ningún lado hasta que volviera el internet.
                if (estacionDelServidor != tablero.estacion.id) {
                    delServidor = kdsRepository.venueIdActual()?.let { prefs.foto(it, tablero.estacion.id) }.orEmpty()
                    estacionDelServidor = tablero.estacion.id
                }
                publicar(desdeServidor = false)
                // M3 sin internet: lo que se ve ahora ES la línea base. Sin esto, con la pantalla abierta sin red, lo que
                // llega por el WiFi del local nunca sonaba (la base sólo la ponía una lectura buena del servidor).
                hasLoadedFromAPI = true
                Log.d(TAG, "No se pudo leer el tablero (se conserva lo que había): ${e.message}")
            },
        )
    }

    /**
     * Codex 3.6 (#2) y hz:128dcac1:D1 «B» (founder, 29-nov): la foto del aparato para abrir sin internet es EXACTAMENTE lo último que
     * devolvió el SERVIDOR, sin restar nada que la tablet crea terminado: se escribe sólo en cada lectura buena. Los botones no la
     * tocan; tras su 200 se relee el tablero en seguida, y esa lectura la deja al día. Aceptado: si la tablet se reinicia sin red
     * entre el 200 y esa lectura (~1 s), la comanda se vuelve a ver y la cocina la vuelve a marcar; nunca se pierde una.
     */
    private fun guardarFoto() {
        val estacion = estacionDelServidor ?: return
        val venueId = kdsRepository.venueIdActual() ?: return
        prefs.guardarFoto(venueId, estacion, delServidor)
    }

    /**
     * D9: `servidor ∪ locales` por folio, menos los bumps en vuelo (M4). Lo del SERVIDOR suena sólo si ya hubo un tablero base; lo que
     * llega por el WiFi, desde la segunda lectura de Room de cada apertura (la primera es parte de la base, M2), aunque el SERVIDOR siga
     * sin contestar (hz:74e85c6b:D2: mudo, tarda hasta 30 s y las atrasadas llegan antes).
     */
    private fun publicar(desdeServidor: Boolean, sonar: Boolean = hasLoadedFromAPI) {
        val servidor = delServidor.map { c -> tardias[c.sourceKey]?.let(c::comoLlegoTarde) ?: c }
        val todas = juntarPorFolio(servidor, locales.filterNot { it.sourceKey in terminadasEnLinea }).filterNot { it.id in bumpsVigentes() }
        todas.filter { esLocal(it.id) && it.conTardias() }.forEach { tardias[it.sourceKey!!] = it }
        // hz:74e85c6b:D2 (Codex código r2 #9 y r3 #5): qué le falta a cada producto lo dice lo guardado aquí. Mientras se lee, la que ya se ve se
        // queda como está: con lo que dicen el SERVIDOR o la caja, uno ya cancelado reaparecía un instante y una reabierta aquí se quitaba.
        fun seLee(c: KDSOrder) = preparationRepository != null && c.preparationVersion == 1 && c.items.any { it.preparation != null }
        val aLaVista = _comandas.value.associateBy { it.sourceKey ?: it.id }
        val juntas = sinTerminadasEnCocina(todas.map { c -> aLaVista[c.sourceKey ?: c.id]?.takeIf { seLee(c) }?.copy(nota = c.nota) ?: c }, capacidadesDePreparacion()).filterNot {
            // Codex r6 #3: antes de la primera proyección de ESTA estación no se sabe cuáles terminó la cocina, sin depender de que ya
            // se hayan leído las capacidades guardadas.
            it.id in ocultasPorTerminadas || (!proyeccionLeida && preparationRepository != null && it.preparationVersion == 1)
        }
        // Codex r7 #2: el sonido se decide aquí con lo que dice el servidor (también las comandas con tiempos que todavía esperan su
        // proyección), no después: una actualización silenciosa que se cruzara ya no puede comérselo.
        // Excepto las que llegaron tarde: ésas las decide lo guardado aquí ([porLeer]), también si venían terminadas y aquí las reabrieron.
        val porSonar = (sinTerminadasEnCocina(todas, capacidadesDePreparacion()) + todas.filter { it.conTardias() }).distinctBy { it.id }
            .filterNot { it.id in ocultasPorTerminadas }
        val (sinLeer, listas) = porSonar.filterNot { (it.sourceKey ?: it.id) in previousOrderIds }
            .partition { c -> seLee(c) && c.conTardias() && c.sourceKey !in aLaVista }
        sinLeer.forEach { porLeer.putIfAbsent(it.sourceKey ?: it.id, sonar) }
        // hz:15ec4b14:D25: quien ya leyó la tarjeta no la vuelve a mirar: una nota nueva o corregida suena como una comanda nueva.
        val conNotaNueva = porSonar.filter { c -> (c.sourceKey ?: c.id).let { it in previousOrderIds && it in notasVistas && c.nota != null && c.nota != notasVistas[it] } }
        if (sonar) suenan(listas + conNotaNueva)
        notasVistas = todas.associate { (it.sourceKey ?: it.id) to it.nota }
        previousOrderIds = porSonar.map { it.sourceKey ?: it.id }.toSet()
        if (desdeServidor) hasLoadedFromAPI = true
        _comandas.value = juntas.filterNot { (it.sourceKey ?: it.id) in porLeer }
        _repartidor.value?.let { (c, _) -> if (_comandas.value.none { it.id == c.id }) { cerrarRepartidor(); comandaDelDialogoSeFue() } }
        val epoch = ++preparationEpoch
        val venueId = kdsRepository.venueIdActual() ?: return
        val repository = preparationRepository ?: return
        viewModelScope.launch {
            try {
            if (epoch != preparationEpoch || kdsRepository.venueIdActual() != venueId) return@launch
            val raw = todas.flatMap { order -> if (order.preparationVersion == 1)
                order.items.mapNotNull { item -> preparationLine(order, item) } else emptyList() }
            // Lo que se le contesta a la caja («ya lo enseño»): hasta que lo guardado aquí está pintado, también lo que la cocina ya terminó.
            val notas = todas.filter { it.preparationVersion == 1 && it.nota != null }
                .flatMap { order -> order.items.mapNotNull { item -> preparationLine(order, item)?.let { it.stableKey to order.nota } } }.toMap()
            fun seEnsenan() = preparationDelivery?.setDisplayedKeys(venueId, if (pantallaVisible) raw.map { it.stableKey }.toSet() else emptySet(), notas)
            if (raw.isEmpty()) { seEnsenan(); return@launch }
            val projected = raw.chunked(100).flatMap { repository.merge(venueId, it, acceptBaseline = desdeServidor) }.associateBy { it.stableKey }
            val pending = repository.pendingKeys(venueId, projected.values.toList())
            if (epoch != preparationEpoch || kdsRepository.venueIdActual() != venueId) return@launch
            // D17: la proyección local (lo que la cocina hizo aquí, también sin red) decide si ya terminó: sale del tablero.
            val proyectadas = todas.map { order -> order.copy(items = order.items.map { item ->
                val baseline = preparationLine(order, item)
                val row = baseline?.let { projected[it.stableKey] }
                if (row == null) item else item.copy(quantity = row.quantity, preparation = row.preparation,
                    preparationRevision = row.preparationRevision, pendingPreparation = row.stableKey in pending)
            }) }
            val visibles = sinTerminadasEnCocina(proyectadas, capacidadesDePreparacion())
            ocultasPorTerminadas = (proyectadas.map { it.id }.toSet() - visibles.map { it.id }.toSet())
            proyeccionLeida = true
            aparecen(visibles)
            seEnsenan()
            // hz:f9598584:D4: el «Sin conexión» del repositorio nunca se pinta aquí. Sin red ya lo dice la franja de arriba, y con
            // red es un aviso viejo (20-nov); abajo tapaba «Terminar comanda».
            repository.notice.value?.takeUnless { it.esSinConexion() }
                ?.let { sumarAviso(AvisoDeCocina(it, esError = false)) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (epoch == preparationEpoch) {
                    preparationDelivery?.setDisplayedKeys(null, emptySet())
                    // Sin la proyección, la cocina ve lo que dice el servidor (nunca se queda sin las comandas con tiempos).
                    aparecen(sinTerminadasEnCocina(todas, capacidadesDePreparacion()))
                    sumarAviso(AvisoDeCocina(e.message ?: "No se pudo recuperar la preparación guardada", esError = true))
                }
            }
        }
    }

    private fun aparecen(visibles: List<KDSOrder>) {
        _comandas.value = visibles
        suenan(visibles.filter { porLeer[it.sourceKey ?: it.id] == true })
        porLeer.clear()
    }

    /** Las que llegan tarde llegan juntas: suena la primera, y las demás hasta pasados [ENTRE_SONIDOS_DE_TARDIAS_MS]. */
    private fun suenan(comandas: List<KDSOrder>) {
        val nuevas = comandas.filterNot { it.cancelNotice } // no hay nada que preparar (hz:0555ee15:D28)
        if (nuevas.isEmpty() || nuevas.all { it.conTardias() } && sonoUnaTardia?.isActive == true) return
        playNotificationSound()
        if (nuevas.any { it.conTardias() }) sonoUnaTardia = viewModelScope.launch { delay(ENTRE_SONIDOS_DE_TARDIAS_MS) }
    }

    /** Con su folio adelante («#12. Sin conexión: …») es de algo que se pidió y no salió: se queda hasta «Entendido». */
    private fun String.esSinConexion() = startsWith("Sin conexión")
    private fun KDSOrder.conTardias() = items.any { it.tardia }

    /**
     * QA del conjunto (20-nov): la UI no miente. Al primer sondeo bueno del tablero se quita todo «Sin conexión…» sin folio que se quedó a
     * la vista: el de la barra, el de «Recientes» abierta (se vuelve a leer, sin cerrarla) y el de las capacidades de preparación
     * (se reconfirman con el servidor; hasta entonces no se repinta).
     */
    private fun quitarAvisosDeSinConexion(venueId: String?) {
        _avisos.value = _avisos.value.filterNot { it.texto.esSinConexion() }
        if (_recientesNoLeidas.value?.texto?.esSinConexion() == true && estacionDeLaHoja != null &&
            !_recientesLeyendo.value && !_deshaciendo.value) leerHoja()
        val repository = preparationRepository
        if (venueId != null && repository != null && repository.notice.value?.esSinConexion() == true)
            viewModelScope.launch { repository.refreshCapabilities(venueId) }
    }

    /** Las capacidades confirmadas (sin red, las guardadas). Función y no la propiedad: `publicar` puede correr antes de inicializarla. */
    private fun capacidadesDePreparacion(): com.avoqado.pos.kds.domain.PreparationCapabilities =
        preparationRepository?.capabilities?.value ?: com.avoqado.pos.kds.domain.PreparationCapabilities()

    /** Cuántas lecturas del tablero han salido, cuál es la que se ve y cuál fue la última que no encontró red. */
    private var lecturas = 0L
    private var cuentaDesde = 0L
    private var ultimaSinRed = 0L

    /** Lo que el SERVIDOR confirmó de un pedido de reparto cuando ya había salido la lectura [trasLectura]: ésa y las de antes no lo traen. */
    private class Confirmado(val trasLectura: Long, val cual: (KDSOrder) -> Boolean, val cambio: (KDSOrder) -> KDSOrder?) {
        fun ponerEn(lista: List<KDSOrder>) = lista.mapNotNull { c -> if (cual(c)) cambio(c) else c }
    }
    private var confirmados = emptyList<Confirmado>()

    private var preparationEpoch = 0L
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun observePreparationDelivery() {
        preparationDelivery?.let { service ->
            viewModelScope.launch { service.changes.debounce(150).collect { venueId ->
                if (pantallaVisible && kdsRepository.venueIdActual() == venueId) publicar(desdeServidor = false, sonar = false)
            } }
            // hz:fb02e3e1:D8: la marca la hizo OTRO aparato y llegó por el WiFi: su confirmación le llega a él, no a esta pantalla. Al segundo
            // el SERVIDOR casi siempre ya la tiene; si «Pendiente de sincronizar» sigue a la vista, se relee. `changes` también suena con las
            // entregas propias: con internet lento cuesta una lectura de más.
            viewModelScope.launch { service.changes.debounce(1_000).conflate().collect { venueId ->
                if (pantallaVisible && kdsRepository.venueIdActual() == venueId &&
                    _comandas.value.any { comanda -> comanda.items.any { it.pendingPreparation } }) refrescarTablero()
            } }
            // hz:fb02e3e1:D8: el SERVIDOR ya contestó la marca: se relee en ese momento (como «Servicio y entregas»), o «Pendiente de
            // sincronizar» y el gris de «Terminar comanda» seguían hasta el sondeo de 10 s.
            viewModelScope.launch {
                // `conflate`: con una lectura lenta en curso, la cola no se detiene a esperar a esta pantalla.
                syncOutbox.get().acks.filter { it.tipo == SyncIntentTypes.KDS_ITEM_PROGRESS && !it.isRetry }
                    .debounce(150).conflate().collect { if (pantallaVisible) refrescarTablero() }
            }
            viewModelScope.launch { service.notice.collect { message ->
                if (pantallaVisible && message != null) sumarAviso(AvisoDeCocina(message, esError = false))
            } }
        }
    }
    init { observePreparationDelivery() }
    private fun preparationLine(order: KDSOrder, item: com.avoqado.pos.kds.domain.KDSOrderItem): com.avoqado.pos.kds.domain.PreparationLine? =
        item.preparation?.let { counts -> com.avoqado.pos.kds.domain.PreparationLine(
            id = if (esLocal(order.id)) "local:${item.id}" else item.id, orderId = order.orderId,
            orderItemId = item.orderItemId, externalId = item.externalId, sourceKey = order.sourceKey,
            stationId = order.printStationId, orderNumber = order.orderNumber, productName = item.productName,
            quantity = item.quantity, serviceCourse = item.serviceCourse, orderPromotionId = item.orderPromotionId,
            preparation = counts, preparationRevision = item.preparationRevision, stationCount = item.stationCount ?: 1,
            removedAt = item.removedAt,
        ) }

    val preparationCapabilities = preparationRepository?.capabilities
        ?: MutableStateFlow(com.avoqado.pos.kds.domain.PreparationCapabilities()).asStateFlow()

    /**
     * D17: «Liberar» sale en la pantalla de cocina SÓLO con el interruptor del negocio prendido (aunque quien mire sea gerente:
     * apagado, liberar es de la caja). El permiso sigue siendo el del SERVIDOR (`permissionsFor`).
     */
    fun canPreparation(action: com.avoqado.pos.kds.domain.PreparationAction): Boolean =
        preparationRepository?.canFromKitchen(action) == true

    fun progress(orderId: String, item: com.avoqado.pos.kds.domain.KDSOrderItem,
        action: com.avoqado.pos.kds.domain.PreparationAction, quantity: Int,
        from: com.avoqado.pos.kds.domain.PreparationState?, reason: String?) {
        val order = _comandas.value.firstOrNull { it.id == orderId } ?: return
        val venueId = kdsRepository.venueIdActual() ?: return
        val row = preparationLine(order, item) ?: return
        viewModelScope.launch {
            try {
                val repository = preparationRepository ?: error("Actualiza la app para usar preparación por producto")
                if (!repository.negotiated(venueId)) repository.refreshCapabilities(venueId)
                // hz:6ee38407:D2 regla C: con su «Terminar» en vuelo, ningún avance de esta comanda se guarda (se reproduciría encima).
                if (orderId in _terminando.value) return@launch
                avanzando[orderId] = (avanzando[orderId] ?: 0) + 1
                // D17: lo que se libera desde la cocina no imprime el papel «LIBERAR» (la cocina ya lo ve en su pantalla).
                try { repository.act(venueId, listOf(row), action, quantity, from, reason, withPaper = false, fromKitchen = true) }
                finally { val n = (avanzando[orderId] ?: 1) - 1; if (n <= 0) avanzando.remove(orderId) else avanzando[orderId] = n }
                publicar(desdeServidor = false, sonar = false)
                _exito.value = "${action.label}: $quantity · ${item.productName}"
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { sumarAviso(AvisoDeCocina(e.message ?: "No se pudo guardar el avance", esError = true)) }
        }
    }

    // MARK: - hz:6ee38407:D2 «Terminar comanda» (sólo con internet; nunca por la cola)

    /** Comandas cuyo «Terminar» va al SERVIDOR: su botón trabaja y no acepta otro toque, y sus avances no se guardan. */
    private val _terminando = MutableStateFlow<Set<String>>(emptySet())
    val terminando: StateFlow<Set<String>> = _terminando.asStateFlow()

    /** Regla C: cuántos avances de cada comanda se están guardando ahora mismo (mientras, no se termina). */
    private val avanzando = mutableMapOf<String, Int>()

    /**
     * La pantalla confirma antes. Una llamada directa: el SERVIDOR deja Listo todo lo que falta, en una transacción. Sin respuesta
     * no se reenvía sola (regla G): se dice y el tablero se relee, ahora y en cada sondeo.
     *
     * @param vista la comanda tal como la vio el diálogo al abrirse (#5): sus revisiones viajan aunque un sondeo la haya cambiado
     * después; si cambió, el SERVIDOR contesta `KDS_FINISH_STALE`.
     */
    fun terminarComanda(vista: KDSOrder) {
        val id = vista.id
        // #5: se fue del tablero con el diálogo abierto (otra pantalla la terminó): se dice, no se calla.
        if (_comandas.value.none { it.id == id }) { comandaDelDialogoSeFue(); return }
        if (id in _terminando.value) return
        val venueId = kdsRepository.venueIdActual() ?: return
        val repository = preparationRepository ?: return
        // «Enterado» dice que vio lo cancelado, así que manda también esas filas (hz:0555ee15:D28).
        val filas = vista.items.filter { it.removedAt == null || vista.cancelNotice }.mapNotNull { preparationLine(vista, it) }
        if (seTerminaAqui(vista, _sinConexion.value)) return terminarEnEsteAparato(vista, filas, venueId, repository)
        // El diálogo pudo quedarse abierto al caerse la red: sólo con internet.
        if (_sinConexion.value) {
            sumarAviso(AvisoDeCocina(if (vista.cancelNotice) TextosDeCocina.ENTERADO_SIN_RED else TextosDeCocina.TERMINAR_SIN_RED, esError = false))
            return
        }
        if ((avanzando[id] ?: 0) > 0) {
            sumarAviso(AvisoDeCocina(TextosDeCocina.TERMINAR_PENDIENTE, esError = false))
            return
        }
        _terminando.value = _terminando.value + id
        viewModelScope.launch {
            var apartada = false
            var releer = false
            try {
                // Regla C y #6: lo pintado puede ir atrasado; el repositorio de todo el aparato sabe si algo de estas filas espera
                // sincronizarse y, si no, las aparta: ningún avance suyo se guarda (tablero ni «Servicio y entregas») hasta soltarlas.
                apartada = try { repository.apartarParaTerminar(venueId, filas) }
                    catch (e: CancellationException) { throw e } catch (e: Exception) { false }
                if (!apartada) {
                    sumarAviso(AvisoDeCocina(TextosDeCocina.TERMINAR_PENDIENTE, esError = false))
                    return@launch
                }
                when (val r = kdsRepository.terminar(id, filas.map { com.avoqado.pos.kds.data.FilaVista(it.id, it.preparationRevision) })) {
                    is com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado -> {
                        // Regla G: el 200 manda; si la caché o la relectura fallan, sigue confirmado. Codex código r6 #4: primero se
                        // guardan sus filas y DESPUÉS se anuncia; la foto del aparato la deja al día la relectura (D1 «B»).
                        val terminada = r.pendientesDeLiberar.isEmpty() && r.terminada
                        if (terminada) {
                            // Como un LISTO (M4): un sondeo que salió antes no la regresa y la foto del aparato ya no la trae.
                            bumpsRecientes[id] = System.currentTimeMillis()
                            revisionesDeTerminar[id] = vista.items.associate { it.id to it.preparationRevision } +
                                r.items.associate { it.id to it.preparationRevision }
                            // R3-4 / r4 #4: la proyección que un sondeo armó ANTES del 200 queda invalidada.
                            preparationEpoch++
                        }
                        try {
                            // Regla E: unidas por id a las filas conocidas, sólo si son más nuevas, en lotes de 100.
                            com.avoqado.pos.kds.domain.unirDevueltas(filas, r.items).chunked(100)
                                .forEach { repository.merge(venueId, it, acceptBaseline = true) }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { Log.w(TAG, "No se guardó la respuesta de Terminar (la relectura la corrige): ${e.message}") }
                        if (r.pendientesDeLiberar.isNotEmpty()) {
                            sumarAviso(AvisoDeCocina(TextosDeCocina.cajaTieneQueLiberar(r.pendientesDeLiberar), esError = false))
                        } else if (terminada) {
                            if (!vista.cancelNotice) _exito.value = TextosDeCocina.COMANDA_TERMINADA
                            // R3-4: sale sólo esta tarjeta (las demás conservan su proyección: un «Preparando» guardado aquí no
                            // regresa a «Pendiente»).
                            _comandas.value = _comandas.value.filterNot { it.id == id }
                        }
                        releer = true
                    }
                    com.avoqado.pos.kds.data.TerminarRespuesta.Incierto -> {
                        sumarAviso(AvisoDeCocina(TextosDeCocina.TERMINAR_INCIERTO, esError = false))
                        releer = true
                    }
                    is com.avoqado.pos.kds.data.TerminarRespuesta.Rechazado -> {
                        val cambio = r.codigo == "KDS_FINISH_STALE"
                        sumarAviso(AvisoDeCocina(if (cambio) TextosDeCocina.TERMINAR_CAMBIO else r.mensaje, esError = true))
                        releer = cambio
                    }
                }
            } finally {
                // #9: en cuanto hay respuesta (o no la hubo) se sueltan los avances por producto: no esperan a la relectura, que con el
                // SERVIDOR mudo puede tardar otro plazo de 30 s.
                if (apartada) repository.soltarTerminar(filas)
                _terminando.value = _terminando.value - id
            }
            if (releer) releerTrasTerminar()
        }
    }

    /**
     * hz:74e85c6b:D2: la que llegó tarde ([seTerminaAqui]), sin el SERVIDOR. Son los mismos toques de siempre, producto por producto, y van
     * por la cola: lo pendiente a «Preparando» y lo que se prepara a «Listo». Lo retenido no se toca. Si uno no se puede, lo ya
     * hecho queda y lo demás sigue en la tarjeta.
     */
    private fun terminarEnEsteAparato(vista: KDSOrder, filas: List<com.avoqado.pos.kds.domain.PreparationLine>, venueId: String,
        repository: com.avoqado.pos.kds.data.KitchenPreparationRepository) {
        _terminando.value += vista.id
        viewModelScope.launch {
            suspend fun avanza(fila: com.avoqado.pos.kds.domain.PreparationLine, accion: com.avoqado.pos.kds.domain.PreparationAction) =
                fila.preparation.available(accion).takeIf { it > 0 }
                    ?.let { repository.act(venueId, listOf(fila), accion, it, withPaper = false, fromKitchen = true).single() } ?: fila
            try {
                filas.forEach {
                    avanza(avanza(it, com.avoqado.pos.kds.domain.PreparationAction.START), com.avoqado.pos.kds.domain.PreparationAction.READY)
                }
                _exito.value = TextosDeCocina.terminadaTarde(enEsperaDeLiberar(vista))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { sumarAviso(AvisoDeCocina(e.message ?: "No se pudo guardar el avance", esError = true)) }
            finally {
                _terminando.value -= vista.id
                publicar(desdeServidor = false, sonar = false)
            }
        }
    }

    /** #5: la comanda del diálogo ya no está en el tablero (otra pantalla la terminó): la pantalla cierra el diálogo y lo dice. */
    fun comandaDelDialogoSeFue() = sumarAviso(AvisoDeCocina(TextosDeCocina.TERMINAR_CAMBIO, esError = true))

    /** Si la relectura falla, el sondeo de cada 10 s vuelve a leer: nada de lo ya dicho cambia. */
    private suspend fun releerTrasTerminar() {
        try { refrescarTablero() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Log.w(TAG, "No se releyó el tablero tras Terminar: ${e.message}") }
    }

    /**
     * D8: el receptor sólo vive con un Tablero en pantalla, y anuncia SU estación. Se llama cada vez que cambia la vista
     * y al cerrar la pantalla. Observa el almacén local de esa estación para mezclar lo que llega por WiFi.
     */
    private fun sincronizarReceptor() {
        val venueId = kdsRepository.venueIdActual()
        val tablero = _vista.value as? VistaDeCocina.Tablero
        if (venueId == null || tablero == null || !pantallaVisible) {
            preparationDelivery?.setDisplayedKeys(null, emptySet())
            receptor.desactivar()
            localesJob?.cancel(); localesJob = null
            estacionObservada = null
            locales = emptyList()
            return
        }
        receptor.activar(venueId, tablero.estacion.id)
        if (localesJob?.isActive != true || estacionObservada != tablero.estacion.id) {
            preparationDelivery?.setDisplayedKeys(null, emptySet())
            localesJob?.cancel()
            estacionObservada = tablero.estacion.id
            // Lo de la estación anterior no se mezcla con la nueva mientras llega la primera lectura.
            locales = emptyList()
            localesJob = viewModelScope.launch {
                // M2 (revisión T8): Room contesta DESPUÉS de la primera lectura del servidor. Lo que ya estaba guardado es
                // parte de la línea base de esta apertura, no «comanda nueva»: su primera lectura no suena.
                var primera = true
                ticketsLocales.deLaEstacion(venueId, tablero.estacion.id)
                    // M4 (revisión final, paridad con iOS m2 de la T9): si la observación de lo guardado se cae, el receptor
                    // se APAGA en vez de tumbar la app — acusar lo que la pantalla ya no pinta es peor que el papel. La
                    // siguiente `sincronizarReceptor` (la lectura de cada minuto, elegir estación, volver al frente) la
                    // recrea y lo vuelve a prender; aquí no se recrea: un error que persiste giraría sin fin.
                    .catch { e ->
                        Log.w(TAG, "La observación de lo guardado se cayó: ${e.message} — receptor apagado hasta la siguiente lectura")
                        preparationDelivery?.setDisplayedKeys(null, emptySet())
                        receptor.desactivar()
                    }
                    .collect {
                        locales = it
                        publicar(desdeServidor = false, sonar = !primera)
                        // hz:6ee38407:D4 (Codex r2 #2): si lo guardado llegó DESPUÉS de la primera lectura del tablero, esa lectura
                        // no preguntó por estas copias: una lectura más, sólo si alguna no la devolvió el SERVIDOR (no bloquea nada).
                        if (primera && estacionDelServidor == tablero.estacion.id && foliosPorPreguntar(it, delServidor).isNotEmpty()) {
                            viewModelScope.launch { refrescarTablero(conCerradas = true) }
                        }
                        primera = false
                    }
            }
        }
    }

    /** M4: ids protegidos AHORA MISMO — poda primero los que ya caducaron (ventana de 15 s). */
    private fun bumpsVigentes(): Set<String> {
        val corte = System.currentTimeMillis() - VENTANA_BUMP_RECIENTE_MS
        bumpsRecientes.entries.removeAll { it.value < corte }
        return bumpsRecientes.keys
    }

    /** N6: una comanda terminada aquí que el SERVIDOR devuelve con una fila más nueva que su «Listo» regresó (Deshacer): se ve. */
    private fun soltarTerminadasQueRegresaron(nuevas: List<KDSOrder>) {
        revisionesDeTerminar.keys.retainAll(bumpsVigentes())
        for (c in nuevas) {
            val listas = revisionesDeTerminar[c.id] ?: continue
            if (c.items.any { it.removedAt == null && it.preparation != null && it.preparationRevision > (listas[it.id] ?: -1) }) {
                bumpsRecientes.remove(c.id)
                revisionesDeTerminar.remove(c.id)
            }
        }
    }

    /** El servidor ya no manda estos ids: dejó de hacer falta protegerlos (no hay que esperar los 15 s). */
    private fun olvidarBumpsConfirmadosPorElServidor(nuevas: List<KDSOrder>) {
        bumpsVigentes().filterNot { id -> nuevas.any { it.id == id } }.forEach(bumpsRecientes::remove)
    }

    // MARK: - Estación

    fun elegirEstacion(id: String) {
        val venueId = kdsRepository.venueIdActual() ?: return
        prefs.guardarEstacion(venueId, id)
        eligiendoAMano = false
        _comandas.value = emptyList()
        previousOrderIds = emptySet()
        hasLoadedFromAPI = false
        ponerVista(vistaPara(id))
        delServidor = emptyList()
        estacionDelServidor = null
        sincronizarReceptor()
        // Codex r2 #2 (D4): la primera lectura de la estación elegida también pide los cierres y pregunta por sus copias.
        viewModelScope.launch { refrescarTablero(conCerradas = true) }
    }

    fun cambiarEstacion() {
        eligiendoAMano = true
        ponerVista(VistaDeCocina.ElegirEstacion(estacionesParaElegir(_config.value.stations), laGuardadaYaNoExiste = false))
        sincronizarReceptor()
    }

    // MARK: - LISTO, lote y deshacer

    /** Pueden juntarse varios (uno por pedido, o el de «Marcar todas»): lo que la cocina no ha leído no se pierde ni se repite. */
    private fun sumarAviso(nuevo: AvisoDeCocina) {
        if (nuevo.texto.esSinConexion()) ultimaSinRed = lecturas // la que ya venía en camino no prueba que la red volvió: no lo quita
        if (_avisos.value.none { it.texto == nuevo.texto }) _avisos.value += nuevo
    }

    /**
     * LISTO de un toque: sale del tablero al instante; sin red o sólo local va como marca `BUMP` (D10). [advertidos]: los productos en duda
     * que la persona VIO en el diálogo; de los demás se avisa después.
     */
    fun listo(id: String, advertidos: Set<String> = emptySet()) {
        val toque = System.currentTimeMillis()
        val comanda = _comandas.value.firstOrNull { it.id == id } ?: return
        if (comanda.preparationVersion == 1) {
            sumarAviso(AvisoDeCocina("Marca el avance de cada producto. Los tiempos retenidos siguen en espera de liberar.", esError = false))
            return
        }
        _comandas.value = _comandas.value.filterNot { it.id == id }
        if (esLocal(id)) {
            // Sólo existe aquí: no hay id del servidor que «bumpear». La marca por folio lo resuelve al sincronizar.
            // M3 (revisión final): protegida como un bump en vuelo hasta que el disco avise — un sondeo en ese hueco la
            // pintaba otra vez un instante, con su fila todavía pendiente en memoria.
            bumpsRecientes[id] = System.currentTimeMillis()
            viewModelScope.launch { marcarListaSinServidor(comanda, toque) }
            return
        }
        // M4: protege contra un sondeo que ya estaba en vuelo y todavía no sabe de este bump.
        bumpsRecientes[id] = System.currentTimeMillis()
        viewModelScope.launch {
            // D1 «B»: tras el 200 se relee el tablero en seguida; esa lectura deja la foto al día (los botones no la tocan).
            kdsRepository.bumpOrder(id).onSuccess { cerrada ->
                comanda.sourceKey?.let(terminadasEnLinea::add)
                // Otra pantalla pidió quitar un producto y ésta no lo sabía: nadie advirtió antes de marcarla lista. Se dice ahora.
                val enDuda = cerrada?.let { esperandoRetiro(it, emptySet()) }.orEmpty().filterNot { it.id in advertidos }
                if (enDuda.isNotEmpty()) sumarAviso(AvisoDeCocina(TextosDeReparto.yaListaSinConfirmar(comanda, enDuda), esError = false))
                refrescarTablero()
            }.onFailure { e ->
                bumpsRecientes.remove(id)
                if (esSinRed(e) && comanda.sourceKey != null) {
                    // D10: sin red, con folio ⇒ marca BUMP por la cola + `listaEnMillis`. Sale de la pantalla y NO dice error.
                    _sinConexion.value = true
                    marcarListaSinServidor(comanda, toque)
                    return@onFailure
                }
                if (esSinRed(e)) _sinConexion.value = true
                // Sin folio (Uber, filas viejas) o un «no» del servidor: REGRESA y se dice por qué, como antes.
                // La de Uber, como está AHORA: mientras tanto pudo contestar un retiro, o el cliente cancelar (entonces ya no regresa).
                val alDia = if (esDeUber(comanda)) delServidor.firstOrNull { it.id == id } else comanda
                val aviso = avisoDeFallo(e, AccionDeCocina.LISTO)
                // Aquí ya no está, y no se sabe si la cancelaron o quedó en otra página: no se cuela en ésta, pero se dice cuál falló.
                if (alDia == null) return@onFailure sumarAviso(aviso.copy(
                    texto = "#${comanda.orderNumber}. ${if (esSinRed(e)) TextosDeCocina.LISTO_SIN_CONFIRMAR else aviso.texto}"))
                if (_comandas.value.none { it.id == id }) _comandas.value = (_comandas.value + alDia).sortedBy { it.createdAt }
                sumarAviso(aviso)
            }
        }
    }

    /** D10: persiste `listaEnMillis` ANTES de encolar la marca (la pantalla la esconde ya; el servidor se entera al sincronizar). */
    private suspend fun marcarListaSinServidor(comanda: KDSOrder, toque: Long) {
        val sourceKey = comanda.sourceKey ?: return
        val venueId = kdsRepository.venueIdActual() ?: return
        val tablero = (_vista.value as? VistaDeCocina.Tablero)?.estacion?.id
        val stationId = comanda.printStationId ?: tablero ?: return
        // 🔴 Ronda 1: PRIMERO la marca, DESPUÉS `listaEnMillis`. La cola es durable (se escribe antes de tocar la red): si el
        // proceso muere entre las dos, lo peor es que la comanda se siga viendo hasta que el servidor procese el BUMP. Al
        // revés, la pantalla la escondía para siempre y el servidor nunca se enteraba: una marca perdida.
        // Las dos pueden fallar (disco lleno) y ninguna tumba la app (M14).
        val fallo = runCatching {
            syncOutbox.get().enqueue(
                venueId,
                SyncIntentTypes.KDS_TICKET_MARK,
                buildJsonObject {
                    put("sourceKey", sourceKey)
                    put("stationId", stationId)
                    put("action", KitchenDeliveryPolicy.BUMP)
                    put("label", comanda.orderNumber)
                },
                createdAtLocal = toque, // con el SERVIDOR colgado se llega aquí hasta 30 s después del toque (hz:nube0000:na45839e)
            )
        }.exceptionOrNull()
        if (fallo is CancellationException) throw fallo
        if (fallo != null) {
            // Sin marca no se esconde (el servidor nunca se enteraría). M1 (revisión T8): y se DICE — la comanda regresa
            // a su lugar ahora con el aviso, en vez de desaparecer callada hasta la siguiente lectura.
            Log.w(TAG, "No se pudo encolar el BUMP de $sourceKey: ${fallo.message}")
            bumpsRecientes.remove(comanda.id) // M3: sin marca no hay nada que proteger; la siguiente lectura la sigue mostrando
            if (_comandas.value.none { it.id == comanda.id }) _comandas.value = (_comandas.value + comanda).sortedBy { it.createdAt }
            sumarAviso(avisoDeFallo(fallo, AccionDeCocina.LISTO))
            return
        }
        // M1 (revisión final): la sombra va con la estación del TABLERO donde se tocó LISTO — la que este tablero lee
        // (`deLaEstacion`). Con la de una comanda de OTRA estación, la comanda regresaba aquí hasta que el servidor procesara
        // el BUMP. El BUMP, arriba, sí lleva la estación de la comanda.
        runCatching { ticketsLocales.marcarLista(comanda, venueId, tablero ?: stationId) }
            .onFailure { Log.w(TAG, "No se pudo persistir el LISTO de $sourceKey: ${it.message}") }
    }

    /** «Marcar todas listas» (la pantalla confirma antes). Nunca un delivery sin aceptar. Sin red: una marca BUMP por comanda con folio. */
    fun marcarTodasListas() {
        val listas = idsParaMarcarTodas(_comandas.value, _avisando.value)
        // Las de Uber van cada una por su cuenta: sólo la respuesta de «Listo» dice si otra pantalla dejó un producto en duda.
        val (deUber, quitadas) = _comandas.value.filter { it.id in listas }.partition(::esDeUber)
        deUber.forEach { listo(it.id) }
        if (quitadas.isEmpty()) return
        val ids = quitadas.map { it.id }
        _comandas.value = _comandas.value.filterNot { it.id in ids }
        val (localesIds, delServidorIds) = ids.partition { esLocal(it) }
        val ahora = System.currentTimeMillis()
        localesIds.forEach { bumpsRecientes[it] = ahora } // M3 (revisión final): como en listo()
        viewModelScope.launch { quitadas.filter { it.id in localesIds }.forEach { marcarListaSinServidor(it, ahora) } }
        if (delServidorIds.isEmpty()) return
        // M4/Ronda 3: mismo blindaje que listo() — un sondeo que ya estaba en vuelo no puede resucitar el lote.
        delServidorIds.forEach { bumpsRecientes[it] = ahora }
        viewModelScope.launch {
            kdsRepository.bumpBatch(delServidorIds)
                .onSuccess {
                    quitadas.filter { it.id in delServidorIds }.mapNotNullTo(terminadasEnLinea) { it.sourceKey }
                    refrescarTablero() // D1 «B»: la relectura deja la foto al día
                }
                .onFailure { e ->
                    // El lote no aplicó: se sueltan del blindaje también, o un sondeo real que SÍ las trae de
                    // vuelta (porque siguen pendientes de verdad) las escondería por hasta 15 s.
                    delServidorIds.forEach(bumpsRecientes::remove)
                    val sinRed = esSinRed(e)
                    if (sinRed) _sinConexion.value = true
                    val delServidorQuitadas = quitadas.filter { it.id in delServidorIds }
                    // D10: sin red, las que tienen folio van como marca BUMP; las que no (Uber, filas viejas) regresan.
                    val marcables = if (sinRed) delServidorQuitadas.filter { it.sourceKey != null } else emptyList()
                    marcables.forEach { marcarListaSinServidor(it, ahora) }
                    val regresan = (delServidorQuitadas - marcables.toSet()).filter { q -> _comandas.value.none { it.id == q.id } }
                    _comandas.value = (_comandas.value + regresan).sortedBy { it.createdAt }
                    if (regresan.isNotEmpty() || !sinRed) sumarAviso(avisoDeFallo(e, AccionDeCocina.MARCAR_TODAS))
                }
        }
    }

    /**
     * D17 (rediseño tras Codex r19, una sola regla y sin filtros en la tablet): la hoja enseña lo que el SERVIDOR contestó a la
     * ÚLTIMA lectura de la hoja abierta. Abrir y cada «Deshacer» confirmado vuelven a leer (la lista vieja se quita y dice
     * «Leyendo…»); toda respuesta de una lectura anterior, de una hoja cerrada o de otra estación se descarta.
     */
    fun abrirRecientes() {
        if (_deshaciendo.value) return
        val tablero = _vista.value as? VistaDeCocina.Tablero ?: return
        aperturaDeRecientes++
        estacionDeLaHoja = tablero.estacion.id
        _recientesAbierta.value = true
        _avisoDeRecientes.value = emptyMap()
        leerHoja()
    }

    private fun leerHoja() {
        val estacionId = estacionDeLaHoja ?: return
        val lectura = ++lecturaDeRecientes
        _recientes.value = emptyList()
        _recientesNoLeidas.value = null
        _recientesLeyendo.value = true
        viewModelScope.launch {
            val leidas = kdsRepository.fetchRecientes(estacionId)
            if (!lecturaVigente(lectura, estacionId)) return@launch
            _recientesLeyendo.value = false
            leidas
                .onSuccess {
                    _recientes.value = it
                    _recientesNoLeidas.value = null
                }
                .onFailure { e ->
                    // I2: la UI no puede mentir — la hoja dice que no se pudo leer, nunca «nada se marcó como listo».
                    _recientesNoLeidas.value = avisoDeFallo(e, AccionDeCocina.RECIENTES)
                }
        }
    }

    /** Cerrar la hoja (o perder su estación) la invalida: nada de ella se pinta después. */
    fun cerrarRecientes() {
        aperturaDeRecientes++
        lecturaDeRecientes++
        _recientes.value = emptyList()
        estacionDeLaHoja = null
        _recientesAbierta.value = false
        _recientesLeyendo.value = false
        _avisoDeRecientes.value = emptyMap()
    }

    /** «Deshacer»: sin optimismo — la comanda sigue en Recientes hasta que el servidor la regresa. Uno a la vez. */
    fun deshacer(id: String) {
        if (_deshaciendo.value) return
        val reciente = _recientes.value.firstOrNull { it.id == id }
        val folio = reciente?.sourceKey
        // D17: con tiempos, el SERVIDOR sólo la regresa si sigue siendo la que se vio terminada (su hora de terminada).
        val terminadaEn = reciente?.takeIf { it.preparationVersion == 1 }?.completedAt
        val estacion = estacionDeLaHoja
        val apertura = aperturaDeRecientes
        _deshaciendo.value = true
        _avisoDeRecientes.value = _avisoDeRecientes.value - id
        viewModelScope.launch {
            val resultado = kdsRepository.recall(id, terminadaEn)
            resultado
                .onSuccess {
                    // Ronda 4: LISTO + Deshacer inmediato (antes de que un sondeo confirme el bump) no puede
                    // quedar tapado por el blindaje de M4 — el servidor SÍ va a volver a mandar esta comanda.
                    bumpsRecientes.remove(id)
                    // Ronda 1 (Task 8): lo mismo con la marca LISTO sin red de este folio, que la escondería 12 h. En
                    // memoria al instante (se ve ya) y en el disco (sobrevive a cerrar la pantalla).
                    if (folio != null) {
                        terminadasEnLinea -= folio
                        locales = locales.map { if (it.sourceKey == folio) it.copy(listaEnMillis = null) else it }
                        ticketsLocales.quitarLista(folio)
                    }
                    // La comanda regresó: se cierra la hoja (como Toast) y se ve en el tablero.
                    if (apertura == aperturaDeRecientes) cerrarRecientes()
                    refrescarTablero()
                }
                .onFailure { e ->
                    val enSuEstacion = estacion != null && (_vista.value as? VistaDeCocina.Tablero)?.estacion?.id == estacion
                    // Codex r21 #7: el «sin red» de un intento de otra estación no pinta el banner de ésta.
                    if (esSinRed(e) && enSuEstacion) _sinConexion.value = true
                    val aviso = avisoDeFallo(e, AccionDeCocina.DESHACER)
                    // El porqué va debajo de SU comanda si su hoja sigue abierta (cada comanda conserva el suyo) y, en la misma
                    // estación, también en la barra del tablero: cerrar la hoja (aunque sea a media animación) no lo pierde.
                    if (apertura == aperturaDeRecientes && estacionDeLaHoja != null) _avisoDeRecientes.value = _avisoDeRecientes.value + (id to aviso)
                    if (enSuEstacion) sumarAviso(aviso.copy(deDeshacer = true))
                }
            // Codex r21 #1: los botones vuelven hasta que terminó TODO lo del resultado (también lo guardado en el aparato).
            _deshaciendo.value = false
        }
    }

    // MARK: - Prender / apagar la pantalla desde la tablet (la pantalla confirma antes; abrir NUNCA la prende)

    fun cambiarPantalla(prender: Boolean) {
        val estacion = when (val v = _vista.value) {
            is VistaDeCocina.Tablero -> v.estacion
            is VistaDeCocina.SinPantalla -> v.estacion
            is VistaDeCocina.ElegirEstacion -> return
        }
        if (_cambiandoPantalla.value) return
        _cambiandoPantalla.value = true
        viewModelScope.launch {
            kdsRepository.setKitchenDisplay(estacion.id, prender)
                .onSuccess {
                    _exito.value = if (prender) TextosDeCocina.prendida(estacion.name) else TextosDeCocina.apagada(estacion.name)
                    refrescar()
                }
                .onFailure { e -> sumarAviso(avisoDeFallo(e, AccionDeCocina.PANTALLA, planDeCocina)) }
            _cambiandoPantalla.value = false
        }
    }

    // MARK: - Ajustes del aparato

    fun toggleSound() = guardarAjustes(_settings.value.copy(soundEnabled = !_settings.value.soundEnabled))

    fun toggleLargeFont() = guardarAjustes(_settings.value.copy(largeFontEnabled = !_settings.value.largeFontEnabled))

    private fun guardarAjustes(ajustes: KDSSettings) {
        _settings.value = ajustes
        prefs.sonido = ajustes.soundEnabled
        prefs.letraGrande = ajustes.largeFontEnabled
    }

    // MARK: - Delivery, impresión de lo que llegó solo y «me saturé»

    /**
     * "Sí lo preparo." Sólo aparece en canales configurados en MANUAL, donde el sistema NO
     * acepta solo y el plazo del proveedor (~11.5 min en Uber) ya está corriendo.
     *
     * 🔴 NO se pinta como aceptado antes de que el proveedor conteste. Con el estado del
     * pedido no aplica el optimismo que sí usa `listo`: ahí un error sólo desordena
     * un tablero, aquí haría creer a la cocina que el pedido está confirmado y que puede
     * ponerse a cocinar. Si el plazo venció, ese platillo ya no lo va a recoger nadie.
     */
    fun acceptDeliveryOrder(kdsId: String) {
        val comanda = _comandas.value.firstOrNull { it.id == kdsId } ?: return
        val orderId = comanda.orderId ?: return

        viewModelScope.launch {
            kdsRepository.acceptDeliveryOrder(orderId)
                .onSuccess {
                    // Se relee del servidor en vez de asumir: es el server quien sabe si el
                    // proveedor de verdad lo tomó.
                    refrescarTablero()
                }
                .onFailure { e ->
                    // El mensaje viene del servidor y está escrito para leerse en la cocina
                    // (por ejemplo: el plazo venció y no sirve reintentar).
                    sumarAviso(AvisoDeCocina("#${comanda.orderNumber}. ${e.message ?: "No se pudo aceptar el pedido"}", esError = true))
                }
        }
    }

    /**
     * "No puedo prepararlo." El SERVIDOR lo rechaza si nadie lo había aceptado; si otra persona ya lo aceptó a mano, lo dice y no lo
     * cancela: para eso está «Cancelar pedido».
     */
    fun denyDeliveryOrder(kdsId: String, reason: String = "OUT_OF_ITEMS") {
        val comanda = _comandas.value.firstOrNull { it.id == kdsId } ?: return
        val orderId = comanda.orderId ?: return

        viewModelScope.launch {
            kdsRepository.denyDeliveryOrder(orderId, reason)
                .onSuccess { refrescarTablero() }
                .onFailure { e -> sumarAviso(AvisoDeCocina("#${comanda.orderNumber}. ${e.message ?: "No se pudo rechazar el pedido"}", esError = true)) }
        }
    }

    fun verRepartidor(comanda: KDSOrder) {
        preguntaPorElRepartidor?.cancel()
        _repartidor.value = comanda to EstadoRepartidor.Preguntando
        preguntaPorElRepartidor = viewModelScope.launch { _repartidor.value = comanda to kdsRepository.repartidor(comanda.id) }
    }

    fun cerrarRepartidor() {
        preguntaPorElRepartidor?.cancel()
        _repartidor.value = null
    }

    private val _avisando = MutableStateFlow<Set<String>>(emptySet())
    /** Lo que va en camino a la app de reparto desde este aparato: el renglón de «No tengo este producto» o la comanda de «Cancelar pedido». */
    val avisando: StateFlow<Set<String>> = _avisando.asStateFlow()

    /** Lo que acaba de contestar el SERVIDOR se ve aunque la relectura falle, y ninguna lectura que salió antes lo deshace. `null` = salió. */
    private fun enElTablero(cual: (KDSOrder) -> Boolean, cambio: (KDSOrder) -> KDSOrder?) {
        val nuevo = Confirmado(lecturas, cual, cambio)
        confirmados += nuevo
        if (delServidor.none(cual)) return // cambiaron de estación, o una lectura más nueva ya no la trae
        delServidor = nuevo.ponerEn(delServidor)
        publicar(desdeServidor = false)
    }

    /** Sólo ESE renglón: la respuesta de uno puede llegar después que la de otro. Lo ya quitado no regresa. */
    private fun enSuRenglon(kdsId: String, itemId: String, cambio: (KDSOrderItem) -> KDSOrderItem) = enElTablero({ it.id == kdsId }) { c ->
        c.copy(items = c.items.map { if (it.id == itemId && it.removedAt == null) cambio(it) else it })
    }

    /**
     * «No tengo este producto». Sin optimismo y sin cola: la app de reparto tiene que enterarse ahora, y sólo el SERVIDOR sabe si lo quitó.
     * Doble toque en este aparato = un aviso; el de otro aparato lo resuelve el SERVIDOR.
     */
    fun noTengo(kdsId: String, itemId: String, intentoVisto: Int? = null) {
        val comanda = _comandas.value.firstOrNull { it.id == kdsId } ?: return comandaDelDialogoSeFue()
        val item = comanda.items.firstOrNull { it.id == itemId } ?: return comandaDelDialogoSeFue()
        val app = TextosDeReparto.app(comanda)
        if (itemId in _avisando.value) return
        if (_sinConexion.value) {
            sumarAviso(AvisoDeCocina(TextosDeReparto.sinConexion(app), esError = false))
            return
        }
        _avisando.value += itemId
        // La franja se queda hasta «Entendido», y para entonces puede haber otras comandas: dice de cuál habla.
        val cual = "#${comanda.orderNumber} · ${TextosDeReparto.renglon(item)}. "
        viewModelScope.launch {
            val r = kdsRepository.noTengo(kdsId, itemId, intentoVisto)
            when (r) {
                is RetiroRespuesta.Retirado -> {
                    enSuRenglon(kdsId, itemId) { r.item }
                    _exito.value = TextosDeReparto.retirado(app)
                }
                is RetiroRespuesta.EnCurso -> enSuRenglon(kdsId, itemId) { it.copy(
                    canReportOutOfStock = false, lineActionState = r.estado, lineActionAttempts = r.intentos, canRetryAt = r.canRetryAt) }
                is RetiroRespuesta.Rechazado -> sumarAviso(AvisoDeCocina(cual + r.mensaje, esError = true))
                is RetiroRespuesta.NoAceptado -> sumarAviso(AvisoDeCocina(
                    cual + if (r.yaEstabaListo) TextosDeReparto.yaEstabaListo(app) else TextosDeReparto.noAceptadoAviso(app), esError = true))
                RetiroRespuesta.NoSalio -> sumarAviso(AvisoDeCocina(TextosDeReparto.sinConexion(app), esError = false))
                RetiroRespuesta.Incierto -> {
                    // Hasta que una lectura diga cómo quedó, está en duda: «Listo» lo advierte y no se vuelve a ofrecer.
                    enSuRenglon(kdsId, itemId) { it.copy(canReportOutOfStock = false, lineActionState = "UNCERTAIN", canRetryAt = null) }
                    sumarAviso(AvisoDeCocina(cual + TextosDeReparto.INCIERTO, esError = false))
                }
            }
            when (r) {
                RetiroRespuesta.NoSalio -> _avisando.value -= itemId // nada cambió, y una lectura buena se llevaría el aviso antes de que lo lean
                RetiroRespuesta.Incierto -> soltarYReleer(itemId)
                else -> releerYSoltar(itemId)
            }
        }
    }

    /** Si no, el botón reaparecería un instante antes de saberse cómo quedó. */
    private suspend fun releerYSoltar(id: String) { refrescarTablero(); _avisando.value -= id }

    /**
     * Sin respuesta: con el SERVIDOR mudo la relectura también tarda, y no se queda «Avisándole…». 🔴 Se suelta UNA vez: mientras relee se puede
     * volver a pedir, y soltar otra vez al terminar le quitaría la protección a ese intento.
     */
    private suspend fun soltarYReleer(id: String) { _avisando.value -= id; refrescarTablero() }

    /**
     * «Cancelar pedido» de uno ya aceptado, con su [motivo]. Sin optimismo y sin cola, como [noTengo]. La venta y el inventario los mueve
     * el SERVIDOR; un segundo toque, o el de otra tablet, lo resuelve él (contesta que ya estaba o que espere).
     */
    fun cancelarPedido(kdsId: String, motivo: String) {
        val comanda = _comandas.value.firstOrNull { it.id == kdsId } ?: return comandaDelDialogoSeFue()
        val orderId = comanda.orderId ?: return comandaDelDialogoSeFue()
        if (kdsId in _avisando.value) return
        if (_sinConexion.value) {
            sumarAviso(AvisoDeCocina(TextosDeReparto.sinConexion(TextosDeReparto.app(comanda)), esError = false))
            return
        }
        _avisando.value += kdsId
        viewModelScope.launch {
            val fallo = kdsRepository.denyDeliveryOrder(orderId, motivo, cancelarAceptado = true).exceptionOrNull()
            if (fallo == null) {
                enElTablero({ it.orderId == orderId }) { null }
                _exito.value = TextosDeReparto.cancelado(comanda)
            } else {
                sumarAviso(AvisoDeCocina("#${comanda.orderNumber}. ${fallo.message}", esError = fallo is KdsHttpException))
            }
            if (fallo == null || fallo is KdsHttpException) releerYSoltar(kdsId) else soltarYReleer(kdsId)
        }
    }

    /** Una lectura de canales que salió antes que la última pintada ya no se pinta: volvía a enseñar lo de antes de «Me saturé». */
    private var lecturasDeCanales = 0
    private var canalesPintados = 0
    private suspend fun fetchCanalesReparto() {
        val numero = ++lecturasDeCanales
        kdsRepository.fetchDeliveryChannels()
            .onSuccess { if (numero > canalesPintados) { canalesPintados = numero; _canalesReparto.value = it.filter { canal -> canal.conectado } } }
            // Un fallo aquí NO se le grita a la cocina: se queda lo que ya se veía y el tablero
            // sigue funcionando. Perder el botón de pausa no puede tapar los pedidos.
            .onFailure { Log.d(TAG, "No se pudieron leer los canales de reparto: ${it.message}") }
    }

    /**
     * "Me saturé": frena los pedidos de reparto un rato.
     *
     * Sin optimismo, por la misma razón que aceptar un pedido: pintar "pausado" antes de que
     * el marketplace lo confirme haría creer a la cocina que ya no van a entrar pedidos
     * mientras siguen entrando. Se relee del servidor, que es quien sabe.
     */
    fun pausarReparto(canal: CanalReparto, minutos: Int) = conElCanal(canal) { kdsRepository.snoozeDelivery(canal.id, minutos) }

    /** "Ya nos pusimos al día." */
    fun reanudarReparto(canal: CanalReparto) = conElCanal(canal) { kdsRepository.reanudarDelivery(canal.id) }

    private fun conElCanal(canal: CanalReparto, accion: suspend () -> Result<Unit>) {
        val app = nombreDeProveedor(canal.proveedor)
        viewModelScope.launch {
            accion().onFailure { e -> sumarAviso(AvisoDeCocina(TextosDeReparto.frenoFallido(app, e), esError = true)) }
            // También si falló: sin respuesta, sólo esta lectura dice cómo quedó.
            fetchCanalesReparto()
        }
    }

    // MARK: - Sound

    private fun playNotificationSound() {
        if (!_settings.value.soundEnabled) return
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(appContext, uri)
            ringtone?.play()
        } catch (e: Exception) {
            Log.e(TAG, "Error reproduciendo sonido: ${e.message}")
        }
    }
}

/**
 * ¿La comanda SALIÓ de verdad? Decide si el KDS confirma la impresión o suelta el pedido.
 *
 * 🔴 PURA a propósito: es la única forma de probar esta decisión sin montar el ViewModel entero
 * con sus doce dependencias — y quedarse sin probarla fue justo lo que dejó vivo el defecto.
 *
 * Antes era `runCatching { dispatch(...) }.isSuccess`, que sólo dice «no lanzó excepción». Y
 * `dispatch` NUNCA lanza ante un fallo de impresora: devuelve el estado. Así que el KDS mandaba
 * `confirm-print` sobre una comanda que no había salido, y ese confirm **impide que otra tablet
 * la recoja**: el pedido se pierde con su reclamación consumida — peor que no haber impreso,
 * porque además cierra la puerta de la recuperación (P1 #11 de la auditoría de Codex, 2026-09-07).
 *
 * `null` significa que se atrapó una excepción o que no había nada que imprimir; en el KDS las
 * líneas nunca vienen vacías, así que un `null` aquí es un fallo. Se suelta, que es el lado
 * seguro: otro aparato lo intenta.
 */
internal fun laComandaSalio(estado: EstadoDeComanda?): Boolean = estado is EstadoDeComanda.Salio
