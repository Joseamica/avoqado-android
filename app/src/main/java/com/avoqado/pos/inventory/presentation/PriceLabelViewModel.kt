package com.avoqado.pos.inventory.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.PlanTier
import com.avoqado.pos.core.util.VenueDateTimeFormatter
import com.avoqado.pos.inventory.data.model.StockCount
import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.data.ComprobanteDeConteo
import com.avoqado.pos.printing.data.EtiquetaDePrecio
import com.avoqado.pos.printing.data.ListaDeInventario
import com.avoqado.pos.printing.data.PrinterService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

// MARK: - Impresión desde Inventario — espejo de `PriceLabelView` en iOS
//
// Dos cosas salen del botón de impresora de Inventario: las etiquetas de precio (PRO
// `PRICE_LABELS`) y la «Lista de inventario» (gratis, founder 2026-09-23). Y el detalle de un
// conteo completado imprime su comprobante para firmar.

/**
 * Sin red funciona igual: el catálogo sale del espejo en disco de [ProductsRepository] y la
 * impresora está en el local. No escribe nada en el servidor, así que no hay cola ni conflicto.
 */
@HiltViewModel
class PriceLabelViewModel @Inject constructor(
    private val productsRepository: ProductsRepository,
    private val printerService: PrinterService,
    private val secureStorage: SecureStorage,
    private val planManager: PlanManager,
    private val horaDelNegocio: VenueDateTimeFormatter,
) : ViewModel() {

    val products: StateFlow<List<Product>> = productsRepository.products

    /** hz:5fad4f26:D7: el servidor negó el catálogo por `menu:read`; la hoja lo dice ([AVISO_ETIQUETAS_SIN_MENU]). */
    val menuNegado: StateFlow<Boolean> = productsRepository.menuNegado

    val locked: Boolean get() = !planManager.hasFeature(FEATURE_CODE)
    val tierLabel: String get() = planManager.requiredTierLabel(FEATURE_CODE) ?: "Pro"
    val tier: PlanTier? get() = planManager.requiredTier(FEATURE_CODE)

    /** Copias por `productId`. Sólo los que tienen > 0 se imprimen. */
    private val _copias = MutableStateFlow<Map<String, Int>>(emptyMap())
    val copias: StateFlow<Map<String, Int>> = _copias.asStateFlow()

    private val _imprimiendo = MutableStateFlow(false)
    val imprimiendo: StateFlow<Boolean> = _imprimiendo.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Cuántas etiquetas salieron, para el toast de éxito. */
    private val _impresas = MutableStateFlow<Int?>(null)
    val impresas: StateFlow<Int?> = _impresas.asStateFlow()

    /** Al abrir la hoja: arranca limpia, con [preseleccion] en 1 copia (desde Artículos). */
    fun abrir(preseleccion: List<String>) {
        _copias.value = preseleccion.associateWith { 1 }
        _error.value = null
        _impresas.value = null
        // De fondo (D7, Codex r1): la hoja la abre la persona, pero esta carga la pide la app; sin `menu:read` su 403 no abre
        // el aviso global ni el PIN encima de la hoja, que dice por qué no hay artículos.
        if (products.value.isEmpty()) viewModelScope.launch { productsRepository.fetchProducts(enSegundoPlano = true) }
    }

    fun cambiarCopias(productId: String, delta: Int) {
        val nuevo = ((_copias.value[productId] ?: 0) + delta).coerceIn(0, MAX_COPIAS)
        _copias.value = if (nuevo == 0) _copias.value - productId else _copias.value + (productId to nuevo)
    }

    fun limpiarAviso() {
        _impresas.value = null
    }

    fun imprimir() {
        if (_imprimiendo.value || locked) return
        val porId = products.value.associateBy { it.id }
        val etiquetas = _copias.value.mapNotNull { (id, copias) ->
            porId[id]?.let { p ->
                EtiquetaDePrecio(
                    nombre = p.name,
                    precio = p.displayPrice,
                    codigo = EtiquetaDePrecio.codigoDe(gtin = p.gtin, barcode = p.barcode, sku = p.sku),
                    negocio = secureStorage.venueDisplayName,
                    copias = copias,
                )
            }
        }
        if (etiquetas.isEmpty()) return
        _imprimiendo.value = true
        _error.value = null
        viewModelScope.launch {
            when (val r = printerService.printPriceLabels(etiquetas)) {
                is PrinterService.PrintOutcome.Printed -> {
                    _impresas.value = etiquetas.sumOf { it.copias }
                    _copias.value = emptyMap()
                }
                PrinterService.PrintOutcome.NoPrinter ->
                    _error.value = "No hay impresora configurada. Agrégala en Más › Impresoras y cajón."
                PrinterService.PrintOutcome.OutOfPaper ->
                    _error.value = "La impresora no tiene papel. Cambia el rollo y vuelve a imprimir."
                is PrinterService.PrintOutcome.Failed ->
                    _error.value = "No se pudo imprimir: ${r.reason}"
            }
            _imprimiendo.value = false
        }
    }

    // MARK: - Lista de inventario y comprobante de conteo

    /** Desenlace de imprimir la lista o un comprobante, para el toast de Inventario. */
    sealed interface AvisoImpresion {
        data class Hecho(val titulo: String, val subtitulo: String?) : AvisoImpresion
        data class Error(val mensaje: String) : AvisoImpresion
    }

    private val _aviso = MutableStateFlow<AvisoImpresion?>(null)
    val aviso: StateFlow<AvisoImpresion?> = _aviso.asStateFlow()

    fun limpiarAvisoImpresion() {
        _aviso.value = null
    }

    private fun mandar(hecho: AvisoImpresion.Hecho, imprimir: suspend () -> PrinterService.PrintOutcome) {
        if (_imprimiendo.value) return
        _imprimiendo.value = true
        viewModelScope.launch {
            _aviso.value = when (val r = imprimir()) {
                is PrinterService.PrintOutcome.Printed -> hecho
                PrinterService.PrintOutcome.NoPrinter ->
                    AvisoImpresion.Error("No hay impresora configurada. Agrégala en Más › Impresoras y cajón.")
                PrinterService.PrintOutcome.OutOfPaper ->
                    AvisoImpresion.Error("La impresora no tiene papel. Cambia el rollo y vuelve a imprimir.")
                is PrinterService.PrintOutcome.Failed -> AvisoImpresion.Error("No se pudo imprimir: ${r.reason}")
            }
            _imprimiendo.value = false
        }
    }

    /** Comprobante de un conteo COMPLETADO, para firmar. Sale del detalle ya cargado: sin red, igual. */
    fun imprimirComprobante(conteo: StockCount) {
        val comprobante = ComprobanteDeConteo.desde(
            conteo,
            negocio = secureStorage.venueDisplayName,
            fecha = horaDelNegocio.formatDateTime(conteo.completedAt ?: conteo.createdAt),
        )
        mandar(AvisoImpresion.Hecho("¡Comprobante impreso!", "Folio ${comprobante.folio}")) {
            printerService.printCountReceipt(comprobante)
        }
    }

    /**
     * Imprime la relación COMPLETA (no la búsqueda de la pantalla), en el orden elegido. Son las
     * existencias que este equipo bajó por última vez: sin red, las que ya tenía.
     */
    fun imprimirLista(productos: List<StockItem>, insumos: List<StockItem>) {
        fun renglones(items: List<StockItem>) =
            items.map { ListaDeInventario.Renglon(it.name, it.currentQuantityDisplay, it.sku) }
        val lista = ListaDeInventario(
            negocio = secureStorage.venueDisplayName,
            fecha = horaDelNegocio.formatDateTime(System.currentTimeMillis()),
            secciones = listOf(
                ListaDeInventario.Seccion("Productos", renglones(productos)),
                ListaDeInventario.Seccion("Insumos", renglones(insumos)),
            ),
        )
        val total = productos.size + insumos.size
        if (total == 0) {
            _aviso.value = AvisoImpresion.Error("No hay existencias cargadas en este equipo. Conéctate a internet para bajarlas.")
            return
        }
        mandar(AvisoImpresion.Hecho("¡Lista impresa!", if (total == 1) "1 artículo" else "$total artículos")) {
            printerService.printInventoryList(lista)
        }
    }

    companion object {
        const val FEATURE_CODE = "PRICE_LABELS"
        const val MAX_COPIAS = 99
    }
}

/** hz:5fad4f26:D7: lo que dice «Imprimir etiqueta» cuando el servidor negó el catálogo por `menu:read`. */
internal const val AVISO_ETIQUETAS_SIN_MENU = "Tu puesto no puede ver el menú: no hay artículos para imprimir etiquetas."
