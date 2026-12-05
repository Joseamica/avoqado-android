package com.avoqado.pos.settings

/**
 * Varias cajas (hz:de3ca3e4:D1, Task 17): qué entradas de dinero enseña «Más › Control diario». «Caja» y «Cierre del día» son dos
 * entradas separadas: «Caja» es la caja de ESTE aparato; «Cierre del día», el día de toda la sucursal.
 *
 * - Sin el puesto que opera el cajón (MESERO, COCINA…): ninguna de las dos, como hoy.
 * - En una caja (la principal en la parte 1): las dos.
 * - En «Ninguna»: no hay «Caja» (no hay caja que abrir) y sí «Cierre del día» (ahí sale su efectivo, en «Sin caja»). La excepción:
 *   si el aparato todavía tiene ABIERTA la caja que abrió antes de pasar a «Ninguna», «Caja» sigue para poder cerrarla.
 */
data class EntradasDeCaja(val caja: Boolean, val cierreDelDia: Boolean) {
    companion object {
        fun de(puedeOperarCajon: Boolean, enNinguna: Boolean, cajaQueQuedoAbierta: Boolean): EntradasDeCaja = when {
            !puedeOperarCajon -> EntradasDeCaja(caja = false, cierreDelDia = false)
            !enNinguna -> EntradasDeCaja(caja = true, cierreDelDia = true)
            else -> EntradasDeCaja(caja = cajaQueQuedoAbierta, cierreDelDia = true)
        }
    }
}
