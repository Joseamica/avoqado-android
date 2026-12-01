package com.avoqado.pos.kiosk.domain

/**
 * El botón «Coach» del kiosco (diseño r4, contratos §1): quien da la clase marca SU entrada o SU salida con su PIN, en un
 * solo paso. Sólo estado y textos; la red vive en `KioskCheckInApi` y los relojes en `KioskDriver`.
 */

/** Lo que el SERVIDOR hizo con el PIN (`POST …/kiosk/coach-clock`, campo `result`). */
enum class CoachResultado {
    CLOCKED_IN,
    CLOCKED_OUT,
    CLOCKED_OUT_FROM_BREAK,
    STALE_CLOSED,

    /** Codex código r1 #5: entrada abierta de otro día y el negocio NO cierra solas las olvidadas: no se escribió nada. */
    STALE_OPEN,
}

/** Lo que se le dice a la coach: en grande con [Hecho]; debajo de los puntos con los demás. */
sealed interface CoachAviso {
    /** El SERVIDOR registró (o cerró la entrada vieja): se lee 6 s y se regresa a la lista. */
    data class Hecho(val resultado: CoachResultado, val firstName: String, val hora: String?) : CoachAviso

    data object PinIncorrecto : CoachAviso

    /** 3 PIN malos seguidos aquí (30 s) o el tope del SERVIDOR (429): el teclado no acepta nada mientras corre. */
    data class Espera(val segundos: Int, val delServidor: Boolean) : CoachAviso

    /** El SERVIDOR dijo que no, con su motivo (409 `PHOTO_REQUIRED`, …). */
    data class Rechazo(val mensaje: String) : CoachAviso

    /** La petición no salió del aparato. Online-only a propósito: sin red no se guarda una checada sin el SERVIDOR. */
    data object SinConexion : CoachAviso

    /**
     * Se perdió la respuesta dos veces (o llegó un 502/503/504, o cambió la sesión antes del reintento): pudo quedar o no.
     * Volver a poner el PIN no invierte nada: una checada repetida de esa persona en 5 min, el SERVIDOR la contesta con lo
     * que ya quedó (correcciones r4 y r5).
     */
    data object NoSupimos : CoachAviso
}

const val COACH_PIN_MIN = 4
const val COACH_PIN_MAX = 10

fun textoDelCoach(a: CoachAviso): String = when (a) {
    is CoachAviso.Hecho -> when (a.resultado) {
        CoachResultado.CLOCKED_IN -> listOfNotNull("✅ Entrada registrada", a.firstName.ifBlank { null }, a.hora).joinToString(" · ")
        CoachResultado.CLOCKED_OUT -> listOfNotNull("✅ Salida registrada", a.firstName.ifBlank { null }, a.hora).joinToString(" · ")
        CoachResultado.CLOCKED_OUT_FROM_BREAK -> listOfNotNull("✅ Salida registrada · terminó tu descanso", a.hora).joinToString(" · ")
        CoachResultado.STALE_CLOSED ->
            "Tu entrada de ayer quedó cerrada como salida olvidada. Para entrar hoy, vuelve a poner tu PIN"
        CoachResultado.STALE_OPEN -> "Tienes una entrada abierta de otro día: ciérrala en el mostrador"
    }
    CoachAviso.PinIncorrecto -> "PIN incorrecto"
    // Codex r7 #30, founder «A»: el tope de la SUCURSAL no lleva cuenta regresiva. Si la coach espera y vuelve con su PIN pasados
    // los 5 min de la checada repetida, el SERVIDOR registraría una salida.
    is CoachAviso.Espera ->
        if (a.delServidor) "Demasiados intentos. Revisa tu checada en el mostrador" else "PIN incorrecto. Espera ${a.segundos} s"
    is CoachAviso.Rechazo -> a.mensaje
    CoachAviso.SinConexion -> "Sin conexión. Registra tu entrada en el mostrador cuando vuelva el internet"
    // Volver a ponerlo no invierte nada: el SERVIDOR contesta una checada repetida en 5 min con lo que ya quedó (correcciones r5).
    CoachAviso.NoSupimos -> "No supimos si quedó. Vuelve a poner tu PIN ahora y te decimos cómo quedó"
}

/**
 * Founder (1-dic): las salidas de éxito (entrada, salida y salida de descanso, también la repetida que el SERVIDOR contesta con
 * lo que ya quedó) traen «Listo» para regresar a la lista sin esperar los 6 s. Las de entrada vieja no: piden otra acción.
 */
fun conListo(r: CoachResultado): Boolean =
    r == CoachResultado.CLOCKED_IN || r == CoachResultado.CLOCKED_OUT || r == CoachResultado.CLOCKED_OUT_FROM_BREAK

/** Sin red, «no supimos» y la espera son estados, no errores: van en gris, nunca en el rojo de un PIN incorrecto. */
fun CoachAviso.esGris(): Boolean = this is CoachAviso.SinConexion || this is CoachAviso.NoSupimos || this is CoachAviso.Espera
