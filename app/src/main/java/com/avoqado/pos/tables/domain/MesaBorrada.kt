package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.DiningTable

/**
 * D26 (hz:0c7658c1:D26): una mesa que el GERENTE borró en el panel mientras tenía una cuenta viva. El SERVIDOR la archiva y la sigue
 * mandando sin posición, así que sale del plano y cae en «Sin acomodar»; desde ahí la cuenta se abre y se cobra igual. Lo único que
 * faltaba era decírselo al MESERO (como Square, que tampoco avisa, la cuenta sigue viva; aquí además se avisa una vez).
 */
internal object MesaBorrada {
    const val LINEA = "Se borró del plano: cobra la cuenta o muévela a otra mesa"
    const val TEXTO_DE_LA_HOJA = "Estas mesas no están en el plano. Acomódalas en tu computadora: Configuración › Mesas y plano."

    /**
     * Las ya avisadas en ESTE aparato («sucursal:mesa»). Sólo en memoria, a propósito: si la app se reinicia, una que sigue borrada con
     * cuenta se avisa otra vez (una sola). Vive fuera del ViewModel para no repetirse al ir a Cobrar y volver a Mesas.
     */
    val avisadasEnEsteAparato: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Las mesas de [sinAcomodar] borradas con cuenta que todavía no se avisaron en este aparato; las marca en [avisadas], así cada una
     * sale una sola vez. Una sin cuenta no se avisa (no hay nada que buscar) ni se marca: si después le cae una, sí sale.
     */
    fun nuevas(venueId: String?, sinAcomodar: List<DiningTable>, avisadas: MutableSet<String>): Set<String> =
        sinAcomodar.filter { it.archived && it.hasOpenCheck && avisadas.add("$venueId:${it.id}") }.map { it.id }.toSet()

    /**
     * El texto del aviso para las mesas que siguen por avisar, o null. Se arma con «Sin acomodar» de AHORA (Codex r1 #2 y #3): una que
     * ya se cobró o se movió sale del aviso, y una que llega con el aviso abierto se suma en vez de taparlo.
     */
    fun aviso(porAvisar: Set<String>, sinAcomodar: List<DiningTable>): String? {
        val mesas = sinAcomodar.filter { it.id in porAvisar && it.archived && it.hasOpenCheck }
        return when (mesas.size) {
            0 -> null
            1 -> "La mesa «${mesas[0].number}» se borró del plano. Su cuenta sigue en «Sin acomodar»."
            else -> "Las mesas ${mesas.joinToString(", ") { "«${it.number}»" }} se borraron del plano. Sus cuentas siguen en «Sin acomodar»."
        }
    }

    /** El texto de arriba de la hoja: sólo si alguna NO está borrada (a una borrada no hay nada que acomodar en la computadora). */
    fun textoDeLaHoja(sinAcomodar: List<DiningTable>): String? = TEXTO_DE_LA_HOJA.takeIf { sinAcomodar.any { !it.archived } }

    /** La línea gris bajo la tarjeta, sólo en las borradas. */
    fun linea(mesa: DiningTable): String? = LINEA.takeIf { mesa.archived }
}
