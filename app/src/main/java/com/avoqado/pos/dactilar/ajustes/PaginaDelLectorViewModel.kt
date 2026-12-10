package com.avoqado.pos.dactilar.ajustes

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.core.data.network.PermissionOverrideRepository
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenDactilar
import com.avoqado.pos.dactilar.AltaEmpezada
import com.avoqado.pos.dactilar.ComparadorDeHuellas
import com.avoqado.pos.dactilar.DactilarRepository
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.EscuchaDelDedo
import com.avoqado.pos.dactilar.EstadoDeLaCaja
import com.avoqado.pos.dactilar.EstadoDeLaLista
import com.avoqado.pos.dactilar.EstadoDelLector
import com.avoqado.pos.dactilar.HuellaDeLaSucursal
import com.avoqado.pos.dactilar.HuellasDeLaSucursal
import com.avoqado.pos.dactilar.Identificacion
import com.avoqado.pos.dactilar.LectorDeHuellas
import com.avoqado.pos.dactilar.LlavesDactilares
import com.avoqado.pos.dactilar.ParametrosDactilares
import com.avoqado.pos.dactilar.PermisoDeHuella
import com.avoqado.pos.dactilar.PersonaParaRegistrar
import com.avoqado.pos.dactilar.QuienEntro
import com.avoqado.pos.dactilar.RegistroDeTomas
import com.avoqado.pos.dactilar.RespuestaDactilar
import com.avoqado.pos.dactilar.SincronizadorDeHuellas
import com.avoqado.pos.dactilar.huellaDelPin
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Base64
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext

/** Los textos de «Lector de huellas», en un solo lugar: los usan la página, su ViewModel y el buscador de Ajustes (hz:45c542ef:D1). */
object TextosDelLector {
    const val CONECTADO = "Conectado"
    const val NO_VEO_EL_LECTOR = "No veo el lector"
    const val FALTA_EL_CONTROLADOR = "Falta el controlador del lector"
    const val ELIGE_EL_LECTOR = "Elige el lector"
    const val RUTA_CAMBIANTE = "Este lector cambia de nombre si lo desconectas: al volver a conectarlo, elígelo otra vez."
    const val SIN_ACTIVAR = "Esta caja todavía no usa huellas"
    const val ACTIVAR = "Activar en esta caja"
    const val CON_HUELLA = "Con huella en esta sucursal"
    const val NADIE_CON_HUELLA = "Nadie tiene huella todavía en esta sucursal."
    const val REGISTRAR = "Registrar huella"
    const val QUITAR = "Quitar"
    const val HUELLA_QUITADA = "Huella quitada"
    const val YA_HABIA_CAMBIADO = "La huella ya había cambiado."
    const val NO_SE_GUARDA_EN_LA_COMPUTADORA = "No pude guardar las huellas en esta computadora. Mientras, entren con su PIN."
    const val SIN_INTERNET = "Sin conexión: para registrar o quitar huellas se necesita internet. Mientras, entren con su PIN."
    const val BUSCAR = "Buscar persona"
    const val VER_MAS = "Ver más"
    const val YA_TIENE_HUELLA = "Ya tiene huella"
    const val TU_OTRO_GERENTE = "Tú · otro gerente autoriza"
    const val ACEPTAR = "Aceptar"
    const val CANCELAR = "Cancelar"
    const val NO_PUDE_REGISTRAR = "No pude registrar tu huella: pon el dedo plano, centrado y siempre igual"
    const val SE_PARECE = "Este dedo se parece a otra huella registrada. Usa otro dedo."
    const val GUARDANDO = "Guardando…"
    const val SIN_RED_AL_GUARDAR = "No se pudo guardar: revisa el internet."
    const val REINTENTAR = "Reintentar"
    const val ENTENDIDO = "Entendido"
    const val AUTORIZACION_VENCIDA = "La autorización venció. Pide otra vez que autorice un gerente."
    const val NO_SE_PUDO_GUARDAR = "No se pudo guardar. Intenta otra vez."
    const val SE_VENCIO = "Se venció el registro. Empieza otra vez."
    /** El negocio tiene apagada la autorización con código (`OVERRIDE_DISABLED`): nadie puede autorizar desde esta ventana (prueba final 10-dic). */
    const val AUTORIZACION_APAGADA_TU =
        "Este negocio no usa la autorización de un encargado. Pide a otro gerente que entre con su usuario («Cambiar usuario») y registre tu huella."
    const val AUTORIZACION_APAGADA =
        "Este negocio no usa la autorización de un encargado. Pide a un gerente que entre con su usuario («Cambiar usuario») y lo haga aquí."

    fun pila(nombre: String) = nombre.trim().substringBefore(' ')
    fun escribeTuPin(nombre: String) = "${pila(nombre)}, escribe tu PIN para aceptar"
    fun ponTuDedo(n: Int) = "Pon tu dedo índice ($n de ${ParametrosDactilares.TOMAS})"
    fun yaRegistrado(nombre: String) = "Este dedo ya está registrado como ${pila(nombre)}."
    /** Sin [enTodasLasCajas] (la lista que sigue al guardar no llegó a tiempo), no se puede afirmar que ya sirve en todas (W4'). */
    fun guardada(nombre: String, enTodasLasCajas: Boolean = true) =
        "Huella guardada, ${pila(nombre)}." + if (enTodasLasCajas) " Ya sirve en todas las cajas activadas de la sucursal." else ""
    fun cambioMientrasTanto(nombre: String) = "La huella de ${pila(nombre)} cambió mientras tanto."
    fun quitarLaHuellaDe(nombre: String) = "¿Quitar la huella de ${pila(nombre)}?"

    /** La línea gris bajo el nombre al elegir persona: su rol, si ya tiene huella y si es quien tiene la sesión. */
    fun detalle(rol: String, tieneHuella: Boolean, esTu: Boolean) =
        listOfNotNull(rol.takeIf { it.isNotBlank() }, YA_TIENE_HUELLA.takeIf { tieneHuella }, TU_OTRO_GERENTE.takeIf { esTu })
            .joinToString(" · ")
    const val EN_TODAS_LAS_CAJAS = "En todas las cajas tendrá que entrar con su PIN."

    /** Si [aviso] se pinta con el color de error. Sin internet es un estado normal, no un error (todo-funciona-sin-red.md). */
    fun esUnError(aviso: String) = aviso != SIN_INTERNET

