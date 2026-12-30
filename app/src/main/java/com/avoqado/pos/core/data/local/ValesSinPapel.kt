package com.avoqado.pos.core.data.local

import android.content.SharedPreferences

/**
 * hz:fb957f68:D2: los vales que ya existen y cuyo papel no salió, por sucursal (`valesSinPapel_<venueId>`). Aparte está el que se está
 * imprimiendo ahora ([CODIGO] y [SUCURSAL]), que es el del aviso; aquí esperan los demás. Antes sólo existía ése: cerrar el aviso
 * lo dejaba sin salida hasta reabrir la app, y el siguiente vale lo pisaba.
 */
internal object ValesSinPapel {
    const val CODIGO = "pendingAreaTicketPrintCode"
    const val SUCURSAL = "pendingAreaTicketPrintVenueId"
    private fun clave(venueId: String) = "valesSinPapel_$venueId"

    fun leer(prefs: SharedPreferences, venueId: String): List<String> =
        prefs.getString(clave(venueId), null)?.split(",")?.filter { it.isNotBlank() }.orEmpty()

    /**
     * En UN `commit()`: el que se estaba imprimiendo pasa a la lista de SU sucursal y [abrir] (si viene) sale de la de [venueId] y
     * toma su lugar. Si el disco no lo acepta, en WINDOWS todo queda como estaba.
     */
    fun mover(prefs: SharedPreferences, venueId: String, abrir: String?): Boolean {
        val anterior = prefs.getString(CODIGO, null)
        if (anterior == null && abrir == null) return true
        val listas = mutableMapOf<String, List<String>>()
        if (abrir != null) listas[venueId] = leer(prefs, venueId) - abrir
        if (anterior != null && anterior != abrir) {
            // Sin sucursal anotada (versión vieja) es de la actual, como al ofrecerlo.
            val suya = prefs.getString(SUCURSAL, null) ?: venueId
            listas[suya] = (listas[suya] ?: leer(prefs, suya)) - anterior + anterior
        }
        val editor = prefs.edit()
        listas.forEach { (sucursal, codigos) -> editor.escribir(sucursal, codigos) }
        if (abrir == null) editor.remove(CODIGO).remove(SUCURSAL) else editor.putString(CODIGO, abrir).putString(SUCURSAL, venueId)
        return editor.commit()
    }

    fun olvidar(prefs: SharedPreferences, venueId: String, codigo: String): Boolean =
        prefs.edit().escribir(venueId, leer(prefs, venueId) - codigo).commit()

    private fun SharedPreferences.Editor.escribir(venueId: String, codigos: List<String>): SharedPreferences.Editor =
        if (codigos.isEmpty()) remove(clave(venueId)) else putString(clave(venueId), codigos.joinToString(","))
}
