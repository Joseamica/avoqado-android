package com.avoqado.pos.printing.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReplayDeComandasPendientes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Los avisos del plano de mesas (hz:ffa5d034:D1). Cobrar tiene los suyos en `PaymentFlowViewModel`. */
@HiltViewModel
class AvisoDeComandaViewModel @Inject constructor(
    store: ComandasPendientesStore,
    replay: ReplayDeComandasPendientes,
) : ViewModel() {
    val avisosDeComanda = AvisosDeComanda(store, replay, viewModelScope)
}

/**
 * Las comandas que no salieron, para UNA pantalla: cuál se enseña y qué hace cada toque. La regla es la misma en el plano de mesas
 * (hz:ffa5d034:D1) y en Cobrar (hz:4268d38a:D2). Observa la libreta de toda la app ([ComandasPendientesStore]) y reimprime con el mismo
 * ejecutor que el reloj; aquí sólo vive lo que la libreta no guarda ([avisarSinTrabajo]).
 */
class AvisosDeComanda(
    private val store: ComandasPendientesStore,
    private val replay: ReplayDeComandasPendientes,
    private val scope: CoroutineScope,
) {
    /** Las que no se pueden reimprimir (estación sin impresora): no entran a la libreta y este aviso es su ÚNICO rastro. */
    private val sinTrabajo = MutableStateFlow<List<EstadoDeComanda.NoSalio>>(emptyList())
    private val ocultos = MutableStateFlow<List<EstadoDeComanda.NoSalio>>(emptyList())
    private val _reintentando = MutableStateFlow(false)
    val reintentando: StateFlow<Boolean> = _reintentando.asStateFlow()

    /**
     * Las que nadie ha escondido aquí, la más VIEJA primero: se enseña la primera y una que falle después no le quita el lugar. Dos
     * rondas de la misma mesa se leen igual: si la nueva la sustituyera, «Ya la canté» tacharía la que nadie ha cantado (Codex r2 #1).
     */
    val avisos: StateFlow<List<EstadoDeComanda.NoSalio>> =
        combine(sinTrabajo, store.pendientes, ocultos, ::porVer).stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun porVer(
        sueltas: List<EstadoDeComanda.NoSalio>,
        pendientes: List<EstadoDeComanda.NoSalio>,
        escondidos: List<EstadoDeComanda.NoSalio>,
    ) = sueltas + pendientes.filter { p -> escondidos.none { store.mismaComanda(p, it) } }

    /**
     * La que el mesero tiene enfrente con sus botones. Si se va sin que él la toque (salió sola, venció), la siguiente NO hereda su «Ya la
     * canté»: la habría borrado sin cantarla (founder, 15-dic: «a»). Estado de Compose y no un flujo: se lee en el mismo cuadro que la
     * lista. Por referencia: dos rondas iguales son `equals`.
     */
    private var enfrente by mutableStateOf<EstadoDeComanda.NoSalio?>(null, referentialEqualityPolicy())

    init {
        // Ya no falta ninguna: se olvida, pero no al instante, por si otra falla mientras él va y viene de la cocina.
        scope.launch { avisos.collectLatest { if (it.isEmpty() && enfrente != null) { delay(OLVIDO_MS); enfrente = null } } }
    }

    /** Dos iguales dicen lo mismo y no hay nada que reimprimir: queda una. */
    fun avisarSinTrabajo(aviso: EstadoDeComanda.NoSalio) = sinTrabajo.update { if (aviso in it) it else it + aviso }

    private fun esSinTrabajo(aviso: EstadoDeComanda.NoSalio) = sinTrabajo.value.any { it === aviso }

    fun seEnseno(aviso: EstadoDeComanda.NoSalio) {
        // La lista llega un instante después del toque: si se repinta la que él acaba de cantar o esconder, no vuelve a estar «enfrente».
        if (!(esSinTrabajo(aviso) || store.contiene(aviso)) || ocultos.value.any { store.mismaComanda(it, aviso) }) return
        if (enfrente?.let { store.mismaComanda(it, aviso) } != true) desdeCuando = reloj()
        enfrente = aviso
    }

    /**
     * Un doble toque: el primero resolvió la anterior y el segundo cae en ésta, que salió en el mismo lugar y nadie ha leído. No cuenta
     * para quitarla de la vista; reimprimir sí se puede siempre.
     */
    private fun acabaDeSalir() = reloj() - desdeCuando < DOBLE_TOQUE_MS
    private var desdeCuando = 0L
    internal var reloj: () -> Long = { System.nanoTime() / 1_000_000 }

    /** La que estaba enfrente y ya no está entre las [pintadas] (la lista que se va a pintar); `null` = nada que avisar. */
    fun laQueSeFue(pintadas: List<EstadoDeComanda.NoSalio>): EstadoDeComanda.NoSalio? =
        enfrente?.takeIf { suya -> pintadas.isNotEmpty() && pintadas.none { store.mismaComanda(it, suya) } }

    /**
     * La que se pinta: la que ya tiene enfrente mientras siga sin salir; si no, la más vieja. Nunca «la primera» a secas: un «¡MARCHAR!»
     * que seguía imprimiéndose entra a la lista en SU lugar, delante de la que él está leyendo (Codex r6 #1).
     */
    fun laQueSeVe(pintadas: List<EstadoDeComanda.NoSalio>): EstadoDeComanda.NoSalio? =
        enfrente?.let { suya -> pintadas.firstOrNull { store.mismaComanda(it, suya) } } ?: pintadas.firstOrNull()

    fun verLaQueFalta() { enfrente = null }

    /** Tocar fuera o Atrás: la quita de la vista sin resolverla; la caja la sigue intentando (la que no tiene trabajo, no: se va). */
    fun ocultar(visto: EstadoDeComanda.NoSalio) {
        if (acabaDeSalir()) return
        enfrente = null
        if (esSinTrabajo(visto)) quitarSinTrabajo(visto) else ocultos.value += visto
    }

    private fun quitarSinTrabajo(visto: EstadoDeComanda.NoSalio) = sinTrabajo.update { lista -> lista.filter { it !== visto } }

    /** Con el aviso que se PINTÓ: otra comanda pudo llegar entre que se vio y el toque. */
    fun yaLaCante(visto: EstadoDeComanda.NoSalio) {
        if (acabaDeSalir()) return
        enfrente = null
        if (esSinTrabajo(visto)) quitarSinTrabajo(visto) else store.yaLaCante(visto)
    }

    fun volverAImprimir() {
        if (_reintentando.value) return
        _reintentando.value = true
        scope.launch {
            try { replay.intentarAhora() } finally { _reintentando.value = false }
            // La mandó él y la vio irse: si otra falla en ese minuto, no hay nada que explicarle (hz:4268d38a:D2, visto en la tablet).
            if (porVer(sinTrabajo.value, store.pendientes.value, ocultos.value).isEmpty()) enfrente = null
        }
    }

    private companion object {
        const val OLVIDO_MS = 60_000L
        const val DOBLE_TOQUE_MS = 500L
    }
}

