package com.avoqado.pos.printing.data

import com.avoqado.pos.core.domain.printing.INICIO_DE_LA_NOTA
import com.avoqado.pos.pos.domain.juntarExtrasRepetidos
import com.avoqado.pos.pos.domain.separarNotaDelExtra
import com.avoqado.pos.inventory.data.ConteoNoAplicado
import com.avoqado.pos.printing.data.model.AreaTicketData
import com.avoqado.pos.printing.data.model.KitchenTicketData
import com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO
import com.avoqado.pos.printing.data.model.MARCA_SIN_CANTIDAD
import com.avoqado.pos.printing.data.model.MonoRaster
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.ReceiptData
import com.avoqado.pos.printing.data.model.ReceiptItem
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.printing.receiptlayout.Align
import com.avoqado.pos.printing.receiptlayout.CanonicalLayout
import com.avoqado.pos.printing.receiptlayout.ImageRef
import com.avoqado.pos.printing.receiptlayout.LogicalLine
import com.avoqado.pos.printing.receiptlayout.ReceiptInputMapper
import com.avoqado.pos.printing.receiptlayout.ReceiptLayoutInterpreter
import com.avoqado.pos.printing.receiptlayout.ReceiptText
import com.google.zxing.EncodeHintType
import com.google.zxing.WriterException
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * ESC/POS command generation for thermal printers.
 * Pure Kotlin — no external SDK needed.
 */
