package com.avoqado.pos.cashdrawer.sinventa

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.printing.data.model.SavedPrinter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Los botones «Abrir cajón» de las pantallas de impresoras, que no tienen ViewModel propio. */
@HiltViewModel
class CajonSinVentaViewModel @Inject constructor(private val cajon: CajonSinVenta) : ViewModel() {
    val abriendo = cajon.abriendo

    fun abrir(impresora: SavedPrinter, avisar: (AvisoDelCajon) -> Unit) {
        viewModelScope.launch { cajon.abrir(impresora)?.let(avisar) }
    }
}
