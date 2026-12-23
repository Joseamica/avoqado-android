package com.avoqado.pos.inventory.waste.domain

/**
 * Permisos 4e-4 (hz:1c2e2347:D7): el folio de UNA merma y el PIN atado a él. Van juntos: uno sin el otro no sirve.
 * [sello]: la sesión que pidió el PIN; sólo sella las lecturas (4e-2), no se guarda en la fila.
 */
data class PinDeMerma(val folio: String, val token: String, val sello: Long? = null)

/** A qué ata el servidor ese PIN: a la merma de este folio y a ninguna otra. */
fun llaveDeRegistrarMerma(folio: String): String = "merma:${folio.lowercase()}"
