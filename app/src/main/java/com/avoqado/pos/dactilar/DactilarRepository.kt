package com.avoqado.pos.dactilar

import android.util.Log
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.network.RespuestaProhibida
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import retrofit2.Response
import javax.inject.Inject
import javax.inject.Singleton

/** Lo que contestó el SERVIDOR a una ruta de huella, ya leído (hz:45c542ef:D1). */
sealed interface RespuestaDactilar<out T> {
    data class Bien<T>(val valor: T) : RespuestaDactilar<T>

    /** Un 4xx: [code] es el `HUELLA_*` del SERVIDOR (o `HTTP_<n>` si no trajo) y [mensaje] su `message`, que se enseña tal cual. */
    data class Rechazo(val code: String, val mensaje: String) : RespuestaDactilar<Nothing>

    /** Sin conexión, tiempo agotado, 5xx (también `HUELLA_REINTENTA`) o un 403 que no es nuestro: no se sabe si llegó; se reintenta igual. */
    data object SinRed : RespuestaDactilar<Nothing>

    /** 403 de la API: falta el permiso, o la autorización del gerente venció o ya se gastó. */
    data object SinPermiso : RespuestaDactilar<Nothing>
}

/** Si esta caja reconoce dedos en la sucursal de la sesión. */
sealed interface EstadoDeLaCaja {
    /** Todavía no se sabe (el almacén no se ha podido leer). */
    data object Desconocida : EstadoDeLaCaja
    data object SinActivar : EstadoDeLaCaja
    data object Activada : EstadoDeLaCaja

    /** El SERVIDOR no tiene su llave de huellas: nadie registra ni reconoce hasta que conteste bien otra vez. */
    data object NoDisponible : EstadoDeLaCaja
}

// MARK: - Lo que viaja (los nombres de los campos son los del SERVIDOR, al pie)

/** El aviso que la persona lee antes de registrar su dedo; «Empezar» manda su [version] y su [sha256]. */
@Serializable
data class PermisoDeHuella(val version: String, val texto: String, val sha256: String)

@Serializable
data class AltaEmpezada(val llave: String, val revision: String, val venceAt: String, val version: Int) {
    override fun toString() = "AltaEmpezada(revision=$revision, venceAt=$venceAt, version=$version)"   // la llave no
}

@Serializable
data class AltaGuardada(
    val staffVenueId: String,
    val staffId: String,
    val revision: String,
    val cambio: Int,
    val version: Int,
    val yaEstaba: Boolean = false,
)

/** `sinCambios` (ya tiene la [version] del SERVIDOR) o la lista entera, con el [total] que el SERVIDOR contó. */
@Serializable
data class ListaDeHuellas(
    val version: Int,
    val sinCambios: Boolean = false,
    val total: Int = 0,
    val huellas: List<HuellaDeLaSucursal> = emptyList(),
)

@Serializable
data class PersonaParaRegistrar(
    val staffVenueId: String,
    val nombre: String,
    val rol: String,
    val tieneHuella: Boolean,
    val revision: String? = null,
    /** [rol] como lo llama el negocio (hz:2d212ea6:D3). Un SERVIDOR viejo no lo manda. */
    val rolNombre: String? = null,
)

@Serializable
data class PaginaDePersonas(val personas: List<PersonaParaRegistrar>, val total: Int, val pagina: Int)

/** `quitada: false` trae su `motivo`: `ya-no-estaba` o `cambio`. */
@Serializable
data class Quitada(val quitada: Boolean, val motivo: String? = null)

@Serializable
data class CajaActivada(val activadaAt: String, val secreto: String) {
    override fun toString() = "CajaActivada(activadaAt=$activadaAt)"   // el secreto no
}

@Serializable
data class EmpezarAltaBody(
    val staffVenueId: String,
    val pinDeLaPersona: String,
    val consentimientoVersion: String,
    val consentimientoSha256: String,
) {
    override fun toString() = "EmpezarAltaBody(staffVenueId=$staffVenueId, consentimientoVersion=$consentimientoVersion)"   // el PIN no
}

@Serializable
data class GuardarAltaBody(val llave: String, val formato: String, val plantillas: List<String>, val versionComparada: Int) {
    override fun toString() = "GuardarAltaBody(formato=$formato, plantillas=${plantillas.size}, versionComparada=$versionComparada)"
}

