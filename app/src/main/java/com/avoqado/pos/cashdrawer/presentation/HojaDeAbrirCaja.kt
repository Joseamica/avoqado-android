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
class HojaDeAbrirCaja(private val puerta: PuertaDelCobro, private val scope: CoroutineScope) {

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
             * vc-r3-final #4: todavía no se sabe lo cobrado antes de abrir (la consulta tiene su tope de 4 s y, sin respuesta, la cola
             * del aparato). Mientras, el botón dice «Revisando…» y no abre: la CAJERA no puede meter en el fondo lo que se suma solo.
             */
            val revisando: Boolean = true,
        ) : Estado {
            val titulo: String get() = PuertaDeLaCaja.tituloAbrir(nombre)
            val linea: String? get() = PuertaDeLaCaja.lineaAntesDeAbrir(antes)
            val etiquetaDelFondo: String? get() = PuertaDeLaCaja.etiquetaDelFondo(antes)
        }

        data class Avisando(override val llave: Any?, val texto: String) : Estado
    }

    private val _estado = MutableStateFlow<Estado?>(null)
    val estado: StateFlow<Estado?> = _estado.asStateFlow()

    private var alAbrir: (suspend () -> Unit)? = null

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
                if (_estado.value?.llave == llave) _estado.value = null
                revision
            }
            is DecisionDeCaja.PedirAbrir -> {
                this.alAbrir = alAbrir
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
     * usa la cola del aparato; [TOPE_DE_LA_REVISION_MS] es el cinturón para que la hoja nunca se quede en «Revisando…».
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
            _estado.value = actual.copy(antes = actual.antes ?: antes, revisando = false)
        }
    }

    fun abrir(fondoCents: Int) {
        val pidiendo = _estado.value as? Estado.Pidiendo ?: return
        if (pidiendo.abriendo || pidiendo.revisando) return
        _estado.value = pidiendo.copy(abriendo = true, error = null)
        scope.launch {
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
            _estado.value = null
            // vc-r3-final #5: la apertura ya quedó en el aparato; la venta no espera a que el SERVIDOR la reciba.
            scope.launch { runCatching { puerta.subirLaApertura() } }
            val sigue = alAbrir
            alAbrir = null
            sigue?.invoke()
        }
    }

    /** Cerrar la hoja (o el aviso) sin abrir: nada se creó y el carrito sigue como estaba. */
    fun descartar() {
        _estado.value = null
        alAbrir = null
    }

    companion object {
        /** El tope de la consulta del repositorio (4 s) más un margen: después de esto la hoja abre sin la línea. */
        internal const val TOPE_DE_LA_REVISION_MS = 6_000L
    }
}
