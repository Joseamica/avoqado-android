package com.avoqado.pos.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.core.data.network.EnCamino
import com.avoqado.pos.payment.domain.PaymentOverlayState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Los ViewModel de las pestañas, guardados por la llave con que se montó la pantalla. Navigation los guarda en la Activity (en WINDOWS, en la
 * raíz) y `key` sólo quita lo que se ve: al entrar otra persona con su PIN, los de quien se fue seguían leyendo con la sesión nueva y pedían
 * autorización por su cuenta, y cada cambio dejaba otro juego en memoria (hz:7f6c365e:D4). Vive con la app: girar la tablet no cierra nada.
 */
internal class PestanasAbiertas : ViewModel() {
    /** Lo que la app traía entre manos al cambiar la llave. */
    enum class Habia { NADA, ALGO_EN_CAMINO, UN_COBRO }

    private val porLlave = mutableMapOf<String, ViewModelStore>()
    private val aparte = mutableListOf<ViewModelStore>()

    fun almacenDe(llave: String): ViewModelStore = porLlave.getOrPut(llave) { ViewModelStore() }

    /** Cierra las que no son de [llave]; `null` = se cerró la sesión. */
    fun dejarSolo(llave: String?, habia: Habia) {
        val deAntes = (porLlave.keys - setOfNotNull(llave)).mapNotNull(porLlave::remove)
        when (habia) {
            Habia.NADA -> deAntes.forEach(ViewModelStore::clear)
            Habia.ALGO_EN_CAMINO -> {
                aparte += deAntes
                viewModelScope.launch {
                    do delay(PARA_TERMINAR_MS) while (EnCamino.hay)
                    deAntes.forEach(ViewModelStore::clear)
                    aparte -= deAntes.toSet()
                }
            }
            // La pantalla se rehízo sola (cambiaron los permisos o el plan) con un cobro abierto: «Cambiar usuario» y el candado frenan antes.
            // Ese cobro lo termina su ViewModel, y cerrarlo después borraría la venta que se esté volviendo a cobrar: se queda, como antes.
            Habia.UN_COBRO -> aparte += deAntes
        }
    }

    override fun onCleared() = (porLlave.values + aparte).forEach(ViewModelStore::clear)

    companion object {
        /** El SERVIDOR contesta o se rinde en 30 s, y una comanda se reintenta cerca de un minuto. */
        const val PARA_TERMINAR_MS = 60_000L
    }
}

/** De quién son los ViewModel de las pestañas; `null` = de quien pinta, como siempre (pruebas y pantallas sueltas). */
internal val LocalDuenoDeLasPestanas = staticCompositionLocalOf<ViewModelStoreOwner?> { null }

/** Va arriba de la pantalla, con y sin sesión ([llave] nula). */
@Composable
internal fun pestanasAbiertas(llave: String?, loQueHabia: () -> PestanasAbiertas.Habia): PestanasAbiertas {
    val pestanas: PestanasAbiertas = viewModel { PestanasAbiertas() }
    // Se lee al cambiar la llave y ANTES de que se quite la pantalla anterior: al quitarse, el cobro de una mesa baja su señal.
    val habia = remember(llave) { loQueHabia() }
    // En el mismo cuadro, después de quitar lo que se veía: con dos cambios seguidos, ninguno se salta.
    DisposableEffect(llave) {
        pestanas.dejarSolo(llave, habia)
        onDispose { }
    }
    return pestanas
}

/** [cambiandoDeContexto]: «Cambiando a …», de sucursal o de modo. */
internal fun loQueHay(cambiandoDeContexto: Boolean): PestanasAbiertas.Habia = when {
    PantallaDelPos.cobroAbierto.value || PantallaDelPos.haciendoUnCambio.value || PaymentOverlayState.isPaying.value -> PestanasAbiertas.Habia.UN_COBRO
    // Quien cambia de sucursal es «Más», y la pantalla se rehace a la mitad: sin esto no terminaba de ponerla al día.
    cambiandoDeContexto || PantallaDelPos.guardandoAlta.value || EnCamino.hay -> PestanasAbiertas.Habia.ALGO_EN_CAMINO
    else -> PestanasAbiertas.Habia.NADA
}

/** Monta [contenido] de cero con cada [llave], con pestañas propias. */
@Composable
internal fun ConSusPestanas(pestanas: PestanasAbiertas, llave: String, contenido: @Composable () -> Unit) = key(llave) {
    val dueno = remember { object : ViewModelStoreOwner { override val viewModelStore = pestanas.almacenDe(llave) } }
    CompositionLocalProvider(LocalDuenoDeLasPestanas provides dueno, content = contenido)
}
