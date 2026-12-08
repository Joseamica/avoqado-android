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

    /** [plantilla] null: una toma que no pasó la prueba de calidad. No entra, pero cuenta para el tope (Codex windows r1 #9). */
    fun agregar(plantilla: ByteArray?): Paso {
        toques++
        val entra = plantilla != null && comparador.contra(plantilla).let { contraLaToma ->
            aceptadas.all { contraLaToma(it) >= UMBRAL_ENTRE_TOMAS }
        }
        if (entra && plantilla != null) aceptadas += plantilla
        return when {
            aceptadas.size >= TOMAS -> Paso.Lista(aceptadas.toList())
            toques >= TOQUES_MAXIMOS -> Paso.SinSuerte
            entra -> Paso.Otra(aceptadas.size)
            else -> Paso.NoCoincide
        }
    }
}
