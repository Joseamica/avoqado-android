package com.avoqado.pos.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * hz:7f6c365e:D4, candado: al cambiar de persona, la pantalla de quien se fue se cierra al instante si no hay una escritura o un papel EN
 * CAMINO (`EnCamino`). Un ViewModel que LEE antes de imprimir se corta a media lectura: no sale papel ni aviso. Cada llamada que imprime
 * desde un ViewModel se declara aquí con por qué sobrevive, o por qué se acepta que se corte. Revisa el CÓDIGO, como
 * [RedSoloPorElClientePrincipalTest].
 */
class ElPapelSobreviveAlCambioDePersonaTest {
    private val raiz = listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
        ?: error("No encontré src/main/java desde ${File(".").absolutePath}")

    private val declaradas = mapOf(
        // Una comanda perdida no la nota nadie: ninguna se puede cortar.
        "TableOrderViewModel.kt · printComandas" to (2 to "«Volver a imprimir»: NonCancellable"),
        "ReservationDetailViewModel.kt · printComandas" to (1 to "la llegada: NonCancellable"),
        "OrdersViewModel.kt · dispatch" to (1 to "«Reimprimir comanda»: NonCancellable"),
        "AreaTicketOperationsViewModel.kt · dispatchAreaComanda" to (1 to "corre en su propio ámbito, no en el de la pantalla"),
        // Lo que se entrega en la mano: quien lo pidió ve que no salió y lo vuelve a pedir.
        "AreaTicketOperationsViewModel.kt · printAreaTicket" to (1 to "el vale ya está guardado y se reimprime"),
        "CashDrawerViewModel.kt · sendPrintData" to (2 to "retiros: NonCancellable; el corte se reimprime desde su historial, y el parcial se vuelve a pedir"),
        "ExchangePaymentViewModel.kt · manualPrintReceipt" to (1 to "manda directo a la impresora, sin leer antes"),
        "LogWasteViewModel.kt · printWasteReceipt" to (1 to "la merma ya está guardada; sólo lee el disco antes"),
        "OrdersViewModel.kt · imprimirTicketDelCobro" to (1 to "el ticket se vuelve a pedir desde la venta"),
        "PaymentFlowViewModel.kt · manualPrintReceipt" to (1 to "el ticket se vuelve a pedir desde la venta"),
        "PaymentFlowViewModel.kt · printReceiptOnTerminal" to (1 to "el ticket se vuelve a pedir desde la venta"),
        "PriceLabelViewModel.kt · printPriceLabels" to (1 to "manda directo a la impresora, sin leer antes"),
        "PriceLabelViewModel.kt · printCountReceipt" to (1 to "el conteo ya está guardado"),
        "PriceLabelViewModel.kt · printInventoryList" to (1 to "manda directo a la impresora, sin leer antes"),
        "ResultadoDeVentaViewModel.kt · printGiftCardCertificate" to (1 to "el papel, NonCancellable; si se corta al revelar el código, se vuelve a pedir"),
        "TableOrderViewModel.kt · printReceipt" to (1 to "la pre-cuenta se vuelve a pedir"),
        "TablesViewModel.kt · printReceipt" to (1 to "la pre-cuenta se vuelve a pedir"),
        "TransactionsViewModel.kt · imprimirTicketDelCobro" to (1 to "el ticket se vuelve a pedir desde el cobro"),
        // Las que imprimen por un ayudante.
        "TableOrderViewModel.kt · despacharEnFondo" to (3 to "corre en el ámbito del despachador"),
        "PaymentFlowViewModel.kt · despacharEnFondo" to (1 to "corre en el ámbito del despachador"),
        "AgregarProductosACuenta.kt · despacharEnFondo" to (1 to "corre en el ámbito del despachador"),
        "KDSViewModel.kt · imprimirPendientes" to (1 to "la comanda de reparto termina aunque se cierre la pantalla (`ImpresionDeComandasDeReparto`)"),
        "OnlineOrdersViewModel.kt · imprimirSiToca" to (1 to "NonCancellable; y el SERVIDOR conserva «falta imprimir»"),
        "OnlineOrdersViewModel.kt · reimprimir" to (1 to "NonCancellable, y revisa la sucursal"),
        "MaquinaDeEfectivoViewModel.kt · imprimirTicketsPendientes" to (1 to "siguen pendientes y se vuelven a pedir"),
        "MaquinaDeEfectivoViewModel.kt · imprimirComprobante" to (1 to "se vuelve a pedir con el mismo folio"),
        "PaymentFlowViewModel.kt · imprimirPapelDelFolio" to (2 to "se vuelve a pedir con el mismo folio"),
    )

    @Test fun `cada papel que nace en una pantalla dice que pasa si entra otra persona`() {
        val imprime = Regex("""\.(print[A-Z]\w*|sendPrintData|manualPrintReceipt|dispatchAreaComanda|imprimir[A-Z]\w*|reimprimir\w*|despacharEnFondo)\(|""" +
            """[cC]omandaDispatcher\.(dispatch)\(|\b(imprimirTicketDelCobro)\(""")
        val hay = raiz.walkTopDown().filter { it.extension == "kt" && ": ViewModel()" in it.readText() }.flatMap { f ->
            f.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }.joinToString("\n")
                .let(imprime::findAll).map { m -> "${f.name} · ${m.groupValues.drop(1).first(String::isNotEmpty)}" }
        }.groupingBy { it }.eachCount()
        assertEquals("Una pantalla imprime sin decir qué pasa si se cierra a medio camino. Si nadie notaría que el papel no salió (una comanda), " +
            "córrela en `withContext(NonCancellable + CargaDeFondo.enElContexto)` y revisa la sucursal antes de imprimir; luego decláralo aquí",
            declaradas.mapValues { it.value.first }.toSortedMap().toString(), hay.toSortedMap().toString())
    }
}
