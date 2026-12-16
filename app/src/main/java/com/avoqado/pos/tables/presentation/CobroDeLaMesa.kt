package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.avoqado.pos.payment.presentation.PaymentCompletion
import com.avoqado.pos.payment.presentation.SplitConfig

/**
 * D61 (13-nov): el cobro de una MESA vive en el ViewModel de la mesa (la entrada «table-order» de la navegación), no en la
 * composición de la pantalla.
 *
 * Girar el aparato, cambiar el tema o el tamaño de letra recrea la Activity. Con `remember`, la pantalla de cobro DESAPARECÍA
 * mientras su `PaymentFlowViewModel` (de la misma entrada, sobrevive) seguía cobrando; el cajero veía la cuenta otra vez y
 * «Pagar» abría OTRO cobro de la misma mesa. `rememberSaveable` tampoco basta (Codex r1 #1): en un aparato chico como la N86,
 * girarlo cruza los 600 dp y la app cambia de árbol (`AvoqadoNavGraph`: un `NavHost` para teléfono y otro para tableta), y lo
 * guardado en un árbol no se restaura en el otro. El ViewModel de la entrada sí pasa de uno a otro: el `NavController` es el
 * mismo.
 *
 * Por lo mismo la [apertura] del cobro vive aquí y se le pasa a `PaymentFlowScreen` (como la bandeja de «Pedidos en línea»):
 * la que guarda la pantalla del cobro en su `rememberSaveable` se perdería al cambiar de árbol y el flujo arrancaría OTRO cobro
 * encima del que va en vuelo. Una apertura nueva por cada vez que se ABRE el cobro ([abrir]); la misma mientras sigue abierto.
 *
 * Si el proceso muere, esto se va con él, igual que la sesión de la mesa (`TableSession`, en memoria): la pantalla regresa
 * al plano, como hoy.
 */
internal class CobroDeLaMesa {
    /** La pantalla de cobro está abierta. Se ABRE sólo con [abrir]; se cierra bajándola. */
    var abierto by mutableStateOf(false)

    /** UNA por cada vez que se abre el cobro: `PaymentFlowScreen` la reconoce (`esElCobroEnCurso`) y no arranca otro. */
    var apertura by mutableStateOf<String?>(null)
        private set

    /** Lo que se cobra (la cuenta, o lo que queda), congelado al abrir. */
    var semillaCents by mutableStateOf(0)

    /** El reparto ya elegido en «Dividir importe». */
    var reparto by mutableStateOf(SplitConfig())

    /** La hoja «Dividir importe» está abierta. */
    var dividiendo by mutableStateOf(false)

    /** El resultado de esta apertura, conservado hasta salir del recibo aunque se recree la pantalla. */
    var ultimoPago by mutableStateOf<PaymentCompletion?>(null)

    /** hz:08ce1314:D1: el último cobro de la mesa, también ya cerrado su recibo: dice cuántas personas faltan en «Partes iguales». */
    private var ultimoCobrado by mutableStateOf<PaymentCompletion?>(null)

    fun anotarPago(completion: PaymentCompletion) {
        ultimoPago = completion
        // Salir con una tarjeta sin confirmar entrega un saldo, no un cobro (Codex r1 #3).
        if (completion.saldoConfirmado != false) ultimoCobrado = completion
    }

    /** Se debe menos que tras el último cobro de esta cuenta: otra caja cobró y las personas se olvidan para siempre (Codex r1 #4). */
    fun alLeerLaCuenta(orderId: String, saldoCents: Int) {
        if (ultimoCobrado?.let { it.orderId == orderId && saldoCents < it.remainingBalanceCents } == true) ultimoCobrado = null
    }

    /**
     * Sólo de la cuenta abierta ([idsDeLaOrden]) y si no se debe MENOS que tras ese cobro: si bajó, otra caja cobró (o entró uno que
     * estaba en duda) y ya no se sabe cuántas faltan. Si se debe más, es que pidieron algo: siguen siendo las mismas.
     */
    fun personasQueFaltan(idsDeLaOrden: Set<String>, saldoCents: Int): Int? = ultimoCobrado
        ?.takeIf { it.orderId in idsDeLaOrden && saldoCents >= it.remainingBalanceCents }?.personasQueFaltan

    /** «Cobro anterior resuelto»: el dinero de un cobro que el cajero creía sin confirmar, hasta que lo reconoce. */
    var avisoCobroAnterior by mutableStateOf<String?>(null)

    var continuacionDePagoMixto by mutableStateOf(false)
        private set

    fun abrir() = abrir(continuacion = false)

    fun abrir(continuacion: Boolean) {
        continuacionDePagoMixto = continuacion
        apertura = java.util.UUID.randomUUID().toString()
        abierto = true
    }
}

internal sealed interface PasoTrasCobrar {
    data object Cerrar : PasoTrasCobrar
    data object Salir : PasoTrasCobrar
    data class SiguienteParte(val saldoCents: Int) : PasoTrasCobrar
}

internal fun siguientePasoTrasCobrar(completion: PaymentCompletion?): PasoTrasCobrar = when {
    completion == null -> PasoTrasCobrar.Cerrar
    completion.saldoConfirmado == false || completion.quedoEnCola() -> PasoTrasCobrar.Salir
    completion.remainingBalanceCents <= 0 -> PasoTrasCobrar.Salir
    completion.saldoConfirmado == true -> PasoTrasCobrar.SiguienteParte(completion.remainingBalanceCents)
    // D17: «Dividir» vuelve a la cuenta y relee antes de que la cajera toque «Pagar».
    else -> PasoTrasCobrar.Cerrar
}

private fun PaymentCompletion.quedoEnCola() = parteEnCola != null || colaDelCobro != null

/** Mantener la liberación del cobro completo legado, incluida su cola. */
internal fun PaymentCompletion.liquidaLaMesa(): Boolean = remainingBalanceCents <= 0 &&
    (saldoConfirmado == null || saldoConfirmado == true && !quedoEnCola())
