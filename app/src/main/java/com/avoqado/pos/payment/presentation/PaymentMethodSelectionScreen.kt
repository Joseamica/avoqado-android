package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.AtajoDeTeclado
import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import com.avoqado.pos.designsystem.components.CloseButton
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.TeclaDeAtajo
import com.avoqado.pos.designsystem.components.sinTeclasDeClic

import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.payment.data.model.PaymentContext
import com.avoqado.pos.payment.data.model.PaymentItem
import com.avoqado.pos.payment.data.model.conSusCombos
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import kotlin.math.ceil
import com.avoqado.pos.core.util.aCentavos
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint

/** Lo que se espera sin una tecla nueva antes de mover algo que cambia el alto de las teclas. */
internal const val PAUSA_SIN_TECLEAR_MS = 1_500L

/**
 * Combined payment method selection screen (matching iOS).
 * Shows big amount at center, bottom rows for Efectivo (with presets) and Cobrar con terminal.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PaymentMethodSelectionScreen(
    paymentContext: PaymentContext,
    /** D7 v18 (r19 #2): se abrió la hoja de «Ya pagó de otra forma» o de «Personalizado»: ya es otro toque (anula los pendientes). */
    onHojaAbierta: () -> Unit = {},
    onMethodSelected: (PaymentMethod) -> Unit,
    onCashPresetSelected: ((Int) -> Unit)? = null,
    onCashCustomSelected: ((Int) -> Unit)? = null,
    onCancel: () -> Unit,
    terminalsUnavailable: Boolean = false,
    saldoSinActualizar: Boolean = false,
    /** Por qué sólo efectivo (con [saldoSinActualizar]): el saldo sin actualizar, o un pedido de plataforma (Rappi 2b). */
    textoSoloEfectivo: String = com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.SOLO_EFECTIVO_SIN_SALDO,
    /** D5 · B2b (B3): la mesa del servidor cobrada sin internet: sólo efectivo, y el subtítulo lo dice (no «envía a una terminal»). */
    soloEfectivoSinRed: Boolean = false,
    /** hz:14c40593:D4 (A12): «Cobrar con terminal» en gris con este motivo; lo demás sigue. null = como siempre. */
    motivoSinTarjeta: String? = null,
    /** na8a23ce (0199df): el aparato está sin red; el subtítulo lo dice en vez de mandar a una terminal. */
    sinRed: Boolean = false,
    onRetryTerminals: () -> Unit = {},
    /** hz:9934d7f6:D2: corre mientras sólo falte una terminal para cobrar con tarjeta, y se cancela al dejar de ser así. */
    alFaltarTerminal: suspend () -> Unit = {},
    /** Link "Dividir importe" arriba (Mesas y tienda, como Square) — null lo oculta. */
    onSplitImporte: (() -> Unit)? = null,
    /** Fase 2 (hz:ca384958:D3): «Dividir importe» en gris con este motivo (el premio combo se cobra en un solo pago). null = como hoy. */
    motivoSinDividir: String? = null,
    /** Cobro que NO pasó por Avoqado (terminal ajena, transferencia). */
    onManualMethodSelected: ((com.avoqado.pos.payment.domain.ManualPaymentChoice) -> Unit)? = null,
    /** Tipos de pago del catálogo del negocio, ya cacheados (vacío = sólo los fijos). */
    tenderTypes: List<com.avoqado.pos.payment.domain.TenderTypeOption> = emptyList(),
    metodosHabilitados: Boolean = true,
    motivoDeshabilitado: String? = null,
    conductaDeSaldo: com.avoqado.pos.giftcards.domain.ConductaDeTarjeta? = null,
    onSaldoSelected: (() -> Unit)? = null,
    /**
     * C5: la máquina de efectivo de esta PC. null = todo como hoy. Con ella (sólo WINDOWS), el punto común de cobro sólo ofrece
     * «Efectivo en la máquina» y la tarjeta: el efectivo a mano, «Personalizado», F5, «Ya pagó de otra forma» y el saldo no
     * aparecen (R4-5).
     */
    maquina: com.avoqado.pos.maquina.VistaDeLaMaquina? = null,
    onCobrarConMaquina: () -> Unit = {},
    /** Codex código r1 #12: «Imprimir» los tickets de la máquina que no salieron. */
    onImprimirTicketsDeLaMaquina: () -> Unit = {},
    onAbrirPropina: (() -> Unit)? = null,
    pagoMixto: PagoMixtoVisible? = null,
    /** La cuenta es de una mesa: sólo cambia el consejo de «¿Lo cobraste en una terminal de Avoqado?». */
    cobroDeMesa: Boolean = false,
    avisosDeMesa: (@Composable () -> Unit)? = null,
    /** [avisosDeMesa] trae «Entrega el cambio»: el editor quita las teclas hasta «Listo» (hz:d5513640:D6). */
    cambioPorEntregar: Boolean = false,
    textoDelRegistro: String? = null,
    accionDelRegistro: (@Composable () -> Unit)? = null,
    saldoPorConfirmar: Boolean = false,
    /**
     * Redondeo de efectivo: lo que se pide EN EFECTIVO, ya redondeado por el ViewModel (`efectivoACobrar`; esta pantalla no lo calcula).
     * Chips, F5 y «Personalizado» parten de aquí; el total grande sigue siendo la venta exacta. Sin ajuste = el total.
     */
    efectivoCents: Int = paymentContext.totalCents,
    /** La línea gris «Redondeo +$0.08 · al $0.50 más cercano» (`lineaDeRedondeo` del ViewModel); null = no se enseña. */
    lineaDeRedondeo: String? = null,
) {
    val conMaquina = maquina != null && LocalEsEscritorio.current
    val metodosVigentes by rememberUpdatedState(metodosHabilitados)
    val sinRedVigente by rememberUpdatedState(sinRed)
    val gris = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    val amountCents = paymentContext.totalCents
    val preparacion = pagoMixto?.preparacion
    val puedeConfirmarRecepcion by rememberUpdatedState(
        !sinRed || pagoMixto?.recepcionMixtaEsUltima == true ||
            preparacion?.let { it.intento == null && it.numerosAutorizados.isEmpty() } == true,
    )
    val propinaPendiente = preparacion?.propinaPendienteCents ?: paymentContext.tipCents
    val porPagarCents = pagoMixto?.porPagarCon(propinaPendiente) ?: amountCents
    val importePreparado = preparacion?.pagos?.sumOf { it.montoCents } ?: 0
    val faltaRepartir = (porPagarCents - importePreparado).coerceAtLeast(0)
    val renglonesParaVer = pagoMixto?.cuenta?.renglones ?: paymentContext.items
    val suggestions = remember(efectivoCents) { calculateCashSuggestions(efectivoCents) }
    var showCustomCashSheet by remember { mutableStateOf(false) }
    // F5 abre «Monto recibido» con el total ya puesto; el clic en «Personalizado», en cero como siempre.
    var efectivoConTotal by remember { mutableStateOf(false) }
    // Si cae la red, «Ver cuenta» cierra antes de que el selector vuelva a sus renglones legados.
    var showItemsSheet by remember(pagoMixto?.apertura) { mutableStateOf(false) }
    var showManualMethodSheet by remember { mutableStateOf(false) }
    var montoDeOtraForma by remember { mutableStateOf<Int?>(null) }
    val montoDeParte = amountCents.takeIf { preparacion == null && (it != porPagarCents || paymentContext.splitType == "CUSTOMAMOUNT") }
    var montoTecleado by rememberSaveable(pagoMixto?.apertura, montoDeParte, faltaRepartir, preparacion?.pagos) {
        mutableStateOf(montoDeParte)
    }
    var usoTodoElSaldo by rememberSaveable(pagoMixto?.apertura, montoDeParte, faltaRepartir, preparacion?.pagos) { mutableStateOf(false) }
    var numeroEnEdicion by rememberSaveable(pagoMixto?.apertura) { mutableStateOf<Long?>(null) }
    // Casilla «Recibí» (v5): lo que dio el cliente, por billete o tecleado; se olvida al cambiar los pagos de la lista.
    var billeteEnRevision by rememberSaveable(pagoMixto?.apertura, faltaRepartir, preparacion?.pagos) { mutableStateOf<Int?>(null) }
    var escribiendoRecibido by rememberSaveable(pagoMixto?.apertura, faltaRepartir, preparacion?.pagos) { mutableStateOf(false) }
    val pagoEnEdicion = preparacion?.pagos?.firstOrNull { it.numero == numeroEnEdicion }
    val ultimoPago = pagoMixto?.ultimoPago
    val preparando = preparacion != null && preparacion.intento == null && preparacion.numerosAutorizados.isEmpty()
    val registrando = pagoMixto?.registrando == true || (preparacion != null && !preparando)
    val hayPreparados = preparacion?.pagos?.isNotEmpty() == true
    val abonoARegistrar = preparacion?.pagos?.firstOrNull()?.takeIf { faltaRepartir > 0 }
    val efectivoDelUltimoPreparado = preparacion?.pagos?.lastOrNull()
        ?.takeIf { faltaRepartir == 0 && it.forma is FormaPreparadaDeMesa.Efectivo }
        ?.let { pagoMixto?.efectivoDeLaUltimaFila?.invoke() ?: it.montoCents }
    // Codex v5 #8: otra caja pudo cobrar y dejar los pagos listos por encima de lo que se debe: no se finaliza así.
    val sobreasignado = hayPreparados && importePreparado > porPagarCents
    // hz:0e17ea18:D2: otro cobró de esta cuenta desde que se prepararon estos pagos: se revisa antes de cobrar.
    val pagosDeOtros = if (preparando && pagoMixto != null) preparacion?.pagosDeOtros(pagoMixto.cuenta.pagos).orEmpty() else emptyList()
    // Sin red sólo se registra UN efectivo que liquida (el motor lo exige): con varias filas, se espera la red.
    val abiertaSinRed = pagoMixto?.abiertaSinRed == true
    val precisaRedParaRegistrar = hayPreparados && (sinRed || abiertaSinRed) &&
        (faltaRepartir > 0 || (preparacion?.pagos?.size ?: 0) > 1 ||
            preparacion?.pagos?.any { it.forma !is FormaPreparadaDeMesa.Efectivo } == true)
    val editarPreparado: ((Long) -> Unit)? = if (preparando && metodosHabilitados && !registrando) {
        { numero -> showItemsSheet = false; numeroEnEdicion = numero }
    } else null
    val verRegistrado: ((String) -> Unit)? = if (pagoMixto != null && preparacion != null && !registrando) {
        { id -> showItemsSheet = false; pagoMixto.onVerRegistrado(id) }
    } else null
    fun montoActual() = montoTecleado ?: if (usoTodoElSaldo || (preparacion == null && sinRedVigente)) faltaRepartir else 0
    fun efectivoNecesario(): Int = if (preparando && montoActual() == faltaRepartir) {
        pagoMixto?.efectivoParaPreparar?.invoke(montoActual()) ?: montoActual()
    } else montoActual()
    fun editarMonto(tecla: Char?, borrar: Boolean): Boolean {
        if (escribiendoRecibido) {
            if (!metodosVigentes || !preparando) return false
            val nuevo = montoConTecla(billeteEnRevision ?: 0, tecla, borrar) ?: return false
            billeteEnRevision = nuevo.takeIf { it > 0 }
            return true
        }
        if (!montoEditable(metodosVigentes && (preparacion == null || preparando), montoActual(), faltaRepartir)) return false
        montoTecleado = montoConTecla(if (borrar) montoActual() else montoTecleado ?: 0, tecla, borrar) ?: return false
        usoTodoElSaldo = false
        if (montoActual() == 0) billeteEnRevision = null
        return true
    }
    fun puedeCobrarMonto(monto: Int = montoActual()) =
        metodosVigentes && montoValidoParaCobrar(monto, faltaRepartir) &&
            (preparando || preparacion == null && (!sinRedVigente || monto == porPagarCents))

    fun registrarOtroMetodo(method: com.avoqado.pos.payment.domain.ManualPaymentChoice) {
        val monto = montoDeOtraForma
        if (pagoMixto == null) onManualMethodSelected?.invoke(method)
        else if (monto != null && puedeCobrarMonto(monto)) {
            if (preparando) pagoMixto.onPrepararOtro(monto, method)
            else pagoMixto.onOtros(method, monto)
        }
    }
    // D57: la tarjeta elegida en «¿Cómo pagó el cliente?» que espera el «Fue otra terminal» del aviso.
    var tarjetaPorConfirmar by remember { mutableStateOf<com.avoqado.pos.payment.domain.ManualPaymentChoice?>(null) }
    // D27: el tipo «sin propina» que tocó en un cobro con propina y espera su «Registrar $X sin propina». La mesa que se reparte
    // tiene su propio aviso (`AvisoDePropina`).
    var tipoSinPropina by remember { mutableStateOf<com.avoqado.pos.payment.domain.TenderTypeOption?>(null) }
    val propinaCents = if (pagoMixto == null) paymentContext.tipCents else 0
    fun elegirOtraForma(method: com.avoqado.pos.payment.domain.ManualPaymentChoice) {
        showManualMethodSheet = false
        tipoSinPropina = null
        when {
            !metodosVigentes -> Unit
            com.avoqado.pos.payment.domain.AvisoDeTerminalDeAvoqado.aplica(method) -> tarjetaPorConfirmar = method
            else -> registrarOtroMetodo(method)
        }
    }

    // Teclas del POS de Windows (founder, 19-oct): hacen lo mismo que el clic en su botón. Con cualquiera de las
    // hojas de abajo abierta no responden (la hoja es barrera).
    LaunchedEffect(metodosHabilitados, pagoMixto?.apertura, amountCents, porPagarCents, sinRed.takeIf { pagoMixto != null }) {
        if (!metodosHabilitados || montoDeOtraForma != null) {
            showCustomCashSheet = false
            showManualMethodSheet = false
            tarjetaPorConfirmar = null
            tipoSinPropina = null
            montoDeOtraForma = null
        }
    }
    // «Sin terminal conectada» entra o se va según conteste la red, y con él cambia el alto de las teclas: a medio teclear, la siguiente cifra
    // caía en otra. Espera a que dejes de teclear (hz:d5513640:D6).
    val sinTerminal = terminalsUnavailable && !sinRed
    var sinTerminalALaVista by remember { mutableStateOf(sinTerminal) }
    LaunchedEffect(sinTerminal, montoTecleado, billeteEnRevision) {
        if (montoTecleado != null || escribiendoRecibido) kotlinx.coroutines.delay(PAUSA_SIN_TECLEAR_MS)
        sinTerminalALaVista = sinTerminal
    }
    val enVentanaDeEfectivo = pagoMixto?.montoRecibido != null
    // El billete elegido ya no es una hoja (v5): los métodos siguen a la vista y Efectivo lo usa.
    val hayHojaMixta = enVentanaDeEfectivo || showManualMethodSheet || showItemsSheet ||
        tarjetaPorConfirmar != null || pagoEnEdicion != null
    fun limpiarMonto(): Boolean {
        if (escribiendoRecibido && !hayHojaMixta) {
            billeteEnRevision = null
            escribiendoRecibido = false
            return true
        }
        if (hayHojaMixta || ultimoPago != null || registrando || !metodosVigentes ||
            (preparacion != null && !preparando) || montoActual() == 0
        ) return false
        montoTecleado = 0
        usoTodoElSaldo = false
        billeteEnRevision = null
        return true
    }
    fun puedeElegirMetodoMixto() = !hayHojaMixta && ultimoPago == null && puedeCobrarMonto()
    // Codex v5 #2: «Recibí» abierta y vacía es $0 recibidos, no «exacto».
    fun recibidoParaCobrar(): Int? = if (escribiendoRecibido) billeteEnRevision ?: 0 else billeteEnRevision
    fun elegirEfectivoMixto() {
        if (pagoMixto != null && puedeElegirMetodoMixto()) {
            if (preparando) {
                // Con «Recibí» lleno (o abierta, aunque vacía), se compara contra el efectivo que se pide (ya redondeado).
                // Codex v5 #1: lo capturado SIEMPRE viaja con la fila, aunque hoy sea exacto: si otra fila cambia, el motor revisa.
                val recibido = recibidoParaCobrar()
                if (!efectivoAlcanza(efectivoNecesario(), recibido)) return
                billeteEnRevision = null
                escribiendoRecibido = false
                pagoMixto.onPrepararEfectivo(montoActual(), recibido)
            } else pagoMixto.onEfectivoExacto(montoActual())
        }
    }
    AtajoDeTeclado(
        Key.F5,
        activo = metodosHabilitados && !conMaquina && (pagoMixto == null || puedeElegirMetodoMixto()),
    ) {
        if (!metodosVigentes) return@AtajoDeTeclado
        if (pagoMixto != null) {
            elegirEfectivoMixto()
        } else if (onCashCustomSelected != null) {
            efectivoConTotal = true
            onHojaAbierta()
            showCustomCashSheet = true
        } else {
            onMethodSelected(PaymentMethod.CASH)
        }
    }
    // R2#1: con un intento de ESTA venta en la máquina, la tarjeta tampoco sale (el ViewModel lo vuelve a revisar en disco).
    val tarjetaBloqueada = motivoSinTarjeta != null || conMaquina && maquina?.ventaEnDuda == true
    if (sinTerminal && metodosHabilitados && !saldoSinActualizar && !tarjetaBloqueada && ultimoPago == null && !registrando) {
        LaunchedEffect(Unit) { alFaltarTerminal() }
    }
    val tarjetaDisponible = !terminalsUnavailable && !saldoSinActualizar && !tarjetaBloqueada && (pagoMixto == null || !sinRed)
    fun elegirTarjeta() {
        if (!metodosVigentes || !tarjetaDisponible || enVentanaDeEfectivo) return
        if (pagoMixto == null) onMethodSelected(PaymentMethod.CARD)
        else if (puedeElegirMetodoMixto()) {
            if (preparando) pagoMixto.onPrepararTarjeta(montoActual())
            else pagoMixto.onTarjeta(montoActual())
        }
    }
    AtajoDeTeclado(
        Key.F4,
        activo = metodosHabilitados && tarjetaDisponible && (pagoMixto == null || puedeElegirMetodoMixto()),
    ) { elegirTarjeta() }
    val elegirOtroPago: () -> Unit = {
        if (ultimoPago != null) {
            montoTecleado = null
            usoTodoElSaldo = false
            pagoMixto?.onCambiarUltimo?.invoke(ultimoPago)
        } else onCancel()
    }
    val terminalDeRevisionDisponible = ultimoPago?.nombreTerminal == null ||
        (tarjetaDisponible && !sinRed && pagoMixto?.terminalDelUltimoPagoDisponible == true)
    val finalizarUltimo: (() -> Unit)? = ultimoPago
        ?.takeIf { !registrando && metodosHabilitados && terminalDeRevisionDisponible && !hayHojaMixta }
        ?.let { pago -> { if (metodosVigentes) pagoMixto?.onFinalizar?.invoke(pago) } }
    val finalizar = if (preparacion == null) finalizarUltimo else preparacion
        .takeIf { preparando && !registrando && metodosHabilitados && !hayHojaMixta && hayPreparados && !precisaRedParaRegistrar &&
            !sobreasignado && pagosDeOtros.isEmpty() }
        ?.let { foto ->
            {
                if (metodosVigentes) {
                    if (abonoARegistrar != null) pagoMixto?.onRegistrarAbono?.invoke(foto, abonoARegistrar.numero)
                    else pagoMixto?.onRegistrarPreparados?.invoke(foto)
                }
            }
        }
    AtajoDeTeclado(Key.Escape, activo = !registrando && (pagoMixto == null || !hayHojaMixta)) {
        if (billeteEnRevision != null || escribiendoRecibido) {
            billeteEnRevision = null
            escribiendoRecibido = false
        } else elegirOtroPago()
    }
    AtajoDeTeclado(Key.F12, activo = finalizar != null) { finalizar?.invoke() }
    if (registrando) BarreraDeAtajos()
    val enWindows = LocalEsEscritorio.current

    if (pagoMixto != null) {
        val foco = remember { androidx.compose.ui.focus.FocusRequester() }
        // Botón Efectivo (v5): dice si es exacto, cuánto devolver o cuánto falta recibir, según la casilla «Recibí».
        val recibidoEnCasilla = billeteEnRevision
        val estadoDelRecibido = recibidoContra(efectivoNecesario(), recibidoEnCasilla)
        val subEfectivo: String? = if (!preparando) null else if (!puedeCobrarMonto()) "Escribe el monto primero" else when (estadoDelRecibido) {
            is Recibido.Devuelve -> if (estadoDelRecibido.cents > 0) "Devuelve ${formatMoneyFromCents(estadoDelRecibido.cents)}"
                else "Exacto ${formatMoneyFromCents(efectivoNecesario())}"
            is Recibido.Falta -> "Falta recibir ${formatMoneyFromCents(estadoDelRecibido.cents)}"
            Recibido.SinDato -> if (escribiendoRecibido) "Escribe lo que te dieron" else "Exacto ${formatMoneyFromCents(efectivoNecesario())}"
        }
        val efectivoConCambio = preparando && puedeCobrarMonto() && (estadoDelRecibido as? Recibido.Devuelve)?.cents?.let { it > 0 } == true
        val efectivoHabilitado = puedeElegirMetodoMixto() && (!preparando || efectivoAlcanza(efectivoNecesario(), recibidoParaCobrar()))
        val elegirMetodoDelNegocio: (com.avoqado.pos.payment.domain.TenderTypeOption) -> Unit = { tender ->
            if (metodosVigentes && puedeElegirMetodoMixto()) {
                val opcion = com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender(tender)
                montoDeOtraForma = montoActual()
                if (com.avoqado.pos.payment.domain.AvisoDeTerminalDeAvoqado.aplica(opcion)) tarjetaPorConfirmar = opcion
                else {
                    registrarOtroMetodo(opcion)
                    montoDeOtraForma = null
                    runCatching { foco.requestFocus() }
                }
            }
        }
        LaunchedEffect(hayHojaMixta, ultimoPago, cambioPorEntregar) { // «Listo» se lleva el foco y desaparece: el teclado de la PC sigue aquí
            if (!hayHojaMixta) runCatching { foco.requestFocus() }
        }
        Box(
            Modifier.fillMaxSize()
                .focusRequester(foco)
                .onPreviewKeyEvent { e ->
                    enWindows && !hayHojaMixta && ultimoPago == null && !cambioPorEntregar &&
                        e.type == KeyEventType.KeyDown && !e.isCtrlPressed && !e.isAltPressed &&
                        !e.isMetaPressed && !e.isShiftPressed &&
                        if (e.key == Key.C) limpiarMonto()
                        else editarMonto(e.utf16CodePoint.takeIf { it > 0 }?.toChar(), e.key == Key.Backspace)
                }
                .focusable(),
        ) {
            VistaDelPagoMixto(
                cabecera = {},
                cabeceraGlobal = { mostrarCuenta ->
                    // hz:9a3fa1e1:D4: en un teléfono, con el texto de los dos botones «Mesa M10 · Cuenta» salía en tres renglones y sin su flecha;
                    // con la letra grande, una letra por renglón. Ahí «Volver a Mesas» es sólo la flecha.
                    val angosta = mostrarCuenta && AvoqadoTheme.adaptive.sizeClass == AvoqadoAdaptiveSizeClass.Compact
                    if (mostrarCuenta || !registrando) Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = AvoqadoTheme.spacing.lg),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
                    ) {
                        if (!registrando && ultimoPago == null) {
                            if (angosta) IconButton(onClick = onCancel, enabled = !hayHojaMixta) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver a Mesas")
                            }
                            // 48 dp de alto también en WINDOWS (allá Material no agranda el área de toque sola): en la CPad se toca con el dedo.
                            else TextButton(onClick = onCancel, enabled = !hayHojaMixta, modifier = Modifier.heightIn(min = 48.dp)) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                                Spacer(Modifier.size(AvoqadoTheme.spacing.xs))
                                Text("Volver a Mesas")
                                TeclaDeAtajo("Esc", Modifier.padding(start = AvoqadoTheme.spacing.xs))
                            }
                        }
                        if (mostrarCuenta) {
                            TextButton(
                                onClick = { showItemsSheet = true },
                                modifier = Modifier.weight(1f),
                                // Con la forma de píldora y tan poco aire, en dos renglones la esquina se comía un pedazo de la «M».
                                shape = MaterialTheme.shapes.small,
                                contentPadding = if (angosta) PaddingValues(horizontal = AvoqadoTheme.spacing.xs) else ButtonDefaults.TextButtonContentPadding,
                            ) {
                                Text(pagoMixto.titulo, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall)
                                Icon(Icons.Filled.ExpandMore, contentDescription = "Ver cuenta", modifier = Modifier.size(18.dp))
                            }
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        if (onSplitImporte != null && ultimoPago == null && !hayPreparados) TextButton(onClick = onSplitImporte, enabled = metodosHabilitados) {
                            Text("Dividir cuenta")
                        }
                    }
                },
                cuenta = {
                    PagosDelCobro(
                        cuenta = pagoMixto.cuenta,
                        onPropina = onAbrirPropina.takeIf { ultimoPago == null && !hayPreparados },
                        tituloCuenta = pagoMixto.titulo,
                        items = renglonesParaVer,
                        propinaPorCobrarCents = propinaPendiente,
                        propinaHabilitada = metodosHabilitados,
                        comprobantes = pagoMixto.comprobantes,
                        onImprimirComprobante = pagoMixto.onImprimirComprobante,
                        habilitarImpresion = !registrando && !pagoMixto.imprimiendo && !sinRed,
                        mesero = pagoMixto.mesero,
                        preparados = preparacion?.pagos.orEmpty(),
                        efectivoDelUltimoPreparado = efectivoDelUltimoPreparado,
                        onEditarPreparado = editarPreparado,
                        onVerRegistrado = verRegistrado,
                        acotada = true,
                        modifier = Modifier.weight(1f),
                    )
                    pagoMixto.mensajeDeImpresion?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                },
                saldo = {
                    // «Por pagar» = lo que aún no tiene forma de pago; «Saldo de la mesa» = lo que se debe (founder, 29-nov).
                    SaldoDeMesa(
                        porPagarCents = if (saldoPorConfirmar) pagoMixto.cuenta.faltaCents else faltaRepartir,
                        finalizar = finalizar,
                        saldoPorConfirmar = saldoPorConfirmar,
                        saldoDeLaMesaCents = porPagarCents.takeIf { hayPreparados && !saldoPorConfirmar },
                        textoAccion = abonoARegistrar?.let { abono ->
                            "Cobrar abono de ${formatMoneyFromCents(abono.montoCents)}" +
                                if ((preparacion?.pagos?.size ?: 0) > 1) " · ${abono.forma.etiquetaDePreparado()}" else ""
                        } ?: "Finalizar cobro",
                        avisoDeRegistro = when {
                            pagosDeOtros.isNotEmpty() -> PaymentFlowViewModel.textoDePagosDeOtros(pagosDeOtros.sumOf { it.montoCents })
                            sobreasignado -> "Los pagos listos suman más de lo que debe la mesa. Corrige o quita uno."
                            precisaRedParaRegistrar && sinRed -> "Conéctate para cobrar estos pagos."
                            // Codex v5 r4: con internet de vuelta, una cuenta abierta sin red se cobra al volver a abrirla.
                            precisaRedParaRegistrar -> "Esta cuenta se abrió sin internet. Vuelve a abrirla desde Mesas para cobrarla."
                            else -> null
                        },
                        onSonOtrosPagos = pagosDeOtros.takeIf { it.isNotEmpty() && !registrando }?.let { vistos ->
                            { pagoMixto.onConfirmarPagosDeOtros(vistos.mapTo(mutableSetOf()) { it.paymentId }) }
                        },
                    )
                },
                cobro = { modifier ->
                    if (ultimoPago != null) {
                        RevisionDelUltimoPagoDeMesa(
                            ultimoPago, terminalDeRevisionDisponible, elegirOtroPago, modifier,
                            registrando = registrando, sinRed = sinRed, textoDelRegistro = textoDelRegistro,
                            saldoPorConfirmar = saldoPorConfirmar,
                            aviso = { avisosDeMesa?.invoke() },
                        )
                    } else {
                        EditorDeMontoMixto(
                            montoActual(), faltaRepartir,
                            editable = montoEditable(
                                metodosHabilitados && !hayHojaMixta && (preparacion == null || preparando),
                                montoActual(), faltaRepartir,
                            ),
                            onDigitos = { it.forEach { digito -> editarMonto(digito, false) } },
                            onBorrar = { editarMonto(null, true) },
                            modifier = modifier,
                            onUsarSaldo = {
                                montoTecleado = null
                                usoTodoElSaldo = true
                                billeteEnRevision = null
                                escribiendoRecibido = false
                                foco.requestFocus()
                            },
                            sinRed = sinRed,
                            onLimpiarMonto = { if (limpiarMonto()) foco.requestFocus() },
                            prepararEnLista = preparacion != null,
                            sobreasignado = sobreasignado,
                            motivoSinFinalizar = when {
                                !precisaRedParaRegistrar -> null
                                sinRed -> "Conéctate para cobrar estos pagos. Quedan guardados en este aparato."
                                else -> "Esta cuenta se abrió sin internet. Vuelve a abrirla desde Mesas para cobrar estos pagos."
                            },
                            billetes = if (preparando && puedeCobrarMonto()) billetesSugeridosParaMesa(efectivoNecesario()) else emptyList(),
                            billeteElegido = billeteEnRevision,
                            onBillete = {
                                if (puedeElegirMetodoMixto()) {
                                    billeteEnRevision = it
                                    escribiendoRecibido = false
                                    // En WINDOWS el clic se lleva el foco: el teclado de la PC debe seguir escribiendo aquí.
                                    runCatching { foco.requestFocus() }
                                }
                            },
                            cambioPorEntregar = cambioPorEntregar,
                            recibido = if (preparando && puedeCobrarMonto()) {
                                { enUnRenglon ->
                                    CasillaRecibido(
                                        efectivoCents = efectivoNecesario(),
                                        recibidoCents = billeteEnRevision,
                                        escribiendo = escribiendoRecibido,
                                        habilitada = puedeElegirMetodoMixto(),
                                        onClick = {
                                            escribiendoRecibido = !escribiendoRecibido
                                            runCatching { foco.requestFocus() }
                                        },
                                        enUnRenglon = enUnRenglon,
                                    )
                                }
                            } else null,
                            aviso = {
                                avisosDeMesa?.invoke()
                                motivoDeshabilitado?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            },
                        )
                    }
                },
                pie = { metodosAlLado ->
                    accionDelRegistro?.invoke()
                    if (ultimoPago == null) {
                        if (sinTerminalALaVista) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Sin terminal conectada",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                TextButton(onClick = onRetryTerminals) {
                                    Text("Reintentar", textDecoration = TextDecoration.Underline)
                                }
                            }
                        }
                        if (montoActual() == porPagarCents && lineaDeRedondeo != null) {
                            Text(
                                text = "Efectivo ${formatMoneyFromCents(efectivoCents)} · $lineaDeRedondeo",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!metodosAlLado) BotonesDePagoMixto(
                            enWindows = enWindows,
                            metodosHabilitados = puedeElegirMetodoMixto(),
                            efectivo = { elegirEfectivoMixto() },
                            otroBillete = {
                                if (puedeElegirMetodoMixto()) pagoMixto.onEfectivo(montoActual(), false)
                            },
                            tarjeta = { elegirTarjeta() },
                            otraForma = {
                                if (puedeElegirMetodoMixto()) {
                                    montoDeOtraForma = montoActual()
                                    onHojaAbierta()
                                    showManualMethodSheet = true
                                }
                            },
                            tarjetaDisponible = tarjetaDisponible && !sinRed,
                            subEfectivo = subEfectivo,
                            efectivoConCambio = efectivoConCambio,
                            efectivoHabilitado = efectivoHabilitado,
                        )
                    }
                },
                // Tercera columna (v5): sólo al preparar pagos; la máquina de efectivo sigue con su cobro de siempre.
                metodos = if (preparacion != null) {
                    { modifier ->
                        ColumnaDeMetodosDeMesa(
                            modifier = modifier,
                            enWindows = enWindows,
                            habilitados = puedeElegirMetodoMixto(),
                            subEfectivo = subEfectivo,
                            efectivoConCambio = efectivoConCambio,
                            efectivoHabilitado = efectivoHabilitado,
                            onEfectivo = {
                                elegirEfectivoMixto()
                                runCatching { foco.requestFocus() }
                            },
                            tarjetaDisponible = tarjetaDisponible && !sinRed,
                            subTarjeta = when {
                                sinRed -> "Necesita internet"
                                terminalsUnavailable -> "Sin terminal conectada"
                                else -> "Terminal de Avoqado"
                            },
                            onTarjeta = { elegirTarjeta() },
                            metodosDelNegocio = metodosDelNegocioEnColumna(tenderTypes),
                            onMetodoDelNegocio = elegirMetodoDelNegocio,
                            onOtroMetodo = {
                                if (puedeElegirMetodoMixto()) {
                                    montoDeOtraForma = montoActual()
                                    onHojaAbierta()
                                    showManualMethodSheet = true
                                }
                            },
                        )
                    }
                } else null,
            )
        }
    } else Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Close button (top-right)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AvoqadoTheme.spacing.lg),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onSplitImporte != null) {
                Text(
                    text = "Dividir importe",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = TextDecoration.Underline,
                    modifier = Modifier.clickable(enabled = metodosHabilitados, onClick = onSplitImporte),
                )
            } else if (motivoSinDividir != null) {
                Column {
                    Text(
                        text = "Dividir importe",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                    )
                    Text(
                        text = motivoSinDividir,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Spacer(modifier = Modifier.size(1.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TeclaDeAtajo("Esc", Modifier.padding(end = AvoqadoTheme.spacing.sm))
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable(onClick = onCancel),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Cerrar",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // Big amount centered
        Spacer(modifier = Modifier.weight(1f))

        Text(
            text = formatMoney(amountCents / 100.0),
            fontSize = 56.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        avisosDeMesa?.invoke()
        Text(
            text = subtituloDelCobro(terminalsUnavailable, metodosHabilitados, soloEfectivoSinRed || motivoSinTarjeta != null, sinRed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

        PaymentBreakdownCard(
            paymentContext = paymentContext,
            onViewProducts = if (paymentContext.items.isNotEmpty()) {
                { showItemsSheet = true }
            } else {
                null
            },
        )

        Spacer(modifier = Modifier.weight(1f))

        // Bottom payment options (centered, max width like iOS)
        Column(
            modifier = Modifier
                .widthIn(max = 500.dp)
                .padding(horizontal = AvoqadoTheme.spacing.xl)
                .padding(bottom = AvoqadoTheme.spacing.xxxl)
                .align(Alignment.CenterHorizontally),
        ) {
            if (!metodosHabilitados && motivoDeshabilitado != null) {
                Text(motivoDeshabilitado, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (conMaquina && maquina != null) {
                com.avoqado.pos.maquina.ui.FilaEfectivoEnLaMaquina(
                    fila = maquina.fila,
                    aviso = maquina.aviso,
                    avisoDeSubida = maquina.avisoDeSubida,
                    habilitada = metodosHabilitados,
                    onClick = { if (metodosVigentes) onCobrarConMaquina() },
                )
                com.avoqado.pos.maquina.ui.TicketsSinImprimirDeLaMaquina(maquina.ticketsSinImprimir, onImprimirTicketsDeLaMaquina)
            } else {
                // Efectivo row: label + suggested amounts + Personalizado
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = AvoqadoTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.semantics { if (!metodosHabilitados) disabled() }) {
                        Text(
                            text = "Efectivo",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = if (metodosHabilitados) MaterialTheme.colorScheme.onSurface else gris,
                        )
                        // Redondeo de efectivo: lo que se pide en efectivo y por qué (la venta, arriba, queda exacta).
                        if (lineaDeRedondeo != null) {
                            Text(
                                text = formatMoney(efectivoCents / 100.0),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = if (metodosHabilitados) MaterialTheme.colorScheme.onSurface else gris,
                            )
                            Text(
                                text = lineaDeRedondeo,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        suggestions.forEach { amountSuggestion ->
                            Text(
                                text = formatCompactAmount(amountSuggestion),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = if (metodosHabilitados) MaterialTheme.colorScheme.primary else gris,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                                    .sinTeclasDeClic(enWindows)
                                    .clickable(enabled = metodosHabilitados) {
                                        if (!metodosVigentes) return@clickable
                                        if (onCashPresetSelected != null) {
                                            onCashPresetSelected(amountSuggestion)
                                        } else {
                                            onMethodSelected(PaymentMethod.CASH)
                                        }
                                    }
                                    .padding(
                                        horizontal = AvoqadoTheme.spacing.sm,
                                        vertical = AvoqadoTheme.spacing.xs,
                                    ),
                            )
                        }

                        Text(
                            text = "Personalizado",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (metodosHabilitados) MaterialTheme.colorScheme.onSurfaceVariant else gris,
                            modifier = Modifier
                                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                                .clickable(enabled = metodosHabilitados) {
                                    if (!metodosVigentes) return@clickable
                                    if (onCashCustomSelected != null) {
                                        efectivoConTotal = false
                                        onHojaAbierta()
                                        showCustomCashSheet = true
                                    } else {
                                        onMethodSelected(PaymentMethod.CASH)
                                    }
                                }
                                .padding(
                                    horizontal = AvoqadoTheme.spacing.sm,
                                    vertical = AvoqadoTheme.spacing.xs,
                                ),
                        )
                        TeclaDeAtajo("F5", color = if (metodosHabilitados) MaterialTheme.colorScheme.onSurfaceVariant else gris)
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Cobrar con terminal row — disabled up-front when no terminals are
            // online (don't let the operator walk through tip+rating toward a
            // send that can't happen).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = metodosHabilitados && !terminalsUnavailable && !saldoSinActualizar && !tarjetaBloqueada) {
                        if (metodosVigentes && !terminalsUnavailable && !saldoSinActualizar && !tarjetaBloqueada) onMethodSelected(PaymentMethod.CARD)
                    }
                    .padding(vertical = AvoqadoTheme.spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Cobrar con terminal",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        color = if (!metodosHabilitados) gris else if (terminalsUnavailable || saldoSinActualizar || motivoSinTarjeta != null) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.onSurface,
                    )
                    if (tarjetaBloqueada && metodosHabilitados) {
                        Text(motivoSinTarjeta ?: com.avoqado.pos.maquina.TEXTO_VENTA_EN_DUDA,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (saldoSinActualizar && metodosHabilitados) {
                        Text(textoSoloEfectivo,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else if (terminalsUnavailable && metodosHabilitados) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "$SIN_TERMINALES_CONECTADAS · ",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Reintentar",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable { onRetryTerminals() },
                            )
                        }
                    }
                }

                TeclaDeAtajo(
                    "F4",
                    Modifier.padding(end = AvoqadoTheme.spacing.sm),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (!metodosHabilitados || terminalsUnavailable || saldoSinActualizar || motivoSinTarjeta != null) 0.4f else 1f),
                )
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (metodosHabilitados) MaterialTheme.colorScheme.onSurfaceVariant else gris,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (!conMaquina && conductaDeSaldo?.visible == true && onSaldoSelected != null) {
                Column(Modifier.fillMaxWidth().clickable(enabled = conductaDeSaldo.habilitada && metodosHabilitados, onClick = onSaldoSelected)
                    .padding(AvoqadoTheme.spacing.lg)) {
                    Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.FILA_COBRO, style = MaterialTheme.typography.titleMedium,
                        color = if (conductaDeSaldo.habilitada && metodosHabilitados) MaterialTheme.colorScheme.onSurface else gris)
                    conductaDeSaldo.motivo?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            // "Ya me pagó de otra forma": el dinero NO pasó por Avoqado.
            // Antes el mesero sólo podía marcarlo como efectivo, y el corte
            // terminaba pidiendo dinero que nunca entró al cajón.
            if (!conMaquina && onManualMethodSelected != null && !saldoSinActualizar) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = metodosHabilitados) {
                            if (metodosVigentes) {
                                montoDeOtraForma = null
                                onHojaAbierta()
                                showManualMethodSheet = true
                            }
                        }
                        .padding(vertical = AvoqadoTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Ya pagó de otra forma",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = if (metodosHabilitados) MaterialTheme.colorScheme.onSurface else gris,
                        )
                        Text(
                            text = "Tarjeta de otra terminal, transferencia…",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (metodosHabilitados) MaterialTheme.colorScheme.onSurfaceVariant else gris,
                        )
                    }
                    Icon(
                        Icons.Filled.ChevronRight,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (metodosHabilitados) MaterialTheme.colorScheme.onSurfaceVariant else gris,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }

    val permiteHojaManual = if (pagoMixto == null) onManualMethodSelected != null
    else montoDeOtraForma?.let(::puedeCobrarMonto) == true
    // Si el dueño lo cambia con el aviso abierto, regresa a la hoja: el SERVIDOR rechaza la versión vieja y la nueva no la ha visto.
    val tipo = tipoSinPropina?.takeIf { it in tenderTypes }
    if (metodosHabilitados && showManualMethodSheet && permiteHojaManual && tipo != null) {
        val sinLaPropina = formatAmount(amountCents - propinaCents)
        val elegirOtra = { tipoSinPropina = null }
        com.avoqado.pos.designsystem.components.AvoqadoDialog(
            title = "Esta forma de pago no lleva propina",
            description = "El cliente dejó ${formatAmount(propinaCents)} de propina. Con «${tipo.name}» se registran $sinLaPropina " +
                "y la propina no queda en la venta.",
            onDismiss = elegirOtra,
            actionButton = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                ) {
                    com.avoqado.pos.designsystem.components.PrimaryButton(text = "Elegir otra forma", onClick = elegirOtra, fullWidth = true)
                    TextButton(
                        onClick = { elegirOtraForma(com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender(tipo, sinPropina = true)) },
                        modifier = Modifier.sinTeclasDeClic(enWindows),
                    ) { Text("Registrar $sinLaPropina sin propina", style = MaterialTheme.typography.titleSmall) }
                }
            },
        ) {}
    } else if (metodosHabilitados && showManualMethodSheet && permiteHojaManual) {
        val montoEnLaHoja = montoDeOtraForma ?: amountCents
        ManualMethodSheet(
            amountCents = montoEnLaHoja,
            propinaCents = propinaCents,
            esPagoMixto = pagoMixto != null,
            esUltimo = pagoMixto != null && montoEnLaHoja == porPagarCents,
            preparando = preparacion != null,
            tenderTypes = if (preparacion != null) tenderTypes.filter { it.baseMethod != "CASH" } else tenderTypes,
            onSelect = { method ->
                if (propinaCents > 0 && method is com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender && !method.option.captureTip) {
                    tipoSinPropina = method.option
                } else elegirOtraForma(method)
            },
            onDismiss = { showManualMethodSheet = false },
            tarjetaDeRegalo = if (pagoMixto != null && conductaDeSaldo?.visible == true && onSaldoSelected != null) {
                {
                    val saldoCompleto = montoEnLaHoja == porPagarCents
                    TextButton(
                        onClick = {
                            if (!sinRedVigente && puedeCobrarMonto(montoEnLaHoja) && saldoCompleto) {
                                showManualMethodSheet = false
                                onSaldoSelected()
                            }
                        },
                        enabled = !sinRed && saldoCompleto && conductaDeSaldo.habilitada,
                        modifier = Modifier.fillMaxWidth().sinTeclasDeClic(enWindows),
                    ) { Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.FILA_COBRO) }
                    val motivo = when {
                        hayPreparados -> "Quita los pagos preparados para usar una tarjeta de regalo."
                        !saldoCompleto -> "Disponible al cobrar el saldo completo."
                        sinRed -> "Conéctate para usar una tarjeta de regalo."
                        else -> conductaDeSaldo.motivo
                    }
                    motivo?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            } else null,
        )
    }

    val tarjeta = tarjetaPorConfirmar
    if (metodosHabilitados && tarjeta != null && permiteHojaManual) {
        AvisoDeTerminalDeAvoqadoDialog(
            amountCents = montoDeOtraForma
                ?: if ((tarjeta as? com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender)?.sinPropina == true) amountCents - propinaCents else amountCents,
            revisarUltimoPago = pagoMixto != null && montoDeOtraForma == porPagarCents,
            preparando = preparacion != null,
            onRegistrar = {
                tarjetaPorConfirmar = null
                if (metodosVigentes) registrarOtroMetodo(tarjeta)
            },
            onNoRegistrar = { tarjetaPorConfirmar = null },
            consejo = com.avoqado.pos.payment.domain.AvisoDeTerminalDeAvoqado.consejo(deMesa = cobroDeMesa),
        )
    }

    // La parte elegida queda en el VM para que cerrar o girar la ventana no cambie el mínimo.
    val montoDeRecepcion = pagoMixto?.montoRecibido
    if (pagoMixto != null && montoDeRecepcion != null && metodosHabilitados) {
        EfectivoRecibidoEnMesa(
            totalCents = montoDeRecepcion,
            esUltimo = pagoMixto.recepcionMixtaEsUltima,
            puedeConfirmar = puedeConfirmarRecepcion,
            onConfirm = { if (metodosVigentes && puedeConfirmarRecepcion) onCashCustomSelected?.invoke(it) },
            onDismiss = pagoMixto.onCerrarRecepcion,
            recibidoInicialCents = pagoMixto.recibidoInicialCents,
            preparando = preparacion != null,
        )
    } else if (metodosHabilitados && showCustomCashSheet) {
        CustomCashSheet(
            totalCents = efectivoCents,
            conTotal = efectivoConTotal,
            onConfirm = { amount ->
                showCustomCashSheet = false
                if (metodosVigentes) onCashCustomSelected?.invoke(amount)
            },
            onDismiss = { showCustomCashSheet = false },
        )
    }

    if (pagoMixto != null && pagoEnEdicion != null && metodosHabilitados && preparando && !registrando) {
        ModificarPagoPreparadoSheet(
            pago = pagoEnEdicion,
            maximoCents = (porPagarCents - (importePreparado - pagoEnEdicion.montoCents)).coerceAtLeast(0),
            efectivoPara = { monto -> pagoMixto.efectivoAlEditarFila(pagoEnEdicion.numero, monto) },
            valida = { monto -> pagoMixto.edicionValida(pagoEnEdicion.numero, monto) },
            onGuardar = {
                numeroEnEdicion = null
                if (metodosVigentes) pagoMixto.onModificarPreparado(pagoEnEdicion.numero, it)
            },
            onQuitar = {
                numeroEnEdicion = null
                if (metodosVigentes) pagoMixto.onQuitarPreparado(pagoEnEdicion.numero)
            },
            onDismiss = { numeroEnEdicion = null },
        )
    }

    if (showItemsSheet && pagoMixto != null) {
        AvoqadoModalBottomSheet(onDismissRequest = { showItemsSheet = false }, dragHandle = null, conXPropia = true) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.lg)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    CloseButton(onClick = { showItemsSheet = false })
                }
                PagosDelCobro(
                    cuenta = pagoMixto.cuenta,
                    onPropina = onAbrirPropina?.takeIf { ultimoPago == null && !hayPreparados }?.let { abrir ->
                        {
                            showItemsSheet = false
                            abrir()
                        }
                    },
                    tituloCuenta = pagoMixto.titulo,
                    items = renglonesParaVer,
                    propinaPorCobrarCents = propinaPendiente,
                    propinaHabilitada = metodosHabilitados,
                    comprobantes = pagoMixto.comprobantes,
                    onImprimirComprobante = pagoMixto.onImprimirComprobante,
                    habilitarImpresion = !registrando && !pagoMixto.imprimiendo && !sinRed,
                    mesero = pagoMixto.mesero,
                    preparados = preparacion?.pagos.orEmpty(),
                    efectivoDelUltimoPreparado = efectivoDelUltimoPreparado,
                    onEditarPreparado = editarPreparado,
                    onVerRegistrado = verRegistrado,
                )
                pagoMixto.mensajeDeImpresion?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    } else if (showItemsSheet) {
        PaymentItemsSheet(
            renglones = renglonesParaVer,
            splitType = paymentContext.splitType,
            mostrarNotaDelCobro = pagoMixto == null,
            onDismiss = { showItemsSheet = false },
        )
    }
}

/**
 * D57: antes de registrar a mano una TARJETA, la pregunta de si se cobró en una terminal de Avoqado (textos y cuándo sale:
 * [com.avoqado.pos.payment.domain.AvisoDeTerminalDeAvoqado]). Cerrar con la X, tocar fuera o «No registrar» no registra nada
 * y deja al mesero en el cobro, como estaba. En Windows Enter y Espacio no pican «registrar» (registra dinero).
 */
@Composable
internal fun AvisoDeTerminalDeAvoqadoDialog(
    amountCents: Int,
    revisarUltimoPago: Boolean,
    onRegistrar: () -> Unit,
    onNoRegistrar: () -> Unit,
    preparando: Boolean = false,
    /** El Cambio (D2) pone el suyo: el de Cobrar habla de «Mesas». */
    consejo: String = com.avoqado.pos.payment.domain.AvisoDeTerminalDeAvoqado.CONSEJO,
    /** El Cambio (D2) manda su monto ya escrito: sus centavos son `Long` y no caben en [amountCents]. */
    montoConFormato: String? = null,
) {
    val aviso = com.avoqado.pos.payment.domain.AvisoDeTerminalDeAvoqado
    val enWindows = LocalEsEscritorio.current
    com.avoqado.pos.designsystem.components.AvoqadoDialog(
        title = aviso.TITULO,
        description = aviso.TEXTO,
        onDismiss = onNoRegistrar,
        actionButton = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            ) {
                com.avoqado.pos.designsystem.components.PrimaryButton(
                    text = aviso.NO_REGISTRAR,
                    onClick = onNoRegistrar,
                    fullWidth = true,
                )
                TextButton(onClick = onRegistrar, modifier = Modifier.sinTeclasDeClic(enWindows)) {
                    Text(
                        when {
                            preparando -> "Fue otra terminal · Preparar pago"
                            revisarUltimoPago -> "Fue otra terminal · Revisar último pago"
                            else -> aviso.registrar(montoConFormato ?: formatAmount(amountCents))
                        },
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
        },
    ) {
        Text(
            text = consejo,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

// MARK: - Custom Cash Bottom Sheet (matching iOS "Monto recibido")

/**
 * Registrar un cobro que NO pasó por Avoqado. Sin teclado ni cambio: el monto
 * es exactamente el total, así que un toque cierra la venta.
 *
 * NO pregunta débito o crédito a propósito — el mesero no siempre lo sabe y un
 * dato inventado es peor que uno genérico.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManualMethodSheet(
    amountCents: Int,
    propinaCents: Int,
    esPagoMixto: Boolean,
    esUltimo: Boolean,
    tenderTypes: List<com.avoqado.pos.payment.domain.TenderTypeOption>,
    onSelect: (com.avoqado.pos.payment.domain.ManualPaymentChoice) -> Unit,
    onDismiss: () -> Unit,
    tarjetaDeRegalo: (@Composable () -> Unit)?,
    preparando: Boolean = false,
) {
    val enWindows = LocalEsEscritorio.current
    AvoqadoModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = esPagoMixto),
        dragHandle = if (esPagoMixto) null else ({ androidx.compose.material3.BottomSheetDefaults.DragHandle() }),
        conXPropia = esPagoMixto,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (esPagoMixto) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = AvoqadoTheme.spacing.lg)
                .padding(top = if (esPagoMixto) AvoqadoTheme.spacing.md else 0.dp, bottom = AvoqadoTheme.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "¿Cómo pagó el cliente?",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                if (esPagoMixto) CloseButton(onDismiss)
            }
            val registro = when {
                preparando -> "Este pago · ${formatAmount(amountCents)}"
                esUltimo -> "Último pago por confirmar · ${formatAmount(amountCents)}"
                esPagoMixto -> "Abono a la mesa · ${formatAmount(amountCents)}"
                else -> "Se registra ${formatAmount(amountCents)} como cobrado. No entra al corte de efectivo."
            }
            Text(
                text = registro,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm),
            )
            if (esPagoMixto && tenderTypes.isNotEmpty()) Text("Formas de pago del negocio", style = MaterialTheme.typography.labelLarge)
            tenderTypes
                .sortedWith(compareBy({ it.posSection != "PRIMARY" }, { it.displayOrder }, { it.name }))
                .forEach { tender ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .sinTeclasDeClic(enWindows)
                            .clickable { onSelect(com.avoqado.pos.payment.domain.ManualPaymentChoice.Tender(tender)) }
                            .padding(AvoqadoTheme.spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = tender.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = when {
                                    tender.captureTip -> "Forma de pago del negocio"
                                    propinaCents > 0 -> "Sin propina: se registran ${formatAmount(amountCents - propinaCents)}"
                                    else -> "Forma de pago del negocio · sin propina"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

            if (esPagoMixto) Text("Otras formas", style = MaterialTheme.typography.labelLarge)
            com.avoqado.pos.payment.domain.ManualPaymentMethod.entries.forEach { method ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .sinTeclasDeClic(enWindows)
                        .clickable { onSelect(com.avoqado.pos.payment.domain.ManualPaymentChoice.Fixed(method)) }
                        .padding(AvoqadoTheme.spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = method.label,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = method.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        Icons.Filled.ChevronRight,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            tarjetaDeRegalo?.invoke()
        }
    }
}

/**
 * Una tecla sobre «Monto recibido». Mismo criterio que el teclado de la pantalla: el dígito entra
 * como centavos (1→5→0→0→0 = $150.00) y retroceso quita el último. null = la tecla no es de aquí.
 *
 * 🔴 Las teclas físicas sólo cuentan en WINDOWS. En ANDROID no hay teclado (founder, 17-nov) y lo único que teclea es la pistola: un
 * código con «Monto recibido» abierto entraba como efectivo y su Enter cobraba (hz:f28a005c:D9).
 * Prueba: `MontoConTeclaTest`.
 */
internal fun montoConTecla(cents: Int, caracter: Char?, borrar: Boolean): Int? = when {
    borrar -> cents / 10
    caracter != null && caracter in '0'..'9' -> if (cents < 10_000_000) cents * 10 + (caracter - '0') else cents
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CustomCashSheet(
    totalCents: Int,
    /**
     * F5 en Windows: abre con el total ya puesto, F5 otra vez cobra exacto y la primera tecla lo reemplaza. En Windows
     * sólo F5 cobra, nunca Enter: la pistola termina cada código con Enter y un escaneo corto o partido cobraría sin que
     * nadie lo pidiera (Codex r1-r4; founder, 19-oct). Una tecla F nunca la manda una pistola.
     */
    conTotal: Boolean = false,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var inputCents by remember { mutableIntStateOf(if (conTotal) totalCents else 0) }
    var totalSugerido by remember { mutableStateOf(conTotal) }
    fun teclear(caracter: Char?, borrar: Boolean): Boolean {
        inputCents = montoConTecla(if (totalSugerido) 0 else inputCents, caracter, borrar) ?: return false
        totalSugerido = false
        return true
    }
    val isValid = inputCents >= totalCents
    val changeCents = if (isValid) inputCents - totalCents else 0

    // Teclado físico (POS de Windows): sin esto el monto sólo entraba con el
    // mouse. Mismo patrón que `PinPadView`. La hoja abre su propia ventana: se pide el foco al abrir.
    // Un clic en un botón de la pantalla se lleva el foco, pero sigue DENTRO de esta columna, así que
    // `onPreviewKeyEvent` (de padre a hijo) sigue viendo las teclas.
    val foco = remember { androidx.compose.ui.focus.FocusRequester() }
    val enWindows = LocalEsEscritorio.current
    LaunchedEffect(Unit) { runCatching { foco.requestFocus() } }

    AvoqadoModalBottomSheet(
        conXPropia = true,
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(foco)
                .focusable()
                .sinTeclasDeClic(enWindows)
                .onPreviewKeyEvent { e ->
                    if (!enWindows) return@onPreviewKeyEvent false   // ver `montoConTecla`
                    // El monto se mide al momento, no con `isValid`: una cifra y la tecla que cobra pueden llegar en el
                    // mismo despacho, antes de recomponer (Codex r4 #3).
                    val alcanza = inputCents >= totalCents
                    val conModificador = e.isCtrlPressed || e.isAltPressed || e.isMetaPressed || e.isShiftPressed
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    if (e.key == Key.F5 && !conModificador) {
                        if (totalSugerido) onConfirm(totalCents)
                        else if (alcanza) onConfirm(inputCents)
                        return@onPreviewKeyEvent true
                    }
                    teclear(
                        caracter = e.utf16CodePoint.takeIf { it > 0 }?.toChar(),
                        borrar = e.key == Key.Backspace,
                    )
                }
                .padding(horizontal = AvoqadoTheme.spacing.lg)
                .padding(bottom = AvoqadoTheme.spacing.xxl),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Monto recibido",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Cerrar",
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))

            // Amount display
            Text(
                text = formatMoney(inputCents / 100.0),
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
                color = if (inputCents == 0) MaterialTheme.colorScheme.outlineVariant
                else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))

            // Minimum / Change hint
            if (isValid && changeCents > 0) {
                Text(
                    text = "Cambio: ${formatMoney(changeCents / 100.0)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Success,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            } else if (conTotal && totalSugerido) {
                Text(
                    text = "F5 otra vez: exacto · o teclea lo que te dieron",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            } else {
                Text(
                    text = "Mínimo ${formatMoney(totalCents / 100.0)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            // Keypad with decimal
            val buttons = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf(".", "0", "\u232B"),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant,
                        RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                    )
                    .background(MaterialTheme.colorScheme.outlineVariant),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                buttons.forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        row.forEach { label ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp)
                                    .background(MaterialTheme.colorScheme.surface)
                                    .clickable {
                                        // "." no hace nada: los dígitos ya entran como centavos.
                                        teclear(caracter = label.singleOrNull(), borrar = label == "\u232B")
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.titleLarge,
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            // Confirmar button
            androidx.compose.material3.Button(
                // Se vuelve a medir: `enabled` puede venir de antes de la última cifra (Codex r5 #1).
                onClick = { if (inputCents >= totalCents) onConfirm(inputCents) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                enabled = isValid,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.xl),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                ),
            ) {
                Text(
                    text = "Confirmar",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TeclaDeAtajo("F5", Modifier.padding(start = AvoqadoTheme.spacing.sm), color = LocalContentColor.current.copy(alpha = 0.8f))
            }
        }
    }
}

@Composable
private fun PaymentBreakdownCard(
    paymentContext: PaymentContext,
    onViewProducts: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .widthIn(max = 500.dp)
            .fillMaxWidth()
            .padding(horizontal = AvoqadoTheme.spacing.xl)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.xl))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.xl),
            ),
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = AvoqadoTheme.spacing.lg,
                vertical = AvoqadoTheme.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            Text(
                text = "Desglose",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SummaryRow("Subtotal", paymentContext.subtotalCents)

            if (paymentContext.discountCents > 0) {
                SummaryRow(
                    "Descuento",
                    -paymentContext.discountCents,
                    valueColor = MaterialTheme.colorScheme.onSurface,
                )
            }

            if (paymentContext.taxCents > 0) {
                SummaryRow("Impuestos", paymentContext.taxCents)
            }

            if (paymentContext.tipCents > 0) {
                SummaryRow(
                    "Propina",
                    paymentContext.tipCents,
                    valueColor = Success,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SummaryRow(
                "Total",
                paymentContext.totalCents,
                labelStyle = MaterialTheme.typography.titleMedium,
                valueStyle = MaterialTheme.typography.titleMedium,
            )
        }

        if (onViewProducts != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onViewProducts)
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ReceiptLong,
                    contentDescription = null,
                    modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.widthIn(min = AvoqadoTheme.spacing.sm))
                Text(
                    text = "Ver productos (${paymentContext.items.sumOf { it.quantity }})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.weight(1f))
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(AvoqadoTheme.dimensions.iconMedium),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SummaryRow(
    label: String,
    cents: Int,
    labelStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
    valueStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = labelStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = formatSignedAmount(cents),
            style = valueStyle,
            color = valueColor,
            fontWeight = FontWeight.Medium,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PaymentItemsSheet(
    renglones: List<PaymentItem>,
    splitType: String,
    mostrarNotaDelCobro: Boolean,
    onDismiss: () -> Unit,
) {
    AvoqadoModalBottomSheet(
        conXPropia = true,
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = AvoqadoTheme.spacing.xl),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AvoqadoTheme.spacing.lg),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs),
                ) {
                    Text(
                        text = "Productos",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    if (mostrarNotaDelCobro) {
                        Text(
                            text = when (splitType) {
                                "CUSTOMAMOUNT", "EQUALPARTS" -> "Pago parcial: los productos se muestran como referencia."
                                else -> "Detalle de lo que se va a cobrar."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Cerrar",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(
                    horizontal = AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.xs,
                ),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            ) {
                items(renglones.conSusCombos()) { (item, piezas) ->
                    PaymentItemCard(item = item, piezas = piezas)
                }
            }
        }
    }
}

@Composable
private fun PaymentItemCard(item: PaymentItem, piezas: List<PaymentItem>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            )
            .padding(AvoqadoTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs),
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                // 0 = un concepto que no es producto («Cambio de precio»); un combo dice su precio a la derecha y sus piezas abajo.
                if (item.quantity > 0 && piezas.isEmpty()) Text(
                    text = item.weightSummary ?: "${item.quantity} x ${formatAmount(item.unitPrice)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = formatAmount(item.lineTotal),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
            )
        }

        for (pieza in piezas) PiezaDelCombo(pieza)

        if (item.modifiers.isNotEmpty()) {
            Text(
                text = item.modifiers.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (!item.note.isNullOrBlank()) {
            Text(
                text = "Nota: ${item.note}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (item.isCortesia) {
            Text(
                text = "Cortesía",
                style = MaterialTheme.typography.labelLarge,
                color = Success,
            )
        }
    }
}

private fun formatAmount(cents: Int): String {
    return formatMoney(cents / 100.0)
}

private fun formatSignedAmount(cents: Int): String {
    val prefix = if (cents < 0) "-" else ""
    return prefix + formatAmount(kotlin.math.abs(cents))
}

// MARK: - Cash Suggestions (matching iOS algorithm)

/**
 * Calculate 2 suggested cash amounts based on the total:
 * 1. Round up by range: <$100 → nearest $5, <$500 → nearest $50, else → nearest $100
 * 2. Find next common bill multiples: $20, $50, $100, $200, $500, $1000
 */
private fun calculateCashSuggestions(totalCents: Int): List<Int> {
    val suggestions = mutableListOf<Int>()
    val totalPesos = totalCents / 100.0

    // Stage 1: Round-up by amount range
    val rounded = when {
        totalPesos < 100 -> ceil(totalPesos / 5.0) * 5.0
        totalPesos < 500 -> ceil(totalPesos / 50.0) * 50.0
        else -> ceil(totalPesos / 100.0) * 100.0
    }
    val roundedCents = rounded.aCentavos()
    if (roundedCents > totalCents) {
        suggestions.add(roundedCents)
    }

    // Stage 2: Find bill multiples
    val commonBills = listOf(20, 50, 100, 200, 500, 1000)
    for (bill in commonBills) {
        val multiplier = ceil(totalPesos / bill.toDouble())
        val billAmount = (multiplier * bill).aCentavos()
        if (billAmount >= totalCents && !suggestions.contains(billAmount)) {
            suggestions.add(billAmount)
        }
        if (suggestions.size >= 2) break
    }

    return suggestions.distinct().sorted().take(2)
}

/** Format amount compactly: $250 (no decimals) or $250.50 (with decimals) */
internal fun formatCompactAmount(cents: Int): String {
    val pesos = cents / 100.0
    return if (cents % 100 == 0) {
        formatMoney(pesos).removeSuffix(".00")
    } else {
        formatMoney(pesos)
    }
}

/**
 * El subtítulo bajo el importe. Sin terminal, «envía el cobro a una terminal» mandaba a algo que no se puede (iPad, 31-oct; igual en
 * iOS). D5 · B2b (B3): una mesa cobrada sin internet es sólo efectivo.
 */
internal fun subtituloDelCobro(
    terminalsUnavailable: Boolean,
    metodosHabilitados: Boolean,
    soloEfectivoSinRed: Boolean,
    /** na8a23ce (0199df): el aparato sin red ([PaymentFlowViewModel.sinRedEnElCobro]): la terminal necesita internet. */
    sinRed: Boolean = false,
): String = when {
    soloEfectivoSinRed && metodosHabilitados -> "Cobra en efectivo"
    // Codex r3 #3: también con los métodos apagados (cuenta de tarjetas de regalo sin red): nunca «Envía el cobro a una terminal».
    sinRed -> SUBTITULO_SIN_RED
    terminalsUnavailable && metodosHabilitados -> "Cobra en efectivo o conecta una terminal"
    else -> "Envía el cobro a una terminal para procesar el pago"
}

/**
 * na8a23ce (0199df): sin red, «Envía el cobro a una terminal» mandaba a algo que no se puede. Offline es un estado normal: se dice. No
 * promete efectivo (Codex r1 #3 y r2 #6): un cupón, un descuento con aprobación o una cortesía sin permiso no se cobran sin red, y el
 * efectivo ya dice su motivo al tocarlo.
 */
internal const val SUBTITULO_SIN_RED = "Sin conexión: el cobro con terminal necesita internet"

@Composable
private fun BotonesDePagoMixto(
    enWindows: Boolean,
    metodosHabilitados: Boolean,
    efectivo: () -> Unit,
    otroBillete: () -> Unit,
    tarjeta: () -> Unit,
    otraForma: () -> Unit,
    tarjetaDisponible: Boolean,
    /** Al preparar pagos (v5): un solo «Efectivo» con su renglón (exacto, devuelve o falta) y sin «Otro billete». */
    subEfectivo: String? = null,
    efectivoConCambio: Boolean = false,
    efectivoHabilitado: Boolean = metodosHabilitados,
) {
    val espacio = AvoqadoTheme.spacing
    val forma = RoundedCornerShape(50)
    val efectivoDividido: @Composable (Modifier) -> Unit = { modifier ->
        if (subEfectivo != null) {
            TeclaDeMetodoDeMesa(
                "Efectivo", subEfectivo, efectivoHabilitado, enWindows, efectivo, modifier, tecla = "F5",
                estilo = if (efectivoConCambio) EstiloDeMetodo.VERDE else EstiloDeMetodo.SOLIDO, alto = 56.dp, forma = forma,
            )
        } else {
            val color = MaterialTheme.colorScheme
            Surface(
                modifier = modifier,
                shape = forma,
                color = if (metodosHabilitados) color.primary else color.onSurface.copy(alpha = 0.12f),
                contentColor = if (metodosHabilitados) color.onPrimary else color.onSurface.copy(alpha = 0.38f),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BotonDeMetodoDeMesa(
                        "Efectivo exacto",
                        efectivo,
                        metodosHabilitados,
                        enWindows,
                        Modifier.weight(1.15f),
                        tecla = "F5",
                    )
                    Box(Modifier.size(width = 1.dp, height = 24.dp).background(LocalContentColor.current.copy(alpha = 0.38f)))
                    BotonDeMetodoDeMesa(
                        "Otro billete", otroBillete, metodosHabilitados, enWindows, Modifier.weight(1f),
                        icono = Icons.Filled.ExpandMore,
                    )
                }
            }
        }
    }
    val botones: @Composable (Modifier) -> Unit = { modifier ->
        val color = MaterialTheme.colorScheme
        val habilitada = metodosHabilitados && tarjetaDisponible
        Surface(
            modifier = modifier,
            shape = forma,
            color = if (habilitada) color.primary else color.onSurface.copy(alpha = 0.12f),
            contentColor = if (habilitada) color.onPrimary else color.onSurface.copy(alpha = 0.38f),
        ) {
            BotonDeMetodoDeMesa("Tarjeta", tarjeta, habilitada, enWindows, tecla = "F4")
        }
        Surface(
            modifier = modifier,
            shape = forma,
            border = androidx.compose.foundation.BorderStroke(1.dp, color.outlineVariant),
            color = color.surface,
            contentColor = if (metodosHabilitados) color.onSurface else color.onSurface.copy(alpha = 0.38f),
        ) {
            BotonDeMetodoDeMesa("Otra forma de pago", otraForma, metodosHabilitados, enWindows, icono = Icons.Filled.ChevronRight)
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = espacio.xxs)) {
        HorizontalDivider(Modifier.padding(bottom = espacio.xxs))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 430.dp) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(espacio.xs)) {
                    efectivoDividido(Modifier.weight(1.9f))
                    botones(Modifier.weight(1f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(espacio.xs)) {
                    efectivoDividido(Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(espacio.xs)) {
                        botones(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

private enum class EstiloDeMetodo { SOLIDO, VERDE, CONTORNO }

/**
 * Un método de pago grande (v5, 29-nov): nombre, su tecla de WINDOWS y un renglón chico («Exacto $20.00», «Devuelve $30.00»).
 * [llenar]: en la columna «¿Cómo paga?» ocupa todo su espacio; en el pie mide [alto].
 */
@Composable
private fun TeclaDeMetodoDeMesa(
    texto: String,
    sub: String?,
    habilitado: Boolean,
    enWindows: Boolean,
    accion: () -> Unit,
    modifier: Modifier = Modifier,
    tecla: String? = null,
    estilo: EstiloDeMetodo = EstiloDeMetodo.CONTORNO,
    alto: androidx.compose.ui.unit.Dp = 56.dp,
    forma: androidx.compose.ui.graphics.Shape = RoundedCornerShape(16.dp),
    alineacion: Alignment.Horizontal = Alignment.CenterHorizontally,
    llenar: Boolean = false,
) {
    val color = MaterialTheme.colorScheme
    val espacio = AvoqadoTheme.spacing
    val apagado = color.onSurface.copy(alpha = 0.38f)
    val fondo = when {
        !habilitado && estilo != EstiloDeMetodo.CONTORNO -> color.onSurface.copy(alpha = 0.12f)
        estilo == EstiloDeMetodo.VERDE -> com.avoqado.pos.designsystem.theme.DiscountText
        estilo == EstiloDeMetodo.SOLIDO -> color.primary
        else -> color.surface
    }
    val contenido = when {
        !habilitado -> apagado
        estilo == EstiloDeMetodo.VERDE -> androidx.compose.ui.graphics.Color.White
        estilo == EstiloDeMetodo.SOLIDO -> color.onPrimary
        else -> color.onSurface
    }
    Surface(
        modifier = modifier,
        shape = forma,
        color = fondo,
        contentColor = contenido,
        border = if (estilo == EstiloDeMetodo.CONTORNO) androidx.compose.foundation.BorderStroke(1.dp, color.outlineVariant) else null,
    ) {
        Column(
            Modifier.fillMaxWidth().then(if (llenar) Modifier.fillMaxSize() else Modifier.heightIn(min = alto))
                .sinTeclasDeClic(enWindows)
                .clickable(enabled = habilitado, role = Role.Button, onClick = accion)
                .padding(horizontal = espacio.md, vertical = espacio.xs),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = alineacion,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(texto, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (tecla != null) TeclaDeAtajo(tecla, Modifier.padding(start = espacio.xs), color = LocalContentColor.current)
            }
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * La columna «¿Cómo paga?» (v5, 29-nov, como Toast): Efectivo y Tarjeta grandes, los métodos del negocio a la vista de dos en
 * dos y «Otro método» al final (fijos y tarjeta de regalo). Llena todo el alto; si no caben, se desliza.
 */
@Composable
private fun ColumnaDeMetodosDeMesa(
    modifier: Modifier,
    enWindows: Boolean,
    habilitados: Boolean,
    subEfectivo: String?,
    efectivoConCambio: Boolean,
    efectivoHabilitado: Boolean,
    onEfectivo: () -> Unit,
    tarjetaDisponible: Boolean,
    subTarjeta: String,
    onTarjeta: () -> Unit,
    metodosDelNegocio: List<com.avoqado.pos.payment.domain.TenderTypeOption>,
    onMetodoDelNegocio: (com.avoqado.pos.payment.domain.TenderTypeOption) -> Unit,
    onOtroMetodo: () -> Unit,
) {
    val espacio = AvoqadoTheme.spacing
    val hueco = 10.dp
    Column(modifier, verticalArrangement = Arrangement.spacedBy(espacio.sm)) {
        Text(
            "¿CÓMO PAGA?", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { heading() },
        )
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val pares = metodosDelNegocio.chunked(2)
            val filas = 3 + pares.size
            val caben = (maxHeight - hueco * (filas - 1)) / filas >= 52.dp
            Column(
                Modifier.fillMaxSize().then(if (caben) Modifier else Modifier.verticalScroll(rememberScrollState())),
                verticalArrangement = Arrangement.spacedBy(hueco),
            ) {
                val renglon = if (caben) Modifier.weight(1f).heightIn(max = 150.dp) else Modifier.height(56.dp)
                TeclaDeMetodoDeMesa(
                    "Efectivo", subEfectivo, efectivoHabilitado, enWindows, onEfectivo, renglon.fillMaxWidth(), tecla = "F5",
                    estilo = if (efectivoConCambio) EstiloDeMetodo.VERDE else EstiloDeMetodo.SOLIDO, llenar = true,
                )
                TeclaDeMetodoDeMesa(
                    "Tarjeta", subTarjeta, habilitados && tarjetaDisponible, enWindows, onTarjeta,
                    renglon.fillMaxWidth(), tecla = "F4", estilo = EstiloDeMetodo.SOLIDO, llenar = true,
                )
                for (par in pares) {
                    Row(renglon.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(hueco)) {
                        for (metodo in par) {
                            TeclaDeMetodoDeMesa(
                                metodo.name, null, habilitados, enWindows, { onMetodoDelNegocio(metodo) },
                                Modifier.weight(1f).fillMaxHeight(), alineacion = Alignment.Start, llenar = true,
                            )
                        }
                        if (par.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                TeclaDeMetodoDeMesa(
                    "Otra forma de pago", null, habilitados, enWindows, onOtroMetodo, renglon.fillMaxWidth(), llenar = true,
                )
            }
        }
    }
}

@Composable
private fun BotonDeMetodoDeMesa(
    texto: String,
    accion: () -> Unit,
    habilitado: Boolean,
    enWindows: Boolean,
    modifier: Modifier = Modifier,
    tecla: String? = null,
    icono: androidx.compose.ui.graphics.vector.ImageVector? = null,
) {
    val espacio = AvoqadoTheme.spacing
    Row(
        modifier.heightIn(min = 48.dp)
            .sinTeclasDeClic(enWindows)
            .clickable(enabled = habilitado, role = Role.Button, onClick = accion)
            .padding(horizontal = espacio.xxs),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(texto, style = MaterialTheme.typography.titleSmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.weight(1f, fill = false))
        if (tecla != null) TeclaDeAtajo(tecla, Modifier.padding(start = espacio.xxs), color = LocalContentColor.current)
        if (icono != null) {
            Icon(icono, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}
