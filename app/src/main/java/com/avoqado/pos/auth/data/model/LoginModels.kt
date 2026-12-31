package com.avoqado.pos.auth.data.model

import com.avoqado.pos.core.domain.conMarcaDeCostos
import com.avoqado.pos.core.data.local.MarcaDeSucursal
import kotlinx.serialization.Serializable

/** «¿Olvidaste tu contraseña?» (POST mobile/auth/request-reset), igual que iOS. */
@Serializable
data class RestablecerContrasenaRequest(val email: String)

@Serializable
data class LoginRequest(
    val email: String,
    val password: String,
    val rememberMe: Boolean = true,
)

@Serializable
data class LoginResponse(
    val success: Boolean,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val user: UserData? = null,
    val message: String? = null,
    // La sucursal que eligió el SERVIDOR (pickOperationalVenueForLogin). Un servidor viejo no lo manda: vale la primera.
    val selectedVenueId: String? = null,
    // Bloqueo de pantalla (hz:5e806e4b): en `switch-user`, la versión del PIN de quien entra (`"<id de StaffVenue>:<n>"`). Opcional.
    val pinVersion: String? = null,
    // hz:45c542ef:D4: con esto quien entró con su PIN podrá volver a entrar en esta caja sin internet. Un servidor viejo no lo manda.
    val credencialDeRelevo: String? = null,
    // hz:23ae0a89:D3 · Aparato nuevo y persona con varias sucursales: entre cuáles elige (la sugerida primero). Null = entra directo.
    val elegirSucursalEntre: List<String>? = null,
)

@Serializable
data class UserData(
    val id: String,
    val email: String,
    val firstName: String? = null,
    val lastName: String? = null,
    val venues: List<VenueData> = emptyList(),
)

@Serializable
data class VenueData(
    val id: String,
    val name: String,
    val slug: String? = null,
    val logo: String? = null,
    val role: String? = null,
    // [role] como lo llama el negocio («Recepcionista»), hz:2d212ea6:D3. Sólo se pinta. Un servidor viejo no lo manda: null.
    val roleDisplayName: String? = null,
    val timezone: String? = null,
    val permissions: List<String> = emptyList(),
    // Para agrupar venues por organización (picker de traslados CEDIS). Opcional:
    // un server viejo que no lo mande deja null y el picker degrada a "todos".
    val organizationId: String? = null,
    // Giro del negocio (`Venue.type`). El server ya lo mandaba y el aparato lo
    // tiraba. Sólo SUGIERE el modo de punto de venta — ver `modoSugeridoPorGiro`.
    // Opcional: un server viejo que no lo mande deja null y no se sugiere nada.
    val type: String? = null,
    // `true` = [permissions] es la lista VIGENTE que calculó el SERVIDOR (retiro con gerente, H3): manda ella, también
    // vacía. Un servidor viejo no lo manda (`false`): la lista es de origen desconocido y vale el respaldo por rol.
    val permisosVigentes: Boolean = false,
    // hz:ddfcd1d0:D5 · ¿Es almacén (`CEDIS`)? ¿Vende? Un servidor viejo no lo manda: null, y la sucursal vende como antes.
    val operationalRole: String? = null,
    val salesEnabled: Boolean? = null,
    // hz:e255fb63:D1 · Esta persona no ve costos aquí. El SERVIDOR sólo lo manda cuando ya se pueden ocultar: null deja la lista como venía.
    val costosOcultos: Boolean? = null,
) {
    /** La lista que se guarda en el aparato. */
    val permisosPorGuardar: List<String> get() = permissions.conMarcaDeCostos(costosOcultos)
}

fun VenueData.marca() = MarcaDeSucursal(venueId = id, operationalRole = operationalRole, salesEnabled = salesEnabled)

@Serializable
data class RefreshRequest(
    val refreshToken: String,
    // Sólo se manda al CAMBIAR de local: ata la sesión renovada al venue nuevo.
    // Sin él el server conserva el que ya traía el token.
    val venueId: String? = null,
    /** hz:4c6cc82a:D19: la que pinta la caja, sin cambiarla. Si ya no es de esa persona, el SERVIDOR lo niega en vez de darle la llave de otra. */
    val sucursalDeLaCaja: String? = null,
)

/** hz:4e87da3e:D7 · «Cerrar sesión» del POS: con la llave de renovación, el SERVIDOR cierra también la sesión de su lado. */
@Serializable
data class CerrarSesionRequest(val refreshToken: String)