/**
 * Lo que trae la comanda, para saber cuál cantar: dos rondas de una mesa comparten folio y estación, y sin esto el aviso de una pasaba a
 * ser el de la otra sin que se notara (Codex r3 #1). Va COMPLETO (r4): es lo que se canta, y con los mismos productos da igual cuál ronda.
 */
internal fun loQueTrae(aviso: EstadoDeComanda.NoSalio): String? {
    // Un renglón que va a dos estaciones se lee una vez; dos renglones distintos que se escriben igual, los dos (Codex r6 #2).
    val productos = aviso.trabajo?.planes.orEmpty().flatMap { it.lines }.distinct()
        .map { (listOf("${it.quantity}× ${it.productName}") + it.modifiers + listOfNotNull(it.notes)).joinToString(" ") }
        .joinToString(", ").ifEmpty { null }
    // Una estación sin impresora no deja hoja que reintentar: sus productos no están arriba y la lista se leería completa (Codex r7 #2).
    val sinHoja = aviso.trabajo?.saltadas.orEmpty().distinct().joinToString(", ").ifEmpty { null }?.let { "Falta también lo de: $it" }
    return listOfNotNull(productos, sinHoja).joinToString("\n").ifEmpty { null }
}

/**
 * El aviso del plano de mesas, con su propio ViewModel (vive lo que viva el plano en la navegación). No se le encima a nadie: espera a
 * que no haya ninguna hoja ni diálogo en la app (todos se cuentan en `ventanasAbiertas`; éste no) ni un cobro abierto, que enseña el
 * suyo, y a que el plano sea la pantalla activa: al cambiar de pestaña, la que sale y la que entra conviven un momento y saldrían dos.
 */
@Composable
fun AvisoDeComandaEnElPlano(viewModel: AvisoDeComandaViewModel = hiltViewModel()) {
    val ventanas by PantallaDelPos.ventanasAbiertas.collectAsState()
    val cobrando by PaymentOverlayState.isPaying.collectAsState()
    val ciclo by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (ventanas > 0 || cobrando || !ciclo.isAtLeast(Lifecycle.State.RESUMED)) return
    AvisoDeComandaPendiente(viewModel.avisosDeComanda)
}