@Serializable
private class ErrorDelServidor(val message: String? = null, val code: String? = null)

/**
 * La caja habla con el SERVIDOR (hz:45c542ef:D1): activarse, bajar la lista de la sucursal, registrar un dedo en dos pasos y
 * quitarlo. Todo es en línea a propósito: nada se encola (reconocer un dedo es local y no pasa por aquí).
 *
 * - Es el ÚNICO que escribe el secreto de la caja (`caja:<venueId>`), y lo manda en `X-Dactilar-Caja` en todas las rutas menos al
 *   activar. Leer-comparar-escribir el secreto va de uno en uno ([secretos]): un rechazo tardío no borra el de una activación nueva.
 * - Los rechazos de la caja se atienden AQUÍ, una vez para todas las rutas, y sólo si la petición salió con el almacén disponible y
 *   en la misma época (cambiar de sucursal o cerrar la sesión la suben: un rechazo de antes no toca lo de ahora):
 *   `HUELLA_APARATO` ⇒ vacía lista y cajita y borra el secreto que se mandó; `HUELLA_NO_DISPONIBLE` ⇒ vacía lista y cajita y CONSERVA
 *   el secreto (la activación vive en el SERVIDOR) hasta que una ruta conteste bien.
 * - [caja] lo escribe sólo él: con secreto, [EstadoDeLaCaja.Activada] (también al abrir sin red); sin él, [EstadoDeLaCaja.SinActivar].
 */
