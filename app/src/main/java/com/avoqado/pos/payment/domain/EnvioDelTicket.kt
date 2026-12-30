package com.avoqado.pos.payment.domain

import com.avoqado.pos.payment.data.OrderRepository
import java.io.IOException
import java.net.UnknownHostException

/**
 * hz:20bf198f:D6: por qué no salió el ticket por correo o WhatsApp, en «Cobro exitoso» y en Ventas (con las palabras de la terminal).
 * Si la petición salió y no contestaron, el SERVIDOR pudo mandarlo: no se afirma que no. 🔴 Sin la palabra «enviado»: con ella la
 * pantalla del cliente lo da por mandado (`receiptSendFrom`). El resto trae ya su texto (lo explica el SERVIDOR).
 */
fun textoDeTicketSinEnviar(error: Throwable): String = when (error) {
    is OrderRepository.ServerException ->
        "No se pudo enviar el ticket (error ${error.code}). Revisa el correo o el número e intenta de nuevo."
    is UnknownHostException -> "No se pudo enviar el ticket: no hay internet. Intenta de nuevo cuando vuelva."
    is IOException -> "No pudimos confirmar el envío del ticket. Revisa el internet e intenta de nuevo."
    else -> error.message ?: "No se pudo enviar el ticket. Intenta de nuevo."
}
