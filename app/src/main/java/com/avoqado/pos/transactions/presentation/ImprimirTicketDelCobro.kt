package com.avoqado.pos.transactions.presentation

import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.transactions.data.TransactionRepository
import com.avoqado.pos.transactions.data.model.ResultadoDeReimpresion
import com.avoqado.pos.transactions.data.model.ResultadoLigaRecibo
import com.avoqado.pos.transactions.data.model.TonoDelAviso
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.data.model.avisoDeReimpresion
import com.avoqado.pos.transactions.data.model.tonoDeReimpresion
import kotlinx.coroutines.CancellationException

/** hz:d97109a2:D2: la venta cambió (una devolución, un cobro de más) y un solo papel ya no la explica. */
internal const val TICKET_DE_LA_VENTA_NO_CUADRA = "Esta venta cambió después de cobrarse. Imprime el ticket de cada cobro."

/**
 * Reimprime el ticket de UN cobro ya hecho en la(s) impresora(s) de recibos de esta caja: el mismo `manualPrintReceipt` de la
 * pantalla de éxito del cobro. La usan Ventas (⋮ › Imprimir) y Más › Pedidos («Imprimir ticket», hz:06263b22:D1), para que
 * los dos papeles salgan idénticos.
 */
internal suspend fun imprimirTicketDelCobro(
    transaction: Transaction,
    repository: TransactionRepository,
    printerService: PrinterService,
    venueName: String,
    /** hz:d97109a2:D2: cambia el ticket del cobro por el de toda la venta; null = no se pudo armar y no se imprime nada. */
    armar: (ReceiptData) -> ReceiptData? = { it },
): ResultadoDeReimpresion = try {
    // 🔴 La liga del recibo NO viaja en el historial: se pide aquí para poder dibujar el QR de facturación en la reimpresión.
    // Tiene tope de 5 s y nunca lanza — si no se puede traer, el ticket sale igual, sólo que sin QR, y el aviso lo dice.
    val liga = repository.fetchReceiptLink(transaction.id)
    val ligaObtenida = (liga as? ResultadoLigaRecibo.Obtenida)?.liga

    val recibo = armar(
        transaction.toReceiptData(
            venueName = venueName,
            receiptUrl = ligaObtenida?.receiptUrl,
            autofacturaAvailable = ligaObtenida?.autofacturaAvailable ?: false,
        ),
    )
    if (recibo == null) {
        ResultadoDeReimpresion(TICKET_DE_LA_VENTA_NO_CUADRA, TonoDelAviso.AVISO)
    } else {
        val outcome = printerService.manualPrintReceipt(recibo)
        val mensaje = when (outcome) {
            is PrinterService.PrintOutcome.Printed -> "Ticket impreso"
            is PrinterService.PrintOutcome.OutOfPaper -> "La impresora no tiene papel"
            is PrinterService.PrintOutcome.Failed -> "No se pudo imprimir: ${outcome.reason}"
            is PrinterService.PrintOutcome.NoPrinter -> "No hay impresora de tickets en esta caja. Agrégala en Más › Impresoras y cajón."
        }
        val imprimio = outcome is PrinterService.PrintOutcome.Printed
        ResultadoDeReimpresion(
            mensaje = avisoDeReimpresion(mensajeDeImpresion = mensaje, imprimio = imprimio, liga = liga),
            tono = tonoDeReimpresion(imprimio = imprimio, liga = liga),
        )
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    ResultadoDeReimpresion(mensaje = "Error al imprimir: ${e.message ?: "desconocido"}", tono = TonoDelAviso.ERROR)
}