@Singleton
class DactilarRepository internal constructor(
    private val api: ApiService,
    private val almacen: AlmacenDactilar,
    /** Lo más que espera [guardarAlta] (las pruebas lo acortan). */
    private val plazoDeGuardarMs: Long = PLAZO_DE_GUARDAR_MS,
    /** La sucursal de la sesión ahora: una respuesta de otra sucursal no escribe nada (Codex windows r1 #4). */
    private val sucursalDeLaSesion: () -> String?,
) {
    @Inject
    constructor(api: ApiService, almacen: AlmacenDactilar, sesion: SecureStorage) : this(api, almacen, PLAZO_DE_GUARDAR_MS, { sesion.venueId })

    private val _caja = MutableStateFlow<EstadoDeLaCaja>(EstadoDeLaCaja.Desconocida)
    val caja: StateFlow<EstadoDeLaCaja> = _caja.asStateFlow()

    private val secretos = Mutex()

    /** Una activación a la vez, también desde dos aperturas de la página (Codex windows r1 #8). */
    private val activaciones = Mutex()

    /** El último rechazo fue `HUELLA_NO_DISPONIBLE` y nadie ha contestado bien desde entonces. */
    @Volatile
    private var servidorSinHuellas = false

    private fun secreto(venueId: String): String? = almacen.leer(LlavesDactilares.caja(venueId))

    fun estaActivada(venueId: String): Boolean = secreto(venueId) != null

    /** [venueId] sigue siendo la sucursal de la sesión. Lo que llega de otra (el sondeo de la anterior) no escribe nada. */
    fun esDeLaSesion(venueId: String): Boolean = sucursalDeLaSesion() == venueId

    /** Pone [caja] al día con lo guardado para [venueId], si es la sucursal de la sesión. Con el almacén sin abrir no se sabe: no cambia. */
    fun revisarCaja(venueId: String) {
        if (!esDeLaSesion(venueId) || !almacen.disponible) return
        _caja.value = when {
            servidorSinHuellas -> EstadoDeLaCaja.NoDisponible
            estaActivada(venueId) -> EstadoDeLaCaja.Activada
            else -> EstadoDeLaCaja.SinActivar
        }
    }

    /**
     * El SERVIDOR le da a esta caja un secreto nuevo (el anterior deja de valer). Con el almacén sin abrir ni se pide: el secreto nuevo
     * no se podría guardar y la caja se quedaría sin ninguno. El secreto se guarda aunque la sesión haya cambiado mientras tanto: la
     * activación ya quedó en el SERVIDOR y sólo esta caja lo tiene. Van de una en una: con dos en vuelo, la respuesta tardía de la
     * primera pisaba el secreto de la segunda, el único que el SERVIDOR reconoce. Ya con su turno, la petición y el guardado del secreto no
     * se cortan si se cancela quien llamó (la página se cerró): el SERVIDOR pudo emitir el secreto nuevo y el anterior ya no vale.
     */
    suspend fun activarCaja(venueId: String, override: String?): RespuestaDactilar<Unit> =
        activaciones.withLock { withContext(NonCancellable) { activarYa(venueId, override) } }

    private suspend fun activarYa(venueId: String, override: String?): RespuestaDactilar<Unit> {
        almacen.terminarElVaciado()   // un vaciado que el disco no dejó hacer se reintenta antes de rendirse (Codex windows r2 #4)
        if (!almacen.disponible) return NO_SE_PUDO_GUARDAR
        val epoca = almacen.epoca()
        return when (val r = llamar(venueId, mandarSecreto = false) { api.activarCajaDactilar(venueId, override) }) {
            is RespuestaDactilar.Bien -> {
                val guardado = secretos.withLock { almacen.escribir(LlavesDactilares.caja(venueId), r.valor.secreto) }
                if (!guardado) return NO_SE_PUDO_GUARDAR
                if (almacen.epoca() == epoca) revisarCaja(venueId)
                RespuestaDactilar.Bien(Unit)
            }
            is RespuestaDactilar.Rechazo -> r
            RespuestaDactilar.SinRed -> RespuestaDactilar.SinRed
            RespuestaDactilar.SinPermiso -> RespuestaDactilar.SinPermiso
        }
    }

    suspend fun permiso(venueId: String, staffVenueId: String): RespuestaDactilar<PermisoDeHuella> =
        llamar(venueId) { api.permisoDactilar(venueId, it, staffVenueId) }

    /** [permiso] es el que se le enseñó a la persona: viajan su versión y su sha256, nunca una versión escrita a mano. */
    suspend fun empezarAlta(
        venueId: String,
        staffVenueId: String,
        pin: String,
        permiso: PermisoDeHuella,
        override: String?,
    ): RespuestaDactilar<AltaEmpezada> = llamar(venueId) {
        api.empezarAltaDactilar(venueId, it, override, EmpezarAltaBody(staffVenueId, pin, permiso.version, permiso.sha256))
    }

    /**
     * Reintentar con la misma [llave] y las mismas [plantillas] es seguro: si ya se guardó, contesta lo guardado. Por eso se rinde rápido
     * como la ruta del dinero (regla offline §2.5): a los [plazoDeGuardarMs] sin respuesta es [RespuestaDactilar.SinRed] y la página
     * ofrece «Reintentar» (sesión del dedo, 9-dic: «Guardando…» esperaba ~30 s con el SERVIDOR colgado).
     */
    suspend fun guardarAlta(
        venueId: String,
        llave: String,
        plantillas: List<String>,
        versionComparada: Int,
    ): RespuestaDactilar<AltaGuardada> = llamar(venueId, plazoMs = plazoDeGuardarMs) {
        api.guardarAltaDactilar(venueId, it, GuardarAltaBody(llave, ParametrosDactilares.FORMATO, plantillas, versionComparada))
    }

    suspend fun huellas(venueId: String, version: Int): RespuestaDactilar<ListaDeHuellas> =
        llamar(venueId) { api.huellasDactilares(venueId, it, version) }

    suspend fun personas(venueId: String, buscar: String?, pagina: Int): RespuestaDactilar<PaginaDePersonas> =
        llamar(venueId) { api.personasDactilares(venueId, it, buscar?.takeIf { b -> b.isNotBlank() }, pagina) }

    suspend fun quitar(venueId: String, staffVenueId: String, revision: String, override: String?): RespuestaDactilar<Quitada> =
        llamar(venueId) { api.quitarDactilar(venueId, staffVenueId, revision, it, override) }

    // MARK: - Una sola puerta para las siete rutas

    /**
     * [peticion] recibe el secreto de la caja (null al activar, o si esta caja no tiene uno). Con [plazoMs], lo que tarde más es
     * [RespuestaDactilar.SinRed] (la petición se cancela; sólo para rutas que se pueden repetir sin daño).
     */
    private suspend fun <T> llamar(
        venueId: String,
        mandarSecreto: Boolean = true,
        plazoMs: Long? = null,
        peticion: suspend (String?) -> Response<T>,
    ): RespuestaDactilar<T> {
        val disponible = almacen.disponible
        val epoca = almacen.epoca()   // DESPUÉS de mirar si está disponible: abrir el archivo puede subirla
        val secreto = if (mandarSecreto) secreto(venueId) else null
        val respuesta = try {
            if (plazoMs == null) {
                peticion(secreto)
            } else {
                withTimeoutOrNull(plazoMs) { peticion(secreto) } ?: run {
                    Log.w(TAG, "Huella sin respuesta del SERVIDOR en $plazoMs ms")
                    return RespuestaDactilar.SinRed
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Huella sin respuesta del SERVIDOR (${e.javaClass.simpleName})")   // nunca el mensaje: podría traer el cuerpo
            return RespuestaDactilar.SinRed
        }
        val mismaEpoca = disponible && almacen.epoca() == epoca
        if (respuesta.isSuccessful) {
            val cuerpo = respuesta.body() ?: return RespuestaDactilar.SinRed
            if (mismaEpoca) {
                servidorSinHuellas = false
                revisarCaja(venueId)
            }
            return RespuestaDactilar.Bien(cuerpo)
        }
        val codigo = respuesta.code()
        val texto = try {
            respuesta.errorBody()?.string().orEmpty()   // Retrofit ya lo trae en memoria
        } catch (e: Exception) {
            ""
        }
        if (codigo >= 500) return RespuestaDactilar.SinRed
        if (codigo == 403) return if (RespuestaProhibida.esDenegacionPropia(texto)) RespuestaDactilar.SinPermiso else RespuestaDactilar.SinRed
        val error = try {
            json.decodeFromString<ErrorDelServidor>(texto)
        } catch (e: Exception) {
            null
        }
        val rechazo = RespuestaDactilar.Rechazo(error?.code ?: "HTTP_$codigo", error?.message ?: TEXTO_GENERICO)
        if (disponible && (rechazo.code == HUELLA_APARATO || rechazo.code == HUELLA_NO_DISPONIBLE)) {
            alRechazarLaCaja(venueId, rechazo.code, secreto, epoca)
        }
        return rechazo
    }

    /**
     * Sólo si la época sigue siendo la de cuando salió la petición (misma sesión del aparato y misma sucursal) y [venueId] es la sucursal
     * de la sesión: el sondeo de la anterior pudo preguntar ya con la época nueva (Codex windows r1 #4) y no vacía lo de ésta.
     */
    private suspend fun alRechazarLaCaja(venueId: String, code: String, enviado: String?, epoca: Long) = secretos.withLock {
        if (almacen.epoca() != epoca || !esDeLaSesion(venueId)) return@withLock
        // Rechazó las huellas de esta caja, no a su gente: el reloj checador la sigue conociendo sin internet (hz:45c542ef:D4).
        val delChecador = almacen.leer(LlavesDactilares.checador(venueId))
        almacen.vaciar()
        delChecador?.let { almacen.escribirEnEpoca(almacen.epoca(), LlavesDactilares.checador(venueId), it) }
        if (code == HUELLA_NO_DISPONIBLE) {
            servidorSinHuellas = true
            _caja.value = EstadoDeLaCaja.NoDisponible
            return@withLock
        }
        servidorSinHuellas = false   // la caja ya no está activada: «Activar en esta caja» dice lo que sigue
        val guardado = secreto(venueId)
        if (enviado != null && guardado == enviado) almacen.escribir(LlavesDactilares.caja(venueId), null)
        // Si mientras viajaba otra activación dejó un secreto nuevo, ése sí vale.
        _caja.value = if (guardado != null && guardado != enviado) EstadoDeLaCaja.Activada else EstadoDeLaCaja.SinActivar
    }

    companion object {
        const val ENCABEZADO_CAJA = "X-Dactilar-Caja"
        const val HUELLA_APARATO = "HUELLA_APARATO"
        const val HUELLA_NO_DISPONIBLE = "HUELLA_NO_DISPONIBLE"

        /** Lo que no se pudo guardar en esta computadora (el almacén): el mismo aviso que enseña «Lector de huellas». */
        val NO_SE_PUDO_GUARDAR = RespuestaDactilar.Rechazo(
            "SIN_ALMACEN",
            "No pude guardar las huellas en esta computadora. Mientras, entren con su PIN.",
        )

        /** Como la ruta del dinero: 15 s en total (regla offline §2.5). */
        const val PLAZO_DE_GUARDAR_MS = 15_000L

        private const val TEXTO_GENERICO = "No se pudo completar. Intenta otra vez."
        private const val TAG = "DactilarRepository"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
