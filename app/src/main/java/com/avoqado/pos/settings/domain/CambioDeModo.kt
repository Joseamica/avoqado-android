package com.avoqado.pos.settings.domain

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.customers.domain.AccesoAEditarCliente
import com.avoqado.pos.customers.domain.accesoAEditarCliente
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/** «Cambiar los ajustes de esta terminal»: de fábrica administrador y dueño. Espejo por nombre EXACTO del SERVIDOR. */
const val PERMISO_CAMBIAR_MODO = "tpv-terminal:settings"
// No nombra puestos: el negocio puede darle el permiso a otro (Codex b2 #4).
const val AVISO_SIN_PERMISO_CAMBIAR_MODO = "Tu usuario no tiene permiso para cambiar el modo de esta caja. Pide a alguien con permiso que entre con su usuario."

sealed interface ResultadoDelCambio {
    data object Cambiado : ResultadoDelCambio
    data object Cancelado : ResultadoDelCambio
    data class Aviso(val texto: String) : ResultadoDelCambio
}

/**
 * El candado del modo de la caja (Ajustes del POS como Square, bloque Rápido, Tanda B; hz:66afeac5). Todo cambio de modo pasa por
 * aquí: la pantalla del modo y «Activar reservas». Con el permiso cambia directo (también sin internet); sin él, con el PIN de gerente
 * prendido pide la autorización (con internet); si no, dice a quién pedírselo. Como Square (visto el 14-dic): no mira el carrito;
 * una venta a medias en Cobrar se pierde al cambiar de modo, como en su modo Estándar (founder, 14-dic, «como square»).
 * La regla de los tres casos es la misma de «Editar cliente» ([accesoAEditarCliente]). El modo es de este aparato: no hay petición
 * al SERVIDOR que consuma el token, así que se tira en cuanto se usa.
 */
@Singleton
class CambioDeModo @Inject constructor(
    private val posModeManager: PosModeManager,
    private val roleManager: RoleManager,
    private val tpvSettingsRepository: TpvSettingsRepository,
    private val coordinador: ManagerOverrideCoordinator,
    private val secureStorage: SecureStorage,
) {
    /** @param pedirPin `false` en «Activar reservas»: sin el permiso se activan igual y el modo se queda (Codex r3 #5). */
    suspend fun cambiar(modo: PosMode, pedirPin: Boolean = true): ResultadoDelCambio {
        if (posModeManager.currentMode.value == modo) return ResultadoDelCambio.Cambiado
        // Se guarda en ESTA sucursal aunque la sesión se cierre a media escritura (nunca en la llave sin sucursal; Codex b1 #2).
        // Juntos y ANTES del permiso: si la sesión se cierra después, `guardar` ya no escribe (Codex b3 #1).
        val (sesion, sucursalLeida) = secureStorage.selloYSucursal()
        val sucursal = sucursalLeida ?: return ResultadoDelCambio.Cancelado
        val pinPrendido = pedirPin && tpvSettingsRepository.managerPinOverrideEnabled.value
        return when (accesoAEditarCliente(roleManager.canChangeDeviceMode, pinPrendido)) {
            // El permiso se vuelve a mirar al escribir, bajo el mismo candado que instala la lista nueva (Codex b4 #2).
            AccesoAEditarCliente.DIRECTO -> guardar(modo, sucursal, sesion) { roleManager.canChangeDeviceMode }
            AccesoAEditarCliente.CON_PIN -> conPin(modo, sucursal, sesion)
            AccesoAEditarCliente.SIN_PERMISO -> ResultadoDelCambio.Aviso(AVISO_SIN_PERMISO_CAMBIAR_MODO)
        }
    }

    private suspend fun conPin(modo: PosMode, sucursal: String, sesion: Long): ResultadoDelCambio {
        val antes = posModeManager.currentMode.value
        try {
            if (!coordinador.preauthorize(PERMISO_CAMBIAR_MODO, contexto = "Para cambiar el modo de esta caja")) return ResultadoDelCambio.Cancelado
            // Mientras se pedía el PIN pudo cambiar la sucursal o el modo; quién está lo revisa `guardar` al escribir.
            if (secureStorage.venueId != sucursal || posModeManager.currentMode.value != antes) {
                return ResultadoDelCambio.Cancelado
            }
            return guardar(modo, sucursal, sesion)
        } finally {
            coordinador.descartarPreautorizado(PERMISO_CAMBIAR_MODO)
        }
    }

    /**
     * Escribe sólo si sigue la misma sesión y, con [permitido], el permiso, todo bajo el candado de [SecureStorage] con el que se
     * sale y se instalan los permisos: nada se cuela entre mirar y escribir (Codex b2 #2, b4 #2).
     */
    private fun guardar(modo: PosMode, sucursal: String, sesion: Long, permitido: () -> Boolean = { true }): ResultadoDelCambio {
        var sinPermiso = false
        val siguio = secureStorage.siSigueLaGeneracion(sesion) {
            if (permitido()) posModeManager.switchMode(modo, sucursal) else sinPermiso = true
        }
        return when {
            !siguio -> ResultadoDelCambio.Cancelado
            sinPermiso -> ResultadoDelCambio.Aviso(AVISO_SIN_PERMISO_CAMBIAR_MODO)
            else -> ResultadoDelCambio.Cambiado
        }
    }
}
