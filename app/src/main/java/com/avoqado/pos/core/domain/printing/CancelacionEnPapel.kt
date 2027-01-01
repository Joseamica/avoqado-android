package com.avoqado.pos.core.domain.printing

import android.util.Log
import androidx.annotation.VisibleForTesting
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.pos.data.ProductsRepository
import com.avoqado.pos.pos.data.model.nombreConPeso
import com.avoqado.pos.pos.domain.etiquetaEnCocina
import com.avoqado.pos.printing.data.ComandasCanceladasRequest
import com.avoqado.pos.printing.data.ComandasPendientesStore
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO
import com.avoqado.pos.printing.presentation.sinImpresoraDeCocina
import com.avoqado.pos.printing.routing.KitchenDeliveryPolicy
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.PrintRoutingMapper
import com.avoqado.pos.printing.routing.RoutableItem
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.categoriaDelCatalogo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * hz:0555ee15:D28: donde la cocina trabaja con PAPEL, lo que se cancela en una mesa después de mandarlo sale en una hoja corta en la impresora de
 * ese producto: «Mesa 5 · CANCELADO». Es una hoja como las demás ([ComandasPendientesStore.Hoja]): insiste, se guarda en disco y, si no sale, la app lo dice con «Volver a imprimir».
 *
 * Lo llama [com.avoqado.pos.tables.data.TableServiceRepository], por donde pasan todas las cancelaciones de una mesa, cuando el SERVIDOR ya la hizo.
 * Corre aparte de la pantalla: el MESERO casi siempre se va al plano en ese momento.
 *
 * Fuera a propósito:
 * - la estación «sólo pantalla»: ahí se queda tachado hasta «Enterado»;
 * - lo que nunca se mandó a cocina (`sentToKitchenAt`);
 * - lo que esta caja todavía debe en papel: cuando salga, sale sin lo cancelado ([com.avoqado.pos.printing.data.LoCancelado]).
 *
 * ponytail: un tiempo retenido que nunca salió en papel también recibe su hoja (la cuenta no dice si ya se liberó): sobra una hoja, no falta un aviso.
 */
