package com.avoqado.pos.printing.data

import android.util.Log
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.printing.routing.TicketPlan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * El que hace que la comanda salga sola **cuando prendes la impresora**.
 *
 * 🔴 Es lo que pidió el founder, y es la diferencia con lo que había: el reintento automático se
 * rendía tras ~1 minuto (6 intentos). Si el cocinero prendía la impresora a los diez minutos, la
 * comanda seguía ahí pero **alguien tenía que tocar el botón**. Un POS de Windows no tenía este
 * problema porque el *spooler* del sistema insiste solo; nosotros le hablamos directo a la
 * impresora por la red, así que la fila tiene que ser nuestra.
 *
 * ## Por qué es UN solo ejecutor, y no un temporizador suelto
 *
 * 🔴 El reloj, el botón «Volver a imprimir» y cualquier disparo futuro pasan TODOS por
 * [intentarAhora], protegido por un [Mutex]. Sin eso, el reloj y el cajero pueden mandar la misma
 * comanda a la vez y la cocina recibe dos — que es exactamente el defecto que toda esta ronda
 * existe para evitar. Un candado por impresora no bastaría: serializaría los envíos, pero
 * seguirían siendo DOS.
 *
 * ## Lo que NO hace, a propósito
 *
 * - **No comprueba que haya internet.** La impresora vive en la LAN del local: exigir servidor
 *   —como hace `SyncOutbox` con `isServerReachable`— impediría imprimir con la red del negocio
 *   perfectamente sana y el servidor caído.
 * - **No revive nada por su cuenta pasada la vigencia.** Si el aviso caducó (8 h), el almacén ya
 *   devolvió `null` y aquí no hay nada que reintentar: una comanda de ayer no se imprime sola.
 * - **No corre con la app cerrada.** Eso pediría trabajo en segundo plano del sistema, y el
 *   mínimo de Android para tareas periódicas es de 15 minutos — no sirve para esto. Mientras la
 *   app esté abierta (que es como vive un POS de mostrador) el reintento es cada minuto.
 */
