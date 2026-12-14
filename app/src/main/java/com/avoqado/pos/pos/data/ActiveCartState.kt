package com.avoqado.pos.pos.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Singleton that tracks whether the active cart has items.
 * CartViewModel updates this when items are added/removed.
 * Other ViewModels (like MoreMenuViewModel) read it to know
 * if a venue switch should prompt a confirmation dialog.
 */
@Singleton
class ActiveCartState @Inject constructor() {
    private val _itemCount = MutableStateFlow(0)
    val itemCount: StateFlow<Int> = _itemCount.asStateFlow()

    private val _totalDisplay = MutableStateFlow("$0.00")
    val totalDisplay: StateFlow<String> = _totalDisplay.asStateFlow()

    val hasItems: Boolean get() = _itemCount.value > 0

    fun update(itemCount: Int, totalDisplay: String) {
        _itemCount.value = itemCount
        _totalDisplay.value = totalDisplay
    }

    fun clear() {
        _itemCount.value = 0
        _totalDisplay.value = "$0.00"
    }

    /**
     * El carrito de Cobrar, escrito SÓLO por su dueño (el `CartViewModel` de la pestaña Cobrar; hz:66afeac5, Codex r3 #4).
     * [itemCount] lo escriben todas las copias del carrito (también el catálogo de la mesa, con el suyo vacío), así que no
     * dice si Cobrar tiene una venta a medias. Lo lee el candado del modo (`CambioDeModo`).
     *
     * Cada reclamo va atado a la navegación en que nació ([navegacionActual], la llave sucursal + modo): cambiar de modo o de
     * sucursal la recrea y una copia vieja puede seguir viva (Codex b1 #1); girar la tablet recrea la pantalla con la MISMA
     * llave y la misma copia, así que su venta sigue contando (Codex b2 #1).
     */
    private var itemsDeCobrar = 0
    private var dueñoDeCobrar: Any? = null
    private var navegacionDelDueño: String? = null
    private var navegacion: String? = null

    /** La navegación que se está pintando. La pone la raíz en cada composición, antes de que Cobrar reclame. */
    @Synchronized fun navegacionActual(llave: String) {
        navegacion = llave
    }

    /** La pestaña Cobrar, al pintarse, hace dueña a SU copia del carrito, en la navegación de ahora. */
    @Synchronized fun reclamarCobrar(dueño: Any, items: Int) {
        dueñoDeCobrar = dueño
        navegacionDelDueño = navegacion
        itemsDeCobrar = items
    }

    /** Sólo el dueño escribe: otra copia que sigue viva no pisa la venta. */
    @Synchronized fun publicarCobrar(dueño: Any, items: Int) {
        if (dueñoDeCobrar !== dueño) return
        itemsDeCobrar = items
    }

    /** Sólo el dueño lo suelta: una copia vieja que muere tarde no borra la venta de la nueva. */
    @Synchronized fun soltarCobrar(dueño: Any) {
        if (dueñoDeCobrar !== dueño) return
        dueñoDeCobrar = null
        itemsDeCobrar = 0
    }

    /** Productos de la venta de Cobrar de ESTA navegación; la de una navegación anterior no cuenta. */
    @Synchronized fun itemsEnCobrar(): Int =
        if (dueñoDeCobrar != null && navegacionDelDueño == navegacion) itemsDeCobrar else 0
}
