package com.avoqado.pos.dactilar

import android.util.Log
import com.avoqado.pos.dactilar.ParametrosDactilares.FORMATO
import com.avoqado.pos.dactilar.ParametrosDactilares.MARGEN_SOBRE_EL_SEGUNDO
import com.avoqado.pos.dactilar.ParametrosDactilares.UMBRAL_IDENTIFICAR
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/** Una huella de la sucursal tal como la reparte el SERVIDOR: las plantillas van en base64 y sólo sirven en su [formato]. */
@Serializable
data class HuellaDeLaSucursal(
    val staffVenueId: String,
    val staffId: String,
    val nombre: String,
    val rol: String,
    val revision: String,
    val formato: String,
    val plantillas: List<String>,
    /** [rol] como lo llama el negocio (hz:2d212ea6:D3). Un SERVIDOR viejo o la lista ya guardada no lo traen. */
    val rolNombre: String? = null,
) {
    /** Ni las plantillas ni el nombre salen por un log o un mensaje de prueba: sólo con qué se reconoce y cuántas son. */
    override fun toString() = "HuellaDeLaSucursal(staffVenueId=$staffVenueId, revision=$revision, formato=$formato, plantillas=${plantillas.size})"
}

sealed interface Identificacion {
    data class Persona(val huella: HuellaDeLaSucursal) : Identificacion {
        override fun toString() = "Persona(staffVenueId=${huella.staffVenueId})"
    }

    /** Nadie parecida con seguridad: se pide el PIN. */
    data object NoReconocida : Identificacion

    /** Dos personas igual de parecidas: no se adivina, se pide el PIN. */
    data object Empate : Identificacion
}

sealed interface EstadoDeLaLista {
    data object Bien : EstadoDeLaLista

    /** La lista no quedó en el disco de esta computadora: no se usa y entran con su PIN. */
    data object NoSePudoGuardar : EstadoDeLaLista
}

/** La versión y la lista de una sola lectura: lo que se compara y la versión que se manda al SERVIDOR salen de la misma foto. */
data class FotoDeLaLista(val version: Int, val huellas: List<HuellaDeLaSucursal>) {
    override fun toString() = "FotoDeLaLista(version=$version, huellas=${huellas.size})"
}

/**
 * La lista de huellas de la sucursal en ESTA caja (hz:45c542ef:D1): se baja del SERVIDOR, se guarda en el almacén del aparato (con
 * su versión, en una sola escritura) y se usa sin red. Reconocer un dedo es comparar contra ella, aquí, y nada más.
 *
 * Nunca lanza hacia los teclados. Si la lista nueva no queda en el disco, la de memoria queda VACÍA (nadie entra con el dedo; el
 * SERVIDOR no la da por entregada porque la versión vuelve a 0) y [estado] lo dice. Una escritura sólo vale en la época con que
 * empezó (ver [AlmacenDactilar]); si el almacén se vacía, la memoria de aquí se suelta en la siguiente lectura.
 */
