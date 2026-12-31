package com.avoqado.pos.printing.data.model

import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.printing.data.ESCPOSPrinter
import kotlinx.serialization.Serializable
import java.util.Date
import java.util.Locale
import java.util.UUID

// MARK: - Printer Connection Type

enum class PrinterConnectionType(val value: String) {
    WIFI("wifi"),
    BLUETOOTH("bluetooth"),
    USB("usb"),

    /** Impresora térmica soldada al POS (Sunmi). No es un periférico buscable. */
    INTERNAL("internal"),
    ;

    val displayName: String
        get() = when (this) {
            WIFI -> "WiFi"
            BLUETOOTH -> "Bluetooth"
            USB -> "USB"
            INTERNAL -> "Integrada"
        }
}

// MARK: - Printer Role

enum class PrinterRole(val value: String) {
    RECEIPT("receipt"),
    KITCHEN("kitchen"),
    BAR("bar"),
    LABEL("label"),
    ;

    val displayName: String
        get() = when (this) {
            RECEIPT -> "Tickets"
            KITCHEN -> "Cocina"
            BAR -> "Bar"
            LABEL -> "Etiquetas"
        }
}

// MARK: - Paper Width

enum class PaperWidth(val mm: Int) {
    MM58(58),
    MM80(80),

    /**
     * Rollo de 80 mm en una impresora que sólo imprime 72 mm a 180 dpi: 512 puntos, 42 columnas, no 576 y 48 (La Galeterie,
     * 5-oct: con «80mm» el código y el «$73.00» salían cortados en el borde). Se guarda como 72, el ancho IMPRIMIBLE.
     */
    MM72(72),
    ;

    val displayName: String
        get() = if (this == MM72) "80mm (42 col.)" else "${mm}mm"

    val charsPerLine: Int
        get() = when (this) {
            MM58 -> 32
            MM80 -> 48
            MM72 -> 42
        }

    /**
     * Puntos IMPRIMIBLES a 203 dpi. No es `mm × 8`: el rollo de 58 mm imprime
     * sobre 48 mm (384 puntos) y el de 80 mm sobre 72 mm (576) — el resto se lo
     * come el mecanismo. Medir contra el ancho del papel en lugar del área
     * imprimible es justo lo que hace que un código de barras salga cortado del
     * lado derecho, y un código cortado NO se lee: la pistola no marca error,
     * simplemente no pita y el cajero no sabe por qué.
     */
    val dots: Int
        get() = when (this) {
            MM58 -> 384
            MM80 -> 576
            MM72 -> 512
        }

    /**
     * Columnas de aire que sobran a CADA lado si el contenido se centra en el
     * rollo, en vez de pegarse a donde arranca el papel.
     *
     * El rollo de 58 mm mide 464 puntos y el contenido ocupa 384: sobran 80,
     * o sea 40 por lado, que son ~3 columnas. Medido en papel el 2026-08-10:
     * con el corrimiento pelón (6) el ticket queda a 2.5 mm del borde izquierdo
     * y 7.5 mm del derecho — cabe, pero se ve mal puesto. Con 6+3 queda parejo.
     *
     * Sirve para que la página de prueba diga QUÉ número capturar, en vez de
     * dejar que cada quien lo tantee.
     */
    val centeringSlackChars: Int
        get() = (((if (this == MM72) 80 else mm) * DOTS_PER_MM - dots) / 2) / ESCPOSPrinter.CHAR_WIDTH_DOTS

    companion object {
        /** 203 dpi = 8 puntos por milímetro. */
        const val DOTS_PER_MM = 8
    }
}

// MARK: - Saved Printer (persisted to SharedPreferences)

