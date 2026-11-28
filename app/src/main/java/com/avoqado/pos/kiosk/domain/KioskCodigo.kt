package com.avoqado.pos.kiosk.domain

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
) {
    enum class Stage { Sending, Enter, Confirming, Mostrador }

    /** [OfflineSend] y [OfflineConfirm] son estados grises (sin red), nunca error rojo. */
    enum class Note { Wrong, OfflineSend, OfflineConfirm, NoAttempts, CannotSend, Rejected }
}

private const val MOSTRADOR = "Pide que te registren en el mostrador"

fun textoDelPanel(p: KioskCodePanel): String = when (p.note) {
    KioskCodePanel.Note.Wrong ->
        "Código incorrecto. " + if (p.attemptsLeft == 1) "Te queda 1 intento" else "Te quedan ${p.attemptsLeft} intentos"
    KioskCodePanel.Note.NoAttempts -> "Ya no quedan intentos. $MOSTRADOR"
    KioskCodePanel.Note.OfflineSend -> "Sin conexión: no podemos mandarte el código. $MOSTRADOR"
    KioskCodePanel.Note.OfflineConfirm -> "Sin conexión: no podemos confirmar tu código. $MOSTRADOR"
    KioskCodePanel.Note.CannotSend -> "No pudimos mandarte el código. $MOSTRADOR"
    KioskCodePanel.Note.Rejected -> "No pudimos registrar tu llegada. Pide ayuda en el mostrador."
    null -> {
        val wa = if (p.viaWhatsapp) "al WhatsApp" + (p.phoneHint?.let { " que termina en $it" } ?: "") else null
        val mail = if (p.viaEmail) "a tu correo" else null
        "Te mandamos un código " + (listOfNotNull(wa, mail).joinToString(" y ").ifEmpty { "a tu contacto" })
    }
}

fun vigenciaTexto(days: Int?): String = when (days) {
    null -> "Sin vencimiento"
    1 -> "Vigencia: 1 día"
    else -> "Vigencia: $days días"
}

fun primerNombre(displayName: String): String = displayName.trim().substringBefore(' ')