@Singleton
class ReplayDeComandasPendientes @Inject constructor(
    private val store: ComandasPendientesStore,
    private val comandaDispatcher: ComandaDispatcher,
    private val entregaPorWifi: EntregaPorWifi? = null,
) {
    private val candado = Mutex()
    private var job: Job? = null

    /** Arranca el reloj. Idempotente: llamarlo dos veces no crea dos relojes. */
    fun iniciar(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                delay(INTERVALO_MS)
                runCatching { intentarAhora() }
                    .onFailure { Log.w(TAG, "El reintento periódico tropezó: ${it.message}") }
            }
        }
    }

    fun detener() {
        job?.cancel()
        job = null
    }

    /**
     * Intenta UNA vez cada comanda pendiente y vigente, de la más vieja a la más nueva (D1, 16-nov-2026: antes sólo
     * había una; con la impresora de cocina de vuelta, ahora salen todas y en el orden en que la cocina las debía
     * recibir).
     *
     * Cada una se intenta UNA vez por pasada: si una sigue sin salir (su estación sigue apagada), las demás no la
     * esperan, y el siguiente tic la vuelve a intentar. Las comandas que entran a la libreta mientras corre la pasada
     * esperan al siguiente tic.
     *
     * @return el estado del intento de la MÁS RECIENTE (la que el aviso enseña), o `null` si no había nada que mandar
     *   (o si otro intento estaba en curso — el candado no espera: si el reloj ya está adentro, el toque del cajero no
     *   encola un segundo envío).
     */
    suspend fun intentarAhora(): EstadoDeComanda? {
        if (!candado.tryLock()) {
            Log.d(TAG, "Ya hay un intento en curso — este se omite en vez de duplicar")
            return null
        }
        try {
            // `vigentes`, no `pendientes.value`: con la app abierta más de 8 h la comanda vence aquí también (Codex D11 r1 #3).
            val trabajos = store.vigentes().mapNotNull { it.trabajo }
            var ultimo: EstadoDeComanda? = null
            for (trabajo in trabajos) {
                if (!store.sigueVigente(trabajo)) continue
                val canceladas = comandaDispatcher.canceladasDe(trabajo) // antes de la última revisión: puede tardar (Codex r4 #4)
                // 🔴 Antes de CADA comanda, no una vez por pasada (Codex D1 r7 #1): si a media pasada cambian de sucursal y
                // regresan, la config en memoria puede ser la de la otra; sin refresco, la siguiente comanda salía con
                // ella (o, sin su estación, se daba por «sin impresora» y perdía su reintento). Tiene tope (falla abierto).
                trabajo.venueId?.let { comandaDispatcher.refrescarConfig(it) }
                // 🔴 Otra vez, DESPUÉS del refresco y de las anteriores, que pueden tardar (Codex D1 r1 #3, #5 y #6): una
                // persona pudo resolverla («Ya la canté»), pudo vencer, o cambiaron de sucursal y la config ya es de otra.
                // hz:d97109a2:D4: si el mesero está marchando ese mismo tiempo, su hoja ya lleva esto. El turno se pide ANTES de la última
                // revisión: si la suya acaba de ocupar el lugar de ésta, aquí ya no está.
                val turno = store.tomarMarcha(trabajo.llavesDeMarcha) ?: continue
                try {
                    // hz:74e85c6b:D2: la hoja de respaldo que su pantalla ya recibió no hace falta. Lo más tarde posible: la pantalla la
                    // pudo recibir mientras se imprimía la anterior.
                    val yaEnPantalla = entregaPorWifi?.planesEnSuPantalla(trabajo).orEmpty()
                    if (!store.sigueVigente(trabajo)) continue
                    ultimo = intentarUna(trabajo, canceladas, yaEnPantalla)
                } finally {
                    store.soltarMarcha(turno)
                }
            }
            return ultimo
        } finally {
            candado.unlock()
        }
    }

    private suspend fun intentarUna(trabajo: TrabajoPendiente, canceladas: Set<String>, yaEnPantalla: Set<TicketPlan>): EstadoDeComanda {
        Log.d(TAG, "Reintentando la comanda del pedido ${trabajo.orderNumber}")
        val porSalir = trabajo.copy(planes = trabajo.planes - yaEnPantalla)
        val estado = if (porSalir.planes.isEmpty() && yaEnPantalla.isNotEmpty()) EstadoDeComanda.Salio
            else comandaDispatcher.reintentar(porSalir, refrescar = false, seDebia = true, canceladas = canceladas)
        if (estado is EstadoDeComanda.Salio || estado is EstadoDeComanda.SinComanda) {
            // 🔴 Se suelta SÓLO cuando ya no falta nada, y sólo ESTA comanda: las de otras ventas siguen (Codex D11 r1 #2).
            store.soltarSi(trabajo)
            Log.d(TAG, "✅ La comanda del pedido ${trabajo.orderNumber} por fin salió")
        } else if (estado is EstadoDeComanda.NoSalio) {
            // 🔴 D11 (16-nov-2026): el `NoSalio` trae SÓLO lo que sigue faltando. Si Cocina salió y Barra no, el
            // pendiente se queda con Barra; dejar el viejo hacía que el siguiente tic le mandara a Cocina el mismo
            // ticket otra vez. Ver [ComandasPendientesStore.reemplazar].
            store.reemplazar(trabajo, estado)
        }
        return estado
    }

    private companion object {
        const val TAG = "ReplayComandas"

        /**
         * Un minuto. Es un intento de conexión TCP contra una impresora de la LAN: barato.
         * Más seguido no hace que la impresora conteste antes; más espaciado hace que el cajero
         * note la espera después de prenderla.
         */
        const val INTERVALO_MS = 60_000L
    }
}