@Serializable
data class SavedPrinter(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val connectionType: String, // "wifi", "bluetooth" or "usb"
    val address: String, // IP address, Bluetooth MAC, or "usb:VID:PID"
    val port: Int? = null, // Only for WiFi (typically 9100)
    val roles: List<String> = listOf("receipt"),
    val paperWidthMm: Int = 80,
    /**
     * Corrimiento a la derecha en COLUMNAS, para `GS L`. Ver
     * [com.avoqado.pos.printing.data.ESCPOSPrinter.leftMarginChars].
     *
     * Tiene default para que las impresoras ya guardadas se deserialicen sin
     * romperse: quien no lo tenga lee 0, que es el comportamiento de siempre.
     */
    val leftMarginChars: Int = 0,
    val isEnabled: Boolean = true,
    val autoPrintReceipts: Boolean = false,
    val autoPrintKitchenTickets: Boolean = false,
    // Abrir el cajón de dinero automáticamente al COBRAR EN EFECTIVO (conducta
    // estándar de POS). Prendido por default; se apaga desde la config de la
    // impresora de recibos. Solo aplica a la impresora con rol RECEIPT.
    val autoOpenCashDrawer: Boolean = true,
    /**
     * Pin del conector del cajón por el que sale el pulso: 2 (casi todos los cajones,
     * incluida la Sunmi NC010) o 5. Un cajón cableado al 5 no abre con el 2. Nunca se
     * mandan los dos: con dos cajones en «Y» se abrirían ambos. Cualquier otro valor se
     * trata como 2 (ver [ESCPOSPrinter.openCashDrawer]). Default para que las impresoras
     * ya guardadas se lean sin romperse.
     */
    val cashDrawerPin: Int = 2,
    /** [TablaDeAcentos] por nombre; null (las ya guardadas) = la de siempre. */
    val tablaDeAcentos: String? = null,
    /**
     * «Impresora genérica: corregir acentos y QR» (hz:b0c28cec:D4/D5). Apagado por default: las ya guardadas no lo
     * traen y salen exactamente como siempre. Prendido: `FS .` al inicio y el QR como imagen (ver [ESCPOSPrinter]).
     */
    val corregirAcentosYQr: Boolean = false,
    val numberOfCopies: Int = 1,
    val dateAdded: Long = System.currentTimeMillis(),
    val lastConnected: Long? = null,
) {
    val connectionTypeEnum: PrinterConnectionType
        get() = when (connectionType) {
            "bluetooth" -> PrinterConnectionType.BLUETOOTH
            "usb" -> PrinterConnectionType.USB
            "internal" -> PrinterConnectionType.INTERNAL
            else -> PrinterConnectionType.WIFI
        }

    /** La integrada de Sunmi: por su servicio, o guardada por Bluetooth como «InnerPrinter» (el nombre sólo cuenta ahí). */
    val esIntegrada: Boolean
        get() = connectionTypeEnum == PrinterConnectionType.INTERNAL ||
            (connectionTypeEnum == PrinterConnectionType.BLUETOOTH && esSunmiInner(name))

    /** El ajuste sólo vale fuera de la integrada (Codex r3, bloqueante 3): ahí no se ofrece ni se obedece. */
    val corregirAcentosYQrVigente: Boolean
        get() = corregirAcentosYQr && !esIntegrada

    /** `FS .` al inicio: la integrada de Sunmi siempre (arranca en GB18030); las demás sólo con [corregirAcentosYQr]. */
    val empiezaEnUnByte: Boolean
        get() = connectionTypeEnum == PrinterConnectionType.INTERNAL || corregirAcentosYQrVigente

    companion object {
        /** El nombre con que la integrada de Sunmi se anuncia por Bluetooth. */
        fun esSunmiInner(name: String?): Boolean = name?.replace(" ", "")?.equals("innerprinter", ignoreCase = true) == true
    }

    val paperWidth: PaperWidth
        get() = when (paperWidthMm) {
            58 -> PaperWidth.MM58
            72 -> PaperWidth.MM72
            else -> PaperWidth.MM80
        }

    val roleEnums: List<PrinterRole>
        get() = roles.mapNotNull { role ->
            PrinterRole.entries.firstOrNull { it.value == role }
        }

    val displayAddress: String
        get() = when {
            connectionTypeEnum == PrinterConnectionType.USB -> "USB"
            // "internal" es un identificador interno, no una dirección que le
            // sirva a nadie: va soldada al equipo.
            connectionTypeEnum == PrinterConnectionType.INTERNAL -> "Impresora integrada"
            port != null -> "$address:$port"
            else -> address
        }

    fun hasRole(role: PrinterRole): Boolean = roles.contains(role.value)
}

// MARK: - Discovered Printer (found during scan)

data class DiscoveredPrinter(
    val id: String,
    val name: String,
    val connectionType: PrinterConnectionType,
    val address: String,
    val port: Int? = null,
    val signalStrength: Int? = null, // Bluetooth RSSI
    /** Lo reporta el hardware (impresora integrada); null = usar el default. */
    val paperWidthMm: Int? = null,
) {
    val displayName: String
        get() = name.ifEmpty { address }

    fun toSavedPrinter(): SavedPrinter = SavedPrinter(
        name = displayName,
        connectionType = connectionType.value,
        address = address,
        port = port,
        // 🔴 Adivinar el ancho corta el ticket: 80 mm de ESC/POS en un cabezal
        // de 58 mm sale con las líneas partidas. Se respeta lo que reporta el
        // hardware cuando lo sabe.
        paperWidthMm = paperWidthMm ?: 80,
    )
}