@Singleton
class CancelacionEnPapel @Inject constructor(
    private val api: ApiService,
    private val configDeImpresion: PrintConfigRepository,
    private val impresoras: PrinterService,
    private val catalogo: ProductsRepository,
    private val pendientes: ComandasPendientesStore,
    private val despachador: ComandaDispatcher,
) {
    @VisibleForTesting
    internal var fondo = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Los renglones que ya tienen su hoja: una respuesta perdida y su segundo toque no sacan dos. */
    private val avisados = ConcurrentHashMap.newKeySet<String>()

    /** El SERVIDOR canceló [item]. */
    fun producto(venueId: String, cuenta: OrderDetail, item: OrderDetailItem, etiqueta: String): Job =
        alFondo { sacar(venueId, cuenta, listOf(item), etiqueta) }

    /**
     * Se mandó cancelar [item] y no hubo respuesta: se le pregunta al SERVIDOR y la hoja sale sólo si consta que se canceló. «Ya no está en la cuenta»
     * no lo prueba: pudo irse a otra al separarla.
     */
    fun productoEnDuda(venueId: String, cuenta: OrderDetail, item: OrderDetailItem, etiqueta: String): Job = alFondo {
        val llave = item.externalId ?: return@alFondo
        for (espera in ESPERAS_MS) {
            delay(espera)
            val seCancelo = intentar { api.comandasCanceladas(venueId, ComandasCanceladasRequest(listOf(llave))).data?.canceladas }?.contains(llave) == true
            if (seCancelo) return@alFondo sacar(venueId, cuenta, listOf(item), etiqueta)
        }
    }

    /**
     * El SERVIDOR canceló la cuenta completa: sus productos se leen de ella misma. [enDuda]: se mandó cancelar, no hubo respuesta y no va en la cola;
     * la hoja sale sólo si la cuenta ya está cancelada.
     */
    fun cuenta(venueId: String, orderId: String, etiqueta: String, enDuda: Boolean = false, noSePudo: () -> Unit = {}): Job = alFondo {
        if (sinCocina(venueId)) return@alFondo
        for (espera in if (enDuda) ESPERAS_MS else listOf(0L) + ESPERAS_MS) {
            delay(espera)
            val cuenta = intentar { api.getOrderDetailEnSegundoPlano(venueId, orderId).order } ?: continue
            if (enDuda && cuenta.status != "CANCELLED") continue
            return@alFondo sacar(venueId, cuenta, cuenta.items, etiqueta)
        }
        if (!enDuda) noSePudo()
    }

    private suspend fun sinCocina(venueId: String): Boolean {
        configDeImpresion.refreshConTope(venueId)
        return sinImpresoraDeCocina(impresoras.savedPrinters.value, configDeImpresion.savedConfig(venueId))
    }

    private suspend fun sacar(venueId: String, cuenta: OrderDetail, items: List<OrderDetailItem>, etiqueta: String) {
        if (sinCocina(venueId)) return
        val porLlave = items.groupBy { it.externalId ?: it.id }
        pendientes.esperarLoQueSale(venueId, porLlave.keys) { listos -> imprimir(venueId, cuenta, listos.flatMap(porLlave::getValue), etiqueta) }
    }

    private suspend fun imprimir(venueId: String, cuenta: OrderDetail, items: List<OrderDetailItem>, etiqueta: String) {
        val config = configDeImpresion.savedConfig(venueId)
        val soloPantalla = config.stations.filter(KitchenDeliveryPolicy::esSoloPantalla).map { it.id }.toSet()
        val porSalir = pendientes.renglonesPorSalir(venueId)
        val renglones = items.filter { it.productId != null && it.quantity > 0 && it.sentToKitchenAt != null && it.externalId !in porSalir }.map(::renglon)
            .filter { r -> PrintRoutingMapper.rutear(listOf(r), config, omitirSinComanda = true).plans.any { it.stationId !in soloPantalla } }
            .filter { avisados.add(it.orderItemId) }
        if (renglones.isEmpty()) return
        despachador.despacharEnFondo(
            venueId = venueId,
            orderNumber = cuenta.orderNumber,
            pedidos = listOf(ComandaDispatcher.Pedido(lines = renglones, orderType = "$etiqueta · $CANCELADO", configCongelada = config,
                omitirSinComanda = true, hoja = pendientes.hoja(titulo = CANCELADO), encabezado = listOf(MARCA_NEGRITA_ENCABEZADO + CANCELADO))),
            orderId = cuenta.id,
        )
    }

    /** El nombre también lo dice: en la cocina se lee el renglón antes que el encabezado. Su id es otro: esta hoja no cuenta como la comanda del producto. */
    private fun renglon(item: OrderDetailItem) = RoutableItem(
        orderItemId = "cancelado:${item.id}",
        productId = item.productId,
        categoryId = item.categoryId ?: item.productId?.let { catalogo.getProduct(it) }?.let(::categoriaDelCatalogo),
        productName = "$CANCELADO · ${nombreConPeso(item.productName ?: "Producto", item.weightQuantity)}",
        quantity = item.quantity,
        modifiers = item.modifiers.map { etiquetaEnCocina(it.name, it.notes) },
        notes = item.notes,
    )

    private suspend fun <T> intentar(leer: suspend () -> T): T? =
        try { leer() } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "Sin respuesta: ${e.message}"); null }

    /** La cuenta ya se canceló: que el aviso truene nunca puede llegarle a quien la canceló. */
    private fun alFondo(hacer: suspend () -> Unit): Job = fondo.launch { intentar(hacer) }

    companion object {
        const val CANCELADO = "CANCELADO"
        /** No se pudo leer qué llevaba la cuenta: aquí ya nadie insiste. */
        const val NO_SE_PUDO = "No se pudo avisar a cocina de lo cancelado. Si ya lo habían mandado, díselo tú."
        private const val TAG = "CancelacionEnPapel"
        private val ESPERAS_MS = listOf(2_000L, 10_000L, 30_000L, 60_000L)
    }
}
