package com.avoqado.pos.printing

import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ComprobanteDeRetiro
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.RetiroTicketBuilder
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.printing.data.CertificadoDeTarjeta
import com.avoqado.pos.printing.data.ComprobanteDeConteo
import com.avoqado.pos.printing.data.ComprobanteDeMerma
import com.avoqado.pos.printing.data.ESCPOSPrinter
import com.avoqado.pos.printing.data.EtiquetaDePrecio
import com.avoqado.pos.printing.data.ListaDeInventario
import com.avoqado.pos.printing.data.ReciboDeCompraDelKiosco
import com.avoqado.pos.printing.data.model.AreaTicketData
import com.avoqado.pos.printing.data.model.KitchenItem
import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.data.model.MonoRaster
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import java.security.MessageDigest
import java.util.Date

/**
 * hz:b0c28cec:D4/D5: todos los papeles que imprime el POS, con datos fijos, en cada impresora de prueba (integrada, USB,
 * red y Bluetooth × 58, 72 y 80 mm, más una con margen y otra tabla de acentos). Lo usa `NadaCambiaSinElAjusteTest`.
 *
 * 🔴 Sólo usa lo que ya existía en `develop` antes del ajuste: el MISMO archivo, corrido en `develop`, sacó
 * `dorados-de-develop.txt` con el mapeo de entonces ([mapeoDeDevelop]).
 */
internal object PapelesDelPos {

    private const val LIGA = "https://dashboard.avoqado.io/receipts/public/cmabc123def456ghi789jkl0"

    val impresoras: List<SavedPrinter> =
        listOf("internal", "usb", "wifi", "bluetooth").flatMap { conexion ->
            listOf(58, 72, 80).map { mm ->
                SavedPrinter(id = "$conexion-$mm", name = "$conexion $mm", connectionType = conexion, address = "x", paperWidthMm = mm, dateAdded = 0)
            }
        } + listOf("usb", "wifi").map { conexion ->
            SavedPrinter(
                id = "$conexion-80-margen6-pc850", name = conexion, connectionType = conexion, address = "x", paperWidthMm = 80,
                leftMarginChars = 6, tablaDeAcentos = TablaDeAcentos.PC850.name, dateAdded = 0,
            )
        }

    /** Lo que hacía `develop` antes del ajuste, copiado tal cual: `PrinterService.escposFor` y el corte/retiro de `CashDrawerViewModel`. */
    val mapeoDeDevelop: (SavedPrinter) -> ESCPOSPrinter = { printer ->
        ESCPOSPrinter(
            paperWidth = printer.paperWidth,
            switchToSingleByteFirst = printer.connectionTypeEnum == com.avoqado.pos.printing.data.model.PrinterConnectionType.INTERNAL,
            leftMarginChars = printer.leftMarginChars,
            tablaDeAcentos = TablaDeAcentos.deGuardada(printer.tablaDeAcentos),
        )
    }
    val unByteDeDevelop: (SavedPrinter) -> Boolean =
        { it.connectionTypeEnum == com.avoqado.pos.printing.data.model.PrinterConnectionType.INTERNAL }