// MARK: - Printer Status

sealed class PrinterStatus {
    data object Disconnected : PrinterStatus()
    data object Connecting : PrinterStatus()
    data object Connected : PrinterStatus()
    data object Printing : PrinterStatus()
    data class Error(val message: String) : PrinterStatus()

    /**
     * Arranque HONESTO: todavía nadie probó si esta impresora responde.
     *
     * 🔴 Antes de esto, `estadoInicial()` (en [com.avoqado.pos.printing.data.PrinterService])
     * devolvía [Disconnected] para TODA impresora que no fuera la integrada —
     * sin abrir un socket, sin mandar un byte. El letrero decía "Desconectada"
     * aunque la impresora estuviera perfecta; el cajero picaba "Conectar", el
     * socket abría al instante (la impresora SIEMPRE estuvo bien) y creía
     * haber arreglado algo. Como el estado real sólo vivía en memoria, cada
     * reinicio de la app volvía a mentir. El mismo defecto ya se había cazado
     * en agosto y arreglado SÓLO para la integrada; las de red se quedaron
     * con la mentira.
     *
     * `isConnected = false` (por herencia de [isConnected], que no la lista
     * como conectada) para que [com.avoqado.pos.printing.data.shouldReconnect]
     * la trate exactamente igual que hoy trata a [Disconnected]: reconectar
     * antes de imprimir. `shouldReconnect` es camino COMPARTIDO — lo usan
     * también los recibos y el corte de caja, no sólo las comandas — así que
     * si este estado dejara de disparar la reconexión, una impresora recién
     * arrancada se quedaría sin poder imprimir nada.
     *
     * Para WIFI, se sustituye por [Connected] o [Disconnected] en cuanto
     * [com.avoqado.pos.printing.data.PrinterService.probarTodas] mide la
     * verdad, al abrir Ajustes › Impresoras. Bluetooth y USB se QUEDAN en
     * `SinComprobar` hasta que alguien toque "Conectar" a mano — probarlas
     * sin que nadie lo pida filtraría el socket Bluetooth (no se libera tras
     * imprimir, a diferencia de WiFi) y podría disparar el diálogo de permiso
     * de USB con sólo abrir la pantalla. Ver el doc de `probar()` en
     * [com.avoqado.pos.printing.data.PrinterService] (ronda 1 de revisión).
     */
    data object SinComprobar : PrinterStatus()

    val displayName: String
        get() = when (this) {
            Disconnected -> "No responde"
            Connecting -> "Conectando..."
            Connected -> "Responde"
            Printing -> "Imprimiendo..."
            is Error -> message
            SinComprobar -> "Sin comprobar"
        }

    val isConnected: Boolean
        get() = this == Connected || this == Printing
}

// MARK: - Printer Error

sealed class PrinterException(message: String) : Exception(message) {
    companion object {
        /** Lo que lee la cajera en la tarjeta de la impresora: nunca el texto de Java, que va sólo al registro. */
        fun enLlano(e: Throwable): String = when (e) {
            is ConnectionFailed -> e.motivo
            is PrintFailed -> e.motivo
            is PrinterException -> e.message ?: "No responde"
            else -> "No responde"
        }
    }

    class NotConnected : PrinterException("Impresora no conectada")
    class ConnectionFailed(val motivo: String) : PrinterException("Error de conexión: $motivo")
    class PrintFailed(val motivo: String) : PrinterException("Error de impresión: $motivo")

    /**
     * La impresora respondió que se quedó SIN PAPEL.
     *
     * 🔴 Existe porque el puerto 9100 es fuego-y-olvido: el socket acepta los
     * bytes aunque no salga nada, así que sin preguntarle a la impresora la app
     * cantaba "Recibo impreso" con el rollo vacío. Encontrado en la T3 con una
     * EPSON TM-m30III el 2026-08-10.
     */
    class OutOfPaper : PrinterException("La impresora no tiene papel")
    class Timeout : PrinterException("Tiempo de espera agotado")