@Singleton
class HuellasDeLaSucursal @Inject constructor(
    private val almacen: AlmacenDactilar,
    private val comparador: ComparadorDeHuellas,
    private val cajita: CajitaDePines,
) {
    private class PersonaLeida(val huella: HuellaDeLaSucursal, val plantillas: List<ByteArray>)

    private class Foto(val version: Int, val personas: List<PersonaLeida>) {
        val huellas: List<HuellaDeLaSucursal> = personas.map { it.huella }
    }

    /** Lo que va al disco: la versión y la lista JUNTAS, para que una caja nunca tenga una versión con la lista de otra. */
    @Serializable
    private class ListaGuardada(val version: Int, val huellas: List<HuellaDeLaSucursal>)

    // ponytail: un solo candado; una escritura lenta (un antivirus que sostiene el archivo, ≤ 2.5 s) detiene a quien lee. Se separa si se mide.
    private val candado = Any()
    private val memoria = HashMap<String, Foto>()   // por sucursal, de la época `epocaDeLaMemoria`
    private var epocaDeLaMemoria = Long.MIN_VALUE
    private var avisoPorAlmacen = false   // el aviso de [estado] es porque el almacén no está disponible (se apaga cuando vuelva)

    private val _estado = MutableStateFlow<EstadoDeLaLista>(EstadoDeLaLista.Bien)
    val estado: StateFlow<EstadoDeLaLista> = _estado.asStateFlow()

    private val _cambios = MutableStateFlow(0)

    /** Sube cada vez que lo que devuelve [de] puede haber cambiado (en cualquier sucursal): quien pinta algo según la lista la vuelve a leer. */
    val cambios: StateFlow<Int> = _cambios.asStateFlow()

    fun de(venueId: String): List<HuellaDeLaSucursal> = fotoSegura(venueId).huellas

    /** 0 si no hay lista. */
    fun version(venueId: String): Int = fotoSegura(venueId).version

    fun foto(venueId: String): FotoDeLaLista = fotoSegura(venueId).let { FotoDeLaLista(it.version, it.huellas) }

    /**
     * Guarda la lista que bajó del SERVIDOR. Sólo si [version] es mayor que la que ya hay, si [total] (lo que el SERVIDOR contó)
     * es lo que llegó (si no, la lista está incompleta y no se sella como al día) y si [epoca] sigue siendo la del aparato.
     * true si quedó en el disco y en memoria.
     */
    fun reemplazar(venueId: String, version: Int, huellas: List<HuellaDeLaSucursal>, total: Int, epoca: Long): Boolean =
        synchronized(candado) {
            try {
                intentarReemplazar(venueId, version, huellas, total, epoca)
            } catch (e: Exception) {
                Log.e(TAG, "La lista de huellas falló al reemplazarse (${e.javaClass.simpleName})")
                noSePudoGuardar(venueId)
                false
            }
        }

    private fun intentarReemplazar(venueId: String, version: Int, huellas: List<HuellaDeLaSucursal>, total: Int, epoca: Long): Boolean {
        if (version <= fotoActual(venueId).version) return false
        if (total != huellas.size) return false
        if (epoca != almacen.epoca()) return false

        val (nueva, saltadas) = construir(version, huellas)
        if (saltadas > 0) Log.w(TAG, "Se saltaron $saltadas huella(s) que esta caja no puede leer")   // sólo la cuenta, nunca su contenido
        val texto = json.encodeToString(ListaGuardada(nueva.version, nueva.huellas))
        if (!almacen.escribirEnEpoca(epoca, LlavesDactilares.lista(venueId), texto)) {
            if (almacen.epoca() == epoca) noSePudoGuardar(venueId)   // si la época cambió, un vaciado se atravesó: no es un fallo del disco
            return false
        }
        memoria[venueId] = nueva
        avisoPorAlmacen = false
        _estado.value = EstadoDeLaLista.Bien
        _cambios.value++
        cajita.podar(venueId, nueva.huellas.associate { it.staffVenueId to it.revision })
        return true
    }

    /**
     * El PIN de la «Primera vez» se guarda sólo si la lista vigente TODAVÍA trae [huella] con su revisión (Codex windows r2 #2: una baja
     * que llegó mientras la persona tecleaba). Bajo el mismo candado que [reemplazar], que poda la cajita: no se cuela entre mirar y guardar.
     */
    fun guardarPinSiSigue(venueId: String, huella: HuellaDeLaSucursal, pin: String, quienEntro: QuienEntro, epoca: Long) =
        synchronized(candado) {
            val sigue = try {
                fotoActual(venueId).huellas.any { it.staffVenueId == huella.staffVenueId && it.revision == huella.revision }
            } catch (e: Exception) {
                false
            }
            if (sigue) cajita.guardarSiEsSuyo(venueId, huella, pin, quienEntro, epoca)
        }

    /** Persona por persona: su puntaje es el MEJOR contra sus plantillas. Compara sólo con la lista de [venueId]. */
    fun identificar(venueId: String, sonda: ByteArray): Identificacion {
        val personas = fotoSegura(venueId).personas   // la foto no cambia: se compara fuera del candado
        if (personas.isEmpty()) return Identificacion.NoReconocida
        val contraLaSonda = try {
            comparador.contra(sonda)   // una vez para toda la lista
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo preparar el dedo (${e.javaClass.simpleName})")
            return Identificacion.NoReconocida
        }
        var fallas = 0
        val puntajes = personas.map { persona ->
            val mejor = persona.plantillas.maxOf { plantilla ->
                try {
                    contraLaSonda(plantilla)
                } catch (e: Exception) {
                    fallas++   // una plantilla dañada no tumba a las demás ni a esta persona
                    0.0
                }
            }
            persona to mejor
        }.sortedByDescending { it.second }
        if (fallas > 0) Log.w(TAG, "$fallas comparación(es) de huellas fallaron")

        val (primera, mejor) = puntajes[0]
        val segundo = puntajes.getOrNull(1)?.second
        // Sólo números (sesión del dedo, 9-dic): sin esto no se sabía si un «no te reconocí» era el dedo mal puesto o el umbral.
        Log.i(TAG, "Identificar: mejor %.1f · segundo %s · %d persona(s)".format(mejor, segundo?.let { "%.1f".format(it) } ?: "-", personas.size))
        return when {
            mejor < UMBRAL_IDENTIFICAR -> Identificacion.NoReconocida
            segundo == null || mejor - segundo >= MARGEN_SOBRE_EL_SEGUNDO -> Identificacion.Persona(primera.huella)
            segundo >= UMBRAL_IDENTIFICAR -> Identificacion.Empate
            else -> Identificacion.NoReconocida
        }
    }

    // -- memoria y disco --

    private fun fotoSegura(venueId: String): Foto = synchronized(candado) {
        try {
            fotoActual(venueId)
        } catch (e: Exception) {
            Log.e(TAG, "La lista de huellas no se pudo leer (${e.javaClass.simpleName})")
            VACIA
        }
    }

    /**
     * Con el candado tomado. Si el almacén se vació desde la última vez (otra época), lo que había en memoria ya no es de nadie. Si
     * el almacén no está disponible (no abre, o un vaciado no llegó al disco y lo viejo sigue ahí) no hay lista y [estado] lo dice;
     * eso no se recuerda: en cuanto vuelva, se lee de él.
     */
    private fun fotoActual(venueId: String): Foto {
        val epoca = almacen.epoca()
        if (epoca != epocaDeLaMemoria) {
            memoria.clear()
            epocaDeLaMemoria = epoca
            avisoPorAlmacen = false
            _estado.value = EstadoDeLaLista.Bien   // el aviso era de una lista que ya no existe
            _cambios.value++
        }
        if (!almacen.disponible) {
            if (!avisoPorAlmacen) _cambios.value++
            avisoPorAlmacen = true
            _estado.value = EstadoDeLaLista.NoSePudoGuardar
            return VACIA
        }
        if (avisoPorAlmacen) {
            avisoPorAlmacen = false
            _estado.value = EstadoDeLaLista.Bien
            _cambios.value++
        }
        return memoria.getOrPut(venueId) { leerDelAlmacen(venueId) }
    }

    private fun noSePudoGuardar(venueId: String) {
        memoria[venueId] = VACIA   // lo que hubiera en el disco no se vuelve a leer en esta época
        _estado.value = EstadoDeLaLista.NoSePudoGuardar
        _cambios.value++
    }

    private fun leerDelAlmacen(venueId: String): Foto {
        val texto = almacen.leer(LlavesDactilares.lista(venueId)) ?: return VACIA
        val guardada = try {
            json.decodeFromString<ListaGuardada>(texto)
        } catch (e: Exception) {
            Log.w(TAG, "La lista de huellas guardada no se pudo leer (${e.javaClass.simpleName}): se baja otra vez")
            return VACIA
        }
        return construir(guardada.version, guardada.huellas).first
    }

    /** La foto con lo que esta caja puede leer, y cuántas filas se saltaron. */
    private fun construir(version: Int, huellas: List<HuellaDeLaSucursal>): Pair<Foto, Int> {
        val personas = huellas.mapNotNull(::personaDe)
        return Foto(version, personas) to huellas.size - personas.size
    }

    /** null si el formato no es el de esta caja o alguna plantilla no se puede leer: esa persona entra con su PIN. */
    private fun personaDe(huella: HuellaDeLaSucursal): PersonaLeida? {
        if (huella.formato != FORMATO || huella.plantillas.isEmpty()) return null
        val plantillas = try {
            huella.plantillas.map { Base64.getDecoder().decode(it) }
        } catch (e: IllegalArgumentException) {
            return null
        }
        return if (plantillas.any { it.isEmpty() }) null else PersonaLeida(huella, plantillas)
    }

    private companion object {
        const val TAG = "HuellasDeLaSucursal"
        val json = Json { ignoreUnknownKeys = true }
        val VACIA = Foto(0, emptyList())
    }
}
