package com.avoqado.pos.core.domain

/**
 * hz:e255fb63:D1 · «Esta persona no ve costos» viaja DENTRO de la lista de permisos guardada, como `sin-permisos:ninguno`: así se guarda en la
 * misma escritura que ella y la acompaña al cambiar de persona, de sucursal y sin internet. No concede nada. Nunca se deduce de que falte
 * `inventory:view-costs`: un SERVIDOR que todavía no los oculta tampoco manda esa casilla.
 */
internal const val MARCA_COSTOS_OCULTOS = "costos:ocultos"

/** `true` la pone, `false` la quita y `null` (el SERVIDOR no lo dijo) deja la lista como venía. PURA. */
internal fun List<String>.conMarcaDeCostos(ocultos: Boolean?): List<String> = when (ocultos) {
    null -> this
    true -> if (MARCA_COSTOS_OCULTOS in this) this else this + MARCA_COSTOS_OCULTOS
    false -> this - MARCA_COSTOS_OCULTOS
}