    /** Lo que el buscador de Ajustes encuentra (sin los que llevan un nombre). */
    val fijos = listOf(
        CONECTADO, NO_VEO_EL_LECTOR, FALTA_EL_CONTROLADOR, ELIGE_EL_LECTOR, RUTA_CAMBIANTE, SIN_ACTIVAR, ACTIVAR, CON_HUELLA,
        NADIE_CON_HUELLA, REGISTRAR, QUITAR, HUELLA_QUITADA, YA_HABIA_CAMBIADO, NO_SE_GUARDA_EN_LA_COMPUTADORA, SIN_INTERNET, BUSCAR,
        VER_MAS, YA_TIENE_HUELLA, TU_OTRO_GERENTE, ACEPTAR, CANCELAR, NO_PUDE_REGISTRAR, SE_PARECE, GUARDANDO, SIN_RED_AL_GUARDAR, REINTENTAR,
        ENTENDIDO, AUTORIZACION_VENCIDA, NO_SE_PUDO_GUARDAR, SE_VENCIO, EN_TODAS_LAS_CAJAS, AUTORIZACION_APAGADA_TU, AUTORIZACION_APAGADA,
    )
}

/** Un paso de la página «Lector de huellas»: lo que se ve en su cuerpo. */
sealed interface PasoDelLector {
    /** La caja no está activada (o el SERVIDOR no tiene huellas por ahora): [TextosDelLector.ACTIVAR]. */
    data object SinActivar : PasoDelLector

    data class Lista(val conHuella: List<HuellaDeLaSucursal>) : PasoDelLector

    data class EligiendoPersona(
        val personas: List<PersonaParaRegistrar>,
        val buscar: String,
        val pagina: Int,
        val hayMas: Boolean,
        /** El `staffVenueId` de quien tiene la sesión, si se sabe: a sí misma no se registra (la autoriza otro gerente). */
        val tu: String? = null,
    ) : PasoDelLector

    /** El aviso del SERVIDOR tal cual, y el PIN de [persona] para aceptarlo. */
    data class Permiso(val persona: PersonaParaRegistrar, val texto: String, val aviso: String? = null) : PasoDelLector
    data object Empezando : PasoDelLector
    data class Tomas(
        val persona: PersonaParaRegistrar,
        val llevas: Int,
        val total: Int = ParametrosDactilares.TOMAS,
        val aviso: String? = null,
        /** Tomas que no coincidieron en esta vuelta: la huella tiembla con cada una (T4, 9-dic), aunque el aviso sea el mismo. */
        val fallos: Int = 0,
    ) : PasoDelLector

    data object Guardando : PasoDelLector

    /** «Huella guardada, {nombre}…»; [enTodasLasCajas]: la lista del SERVIDOR ya la trae. */
    data class Listo(val nombre: String, val enTodasLasCajas: Boolean = true) : PasoDelLector
    data class Error(val texto: String, val puedeReintentar: Boolean) : PasoDelLector
}

data class EstadoDeLaPaginaDelLector(
    val paso: PasoDelLector = PasoDelLector.SinActivar,
    val lector: EstadoDelLector = EstadoDelLector.SinLector,
    val lectores: List<String> = emptyList(),
    val rutaElegida: String? = null,
    /** La lista de la sucursal no quedó en esta computadora: [TextosDelLector.NO_SE_GUARDA_EN_LA_COMPUTADORA]. */
    val listaSinGuardar: Boolean = false,
    /** Un renglón para la lista, la caja sin activar y el elegir persona (sin internet, un rechazo). */
    val aviso: String? = null,
    val ocupado: Boolean = false,
    /** El teclado del gerente, abierto. */
    val autorizacion: ManagerOverrideCoordinator.Prompt? = null,
    val porQuitar: HuellaDeLaSucursal? = null,
    val quitada: Boolean = false,
) {
    /** Hay que elegir: más de un lector, o el elegido ya no está y hay otro conectado. */
    val eligeLector: Boolean
        get() = lectores.size > 1 || (rutaElegida != null && rutaElegida !in lectores && lectores.isNotEmpty())

    /** El lector elegido (o el único de la lista) tiene una ruta de respaldo, que cambia al reconectarlo. */
    val rutaCambiante: Boolean
        get() = eligeLector && listOfNotNull(rutaElegida, lectores.singleOrNull()).any { RUTA_DE_RESPALDO.matches(it) }

    private companion object {
        /** `bus-d<dirección>`: libusb no supo los puertos (ver `TransporteUsb.ruta` en WINDOWS). */
        val RUTA_DE_RESPALDO = Regex("""\d+-d\d+""")
    }
}

/**
 * «Lector de huellas» en Ajustes (hz:45c542ef:D1): el lector de esta computadora, activar la caja, registrar y quitar huellas.
 *
 * - Registrar, quitar y activar son EN LÍNEA a propósito: sin internet no empiezan (y un fallo de red en la primera petición da el
 *   mismo aviso). Nada se encola.
 * - El PIN de la persona y sus plantillas viven SÓLO aquí, en memoria, y se borran en toda salida ([olvidarLaAlta]): al terminar,
 *   al fallar sin reintento, al cancelar, al salir de la página o si el candado la tapa. El PIN sólo viaja a «empezar»; la cajita de
 *   PINs no se toca (la llena la «Primera vez», r3 #13).
 * - Mientras se toman las muestras nadie más escucha el lector ([EscuchaDelDedo.conElLector]).
 * - Lo que se compara y la versión que se manda salen de la misma lista; tras guardar, la lista se le pide al SERVIDOR (la página no
 *   agrega a nadie por su cuenta) y «Huella guardada» sólo si la trae con esa revisión (o si no se pudo bajar).
 */
