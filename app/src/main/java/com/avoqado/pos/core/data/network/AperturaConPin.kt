package com.avoqado.pos.core.data.network

/**
 * hz:a3cf9914:D28: la autorización de UNA apertura de un formulario con candado. El [sello] (la generación de la sesión) se
 * toma al tocar y se queda hasta cerrar: el PIN y «Guardar» salen siempre con él. El [token] sirve una vez y vence antes que en
 * el SERVIDOR (60 s).
 */
data class AutorizacionDeApertura(val permiso: String, val sello: Long, val token: String?, val atNanos: Long) {
    /** El token si sigue vigente a [ahoraNanos] (reloj monotónico); si venció o ya se gastó, `null`. */
    fun tokenVigente(ahoraNanos: Long, ttlMs: Long = ManagerOverrideCoordinator.PREAUTH_TTL_MS): String? =
        token?.takeIf { (ahoraNanos - atNanos) / 1_000_000 < ttlMs }

    /** Ya se usó: la apertura conserva su sello para pedir el PIN otra vez. */
    fun gastada() = copy(token = null)
}

/**
 * Pide el PIN para una apertura. El primero va con el [sello] por default (la sesión al tocar); el segundo, con el de la apertura.
 *
 * @return la autorización, o `null` si la sesión ya no es la de [sello] (sin teclado), si cambió con el teclado abierto o si no
 *   hubo token (cancelaron, venció, no se pudo).
 */
suspend fun pedirAutorizacion(
    coordinador: ManagerOverrideCoordinator,
    generacion: () -> Long,
    permiso: String,
    contexto: String? = null,
    sello: Long = generacion(),
    ahoraNanos: () -> Long = System::nanoTime,
): AutorizacionDeApertura? {
    if (generacion() != sello) return null
    val token = coordinador.autorizarApertura(permiso, contexto, sello, sigue = { generacion() == sello }) ?: return null
    if (generacion() != sello) return null
    return AutorizacionDeApertura(permiso, sello, token, ahoraNanos())
}
