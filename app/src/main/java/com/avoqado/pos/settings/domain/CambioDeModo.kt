package com.avoqado.pos.settings.domain

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.domain.AccesoAEditarCliente
import com.avoqado.pos.customers.domain.accesoAEditarCliente
import com.avoqado.pos.pos.data.ActiveCartState
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/** «Cambiar los ajustes de esta terminal»: de fábrica administrador y dueño. Espejo por nombre EXACTO del SERVIDOR. */
const val PERMISO_CAMBIAR_MODO = "tpv-terminal:settings"
// No nombra puestos: el negocio puede darle el permiso a otro (Codex b2 #4).
const val AVISO_SIN_PERMISO_CAMBIAR_MODO = "Tu usuario no tiene permiso para cambiar el modo de esta caja. Pide a alguien con permiso que entre con su usuario."
const val AVISO_VENTA_EN_CURSO_CAMBIAR_MODO = "Termina la venta en curso para cambiar de modo."

sealed interface ResultadoDelCambio {
    data object Cambiado : ResultadoDelCambio
    data object Cancelado : ResultadoDelCambio
    data class Aviso(val texto: String) : ResultadoDelCambio
}

/**
 * El candado del modo de la caja (Ajustes del POS como Square, bloque Rápido, Tanda B; hz:66afeac5). Todo cambio de modo pasa por
 * aquí: la pantalla del modo y «Activar reservas». Con el permiso cambia directo (también sin internet); sin él, con el PIN de gerente
 * prendido pide la autorización (con internet); si no, dice a quién pedírselo. Con una venta a medias en Cobrar no cambia.
 * La regla de los tres casos es la misma de «Editar cliente» ([accesoAEditarCliente]). El modo es de este aparato: no hay petición
 * al SERVIDOR que consuma el token, así que se tira en cuanto se usa.
 */
@Singleton
class CambioDeModo @Inject constructor(
    private val posModeManager: PosModeManager,
    private val roleManager: RoleManager,
    private val tpvSettingsRepository: TpvSettingsRepository,
    private val coordinador: ManagerOverrideCoordinator,
    private val activeCartState: ActiveCartState,
    private val secureStorage: SecureStorage,
) {
    /** @param pedirPin `false` en «Activar reservas»: sin el permiso se activan igual y el modo se queda (Codex r3 #5). */
    suspend fun cambiar(modo: PosMode, pedirPin: Boolean = true): ResultadoDelCambio {
        if (posModeManager.currentMode.value == modo) return ResultadoDelCambio.Cambiado
        // Se guarda en ESTA sucursal aunque la sesión se cierre a media escritura (nunca en la llave sin sucursal; Codex b1 #2).
        val sucursal = secureStorage.venueId ?: return ResultadoDelCambio.Cancelado
        val sesion = secureStorage.generacion
        if (ventaEnCurso()) return ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO)
        val pinPrendido = pedirPin && tpvSettingsRepository.managerPinOverrideEnabled.value
        return when (accesoAEditarCliente(roleManager.canChangeDeviceMode, pinPrendido)) {
            AccesoAEditarCliente.DIRECTO -> guardar(modo, sucursal, sesion)
            AccesoAEditarCliente.CON_PIN -> conPin(modo, sucursal, sesion)
            AccesoAEditarCliente.SIN_PERMISO -> ResultadoDelCambio.Aviso(AVISO_SIN_PERMISO_CAMBIAR_MODO)
        }
    }

    private suspend fun conPin(modo: PosMode, sucursal: String, sesion: Long): ResultadoDelCambio {
        val antes = posModeManager.currentMode.value
        try {
            if (!coordinador.preauthorize(PERMISO_CAMBIAR_MODO, contexto = "cambiar el modo de esta caja")) return ResultadoDelCambio.Cancelado
            // Mientras se pedía el PIN pudo cambiar la sucursal, quién está (generacion sube en cada entrada y salida) o el modo.
            if (secureStorage.venueId != sucursal || posModeManager.currentMode.value != antes) {
                return ResultadoDelCambio.Cancelado
            }
            if (ventaEnCurso()) return ResultadoDelCambio.Aviso(AVISO_VENTA_EN_CURSO_CAMBIAR_MODO)
            return guardar(modo, sucursal, sesion)
        } finally {
            coordinador.descartarPreautorizado(PERMISO_CAMBIAR_MODO)
        }
    }

    /** Escribe sólo si sigue la misma sesión, sin que una salida se cuele entre mirar y escribir (Codex b2 #2). */
    private fun guardar(modo: PosMode, sucursal: String, sesion: Long): ResultadoDelCambio =
        if (secureStorage.siSigueLaGeneracion(sesion) { posModeManager.switchMode(modo, sucursal) }) ResultadoDelCambio.Cambiado
        else ResultadoDelCambio.Cancelado

    private fun ventaEnCurso() = activeCartState.itemsEnCobrar() > 0
}