@Serializable
data class RefreshResponse(
    val accessToken: String,
    val refreshToken: String,
    // hz:ddfcd1d0:D5 · Las marcas de venta de TODAS sus sucursales. Un servidor viejo no las manda: vacía.
    val marcasDeSucursal: List<MarcaDeSucursal> = emptyList(),
)

sealed class LoginResult {
    data class Success(
        val userId: String,
        val email: String,
        val firstName: String?,
        val lastName: String?,
        val venues: List<VenueData>,
    ) : LoginResult()

    /** hz:23ae0a89:D3: la contraseña o Google ya pasaron; falta que la persona diga a qué sucursal entra. Nada se ha guardado. */
    data class EligeSucursal(val pendiente: com.avoqado.pos.auth.data.EntradaPendiente) : LoginResult()

    /** [volverAEntrar]: la entrada a medias ya no sirve, hay que volver a «Iniciar sesión» (hz:23ae0a89:D3). */
    data class Error(val message: String, val volverAEntrar: Boolean = false) : LoginResult()
}

// AuthError is defined in AuthError.kt

/** Cambiar de usuario con PIN. El PIN viaja UNA vez y NUNCA se guarda en el aparato. */
@Serializable
data class SwitchUserRequest(
    val pin: String,
    // Huella en lugar del PIN (hz:45c542ef:D1): sin huella el cuerpo es el de hoy; el `Json` compartido escribe los default, por eso NEVER.
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val paraStaffVenueId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val huellaRevision: String? = null,
    // hz:45c542ef:D4: quien sale tiene algo por subir y conserva su sesión. Sin nada pendiente no va: el cuerpo de hoy.
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val conservar: Boolean? = null,
) {
    override fun toString() = "SwitchUserRequest(paraStaffVenueId=$paraStaffVenueId, huellaRevision=$huellaRevision)"   // el PIN no
}

/** Bloqueo de pantalla (hz:5e806e4b): destapar con un PIN. [puedeRelevo]: si no es de la titular, ¿puede entrar otra persona? */
@Serializable
data class ScreenUnlockRequest(
    val pin: String,
    val puedeRelevo: Boolean,
    // Huella en lugar del PIN (hz:45c542ef:D1): ver [SwitchUserRequest].
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val paraStaffVenueId: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val huellaRevision: String? = null,
    // hz:45c542ef:D4: ver [SwitchUserRequest].
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val conservar: Boolean? = null,
) {
    override fun toString() =
        "ScreenUnlockRequest(puedeRelevo=$puedeRelevo, paraStaffVenueId=$paraStaffVenueId, huellaRevision=$huellaRevision)"   // el PIN no
}

/**
 * `UNLOCKED` = `{result, pinVersion}`; `SWITCHED` = la forma de `switch-user` + `result` + `pinVersion` de quien entra. Todo opcional:
 * las dos formas caben aquí.
 */
@Serializable
data class ScreenUnlockResponse(
    val result: String? = null,
    val pinVersion: String? = null,
    val success: Boolean = true,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val user: UserData? = null,
    val message: String? = null,
    val selectedVenueId: String? = null,
    val credencialDeRelevo: String? = null,
) {
    /** La forma de `switch-user`, para instalarla con el MISMO código de «Cambiar usuario». */
    fun comoLogin() = LoginResponse(success, accessToken, refreshToken, user, message, selectedVenueId, pinVersion, credencialDeRelevo)
}

/** Bloqueo de pantalla (hz:5e806e4b): aprender el PIN de quien tiene la sesión (la franja). */
@Serializable
data class AprenderPinRequest(val pin: String) {
    override fun toString() = "AprenderPinRequest()"   // el PIN no
}

@Serializable
data class AprenderPinResponse(val pinVersion: String? = null, val credencialDeRelevo: String? = null)

/** hz:45c542ef:D4 · De quienes esta caja deja entrar sin internet, cuáles siguen trabajando aquí con ese mismo PIN. */
@Serializable
data class RelevoVigentesRequest(val personas: List<PersonaDeLaCaja>)

@Serializable
data class PersonaDeLaCaja(val staffId: String, val pinVersion: String)

/** [personas] sin valor de fábrica: una respuesta que no la trae no es del SERVIDOR, y no debe leerse como «ya no queda nadie». */
@Serializable
data class RelevoVigentesResponse(val personas: List<PersonaVigente>)

@Serializable
data class PersonaVigente(val pinVersion: String, val user: UserData)