class ESCPOSPrinter(
    private val paperWidth: PaperWidth = PaperWidth.MM80,
    /**
     * 🔴 La impresora INTEGRADA de Sunmi arranca en MULTIBYTE (GB18030, chino)
     * — así viene de fábrica, según su manual oficial. En ese modo `ESC t 16`
     * no basta: los bytes Latin-1 que mandamos se interpretan como cabeceras
     * multibyte y la impresora se come TODO lo que sigue. Ese era el ticket en
     * blanco que ni cortaba (el corte también iba después).
     *
     * El arreglo NO es quitar el code page —el 16 (Windows-1252) siempre fue el
     * valor correcto y trae los acentos del español— sino mandar ANTES
     * `FS .` (0x1C 0x2E), que pasa la impresora a modo de un solo byte.
     * Las Epson de red/Bluetooth ya están en single-byte y no lo necesitan.
     * Una genérica china también arranca en GB18030: ésa lo recibe sólo con el ajuste
     * «Impresora genérica: corregir acentos y QR» (ver [SavedPrinter.empiezaEnUnByte]).
     */
    private val switchToSingleByteFirst: Boolean = false,
    /**
     * Corrimiento a la DERECHA, en columnas de fuente A, que se aplica con `GS L`.
     *
     * 🔴 Existe porque montar un rollo angosto con adaptadores en un cabezal más
     * ancho NO deja el papel en el origen del cabezal, y nada lo reporta: estas
     * impresoras traen sensor de PRESENCIA de papel, no de ancho ni de posición.
     * Sin el corrimiento el POS escribe a la izquierda de donde empieza el papel
     * y esos caracteres caen sobre el rodillo: el ticket sale mocho. Medido en
     * una Epson con adaptadores de 58 mm, se perdían las 6 primeras columnas de
     * CADA línea alineada a la izquierda, mientras las centradas salían enteras
     * — el `ESC a 1` las centraba sobre los 80 mm del cabezal, que casualmente
     * es donde estaba el rollo.
     *
     * 0 = sin corrimiento, y es el default: impresora nativa de 58 mm, o rollo
     * pegado al origen. Lo calibra quien instala, contando en la regla que
     * imprime [generateTestPrint].
     */
    private val leftMarginChars: Int = 0,
    /** Con qué tabla van los acentos (ver [TablaDeAcentos]). Por default la de siempre: `ESC t 16` y Latin-1. */
    private val tablaDeAcentos: TablaDeAcentos = TablaDeAcentos.WINDOWS_1252,
    /**
     * El QR como IMAGEN (`GS v 0`) en vez del comando nativo `GS ( k` (hz:b0c28cec:D5, 3-dic). Una térmica
     * genérica no conocía `GS ( k` y escribía el contenido como texto («1A21C1E1I1P0https://…»). Sólo con el
     * ajuste «Impresora genérica: corregir acentos y QR» de esa impresora; apagado, el QR sale como siempre.
     */
    private val qrComoImagen: Boolean = false,
) {
    private val buffer = ByteArrayOutputStream()

    /** «Recorrer a la derecha», con su tope. */
    private val margen = leftMarginChars.coerceIn(0, MAX_LEFT_MARGIN_CHARS)

    /**
     * Las columnas que caben en un renglón de ESTA impresora. El rollo de 58 mm se recorre dentro de un cabezal más ancho y conserva las
     * suyas; el que ya llena el cabezal pierde las del margen, y lo que se arme más largo la impresora lo parte en dos (hz:f6af617a:D1).
     */
    val columnas: Int = if (paperWidth == PaperWidth.MM58) paperWidth.charsPerLine else paperWidth.charsPerLine - margen

    // MARK: - ESC/POS Commands

    companion object {
        // Initialize printer
        val INITIALIZE = byteArrayOf(0x1B, 0x40)

        // Text alignment
        val ALIGN_LEFT = byteArrayOf(0x1B, 0x61, 0x00)
        val ALIGN_CENTER = byteArrayOf(0x1B, 0x61, 0x01)
        val ALIGN_RIGHT = byteArrayOf(0x1B, 0x61, 0x02)

        // Text formatting
        val BOLD_ON = byteArrayOf(0x1B, 0x45, 0x01)
        val BOLD_OFF = byteArrayOf(0x1B, 0x45, 0x00)
        val UNDERLINE_ON = byteArrayOf(0x1B, 0x2D, 0x01)
        val UNDERLINE_OFF = byteArrayOf(0x1B, 0x2D, 0x00)
        val DOUBLE_HEIGHT_ON = byteArrayOf(0x1B, 0x21, 0x10)
        val DOUBLE_WIDTH_ON = byteArrayOf(0x1B, 0x21, 0x20)
        val DOUBLE_HEIGHT_WIDTH_ON = byteArrayOf(0x1B, 0x21, 0x30)
        val NORMAL_SIZE = byteArrayOf(0x1B, 0x21, 0x00)

        // Feed and cut
        val LINE_FEED = byteArrayOf(0x0A)
        val FEED_LINES_5 = byteArrayOf(0x1B, 0x64, 0x05)
        val PARTIAL_CUT = byteArrayOf(0x1D, 0x56, 0x01)
        val FULL_CUT = byteArrayOf(0x1D, 0x56, 0x00)

        // Cajón: ESC p m t1 t2 — m = 0 → pin 2, m = 1 → pin 5; pulso 100 ms encendido
        // (t1 = 50 × 2 ms) y 500 ms apagado (t2 = 250 × 2 ms). 100 ms es el mínimo que pide la
        // ficha de la Sunmi NC010 (100–300 ms); antes eran 50 ms (auditoría de Codex, 2026-09-17).
        val OPEN_CASH_DRAWER = byteArrayOf(0x1B, 0x70, 0x00, 0x32, 0xFA.toByte())
        val OPEN_CASH_DRAWER_PIN_5 = byteArrayOf(0x1B, 0x70, 0x01, 0x32, 0xFA.toByte())

        // Character set (Latin America)
        // ESC t 16 = Windows-1252 (no 858, como decía el comentario viejo).
        // Trae los acentos del español.
        val CODE_PAGE_LATIN1 = byteArrayOf(0x1B, 0x74, 0x10)

        // MARK: - Área de impresión (GS L / GS W)

        /**
         * Ancho de una columna de fuente A, en puntos. Es 12 tanto a 180 como a
         * 203 dpi: la fuente se define en PUNTOS, no en milímetros. Por eso el
         * corrimiento se configura en COLUMNAS y no en mm — el número que se
         * cuenta en la regla de la página de prueba es el mismo que entra al
         * comando, sin conversiones que cambien según el modelo de impresora.
         */
        const val CHAR_WIDTH_DOTS = 12

        /**
         * Tope del corrimiento: es el desperdicio máximo posible, 48 columnas de
         * un cabezal de 80 mm menos las 32 de un rollo de 58 mm. Pedir más
         * empujaría el ticket fuera del papel por el OTRO lado.
         */
        const val MAX_LEFT_MARGIN_CHARS = 16

        /** `GS L` — margen izquierdo, en puntos desde el borde del área imprimible. */
        fun setLeftMargin(dots: Int): ByteArray =
            byteArrayOf(0x1D, 0x4C, (dots and 0xFF).toByte(), ((dots shr 8) and 0xFF).toByte())

        /** `GS W` — ancho del área de impresión, en puntos a partir del margen izquierdo. */
        fun setPrintAreaWidth(dots: Int): ByteArray =
            byteArrayOf(0x1D, 0x57, (dots and 0xFF).toByte(), ((dots shr 8) and 0xFF).toByte())

        // FS . — pasa a modo de UN SOLO BYTE. Obligatorio en la integrada de
        // Sunmi, que arranca en multibyte GB18030; sin esto el code page de
        // arriba no aplica y se come el ticket entero.
        val SINGLE_BYTE_MODE = byteArrayOf(0x1C, 0x2E)

        // MARK: - Códigos de barras 1D — modelo de ancho

        /** ~20 mm a 203 dpi. Un código bajito sólo se lee si la pistola entra derecha. */
        const val DEFAULT_BARCODE_HEIGHT_DOTS = 162

        /** Códigos por pieza del vale de caja externa: la misma altura de las etiquetas de precio. */
        const val EXTERNAL_CODE_HEIGHT_DOTS = 100

        /** Renglones en blanco tras cada código del vale (~1 cm): con uno solo la pistola de la caja leía dos. */
        const val EXTERNAL_CODE_GAP_LINES = 3

        /** Default de ESC/POS. Con 10 dígitos en CODE128-C cabe en 58 mm. */
        const val DEFAULT_MODULE_WIDTH = 3

        /** `GS w` sólo acepta 2..6 en las Epson y en los clones que las copian. */
        const val MIN_MODULE_WIDTH = 2
        const val MAX_MODULE_WIDTH = 6

        /**
         * Zona muda a CADA lado, en módulos. Es parte del símbolo, no un margen
         * estético: sin ella el decodificador no encuentra dónde empieza la
         * primera barra y falla en silencio.
         */
        const val QUIET_ZONE_MODULES = 10

        /**
         * Razón ancho:angosto que se asume para CODE39. ESC/POS no la fija y
         * cada fabricante usa la suya (2:1, 2.5:1, 3:1). Se toma la MÁS ancha:
         * suponer de menos imprime un código cortado, y un código cortado no se
         * lee — suponer de más sólo lo hace más flaco de lo necesario.
         */
        const val CODE39_WIDE_RATIO = 3

        /** CODE39 sin los `*`: los delimitadores los agrega la impresora sola. */
        private const val CODE39_CHARSET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%+-./"

        /**
         * Ancho TOTAL del símbolo en módulos, zonas mudas incluidas.
         *
         * CODE128: cada carácter —arranque, datos y verificador— son 11 módulos,
         * y el de paro 13. En modo C un carácter son DOS dígitos, así que los 10
         * del vale son 5 caracteres de datos:
         *
         *     11 (arranque) + 5×11 (datos) + 11 (verificador) + 13 (paro) = 90
         *
         * El verificador lo calcula la impresora: se cuenta para el ancho pero
         * no se manda.
         *
         * CODE39: 9 elementos por carácter (6 angostos + 3 anchos) más un
         * espacio de separación entre caracteres. Los delimitadores `*` los pone
         * la impresora, pero ocupan papel igual — por eso van +2 caracteres.
         */
        fun barcodeWidthInModules(data: String, symbology: BarcodeSymbology): Int {
            val symbolModules = when (symbology) {
                BarcodeSymbology.CODE128_C -> 11 * (1 + data.length / 2 + 1) + 13
                BarcodeSymbology.CODE128_B -> 11 * (1 + data.length + 1) + 13
                BarcodeSymbology.CODE39 -> {
                    val perChar = 6 + 3 * CODE39_WIDE_RATIO
                    (data.length + 2) * (perChar + 1) - 1
                }
            }
            return symbolModules + 2 * QUIET_ZONE_MODULES
        }

        /**
         * Baja el ancho de módulo hasta que el código quepa en el papel.
         *
         * Un vale de 10 dígitos con `moduleWidth = 4` mide 440 puntos y el rollo
         * de 58 mm imprime 384: la impresora no avisa nada, corta las últimas
         * barras y la pistola nunca pita. Más vale un código flaco que sí se lee
         * que uno holgado que sale mocho.
         *
         * Nunca baja de `MIN_MODULE_WIDTH`. Si ni al mínimo cabe —CODE39 con 10
         * dígitos en 58 mm— imprime igual al mínimo: negarse a imprimir dejaría
         * al cliente sin vale y sin poder pagar, y con el HRI abajo el cajero
         * todavía puede teclear el código a mano.
         */
        fun fittingModuleWidth(
            data: String,
            symbology: BarcodeSymbology,
            requested: Int,
            paper: PaperWidth,
        ): Int {
            val modules = barcodeWidthInModules(data, symbology)
            val start = requested.coerceIn(MIN_MODULE_WIDTH, MAX_MODULE_WIDTH)
            for (width in start downTo MIN_MODULE_WIDTH) {
                if (modules * width <= paper.dots) return width
            }
            return MIN_MODULE_WIDTH
        }

        /**
         * Traduce el payload a los bytes que espera `GS k`, o `null` si no es
         * representable en esa simbología. Nunca devuelve una trama a medias: o
         * sale completa o no sale.
         */
        internal fun encodeBarcodeData(data: String, symbology: BarcodeSymbology): ByteArray? {
            if (data.isEmpty()) return null
            return when (symbology) {
                BarcodeSymbology.CODE128_C -> {
                    // El modo C sólo sabe de dígitos y de a pares. Un payload con
                    // letras o de largo impar significa que alguien cambió el
                    // formato del vale (`9PPNNNNNNC`, 10 dígitos) sin cambiar la
                    // simbología. Se rechaza: forzar la letra a dígito imprimiría
                    // un código que escanea OTRO número — el peor de los fallos,
                    // porque escanea bien y cobra la cuenta equivocada.
                    if (data.length % 2 != 0) return null
                    if (!data.all { it in '0'..'9' }) return null
                    val pairs = ByteArray(data.length / 2) { i ->
                        ((data[2 * i] - '0') * 10 + (data[2 * i + 1] - '0')).toByte()
                    }
                    if (pairs.size + 2 > 255) return null
                    // `{C` (0x7B 0x43) selecciona el modo C. Cada par viaja como
                    // el BYTE CRUDO 0..99, no como texto: "00" es 0x00.
                    byteArrayOf(0x7B, 0x43) + pairs
                }

                BarcodeSymbology.CODE128_B -> {
                    // ASCII imprimible, uno por símbolo. `{` se rechaza: en `GS k` abre un
                    // cambio de conjunto, y mandarlo crudo imprimiría un código que escanea
                    // OTRA cosa — mejor caer a texto.
                    if (data.length + 2 > 255) return null
                    if (!data.all { it in ' '..'~' && it != '{' }) return null
                    byteArrayOf(0x7B, 0x42) + data.toByteArray(Charsets.US_ASCII)
                }

                BarcodeSymbology.CODE39 -> {
                    if (data.length > 255) return null
                    if (!data.all { it in CODE39_CHARSET }) return null
                    data.toByteArray(Charsets.US_ASCII)
                }
            }
        }

        /**
         * El ESC/POS de una impresora guardada: la ÚNICA puerta de recibos, comandas, vales, etiquetas y página de
         * prueba. Sin el ajuste «Impresora genérica» sale idéntico a antes del ajuste (hz:b0c28cec:D4/D5).
         */
        fun para(printer: SavedPrinter) = ESCPOSPrinter(
            paperWidth = printer.paperWidth,
            switchToSingleByteFirst = printer.empiezaEnUnByte,
            leftMarginChars = printer.leftMarginChars,
            tablaDeAcentos = TablaDeAcentos.deGuardada(printer.tablaDeAcentos),
            qrComoImagen = printer.corregirAcentosYQrVigente,
        )

        /**
         * El QR como imagen para `GS v 0`: cada módulo es un cuadro de `moduleSize` puntos, igual que
         * el punto del comando nativo. Lleva alrededor 4 módulos en blanco (la zona muda del estándar), dentro
         * de la imagen: hay papeles que ponen texto pegado al QR, como la tarjeta de regalo, y un margen
         * («Recorrer a la derecha») puede comerse el blanco de los lados (Codex r3 y r4). Corrección M. Si no cabe en `maxDots`, baja el punto
         * hasta que quepa; `null` si ni a 1 punto cabe o el contenido no entra en un QR.
         *
         * Un contenido con letras fuera de ASCII va en UTF-8 con su marca (ECI), como lo leen los
         * teléfonos; el ASCII va sin marca, igual que antes.
         */
        internal fun qrRaster(data: String, moduleSize: Int, maxDots: Int): MonoRaster? {
            if (data.isEmpty()) return null
            val hints = if (data.all { it.code < 0x80 }) null else mapOf(EncodeHintType.CHARACTER_SET to "UTF-8")
            val matrix = try {
                Encoder.encode(data, ErrorCorrectionLevel.M, hints).matrix
            } catch (_: WriterException) {
                return null
            }
            val n = matrix.width
            // El ancho viaja en bytes (de 8 en 8 puntos): el redondeo también tiene que caber (Codex r5).
            var m = minOf(moduleSize.coerceIn(1, 16), maxDots / (n + 8))
            while (m >= 1 && ((n + 8) * m + 7) / 8 * 8 > maxDots) m--
            if (m < 1) return null
            val q = 4 * m
            val side = n * m + 2 * q
            val widthBytes = (side + 7) / 8
            val bits = ByteArray(widthBytes * side)
            for (y in 0 until n * m) {
                for (x in 0 until n * m) {
                    if (matrix.get(x / m, y / m).toInt() == 1) {
                        val i = (y + q) * widthBytes + (x + q) / 8
                        bits[i] = (bits[i].toInt() or (0x80 ushr ((x + q) % 8))).toByte()
                    }
                }
            }
            return MonoRaster(side, side, bits)
        }
    }

    // MARK: - Buffer Management

    fun reset() {
        buffer.reset()
        appendCommand(INITIALIZE)
        if (switchToSingleByteFirst) appendCommand(SINGLE_BYTE_MODE)
        appendCommand(byteArrayOf(0x1B, 0x74, tablaDeAcentos.escT))   // ESC t 16 = CODE_PAGE_LATIN1, como siempre
        applyPrintArea()
    }

    /**
     * Le dice a la impresora CUÁL es su área de impresión, en vez de dejarla con
     * la de fábrica.
     *
     * Sin esto, elegir 58 mm sólo cambiaba cuántos caracteres arma la app: la
     * impresora seguía creyendo que su papel mide 80 mm. Dos consecuencias, y
     * las dos se veían en el papel:
     *
     * 1. El origen quedaba fuera del rollo angosto → ticket mocho de la
     *    izquierda (lo que arregla [leftMarginChars]).
     * 2. La impresora daba vuelta a la línea a las 48 columnas y no a las 32, así
     *    que una línea larga se salía del papel en vez de partirse.
     *
     * Va DESPUÉS de `ESC @`, que es justo lo que resetea ambos valores: así se
     * fijan siempre desde un estado conocido. Si margen + ancho se pasaran del
     * área real, la impresora recorta sola el ancho (spec de `GS W`), así que
     * pedir de más nunca es un error duro.
     */
    private val marginDots: Int get() = margen * CHAR_WIDTH_DOTS

    private fun applyPrintArea() {
        appendCommand(setLeftMargin(marginDots))
        appendCommand(setPrintAreaWidth(paperWidth.dots))
    }

    fun getData(): ByteArray = buffer.toByteArray()

    // MARK: - Command Helpers

    private fun appendCommand(command: ByteArray) {
        buffer.write(command)
    }

    private fun appendText(text: String) {
        if (tablaDeAcentos != TablaDeAcentos.WINDOWS_1252) {
            buffer.write(tablaDeAcentos.codificar(text))
            return
        }
        // Use Latin-1 for Spanish character support, fallback to UTF-8
        try {
            buffer.write(text.toByteArray(Charsets.ISO_8859_1))
        } catch (_: Exception) {
            buffer.write(text.toByteArray(Charsets.UTF_8))
        }
    }

    // MARK: - Text Formatting

    fun setAlignment(alignment: TextAlignment) {
        when (alignment) {
            TextAlignment.LEFT -> appendCommand(ALIGN_LEFT)
            TextAlignment.CENTER -> appendCommand(ALIGN_CENTER)
            TextAlignment.RIGHT -> appendCommand(ALIGN_RIGHT)
        }
    }

    fun setBold(enabled: Boolean) {
        appendCommand(if (enabled) BOLD_ON else BOLD_OFF)
    }

    fun setUnderline(enabled: Boolean) {
        appendCommand(if (enabled) UNDERLINE_ON else UNDERLINE_OFF)
    }

    fun setDoubleHeight(enabled: Boolean) {
        appendCommand(if (enabled) DOUBLE_HEIGHT_ON else NORMAL_SIZE)
    }

    fun setLargeText(enabled: Boolean) {
        appendCommand(if (enabled) DOUBLE_HEIGHT_WIDTH_ON else NORMAL_SIZE)
    }

    /**
     * Título centrado en letra grande, que CAE a tamaño normal cuando no cabe.
     *
     * El doble ancho gasta DOS columnas por carácter: en 58 mm entran 16, no 32.
     * "PRUEBA DE IMPRESIÓN" mide 19, o sea 38 columnas.
     *
     * Antes esto no se veía porque el sobrante se iba fuera del papel. Al fijar
     * el área con `GS W` la impresora ya parte la línea, y entonces el nombre de
     * la sucursal salía cortado a la mitad en el recibo. Ninguna de las dos
     * conductas sirve, y por eso no basta con "que dé vuelta": un
     * [com.avoqado.pos.printing.data.model.AreaTicketData.areaTicketCode]
     * partido en dos renglones es un vale que la caja no puede leer de un
     * vistazo, y un nombre de sucursal a medias parece un ticket defectuoso.
     *
     * Letra normal COMPLETA le gana a letra grande PARTIDA.
     */
    fun printTitle(text: String, bold: Boolean = false) {
        setLargeText(text.length * 2 <= columnas)
        if (bold) setBold(true)
        printLine(text)
        if (bold) setBold(false)
        setLargeText(false)
    }

    // MARK: - Printing

    fun printLine(text: String = "") {
        appendText(text)
        appendCommand(LINE_FEED)
    }

    fun feedLines(count: Int = 1) {
        repeat(count) { appendCommand(LINE_FEED) }
    }

    fun cut(partial: Boolean = true) {
        appendCommand(FEED_LINES_5)
        appendCommand(if (partial) PARTIAL_CUT else FULL_CUT)
    }

    /** [pin] 5 usa el pin 5 del conector; cualquier otro valor, el 2 de siempre. */
    fun openCashDrawer(pin: Int = 2) {
        appendCommand(if (pin == 5) OPEN_CASH_DRAWER_PIN_5 else OPEN_CASH_DRAWER)
    }

    /**
     * Imprime un código QR con los comandos NATIVOS de ESC/POS (`GS ( k`,
     * modelo 2). Es lo que soportan las Epson de red/Bluetooth y la mayoría de
     * cabezales térmicos; en la integrada de Sunmi hay que probarlo (si no lo
     * dibuja, se cae a ráster — pero primero lo nativo, que es nítido y liviano).
     *
     * `moduleSize` = tamaño del punto (1–16). 6–8 da un QR cómodo de escanear en
     * 80 mm sin comerse el rollo.
     *
     * Con [qrComoImagen] (el ajuste «Impresora genérica»), el mismo QR va como imagen `GS v 0`: mismo
     * punto, bajándolo si no cabe en el área más chica de ese papel menos el margen (una imagen que no
     * cabe se recorta y no se lee; Codex r1 y r2); si ni a 1 punto cabe, el contenido en texto.
     */
    fun printQr(data: String, moduleSize: Int = 7) {
        if (!qrComoImagen) return printQrNativo(data, moduleSize)
        // Contra el área más chica conocida para ese papel, no contra `dots`: una Epson a 180 dpi imprime 360 puntos en
        // 58 mm y 512 en 80, y una imagen que no cabe se RECORTA (el QR nativo se omitía). Menos el margen de `GS L`
        // (Codex r1 y r2). ponytail: el ancho real del cabezal no se conoce; si algún día se mide, se usa ése.
        val anchoSeguro = when (paperWidth) { PaperWidth.MM58 -> 360; PaperWidth.MM80, PaperWidth.MM72 -> 512 }
        val raster = qrRaster(data, moduleSize, anchoSeguro - marginDots)
        if (raster == null || !printRaster(raster)) printLine(data)
    }

    private fun printQrNativo(data: String, moduleSize: Int) {
        // UTF-8, igual que avoqado-ios: los lectores de QR de los teléfonos leen UTF-8, y en Latin-1
        // una «ñ» daba otros bytes y otra longitud, y un carácter fuera de Latin-1 se perdía.
        val bytes = data.toByteArray(Charsets.UTF_8)
        // Modelo 2
        appendCommand(byteArrayOf(0x1D, 0x28, 0x6B, 0x04, 0x00, 0x31, 0x41, 0x32, 0x00))
        // Tamaño de módulo
        appendCommand(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x43, moduleSize.coerceIn(1, 16).toByte()))
        // Corrección de errores M (más tolerante a manchas del cabezal que L)
        appendCommand(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x45, 0x31))
        // Cargar datos: pL,pH = longitud + 3
        val len = bytes.size + 3
        appendCommand(byteArrayOf(0x1D, 0x28, 0x6B, (len and 0xFF).toByte(), ((len shr 8) and 0xFF).toByte(), 0x31, 0x50, 0x30))
        appendCommand(bytes)
        // Imprimir el símbolo del buffer
        appendCommand(byteArrayOf(0x1D, 0x28, 0x6B, 0x03, 0x00, 0x31, 0x51, 0x30))
    }

    /**
     * Imprime una imagen monocroma con `GS v 0` (ráster). Es el único camino
     * para un LOGO: ESC/POS no tiene "imagen nativa" como sí tiene QR y barras.
     *
     * Devuelve `false` **sin escribir un solo byte** cuando la imagen no cabe
     * en el papel — mismo contrato que [printBarcode]: qué firmware recorta y
     * cuál descarta la trama entera varía por fabricante, y un logo mocho o un
     * ticket comido es peor que caer al texto. El que llama imprime el nombre
     * en texto de todos modos, así que el ticket nunca se queda sin identidad.
     */
    fun printRaster(raster: MonoRaster): Boolean {
        if (raster.widthDots > paperWidth.dots) return false
        appendCommand(
            byteArrayOf(
                0x1D, 0x76, 0x30, 0x00,
                (raster.widthBytes and 0xFF).toByte(), ((raster.widthBytes shr 8) and 0xFF).toByte(),
                (raster.heightDots and 0xFF).toByte(), ((raster.heightDots shr 8) and 0xFF).toByte(),
            ),
        )
        appendCommand(raster.bits)
        return true
    }

    // MARK: - Códigos de barras 1D (vale de área)

    /**
     * Simbologías 1D del vale de área. `functionCode` es la `m` del comando
     * `GS k` en su **función B** (`GS k m n d1…dn`), la que lleva la longitud
     * explícita.
     */
    enum class BarcodeSymbology(internal val functionCode: Int) {
        /**
         * CODE128 en **modo C**: empaqueta DOS dígitos por símbolo, así que los
         * 10 del vale ocupan la mitad de papel que en CODE39. Es el default
         * porque la pistola del cliente de Culiacán lo lee — probado contra su
         * hardware el 2026-07-28.
         */
        CODE128_C(73),

        /**
         * CODE128 en **modo B**: ASCII imprimible, uno por símbolo. Es el que usa la etiqueta de
         * precio cuando el SKU trae letras (`CAF-01`), donde el modo C no puede.
         */
        CODE128_B(73),

        /**
         * CODE39 — la simbología de su sistema actual (los asteriscos del texto
         * legible son su firma). Queda como respaldo configurable por si aparece
         * una pistola vieja que no lea 128. Ojo: con 10 dígitos NO cabe en 58 mm
         * ni al ancho de módulo mínimo (ver `barcodeWidthInModules`); necesita
         * rollo de 80 mm.
         */
        CODE39(69),
    }

    /** `GS H` — dónde imprime la impresora el texto legible (HRI) del código. */
    enum class HriPosition(internal val value: Int) {
        NONE(0),
        ABOVE(1),
        BELOW(2),
        BOTH(3),
    }

    /**
     * Imprime un código de barras 1D con `GS k` NATIVO de ESC/POS — mismo
     * criterio que `printQr`: lo nativo sale nítido, no depende de rasterizar y
     * pesa unos cuantos bytes.
     *
     * Se usa la **función B** (`GS k m n d1…dn`, con longitud explícita) y no la
     * función A (terminada en NUL) porque CODE128 modo C manda el par "00" como
     * un byte `0x00`: con la variante terminada en NUL un código como
     * `9470000013` se cortaría a la mitad y la impresora escupiría el resto como
     * texto suelto.
     *
     * Devuelve `false` **sin escribir un solo byte** cuando el payload no es
     * codificable. NO lanza: aquí el fail-safe no puede ser dejar el ticket a
     * medias, porque sin vale impreso el cliente no puede pagar. El que llama
     * cae a texto plano y el cajero lo teclea:
     *
     * ```
     * if (!printer.printBarcode(codigo)) printer.printLine(codigo)
     * ```
     *
     * No alinea ni alimenta papel: eso lo decide el que arma el vale, igual que
     * con el QR.
     */
    fun printBarcode(
        data: String,
        symbology: BarcodeSymbology = BarcodeSymbology.CODE128_C,
        heightDots: Int = DEFAULT_BARCODE_HEIGHT_DOTS,
        moduleWidth: Int = DEFAULT_MODULE_WIDTH,
        hriPosition: HriPosition = HriPosition.BELOW,
    ): Boolean {
        // Codificar ANTES de tocar el buffer. Si se emitieran primero GS h/GS w/
        // GS H y después resultara que el payload no sirve, el ticket se quedaría
        // con tres comandos huérfanos que además cambian el estado de la
        // impresora para todo lo que venga detrás.
        val payload = encodeBarcodeData(data, symbology) ?: return false

        val height = heightDots.coerceIn(1, 255)
        val width = fittingModuleWidth(data, symbology, moduleWidth, paperWidth)

        // GS h n — altura del código en puntos
        appendCommand(byteArrayOf(0x1D, 0x68, height.toByte()))
        // GS w n — ancho de la barra angosta, ya ajustado al papel
        appendCommand(byteArrayOf(0x1D, 0x77, width.toByte()))
        // GS H n — posición del texto legible
        appendCommand(byteArrayOf(0x1D, 0x48, hriPosition.value.toByte()))
        // GS k m n — cabecera; los datos van aparte porque pueden traer 0x00
        appendCommand(byteArrayOf(0x1D, 0x6B, symbology.functionCode.toByte(), payload.size.toByte()))
        appendCommand(payload)
        return true
    }

    // MARK: - Formatting Helpers

    fun printDivider(char: Char = '-') {
        printLine(String(CharArray(columnas) { char }))
    }

    fun printDoubleDivider() {
        printDivider('=')
    }

    /**
     * Una línea de la regla de calibración: [tens] da la fila de decenas y
     * `false` la de unidades. Mide EXACTAMENTE lo que la impresora acepta por
     * línea y va alineada a la izquierda a propósito.
     *
     * El papel la recorta solo, y ahí está el truco: **el primer número que se
     * alcanza a leer ES el corrimiento que hay que configurar.** Es la única
     * manera de medirlo, porque estas impresoras no traen sensor de ancho ni de
     * posición del rollo — de qué lado se puso el adaptador no lo sabe ni la
     * impresora ni el protocolo, sólo quien lo instaló.
     *
     * Como se imprime con el margen YA aplicado, también sirve de verificación:
     * si la regla empieza en 0, la impresora está bien calibrada.
     */
    private fun calibrationRuler(tens: Boolean): String =
        (0 until columnas).joinToString("") { i ->
            when {
                !tens -> ('0' + i % 10).toString()
                i < 10 -> " "
                else -> ('0' + (i / 10) % 10).toString()
            }
        }

    /** Print two columns (left and right aligned) */
    fun printTwoColumns(left: String, right: String) {
        val maxWidth = columnas
        val rightLen = right.length
        // No cabe ni solo («Mesa 10 · ¡MARCHAR Plato fuerte!» en un rollo de 58 mm): va abajo, en los renglones que ocupe. Antes
        // `take` con un número negativo tronaba y la hoja entera no salía, en cada reintento (hz:d97109a2:D4).
        if (rightLen >= maxWidth) {
            printLine(left)
            right.chunked(maxWidth).forEach { printLine(it) }
            return
        }
        val leftLen = minOf(left.length, maxWidth - rightLen - 1)
        val paddingLen = maxWidth - leftLen - rightLen

        val truncatedLeft = left.take(leftLen)
        val padding = " ".repeat(maxOf(paddingLen, 1))

        printLine("$truncatedLeft$padding$right")
    }

    /** Print three columns (quantity, name, price) */
    fun printThreeColumns(qty: String, name: String, price: String) {
        val maxWidth = columnas
        val qtyWidth = 4
        // Un importe de 11 o más («$123,456.78») le quita el sitio al nombre, no parte el renglón.
        val priceWidth = maxOf(10, price.length)

        val nameWidth = maxWidth - qtyWidth - priceWidth
        val truncatedName = name.take(nameWidth - 1)

        val qtyPadded = qty.padEnd(qtyWidth)
        val namePadded = truncatedName.padEnd(nameWidth)
        val pricePadded = price.padStart(priceWidth)

        printLine("$qtyPadded$namePadded$pricePadded")
    }

    // MARK: - Ticket de venta desde líneas lógicas

    /**
     * Líneas lógicas del intérprete → bytes. Es la ÚNICA traducción a ESC/POS del ticket de venta.
     * avoqado-ios `ESCPOSPrinter.renderReceipt` produce los MISMOS bytes y
     * `ReceiptEscPosGoldenTest` lo prueba en los dos lados.
     *
     * `rasterFor(ref, widthPct)` entrega la imagen ya escalada; null = no hay imagen y no se escribe
     * nada (el texto que acompaña a la imagen ya viene en las líneas).
     */
    fun renderReceipt(lines: List<LogicalLine>, rasterFor: (ImageRef, Int) -> MonoRaster?): ByteArray {
        reset()
        for (line in lines) {
            when (line) {
                is LogicalLine.Text -> {
                    setAlignment(line.align.toTextAlignment())
                    // `ESC ! 0x30` reescribe el modo completo (negritas incluidas): va ANTES de `ESC E 1`.
                    if (line.double) setLargeText(true)
                    if (line.bold) setBold(true)
                    printLine(ReceiptText.force(line.text))
                    if (line.bold) setBold(false)
                    if (line.double) setLargeText(false)
                }
                // Ni el `ESC a` sale si el ráster no cabe: printRaster lo rechazaría y quedaría una
                // alineación suelta que iOS no escribe (y el golden de bytes dejaría de coincidir).
                is LogicalLine.Image -> rasterFor(line.ref, line.widthPct)
                    ?.takeIf { it.widthDots <= paperWidth.dots }
                    ?.let {
                        setAlignment(line.align.toTextAlignment())
                        printRaster(it)
                    }
                is LogicalLine.Qr -> {
                    setAlignment(TextAlignment.CENTER)
                    printQr(line.data)
                }
                is LogicalLine.Barcode -> {
                    setAlignment(TextAlignment.CENTER)
                    printBarcode(line.data)
                }
                is LogicalLine.Feed -> feedLines(line.lines)
                LogicalLine.Cut -> cut()
            }
        }
        return getData()
    }

    private fun Align.toTextAlignment(): TextAlignment = when (this) {
        Align.LEFT -> TextAlignment.LEFT
        Align.CENTER -> TextAlignment.CENTER
        Align.RIGHT -> TextAlignment.RIGHT
    }

    // MARK: - Receipt Generation

    /**
     * El ticket de venta con la receta CANÓNICA y sin caché de settings.
     *
     * 🔴 **NO se llama desde producción**, y por eso lleva `@VisibleForTesting`. Quien la use
     * imprime (a) con un `ESCPOSPrinter` que quizá no traiga el `FS .` de la integrada de Sunmi
     * —papel EN BLANCO— y (b) sin la receta ni el encabezado fiscal del negocio, porque pasa
     * `info = null`. El camino real es `PrinterService.printReceipt`, que arma el plan con
     * `ReceiptBranding` y llama a [renderReceipt]. Aquí sólo vive para las pruebas del intérprete
     * y de la canónica.
     */
    @androidx.annotation.VisibleForTesting
    fun generateReceipt(receipt: ReceiptData): ByteArray {
        val input = ReceiptInputMapper.map(
            receipt = receipt,
            info = null,
            // D15: un logo que no cabe en el papel es lo mismo que no tener logo — sin hueco.
            hasLogo = receipt.venueLogoRaster?.let { it.widthDots <= paperWidth.dots } == true,
            timezone = VenueTimeZone.timeZoneFor().id,
            appVersion = null,
        )
        val lines = ReceiptLayoutInterpreter.interpret(CanonicalLayout.BLOCKS, input, columnas)
        return renderReceipt(lines) { ref, _ -> if (ref == ImageRef.LOGO) receipt.venueLogoRaster else receipt.poweredByAvoqadoRaster }
    }

    // MARK: - Kitchen Ticket Generation

    fun generateKitchenTicket(ticket: KitchenTicketData): ByteArray {
        reset()

        // Priority banner
        if (ticket.priority.displayName.isNotEmpty()) {
            setAlignment(TextAlignment.CENTER)
            printTitle(ticket.priority.displayName, bold = true)
            printLine()
        }

        // Header — PRINT_STATIONS: the station IS the title when per-station routing
        // resolved one ("BARRA", "SIN ESTACIÓN"…). A bar ticket titled "COCINA" is
        // wrong/confusing for staff. Falls back to "COCINA" when there is no station
        // (legacy single-ticket path) so old tickets stay byte-for-byte unchanged.
        setAlignment(TextAlignment.CENTER)
        printTitle(ticket.stationName?.uppercase(Locale("es", "MX")) ?: "COCINA")

        printDoubleDivider()

        // Order info
        setAlignment(TextAlignment.LEFT)
        setBold(true)
        printTwoColumns("Folio:", ticket.orderNumber)
        setBold(false)
        printTwoColumns("Hora:", ticket.formattedTime)
        // hz:0dc01bdd:D1: «Mesa 5 · Para llevar · Postres» ya no cabe junto a su título: baja entera, sin cortarlo ni partir palabras.
        ReceiptText.twoColumnLines("Tipo:", ticket.orderType, columnas).forEach { printLine(it) }

        ticket.tableName?.let {
            setDoubleHeight(true)
            printTwoColumns("Mesa:", it)
            setDoubleHeight(false)
        }

        ticket.serverName?.let {
            printTwoColumns("Mesero:", it)
        }

        // Pedido en línea: a quién se le entrega y cuánto cobrar. Sin encabezado no se emite NI un byte.
        // El texto viene de fuera (la tienda web): sin bytes de control, nunca un comando a la impresora (PR #53).
        ticket.encabezado?.forEach { linea ->
            val negrita = linea.startsWith(MARCA_NEGRITA_ENCABEZADO)
            if (negrita) setBold(true)
            val texto = linea.removePrefix(MARCA_NEGRITA_ENCABEZADO).filterNot { it.isISOControl() }
            // hz:15ec4b14:D25: la nota de la cuenta, si es larga, baja de renglón entre palabras. Lo demás (un pedido en línea) sale como siempre.
            if (linea.startsWith(INICIO_DE_LA_NOTA)) ReceiptText.wrap(texto, paperWidth.charsPerLine).forEach { printLine(it) } else printLine(texto)
            if (negrita) setBold(false)
        }

        printDoubleDivider()

        // Items - Large and clear
        setDoubleHeight(true)
        for (item in ticket.items) {
            if (item.name.startsWith(MARCA_SIN_CANTIDAD)) {
                ReceiptText.wrap(item.name.filterNot { it.isISOControl() }, paperWidth.charsPerLine).forEach { printLine(it) }
                continue
            }
            // COMBOS (Fudo: "en la comanda se imprime el nombre del combo y, debajo,
            // cada producto asociado") — el encabezado sale SIN cantidad (la cocina no
            // prepara "un combo") y sus productos indentados CON la suya. Sin combos
            // ninguna bandera se prende y la comanda sale igual que siempre.
            printLine(
                when {
                    item.isComboHeader -> item.name
                    item.isComboComponent -> "  ${item.quantity}x ${item.name}"
                    else -> "${item.quantity}x ${item.name}"
                },
            )
            setDoubleHeight(false)

            item.modifiers?.let(::juntarExtrasRepetidos)?.forEach { modifier ->
                // D40: la nota de la parte, en negritas DEBAJO de su parte (como «Nota:» del artículo).
                val (parte, nota) = separarNotaDelExtra(modifier)
                printLine("   -> $parte")
                if (nota != null) {
                    setBold(true)
                    printLine("      Nota: $nota")
                    setBold(false)
                }
            }
            item.note?.let {
                setBold(true)
                printLine("   Nota: $it")
                setBold(false)
            }

            setDoubleHeight(true)
        }
        setDoubleHeight(false)

        // General notes
        ticket.notes?.let {
            printDoubleDivider()
            setBold(true)
            printLine("NOTAS:")
            setBold(false)
            printLine(it)
        }

        printDoubleDivider()

        // Timestamp (in venue timezone)
        setAlignment(TextAlignment.CENTER)
        val ticketTime = ticket.timestamp.toInstant()
            .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
            .format(
                java.time.format.DateTimeFormatter.ofPattern(
                    "dd/MM/yyyy HH:mm:ss",
                    Locale("es", "MX"),
                ),
            )
        printLine(ticketTime)

        cut()

        return getData()
    }

    // MARK: - Vale de área (AREA_TICKETS)

    /**
     * El vale que el área entrega al cliente y que la caja escanea.
     *
     * Dos decisiones de maquetación que no son estéticas:
     *
     * 1. **El código va DOS veces**: como código de barras y en texto grande abajo. El HRI que
     *    imprime la propia impresora bajo las barras es diminuto, y este papel viaja en la mano
     *    de alguien por una cremería — se moja, se arruga y se dobla. Cuando la pistola no lee,
     *    lo único que salva la venta es que el cajero pueda teclear 10 dígitos.
     * 2. **Si el código de barras falla, el vale se imprime igual.** `printBarcode` devuelve
     *    `false` sin escribir bytes; aquí eso sólo significa quedarse sin barras, nunca quedarse
     *    sin vale. Un vale sin barras se teclea; un vale que no salió es un cliente parado en el
     *    mostrador con su jamón rebanado y sin forma de pagarlo.
     */
    fun generateAreaTicket(
        ticket: AreaTicketData,
        symbology: BarcodeSymbology = BarcodeSymbology.CODE128_C,
    ): ByteArray {
        reset()

        setAlignment(TextAlignment.CENTER)
        ticket.venueName?.let { printLine(it) }

        // El área ES el título: el cliente puede traer tres vales en la mano y tiene que
        // distinguirlos de un vistazo.
        printTitle(ticket.areaName.uppercase(Locale("es", "MX")), bold = true)

        // D14: si el primer papel sí salió, el cajero de la otra caja ve que éste es la copia.
        if (ticket.externalRoute && ticket.isReprint) {
            setBold(true)
            printLine("*** COPIA ***")
            setBold(false)
            printLine("Sustituye al vale ${ticket.areaTicketCode}")
        }

        printDoubleDivider()

        setAlignment(TextAlignment.LEFT)
        printTwoColumns("Vale #:", ticket.areaTicketCode)
        printTwoColumns("Hora:", ticket.formattedTime)
        ticket.staffName?.let { printTwoColumns("Atendió:", it) }

        printDivider()

        for (item in ticket.items) {
            if (ticket.showPrices) {
                printThreeColumns(item.quantity.toString(), item.name, item.formattedPrice)
            } else {
                printTwoColumns("${item.quantity}x", item.name)
            }
            // Granel: "0.435 kg × $420.00/kg" bajo el nombre, igual que en el recibo.
            item.weightSummary?.let { printLine("   $it") }
            item.note?.let { printLine("   Nota: $it") }
            if (ticket.externalRoute) printExternalLineCodes(item)
        }

        if (ticket.showPrices) {
            printDivider()
            ticket.formattedDiscount?.let { printTwoColumns("Descuento:", it) }
            // `ESC !` reescribe el modo completo (su bit de negritas es 0): el tamaño va ANTES de `ESC E 1` (D27).
            setDoubleHeight(true)
            setBold(true)
            // Caja externa: Avoqado no cobra; su total es una referencia (spec 2026-09-30 D8).
            printTwoColumns(if (ticket.externalRoute) "Importe de referencia" else "TOTAL", ticket.formattedTotal)
            setBold(false)
            setDoubleHeight(false)
        }

        printDoubleDivider()

        // El código, en barras y en grande. Ver el punto 1 del KDoc. En caja externa va en QR:
        // la pistola 1D de la otra caja no lo levanta y no lo busca como producto (D7).
        setAlignment(TextAlignment.CENTER)
        if (ticket.externalRoute) {
            printQr(ticket.areaTicketCode, moduleSize = 6)
        } else {
            printBarcode(ticket.areaTicketCode, symbology = symbology)
        }
        printLine()
        printTitle(ticket.areaTicketCode, bold = true)

        printLine()
        if (ticket.externalRoute) {
            printLine("No es comprobante de pago.")
            printLine("Pásalo en la caja principal.")
        } else {
            printLine("Presenta este vale en caja")
        }
        if (ticket.holdsProduct) {
            setBold(true)
            printLine("Tu producto te espera aquí")
            setBold(false)
            printLine(if (ticket.externalRoute) "Regresa con tu ticket de la caja" else "Regresa con el ticket pagado")
        }

        printDoubleDivider()
        cut()

        return getData()
    }

    /**
     * Caja externa (spec 2026-09-30 D6/D15): bajo el renglón, sus extras y un código por pieza —
     * CODE128-C si es numérico par, si no B, si no texto — y SÓLO si las barras caben al ancho
     * mínimo: `fittingModuleWidth` imprime al mínimo aunque no quepa, y unas barras cortadas ni se
     * leen ni caen al texto. Tres renglones en blanco entre códigos para que la pistola no lea dos.
     */
    private fun printExternalLineCodes(item: ReceiptItem) {
        item.modifiers?.let(::juntarExtrasRepetidos)?.forEach { printLine("   + $it") }
        if (item.externalCodes.isEmpty()) return
        setAlignment(TextAlignment.CENTER)
        for (code in item.externalCodes) {
            val symbology = listOf(BarcodeSymbology.CODE128_C, BarcodeSymbology.CODE128_B).firstOrNull {
                encodeBarcodeData(code, it) != null &&
                    barcodeWidthInModules(code, it) * MIN_MODULE_WIDTH <= paperWidth.dots
            }
            val dibujado = symbology != null && printBarcode(code, symbology, heightDots = EXTERNAL_CODE_HEIGHT_DOTS)
            if (!dibujado) printLine(code)
            feedLines(EXTERNAL_CODE_GAP_LINES)
        }
        setAlignment(TextAlignment.LEFT)
    }

    // MARK: - Price Labels

    /**
     * Etiquetas de precio para el anaquel (PRO `PRICE_LABELS`). Una por copia, cada una con su
     * corte, para que se desprendan sueltas.
     *
     * El código va en CODE128-C si es numérico par (más compacto), si no en CODE128-B; si ninguno
     * lo puede dibujar se imprime como TEXTO: una etiqueta sin barras todavía se teclea, una sin
     * código no.
     */
    fun generatePriceLabels(etiquetas: List<EtiquetaDePrecio>): ByteArray {
        reset()
        for (etiqueta in etiquetas) repeat(etiqueta.copias.coerceAtLeast(0)) {
            setAlignment(TextAlignment.CENTER)
            etiqueta.negocio?.let { printLine(it) }
            setBold(true)
            printLine(etiqueta.nombre)
            setBold(false)
            printTitle(etiqueta.precio, bold = true)
            etiqueta.codigo?.let { codigo ->
                val dibujado = printBarcode(codigo, BarcodeSymbology.CODE128_C, heightDots = 100) ||
                    printBarcode(codigo, BarcodeSymbology.CODE128_B, heightDots = 100)
                if (!dibujado) printLine(codigo)
            }
            cut()
        }
        return getData()
    }

    // MARK: - Inventory List

    /** «Lista de inventario»: toda la relación de existencias en UNA tira, por sección. */
    fun generateInventoryList(lista: ListaDeInventario): ByteArray {
        reset()
        setAlignment(TextAlignment.CENTER)
        lista.negocio?.let { printLine(it) }
        printTitle("INVENTARIO", bold = true)
        printLine(lista.fecha)
        printDoubleDivider()
        setAlignment(TextAlignment.LEFT)
        val secciones = lista.secciones.filter { it.renglones.isNotEmpty() }
        for (seccion in secciones) {
            setBold(true)
            printLine("${seccion.titulo} (${seccion.renglones.size})")
            setBold(false)
            printDivider()
            for (r in seccion.renglones) {
                printTwoColumns(r.nombre, r.existencia)
                r.sku?.takeIf { it.isNotBlank() }?.let { printLine("  SKU: $it") }
            }
            printLine()
        }
        printDoubleDivider()
        setAlignment(TextAlignment.CENTER)
        val total = secciones.sumOf { it.renglones.size }
        printLine("Total: $total ${if (total == 1) "producto" else "productos"}")
        cut()
        return getData()
    }

    // MARK: - Count Receipt

    /** Comprobante de un conteo completado, con renglones para firmar. Ver [ComprobanteDeConteo]. */
    fun generateCountReceipt(c: ComprobanteDeConteo): ByteArray {
        reset()
        setAlignment(TextAlignment.CENTER)
        c.negocio?.let { printLine(it) }
        printTitle("COMPROBANTE DE CONTEO", bold = true)
        printLine("${c.tipo} · Folio ${c.folio}")
        printLine(c.fecha)
        setAlignment(TextAlignment.LEFT)
        c.conto?.let { printLine("Contó: $it") }
        c.nota?.let { printLine("Nota: $it") }
        printDoubleDivider()
        printTwoColumns("Producto o insumo", "Diferencia")
        printDivider()
        for (r in c.renglones) {
            printTwoColumns(r.nombre, r.diferencia)
            printLine("  Esperado ${r.esperado} · Contado ${r.contado}")
            // C12: la diferencia de esta línea NO movió el stock (Shopify). Quien firma tiene que saberlo, y por qué.
            r.motivoNoAplicado?.let { printLine("  ${ConteoNoAplicado.enElComprobante(it)}") }
        }
        printDivider()
        printLine("Contados: ${c.renglones.size} de ${c.total}")
        printLine("Con diferencia: ${c.renglones.count { !it.cuadra }}")
        if (c.sinContar > 0) printLine("Sin contar: ${c.sinContar}")
        val noAplicadas = c.renglones.count { it.noAplicado }
        if (noAplicadas > 0) printLine("No se aplicaron: $noAplicadas")
        printDoubleDivider()
        feedLines(2)
        printLine("Contó: ______________________")
        feedLines(2)
        printLine("Revisó: _____________________")
        cut()
        return getData()
    }

    /** Comprobante de merma, para firmar (espejo de iOS). Sin red dice «PENDIENTE DE SUBIR». */
    fun generateWasteReceipt(c: ComprobanteDeMerma): ByteArray {
        reset()
        setAlignment(TextAlignment.CENTER)
        c.negocio?.let { printLine(it) }
        printTitle("COMPROBANTE DE MERMA", bold = true)
        printLine("Folio ${c.folio}")
        printLine(c.fecha)
        if (c.pendiente) {
            setBold(true)
            printLine("PENDIENTE DE SUBIR")
            setBold(false)
        }
        setAlignment(TextAlignment.LEFT)
        c.registro?.let { printLine("Registró: $it") }
        printDoubleDivider()
        printLine("Producto o insumo: ${c.articulo}")
        printLine("Cantidad: ${c.cantidad}")
        printLine("Motivo: ${c.motivo}")
        c.nota?.let { printLine("Nota: $it") }
        printDoubleDivider()
        feedLines(2)
        printLine("Registró: ____________________")
        feedLines(2)
        printLine("Revisó: ______________________")
        cut()
        return getData()
    }

    /** Recibo de una compra del kiosco (D4): negocio, paquete, folio, fecha, teléfono de quien compró (si lo hay), total y vigencia. Sin nombre ni correo (r4 #31). */
    fun generateKioskPurchaseReceipt(r: ReciboDeCompraDelKiosco): ByteArray {
        reset()
        fun envuelto(text: String) = ReceiptText.wrap(ReceiptText.force(text), columnas).forEach { printLine(it) }
        setAlignment(TextAlignment.CENTER)
        r.negocio?.let(::envuelto)
        printTitle("Compra de paquete", bold = true)
        envuelto("Folio ${r.folio}")
        envuelto(r.fecha)
        r.telefono?.let { envuelto("Tel: $it") }
        setAlignment(TextAlignment.LEFT)
        printDoubleDivider()
        setBold(true)
        envuelto(r.paquete)
        setBold(false)
        r.renglones.forEach(::envuelto)
        printDivider()
        setBold(true)
        envuelto("Total: ${r.total}")
        setBold(false)
        envuelto(r.vigencia)
        printDoubleDivider()
        cut()
        return getData()
    }

    fun generateGiftCardCertificate(c: CertificadoDeTarjeta): ByteArray {
        reset()
        fun printWrapped(text: String) {
            ReceiptText.wrap(ReceiptText.force(text), columnas).forEach { printLine(it) }
        }
        setAlignment(TextAlignment.CENTER)
        c.negocio?.let(::printWrapped)
        printTitle(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CERT_TITULO, bold = true)
        printLine(com.avoqado.pos.core.util.formatMoney(c.monto))
        setAlignment(TextAlignment.LEFT)
        c.para?.let { printWrapped("Para: $it") }
        c.de?.let { printWrapped("De: $it") }
        c.mensaje?.let { printWrapped("\"$it\"") }
        printWrapped("Código: ${c.codigo}")
        printWrapped("Folio: ${c.folio}")
        printWrapped("Vence: ${c.vence ?: com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CERT_SIN_VENCIMIENTO}")
        c.liga?.let {
            setAlignment(TextAlignment.CENTER)
            printQr(it, moduleSize = if (paperWidth == PaperWidth.MM58) 6 else 7)
            setAlignment(TextAlignment.LEFT)
            printWrapped(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CERT_ESCANEA)
        }
        val codigo = c.codigo.replace("-", "").lowercase()
        val symbology = BarcodeSymbology.CODE128_B
        val moduleWidth = fittingModuleWidth(codigo, symbology, DEFAULT_MODULE_WIDTH, paperWidth)
        if (barcodeWidthInModules(codigo, symbology) * moduleWidth <= paperWidth.dots) {
            setAlignment(TextAlignment.CENTER)
            val impreso = printBarcode(codigo, symbology, moduleWidth = moduleWidth, hriPosition = HriPosition.NONE)
            setAlignment(TextAlignment.LEFT)
            if (impreso) {
                printLine()
                printWrapped(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CERT_BARRAS)
            }
        }
        printWrapped(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CERT_NO_EFECTIVO)
        cut()
        return getData()
    }

    // MARK: - Test Print

    fun generateTestPrint(): ByteArray {
        reset()

        setAlignment(TextAlignment.CENTER)
        printTitle("PRUEBA DE IMPRESIÓN")
        printLine()

        printDivider()

        // Regla de calibración. Tiene que ir ARRIBA y alineada a la izquierda:
        // es lo primero que hay que mirar cuando el ticket sale mocho.
        setAlignment(TextAlignment.LEFT)
        printLine(calibrationRuler(tens = true))
        printLine(calibrationRuler(tens = false))
        setAlignment(TextAlignment.CENTER)
        // Se dice CUÁNTO sumar, no sólo qué contar. El número crudo de la regla
        // deja el ticket pegado al borde izquierdo con todo el aire del lado
        // derecho: cabe, pero se ve mal puesto. Sumarle el aire de centrado lo
        // deja parejo Y hace que la primera impresión ya dé el número bueno, en
        // vez de dejar a quien instala tanteando de uno en uno.
        printLine("Cuenta el 1er numero y suma ${paperWidth.centeringSlackChars}")
        printLine("Margen actual: $leftMarginChars")
        printLine()

        printDivider()

        setAlignment(TextAlignment.LEFT)
        printLine("Ancho de papel: ${paperWidth.displayName}")
        printLine("Caracteres por línea: ${columnas}")
        printLine()

        printLine("Texto normal")
        // Chequeo de acentos: en la integrada no mandamos el comando de code
        // page, así que esta línea es la que dice si el español sale bien.
        printLine("Acentos: aeiou AEIOU nN - áéíóú ÁÉÍÓÚ ñÑ ¿? °")
        // Si la de arriba sale con símbolos, la que salga bien aquí es la «Tabla de acentos» que hay que elegir.
        printLine("Tabla de acentos (elige la que se vea bien):")
        for (tabla in TablaDeAcentos.entries) {
            appendCommand(byteArrayOf(0x1B, 0x74, tabla.escT))
            buffer.write(tabla.codificar("${tabla.etiqueta}: áéíóú ÁÉÍÓÚ ñÑ ¿?"))
            appendCommand(LINE_FEED)
        }
        appendCommand(byteArrayOf(0x1B, 0x74, tablaDeAcentos.escT))
        setBold(true)
        printLine("Texto en negritas")
        setBold(false)
        setDoubleHeight(true)
        printLine("Texto grande")
        setDoubleHeight(false)

        printLine()
        printDivider()

        printTwoColumns("Columna izq", "Columna der")
        printThreeColumns("1", "Producto de prueba", "$99.00")

        printLine()
        printDivider()

        setAlignment(TextAlignment.CENTER)
        printLine("Impresora configurada!")
        printLine()

        val nowFormatted = com.avoqado.pos.core.util.VenueTimeZone.now()
            .format(
                java.time.format.DateTimeFormatter.ofPattern(
                    "dd/MM/yyyy HH:mm:ss",
                    Locale("es", "MX"),
                ),
            )
        printLine(nowFormatted)

        cut()

        return getData()
    }

    enum class TextAlignment { LEFT, CENTER, RIGHT }
}