@HiltViewModel
class PaginaDelLectorViewModel internal constructor(
    private val repo: DactilarRepository,
    private val sinc: SincronizadorDeHuellas,
    private val huellas: HuellasDeLaSucursal,
    private val lector: LectorDeHuellas,
    private val comparador: ComparadorDeHuellas,
    private val escucha: EscuchaDelDedo,
    private val almacen: AlmacenDactilar,
    private val conectividad: ConnectivityMonitor,
    private val autorizaciones: PermissionOverrideRepository,
    private val roleManager: RoleManager,
    private val secureStorage: SecureStorage,
    private val dedoAPin: DedoAPin,
    /** Sacar plantillas, compararlas y leer el USB: nunca en el hilo de la pantalla. */
    private val trabajo: CoroutineContext,
) : ViewModel() {
    @Inject
    constructor(
        repo: DactilarRepository,
        sinc: SincronizadorDeHuellas,
        huellas: HuellasDeLaSucursal,
        lector: LectorDeHuellas,
        comparador: ComparadorDeHuellas,
        escucha: EscuchaDelDedo,
        almacen: AlmacenDactilar,
        conectividad: ConnectivityMonitor,
        autorizaciones: PermissionOverrideRepository,
        roleManager: RoleManager,
        secureStorage: SecureStorage,
        dedoAPin: DedoAPin,
    ) : this(
        repo, sinc, huellas, lector, comparador, escucha, almacen, conectividad, autorizaciones, roleManager, secureStorage, dedoAPin,
        Dispatchers.IO,
    )

    private val _estado = MutableStateFlow(EstadoDeLaPaginaDelLector())
    val estado: StateFlow<EstadoDeLaPaginaDelLector> = _estado.asStateFlow()

    /** Todo lo de UNA alta, sólo en memoria. */
    private class Alta(val persona: PersonaParaRegistrar) {
        var permiso: PermisoDeHuella? = null
        var pin: String? = null
        var empezada: AltaEmpezada? = null
        var registro: RegistroDeTomas? = null
        val tomadas = mutableListOf<ByteArray>()   // toda plantilla que se sacó, para borrarlas al salir (sólo en el hilo de la pantalla)
        var lista: List<ByteArray>? = null          // las seis que se mandan
        var plantillas: List<String>? = null        // las mismas en base64, para «Reintentar» sin pedir el dedo
        var version = 0                              // la versión de la lista con que se compararon
        var vencida = false                          // la llave del SERVIDOR ya no vale ([contarElPlazo])
        var mandoGuardar: String? = null             // la revisión del «guardar» que salió: pudo quedar guardada aunque no llegara la respuesta
        var guardada = false                         // el SERVIDOR contestó que la guardó: sólo falta la lista
        var alVencer: String? = null                 // venció la llave con un «guardar» enviado: el texto si la lista no la trae
    }

    /** Lo que espera la autorización del gerente. */
    private sealed interface Pendiente {
        data object Empezar : Pendiente
        data object Activar : Pendiente
        data class Quitar(val huella: HuellaDeLaSucursal) : Pendiente
    }

    /** La sucursal con que se abrió la página (el teclado del gerente escucha el dedo en ella). */
    var venueId: String? = null
        private set
    private var alta: Alta? = null

    /**
     * El padre de todo lo de la alta en curso. Un `launch` que corre en seguida (el hilo de la pantalla ya es el de la página) puede
     * lanzar el siguiente paso antes de devolver su propio Job: guardar «el Job de ahora» en una variable dejaba huérfana la toma.
     * Cancelar al padre los alcanza a todos.
     */
    private var trabajosDeLaAlta = SupervisorJob()
    private var vigilancia: Job? = null
    private var busqueda: Job? = null

    /** «Activar» o «Quitar» en vuelo: salir de la página no suelta el botón mientras tanto (Codex windows r1 #8). */
    private var accion: Job? = null

    /** La autorización del gerente: de un uso (vive 60 s); en el alta, un PIN equivocado no la gasta. */
    private var token: String? = null
    private var pendiente: Pendiente? = null

    /** El SERVIDOR dijo que la sesión no puede: se pide al gerente aunque la sesión diga que sí. */
    private var forzarAutorizacion = false
    /** La persona que el SERVIDOR dijo que es quien tiene la sesión (`HUELLA_TU_MISMO`): el texto «registre tu huella» es sólo para ella (Codex r6 #1). */
    private var tuMismo: String? = null
    private var prompts = 0L

    // MARK: - Abrir y salir

    /** Al entrar a la página (o al destaparse el candado encima de ella). */
    fun abrir() {
        olvidarLaAlta()
        val v = secureStorage.venueId
        venueId = v
        forzarAutorizacion = false   // lo que dijo el SERVIDOR la vez pasada se vuelve a preguntar
        tuMismo = null
        _estado.update { it.copy(paso = base(), aviso = null, quitada = false) }
        vigilancia?.cancel()
        vigilancia = viewModelScope.launch {
            launch {
                lector.estado.collectLatest { e ->
                    // También sin que el lector cambie de estado: conectar otro con la página abierta pide elegir (Codex windows r1 #10).
                    while (true) {
                        val (lectores, ruta) = withContext(trabajo) { lector.lectores() to almacen.leer(LlavesDactilares.LECTOR_RUTA) }
                        _estado.update { it.copy(lector = e, lectores = lectores, rutaElegida = ruta) }
                        delay(VOLVER_A_MIRAR_LOS_LECTORES_MS)
                    }
                }
            }
            launch {
                combine(repo.caja, huellas.cambios, huellas.estado) { _, _, lista -> lista }.collect { lista ->
                    val enReposo = base()
                    _estado.update {
                        val quieta = it.paso is PasoDelLector.Lista || it.paso is PasoDelLector.SinActivar
                        it.copy(paso = if (quieta) enReposo else it.paso, listaSinGuardar = lista == EstadoDeLaLista.NoSePudoGuardar)
                    }
                }
            }
            // El almacén es DPAPI en WINDOWS: fuera del hilo de pantalla. Lo que cambie en la caja llega por `repo.caja`, arriba.
            if (v != null && withContext(trabajo) { repo.revisarCaja(v); repo.estaActivada(v) }) sinc.pedirAhora(v)
        }
    }

    /** Al salir de la página, o si el candado la tapa: la alta a medias se abandona y se borra de la memoria. */
    fun salir() {
        vigilancia?.cancel()
        vigilancia = null
        busqueda?.cancel()
        olvidarLaAlta()
        pendiente = null
        val enVuelo = accion?.isActive == true
        _estado.update { it.copy(paso = base(), aviso = null, ocupado = enVuelo, autorizacion = null, porQuitar = null) }
    }

    /**
     * «←», Atrás o Esc a media alta: vuelve a la lista (borrando la alta). false si ya estaba en la lista. En «Empezando» y «Guardando»
     * no hace nada: lo que ya va al SERVIDOR no se corta a medias (se vería como no guardado aunque se guardó).
     */
    fun regresar(): Boolean {
        val p = _estado.value.paso
        if (p is PasoDelLector.Lista || p is PasoDelLector.SinActivar) return false
        if (p == PasoDelLector.Empezando || p == PasoDelLector.Guardando) return true
        cancelarAlta()
        return true
    }

    // MARK: - El lector

    /** Las escrituras de `lector:ruta` van de una en una y cada una guarda la elección MÁS NUEVA (Codex windows r2 #7). */
    private val guardarLaRuta = Mutex()

    @Volatile
    private var rutaPorGuardar: String? = null

    /**
     * Dos toques seguidos: gana el último, aunque la primera escritura tarde (DPAPI en WINDOWS, fuera del hilo de pantalla). La escritura
     * no se cancela al cerrar la página: si el GERENTE sale de Ajustes en seguida, el último toque se guarda igual (re-revisión C6).
     */
    fun elegirLector(ruta: String) {
        _estado.update { it.copy(rutaElegida = ruta) }
        rutaPorGuardar = ruta
        viewModelScope.launch(trabajo + NonCancellable) {
            guardarLaRuta.withLock { rutaPorGuardar?.let { almacen.escribir(LlavesDactilares.LECTOR_RUTA, it) } }
        }
    }

    // MARK: - Activar

    fun activar() {
        if (_estado.value.ocupado || venueId == null) return
        if (!enLinea()) return
        if (necesitaAutorizacion()) {
            pedirAutorizacion(Pendiente.Activar, TextosDelLector.ACTIVAR, "Activar el lector de huellas en esta caja")
        } else {
            activarYa()
        }
    }

    private fun activarYa() {
        val v = venueId ?: return
        val t = token.also { token = null }
        _estado.update { it.copy(ocupado = true, aviso = null) }
        accion = viewModelScope.launch {
            val r = repo.activarCaja(v, t)
            if (r is RespuestaDactilar.Bien) sinc.pedirAhora(v, forzar = true)
            val aviso = textoDe(r)
            _estado.update { it.copy(ocupado = false, aviso = aviso, paso = base()) }
        }
    }

    // MARK: - Quitar

    fun pedirQuitar(huella: HuellaDeLaSucursal) {
        if (_estado.value.ocupado || !enLinea()) return
        _estado.update { it.copy(porQuitar = huella) }
    }

    fun noQuitar() = _estado.update { it.copy(porQuitar = null) }

    fun confirmarQuitar() {
        val h = _estado.value.porQuitar ?: return
        _estado.update { it.copy(porQuitar = null) }
        if (necesitaAutorizacion()) {
            pedirAutorizacion(Pendiente.Quitar(h), "Quitar huella", "Quitar la huella de ${TextosDelLector.pila(h.nombre)}")
        } else {
            quitarYa(h)
        }
    }

    private fun quitarYa(h: HuellaDeLaSucursal) {
        val v = venueId ?: return
        val t = token.also { token = null }
        _estado.update { it.copy(ocupado = true, aviso = null) }
        accion = viewModelScope.launch {
            val r = repo.quitar(v, h.staffVenueId, h.revision, t)
            if (r is RespuestaDactilar.Bien) sinc.pedirAhora(v, forzar = true)
            val aviso = if (r is RespuestaDactilar.Bien) TextosDelLector.YA_HABIA_CAMBIADO.takeUnless { r.valor.quitada } else textoDe(r)
            _estado.update { it.copy(ocupado = false, aviso = aviso, quitada = r is RespuestaDactilar.Bien && r.valor.quitada) }
        }
    }

    fun quitadaVista() = _estado.update { it.copy(quitada = false) }

    // MARK: - Registrar: elegir a la persona

    fun registrar() {
        if (_estado.value.paso !is PasoDelLector.Lista || _estado.value.ocupado) return
        if (!enLinea()) return
        buscarPersonas("", pagina = 1, desde = emptyList(), esperar = false)
    }

    fun buscar(texto: String) {
        val p = _estado.value.paso as? PasoDelLector.EligiendoPersona ?: return
        _estado.update { it.copy(paso = p.copy(buscar = texto)) }
        buscarPersonas(texto, pagina = 1, desde = emptyList(), esperar = true)
    }

    fun verMas() {
        val p = _estado.value.paso as? PasoDelLector.EligiendoPersona ?: return
        if (_estado.value.ocupado || !p.hayMas) return
        buscarPersonas(p.buscar, p.pagina + 1, p.personas, esperar = false)
    }

    /** Una búsqueda a la vez: la nueva cancela la anterior. [esperar]: mientras se escribe, sólo sale la última. */
    private fun buscarPersonas(texto: String, pagina: Int, desde: List<PersonaParaRegistrar>, esperar: Boolean) {
        val v = venueId ?: return
        busqueda?.cancel()
        busqueda = viewModelScope.launch {
            if (esperar) delay(ESPERA_DE_LA_BUSQUEDA_MS)
            _estado.update { it.copy(ocupado = true, aviso = null) }
            try {
                val r = repo.personas(v, texto, pagina)
                val aviso = textoDe(r)
                _estado.update {
                    // Sólo si sigue eligiendo persona (o en la lista, la primera página de «Registrar huella»).
                    if (it.paso !is PasoDelLector.EligiendoPersona && it.paso !is PasoDelLector.Lista) return@update it
                    if (r !is RespuestaDactilar.Bien) return@update it.copy(aviso = aviso)
                    val personas = desde + r.valor.personas
                    it.copy(paso = PasoDelLector.EligiendoPersona(personas, texto, r.valor.pagina, personas.size < r.valor.total, tu = laSesion(v)))
                }
            } finally {
                _estado.update { it.copy(ocupado = false) }
            }
        }
    }

    /** La autorización del gerente se pide al «Aceptar», justo antes de «empezar» (donde se gasta), no aquí. */
    fun elegir(persona: PersonaParaRegistrar) {
        if (_estado.value.paso !is PasoDelLector.EligiendoPersona || _estado.value.ocupado) return
        busqueda?.cancel()   // una búsqueda que llegara después regresaría a la lista de personas
        olvidarLaAlta()
        alta = Alta(persona)
        cargarPermiso(aviso = null)
    }

    /** Baja el aviso que la persona va a aceptar y lo enseña tal cual. */
    private fun cargarPermiso(aviso: String?) {
        val v = venueId ?: return
        val a = alta ?: return
        _estado.update { it.copy(ocupado = true, aviso = null) }
        viewModelScope.launch(trabajosDeLaAlta) {
            val r = repo.permiso(v, a.persona.staffVenueId)
            if (alta !== a) return@launch
            if (r is RespuestaDactilar.Bien) {
                a.permiso = r.valor
                _estado.update { it.copy(ocupado = false, paso = PasoDelLector.Permiso(a.persona, r.valor.texto, aviso)) }
                return@launch
            }
            val texto = textoDe(r)
            _estado.update {
                val p = it.paso
                if (p is PasoDelLector.Permiso) it.copy(ocupado = false, paso = p.copy(aviso = texto))
                else it.copy(ocupado = false, aviso = texto)
            }
        }
    }

    // MARK: - Registrar: aceptar con el PIN y empezar

    /** La persona aceptó el aviso con su PIN: se empieza en seguida (ahí se gasta la autorización). */
    fun aceptar(pin: String) {
        val a = alta ?: return
        if (_estado.value.paso !is PasoDelLector.Permiso || _estado.value.ocupado || pin.length !in 4..10) return
        a.pin = pin
        if (necesitaAutorizacion() || a.persona.staffVenueId == laSesion(v())) {
            pedirAutorizacion(Pendiente.Empezar, TextosDelLector.REGISTRAR, registrarLaHuellaDe(a.persona))
        } else {
            empezar()
        }
    }

    private fun empezar() {
        val v = venueId ?: return
        val a = alta ?: return
        val pin = a.pin ?: return
        val permiso = a.permiso ?: return
        val enPantalla = _estado.value.paso as? PasoDelLector.Permiso ?: return
        _estado.update { it.copy(paso = PasoDelLector.Empezando) }
        a.vencida = false
        val plazo = contarElPlazo(a)   // desde que SALE «empezar», no desde la respuesta (Codex windows r2 #8)
        viewModelScope.launch(trabajosDeLaAlta) {
            val r = repo.empezarAlta(v, a.persona.staffVenueId, pin, permiso, token)
            a.pin = null   // sólo viaja a «empezar»
            if (alta !== a) return@launch
            if (r !is RespuestaDactilar.Bien) plazo.cancel()   // no hubo llave: el siguiente «Aceptar» cuenta su propio plazo
            when (r) {
                is RespuestaDactilar.Bien -> {
                    token = null   // se gastó
                    a.empezada = r.valor
                    tomar(a, aviso = null)   // si la respuesta tardó más que el plazo, ya no toma
                }
                // Un PIN equivocado no gasta la autorización: se queda para el siguiente intento.
                is RespuestaDactilar.Rechazo -> when (r.code) {
                    HUELLA_PIN_DE_LA_PERSONA -> _estado.update { it.copy(paso = enPantalla.copy(aviso = r.mensaje)) }
                    HUELLA_PERMISO_CAMBIO -> {   // el aviso cambió mientras lo leía: se baja otra vez y se enseña
                        _estado.update { it.copy(paso = enPantalla.copy(aviso = r.mensaje)) }
                        cargarPermiso(aviso = r.mensaje)
                    }
                    // Era la persona de la sesión (o autorizó ella misma): otro gerente autoriza, con el mismo PIN y sin salir.
                    HUELLA_TU_MISMO -> {
                        token = null   // `checkPermission` ya la gastó
                        forzarAutorizacion = true
                        tuMismo = a.persona.staffVenueId
                        a.pin = pin
                        _estado.update { it.copy(paso = enPantalla.copy(aviso = r.mensaje)) }
                        pedirAutorizacion(Pendiente.Empezar, TextosDelLector.REGISTRAR, registrarLaHuellaDe(a.persona))
                    }
                    else -> terminarConError(r.mensaje)
                }
                RespuestaDactilar.SinPermiso -> {
                    token = null
                    forzarAutorizacion = true
                    _estado.update { it.copy(paso = enPantalla.copy(aviso = TextosDelLector.AUTORIZACION_VENCIDA)) }
                }
                RespuestaDactilar.SinRed -> _estado.update { it.copy(paso = enPantalla.copy(aviso = TextosDelLector.SIN_INTERNET)) }
            }
        }
    }

    // MARK: - Registrar: las tomas

    /** Seis tomas del mismo dedo; sólo esta página escucha el lector mientras tanto. */
    private fun tomar(a: Alta, aviso: String?) {
        if (a.vencida) return vencio(a)
        a.tomadas.forEach { it.fill(0) }
        a.tomadas.clear()
        val registro = RegistroDeTomas(comparador).also { a.registro = it }
        _estado.update { it.copy(paso = PasoDelLector.Tomas(a.persona, llevas = 0, aviso = aviso)) }
        viewModelScope.launch(trabajosDeLaAlta) {
            val plantillas = escucha.conElLector {
                var lista: List<ByteArray>? = null
                while (lista == null) {
                    lector.estado.first { it == EstadoDelLector.Listo }
                    val imagen = lector.capturar(ESPERA_DE_UNA_TOMA_MS) ?: continue
                    val p = enTrabajo { comparador.plantilla(imagen) }
                    imagen.pixeles.fill(0)
                    if (p != null) a.tomadas += p
                    // Una plantilla que no se reconoce ni a sí misma nunca reconocería a nadie (Codex r2 #7): no entra, pero cuenta para
                    // el tope de toques, como la que ni se pudo sacar (Codex windows r1 #9).
                    val paso = enTrabajo {
                        registro.agregar(p?.takeIf { comparador.contra(it)(it) >= ParametrosDactilares.UMBRAL_IDENTIFICAR })
                    }
                    // Sólo el desenlace y un número de parecido, nunca la toma ni la plantilla (sesión del dedo, 9-dic: sin esto no se sabía por qué
                    // costaba tantos toques).
                    Log.i(TAG, "Registro: toma ${if (p == null) "ilegible" else "leída"} · parecido mínimo ${registro.ultimoMinimo?.let { "%.1f".format(it) } ?: "-"} · ${paso?.let { it::class.simpleName }}")
                    when (paso) {
                        is RegistroDeTomas.Paso.Otra -> enTomas { it.copy(llevas = paso.llevas, aviso = null) }
                        is RegistroDeTomas.Paso.Lista -> lista = paso.plantillas
                        RegistroDeTomas.Paso.SinSuerte -> return@conElLector null
                        RegistroDeTomas.Paso.NoCoincide, null ->
                            enTomas { it.copy(aviso = TextosDelLector.NO_PUDE_REGISTRAR, fallos = it.fallos + 1) }
                    }
                }
                lista
            }
            if (alta !== a) return@launch
            if (plantillas == null) return@launch tomar(a, TextosDelLector.NO_PUDE_REGISTRAR)   // 12 toques sin juntar 6: otra vez
            a.lista = plantillas
            a.plantillas = plantillas.map { Base64.getEncoder().encodeToString(it) }
            _estado.update { it.copy(paso = PasoDelLector.Guardando) }
            val empezada = a.empezada ?: return@launch
            guardando(a) {
                // Alguien se registró en otra caja después de que esta bajó su lista: primero la lista, luego comparar.
                if (huellas.version(v()) < empezada.version) sinc.pedirAhora(v(), forzar = true)
                compararYGuardar(a, listaVieja = 0)
            }
        }
    }

    /**
     * Todo lo que pasa con «Guardando…» en pantalla, con UN plazo total de [DactilarRepository.PLAZO_DE_GUARDAR_MS] (W4', hz:45c542ef:D1):
     * las listas, el «guardar» y la lista que sigue, no uno por consulta (con el SERVIDOR colgado se sumaban hasta ~20 s). Al acabarse:
     * - si el SERVIDOR ya contestó que la guardó, «Huella guardada, X.» sin «Ya sirve en todas las cajas…»: la lista no lo confirmó;
     * - si la llave venció, lo que diga la lista que ya tiene la caja;
     * - si no, «Reintentar» con la misma llave (es seguro: si ya se guardó, contesta lo guardado).
     */
    private suspend fun guardando(a: Alta, pasos: suspend () -> Unit) {
        withTimeoutOrNull(DactilarRepository.PLAZO_DE_GUARDAR_MS) { pasos() } ?: seAcaboElPlazo(a)
    }

    private fun seAcaboElPlazo(a: Alta) {
        if (!a.guardada && a.alVencer == null && !a.vencida) return sinRespuestaAlGuardar()
        val paso = if (a.guardada) PasoDelLector.Listo(a.persona.nombre, enTodasLasCajas = false) else trasVencer(a, a.alVencer ?: TextosDelLector.SE_VENCIO)
        olvidarLaAlta()
        _estado.update { it.copy(paso = paso, ocupado = false) }
    }

    private fun sinRespuestaAlGuardar() {
        // «revisa el internet» sólo si el aparato no tiene red; con red, el SERVIDOR no contestó (sesión del dedo, 9-dic).
        val texto = if (conectividad.isConnected.value) TextosDelLector.NO_SE_PUDO_GUARDAR else TextosDelLector.SIN_RED_AL_GUARDAR
        _estado.update { it.copy(paso = PasoDelLector.Error(texto, puedeReintentar = true)) }
    }

    /** [bloque] en [trabajo]; lo que falla (no la cancelación) es null. */
    private suspend fun <T> enTrabajo(bloque: () -> T?): T? = withContext(trabajo) {
        try {
            bloque()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private inline fun enTomas(cambio: (PasoDelLector.Tomas) -> PasoDelLector.Tomas) =
        _estado.update { e -> (e.paso as? PasoDelLector.Tomas)?.let { e.copy(paso = cambio(it)) } ?: e }

    /**
     * La llave del alta vale [ParametrosDactilares.PLAZO_DEL_ALTA_MS] desde que SALE la petición de «empezar» (Codex windows r1 #9, r2 #8:
     * el SERVIDOR la cuenta desde que la emite, y una respuesta lenta ya se comió parte). Se cuenta con `delay`, que no salta si cambian la
     * hora de la PC (nunca `venceAt` contra ese reloj). Al vencer, ni las tomas ni «Reintentar» siguen: suelta el lector y borra PIN y
     * plantillas ([vencio]). Lo que ya va en «Guardando» lo decide el SERVIDOR.
     */
    private fun contarElPlazo(a: Alta): Job = viewModelScope.launch(trabajosDeLaAlta) {
        delay(ParametrosDactilares.PLAZO_DEL_ALTA_MS)
        a.vencida = true
        val p = _estado.value.paso
        if (alta === a && (p is PasoDelLector.Tomas || (p is PasoDelLector.Error && p.puedeReintentar))) vencio(a)
    }

    /** Venció la llave fuera de «Guardando…» (en las tomas o en «Reintentar»): suelta el lector y empieza un «Guardando…» con su plazo. */
    private fun vencio(a: Alta) {
        if (a.mandoGuardar == null) return terminarConError(TextosDelLector.SE_VENCIO)
        trabajosDeLaAlta.cancel()   // también suelta el lector, si estaba en las tomas
        trabajosDeLaAlta = SupervisorJob()
        _estado.update { it.copy(paso = PasoDelLector.Guardando, ocupado = false) }
        viewModelScope.launch(trabajosDeLaAlta) { guardando(a) { vencioGuardando(a) } }
    }

    /**
     * Venció la llave del alta: por el plazo local, o porque el SERVIDOR contestó `HUELLA_LLAVE` ([texto], su `message`). El PIN y las
     * plantillas salen de la memoria en seguida. Si ya salió algún «guardar», la huella pudo quedar guardada con la respuesta perdida
     * (Codex windows r3 #4): antes de decir [texto] se pide la lista, y si trae a la persona con la revisión de esta llave, «Huella
     * guardada…», como un guardado bueno. Si no la trae (o no se pudo bajar), [texto]. Corre dentro de [guardando].
     */
    private suspend fun vencioGuardando(a: Alta, texto: String = TextosDelLector.SE_VENCIO) {
        if (a.mandoGuardar == null) return terminarConError(texto)
        a.alVencer = texto
        soltarLaAlta()
        sinc.pedirAhora(v(), forzar = true)
        _estado.update { it.copy(paso = trasVencer(a, texto)) }
    }

    /** Con la lista que tiene la caja: si trae a la persona con la revisión del «guardar» que salió, quedó guardada; si no, [texto]. */
    private fun trasVencer(a: Alta, texto: String): PasoDelLector {
        val revision = a.mandoGuardar
        val guardada = revision != null && huellas.de(v()).any { it.staffVenueId == a.persona.staffVenueId && it.revision == revision }
        return if (guardada) PasoDelLector.Listo(a.persona.nombre) else PasoDelLector.Error(texto, puedeReintentar = false)
    }

    // MARK: - Registrar: comparar y guardar

    /** Compara contra la lista de la sucursal; si el dedo es de otra persona (o se parece a otra), vuelve a pedir el dedo. */
    private suspend fun compararYGuardar(a: Alta, listaVieja: Int) {
        val (version, choque) = comparar(a.persona, a.lista ?: return)
        if (alta !== a) return
        if (choque != null) return tomar(a, choque)
        a.version = version
        guardar(a, listaVieja)
    }

    /** La versión que se manda es la de la lista contra la que se comparó: si cambió a media comparación, se compara otra vez. */
    private suspend fun comparar(persona: PersonaParaRegistrar, plantillas: List<ByteArray>): Pair<Int, String?> = withContext(trabajo) {
        var version: Int
        var choque: String?
        do {
            version = huellas.foto(v()).version
            choque = plantillas.firstNotNullOfOrNull { p ->
                when (val id = huellas.identificar(v(), p)) {
                    is Identificacion.Persona ->
                        TextosDelLector.yaRegistrado(id.huella.nombre).takeIf { id.huella.staffVenueId != persona.staffVenueId }
                    Identificacion.Empate -> TextosDelLector.SE_PARECE
                    Identificacion.NoReconocida -> null
                }
            }
        } while (huellas.version(v()) != version)
        version to choque
    }

    /** Un solo POST en vuelo: sólo se llega aquí desde las tomas o desde «Reintentar», que antes deja la página en Guardando. */
    private suspend fun guardar(a: Alta, listaVieja: Int) {
        if (a.vencida) return vencioGuardando(a)   // la llave ya no vale: no se manda nada
        val empezada = a.empezada ?: return
        val plantillas = a.plantillas ?: return
        a.mandoGuardar = empezada.revision
        val r = repo.guardarAlta(v(), empezada.llave, plantillas, a.version)
        if (alta !== a) return
        when {
            r is RespuestaDactilar.Bien -> {
                val nombre = a.persona.nombre
                a.guardada = true
                soltarLaAlta()   // sin cancelar esta tarea: falta pedir la lista
                // La lista se le pide al SERVIDOR: la página no agrega a nadie por su cuenta.
                val bajo = sinc.pedirAhora(v(), forzar = true)
                val laTrae = huellas.de(v()).any { it.staffVenueId == r.valor.staffVenueId && it.revision == r.valor.revision }
                val paso = when {
                    !bajo -> PasoDelLector.Listo(nombre, enTodasLasCajas = false)   // guardó, pero no se vio en la lista
                    laTrae -> PasoDelLector.Listo(nombre)
                    else -> PasoDelLector.Error(TextosDelLector.cambioMientrasTanto(nombre), puedeReintentar = false)
                }
                _estado.update { it.copy(paso = paso) }
            }
            r is RespuestaDactilar.Rechazo && r.code == HUELLA_LISTA_VIEJA -> {
                if (listaVieja >= ParametrosDactilares.REINTENTOS_LISTA_VIEJA) return terminarConError(TextosDelLector.NO_SE_PUDO_GUARDAR)
                sinc.pedirAhora(v(), forzar = true)
                compararYGuardar(a, listaVieja + 1)   // con las mismas plantillas, contra la lista nueva
            }
            r is RespuestaDactilar.SinRed && a.vencida -> vencioGuardando(a)   // venció mientras se guardaba
            r is RespuestaDactilar.Rechazo && r.code == HUELLA_LLAVE -> vencioGuardando(a, r.mensaje)
            r is RespuestaDactilar.SinRed -> sinRespuestaAlGuardar()   // también HUELLA_REINTENTA: con la misma llave es seguro
            r is RespuestaDactilar.SinPermiso -> {
                forzarAutorizacion = true
                terminarConError(TextosDelLector.AUTORIZACION_VENCIDA)
            }
            else -> terminarConError(textoDe(r).orEmpty())
        }
    }

    /** «Reintentar» tras un corte: la misma llave, las mismas plantillas y la misma versión, sin pedir el dedo. */
    fun reintentar() {
        val e = _estado.value.paso as? PasoDelLector.Error ?: return
        val a = alta ?: return
        if (!e.puedeReintentar) return
        _estado.update { it.copy(paso = PasoDelLector.Guardando) }
        viewModelScope.launch(trabajosDeLaAlta) { guardando(a) { guardar(a, listaVieja = 0) } }
    }

    /** «Cancelar» o «Entendido»: de vuelta a la lista, sin nada de la alta en memoria. */
    fun cancelarAlta() {
        busqueda?.cancel()
        olvidarLaAlta()
        _estado.update { it.copy(paso = base(), aviso = null, ocupado = false) }
    }

    private fun terminarConError(texto: String) {
        olvidarLaAlta()
        _estado.update { it.copy(paso = PasoDelLector.Error(texto, puedeReintentar = false), ocupado = false) }
    }

    /** El PIN, las plantillas y la llave fuera de la memoria; la tarea que las usaba, cancelada. */
    private fun olvidarLaAlta() {
        trabajosDeLaAlta.cancel()
        trabajosDeLaAlta = SupervisorJob()
        soltarLaAlta()
    }

    private fun soltarLaAlta() {
        alta?.let { a ->
            a.pin = null
            a.tomadas.forEach { it.fill(0) }
            a.tomadas.clear()
            a.registro = null
            a.lista = null
            a.plantillas = null
            a.empezada = null
        }
        alta = null
        token = null
    }

    /** Para las pruebas: si queda algo de una alta en memoria (PIN, plantillas o llave). */
    internal fun algoDeLaAltaEnMemoria(): Boolean = alta != null || token != null

    // MARK: - La autorización del gerente

    private fun necesitaAutorizacion() = token == null && (forzarAutorizacion || !roleManager.hasVenuePermission(PERMISO))

    /**
     * El `staffVenueId` de quien tiene la sesión en [venueId], si se sabe: el prefijo de la versión de su PIN que dio el SERVIDOR
     * (`"<id de StaffVenue>:<n>"`, sólo si es de esta sesión) o su huella en la lista. Si no se sabe, avisa el SERVIDOR (`HUELLA_TU_MISMO`).
     */
    private fun laSesion(venueId: String): String? {
        val sesion = secureStorage.sesionDelCandado?.takeIf { it.venueId == venueId }
        return secureStorage.pinDeLaSesion?.takeIf { it.sid == sesion?.sid }?.version?.substringBefore(':')
            ?: secureStorage.userId?.let { yo -> huellas.de(venueId).firstOrNull { it.staffId == yo }?.staffVenueId }
    }

    private fun registrarLaHuellaDe(p: PersonaParaRegistrar) = "Registrar la huella de ${TextosDelLector.pila(p.nombre)}"

    private fun pedirAutorizacion(p: Pendiente, accion: String, contexto: String) {
        pendiente = p
        _estado.update { it.copy(autorizacion = ManagerOverrideCoordinator.Prompt(++prompts, PERMISO, accion, contexto)) }
    }

    /** Lo que teclea (o el dedo de) quien autoriza. Con la autorización, sigue lo que la esperaba. */
    suspend fun autorizar(pin: String, dedo: DelDedo?): OverrideResult {
        val v = venueId ?: return OverrideResult.Failed(TextosDelLector.NO_SE_PUDO_GUARDAR)
        val prompt = _estado.value.autorizacion ?: return OverrideResult.Failed(TextosDelLector.AUTORIZACION_VENCIDA)
        val r = autorizaciones.requestToken(v, pin, PERMISO, null, dedo.huellaDelPin())
        if (r is OverrideResult.Granted && _estado.value.autorizacion?.id == prompt.id) {
            token = r.token
            forzarAutorizacion = false
            _estado.update { it.copy(autorizacion = null) }
            when (val p = pendiente.also { pendiente = null }) {
                Pendiente.Empezar -> empezar()
                Pendiente.Activar -> activarYa()
                is Pendiente.Quitar -> quitarYa(p.huella)
                null -> Unit
            }
        } else if (r is OverrideResult.Failed && r.code == OVERRIDE_DISABLED && _estado.value.autorizacion?.id == prompt.id) {
            // Nadie puede autorizar aquí: en vez de un error rojo que se repite con cada PIN, se cierra y se dice qué hacer.
            val p = pendiente.also { pendiente = null }
            // «Tu huella» sólo si la persona elegida ES quien tiene la sesión, no por el permiso de quien la eligió (Codex r6 #1).
            val persona = alta?.persona?.staffVenueId
            val esTu = p == Pendiente.Empezar && persona != null && (persona == tuMismo || persona == laSesion(v))
            _estado.update { it.copy(autorizacion = null) }
            terminarConError(if (esTu) TextosDelLector.AUTORIZACION_APAGADA_TU else TextosDelLector.AUTORIZACION_APAGADA)
        }
        dedoAPin.alContestar(
            v, dedo, pin,
            entro = (r as? OverrideResult.Granted)?.authorizedById?.let { QuienEntro.StaffVenue(it) },
            code = (r as? OverrideResult.Failed)?.code,
            alcance = viewModelScope,
        )
        return r
    }

    /** Cerró el teclado del gerente: no sigue lo que esperaba (el PIN de la persona, si ya lo tecleó, se olvida). */
    fun cancelarAutorizacion() {
        val p = pendiente
        pendiente = null
        _estado.update { it.copy(autorizacion = null) }
        if (p == Pendiente.Empezar) alta?.pin = null
    }

    // MARK: - Lo de siempre

    private fun v(): String = checkNotNull(venueId)

    private fun enLinea(): Boolean {
        if (conectividad.isOnline()) return true
        _estado.update { it.copy(aviso = TextosDelLector.SIN_INTERNET) }
        return false
    }

    /** El paso de reposo según la caja: activada ⇒ la lista; si no, «Activar en esta caja» (también sin huellas en el SERVIDOR). */
    private fun base(): PasoDelLector {
        val v = venueId ?: return PasoDelLector.SinActivar
        return if (repo.caja.value == EstadoDeLaCaja.Activada) PasoDelLector.Lista(huellas.de(v)) else PasoDelLector.SinActivar
    }

    /** El texto de lo que no salió bien. Si el SERVIDOR dice que la sesión (o quien autorizó) no puede, después se pide al gerente. */
    private fun textoDe(r: RespuestaDactilar<*>): String? = when (r) {
        is RespuestaDactilar.Bien -> null
        is RespuestaDactilar.Rechazo -> {
            if (r.code == HUELLA_AUTORIZO) forzarAutorizacion = true
            r.mensaje
        }
        RespuestaDactilar.SinRed -> TextosDelLector.SIN_INTERNET
        RespuestaDactilar.SinPermiso -> {
            forzarAutorizacion = true
            TextosDelLector.AUTORIZACION_VENCIDA
        }
    }

    override fun onCleared() {
        olvidarLaAlta()
        super.onCleared()
    }

    companion object {
        private const val TAG = "Dactilar"
        const val PERMISO = "teams:update"
        const val HUELLA_PIN_DE_LA_PERSONA = "HUELLA_PIN_DE_LA_PERSONA"
        const val HUELLA_PERMISO_CAMBIO = "HUELLA_PERMISO_CAMBIO"
        const val HUELLA_LISTA_VIEJA = "HUELLA_LISTA_VIEJA"
        const val HUELLA_AUTORIZO = "HUELLA_AUTORIZO"
        const val HUELLA_LLAVE = "HUELLA_LLAVE"
        const val HUELLA_TU_MISMO = "HUELLA_TU_MISMO"
        const val OVERRIDE_DISABLED = "OVERRIDE_DISABLED"
        private const val ESPERA_DE_UNA_TOMA_MS = 10_000L
        private const val ESPERA_DE_LA_BUSQUEDA_MS = 300L

        /** Cada cuánto vuelve a mirar qué lectores hay con la página abierta (lo mismo que revisa el USB la caja). */
        private const val VOLVER_A_MIRAR_LOS_LECTORES_MS = 2_000L
    }
}
