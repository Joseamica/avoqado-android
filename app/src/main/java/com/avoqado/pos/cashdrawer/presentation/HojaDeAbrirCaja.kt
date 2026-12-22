package com.avoqado.pos.cashdrawer.presentation

import android.util.Log
import com.avoqado.pos.cashdrawer.data.AperturaEnNinguna
import com.avoqado.pos.cashdrawer.data.AperturaNoGuardada
import com.avoqado.pos.cashdrawer.data.PuertaDelCobro
import com.avoqado.pos.cashdrawer.domain.DecisionDeCaja
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.cashdrawer.domain.PuertaDeLaCaja
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * La hoja «Abrir caja «X»» y el aviso «La caja «X» está cerrada…» de un cobro que empieza el POS (Task 16, hz:de3ca3e4:D1). Una
 * instancia por ViewModel (vive con él: girar la pantalla no la pide dos veces). [revisar] decide con la puerta; si la caja está
 * cerrada, deja el estado para que la pantalla pinte la hoja o el aviso, y no se crea nada. Al abrir, corre lo que el cobro dejó
 * pendiente (la venta sigue sola con el mismo importe). Cerrar la hoja sin abrir no crea orden ni pago.
 */
class HojaDeAbrirCaja(
    private val puerta: PuertaDelCobro,
    private val scope: CoroutineScope,
    /**
     * vc-r4 #2: el cobro manda su efectivo DIRECTO al SERVIDOR, sin la cola que espera a la apertura (el «Cambio»: un cambio sin gaveta
     * queda fuera de toda caja). Entonces no sigue hasta que el SERVIDOR confirma la apertura de su caja, como en r3; sin respuesta lo
     * dice y no cobra. Los cobros que van por la cola (Cobrar, Vender tarjeta) siguen sin esperar (vc-r3-final #5).
     */
    private val directoAlServidor: Boolean = false,
) {

    sealed interface Estado {
        /** A qué cobro pertenece (la apertura del cobro, la venta…): la misma llave no vuelve a pedir la caja. */
        val llave: Any?

        data class Pidiendo(
            override val llave: Any?,
            val nombre: String,
            val antes: EfectivoAntesDeAbrir? = null,
            val abriendo: Boolean = false,
            val error: String? = null,
            /**
             * vc-r3-final #4: todavía no se sabe lo cobrado antes de abrir (la consulta al SERVIDOR tiene su tope de 4 s; sin respuesta,
             * sin línea). Mientras, el botón dice «Revisando…» y no abre: la CAJERA no puede meter en el fondo lo que se suma solo.
             */
            val revisando: Boolean = true,
        ) : Estado {
            val titulo: String get() = PuertaDeLaCaja.tituloAbrir(nombre)
        }

        data class Avisando(override val llave: Any?, val texto: String, val titulo: String = "Caja cerrada") : Estado
    }

    private val _estado = MutableStateFlow<Estado?>(null)
    val estado: StateFlow<Estado?> = _estado.asStateFlow()

    private var alAbrir: (suspend () -> Unit)? = null

    /** Cómo decidió la puerta la hoja que está abierta: al llegar `/current` se le vuelve a preguntar igual (r2 #3). */
    private var decidirDeNuevo: (suspend () -> PuertaDelCobro.Revision)? = null

    /** La caja con que la puerta pidió abrir (`cajaDelCobro`): la que espera la confirmación del SERVIDOR (vc-r4 #2). */
    private var cajaQueSeAbre: String? = null

    /**
     * La puerta para el cobro [llave]. Devuelve la revisión si PASA (con la caja del aparato con que decidió); null si no pasa: el
     * estado ya trae la hoja o el aviso. Mientras la hoja de ESA misma llave siga abierta, no vuelve a preguntar (girar la pantalla)
     * y sólo se queda con el [alAbrir] más nuevo.
     */
    suspend fun revisar(llave: Any?, alAbrir: suspend () -> Unit): PuertaDelCobro.Revision? =
        revisarCon(llave, alAbrir) { puerta.revisar() }

    /**
     * vc-r3-final #7 y #8: igual, pero con la caja con que EMPEZÓ el cobro ([cajaDelCobro], congelada), la misma que lee el envío
     * ([PuertaDelCobro.revisar] con caja).
     */
    suspend fun revisarConLaCaja(llave: Any?, cajaDelCobro: String?, alAbrir: suspend () -> Unit): PuertaDelCobro.Revision? =
        revisarCon(llave, alAbrir) { puerta.revisar(cajaDelCobro) }

    private suspend fun revisarCon(
        llave: Any?,
        alAbrir: suspend () -> Unit,
        decidir: suspend () -> PuertaDelCobro.Revision,
    ): PuertaDelCobro.Revision? {
        _estado.value?.takeIf { it.llave == llave }?.let { pendiente ->
            if (pendiente is Estado.Pidiendo) this.alAbrir = alAbrir
            return null
        }
        val revision = decidir()
        return when (val d = revision.decision) {
            DecisionDeCaja.Pasa -> {
                // vc-r4 #2: la caja está abierta aquí, pero su apertura puede seguir en la cola (abierta sin red o desde otra hoja).
                if (directoAlServidor && !laAperturaLlegoAlServidor(revision.cajaDelCobro)) {
                    this.alAbrir = null
                    _estado.value = sinServidor(llave)
                    return null
                }
                if (_estado.value?.llave == llave) _estado.value = null
                revision
            }
            is DecisionDeCaja.PedirAbrir -> {
                this.alAbrir = alAbrir
                cajaQueSeAbre = revision.cajaDelCobro
                decidirDeNuevo = decidir
                _estado.value = Estado.Pidiendo(llave, d.nombre)
                cargarLoDeAntes(llave)
                null
            }
            is DecisionDeCaja.AvisarCerrada -> {
                this.alAbrir = null
                _estado.value = Estado.Avisando(llave, d.texto)
                null
            }
        }
    }

    /**
     * La línea «antes de abrir» llega DESPUÉS de pintar la hoja: la puerta no espera a la red. Con o sin línea, al llegar la respuesta
     * (o vencer el tope) el botón se habilita (vc-r3-final #4). El repositorio ya pone el tope de 4 s a la consulta y, sin respuesta,
     * la hoja va sin línea (vc-r4 #4); [TOPE_DE_LA_REVISION_MS] es el cinturón para que la hoja nunca se quede en «Revisando…».
     */
    private fun cargarLoDeAntes(llave: Any?) {
        scope.launch {
            val antes = try {
                withTimeoutOrNull(TOPE_DE_LA_REVISION_MS) { puerta.efectivoAntesDeAbrir() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val actual = _estado.value as? Estado.Pidiendo ?: return@launch
            if (actual.llave != llave || !actual.revisando) return@launch
            // Salida A (r2 #3): con lo que trajo `/current` (o vencido su tope) se le vuelve a preguntar a la puerta. Si otra caja ya abrió
            // la gaveta, la hoja se cierra sola y el cobro sigue, en vez de habilitar «Abrir».
            if (yaEstaAbierta()) {
                val ahora = _estado.value as? Estado.Pidiendo
                if (ahora == null || ahora.llave != llave) return@launch
                _estado.value = null
                val sigue = alAbrir
                alAbrir = null
                sigue?.invoke()
                return@launch
            }
            _estado.value = actual.copy(antes = actual.antes ?: antes, revisando = false)
        }
    }

    private suspend fun yaEstaAbierta(): Boolean = try {
        val revision = decidirDeNuevo?.invoke()
        revision?.decision == DecisionDeCaja.Pasa && (!directoAlServidor || puerta.aperturaEnElServidor(revision.cajaDelCobro))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    fun abrir(fondoCents: Int) {
        val pidiendo = _estado.value as? Estado.Pidiendo ?: return
        if (pidiendo.abriendo || pidiendo.revisando) return
        _estado.value = pidiendo.copy(abriendo = true, error = null)
        scope.launch {
            // Contar el cajón tarda: si lo cobrado antes de abrir cambió, se dice antes de abrir (hz:nube0000:nadb8e1e).
            val ahora = withTimeoutOrNull(TOPE_DE_LA_REVISION_MS) { puerta.efectivoAntesDeAbrir() }
            val cambio = PuertaDeLaCaja.revisarAlAbrir(pidiendo.antes, ahora)
            if (cambio != null) {
                val hoja = _estado.value as? Estado.Pidiendo
                if (hoja?.llave == pidiendo.llave) _estado.value = pidiendo.copy(antes = cambio.first, error = cambio.second)
                return@launch
            }
            val error = try {
                puerta.abrir(fondoCents)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: AperturaNoGuardada) {
                e.message
            } catch (e: AperturaEnNinguna) {
                e.message
            } catch (e: Exception) {
                Log.e("💵", "No se pudo abrir la caja desde el cobro: ${e.message}")
                "No se pudo abrir la caja. Intenta de nuevo."
            }
            val actual = _estado.value as? Estado.Pidiendo
            if (actual == null || actual.llave != pidiendo.llave) return@launch
            if (error != null) {
                _estado.value = actual.copy(abriendo = false, error = error)
                return@launch
            }
            if (directoAlServidor) {
                // vc-r4 #2: la hoja sigue en «Abriendo…» hasta que el SERVIDOR confirma la apertura (o vence el tope).
                val llego = laAperturaLlegoAlServidor(cajaQueSeAbre)
                val ahora = _estado.value as? Estado.Pidiendo
                if (ahora == null || ahora.llave != pidiendo.llave) return@launch
                if (!llego) {
                    alAbrir = null
                    _estado.value = sinServidor(pidiendo.llave)
                    return@launch
                }
                _estado.value = null
            } else {
                _estado.value = null
                // vc-r3-final #5: la apertura ya quedó en el aparato; la venta no espera a que el SERVIDOR la reciba.
                scope.launch { runCatching { puerta.subirLaApertura() } }
            }
            val sigue = alAbrir
            alAbrir = null
            sigue?.invoke()
        }
    }

    /**
     * vc-r4 #2: si el SERVIDOR todavía no conoce la gaveta, sube la cola y espera su respuesta hasta [TOPE_DE_LA_APERTURA_MS]. La subida
     * corre en el scope de la hoja: vencer el tope sólo deja de esperarla, nunca la corta a media respuesta.
     */
    private suspend fun laAperturaLlegoAlServidor(cajaDelCobro: String?): Boolean {
        if (puerta.aperturaEnElServidor(cajaDelCobro)) return true
        val subida = scope.async { runCatching { puerta.subirLaApertura() } }
        withTimeoutOrNull(TOPE_DE_LA_APERTURA_MS) { subida.await() }
        return puerta.aperturaEnElServidor(cajaDelCobro)
    }

    private fun sinServidor(llave: Any?) = Estado.Avisando(llave, TEXTO_APERTURA_SIN_SERVIDOR, TITULO_APERTURA_SIN_SERVIDOR)

    /** Cerrar la hoja (o el aviso) sin abrir: nada se creó y el carrito sigue como estaba. */
    fun descartar() {
        _estado.value = null
        alAbrir = null
    }

    companion object {
        /** El tope de la consulta del repositorio (4 s) más un margen: después de esto la hoja abre sin la línea. */
        internal const val TOPE_DE_LA_REVISION_MS = 6_000L

        /** vc-r4 #2: lo más que la hoja espera a que el SERVIDOR confirme la apertura de un cobro directo. */
        internal const val TOPE_DE_LA_APERTURA_MS = 15_000L

        const val TITULO_APERTURA_SIN_SERVIDOR = "La caja aún no llega al servidor"
        const val TEXTO_APERTURA_SIN_SERVIDOR =
            "La caja quedó abierta en este aparato, pero todavía no llega al servidor y este cobro necesita que llegue. " +
                "Revisa la conexión e inténtalo de nuevo."
    }
}