    /**
     * La impresora de red no está en su dirección y no se pudo encontrar sola, o hay varias
     * candidatas. El mensaje YA viene en palabras de cajero (ver [com.avoqado.pos.printing.data.ImpresoraMovida]):
     * sin el prefijo «Error de conexión:» ni el texto del sistema en inglés.
     */
    class NoEstaEnSuDireccion(mensaje: String) : PrinterException(mensaje)
    class PrinterNotFound : PrinterException("Impresora no encontrada")
    class BluetoothUnavailable : PrinterException("Bluetooth no disponible")
    class NetworkUnavailable : PrinterException("Red no disponible")
}

// MARK: - Receipt Data

data class ReceiptData(
    val orderNumber: String,
    val orderType: String, // "En el local", "Para llevar", etc.
    val items: List<ReceiptItem>,
    val subtotal: Int, // cents
    val taxAmount: Int, // cents
    val tipAmount: Int? = null, // cents
    val discountAmount: Int? = null, // cents
    val total: Int, // cents
    /** hz:a029cb6b:D28: el nombre de cada descuento ([descuentosDelTicket]). Sólo se pintan si suman exacto [discountAmount]. */
    val discounts: List<com.avoqado.pos.printing.receiptlayout.ReceiptDiscount>? = null,
    val paymentMethod: String? = null,
    val cardLastFour: String? = null,
    val venueName: String,
    val venueAddress: String? = null,
    val venuePhone: String? = null,
    val cashierName: String? = null,
    val customerName: String? = null,
    val date: Date = Date(),
    val transactionId: String? = null,
    val cashTendered: Int? = null, // cents
    val changeAmount: Int? = null, // cents
    /** URL del recibo digital para el QR (escanear → recibo, calificar, facturar). */
    val receiptUrl: String? = null,
    /**
     * Si este ticket se puede autofacturar. Sólo decide la LEYENDA bajo el QR
     * («…y factura» vs sólo el recibo): el QR se imprime igual en ambos casos.
     * Prometer factura donde el negocio no la tiene prendida manda al cliente a
     * un botón que no existe.
     */
    val autofacturaAvailable: Boolean = false,
    /**
     * Código opaco del comprobante pagado que cada área escanea para entregar.
     * Sólo existe en ventas materializadas desde vales; los recibos normales quedan iguales.
     */
    val areaDeliveryCode: String? = null,
    // Encabezado fiscal estilo SoftRestaurant (founder, 2026-09-01). Todos
    // opcionales: un venue sin emisor fiscal imprime el ticket de siempre.
    // 🔴 Comentario corregido (revisión de conjunto, M10): decía "Los llena ReceiptBranding
    // en PrinterService", justo lo contrario de lo que pasa desde esta fase — ReceiptBranding
    // ya NO los llena (arma el ReceiptInput directo desde ReceiptInfo/TpvSettingsRepository).
    // Cero escritores en producción hoy (verificado por grep); `ReceiptInputMapper` los
    // prefiere sobre el caché de settings sólo por si alguna pantalla los llega a poner, y
    // por ahora sólo los llenan las pruebas (`ReceiptInputMapperTest`).
    /** Razón social del emisor fiscal ("TESTARUDO CAFE S.A.P.I. DE C.V."). */
    val venueLegalName: String? = null,
    /** RFC del emisor fiscal. */
    val venueRfc: String? = null,
    /** CP fiscal (lugar de expedición del CFDI). Se imprime "Lugar de expedición: CP X". */
    val venueLugarExpedicion: String? = null,
    /** Logo del negocio ya rasterizado para el ancho del papel. Null ⇒ solo texto. */
    val venueLogoRaster: MonoRaster? = null,
    /** Isotipo de Avoqado para el pie "Powered by Avoqado". Null ⇒ solo el texto. */
    val poweredByAvoqadoRaster: MonoRaster? = null,
    /** Marca de la tarjeta del cobro ("VISA"). Sólo cuando el pago fue con tarjeta y la terminal la devolvió. */
    val cardBrand: String? = null,
    /**
     * Cuándo se REIMPRIME un ticket de una venta pasada. Null = impresión original. El ticket imprime
     * «Reimpresión: …» con esta hora y conserva `date` (la de la venta).
     */
    val reprintedAt: Date? = null,
    /** Cargo por servicio en centavos (reimpresión de un cobro único y completo; el 7b lo usará en la mesa). Null = no hubo. */
    val serviceChargeAmount: Int? = null,
    /** Comprobante de una devolución: importes en positivo y título DEVOLUCIÓN (IVA por producto, plan 7, r1 #2). */
    val isRefund: Boolean = false,
    /** Documento de una cuenta abierta; no acredita que se haya cobrado. */
    val isPreBill: Boolean = false,
    /** Saldo autoritativo de la lectura de precuenta, en centavos. Null = no disponible. */
    val paidAmount: Int? = null,
    val remainingAmount: Int? = null,
    val kind: String? = null,
    val exchange: com.avoqado.pos.printing.receiptlayout.ReceiptExchange? = null,
    /** La etiqueta del renglón del pago; `null` = «Pago:». La reimpresión de una devolución a saldo dice «Devuelto con:». */
    val paymentRowLabel: String? = null,
    /** C7: el cobro de la máquina de efectivo (su referencia, lo que se le debe y si el precio está por confirmar). */
    val cashMachine: com.avoqado.pos.printing.receiptlayout.ReceiptCashMachine? = null,
    /** Desglose de la cuenta de Mesa. Null conserva el recibo de un pago individual. */
    val pagos: List<PagoDelTicket>? = null,
    /**
     * Redondeo de efectivo (27-nov, centavos con signo). [total] sigue siendo la venta exacta; el bloque de pago imprime «Redondeo»
     * y Recibido − Cambio = total + redondeo. 0 = sin redondeo.
     */
    val cashRoundingCents: Int = 0,
) {
    val isCashPayment: Boolean
        get() = paymentMethod == "Efectivo"

    val formattedDate: String
        get() = date.toInstant()
            .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
            .format(
                java.time.format.DateTimeFormatter.ofPattern(
                    "dd/MM/yyyy HH:mm",
                    Locale("es", "MX"),
                ),
            )

    fun formattedAmount(cents: Int): String {
        return formatMoneyFromCents(cents)
    }
}

