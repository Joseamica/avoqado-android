package com.avoqado.pos.reservations.presentation.components

/**
 * hz:fa9494ad:D10: en la vista del día, lo que se cruza (una clase y una cita a la misma hora, o dos citas) iba encimado a todo lo
 * ancho y la de abajo no se podía tocar. Ahora cada grupo de bloques que se cruzan se reparte en carriles, como un calendario:
 * [Carril.indice] es la columna del bloque y [Carril.total] cuántas columnas tiene su grupo.
 */
internal data class Carril(val indice: Int, val total: Int)

/**
 * [intervalos]: (inicio, fin) en minutos del día, en cualquier orden. Devuelve el carril de cada uno, en el MISMO orden. Dos bloques
 * que sólo se tocan (uno acaba cuando empieza el otro) no se cruzan. Cada bloque toma el primer carril libre de su grupo.
 */
internal fun repartirEnCarriles(intervalos: List<Pair<Int, Int>>): List<Carril> {
    val orden = intervalos.indices.sortedWith(compareBy({ intervalos[it].first }, { -intervalos[it].second }))
    val indice = IntArray(intervalos.size)
    val total = IntArray(intervalos.size)
    val grupo = mutableListOf<Int>()
    val finDeCadaCarril = mutableListOf<Int>()
    var finDelGrupo = Int.MIN_VALUE
    fun cerrarGrupo() {
        grupo.forEach { total[it] = finDeCadaCarril.size }
        grupo.clear()
        finDeCadaCarril.clear()
        finDelGrupo = Int.MIN_VALUE
    }
    for (i in orden) {
        val (inicio, fin) = intervalos[i]
        if (grupo.isNotEmpty() && inicio >= finDelGrupo) cerrarGrupo()
        val libre = finDeCadaCarril.indexOfFirst { it <= inicio }
        val carril = if (libre >= 0) libre else finDeCadaCarril.size.also { finDeCadaCarril.add(Int.MIN_VALUE) }
        finDeCadaCarril[carril] = fin
        indice[i] = carril
        grupo.add(i)
        finDelGrupo = maxOf(finDelGrupo, fin)
    }
    cerrarGrupo()
    return intervalos.indices.map { Carril(indice[it], total[it]) }
}
