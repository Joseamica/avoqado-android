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
     */
    private val _itemsEnCobrar = MutableStateFlow(0)
    val itemsEnCobrar: StateFlow<Int> = _itemsEnCobrar.asStateFlow()
    private var dueñoDeCobrar: Any? = null

    @Synchronized fun publicarCobrar(dueño: Any, items: Int) {
        dueñoDeCobrar = dueño
        _itemsEnCobrar.value = items
    }

    /** Sólo el dueño que lo publicó lo suelta: una copia vieja que muere tarde no borra la venta de la nueva. */
    @Synchronized fun soltarCobrar(dueño: Any) {
        if (dueñoDeCobrar !== dueño) return
        dueñoDeCobrar = null
        _itemsEnCobrar.value = 0
    }
}