    /** «impresora/papel» → bytes. [escpos] arma el ESC/POS de una impresora; [unByte] es el `FS .` del corte y el retiro. */
    fun todos(
        escpos: (SavedPrinter) -> ESCPOSPrinter,
        lista: List<SavedPrinter> = impresoras,
        unByte: (SavedPrinter) -> Boolean,
    ): Map<String, ByteArray> {
        VenueTimeZone.set("America/Mexico_City")
        val out = linkedMapOf<String, ByteArray>()
        for (p in lista) {
            val tabla = TablaDeAcentos.deGuardada(p.tablaDeAcentos)
            out["${p.id}/recibo"] = escpos(p).generateReceipt(recibo)
            out["${p.id}/comanda"] = escpos(p).generateKitchenTicket(comanda)
            out["${p.id}/vale"] = escpos(p).generateAreaTicket(vale)
            out["${p.id}/vale-externo"] = escpos(p).generateAreaTicket(valeExterno)
            out["${p.id}/corte"] = CorteTicketBuilder.build(
                session = cerrada, events = eventos, tenders = tenders, venueName = "Café Ñandú", paperWidth = p.paperWidth,
                isPartial = false, switchToSingleByteFirst = unByte(p), tablaDeAcentos = tabla,
            )
            out["${p.id}/corte-parcial"] = sinReloj(
                CorteTicketBuilder.build(
                    session = abierta, events = eventos, tenders = tenders, venueName = "Café Ñandú", paperWidth = p.paperWidth,
                    isPartial = true, switchToSingleByteFirst = unByte(p), tablaDeAcentos = tabla,
                ),
            )
            out["${p.id}/retiro"] = RetiroTicketBuilder.build(retiro, reimpresion = false, paperWidth = p.paperWidth, switchToSingleByteFirst = unByte(p), tablaDeAcentos = tabla)
            out["${p.id}/prueba"] = sinReloj(escpos(p).generateTestPrint())
            out["${p.id}/etiquetas"] = escpos(p).generatePriceLabels(etiquetas)
            out["${p.id}/tarjeta-de-regalo"] = escpos(p).generateGiftCardCertificate(certificado)
            out["${p.id}/inventario"] = escpos(p).generateInventoryList(inventario)
            out["${p.id}/conteo"] = escpos(p).generateCountReceipt(conteo)
            out["${p.id}/merma"] = escpos(p).generateWasteReceipt(merma)
            out["${p.id}/kiosco"] = escpos(p).generateKioskPurchaseReceipt(kiosco)
        }
        return out
    }

    /** sha-256 y largo: dos papeles con la misma huella son el mismo papel byte por byte. */
    fun huella(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } + ":" + bytes.size

    /** La página de prueba y el corte parcial llevan la hora en que se imprimen: es lo único que no es fijo. */
    private fun sinReloj(bytes: ByteArray): ByteArray =
        String(bytes, Charsets.ISO_8859_1)
            .replace(Regex("\\d\\d/\\d\\d/\\d{4} \\d\\d:\\d\\d:\\d\\d"), "@@RELOJ@@")
            .replace(Regex("Impreso: \\d\\d:\\d\\d"), "Impreso: @@RELOJ@@")
            .toByteArray(Charsets.ISO_8859_1)

    // MARK: - Datos fijos

    private val recibo = ReceiptData(
        orderNumber = "A-101", orderType = "Para llevar",
        items = listOf(
            ReceiptItem(name = "Café de olla", quantity = 2, unitPrice = 4500, totalPrice = 9000, note = "Sin azúcar"),
            ReceiptItem(name = "Pan de elote", quantity = 1, unitPrice = 3800, totalPrice = 3800),
        ),
        subtotal = 11034, taxAmount = 1766, tipAmount = 1000, total = 13800, paymentMethod = "Tarjeta", cardLastFour = "4242",
        venueName = "Café Ñandú", venueAddress = "Av. Insurgentes 100, Ciudad de México", venuePhone = "5555555555",
        cashierName = "Ana", date = Date(1_790_000_000_000L), transactionId = "tx-1", receiptUrl = LIGA,
        autofacturaAvailable = true, venueLogoRaster = MonoRaster(16, 2, ByteArray(4) { 0x5A }), cardBrand = "VISA",
    )

    private val comanda = KitchenTicketData(
        orderNumber = "101", orderType = "En tienda", tableName = "8", serverName = "Luis", stationName = "Barra",
        notes = "Sin hielo", timestamp = Date(1_790_000_000_000L),
        items = listOf(KitchenItem("Mojito", 2, listOf("sin azúcar"), "rápido"), KitchenItem("Taco al pastor", 1)),
    )

    private val vale = AreaTicketData(
        areaTicketCode = "9470000015", areaName = "Cafetería",
        items = listOf(ReceiptItem(name = "Latte", quantity = 2, unitPrice = 5500, totalPrice = 11000, note = "Sin espuma")),
        totalCents = 11000, venueName = "Café Ñandú", staffName = "Rosa", timestamp = Date(1_790_000_000_000L), holdsProduct = true,
    )

