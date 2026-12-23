package com.avoqado.pos.inventory.data

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * hz:fadcb147:D35 — un cuid v1 (`c` + hora + contador + huella + azar, 25 caracteres en minúsculas), como todo id que nace
 * fuera de Prisma: el SERVIDOR sólo acepta `^c[a-z0-9]{24}$`.
 */
internal object NumeroDeEnvio {
    private const val BLOQUE = 36 * 36 * 36 * 36
    private val azar = SecureRandom()
    private val contador = AtomicInteger(azar.nextInt(BLOQUE))
    private val huella = bloque(azar.nextInt(BLOQUE))

    fun nuevo(ahoraMs: Long = System.currentTimeMillis()): String =
        "c" + ahoraMs.toString(36).takeLast(8).padStart(8, '0') +
            bloque(contador.getAndIncrement()) + huella + bloque(azar.nextInt(BLOQUE)) + bloque(azar.nextInt(BLOQUE))

    private fun bloque(n: Int) = Math.floorMod(n, BLOQUE).toString(36).padStart(4, '0')
}
