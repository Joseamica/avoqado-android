package com.avoqado.pos.dactilar

import com.avoqado.pos.dactilar.ParametrosDactilares.TOMAS
import com.avoqado.pos.dactilar.ParametrosDactilares.TOQUES_MAXIMOS
import com.avoqado.pos.dactilar.ParametrosDactilares.UMBRAL_ENTRE_TOMAS

/**
 * Junta las tomas de un dedo para registrarlo (hz:45c542ef:D1). Una toma entra si da ≥ [UMBRAL_ENTRE_TOMAS] contra TODAS las
 * ya aceptadas; con [TOMAS] aceptadas está [Paso.Lista], y al llegar a [TOQUES_MAXIMOS] sin juntarlas, [Paso.SinSuerte].
 * Uno por registro: para volver a empezar se crea otro.
 */
class RegistroDeTomas(private val comparador: ComparadorDeHuellas) {
    sealed interface Paso {
        data class Otra(val llevas: Int) : Paso
        data object NoCoincide : Paso
        data class Lista(val plantillas: List<ByteArray>) : Paso
        data object SinSuerte : Paso
    }

    private val aceptadas = mutableListOf<ByteArray>()
    private var toques = 0

    /** El peor parecido de la última toma contra las ya aceptadas (null: ilegible o la primera). Sólo para la bitácora: un número, nunca la huella. */
    var ultimoMinimo: Double? = null
        private set

    /** [plantilla] null: una toma que no pasó la prueba de calidad. No entra, pero cuenta para el tope (Codex windows r1 #9). */
    fun agregar(plantilla: ByteArray?): Paso {
        toques++
        ultimoMinimo = plantilla?.let { p -> comparador.contra(p).let { contraLaToma -> aceptadas.minOfOrNull { contraLaToma(it) } } }
        val entra = plantilla != null && (ultimoMinimo ?: UMBRAL_ENTRE_TOMAS) >= UMBRAL_ENTRE_TOMAS
        if (entra && plantilla != null) aceptadas += plantilla
        return when {
            aceptadas.size >= TOMAS -> Paso.Lista(aceptadas.toList())
            toques >= TOQUES_MAXIMOS -> Paso.SinSuerte
            entra -> Paso.Otra(aceptadas.size)
            else -> Paso.NoCoincide
        }
    }
}