    private val valeExterno = vale.copy(
        items = listOf(ReceiptItem(name = "Jamón", quantity = 1, unitPrice = 2000, totalPrice = 2000, externalCodes = listOf("7501234567"))),
        totalCents = 2000, externalRoute = true, holdsProduct = false,
    )

    private val abierta = CashDrawerSessionEntity(
        id = "s1", venueId = "v1", deviceName = "Caja 1", openedByStaffId = "st1", openedByName = "Ana",
        openedAt = 1_785_000_000_000L, startingAmountCents = 50_000,
    )
    private val cerrada = abierta.copy(closedAt = 1_785_010_000_000L, actualAmountCents = 55_000)

    private val eventos = listOf(CashDrawerEventType.CASH_SALE to 3_000, CashDrawerEventType.PAY_OUT to 1_000).map { (tipo, cents) ->
        CashDrawerEventEntity(
            id = "e-${tipo.name}", sessionId = "s1", venueId = "v1", type = tipo.name, amountCents = cents, note = null,
            staffId = "st1", staffName = "Ana", createdAt = 1_785_005_000_000L,
        )
    }

    private val tenders = listOf(
        CashDrawerRepository.TenderRow("CASH", 5_000, tipsCents = 300),
        CashDrawerRepository.TenderRow("CREDIT_CARD", 12_000, tipsCents = 1_500),
    )

    private val retiro = ComprobanteDeRetiro(
        venueId = "v1", localId = "l1", venueName = "Café Ñandú", nombreDelAparato = "Caja 1", fechaTexto = "10/11/2026",
        horaTexto = "16:42", concepto = "Bajada a caja fuerte", amountCents = 500_000, hizo = "Ana", rolDeQuienHizo = "CASHIER",
        autorizadoPor = "Daniel",
    )

    private val etiquetas = listOf(
        EtiquetaDePrecio(nombre = "Café de olla", precio = "$45.00", codigo = "7501234567890", negocio = "Café Ñandú", copias = 2),
        EtiquetaDePrecio(nombre = "Pan de elote", precio = "$38.00", codigo = null, negocio = "Café Ñandú", copias = 1),
    )

    private val certificado =
        CertificadoDeTarjeta("Café Ñandú", 500.01, "Ana", "Luis", "Felicidades", "https://example.invalid/ñ?q=á", "K7QZ-ABCD-EFGH-JKMN-P", "JKMN", null)

    private val inventario = ListaDeInventario(
        negocio = "Café Ñandú", fecha = "3 de dic, 2026",
        secciones = listOf(
            ListaDeInventario.Seccion(
                "Bebidas",
                listOf(ListaDeInventario.Renglon("Café de olla", "12 pza", "CAF-1"), ListaDeInventario.Renglon("Té de limón", "3 pza", null)),
            ),
        ),
    )

    private val conteo = ComprobanteDeConteo(
        negocio = "Café Ñandú", tipo = "Conteo completo", folio = "CNT-1", fecha = "3 de dic, 2026", conto = "Ana", nota = "Bodega",
        renglones = listOf(
            ComprobanteDeConteo.Renglon("Café de olla", "12", "11", "-1"),
            ComprobanteDeConteo.Renglon("Azúcar", "5", "5", "0"),
        ),
        total = 2, sinContar = 0,
    )

    private val merma = ComprobanteDeMerma(
        negocio = "Café Ñandú", folio = "MRM12345", fecha = "3 de dic, 2026", registro = "Ana", articulo = "Leche",
        cantidad = "2 L", motivo = "Caducó", nota = "Refrigerador", pendiente = false,
    )

    private val kiosco = ReciboDeCompraDelKiosco(
        negocio = "Estudio", paquete = "Premium 20", renglones = listOf("20 x Clase de yoga", "Spinning · Ilimitado"),
        total = "$5,900.00 MXN", folio = "A1B2C3D4", fecha = "30 de nov, 2026, 18:02", vigencia = "Vigencia: hasta el 30 de dic, 2026",
    )
}
