package com.avoqado.pos.reservations.data

import android.content.Context
import com.avoqado.pos.core.data.local.firmes
import com.avoqado.pos.reservations.domain.ReservationAction
import com.avoqado.pos.reservations.presentation.detail.comoLoDejo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * hz:0e9fdf20:D24 · Recibir o devolver un anticipo desde esta caja: con qué preguntar cómo quedó ([llave]) y cómo decirlo sin volver a leer la
 * cita ([deQuien], [cuanto]). Sin [enDuda] ni [porEntregar], va en camino.
 */
@Serializable
data class ToqueEnLaCaja(
    val venueId: String,
    val reservationId: String,
    val accion: ReservationAction,
    val llave: String,
    val paidWith: String,
    /** La caja abierta que se vio; sólo con efectivo. */
    val cashSessionId: String? = null,
    /** «Ana (RES-ANA)». */
    val deQuien: String,
    /** «$300.00». */
    val cuanto: String,
    /** Se quedó sin respuesta: sólo «Revisar», que lo pregunta, dice si quedó. */
    val enDuda: Boolean = false,
    /** Ya quedó registrada la devolución y falta dárselos. */
    val porEntregar: Boolean = false,
) {
    val enLaCaja get() = ReservationApi.EnLaCaja(paidWith, cashSessionId)
    /** «la devolución del anticipo de Ana (RES-ANA): $300.00 en efectivo». */
    val queEs get() = "${if (accion == ReservationAction.DEPOSIT_RECEIVE) "el anticipo" else "la devolución del anticipo"} de $deQuien: $cuanto ${comoLoDejo(paidWith)}"
}

/**
 * Los toques que esta caja no ha terminado, guardados en el aparato ANTES de mandarlos (Codex código r1 #1 a #3). Con la duda y el «Entrégale»
 * sólo en la pantalla, cerrar la ficha o que se apagara la tableta los perdía: el dinero ya estaba registrado y nadie lo entregaba. Uno por
 * cita: mientras no se sepa cómo quedó, no empieza otro.
 */
@Singleton
class ToquesEnLaCaja internal constructor(guardado: String?, private val escribir: (String) -> Boolean) {

    @Inject constructor(@ApplicationContext context: Context) : this(context.getSharedPreferences("toques_en_la_caja", Context.MODE_PRIVATE).firmes(context))

    private constructor(prefs: android.content.SharedPreferences) :
        this(prefs.getString(LLAVE, null), { prefs.edit().putString(LLAVE, it).commit() })

    // Al abrir la app ya no hay ninguno en camino: del que no llegó respuesta no se sabe.
    private val _todos = MutableStateFlow(
        guardado?.let { runCatching { json.decodeFromString<List<ToqueEnLaCaja>>(it) }.getOrNull() }.orEmpty()
            .map { if (it.porEntregar) it else it.copy(enDuda = true) },
    )
    val todos: StateFlow<List<ToqueEnLaCaja>> = _todos.asStateFlow()

    fun de(reservationId: String): ToqueEnLaCaja? = todos.value.find { it.reservationId == reservationId }

    private val _cerradas = MutableStateFlow(emptySet<String>())
    /** Las ventanas que alguien cerró sin terminar: siguen pendientes en su cita, y vuelven al cambiar de persona o abrir la app. */
    val cerradas: StateFlow<Set<String>> = _cerradas.asStateFlow()

    fun cerrarVentana(llave: String) = _cerradas.update { it + llave }
    /** Null: todas. */
    fun abrirVentana(llave: String? = null) = _cerradas.update { if (llave == null) emptySet() else it - llave }

    private val _aLaVista = MutableStateFlow<String?>(null)
    /** La cita cuya ficha está en pantalla: su duda ya se dice ahí. */
    val aLaVista: StateFlow<String?> = _aLaVista.asStateFlow()

    fun seVe(reservationId: String) { _aLaVista.value = reservationId }
    fun yaNoSeVe(reservationId: String) = _aLaVista.update { if (it == reservationId) null else it }

    /** Lo que nadie ha terminado en esta caja, dicho para quien la va a cerrar. También las transferencias: no cambian el conteo, pero alguien las espera. */
    fun porRevisar(venueId: String?): List<String> = todos.value.filter { it.venueId == venueId }.map {
        if (it.porEntregar) "Falta entregarle ${it.cuanto} ${comoLoDejo(it.paidWith)} a ${it.deQuien}: la devolución de su anticipo ya quedó registrada."
        else "No sabemos si se registró ${it.queEs}. Abre su cita y toca «Revisar»."
    }

    /** Antes de mandarlo. False: hay otro de esa cita, o el aparato no lo pudo guardar. No se manda. */
    @Synchronized fun empezar(t: ToqueEnLaCaja): Boolean = de(t.reservationId) == null && guardar(todos.value + t)

    /**
     * Lo que contestó el SERVIDOR de ése; [como] null, ya no hace falta. Vale en memoria aunque el disco no acepte: tras apagarse volvería como
     * duda, y «Revisar» contesta lo mismo.
     */
    @Synchronized fun quedo(llave: String, como: (ToqueEnLaCaja) -> ToqueEnLaCaja?) {
        val a = todos.value.mapNotNull { if (it.llave == llave) como(it) else it }
        if (!guardar(a)) _todos.value = a
        if (a.any { it.llave == llave && it.porEntregar }) abrirVentana(llave) // la que cerraron era la de la duda
    }

    /**
     * «Listo»: ya se los dieron. Primero el disco: borrado sólo en memoria, al apagarse la tableta volvía a pedir que se los entregaran (Codex
     * código r2 #4). False: no se pudo guardar, y sigue pendiente.
     */
    @Synchronized fun entregado(llave: String): Boolean = guardar(todos.value.filter { it.llave != llave })

    private fun guardar(a: List<ToqueEnLaCaja>): Boolean =
        runCatching { escribir(json.encodeToString(a)) }.getOrDefault(false).also { if (it) _todos.value = a }

    private companion object {
        const val LLAVE = "toques"
        val json = Json { ignoreUnknownKeys = true }
    }
}
