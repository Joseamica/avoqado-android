package com.avoqado.pos.reservations.data

import android.content.Context
import com.avoqado.pos.core.data.local.firmes
import com.avoqado.pos.reservations.domain.ReservationAction
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * hz:0e9fdf20:D24 · Recibir o devolver un anticipo desde esta caja. Todo lo que hace falta para repetir ESE toque ([llave]) y para decirlo sin
 * volver a leer la cita ([deQuien], [cuanto]).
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
    /** Al recibir: cuánto, y cuándo se pidió el que estaba pintado. */
    val amount: String? = null,
    val pedidoEl: String? = null,
    /** Al devolver: es «Le cobramos todo», de «¿Qué pasó en la caja?». */
    val contesta: Boolean = false,
    /** «Ana (RES-ANA)». */
    val deQuien: String,
    /** «$300.00». */
    val cuanto: String,
    /** Se quedó sin respuesta: sólo «Revisar», que lo repite, dice si quedó. */
    val enDuda: Boolean = false,
    /** Ya quedó registrada la devolución y falta dárselos. */
    val porEntregar: Boolean = false,
) {
    val enLaCaja get() = ReservationApi.EnLaCaja(paidWith, cashSessionId)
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

    /** El dinero de esta caja que no se sabe si quedó, dicho para quien la va a cerrar. */
    fun porRevisar(venueId: String?): List<String> = todos.value.filter { it.venueId == venueId && it.cashSessionId != null && !it.porEntregar }.map {
        val que = if (it.accion == ReservationAction.DEPOSIT_RECEIVE) "el anticipo" else "la devolución del anticipo"
        "No sabemos si se registró $que de ${it.deQuien}: ${it.cuanto} en efectivo. Abre su cita y toca «Revisar»."
    }

    /** Antes de mandarlo. False: el aparato no lo pudo guardar, y no se manda. */
    @Synchronized fun empezar(t: ToqueEnLaCaja): Boolean {
        de(t.reservationId)?.let { return it.llave == t.llave } // «Revisar»: ya estaba guardado
        val antes = todos.value
        return cambiar(antes + t).also { if (!it) cambiar(antes) }
    }

    /**
     * Lo que se supo de ése; [como] null, ya no hace falta. Uno que ya se quitó no regresa: la segunda respuesta de dos «Revisar» volvería a decir
     * «Entrégale». Vale en memoria aunque el disco no acepte: tras apagarse volvería como duda, y «Revisar» contesta lo mismo.
     */
    @Synchronized fun quedo(llave: String, como: (ToqueEnLaCaja) -> ToqueEnLaCaja?) {
        if (todos.value.any { it.llave == llave }) cambiar(todos.value.mapNotNull { if (it.llave == llave) como(it) else it })
    }

    private fun cambiar(a: List<ToqueEnLaCaja>): Boolean {
        _todos.value = a
        return runCatching { escribir(json.encodeToString(a)) }.getOrDefault(false)
    }

    private companion object {
        const val LLAVE = "toques"
        val json = Json { ignoreUnknownKeys = true }
    }
}
