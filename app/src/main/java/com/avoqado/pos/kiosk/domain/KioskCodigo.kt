package com.avoqado.pos.kiosk.domain

import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.palabrasDelPaquete

/**
 * El panel del código de llegada: la persona toca su nombre, le mandamos un código y lo teclea.
 * Sólo estado y textos; la red vive en `KioskCheckInApi`.
 */
data class KioskCodePanel(
    val reservationId: String,
    val firstName: String,
    val stage: Stage,
    val digits: String = "",
    val attemptId: String? = null,
    /** Últimos dígitos del WhatsApp al que salió el código. */
    val phoneHint: String? = null,
    val viaWhatsapp: Boolean = false,
    val viaEmail: Boolean = false,
    val attemptsLeft: Int = 3,
    val canResend: Boolean = false,
    val note: Note? = null,
    /** La clase que se veía al tocar el nombre: va al pedir y al confirmar (Codex r4 #3). */
    val classSessionId: String? = null,
    /**
     * El SERVIDOR reusó el código sin mandar nada nuevo (Codex r4 #9): en cuántos segundos se puede pedir otro. Con esto el
     * panel NO dice «Te mandamos un código».
     */
    val reusedRetryInSeconds: Int? = null,
    /**
     * El SERVIDOR ya mandó sus [ENTREGAS_DEL_CODIGO] entregas (`SIN_ENTREGAS`): no hay «Reenviar», pero el código que ya le
     * llegó sigue valiendo y se teclea aquí. Se queda aunque después falle un intento.
     */
    val sinEntregas: Boolean = false,
) {
    enum class Stage { Sending, Enter, Confirming, Mostrador }

    /** [OfflineSend] y [OfflineConfirm] son estados grises (sin red), nunca error rojo. */
    enum class Note { Wrong, OfflineSend, OfflineConfirm, NoAttempts, CannotSend, Rejected, ClassChanged }
}

private const val MOSTRADOR = "Pide que te registren en el mostrador"

/** Espejo de `KIOSK_CODE_MAX_DELIVERIES` del SERVIDOR (fijo, no viaja en la respuesta). */
const val ENTREGAS_DEL_CODIGO = 3

fun textoDelPanel(p: KioskCodePanel): String = when (p.note) {
    KioskCodePanel.Note.Wrong ->
        "Código incorrecto. " + if (p.attemptsLeft == 1) "Te queda 1 intento" else "Te quedan ${p.attemptsLeft} intentos"
    KioskCodePanel.Note.NoAttempts -> "Ya no quedan intentos. $MOSTRADOR"
    KioskCodePanel.Note.OfflineSend -> "Sin conexión: no podemos mandarte el código. $MOSTRADOR"
    KioskCodePanel.Note.OfflineConfirm -> "Sin conexión: no podemos confirmar tu código. $MOSTRADOR"
    KioskCodePanel.Note.CannotSend -> "No pudimos mandarte el código. $MOSTRADOR"
    KioskCodePanel.Note.Rejected -> "No pudimos registrar tu llegada. Pide ayuda en el mostrador."
    KioskCodePanel.Note.ClassChanged -> "Tu clase cambió. Vuelve a tocar tu nombre."
    null -> if (p.sinEntregas) {
        // «Pediste», no «te mandamos»: el SERVIDOR cuenta cada entrega ANTES de llamar a WhatsApp y al correo, así que con
        // los dos caídos las 3 pudieron no salir (Codex r7 #3).
        "Ya pediste el código $ENTREGAS_DEL_CODIGO veces. Si te llegó, escríbelo aquí o pide que te registren en el mostrador"
    } else p.reusedRetryInSeconds?.let { s ->
        "Si ya te llegó el código, úsalo. " + if (p.canResend) "Puedes pedir otro." else "Puedes pedir otro en $s s."
    } ?: run {
        val wa = if (p.viaWhatsapp) "al WhatsApp" + (p.phoneHint?.let { " que termina en $it" } ?: "") else null
        val mail = if (p.viaEmail) "a tu correo" else null
        "Te mandamos un código " + (listOfNotNull(wa, mail).joinToString(" y ").ifEmpty { "a tu contacto" })
    }
}

/**
 * Lo que dice el paquete que se ofrece o se acaba de comprar. [desdePrimeraClase] (hz:79185340:D6): los días no corren hasta la
 * primera clase reservada. Sin días no hay nada que contar, así que se queda «Sin vencimiento». [tipos] (hz:05efe1a4:D3): los del
 * paquete, para decir «clase» o «cita».
 */
fun vigenciaTexto(days: Int?, desdePrimeraClase: Boolean = false, tipos: List<String?>? = null): String = when {
    days == null -> "Sin vencimiento"
    desdePrimeraClase -> "${Plurales.contar(days, "día")} desde tu primera ${palabrasDelPaquete(tipos).reserva}"
    days == 1 -> "Vigencia: 1 día"
    else -> "Vigencia: $days días"
}

/** Una compra con días y sin fecha todavía (hz:79185340:D6): su primera clase reservada la estrena. Nunca «Sin vencimiento». */
fun vigenciaSinEstrenarTexto(days: Int, tipos: List<String?>? = null): String =
    "Empieza en tu primera ${palabrasDelPaquete(tipos).reserva} · ${Plurales.contar(days, "día")}"

fun primerNombre(displayName: String): String = displayName.trim().substringBefore(' ')

/** Las 2 casillas: cada cifra tecleada sale como ●, nunca la cifra (Codex r4 #5: la pantalla está en la entrada). */
fun casillasDelCodigo(p: KioskCodePanel): List<String> = List(2) { i -> if (i < p.digits.length) "●" else "" }

/**
 * El subtítulo del reposo: sin red no se promete que «se abre antes de cada clase» (Codex r4 #8). En gris. Antes de la
 * primera respuesta ([sinRed] null) no se sabe ninguna de las dos (D3, 30-nov).
 */
fun textoDeBienvenida(sinRed: Boolean?): String = when (sinRed) {
    null -> "Cargando…"
    true -> "Sin conexión. $MOSTRADOR"
    false -> "El registro se abre antes de cada clase."
}

/** «3 de 12 ya llegaron» con los LUGARES del SERVIDOR (Codex r4 #6: una reserva de 2 cuenta 2). */
fun contadorDeLlegadas(r: KioskContent.Roster): String? {
    if (r.expectedCount <= 0) return null
    return "${r.arrivedCount} de ${r.expectedCount} ya llegaron"
}