/** El aviso que toca de [deComanda]: la que la persona tiene enfrente, o «Ya no está pendiente…» si se fue sola y queda otra. */
@Composable
fun AvisoDeComandaPendiente(deComanda: AvisosDeComanda) {
    val avisos by deComanda.avisos.collectAsState()
    val reintentando by deComanda.reintentando.collectAsState()
    // Con la pantalla bloqueada no se pinta, así que tampoco cuenta como leída.
    val avisosEsperan by PantallaDelPos.avisosEsperan.collectAsState()
    if (avisosEsperan) return
    // Fuera de la libreta, esta pantalla es su único rastro, y el relevo tras el bloqueo la borraría (Codex r5 #3): aunque espere turno.
    val dejaBloquear = avisos.all { it.llaveEnLaLibreta != null }
    deComanda.laQueSeFue(avisos)?.let { seFue ->
        // «Ya no está pendiente» y no «ya salió»: también pudo vencer (8 h) u ocupar su lugar otra hoja del mismo tiempo. Con el folio:
        // todas las ventas de mostrador dicen «En tienda».
        AvoqadoWarningToast(
            message = "Ya no está pendiente la comanda de: " +
                listOfNotNull(seFue.trabajo?.orderType?.ifBlank { null }, "folio ${seFue.orderNumber}").joinToString(" · "),
            subtitle = if (avisos.size == 1) "Hay otra comanda sin salir." else "Hay otras ${avisos.size} comandas sin salir.",
            primaryLabel = if (avisos.size == 1) "Ver la que falta" else "Ver las que faltan",
            onPrimary = deComanda::verLaQueFalta,
            onDismiss = deComanda::verLaQueFalta, // tocar fuera tampoco esconde una que nadie ha visto
            dejaBloquear = dejaBloquear,
        )
        return
    }
    deComanda.laQueSeVe(avisos)?.let {
        SideEffect { deComanda.seEnseno(it) }
        AvisoDeComandaQueNoSalio(
            aviso = it,
            otras = avisos.size - 1,
            reintentando = reintentando,
            onVolverAImprimir = deComanda::volverAImprimir,
            onYaLaCante = { deComanda.yaLaCante(it) },
            onOcultar = { deComanda.ocultar(it) },
            dejaBloquear = dejaBloquear,
        )
    }
}

/** El ÚNICO «No salió la comanda»: dentro del cobro, en Cobrar y en el plano de mesas. */
@Composable
fun AvisoDeComandaQueNoSalio(
    aviso: EstadoDeComanda.NoSalio,
    reintentando: Boolean,
    onVolverAImprimir: () -> Unit,
    onYaLaCante: () -> Unit,
    onOcultar: () -> Unit,
    /** Cuántas más siguen sin salir: dos rondas de una mesa se leen igual y, sin esto, resolver una parecería no hacer nada. */
    otras: Int = 0,
    dejaBloquear: Boolean = aviso.llaveEnLaLibreta != null,
) {
    // Se abre solo: con la pantalla bloqueada, o mientras el arranque decide, espera (si no, la caja arrancaría sin PIN).
    val avisosEsperan by PantallaDelPos.avisosEsperan.collectAsState()
    if (avisosEsperan) return
    // Un aviso NUEVO por comanda: si cambia con el dedo puesto en un botón, al soltar no se resuelve la otra (Codex r5 #2).
    key(aviso.llaveEnLaLibreta) {
        AvoqadoWarningToast(
            message = "No salió la comanda de: ${aviso.estaciones.joinToString(", ")} · folio ${aviso.orderNumber}",
            subtitle = listOfNotNull(
                // El encabezado de la hoja («Mesa 5 · ¡MARCHAR Plato fuerte!»): una ronda y su tiempo pueden traer lo mismo (Codex r5 #1).
                aviso.trabajo?.orderType?.ifBlank { null },
                loQueTrae(aviso),
                aviso.causa ?: "La impresora no respondió.",
                when (otras) {
                    0 -> null
                    1 -> "Hay otra comanda sin salir."
                    else -> "Hay otras $otras comandas sin salir."
                },
            ).joinToString("\n"),
            // Sin trabajo pendiente (camino legado, o estaciones sin impresora) no hay nada que reenviar: el botón quedaría muerto.
            primaryLabel = "Volver a imprimir".takeIf { aviso.trabajo != null },
            onPrimary = onVolverAImprimir.takeIf { aviso.trabajo != null },
            // Un doble toque no puede disparar DOS reintentos en paralelo: duplicaría el ticket de cocina.
            primaryLoading = reintentando,
            secondaryLabel = "Ya la canté",
            onDismiss = onYaLaCante,
            // Un dedazo fuera del recuadro NO es «ya la canté»: oculta, no resuelve.
            onCerrarSinResolver = onOcultar,
            dejaBloquear = dejaBloquear,
        )
    }
}
