package com.avoqado.pos.core.data.local

import android.content.SharedPreferences

/**
 * hz:fb957f68:D2: los vales que ya existen y cuyo papel no se ha confirmado, por sucursal (`valesSinPapel_<venueId>`). Es el ÚNICO
 * lugar: el vale entra al confirmarlo el SERVIDOR, antes de imprimir, y sale por SU número cuando su papel sale o ya no sirve. Cerrar
 * el aviso o volver a intentarlo no lo mueve (Codex r1: con un «activo» aparte, un disco que falla a medias o dos pantallas vivas
 * perdían uno vigente u ofrecían uno ya impreso).
 */
internal object ValesSinPapel {
    /** Los de versiones anteriores: uno solo para todo el aparato. Se leen como parte de la lista de su sucursal y ya no se escriben. */
    private const val CODIGO_VIEJO = "pendingAreaTicketPrintCode"
    private const val SUCURSAL_VIEJA = "pendingAreaTicketPrintVenueId"
    private fun clave(venueId: String) = "valesSinPapel_$venueId"

    fun leer(prefs: SharedPreferences, venueId: String): List<String> =
        (atendidos(prefs, venueId).keys + listOfNotNull(viejo(prefs, venueId))).toList()

    /** Cada vale y cuándo se atendió aquí por última vez (entró a la lista o se cerró su aviso). En disco: `código:milisegundos,…`. */
    fun atendidos(prefs: SharedPreferences, venueId: String): Map<String, Long?> =
        prefs.getString(clave(venueId), null).orEmpty().split(",").filter { it.isNotBlank() }
            .associate { it.substringBefore(':') to it.substringAfter(':', "").toLongOrNull() }

    /** Sin sucursal anotada no se sabe de cuál es: se ofrece en todas, como lo hacía la versión que lo guardó. */
    private fun viejo(prefs: SharedPreferences, venueId: String): String? = prefs.getString(CODIGO_VIEJO, null)
        ?.takeIf { prefs.getString(SUCURSAL_VIEJA, null).let { suya -> suya.isNullOrBlank() || suya == venueId } }

    /**
     * En UN `commit()`: [codigo] entra al final de la lista de [venueId], junto con lo que ponga [ademas]. `false` = no quedó nada, y la
     * memoria vuelve a lo que decía de [llaves] (en ANDROID cambia aunque el disco falle; Codex r4 #3 de vales-ciclo).
     */
    fun agregar(
        prefs: SharedPreferences, venueId: String, codigo: String, llaves: List<String> = emptyList(),
        ademas: SharedPreferences.Editor.() -> Unit = {},
    ): Boolean {
        val antes = (llaves + clave(venueId) + CODIGO_VIEJO + SUCURSAL_VIEJA).associateWith { prefs.getString(it, null) }
        val ok = prefs.edit().escribir(prefs, venueId, leer(prefs, venueId) - codigo + codigo, atendidoAhora = codigo).apply(ademas).commit()
        if (!ok) prefs.edit().apply { antes.forEach { (k, v) -> if (v == null) remove(k) else putString(k, v) } }.commit()
        return ok
    }

    /** Quita sólo [codigo], dentro del `commit()` de quien llama. */
    fun quitar(editor: SharedPreferences.Editor, prefs: SharedPreferences, venueId: String, codigo: String): SharedPreferences.Editor =
        editor.escribir(prefs, venueId, leer(prefs, venueId) - codigo)

    private fun SharedPreferences.Editor.escribir(
        prefs: SharedPreferences, venueId: String, codigos: List<String>, atendidoAhora: String? = null,
    ): SharedPreferences.Editor {
        // El viejo sin sucursal se queda donde está hasta que salga: la lista de ésta podría no ser la suya (Codex r2 #4).
        val sinSucursal = viejo(prefs, venueId)?.takeIf { it in codigos && prefs.getString(SUCURSAL_VIEJA, null).isNullOrBlank() }
        if (viejo(prefs, venueId) != null && sinSucursal == null) remove(CODIGO_VIEJO).remove(SUCURSAL_VIEJA) // ya va en la lista
        val suyos = codigos - setOfNotNull(sinSucursal)
        val atendidos = atendidos(prefs, venueId) - setOfNotNull(atendidoAhora)
        val texto = suyos.joinToString(",") { "$it:${atendidos[it] ?: System.currentTimeMillis()}" }
        return if (suyos.isEmpty()) remove(clave(venueId)) else putString(clave(venueId), texto)
    }
}
