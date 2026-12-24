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

    /** hz:14c40593:D13: la propina elegida en el cobro del que se salió a «Dividir importe». Sin red sólo él la sabe. */
    var propinaDelCobro by mutableStateOf(0)

    /** El resultado de esta apertura, conservado hasta salir del recibo aunque se recree la pantalla. */
    var ultimoPago by mutableStateOf<PaymentCompletion?>(null)

    /** hz:08ce1314:D1: el último cobro de la mesa, también ya cerrado su recibo: dice cuántas personas faltan en «Partes iguales». */
    private var ultimoCobrado by mutableStateOf<PaymentCompletion?>(null)

    fun anotarPago(completion: PaymentCompletion) {
        ultimoPago = completion
        // Salir con una tarjeta sin confirmar entrega un saldo, no un cobro (Codex r1 #3).
        if (completion.saldoConfirmado != false) {
            ultimoCobrado = completion
            cobradoTrasDecidir = true
        }
    }

    /** Sólo de la cuenta abierta ([idsDeLaOrden]) y si se debe exactamente lo que quedó: si cambió, se vuelve a preguntar (founder, 16-dic). */
    fun personasQueFaltan(idsDeLaOrden: Set<String>, saldoCents: Int): Int? = elQueLaDejoAsi(idsDeLaOrden, saldoCents)?.personasQueFaltan

    /** hz:14c40593:D4 (H46): lo que se debe es lo que dejó un cobro hecho aquí. La cuenta leída lo sabe hasta salir del cobro y releerla. */
    fun yaCobroUnaParte(idsDeLaOrden: Set<String>, saldoCents: Int): Boolean = elQueLaDejoAsi(idsDeLaOrden, saldoCents) != null

    private fun elQueLaDejoAsi(idsDeLaOrden: Set<String>, saldoCents: Int) =
        ultimoCobrado?.takeIf { it.orderId in idsDeLaOrden && saldoCents == it.remainingBalanceCents }

    /** hz:fa553db3:D1: el aviso de lo que falta liberar, abierto antes de cobrar. Vive aquí para sobrevivir a girar el aparato. */
    var avisoSinLiberar by mutableStateOf<AvisoSinLiberar?>(null)

    /**
     * Lo que la cajera ya decidió en este cobro: no se repite en cada parte ni al reintentar un «Pagar» que no abrió (la cuenta se estaba
     * actualizando), sí si aparece otro producto retenido.
     */
    private var decididos = emptySet<String>()
    private var cobradoTrasDecidir = false

    fun yaDecidio(productos: Set<String>) = decididos.containsAll(productos)

    fun decidir(productos: Set<String>) {
        decididos = decididos + productos
        cobradoTrasDecidir = false
    }

    /** Salió del cobro sin cobrar nada: el siguiente «Pagar» es otro intento y vuelve a avisar. */
    fun olvidarDecisionSinCobro() {
        if (!cobradoTrasDecidir) decididos = emptySet()
    }

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7): un gerente ya puso su PIN para cobrar esta cuenta. Como Square, vale para todos sus cobros mientras
     * siga en la mesa; irse lo olvida y no se guarda en disco. Si todavía vale lo dice [TableOrderViewModel.cobroAjenoAutorizado].
     */
    var ajenaAutorizada: CobroAutorizado? = null

    /**
     * Ese PIN acaba de regresar: falta abrir el cobro. Lo consume UNA vez la pantalla que esté viva ([SigueElCobro]): la que recibió el
     * toque pudo irse al girar con el teclado abierto. Volver a la cuenta tras cobrar una parte ya no lo abre solo.
     */
    var abrirConElPin by mutableStateOf(false)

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

/** La cuenta ([orderId], el del SERVIDOR) que un gerente dejó cobrar, y el [sello] de la sesión que lo pidió. */
internal class CobroAutorizado(val orderId: String, val sello: Long)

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

/**
 * ¿El cobro que termina es de otra cuenta que la [activa] en la pantalla? Sin ninguna activa y ya sin saldo, no: la cola confirmó el pago
 * completo y dio la mesa por terminada antes que esta pantalla (hz:14c40593:D11).
 */
internal fun PaymentCompletion.esDeOtraCuenta(activa: String?): Boolean =
    saldoConfirmado != null && orderId != activa && !(activa == null && remainingBalanceCents <= 0)

/** Mantener la liberación del cobro completo legado, incluida su cola. */
internal fun PaymentCompletion.liquidaLaMesa(): Boolean = remainingBalanceCents <= 0 &&
    (saldoConfirmado == null || saldoConfirmado == true && !quedoEnCola())
