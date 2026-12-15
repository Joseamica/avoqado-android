package com.avoqado.pos.core.util

/**
 * Plurales en español para lo que se cuenta en pantalla.
 *
 * Existe porque "1 artículos" aparecía en SIETE sitios —pedidos, conteos,
 * órdenes de compra, transferencias, categorías, paquetes— y cada uno lo
 * escribía a mano. Es de esas cosas que nadie reporta como bug pero que hacen
 * que la app se lea como sin terminar, justo en la pantalla donde alguien está
 * decidiendo si aprueba una compra.
 */
object Plurales {

    /** "1 producto" · "3 productos" · "0 productos" */
    fun articulos(cantidad: Int): String =
        if (cantidad == 1) "1 producto" else "$cantidad productos"

    /**
     * Lo que dice un pedido de la lista. Un cobro de importe libre (teclado, sin productos) crea un
     * pedido SIN renglones: «0 artículos» parecía un pedido vacío o roto.
     */
    /** Inventario (compras, transferencias): un renglón puede ser producto o insumo. "1 renglón" · "3 renglones" */
    fun renglones(cantidad: Int): String =
        if (cantidad == 1) "1 renglón" else "$cantidad renglones"

    fun articulosDelPedido(cantidad: Int): String =
        if (cantidad == 0) "Importe libre" else articulos(cantidad)

    /** "1 persona" · "2 personas" */
    fun personas(cantidad: Int): String =
        if (cantidad == 1) "1 persona" else "$cantidad personas"

    /** "1 cuenta" · "2 cuentas" */
    fun cuentas(cantidad: Int): String =
        if (cantidad == 1) "1 cuenta" else "$cantidad cuentas"

    /**
     * Concuerda un sustantivo cualquiera cuyo plural sea sólo añadir "s".
     * Para los que no lo son (mes/meses, luz/luces) hay que escribirlos aparte.
     */
    fun contar(cantidad: Int, singular: String, plural: String = singular + "s"): String =
        if (cantidad == 1) "$cantidad $singular" else "$cantidad $plural"
}