@Serializable
data class PagoDelTicket(
    val etiqueta: String,
    val montoCents: Int,
    val recibidoCents: Int? = null,
    val cambioCents: Int? = null,
    val ultimos4: String? = null,
    val redondeoCents: Int = 0,
)

// MARK: - Receipt Item

data class ReceiptItem(
    val name: String,
    val quantity: Int,
    val unitPrice: Int, // cents
    val totalPrice: Int, // cents
    val modifiers: List<String>? = null,
    val note: String? = null,
    val isCortesia: Boolean = false,
    /** Venta por peso: "0.435 kg × $420.00/kg" — se imprime bajo el nombre. Null si no hay peso. */
    val weightSummary: String? = null,
    /**
     * Origen operativo de una línea ya preparada por un área, por ejemplo
     * "Cremería · Vale 9016719357". El recibo final lo conserva para que la
     * verificación visual sea posible aun si el área no escanea el código de entrega.
     */
    val areaSourceLabel: String? = null,
    /**
     * COMBOS (founder 2026-08-18, patrón Fudo/Square/Toast) — este renglón ES el
     * nombre del combo y lleva el precio de TODO el combo; debajo van sus
     * componentes. Aditivo: false reproduce el ticket de hoy tal cual.
     */
    val isComboHeader: Boolean = false,
    /** COMBOS — producto que pertenece al combo del renglón de arriba. Se imprime
     *  indentado y SIN precio (su importe ya está en el renglón del combo). */
    val isComboComponent: Boolean = false,
    /**
     * Caja externa: los códigos que la pistola de la OTRA caja lee para este renglón, ya
     * repetidos uno por pieza (producto y extras). Vacío fuera de caja externa.
     */
    val externalCodes: List<String> = emptyList(),
) {
    val formattedPrice: String
        get() = when {
            // 🔴 DINERO: el importe del componente vive en el renglón del combo.
            // Repetirlo aquí haría que las líneas sumaran más que el combo y el
            // ticket no cuadraría consigo mismo delante del cliente.
            isComboComponent -> ""
            isCortesia -> "CORTESIA"
            else -> formatMoneyFromCents(totalPrice)
        }
}

// MARK: - Vale de área (AREA_TICKETS)

/**
 * El papel que el ÁREA le da al cliente y que la caja escanea. No es comanda (esa se queda en
 * la estación) ni recibo (ese sale pagado): es el tercer documento, el único que viaja en la mano
 * del cliente.
 *
 * Reusa [ReceiptItem] a propósito — ya sabe pintar una línea de granel con su `weightSummary`, y
 * que el vale y el recibo se vean idénticos es justo lo que hace que el cliente no note que
 * cambiaron de sistema.
 */
