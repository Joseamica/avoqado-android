package com.avoqado.pos.core.data.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async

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

/**
 * «Guardar» de un formulario con candado, el mismo para todos. Manda con el token de [inicial]; si venció, o [mandar] contesta
 * [pinOtraVez] (el 403 renovable), la MISMA apertura pide el PIN con su sello: a lo más UN PIN de renovación por «Guardar»,
 * venga del token vencido o del 403. Nunca más de dos envíos ni un bucle.
 * - Antes de cualquier segundo PIN y de cada envío mira [sigueAbierta]: si el formulario ya se cerró, no pide ni manda nada
 *   (un PIN que llega con el formulario recién cerrado no sale).
 * - El PIN va dentro de una espera ([ponerEspera]): cerrar el formulario la cancela y retira el teclado. El envío corre fuera.
 * - Antes de cada envío la apertura se queda sin token ([alGastar]): sirve una vez.
 *
 * @return lo que contestó [mandar]; [pinOtraVez] si no hubo autorización (cancelaron, o el PIN renovado tampoco sirvió);
 *   `null` si el formulario ya se cerró (sin aviso).
 */
suspend fun <R> guardarConCandado(
    inicial: AutorizacionDeApertura,
    coordinador: ManagerOverrideCoordinator?,
    generacion: () -> Long,
    ahoraNanos: () -> Long,
    scope: CoroutineScope,
    ponerEspera: (Job) -> Unit,
    sigueAbierta: () -> Boolean,
    alGastar: (AutorizacionDeApertura) -> Unit,
    pinOtraVez: R,
    mandar: suspend (AutorizacionDeApertura) -> R,
): R? {
    var autorizacion = inicial
    var yaRenovo = false
    repeat(2) {
        if (autorizacion.tokenVigente(ahoraNanos()) == null) {
            if (!sigueAbierta()) return null
            yaRenovo = true
            val sello = autorizacion.sello
            val pedido = scope.async {
                coordinador?.let { pedirAutorizacion(it, generacion, inicial.permiso, sello = sello, ahoraNanos = ahoraNanos) }
            }
            ponerEspera(pedido)
            pedido.join()
            autorizacion = (if (pedido.isCancelled) null else pedido.await())
                ?: return if (sigueAbierta()) pinOtraVez else null
        }
        if (!sigueAbierta()) return null
        alGastar(autorizacion.gastada())
        val r = mandar(autorizacion)
        if (r != pinOtraVez) return r
        if (yaRenovo) return pinOtraVez // el PIN renovado tampoco sirvió
        autorizacion = autorizacion.gastada()
    }
    return pinOtraVez
}