data class AreaTicketData(
    /** `9PPNNNNNC` — lo que va en el código de barras y en grande para teclear. */
    val areaTicketCode: String,
    /** "Cremería", "Panadería"… Es el título del vale. */
    val areaName: String,
    val items: List<ReceiptItem>,
    val totalCents: Int,
    val venueName: String? = null,
    val staffName: String? = null,
    val timestamp: Date = Date(),
    /**
     * §5.3 — configurable por venue. Algunos negocios no quieren que el cliente vea el desglose
     * antes de llegar a la caja; el vale sigue siendo escaneable sin precios.
     */
    val showPrices: Boolean = true,
    /**
     * Sale de `FulfillmentArea.fulfillmentMode`. Cambia SOLO el pie del vale, que es lo que le
     * dice al cliente si tiene que volver por su producto o ya se lo llevó.
     */
    val holdsProduct: Boolean = true,
    /**
     * Caja externa: el vale lo cobra OTRO POS. Cambia el cuerpo (extras + un código por pieza),
     * el total («Importe de referencia»), el código del vale (QR) y el pie. false = el vale de siempre.
     */
    val externalRoute: Boolean = false,
    /** Reimpresión: en caja externa sale «*** COPIA ***» (spec D14). El vale normal la ignora. */
    val isReprint: Boolean = false,
    /** Lo que el vale rebaja, en positivo. Los renglones van SIN rebaja y [totalCents] CON ella: sin decirlo, el papel no suma. */
    val discountCents: Int = 0,
) {
    val formattedTotal: String
        get() = formatMoneyFromCents(totalCents)

    /** «-$5.00», o null si no hay descuento (el papel queda como siempre). Lo leen el papel y el PDF. */
    val formattedDiscount: String?
        get() = if (discountCents > 0) formatMoneyFromCents(-discountCents) else null

    val formattedTime: String
        get() = timestamp.toInstant()
            .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale("es", "MX")))
}

// MARK: - Kitchen Ticket Data

data class KitchenTicketData(
    val orderNumber: String,
    val orderType: String,
    val tableName: String? = null,
    val items: List<KitchenItem>,
    val notes: String? = null,
    val priority: KitchenPriority = KitchenPriority.NORMAL,
    val timestamp: Date = Date(),
    val serverName: String? = null,
    /** PRINT_STATIONS — optional station label ("Cocina", "Barra", "SIN ESTACIÓN")
     *  shown in the ticket header when per-station routing is active. Additive:
     *  null (the default) reproduces today's ticket exactly. */
    val stationName: String? = null,
    /** Líneas extra bajo el bloque tipo/folio y sobre los renglones (pedido en línea: cliente, hora, pago, nota). `null` = el ticket de siempre, byte por byte. */
    val encabezado: List<String>? = null,
) {
    val formattedTime: String
        get() = timestamp.toInstant()
            .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
            .format(
                java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale("es", "MX")),
            )
}

// MARK: - Kitchen Item

data class KitchenItem(
    val name: String,
    val quantity: Int,
    val modifiers: List<String>? = null,
    val note: String? = null,
    val category: String? = null,
    /**
     * COMBOS (founder 2026-08-18, patrón Fudo: "en la comanda se imprime el nombre
     * del combo y, debajo, cada producto asociado") — este renglón ES el nombre del
     * combo. La cocina no prepara "un combo": prepara los productos de abajo, así
     * que el encabezado se imprime SIN cantidad. Aditivo: false = comanda de hoy.
     */
    val isComboHeader: Boolean = false,
    /** COMBOS — producto que pertenece al combo del renglón de arriba: se imprime
     *  indentado y CON su cantidad (que es lo que la cocina necesita). */
    val isComboComponent: Boolean = false,
)

// MARK: - Kitchen Priority

enum class KitchenPriority {
    NORMAL,
    RUSH,
    VIP,
    ;

    val displayName: String
        get() = when (this) {
            NORMAL -> ""
            RUSH -> "*** URGENTE ***"
            VIP -> "*** VIP ***"
        }
}

/** Una línea del encabezado que empieza con esta marca se imprime en negrita (la marca no sale en el papel). */
const val MARCA_NEGRITA_ENCABEZADO = "\u0001"

/** hz:15ec4b14:D25: el renglón que empieza con esta marca es un aviso, no un platillo: sale en grande y sin «1x» (la marca no sale en el papel). */
const val MARCA_SIN_CANTIDAD = "\u0002"
