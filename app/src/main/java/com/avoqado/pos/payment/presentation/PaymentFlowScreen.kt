package com.avoqado.pos.payment.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.presentation.*
import com.avoqado.pos.giftcards.domain.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.activity.compose.BackHandler
import com.avoqado.pos.designsystem.components.AtajoDeTeclado
import com.avoqado.pos.designsystem.components.BarreraDeAtajos
import com.avoqado.pos.designsystem.components.HojaConAtajo
import com.avoqado.pos.designsystem.components.FullscreenHeaderNav
import com.avoqado.pos.payment.domain.FormaPreparadaDeMesa
import com.avoqado.pos.payment.domain.PagoDeLaCuenta
import com.avoqado.pos.transactions.presentation.TransactionDetailPanel
import com.avoqado.pos.transactions.presentation.TransactionsViewModel
import com.avoqado.pos.payment.data.model.ObjetivoDeLaDeclaracion
import com.avoqado.pos.payment.data.model.OrigenDeLaDeclaracion
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.giftcards.data.avisoTrasElAbono
import com.avoqado.pos.designsystem.components.AvoqadoFullscreenHeader
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.sinTeclasDeClic
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.customers.presentation.CreateCustomerView
import com.avoqado.pos.customers.presentation.CustomersView
import com.avoqado.pos.customers.domain.esTextoDeTelefono
import com.avoqado.pos.customers.presentation.CustomersViewModel
import com.avoqado.pos.designsystem.components.panelEncima
import com.avoqado.pos.designsystem.components.sinElegirseConTab
import com.avoqado.pos.designsystem.components.tabEntraAqui
import com.avoqado.pos.payment.data.model.PaymentFlowState
import com.avoqado.pos.payment.data.model.PaymentMethod
import com.avoqado.pos.pos.data.model.TITULO_AVISO_DE_PRECIO
import com.avoqado.pos.pos.presentation.cart.CartState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class HojaDeSaldo(
    val tarjeta: TarjetaIdentificada? = null,
    val desdeMesa: Boolean = false,
) {
    fun alIdentificar(tarjeta: TarjetaIdentificada): HojaDeSaldo = HojaDeSaldo(tarjeta, desdeMesa)
}

@Composable
fun PaymentFlowScreen(
    cartState: CartState,
    onPaymentCommitted: (PaymentCompletion) -> Unit,
    onDone: () -> Unit,
    onCancel: () -> Unit,
    /**
     * Se resolvió un cobro pendiente de OTRA venta: cierra este flujo y muestra el mensaje
     * en la pantalla que queda. Ver [PaymentFlowViewModel.previousChargeResolved].
     * I-1 (re-revisión): SIN valor por defecto — el `{ onCancel() }` de antes se tragaba «El cobro anterior sí se había
     * realizado» en la mesa. Cada anfitrión lo pinta y llama `reconocerCobroAnteriorResuelto()`.
     */
    onPreviousChargeResolved: (String) -> Unit,
    splitConfig: SplitConfig = SplitConfig(),
    /**
     * «Dividir» recibe la falta confirmada de la mesa. Null conserva la semilla del anfitrión. D7 v22: true = el anfitrión sacó la venta del
     * cobro; false = se quedó (p. ej. sin conexión) y los toques pendientes siguen.
     */
    onSplitImporte: ((saldoConfirmadoCents: Int?, propinaCents: Int) -> Boolean)? = null,
    /**
     * Cliente que el cajero ya eligió ANTES de cobrar (encabezado del carrito o
     * cliente del cheque). Se lo lleva la orden y se muestra ya puesto en la
     * pantalla de recibo, en vez de pedirlo otra vez.
     */
    preselectedCustomerId: String? = null,
    preselectedCustomerName: String? = null,
    /**
     * 🔴 DINERO. Orden que esta venta YA tiene abierta porque una parte se cobró
     * antes (split de MOSTRADOR, sin mesa). Con esto la parte 2 se cobra contra
     * ella en vez de nacer suelta o crear una segunda orden. Lo resuelve el
     * carrito, que es el dueño de la venta. null = venta nueva, como siempre.
     */
    resumeOrderId: String? = null,
    /**
     * Quién abre el cobro. Default NORMAL (todo cobro de hoy queda igual). La bandeja «Pedidos en línea» pasa
     * `PEDIDO_EN_LINEA`: el cobro es de [resumeOrderId] aunque una mesa haya quedado en PAYING.
     */
    origen: com.avoqado.pos.payment.domain.OrigenDelCobro = com.avoqado.pos.payment.domain.OrigenDelCobro.NORMAL,
    /**
     * hz:a5bfa5e4:D6 (plan B): tras un ABONO con saldo (falta algo) no se enseña el recibo: después de la palomita se llama con el cobro y
     * se cierra como con «Venta nueva», para que quien abrió el cobro siga con la cuenta. Lo pasa sólo quien sabe seguir con ella (Cobrar
     * y la ventana de la cuenta). null = el recibo de siempre. Una mesa sigue su camino.
     */
    alSaltarReciboDeSaldo: ((com.avoqado.pos.giftcards.data.CobroConSaldo) -> Unit)? = null,
    /** hz:a5bfa5e4:D6 (plan B): [resumeOrderId] nació de un abono con saldo; ver `PaymentFlowViewModel.startPaymentFlow`. */
    cuentaNacidaDeSaldo: com.avoqado.pos.giftcards.data.CuentaNacidaDeSaldo? = null,
    /**
     * La «apertura» de este cobro cuando quien lo abre la guarda en su ViewModel (vive más que esta composición: p. ej. la
     * superposición de «Más» se cierra al recrearse la Activity y vuelve a abrirse). null = la de siempre, en un
     * `rememberSaveable`. Ver la nota de `aperturaDelCobro` abajo.
     */
    apertura: String? = null,
    habilitarPagoMixtoDeMesa: Boolean = false,
    continuacionDePagoMixto: Boolean = false,
    onSiguienteParte: ((PaymentCompletion) -> Unit)? = null,
    cobroDesdeMesa: Boolean = false,
    viewModel: PaymentFlowViewModel = hiltViewModel(),
    cuentaDeTarjetas: Boolean = false,
    onCreacionIncierta: (String, String) -> Unit = { _, _ -> },
    /** Codex código POS r7 #1: la venta mandó un cobro con tarjeta; ver `PaymentFlowViewModel.startPaymentFlow`. */
    onIntentoConTarjeta: (String) -> Unit = {},
    onCreacionResuelta: (String) -> Unit = {},
    ventaViva: () -> CartState = { cartState },
    fotoDeLaVenta: (() -> FotoDeLaVenta)? = null,
    vaciarVenta: (() -> Unit)? = null,
    restaurarVenta: ((FotoDeLaVenta) -> CartState?)? = null,
    registrarRecuperacionDeFoto: ((() -> Boolean, () -> Boolean, () -> Unit) -> Pair<() -> Unit, () -> Boolean>)? = null,
    alRestaurarSnapshot: (CartState) -> Unit = {},
    /** D2: el saldo de tarjeta frenó por el descuento del cliente (el carrito relee su aviso). */
    alFrenarPorDescuentoDelCliente: () -> Unit = {},
    desdeCuentasAbiertas: Boolean = false,
    pruebaPreseleccionada: TarjetaIdentificada? = null,
    onCuentaConSaldo: ((String) -> Unit)? = null,
    /** Tienda híbrida (A3): un folio. Ver `PaymentFlowViewModel.startPaymentFlow`. null (o que devuelva null) = como siempre. */
    textoSiLaCuentaSeCancelo: (() -> String?)? = null,
    /** Tienda híbrida (R100): el cobro sale de la bandeja «Pedidos en línea». Ver `PaymentFlowViewModel.startPaymentFlow`. */
    cobroDeLaBandeja: com.avoqado.pos.onlineorders.data.CobroDeLaBandeja? = null,
    /** D12 (Codex r3 H3): la revalidación justo antes de recibir el efectivo. Ver `PaymentFlowViewModel.startPaymentFlow`. null = como siempre. */
    antesDeRecibirEfectivo: (suspend () -> String?)? = null,
    /** D12 · Opción D: la puerta de la cuenta dijo que no (ver `PaymentFlowViewModel.startPaymentFlow`). */
    alNoPasarLaPuerta: ((String) -> Unit)? = null,
    /** D13: la foto de la puerta del efectivo de quien fijó el saldo (bandeja, «Pedidos → detalle»). null = la toma el cobro. */
    dineroConocido: com.avoqado.pos.payment.domain.DineroConocido? = null,
    /** hz:bdd815fd:D5: lo que faltaba según la pantalla que abre el cobro («Pedidos → Cobrar»). Ver `PaymentFlowViewModel.startPaymentFlow`. */
    saldoLeidoDeLaCuenta: Int? = null,
    /** D39 r10: el efectivo no se guarda en el aparato si se cae la red. Ver `PaymentFlowViewModel.startPaymentFlow`. */
    soloConConexion: Boolean = false,
) {
    val scopeDeSaldo = rememberCoroutineScope()
    // C5: la máquina de efectivo de esta PC (sólo WINDOWS). null = todo como hoy.
    val vistaDeLaMaquina = viewModel.maquina?.vista?.collectAsState()?.value
        ?.takeIf { com.avoqado.pos.designsystem.components.LocalEsEscritorio.current }
    val filaDeSaldo by viewModel.conductaDelSaldo.collectAsState()
    val conexionDelSaldo by viewModel.conexionDelSaldo.collectAsState()
    val servidorDelSaldo by viewModel.servidorDelSaldo.collectAsState()
    val resultadoDeSaldo by viewModel.desenlaceDeSaldo.collectAsState()
    val accionesDeRedHabilitadas = controlDeReciboDeTarjeta(cuentaDeTarjetas || resultadoDeSaldo != null, conexionDelSaldo, servidorDelSaldo, true)
    val ocupadoDeSaldo by viewModel.procesandoSaldo.collectAsState()
    val solicitudesDeSaldo = LocalSolicitudesDeSaldo.current
    val cuentasDeSaldoCerradas = LocalCuentasDeSaldoCerradas.current
    // Codex r2 #3: con la salida decidida (combo en un solo pago o sin cobro), la hoja se cierra y el flujo llega a su salida.
    val debeSalir by viewModel.debeSalir.collectAsState()
    val hojaVigente = hojaDeSaldoVigente(resultadoDeSaldo, ocupadoDeSaldo, viewModel.llaveDeLaSolicitudDeSaldo,
        viewModel.venueParaSaldo, solicitudesDeSaldo, entradaDisponible = filaDeSaldo.visible, saliendo = debeSalir)
    var hojaDelSaldo by remember { mutableStateOf<HojaDeSaldo?>(null) }
    val hojaMostrada = hojaDelSaldo
    val muestraSaldo = hojaMostrada != null
    val inicioDelToqueDeSaldo = if (habilitarPagoMixtoDeMesa) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
    var preseleccionConsumida by remember { mutableStateOf(false) }
    var reintentoDisponible by remember { mutableStateOf(false) }
    SideEffect {
        viewModel.configurarSaldo(ventaViva, fotoDeLaVenta, vaciarVenta, restaurarVenta, desdeCuentasAbiertas, alRestaurarSnapshot,
            alFrenarPorDescuento = alFrenarPorDescuentoDelCliente)
        viewModel.vincularRecuperacionDeFoto(registrarRecuperacionDeFoto)
    }
    // Salir del cobro sin cobrar (propina, elegir método): si ESTE cobro ya armó la cuenta de los vales (una
    // tarjeta rechazada, por ejemplo), se suelta, igual que con «Cancelar» (Codex r4 #6).
    val salirSinCobrar: () -> Unit = { viewModel.alSalirSinCobrar(); onCancel(); viewModel.quitarBotonesDelCliente() }
    val state by viewModel.state.collectAsState()
    // Ajustes › Sonidos: lo que ya sonó vive aquí arriba, antes de las hojas que reemplazan la pantalla (Codex código r2 #3).
    val tonoSonado = rememberTonoSonado(claveDelTonoDelCobro(state))
    val pagoMixtoDisponible by viewModel.pagoMixtoDisponible.collectAsState()
    val cuentaMixta by viewModel.estadoDeLaCuenta.collectAsState()
    val preparacionActual by viewModel.preparacionDeMesa.collectAsState()
    val preparacion = preparacionActual.takeIf { habilitarPagoMixtoDeMesa }
    val comprobantesMixtos by viewModel.comprobantesDeTarjeta.collectAsState()
    val cambiosDeMesa by viewModel.cambiosDeMesa.collectAsState()
    // Codex v5 r3/r4 («un solo aviso»): el mismo aviso del cambio, con su «Listo», en cada pantalla de la mesa.
    val avisoDelCambio: @Composable () -> Unit = {
        if (cambiosDeMesa.isNotEmpty()) {
            val aLaVista = cambiosDeMesa
            CambioConfirmadoDeMesa(aLaVista, pagosDeLaCuenta = cuentaMixta?.pagos?.size ?: 0) { viewModel.entenderCambiosDeMesa(aLaVista) }
        }
    }
    val imprimiendoMixto by viewModel.printSending.collectAsState()
    val resultadoDeImpresionMixta by viewModel.printResult.collectAsState()
    val mensajeDeImpresionMixta = if (imprimiendoMixto) "Imprimiendo…" else resultadoDeImpresionMixta
    val avisoDePropina by viewModel.avisoDePropina.collectAsState()
    // D12 · Opción D: al irse la pantalla, el permiso de la cuenta se termina (lo decide lo durable).
    // D7 v18: girar el aparato no es salir (como `CheckoutScreen`): no anula toques ni detiene la tarjeta.
    val actividad = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    androidx.compose.runtime.DisposableEffect(viewModel) {
        viewModel.alAparecer() // hz:7fab3d27:D1: la pantalla del cliente es del cobro a la vista
        onDispose {
            viewModel.alDesaparecer()
            viewModel.alSalirDeLaPantalla(gira = actividad?.isChangingConfigurations == true)
        }
    }
    // I1: el «no» de la puerta con red, neutro (nunca la pantalla roja): se lee, se cierra y se sale del cobro sin cobrar.
    val avisoDeLaPuerta by viewModel.avisoDeLaPuerta.collectAsState()
    avisoDeLaPuerta?.let { texto ->
        val cerrar = { viewModel.cerrarAvisoDeLaPuerta(); onCancel() }
        com.avoqado.pos.designsystem.components.AvoqadoDialog(title = texto, onDismiss = cerrar) {
            com.avoqado.pos.designsystem.components.PrimaryButton(text = "Entendido", onClick = cerrar)
        }
    }
    val metodosHabilitados by viewModel.metodosHabilitados.collectAsState()
    // Codex código r2 H1: con la máquina apagada o desemparejada, una venta con su efectivo en duda se ve en gris y dice por qué.
    val enDudaSinMaquina = viewModel.maquina?.bloqueadaSinMaquina?.collectAsState()?.value == true
    // Doble pantalla: cambia QUIÉN captura la propina.
    val customerDisplayActive by viewModel.customerDisplayActive.collectAsState()
    // D68 #12: el gris «No hay terminales conectadas» sólo con red; sin red la fila lleva al aviso «Sin conexión».
    val terminalesNoConectadas by viewModel.terminalesNoConectadas.collectAsState()
    val sinRedEnElCobro by viewModel.sinRedEnElCobro.collectAsState()
    val terminals by viewModel.onlineTerminals.collectAsState()
    val avisoDeOtroCobro by viewModel.avisoDeOtroCobro.collectAsState()
    val segundoAviso by viewModel.segundoAviso.collectAsState()
    val revisionDeTarjetas by viewModel.revisionDeTarjetas.collectAsState()
    LaunchedEffect(revisionDeTarjetas) { viewModel.releerAvisosDelSelector() }
    val avisoDeLoRevisado by viewModel.avisoDeLoRevisado.collectAsState()
    // C4: el servidor pidió el PIN de un gerente para declarar «no se cobró». El teclado sale sólo sobre la pantalla que
    // declaró (su `origen`).
    val pinDeGerente by viewModel.pidiendoPinDeGerente.collectAsState()
    // 🔴 Se COLECTA, no se lee del ViewModel a pelo: el refresh del catálogo es
    // asíncrono, y sin observarlo la hoja de "¿cómo pagó el cliente?" se quedaba
    // con la lista vacía de cuando se compuso — la primera venta tras abrir la app
    // no mostraba ningún tipo del negocio.
    val tenderTypes by viewModel.tenderTypes.collectAsState()
    val paymentContext = viewModel.buildPaymentContext()
    val customersViewModel: CustomersViewModel = hiltViewModel()
    val customerAttachSending by viewModel.customerAttachSending.collectAsState()
    val customerAttachResult by viewModel.customerAttachResult.collectAsState()
    val renglonDelSello by viewModel.renglonDelSello.collectAsState()
    // Una sola fuente para el nombre: la del ViewModel. Antes esta pantalla
    // guardaba el suyo aparte, arrancando siempre en null — de ahí que el
    // cliente del carrito no apareciera al terminar el cobro.
    val attachedCustomerName by viewModel.attachedCustomerName.collectAsState()
    var showCustomersSheet by rememberSaveable { mutableStateOf(false) }
    var showCreateCustomer by rememberSaveable { mutableStateOf(false) }
    var createCustomerSearchText by rememberSaveable { mutableStateOf("") }
    // El alta que pidió el formulario abierto: misma persistencia que su bandera, y se borra al abrir otro (Codex apps r5).
    var altaDelFormulario by rememberSaveable { mutableStateOf<Long?>(null) }

    fun attachCustomer(customer: Customer) {
        showCustomersSheet = false
        showCreateCustomer = false
        viewModel.attachCustomerToCurrentPayment(customer.id, customer.fullName)
    }

    // 🔴 Una por cada «Cobrar». `rememberSaveable`: sobrevive a cambiar de pestaña y a girar la
    // tablet (la pantalla se vuelve a componer y relanza el efecto de abajo), y nace nueva cuando
    // el cobro se cierra y se vuelve a abrir. Sin esto, volver a la pestaña tras cobrar arrancaba
    // un cobro de $0.00 con el carrito ya vacío (D3, 29-sep) — y el reparto de un cobro dividido
    // se perdía, porque quien llama lo guarda en un `remember` que no sobrevive al cambio.
    val aperturaGuardada = rememberSaveable { java.util.UUID.randomUUID().toString() }
    val aperturaDelCobro = apertura ?: aperturaGuardada
    var montoParaBillete by remember(aperturaDelCobro, preparacion, state) { mutableStateOf<Int?>(null) }
    var montoParaTerminal by remember(aperturaDelCobro, preparacion, state, sinRedEnElCobro) { mutableStateOf<Int?>(null) }
    var idDelPagoAbierto by remember(aperturaDelCobro, state) { mutableStateOf<String?>(null) }
    val alcanceDelCancelar = rememberCoroutineScope()
    fun toqueDelCobroVigente(): Boolean =
        alcanceDelCancelar.isActive && viewModel.esElCobroEnCurso(aperturaDelCobro)

    fun toqueDeLaFaseVigente(fase: PaymentFlowState): Boolean =
        !habilitarPagoMixtoDeMesa || toqueDelCobroVigente() && viewModel.state.value === fase

    // hz:3642d917:D1 (Codex r1 #1): fase y preparación por contenido. Compose descarta un valor IGUAL al que ya tiene, así que
    // tras releer la mesa la pantalla puede conservar una copia igual a la del ViewModel; exigir la misma copia callaba el toque.
    fun puedeEditarPreparacion(fase: PaymentFlowState): Boolean =
        fase is PaymentFlowState.SelectingPaymentMethod && fase.ultimoPago == null &&
            preparacion != null && viewModel.preparacionDeMesa.value == preparacion &&
            toqueDelCobroVigente() && viewModel.state.value == fase

    fun imprimirComprobanteDelCobro(paymentId: String) {
        if (toqueDelCobroVigente()) viewModel.imprimirComprobanteDeTarjeta(paymentId)
    }

    fun pagoMixtoVisible(fase: PaymentFlowState, montoRecibido: Int? = null): PagoMixtoVisible? {
        val cuenta = cuentaMixta ?: return null
        // Fase 2 (hz:ca384958:D3): el premio combo se cobra en un solo pago: sin la vista de pago mixto.
        if (viewModel.unSoloPagoPorCombo()) return null
        val ultimoPago = when (fase) {
            is PaymentFlowState.SelectingPaymentMethod -> fase.ultimoPago
            is PaymentFlowState.Processing -> fase.ultimoPagoDeMesa
            is PaymentFlowState.SentToTerminal -> fase.ultimoPagoDeMesa
            is PaymentFlowState.LeyendoLaCuenta -> fase.ultimoPagoDeMesa.takeIf { fase.esperaReciboDeMesa }
            else -> null
        }
        val registrando = ultimoPago != null && fase !is PaymentFlowState.SelectingPaymentMethod
        val selectorSinRed = fase is PaymentFlowState.SelectingPaymentMethod && sinRedEnElCobro &&
            cuenta.admitePagoMixto && cuenta.permiteCobrar && cuenta.faltaCents > 0
        val necesitaVistaMixta = (pagoMixtoDisponible && !sinRedEnElCobro) || selectorSinRed ||
            montoRecibido != null || ultimoPago != null
        if (!registrando && (!necesitaVistaMixta || viewModel.maquina?.activa == true)) return null
        val deLaMesa = cartState.items.singleOrNull()?.name?.removePrefix("Cuenta ")
        fun elegirTarjeta(monto: Int) {
            if (preparacion != null) {
                if (puedeEditarPreparacion(fase)) {
                    montoParaTerminal = monto
                    viewModel.probeTerminalAvailability()
                }
            } else if (toqueDeLaFaseVigente(fase)) {
                viewModel.selectPaymentMethod(PaymentMethod.CARD, monto)
            }
        }
        fun elegirOtro(monto: Int, metodo: com.avoqado.pos.payment.domain.ManualPaymentChoice) {
            if (preparacion != null) {
                if (puedeEditarPreparacion(fase)) viewModel.prepararPagoDeMesa(monto, FormaPreparadaDeMesa.Otro(metodo))
            } else if (toqueDeLaFaseVigente(fase)) {
                viewModel.confirmManualChoice(metodo, monto)
            }
        }
        return PagoMixtoVisible(
            cuenta = cuenta,
            apertura = aperturaDelCobro,
            titulo = deLaMesa?.let { "$it · Cuenta" } ?: "Cuenta",
            montoRecibido = montoParaBillete?.let { viewModel.efectivoParaPrepararDeMesa(it).first } ?: montoRecibido,
            recepcionMixtaEsUltima = montoRecibido != null && viewModel.recepcionMixtaEsUltima(),
            recibidoInicialCents = viewModel.recibidoInicialMixtoCents,
            comprobantes = comprobantesMixtos.mapValues { it.value.ultimos4 },
            onImprimirComprobante = ::imprimirComprobanteDelCobro,
            onTarjeta = ::elegirTarjeta,
            onEfectivo = { monto, tecleado ->
                if (preparacion != null) {
                    if (puedeEditarPreparacion(fase)) montoParaBillete = monto
                } else if (toqueDeLaFaseVigente(fase)) {
                    viewModel.elegirEfectivoMixto(monto, tecleado)
                }
            },
            onOtros = { choice, monto -> elegirOtro(monto, choice) },
            onCerrarRecepcion = {
                if (montoParaBillete != null) montoParaBillete = null
                else if (toqueDeLaFaseVigente(fase)) viewModel.cerrarRecepcionMixta()
            },
            imprimiendo = imprimiendoMixto,
            mensajeDeImpresion = mensajeDeImpresionMixta,
            mesero = viewModel.meseroDelCobro,
            ultimoPago = ultimoPago,
            registrando = registrando,
            terminalDelUltimoPagoDisponible = ultimoPago?.let { viewModel.terminalDelUltimoPagoDisponible(it, terminals) } != false,
            onFinalizar = { if (toqueDeLaFaseVigente(fase)) viewModel.finalizarUltimoPago(it) },
            onCambiarUltimo = { if (toqueDeLaFaseVigente(fase)) viewModel.cambiarUltimoPago(it) },
            onEfectivoExacto = { monto ->
                if (preparacion != null) {
                    if (puedeEditarPreparacion(fase)) viewModel.prepararPagoDeMesa(monto, FormaPreparadaDeMesa.Efectivo())
                } else if (toqueDeLaFaseVigente(fase)) {
                    viewModel.elegirEfectivoExactoMixto(monto)
                }
            },
            preparacion = preparacion,
            onPrepararEfectivo = { monto, recibido ->
                if (puedeEditarPreparacion(fase)) viewModel.prepararPagoDeMesa(monto, FormaPreparadaDeMesa.Efectivo(recibido))
            },
            onPrepararTarjeta = ::elegirTarjeta,
            onPrepararOtro = ::elegirOtro,
            onModificarPreparado = { numero, monto ->
                if (puedeEditarPreparacion(fase)) viewModel.modificarPagoDeMesa(numero, monto)
            },
            onQuitarPreparado = { numero -> if (puedeEditarPreparacion(fase)) viewModel.quitarPagoDeMesa(numero) },
            onRegistrarPreparados = { foto ->
                if (foto == preparacion && puedeEditarPreparacion(fase)) viewModel.registrarPreparadosDeMesa(foto)
            },
            onRegistrarAbono = { foto, numero ->
                if (foto == preparacion && puedeEditarPreparacion(fase)) viewModel.registrarPreparadosDeMesa(foto, numero)
            },
            onConfirmarPagosDeOtros = { vistos -> if (puedeEditarPreparacion(fase)) viewModel.confirmarPagosDeOtros(vistos) },
            efectivoParaPreparar = { monto -> viewModel.efectivoParaPrepararDeMesa(monto).first },
            efectivoDeLaUltimaFila = { viewModel.efectivoDeLaUltimaFilaDeMesa() },
            efectivoAlEditarFila = { numero, monto -> viewModel.efectivoAlEditarFilaDeMesa(numero, monto) },
            edicionValida = { numero, monto -> viewModel.edicionDeMesaValida(numero, monto) },
            abiertaSinRed = viewModel.cobroDeMesaSinRed(),
            onVerRegistrado = { id ->
                if (puedeEditarPreparacion(fase) && cuenta.pagos.any { it.paymentId == id }) idDelPagoAbierto = id
            },
        )
    }

    @Composable
    fun RegistroDelUltimoPago(fase: PaymentFlowState, registro: PagoMixtoVisible) {
        val lectura = fase as? PaymentFlowState.LeyendoLaCuenta
        val saldoPorConfirmar = lectura?.paso == PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR
        val enWindows = LocalEsEscritorio.current
        PaymentMethodSelectionScreen(
            paymentContext = if (lectura?.esperaReciboDeMesa == true) paymentContext.copy(tipCents = 0) else paymentContext,
            onMethodSelected = {},
            onCancel = {},
            metodosHabilitados = false,
            sinRed = sinRedEnElCobro,
            pagoMixto = registro,
            saldoPorConfirmar = saldoPorConfirmar,
            avisosDeMesa = avisoDelCambio,
            textoDelRegistro = when {
                fase is PaymentFlowState.SentToTerminal -> "Esperando respuesta de la terminal"
                saldoPorConfirmar -> "Falta confirmar el saldo de la mesa"
                lectura != null -> "Confirmando el saldo de la cuenta…"
                else -> null
            },
            accionDelRegistro = {
                if (fase is PaymentFlowState.SentToTerminal) {
                    TextButton(
                        onClick = {
                            if (toqueDeLaFaseVigente(fase)) viewModel.cancelarUltimoEnTerminal(fase)
                        },
                        modifier = if (enWindows) Modifier.onPreviewKeyEvent {
                            it.key == Key.Enter || it.key == Key.NumPadEnter
                        } else Modifier,
                    ) {
                        Text("Cancelar", color = MaterialTheme.colorScheme.error)
                    }
                } else if (saldoPorConfirmar) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { if (toqueDeLaFaseVigente(fase)) viewModel.salirDeLaLecturaMixta() }) {
                            Text("Regresar a Mesas")
                        }
                        PrimaryButton(
                            text = "Volver a consultar",
                            onClick = { if (toqueDeLaFaseVigente(fase)) viewModel.retry() },
                        )
                    }
                }
            },
        )
    }
    var aperturaIniciada by remember(aperturaDelCobro) { mutableStateOf(false) }
    val cancelarEstaApertura = {
        viewModel.cerrarEntradaDePagoMixto(aperturaDelCobro)
        onCancel()
    }

    // 🔴 D2 v7: «Cancelar» (la X, Esc) es la decisión de la cajera sobre esta venta. Primero se borran —y se espera— sus
    // apartados de efectivo (p. ej. el del 409 de precio); si no se pudo, el aviso lo dice y la pantalla no se cierra. Sin
    // apartados sale en el mismo toque, como siempre.
    // hz:afea9bc6:D5: con la venta ya creada y sin cobrar, la cancela y espera a que conste, como «Cancelar» tras un error.
    val cancelarElCobro: () -> Unit = {
        if (viewModel.ventaCreadaSinCobrar()) viewModel.cancelarVenta()
        else alcanceDelCancelar.launch(start = CoroutineStart.UNDISPATCHED) {
            if (viewModel.descartarApartadosDeEstaVenta()) salirSinCobrar()
        }
    }

    // Task 16 (hz:de3ca3e4:D1): la puerta de la caja del aparato, ANTES de empezar el cobro (antes de crear orden o pago). Si la caja
    // está cerrada, se pinta «Abrir caja «X»» o el aviso y el cobro no empieza; al abrir, `cajaAbiertaDesdeElCobro` sube y este
    // arranque vuelve a correr con el mismo carrito (la venta sigue sola con el mismo importe).
    val puertaDeLaCaja by viewModel.puertaDeLaCajaEnPantalla.collectAsState()
    val cajaAbiertaDesdeElCobro by viewModel.cajaAbiertaDesdeElCobro.collectAsState()
    LaunchedEffect(aperturaDelCobro, cartState, splitConfig, preselectedCustomerId, preselectedCustomerName, resumeOrderId, cuentaDeTarjetas, cajaAbiertaDesdeElCobro) {
        if (viewModel.esElCobroEnCurso(aperturaDelCobro)) { aperturaIniciada = true; viewModel.volverALaVista(); return@LaunchedEffect }
        if (!viewModel.pasaLaPuertaDeLaCaja(aperturaDelCobro)) return@LaunchedEffect
        // 🔴 DINERO (hz:f240839f:D18): sin su mesa, este cobro entraría como venta suelta y la cuenta seguiría debiendo. «Mesas» dice por qué.
        val mesa = if (cobroDesdeMesa) viewModel.mesaPorCobrar() ?: run { onCancel(); return@LaunchedEffect } else null
        viewModel.setSplitConfig(
            type = splitConfig.type.toApiSplitType(),
            selectedItemIds = splitConfig.selectedItemIds,
            numberOfParts = splitConfig.numberOfParts,
            customAmountCents = splitConfig.customAmountCents,
        )
        viewModel.startPaymentFlow(
            cart = cartState,
            customerId = preselectedCustomerId,
            customerName = preselectedCustomerName,
            resumeOrderId = resumeOrderId,
            apertura = aperturaDelCobro,
            cuentaDeTarjetas = cuentaDeTarjetas,
            onCreacionIncierta = onCreacionIncierta,
            onIntentoConTarjeta = onIntentoConTarjeta,
            onCreacionResuelta = onCreacionResuelta,
            origen = origen,
            textoSiLaCuentaSeCancelo = textoSiLaCuentaSeCancelo,
            cobroDeLaBandeja = cobroDeLaBandeja,
            antesDeRecibirEfectivo = antesDeRecibirEfectivo,
            alNoPasarLaPuerta = alNoPasarLaPuerta,
            dineroConocido = dineroConocido,
            saldoLeidoDeLaCuenta = saldoLeidoDeLaCuenta,
            cuentaNacidaDeSaldo = cuentaNacidaDeSaldo,
            soloConConexion = soloConConexion,
            habilitarPagoMixtoDeMesa = habilitarPagoMixtoDeMesa,
            continuacionDePagoMixto = continuacionDePagoMixto,
            prepararMediosDeMesa = habilitarPagoMixtoDeMesa,
            mesa = mesa,
        )
        aperturaIniciada = true
    }

    if (!aperturaIniciada) {
        com.avoqado.pos.cashdrawer.presentation.PuertaDeLaCajaUi(
            estado = puertaDeLaCaja,
            onAbrir = viewModel::abrirCajaDesdeElCobro,
            // Cerrar sin abrir: el cobro no empezó (sin orden ni pago); se sale y el carrito queda como estaba.
            onCerrar = { viewModel.cerrarPuertaDeLaCaja(); onCancel() },
        )
        return
    }
    if (!resultadoDeSaldoVigente(viewModel.cuentaDelResultadoDeSaldo, cuentasDeSaldoCerradas)) {
        LaunchedEffect(Unit) { cancelarEstaApertura() }
        return
    }

    LaunchedEffect(state, pruebaPreseleccionada) {
        if (state is PaymentFlowState.SelectingPaymentMethod) {
            val desde = viewModel.toqueActual // D7 v18: si la cajera toca otra forma durante el refresco, la preselección no se abre
            viewModel.actualizarFilaDeSaldo(refrescar = true)
            if (!preseleccionConsumida && pruebaPreseleccionada != null) {
                preseleccionConsumida = true
                viewModel.abrirSaldoDesdeConsultar(pruebaPreseleccionada, desde) {
                    viewModel.descartarAvisoAlIdentificar()
                    hojaDelSaldo = HojaDeSaldo(it)
                }
            }
        }
    }
    LaunchedEffect(resultadoDeSaldo, ocupadoDeSaldo, hojaVigente, muestraSaldo) {
        reintentoDisponible = hojaVigente && viewModel.puedeReintentarSaldo()
        val espera = (resultadoDeSaldo as? DesenlaceDeCobro.Reintentable)?.retryAfterSeg
        if (espera != null && !reintentoDisponible) {
            kotlinx.coroutines.delay(espera.coerceAtLeast(0).toLong() * 1000)
            reintentoDisponible = hojaVigente && viewModel.puedeReintentarSaldo()
        }
        if (!hojaVigente && hojaDelSaldo === hojaMostrada && hojaMostrada != null) {
            hojaDelSaldo = null
            when (resultadoDeSaldo) {
                // Con la salida ya decidida, la sale `debeSalir` (abajo): un solo `onCancel`.
                is DesenlaceDeCobro.Incierto, is DesenlaceDeCobro.Reintentable -> if (!debeSalir) cancelarEstaApertura()
                else -> Unit
            }
        }
    }
    if (muestraSaldo && !hojaVigente && resultadoDeSaldo !is DesenlaceDeCobro.Cobrado) return
    if (hojaMostrada != null && hojaVigente) {
        val tarjeta = hojaMostrada.tarjeta
        val sigueLaHoja: (() -> Boolean)? = if (habilitarPagoMixtoDeMesa) {
            { hojaDelSaldo === hojaMostrada }
        } else null
        if (tarjeta == null) {
            viewModel.venueParaSaldo?.let { venue ->
                IdentificarTarjetaSheet(venue, viewModel.ajustesDelSaldo(),
                    onIdentificada = {
                        if (sigueLaHoja?.invoke() != false) {
                            viewModel.descartarAvisoAlIdentificar()
                            hojaDelSaldo = hojaMostrada.alIdentificar(it)
                        }
                    },
                    onCerrar = { if (sigueLaHoja?.invoke() != false) hojaDelSaldo = null },
                )
            }
        } else MontoConSaldoSheet(tarjeta, viewModel.montoParaSaldo(tarjeta), ocupadoDeSaldo, resultadoDeSaldo,
            reintentoDisponible, conectado = conexionDelSaldo, servidor = servidorDelSaldo,
            soloClicEnWindows = hojaMostrada.desdeMesa,
            onPagar = { monto ->
                scopeDeSaldo.launch(start = inicioDelToqueDeSaldo) { viewModel.cobrarConSaldo(tarjeta, monto, sigueLaHoja) }
            },
            onReintentar = { scopeDeSaldo.launch { viewModel.reintentarSaldo() } },
            onCerrar = {
                // La X vence el toque de esta hoja mientras se revisa la máquina. Con saldo en vuelo se conserva la hoja.
                if (sigueLaHoja?.invoke() != false && (!habilitarPagoMixtoDeMesa || !viewModel.procesandoSaldo.value)) {
                    hojaDelSaldo = null
                    if (resultadoDeSaldo is DesenlaceDeCobro.Incierto || resultadoDeSaldo is DesenlaceDeCobro.Reintentable) cancelarEstaApertura()
                    else viewModel.cuentaParaContinuarConSaldo?.let { onCuentaConSaldo?.invoke(it) }
                }
            })
        return
    }

    Box(
        modifier = androidx.compose.ui.Modifier
            .fillMaxSize()
            .tabEntraAqui()
            .background(MaterialTheme.colorScheme.surface)
            // Los toques no pasan a la mesa de abajo. Antes era un `clickable` vacío: juntaba TODA la pantalla en un solo
            // «botón» para TalkBack (y las pruebas no veían sus partes). Este bloqueo no toca la accesibilidad.
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        // Ajustes › Sonidos: el tono del aviso rojo de la terminal. Aquí (pasadas las hojas que tapan el cobro) y no dentro del
        // aviso, para que acomodar la pantalla no lo repita (Codex código r1 #2).
        TonoDeNoCobro(claveDelTonoDelCobro(state), tonoSonado)
        val abonoAbierto = idDelPagoAbierto?.let { id -> cuentaMixta?.pagos?.firstOrNull { it.paymentId == id } }
        val montoDeTarjeta = montoParaTerminal
        if (abonoAbierto != null && puedeEditarPreparacion(state)) {
            DetalleDelPagoDeMesa(abonoAbierto, onVolver = {
                idDelPagoAbierto = null
                if (puedeEditarPreparacion(state)) viewModel.refrescarPreparacionDeMesa()
            })
        } else if (montoDeTarjeta != null && puedeEditarPreparacion(state)) {
            val disponibilidad by viewModel.terminalAvailability.collectAsState()
            val volver = { montoParaTerminal = null }
            BarreraDeAtajos()
            BackHandler(onBack = volver)
            TerminalSelectionScreen(
                terminals = terminals,
                onTerminalSelected = { id ->
                    val terminal = viewModel.onlineTerminals.value.firstOrNull { it.terminalId == id && it.isOnline }
                    if (montoParaTerminal == montoDeTarjeta && terminal != null && puedeEditarPreparacion(state)) {
                        montoParaTerminal = null
                        viewModel.prepararPagoDeMesa(montoDeTarjeta, FormaPreparadaDeMesa.Tarjeta(id, terminal.name))
                    }
                },
                onCancel = volver,
                avisoDeOtroCobro = avisoDeOtroCobro,
                onRevisarAviso = { montoParaTerminal = null; viewModel.revisarCobroDeOtraVenta(it) },
                onEntendidoAviso = viewModel::descartarAvisoDeOtroCobro,
                segundoAviso = segundoAviso,
                sinLista = when (disponibilidad) {
                    PaymentFlowViewModel.TerminalAvailability.NONE -> "Sin terminal conectada"
                    PaymentFlowViewModel.TerminalAvailability.ERROR -> "No se pudo consultar la lista de terminales"
                    else -> null
                },
                onReintentar = { viewModel.probeTerminalAvailability(background = false) },
                alFaltarTerminal = viewModel::esperarQueVuelvaUnaTerminal
                    .takeIf { disponibilidad == PaymentFlowViewModel.TerminalAvailability.NONE },
            )
        } else when (val currentState = state) {
            is PaymentFlowState.Loading -> {
                PaymentLoadingView()
            }
            is PaymentFlowState.LeyendoLaCuenta -> {
                fun lecturaVigente(): Boolean =
                    toqueDelCobroVigente() && viewModel.state.value === currentState

                val paso = currentState.paso
                if (paso == PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR && onSiguienteParte != null) {
                    LaunchedEffect(aperturaDelCobro, paso) {
                        viewModel.consumeCompletion()?.let { completion ->
                            onPaymentCommitted(completion)
                            onSiguienteParte(completion)
                        }
                    }
                }
                val registro = pagoMixtoVisible(currentState)?.takeIf { it.registrando }
                if (registro != null) {
                    RegistroDelUltimoPago(currentState, registro)
                } else {
                    val comprobantesDeLaLectura = comprobantesMixtos.keys.mapNotNull(viewModel::comprobanteDuranteLectura)
                    LecturaDeCuentaDeMesa(
                        lectura = currentState,
                        onRetry = { if (lecturaVigente()) viewModel.retry() },
                        onClose = { if (lecturaVigente()) viewModel.salirDeLaLecturaMixta() },
                        comprobantes = comprobantesDeLaLectura,
                        onImprimir = { paymentId ->
                            if (lecturaVigente()) viewModel.imprimirComprobanteDeTarjeta(paymentId)
                        },
                        impresionHabilitada = !sinRedEnElCobro && !imprimiendoMixto,
                        mensajeDeImpresion = mensajeDeImpresionMixta,
                        avisoDeCambio = avisoDelCambio,
                    )
                }
            }
            is PaymentFlowState.CollectingTip -> {
                // 🔴 Con pantalla de cliente la propina la elige ÉL. Y se muestra SOLA — dejar el método de
                // pago debajo hacía que la espera se encimara sobre el desglose
                // (ilegible) y además invitaba al cajero a saltarse el paso.
                if (customerDisplayActive) {
                    WaitingForCustomerScreen(
                        title = "El cliente está eligiendo propina",
                        subtitle = "Pídele que use la pantalla frente a él" +
                            if (cobroDesdeMesa) "\n${porcentajesSobre(viewModel.currentTipPercentageBaseCents())}" else "",
                        skipLabel = "Continuar sin propina",
                        onSkip = { viewModel.submitTip(0) },
                        onCancel = cancelarElCobro,
                    )
                } else {
                    // Sin pantalla de cliente: método de pago con la hoja de
                    // propina encima, como siempre.
                    PaymentMethodSelectionScreen(
                        onHojaAbierta = viewModel::toqueDeLaCajera,
                        metodosHabilitados = metodosHabilitados && !enDudaSinMaquina && !pagoMixtoDisponible,
                        motivoDeshabilitado = if (enDudaSinMaquina) com.avoqado.pos.maquina.TEXTO_VENTA_EN_DUDA
                        else if (!metodosHabilitados) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CUENTA_SIN_RED else null,
                        paymentContext = paymentContext.copy(totalCents = currentState.amount),
                        // Redondeo de efectivo: el VM decide el efectivo y su línea gris; la pantalla sólo los enseña.
                        efectivoCents = viewModel.efectivoACobrar(currentState.amount).first,
                        lineaDeRedondeo = viewModel.lineaDeRedondeo(currentState.amount),
                        onMethodSelected = { viewModel.selectPaymentMethod(it) },
                        onCashPresetSelected = { viewModel.confirmCashPreset(it) },
                        onCashCustomSelected = { viewModel.confirmCashCustom(it) },
                        onManualMethodSelected = { viewModel.confirmManualChoice(it) },
                        tenderTypes = tenderTypes,
                        onCancel = cancelarElCobro,
                        terminalsUnavailable = terminalesNoConectadas,
                        // D15: una venta rápida en $0 también es sólo efectivo, con su razón.
                        saldoSinActualizar = !origen.permiteTarjeta || viewModel.ventaRapidaEnCero() || viewModel.cobroDeMesaSinRed(),
                        textoSoloEfectivo = textoSoloEfectivoDe(origen, viewModel.ventaRapidaEnCero(), viewModel.cobroDeMesaSinRed()),
                        soloEfectivoSinRed = viewModel.cobroDeMesaSinRed(),
                        motivoSinTarjeta = viewModel.motivoSinTarjeta().takeUnless { terminalesNoConectadas },
                        sinRed = sinRedEnElCobro,
                        // Toque explícito del cajero: si el server dice que no, tiene que verse.
                        onRetryTerminals = { viewModel.probeTerminalAvailability(background = false) },
                        alFaltarTerminal = viewModel::esperarQueVuelvaUnaTerminal,
                        maquina = vistaDeLaMaquina,
                        onCobrarConMaquina = viewModel::cobrarConMaquina,
                        onImprimirTicketsDeLaMaquina = { viewModel.maquina?.imprimirTicketsPendientes() },
                        pagoMixto = pagoMixtoVisible(currentState),
                        cobroDeMesa = viewModel.cobroDeMesa,
                    )
                    TipSelectionSheet(
                        amountCents = currentState.amount,
                        tipBaseCents = viewModel.currentTipPercentageBaseCents(),
                        tipSuggestions = viewModel.settings.tipSuggestions,
                        onTipSelected = { viewModel.submitTip(it) },
                        onSkip = { viewModel.submitTip(0) },
                        onDismiss = viewModel::cerrarPropina,
                        diceLaBase = cobroDesdeMesa,
                    )
                }
            }
            is PaymentFlowState.SelectingPaymentMethod, is PaymentFlowState.CollectingCashAmount -> {
                val eligiendo = currentState as? PaymentFlowState.SelectingPaymentMethod
                val rechazo = eligiendo?.rechazoDefinitivoUltimoPago
                val recibiendo = currentState as? PaymentFlowState.CollectingCashAmount
                val pagoMixto = pagoMixtoVisible(currentState, recibiendo?.total?.takeIf { viewModel.recepcionMixtaPreparada() }
                    ?.let { viewModel.efectivoACobrar(it).first })
                val totalDelSelector = if (recibiendo == null) {
                    (currentState as PaymentFlowState.SelectingPaymentMethod).amount
                } else (pagoMixto?.cuenta?.faltaCents ?: recibiendo.total) + paymentContext.tipCents
                val saldoDelSelector = pagoMixto?.porPagarCon(paymentContext.tipCents) ?: totalDelSelector
                val caja = viewModel.maquina
                if (recibiendo != null && pagoMixto?.montoRecibido == null) {
                    CashPaymentScreen(
                        totalCents = viewModel.efectivoACobrar(recibiendo.total).first,
                        onCashReceived = { if (toqueDeLaFaseVigente(currentState)) viewModel.processCashPayment(it) },
                        onCancel = { if (toqueDeLaFaseVigente(currentState)) cancelarElCobro() },
                    )
                } else if (caja != null && vistaDeLaMaquina != null &&
                    (vistaDeLaMaquina.cobro != null || vistaDeLaMaquina.resuelto != null || vistaDeLaMaquina.incidencia != null)
                ) {
                    // C5: el cobro de ESTA venta en la máquina (o lo que decidió el gerente en el panel).
                    com.avoqado.pos.maquina.ui.PantallaDeLaMaquina(vista = vistaDeLaMaquina, caja = caja, onSalir = cancelarElCobro)
                } else PaymentMethodSelectionScreen(
                    onHojaAbierta = viewModel::toqueDeLaCajera,
                    metodosHabilitados = metodosHabilitados && !enDudaSinMaquina && avisoDePropina == null,
                    motivoDeshabilitado = if (enDudaSinMaquina) com.avoqado.pos.maquina.TEXTO_VENTA_EN_DUDA
                    else if (!metodosHabilitados) com.avoqado.pos.giftcards.domain.TextosDeTarjetas.CUENTA_SIN_RED else null,
                    paymentContext = paymentContext.copy(totalCents = totalDelSelector),
                    efectivoCents = viewModel.efectivoACobrar(saldoDelSelector).first,
                    lineaDeRedondeo = viewModel.lineaDeRedondeo(saldoDelSelector),
                    onMethodSelected = { if (pagoMixto?.preparacion == null && toqueDeLaFaseVigente(currentState)) viewModel.selectPaymentMethod(it) },
                    onCashPresetSelected = { if (pagoMixto?.preparacion == null && toqueDeLaFaseVigente(currentState)) viewModel.confirmCashPreset(it) },
                    onCashCustomSelected = { recibido ->
                        if (pagoMixto?.preparacion != null) {
                            val monto = montoParaBillete
                            if (monto != null && puedeEditarPreparacion(currentState)) {
                                montoParaBillete = null
                                viewModel.prepararPagoDeMesa(monto, FormaPreparadaDeMesa.Efectivo(recibido))
                            }
                        } else if (toqueDeLaFaseVigente(currentState)) {
                            viewModel.confirmCashCustom(recibido)
                        }
                    },
                    onManualMethodSelected = { if (pagoMixto?.preparacion == null && toqueDeLaFaseVigente(currentState)) viewModel.confirmManualChoice(it) },
                    tenderTypes = tenderTypes,
                    onCancel = { if (toqueDeLaFaseVigente(currentState)) cancelarElCobro() },
                    terminalsUnavailable = terminalesNoConectadas,
                    saldoSinActualizar = !origen.permiteTarjeta || viewModel.ventaRapidaEnCero() || viewModel.cobroDeMesaSinRed(),
                    textoSoloEfectivo = textoSoloEfectivoDe(origen, viewModel.ventaRapidaEnCero(), viewModel.cobroDeMesaSinRed()),
                    soloEfectivoSinRed = viewModel.cobroDeMesaSinRed(),
                    motivoSinTarjeta = viewModel.motivoSinTarjeta().takeUnless { terminalesNoConectadas },
                    sinRed = sinRedEnElCobro,
                    // Toque explícito del cajero: si el server dice que no, tiene que verse.
                    onRetryTerminals = { viewModel.probeTerminalAvailability(background = false) },
                    alFaltarTerminal = viewModel::esperarQueVuelvaUnaTerminal,
                    // D15: con $0 no hay nada que dividir.
                    // Fase 2 (hz:ca384958:D3): con un combo, en gris con su motivo (un solo pago).
                    motivoSinDividir = onSplitImporte?.let { viewModel.motivoSinDividir() },
                    onSplitImporte = onSplitImporte.takeUnless { viewModel.motivoSinDividir() != null || viewModel.ventaRapidaEnCero() ||
                        (pagoMixto != null && sinRedEnElCobro) || preparacion?.pagos?.isNotEmpty() == true ||
                        // Codex recibo r4: con un cambio por entregar a la vista, primero «Listo». El recibo de «Dividir cuenta» no
                        // enseña el aviso de la mesa y el cliente del abono podía irse sin su cambio.
                        cambiosDeMesa.isNotEmpty() }?.let { dividir ->
                        abrirDividir@{
                            if (viewModel.cambiosDeMesa.value.isNotEmpty()) return@abrirDividir
                            val saldoConfirmadoCents = if (habilitarPagoMixtoDeMesa) {
                                if (!toqueDeLaFaseVigente(currentState)) return@abrirDividir
                                if (viewModel.preparacionDeMesa.value?.pagos?.isNotEmpty() == true) return@abrirDividir
                                if (currentState !is PaymentFlowState.SelectingPaymentMethod || currentState.ultimoPago != null) return@abrirDividir
                                if (viewModel.aplazarCobroHastaLeerLaMesa()) return@abrirDividir
                                viewModel.estadoDeLaCuenta.value?.takeIf { it.admitePagoMixto }?.faltaCents
                            } else null
                            if (saldoConfirmadoCents == 0) return@abrirDividir
                            viewModel.cerrarEntradaDePagoMixto(aperturaDelCobro, anular = false)
                            // D7 v22 (r23 #2): los toques pendientes se anulan sólo si la salida de verdad ocurre.
                            if (dividir(saldoConfirmadoCents, paymentContext.tipCents)) viewModel.anularToquesPendientes()
                        }
                    },
                    // A1: el ViewModel decide (`conOrigen`): el cobro de siempre y un folio la ofrecen; plataforma y «Mi equipo», no.
                    conductaDeSaldo = viewModel.conductaDeSaldoDeLaMesa(filaDeSaldo, cuentaMixta),
                    onSaldoSelected = {
                        if (toqueDeLaFaseVigente(currentState)) {
                            scopeDeSaldo.launch(start = inicioDelToqueDeSaldo) {
                                if (viewModel.abrirHojaDeSaldo()) hojaDelSaldo = HojaDeSaldo(desdeMesa = cobroDesdeMesa)
                            }
                        }
                    },
                    maquina = vistaDeLaMaquina,
                    onCobrarConMaquina = viewModel::cobrarConMaquina,
                    onImprimirTicketsDeLaMaquina = { viewModel.maquina?.imprimirTicketsPendientes() },
                    onAbrirPropina = if (pagoMixto != null && recibiendo == null && pagoMixto.ultimoPago == null && !sinRedEnElCobro) {
                        { if (toqueDeLaFaseVigente(currentState)) viewModel.abrirPropinaDesdeElCobro() }
                    } else null,
                    pagoMixto = pagoMixto,
                    cobroDeMesa = viewModel.cobroDeMesa,
                    avisosDeMesa = {
                        if (eligiendo != null && rechazo != null) {
                            AvisoDeRechazoDelUltimoPago(rechazo) {
                                if (toqueDeLaFaseVigente(eligiendo)) viewModel.reconocerRechazoDefinitivoDelUltimoPago(eligiendo)
                            }
                        }
                        avisoDelCambio()
                    },
                    cambioPorEntregar = cambiosDeMesa.isNotEmpty(),
                )
            }
            is PaymentFlowState.Confirming -> {
                PaymentConfirmScreen(
                    subtotalCents = currentState.amount,
                    tipCents = currentState.tip,
                    totalCents = currentState.amount + currentState.tip,
                    rating = currentState.rating,
                    onConfirm = { viewModel.confirmPayment() },
                    onCancel = cancelarElCobro,
                )
            }
            is PaymentFlowState.SelectingTerminal -> {
                TerminalSelectionScreen(
                    terminals = terminals,
                    cuentaDeTarjetas = cuentaDeTarjetas || resultadoDeSaldo != null,
                    conectado = conexionDelSaldo,
                    servidor = servidorDelSaldo,
                    onTerminalSelected = { if (toqueDeLaFaseVigente(currentState)) viewModel.selectTerminalAndPay(it) },
                    // Tras un intento fallido esta pantalla vuelve con la ORDEN ya creada: salir
                    // sin más la dejaba abierta para siempre. Sin nada que cancelar, sale igual.
                    onCancel = { if (toqueDeLaFaseVigente(currentState)) viewModel.cancelarVenta() },
                    avisoDeOtroCobro = avisoDeOtroCobro,
                    onRevisarAviso = viewModel::revisarCobroDeOtraVenta.takeIf { viewModel.puedeRevisarOtroCobro() },
                    onEntendidoAviso = { viewModel.descartarAvisoDeOtroCobro(it) },
                    segundoAviso = segundoAviso,
                    avisoDeLoRevisado = avisoDeLoRevisado,
                    sinLista = currentState.sinLista,
                    onReintentar = { if (toqueDeLaFaseVigente(currentState)) viewModel.retry() },
                    alFaltarTerminal = viewModel::esperarQueVuelvaUnaTerminal.takeIf { currentState.sinLista == SIN_TERMINALES_CONECTADAS },
                )
            }
            is PaymentFlowState.Processing, is PaymentFlowState.SentToTerminal -> {
                val registrandoUltimo = when (currentState) {
                    is PaymentFlowState.Processing -> currentState.registrandoUltimoDeMesa
                    is PaymentFlowState.SentToTerminal -> currentState.ultimoPagoDeMesa != null
                    else -> false
                }
                val registro = pagoMixtoVisible(currentState)?.takeIf { it.registrando }
                if (registro != null) {
                    RegistroDelUltimoPago(currentState, registro)
                } else {
                    if (registrandoUltimo) BarreraDeAtajos()
                    PaymentProcessingView(
                        esperandoTerminal = currentState is PaymentFlowState.SentToTerminal,
                        title = "Cobrando…".takeIf { registrandoUltimo },
                        // La cancelación espera el desenlace. Nunca se ofrece mientras viaja el efectivo.
                        onCancel = when {
                            currentState is PaymentFlowState.SentToTerminal && registrandoUltimo ->
                                ({ if (toqueDeLaFaseVigente(currentState)) viewModel.cancelarUltimoEnTerminal(currentState) })
                            registrandoUltimo || (currentState as? PaymentFlowState.Processing)?.efectivoEnVuelo == true -> null
                            else -> ({ viewModel.cancelarVenta() })
                        },
                    )
                }
            }
            is PaymentFlowState.CancelandoCobro -> {
                CancelandoCobroView(onSalir = { viewModel.salirDejandoPendiente() })
            }
            is PaymentFlowState.CancelacionPendiente -> {
                // C2: el objetivo sale de la intención que se está cancelando (su cobro, su venue y el importe de su
                // contexto durable), nunca del carrito. Sin cobro (intención sólo de la orden) no se ofrece declarar.
                val objetivo = viewModel.objetivoDeLaDeclaracionDeCancelacion()
                CancelacionPendienteView(
                    accionesDeRedHabilitadas = accionesDeRedHabilitadas,
                    sinRed = currentState.sinRed,
                    terminalLibre = currentState.terminalLibre,
                    // «Volver a consultar» y «Salir» esperan a lo que esté en vuelo: la consulta del coordinador o la
                    // declaración. El botón de declarar sólo espera a la declaración (fix 1, I1).
                    isChecking = currentState.checking || currentState.declarando,
                    onVolverAConsultar = { viewModel.volverAConsultarCancelacion() },
                    onSalir = { viewModel.salirDejandoPendiente() },
                    onDeclararNoCobrado = { viewModel.declararDesdeCancelacion() }.takeIf { objetivo != null },
                    montoDelCobro = objetivo?.montoCentavos?.let { formatMoneyFromCents(it) },
                    avisoDeDeclaracion = currentState.avisoDeDeclaracion,
                    declarando = currentState.declarando,
                )
                pinDeGerente?.takeIf { it.origen == OrigenDeLaDeclaracion.CANCELACION_PENDIENTE }?.let { peticion ->
                    TecladoDelPinDeGerente(
                        peticion = peticion,
                        onEnviar = { pin -> viewModel.enviarPinDeGerente(pin) },
                        onCerrar = { viewModel.cerrarTecladoDelPin(peticion.id) },
                    )
                }
            }
            is PaymentFlowState.Success -> {
                // El dinero ya se comprometió. Consumir el carrito ahora mantiene la
                // pantalla de recibo abierta, pero hace imposible volver a cobrar la
                // misma venta si imprimir falla o el operador sale por otra ruta.
                LaunchedEffect(currentState) {
                    viewModel.consumeCompletion()?.let(onPaymentCommitted)
                }
                val splashKey = currentState.paymentId
                    ?: "${currentState.totalAmount}-${currentState.method}-${currentState.isQueued}"
                var splashDone by rememberSaveable(splashKey) { mutableStateOf(false) }

                val abonoConSaldo = viewModel.cobroParcialConSaldo?.takeIf { alSaltarReciboDeSaldo != null && !viewModel.cobroDeMesa }
                if (!splashDone) {
                    PaymentSuccessSplashScreen(onFinished = { splashDone = true })
                } else if (abonoConSaldo != null) {
                    // hz:a5bfa5e4:D6 (plan B): el abono no cierra la venta; sin recibo intermedio, se sigue con la cuenta.
                    // Codex r5 #2: si el cobro repetido deja la venta ya pagada, su aviso se ve AQUÍ: después no queda ventana que lo enseñe.
                    var avisoVisto by rememberSaveable(splashKey) { mutableStateOf(!pideAvisoAntesDeSalir(abonoConSaldo.orderPaymentStatus)) }
                    if (!avisoVisto) {
                        AvoqadoDialog(onDismiss = { avisoVisto = true }, title = com.avoqado.pos.giftcards.domain.TextosDeTarjetas.COBRO_RECUPERADO) {
                            Text(abonoConSaldo.avisoTrasElAbono())
                            TextButton(onClick = { avisoVisto = true }) { Text(com.avoqado.pos.giftcards.domain.TextosDeTarjetas.ENTENDIDO) }
                        }
                    } else {
                        LaunchedEffect(splashKey) {
                            viewModel.consumeCompletion()?.let(onPaymentCommitted)
                            alSaltarReciboDeSaldo?.invoke(abonoConSaldo)
                            onDone()
                            viewModel.quitarBotonesDelCliente() // «Falta por pagar» no se queda en la pantalla del cliente si nadie sigue cobrando.
                        }
                    }
                } else {
                    val whatsAppSending by viewModel.whatsAppSending.collectAsState()
                    val whatsAppResult by viewModel.whatsAppResult.collectAsState()
                    val emailSending by viewModel.emailSending.collectAsState()
                    val emailResult by viewModel.emailResult.collectAsState()
                    val printSending by viewModel.printSending.collectAsState()
                    val printResult by viewModel.printResult.collectAsState()
                    val canPrintOnTerminal by viewModel.canPrintOnTerminal.collectAsState()
                    val hayImpresoraDeRecibos by viewModel.hayImpresoraDeRecibos.collectAsState()
                    // D2: «Configurar impresora» abre «Impresoras y cajón» aquí mismo; al cerrarla se vuelve a revisar.
                    var mostrarImpresoras by remember { mutableStateOf(false) }
                    if (mostrarImpresoras) {
                        val configDelPanel = viewModel.printConfigRepository?.config?.collectAsState()?.value
                        com.avoqado.pos.printing.presentation.PrinterSettingsSheet(
                            printerService = viewModel.impresoras,
                            onDismiss = {
                                mostrarImpresoras = false
                                viewModel.revisarImpresoraDeRecibos()
                            },
                            printConfig = configDelPanel ?: com.avoqado.pos.printing.routing.PrintConfig(),
                        )
                    }
                    val sincronizacion by viewModel.sincronizacionDelCobro.collectAsState()
                    val pagoYaSincronizado by viewModel.pagoYaSincronizado.collectAsState()
                    val cierreDeLaMaquina by viewModel.cierreQueSeEnsena.collectAsState()
                    // Full-testing WARN 1: de un cobro de la máquina, el cambio sólo si la máquina lo respalda (nunca el de un cierre
                    // desmentido ni el que tecleó un gerente); sin él no hay línea de «Cambio».
                    val esDeLaMaquina = currentState.colaDelCobro is com.avoqado.pos.payment.data.model.ColaDelCobro.Maquina

                    val resultadoDeMesa = cuentaMixta?.takeIf { it.admitePagoMixto && it.cierre == null && it.faltaCents == 0 }
                    PaymentResultScreen(
                        accionesDeRedHabilitadas = accionesDeRedHabilitadas,
                        // Sin red el cobro va en cola y la tarjeta todavía no se activa: ahí no hay nada que entregar aún.
                        entregarTarjeta = cuentaDeTarjetas && !currentState.isQueued,
                        totalCents = resultadoDeMesa?.totalCents ?: currentState.totalAmount,
                        methodLabel = viewModel.manualMethodLabel,
                        saldoPagado = (resultadoDeSaldo as? DesenlaceDeCobro.Cobrado)?.cobro,
                        method = currentState.method,
                        changeCents = when {
                            esDeLaMaquina -> cierreDeLaMaquina?.cambioCents ?: 0
                            else -> currentState.changeAmount
                        },
                        avisoDeCambioDeMesa = avisoDelCambio.takeIf { resultadoDeMesa != null },
                        cambiosDelAviso = if (resultadoDeMesa != null) cambiosDeMesa else emptyList(),
                        lineaDeRedondeo = if (resultadoDeMesa == null) {
                            com.avoqado.pos.payment.domain.lineaDeVentaYRedondeo(currentState.saleCents, currentState.roundingCents)
                        } else null,
                        isQueued = currentState.isQueued,
                        sincronizacion = sincronizacion,
                        avisoDeLaMaquina = cierreDeLaMaquina?.deuda,
                        paymentId = currentState.paymentId,
                        canSendReceipt = !currentState.paymentId.isNullOrBlank() || !currentState.receiptAccessKey.isNullOrBlank() ||
                            !pagoYaSincronizado.isNullOrBlank(),
                        isSendingWhatsApp = whatsAppSending,
                        whatsAppResultMessage = whatsAppResult,
                        onSendWhatsApp = { phone -> viewModel.sendReceiptWhatsApp(phone) },
                        onClearWhatsAppResult = { viewModel.clearWhatsAppResult() },
                        isSendingEmail = emailSending,
                        emailResultMessage = emailResult,
                        onSendEmail = { email -> viewModel.sendReceiptEmail(email) },
                        contactoOcultoDelCliente = {
                            val clienteDeLaVenta by viewModel.clienteDeLaVenta.collectAsState()
                            com.avoqado.pos.customers.presentation.contactoOcultoDelCliente(
                                customersViewModel, clienteDeLaVenta, attachedCustomerName,
                            )
                        },
                        onSendWhatsAppAlCliente = viewModel::sendReceiptWhatsAppAlCliente,
                        onSendEmailAlCliente = viewModel::sendReceiptEmailAlCliente,
                        onClearEmailResult = { viewModel.clearEmailResult() },
                        isPrintingReceipt = printSending,
                        printResultMessage = printResult,
                        onPrintReceipt = { viewModel.reprintReceipt() },
                        canPrintOnTerminal = canPrintOnTerminal && resultadoDeMesa == null,
                        cuentaMixta = resultadoDeMesa,
                        comprobantes = comprobantesMixtos.mapValues { it.value.ultimos4 },
                        onImprimirComprobante = ::imprimirComprobanteDelCobro,
                        onPrintOnTerminalReceipt = { viewModel.printReceiptOnTerminal() },
                        onClearPrintResult = { viewModel.clearPrintResult() },
                        hayImpresoraDeRecibos = hayImpresoraDeRecibos,
                        onConfigurarImpresora = { mostrarImpresoras = true },
                        onRevisarImpresora = { viewModel.revisarImpresoraDeRecibos() },
                        customerName = if (customerAttachSending) "Agregando..." else attachedCustomerName,
                        customerResultMessage = customerAttachResult,
                        onClearCustomerResult = { viewModel.clearCustomerAttachResult() },
                        onAddCustomer = {
                            viewModel.clearCustomerAttachResult()
                            showCustomersSheet = true
                        },
                        renglonDelSello = renglonDelSello,
                        // La copia de los ajustes tomada al empezar el cobro: un refresco a media venta no la mueve.
                        offerReceipt = viewModel.settings.showReceiptScreen,
                        onDone = {
                            // También cerrar la carrera de un toque inmediato contra el
                            // LaunchedEffect: exactamente uno de los dos consume el pago.
                            viewModel.consumeCompletion()?.let(onPaymentCommitted)
                            onDone()
                        },
                    )

                    // 🔴 El cajero pidió CANCELAR y la terminal había cobrado igual: la venta
                    // queda pagada. Ámbar y con acuse, no palomita verde — no es una celebración,
                    // es dinero cobrado sobre una venta que él creía cancelada.
                    var cobroTrasCancelarVisto by rememberSaveable(splashKey) { mutableStateOf(false) }
                    if (!cobroTrasCancelarVisto && currentState.cobroTrasCancelar) {
                        AvoqadoWarningToast(
                            message = com.avoqado.pos.payment.domain.CancelacionDeCobro.SE_COBRO_AL_FINAL,
                            onDismiss = { cobroTrasCancelarVisto = true },
                        )
                    }

                    // Aviso de inventario post-cobro (Square-parity, mockup ②): el cobro
                    // YA quedó registrado; el server avisa que el stock quedó en negativo
                    // o no se pudo descontar. Ámbar, nunca bloquea ni sugiere reintentar.
                    var inventoryWarningShown by rememberSaveable(splashKey) { mutableStateOf(false) }
                    val cobroTrasCancelarAtendido = !currentState.cobroTrasCancelar || cobroTrasCancelarVisto
                    // D7 (27-oct): una parte con tarjeta de una venta partida cuyo saldo no se pudo confirmar con Avoqado. El
                    // cobro SÍ quedó: ámbar, manda a revisar la venta, nunca a cobrar otra vez. Va antes que el de inventario.
                    var avisoDeSaldoVisto by rememberSaveable(splashKey) { mutableStateOf(false) }
                    if (!avisoDeSaldoVisto && cobroTrasCancelarAtendido) {
                        currentState.avisoDeSaldo?.let { aviso ->
                            AvoqadoWarningToast(
                                message = "Revisa el saldo de la venta",
                                subtitle = aviso,
                                // Dinero: se queda hasta que el cajero lo cierre (no se va solo a los 2.6 s).
                                durationMs = Long.MAX_VALUE,
                                onDismiss = { avisoDeSaldoVisto = true },
                            )
                        }
                    }
                    if (!inventoryWarningShown && cobroTrasCancelarAtendido && (currentState.avisoDeSaldo == null || avisoDeSaldoVisto)) {
                        currentState.inventoryWarningMessage?.let { aviso ->
                            AvoqadoWarningToast(
                                message = "Revisa tu inventario",
                                subtitle = aviso,
                                onDismiss = { inventoryWarningShown = true },
                            )
                        }
                    }

                    // Aviso del CLIENTE de la venta: el server no pudo vincularlo (no existe
                    // en este negocio, la venta ya tenía otro, o no se pudo verificar). El
                    // cobro SÍ quedó registrado: ámbar, nunca rojo, y jamás "reintentar" —
                    // se reasigna con "Agregar cliente" de esta misma pantalla.
                    //
                    // Va después del de inventario a propósito: si por algún camino
                    // coincidieran, el de dinero/stock se ve primero.
                    var customerWarningShown by rememberSaveable(splashKey) { mutableStateOf(false) }
                    val inventarioYaAtendido = currentState.inventoryWarningMessage == null || inventoryWarningShown
                    if (!customerWarningShown && inventarioYaAtendido) {
                        currentState.customerLinkWarning?.let { aviso ->
                            AvoqadoWarningToast(
                                message = "Revisa el cliente",
                                subtitle = aviso,
                                onDismiss = { customerWarningShown = true },
                            )
                        }
                    }
                }
            }
            is PaymentFlowState.Error -> {
                if (currentState.volverAMetodosMixtos) {
                    LaunchedEffect(aperturaDelCobro, currentState) { viewModel.volverAMetodosTrasRechazoMixto() }
                    PaymentLoadingView()
                } else {
                    val fuente = currentState.source
                    val falloDeRedDeMesa = habilitarPagoMixtoDeMesa &&
                        fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.NETWORK
                    fun errorVigente(): Boolean =
                        !falloDeRedDeMesa || toqueDelCobroVigente() && viewModel.state.value == currentState

                    // D14 (hz:87f4b879:D14): «lo autoriza un gerente» no es una falla del cobro: gris; con el PIN apagado no hay nada que
                    // reintentar y la salida es «Volver al carrito» (el carrito se queda como estaba).
                    val pideGerente = fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.PIDE_PIN ||
                        fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.SOLO_GERENTE
                    // hz:62375354:D2: en el aviso temprano de la cita, «Atrás» es su único botón, «Volver al carrito»: no hay nada que perder.
                    // Un rechazo tardío no: ahí la cajera ya pudo recibir el dinero y salir borra su apartado (Codex código r2 #3).
                    BackHandler(
                        enabled = currentState.soloVolverAlCarrito && fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.RECHAZADO,
                        onBack = viewModel::cancelarVenta,
                    )
                    PaymentErrorView(
                        accionesDeRedHabilitadas = accionesDeRedHabilitadas,
                        // D59: el texto del SERVIDOR se dice en español aquí, al pintarlo («Order is already paid»); el estado lo conserva
                        // tal cual porque otras piezas lo comparan.
                        message = com.avoqado.pos.core.data.network.ServerErrorText.humanize(currentState.message, currentState.message),
                        sinRed = fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.NETWORK,
                        pideGerente = pideGerente,
                        titleLabel = currentState.titulo,
                        noSeCobro = fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.NO_SE_COBRO ||
                            fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.RECHAZADO ||
                            fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.CANCELADO,
                        retryLabel = if (currentState.soloVolverAlCarrito || currentState.sinReintentar) null else when (fuente) {
                            com.avoqado.pos.payment.data.model.PaymentErrorSource.PIDE_PIN -> "Volver a cobrar"
                            // D1 (hz:34b8fc6d:D1): la terminal aceptó el cancel; se cobra la MISMA venta otra vez.
                            com.avoqado.pos.payment.data.model.PaymentErrorSource.CANCELADO -> com.avoqado.pos.payment.domain.CancelacionDeCobro.BOTON_REINTENTAR_TARJETA
                            com.avoqado.pos.payment.data.model.PaymentErrorSource.SOLO_GERENTE,
                            com.avoqado.pos.payment.data.model.PaymentErrorSource.RECHAZADO -> null
                            else -> "Reintentar"
                        },
                        cancelLabel = when {
                            // hz:15ec4b14:D12: tras cancelar el cobro la venta sigue en el carrito, como en Square: el botón dice a dónde regresa.
                            pideGerente || currentState.soloVolverAlCarrito || fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.RECHAZADO ||
                                fuente == com.avoqado.pos.payment.data.model.PaymentErrorSource.CANCELADO -> "Volver al carrito"
                            else -> "Cancelar"
                        },
                        onRetry = { if (errorVigente()) viewModel.retry() },
                        // Cancelar aquí NO borra la orden a ciegas: primero se resuelve el cobro (si
                        // llegó a existir) y sólo cuando conste que no se cobró se cancela la venta.
                        onCancel = { if (errorVigente()) viewModel.cancelarVenta() },
                        // C1: «Terminal ocupada» con salida. Sólo si el servidor nombró el cobro que la ocupa.
                        onRevisarCobro = { viewModel.revisarCobroQueOcupa() }.takeIf { currentState.revisarCobroId != null },
                    )
                }
            }
            // 🔴 Ni éxito ni fracaso: no se sabe si la tarjeta se cobró. Pantalla propia,
            // sin Reintentar a ciegas — ver PaymentUndeterminedView.
            is PaymentFlowState.Undetermined -> {
                // D2 (mesas40): el servidor resuelve el cobro hasta ~30 s después y Android no tiene socket. Se le vuelve
                // a preguntar cada 5 s por el MISMO camino de «Volver a consultar», en segundo plano: sólo lee, nunca
                // cobra. «No se sabe» conserva el mensaje; la señal acreditada de terminal libre cambia sólo sus palabras.
                // Vive mientras se vea esta pantalla.
                LaunchedEffect(Unit) {
                    while (true) {
                        kotlinx.coroutines.delay(5_000)
                        viewModel.recheckCardCharge(automatica = true)
                    }
                }
                PaymentUndeterminedView(
                    consultaSola = true,
                    accionesDeRedHabilitadas = accionesDeRedHabilitadas,
                    message = currentState.message,
                    isChecking = currentState.checking,
                    // M-5: el título dice «anterior» sólo si el cobro es de OTRA venta; «…de esta venta.» lleva el neutro.
                    fromPreviousSale = viewModel.revisaCobroDeOtraVenta(),
                    declaracionRechazada = currentState.declaracionRechazada,
                    terminalLibreVentaEnDuda = currentState.terminalLibreVentaEnDuda,
                    onRecheck = { viewModel.recheckCardCharge() },
                    onChargeAgain = { viewModel.chargeAgainDespiteUndetermined() },
                    onSalir = { viewModel.salirDejandoPendiente() },
                    botonSalir = if (viewModel.salirRegresaAEstaVenta()) com.avoqado.pos.payment.domain.CancelacionDeCobro.BOTON_VOLVER_A_ESTA_VENTA
                        else com.avoqado.pos.payment.domain.CancelacionDeCobro.BOTON_SALIR_PENDIENTE,
                    // El cobro sin confirmar de OTRA venta no se cancela desde aquí: su orden no
                    // la creó este flujo.
                    onCancelarVenta = { viewModel.cancelarVenta() }.takeIf { !currentState.fromPreviousSale },
                    // 🔴 Se ofrece TAMBIÉN cuando el pendiente es de otra venta: ése es justamente
                    // el caso que dejó a Testarudo 26 minutos sin cobrar el 18-sep — una solicitud
                    // vieja reteniendo la ranura de la terminal.
                    onDeclararNoCobrado = { viewModel.declararNoCobrado() },
                    // 🔴 El importe sale del OBJETIVO (el contexto durable del cobro pendiente),
                    // NUNCA de `currentState.totalAmount` — ése es el de la venta en curso, que con
                    // un pendiente de otra venta es un importe distinto. P1 de Codex (19-sep).
                    montoDelCobro = viewModel.objetivoDeLaDeclaracion()?.montoCentavos?.let { formatMoneyFromCents(it) },
                )
                pinDeGerente?.takeIf { it.origen == OrigenDeLaDeclaracion.COBRO_SIN_CONFIRMAR }?.let { peticion ->
                    TecladoDelPinDeGerente(
                        peticion = peticion,
                        onEnviar = { pin -> viewModel.enviarPinDeGerente(pin) },
                        onCerrar = { viewModel.cerrarTecladoDelPin(peticion.id) },
                    )
                }
            }
        }

        // 🔴 El premio de cartilla no salió como lo anunció el carrito: el total que se cobra
        // cambió. Encima de cualquier estado y con «Entendido» (no se esfuma solo): es dinero.
        val avisoDelPremio by viewModel.avisoDelPremio.collectAsState()
        // 🔴 El servidor cobró otro precio que el que mostró la caja («se cobra el precio que vio el cliente»): lo mismo, con
        // «Entendido». Uno a la vez, el premio primero (igual que el overlay de iOS).
        val avisoDePrecio by viewModel.avisoDePrecio.collectAsState()
        avisoDelPremio?.let { aviso ->
            AvoqadoWarningToast(
                message = "Revisa el premio",
                subtitle = aviso,
                onDismiss = { viewModel.descartarAvisoDelPremio() },
                secondaryLabel = "Entendido",
            )
        } ?: avisoDePrecio?.let { aviso ->
            AvoqadoWarningToast(
                message = TITULO_AVISO_DE_PRECIO,
                subtitle = aviso,
                onDismiss = { viewModel.descartarAvisoDePrecio() },
                secondaryLabel = "Entendido",
            )
        }
    }

    val avisoMixto by viewModel.avisoPagoMixto.collectAsState()
    var descartoAvisoDeConexion by rememberSaveable(aperturaDelCobro, sinRedEnElCobro) { mutableStateOf(false) }
    val eligiendoFormulario = state as? PaymentFlowState.SelectingPaymentMethod
    // hz:3642d917:D2 (Codex r1 #4): el rechazo fijo no tapa un aviso NUEVO (p. ej. la validación del siguiente toque).
    if (eligiendoFormulario != null) {
        avisoMixto?.takeIf { it != eligiendoFormulario.rechazoDefinitivoUltimoPago }?.let { aviso ->
            val esDeConexion = aviso == PaymentFlowViewModel.PAGO_MIXTO_SIN_CONEXION || aviso == PaymentFlowViewModel.PAGO_LISTO_SIN_CONEXION
            if (!esDeConexion || !descartoAvisoDeConexion) {
                AvoqadoWarningToast(message = aviso, onDismiss = {
                    if (esDeConexion) descartoAvisoDeConexion = true else viewModel.descartarAvisoPagoMixto()
                })
            }
        }
    }

    avisoDePropina?.let { aviso ->
        val elegirOtraForma = { viewModel.elegirOtraForma(aviso) }
        AvoqadoDialog(
            title = aviso.titulo,
            description = "La propina de ${formatMoneyFromCents(aviso.propinaCents)} va en este pago",
            onDismiss = elegirOtraForma,
            actionButton = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    PrimaryButton(text = "Elegir otra forma", onClick = elegirOtraForma, fullWidth = true)
                    TextButton(
                        onClick = { viewModel.quitarPropina(aviso) },
                        modifier = Modifier.sinTeclasDeClic(LocalEsEscritorio.current),
                    ) {
                        Text("Quitar la propina")
                    }
                }
            },
        ) {}
    }

    // El flujo terminó por una cancelación (se canceló la venta, o el cajero salió dejándola
    // pendiente): cerrar es decisión del ViewModel, que es quien sabe si el cobro ya se resolvió.
    LaunchedEffect(debeSalir) {
        if (debeSalir) {
            viewModel.consumirSalida()?.let(onPaymentCommitted)
            onCancel()
        }
    }

    // Se resolvió un cobro de OTRA venta: este flujo ya cumplió su único propósito, así que
    // se cierra y el mensaje lo pinta el checkout — que es quien se queda en pantalla.
    val previousChargeResolved by viewModel.previousChargeResolved.collectAsState()
    LaunchedEffect(previousChargeResolved) {
        previousChargeResolved?.let { message ->
            viewModel.clearPreviousChargeResolved()
            viewModel.cerrarEntradaDePagoMixto(aperturaDelCobro)
            onPreviousChargeResolved(message)
        }
    }

    // El server rechazó la cancelación: la orden sigue abierta y el cajero tiene que saberlo.
    val cancelFailure by viewModel.cancelFailure.collectAsState()
    cancelFailure?.let { failure ->
        com.avoqado.pos.designsystem.components.AvoqadoErrorToast(
            message = failure,
            onDismiss = { viewModel.clearCancelFailure() },
        )
    }

    // La comanda automática no salió en alguna estación (o sigue reintentando). El cobro YA quedó registrado — ámbar, nunca rojo
    // (misma regla que el aviso de inventario). Callarlo deja a la barra sin enterarse del pedido.
    val comandasSinSalir by viewModel.avisosDeComanda.avisos.collectAsState()
    val comandaInsistiendo by viewModel.comandaInsistiendo.collectAsState()
    if (comandasSinSalir.isNotEmpty()) {
        com.avoqado.pos.printing.presentation.AvisoDeComandaPendiente(viewModel.avisosDeComanda)
    } else {
        // Sólo si no hay una que ya no salió: ésa se está leyendo, y esto la taparía (hz:4268d38a:D2).
        comandaInsistiendo?.let { aviso ->
            AvoqadoWarningToast(
                message = "Reintentando la comanda",
                subtitle = "${aviso.estaciones.joinToString(", ")} · folio ${aviso.orderNumber} · " +
                    "intento ${aviso.intento} de ${aviso.de}",
                // Sin botones: se cierra SOLO a los 2.6 s (y con Atrás / tocar fuera), y ese cierre no es «Ya la canté».
                onDismiss = { viewModel.ocultarInsistiendo() },
            )
        }
    }

    if (showCustomersSheet) {
        // Panel de pantalla completa propio: Esc no es «Venta nueva», cierra la lista como su X; nunca el alta a medio llenar.
        HojaConAtajo(Key.Escape, activo = !showCreateCustomer) { showCustomersSheet = false }
        Box(
            modifier = androidx.compose.ui.Modifier
                .fillMaxSize()
                .panelEncima()
                .background(MaterialTheme.colorScheme.surface)
                .sinElegirseConTab()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                ),
        ) {
            if (showCreateCustomer) {
                CreateCustomerView(
                    viewModel = customersViewModel,
                    // «81 2944 0042» es un teléfono aunque traiga espacios: antes caía en el NOMBRE y nacía un
                    // cliente llamado «81 2944 0042» sin teléfono (la clase de dato roto de C3).
                    initialPhone = createCustomerSearchText.takeIf { esTextoDeTelefono(it) },
                    initialName = createCustomerSearchText.takeIf { it.isNotBlank() && !esTextoDeTelefono(it) },
                    onCustomerCreated = { customer ->
                        attachCustomer(customer)
                    },
                    onBack = { showCreateCustomer = false },
                    alta = altaDelFormulario,
                    onAlta = { altaDelFormulario = it },
                )
            } else {
                CustomersView(
                    viewModel = customersViewModel,
                    onCustomerSelected = { customer ->
                        attachCustomer(customer)
                    },
                    onDismiss = {
                        showCustomersSheet = false
                        showCreateCustomer = false
                    },
                    onCreateCustomer = { searchText ->
                        createCustomerSearchText = searchText
                        altaDelFormulario = null
                        showCreateCustomer = true
                    },
                )
            }
        }
    }
}

@Composable
internal fun DetalleDelPagoDeMesa(
    pago: PagoDeLaCuenta,
    onVolver: () -> Unit,
    ventas: TransactionsViewModel = hiltViewModel(),
) {
    val puedeVerVenta = ventas.roleManager.canAccessTransactions
    val reembolsando by ventas.issueRefundSheetVisible.collectAsState()
    val idSeleccionado by ventas.selectedTransactionId.collectAsState()
    BarreraDeAtajos()
    AtajoDeTeclado(Key.Escape, activo = !reembolsando, accion = onVolver)
    BackHandler(enabled = !reembolsando, onBack = onVolver)
    DisposableEffect(ventas, pago.paymentId, puedeVerVenta) {
        if (puedeVerVenta) ventas.selectTransaction(pago.paymentId)
        onDispose {
            if (puedeVerVenta && ventas.selectedTransactionId.value == pago.paymentId) ventas.clearSelection()
        }
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        AvoqadoFullscreenHeader(
            title = "Pago cobrado",
            onNav = onVolver,
            navStyle = FullscreenHeaderNav.BACK,
            backContentDescription = "Volver al cobro de la mesa",
            navEnabled = !reembolsando,
        )
        if (puedeVerVenta) {
            if (idSeleccionado == pago.paymentId) {
                TransactionDetailPanel(ventas, modifier = Modifier.weight(1f), permiteCambioDeProductos = false)
            }
        } else {
            Column(Modifier.padding(AvoqadoTheme.spacing.lg), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                Text(pago.etiqueta, style = MaterialTheme.typography.titleLarge)
                Text(formatMoneyFromCents(pago.montoCents), style = MaterialTheme.typography.headlineMedium)
                pago.recibidoCents?.let { Text("Recibido ${formatMoneyFromCents(it)}") }
                pago.cambioCents?.takeIf { it > 0 }?.let { Text("Cambio ${formatMoneyFromCents(it)}") }
            }
        }
    }
}

@Composable
internal fun LecturaDeCuentaDeMesa(
    lectura: PaymentFlowState.LeyendoLaCuenta,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    comprobantes: List<ComprobanteDeTarjeta>,
    onImprimir: (String) -> Unit,
    impresionHabilitada: Boolean,
    mensajeDeImpresion: String?,
    avisoDeCambio: @Composable () -> Unit = {},
) {
    val paso = lectura.paso
    val enCurso = paso == PaymentFlowState.LeyendoLaCuenta.Paso.LEYENDO ||
        paso == PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR
    if (lectura.esperaReciboDeMesa) BarreraDeAtajos()
    val titulo = lectura.aviso ?: when (paso) {
        PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA -> "Cobro guardado sin conexión"
        PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA -> "La cuenta ya no está abierta."
        else -> if (lectura.esperaReciboDeMesa) "Cobrando…" else "Leyendo la cuenta…"
    }
    // hz:3642d917:D3 (founder 30-nov: «¿por qué el UI tan feo?»): en cola, decir que espere y que no lo cobre otra vez.
    // Codex D3 r1-r2: la fila puede quedar «por revisar» y seguir PENDING aun con red, y «Pendientes» no lo ve una cajera:
    // no se promete cuándo se confirma ni se manda a una pestaña que quizá no tiene.
    val enCola = paso == PaymentFlowState.LeyendoLaCuenta.Paso.EN_COLA && lectura.aviso == null
    val queHacer = "No lo vuelvas a cobrar. Si tarda mucho, avisa a un gerente.".takeIf { enCola }
    Column(Modifier.fillMaxSize()) {
        AvoqadoFullscreenHeader(
            title = "Cobrar",
            onNav = onClose,
            navEnabled = !lectura.esperaReciboDeMesa && paso != PaymentFlowState.LeyendoLaCuenta.Paso.CONTINUAR,
        )
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // D3: todo al ancho del recibo, con el estado arriba y el aviso del cambio debajo (antes, de orilla a orilla).
            Column(
                modifier = Modifier.widthIn(max = ANCHO_DEL_RECIBO).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
            ) {
                if (enCurso || enCola) CircularProgressIndicator()
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
                    Text(
                        titulo, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    queHacer?.let {
                        Text(
                            it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                }
                // Codex v5 r3: el cambio lo dice un solo aviso (desde que se abre el cajón hasta «Listo»), no cada pantalla.
                avisoDeCambio()
                if (paso == PaymentFlowState.LeyendoLaCuenta.Paso.REINTENTAR) {
                    PrimaryButton(text = "Reintentar", onClick = onRetry)
                }
                // D6 (CPad, WARN 1): una cuenta cerrada no tiene nada que reintentar; su salida se ve, además de la X de arriba. Lleva al
                // detalle de esa cuenta (Codex r4 #1: no al plano), así que se llama por su destino.
                if (paso == PaymentFlowState.LeyendoLaCuenta.Paso.CERRADA) {
                    PrimaryButton(text = "Volver a la cuenta", onClick = onClose)
                }
                for (comprobante in comprobantes) {
                    BotonDeComprobanteDeTarjeta(comprobante.ultimos4, impresionHabilitada) { onImprimir(comprobante.paymentId) }
                }
                if (comprobantes.isNotEmpty()) {
                    mensajeDeImpresion?.let { mensaje -> Text(mensaje, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

@Composable
internal fun CambioConfirmadoDeMesa(
    cambios: List<PaymentFlowViewModel.CambioDeMesa>,
    /** Con más de un pago en la mesa, cada cambio dice a quién le toca aunque sea uno solo (Codex recibo r1 #2). */
    pagosDeLaCuenta: Int = 0,
    onEntendido: () -> Unit,
) {
    // v5 (29-nov): el cajón se abre al cobrar, así que aquí se vuelve a decir en grande cuánto entregar, como el «Change due» de Toast.
    // Opción B del founder: con varios efectivos, un cambio por pago y a quién le toca; nunca un total sumado.
    // 30-nov (founder: «este UI está horrible»): cada cambio en su renglón (monto a la izquierda, a quién a la derecha),
    // separados, y «Listo» es un botón ancho abajo, no un texto suelto a media tarjeta.
    val oscuro = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val verde = if (oscuro) com.avoqado.pos.designsystem.theme.Success else com.avoqado.pos.designsystem.theme.DiscountText
    val espacio = AvoqadoTheme.spacing
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
        color = com.avoqado.pos.designsystem.theme.Success.copy(alpha = 0.14f),
        contentColor = verde,
    ) {
        Column(Modifier.padding(espacio.md), verticalArrangement = Arrangement.spacedBy(espacio.md)) {
            Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                Text(
                    if (cambios.size == 1) "Entrega el cambio" else "Entrega el cambio de cada pago",
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
                )
                for ((indice, cambio) in cambios.withIndex()) {
                    if (indice > 0) androidx.compose.material3.HorizontalDivider(color = verde.copy(alpha = 0.3f))
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = espacio.xs),
                        horizontalArrangement = Arrangement.spacedBy(espacio.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(formatMoneyFromCents(cambio.cents), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                        if (cambios.size > 1 || pagosDeLaCuenta > 1) {
                            Text(
                                aQuienLeToca(cambio), style = MaterialTheme.typography.bodyMedium,
                                textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            androidx.compose.material3.Button(
                onClick = onEntendido,
                modifier = Modifier.fillMaxWidth().sinTeclasDeClic(LocalEsEscritorio.current),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = verde,
                    contentColor = if (oscuro) androidx.compose.ui.graphics.Color.Black else androidx.compose.ui.graphics.Color.White,
                ),
            ) { Text("Listo", fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** «a quien pagó $40.00 con $50.00»: con varios efectivos, el cajero sabe a quién le toca cada cambio. */
internal fun aQuienLeToca(cambio: PaymentFlowViewModel.CambioDeMesa): String =
    "a quien pagó ${formatMoneyFromCents(cambio.pagadoCents)} con ${formatMoneyFromCents(cambio.recibidoCents)}"

private fun SplitType.toApiSplitType(): String {
    return when (this) {
        SplitType.FULL_PAYMENT -> "FULLPAYMENT"
        SplitType.BY_PRODUCT -> "BYPRODUCT"
        SplitType.EQUAL_PARTS -> "EQUALPARTS"
        SplitType.CUSTOM_AMOUNT -> "CUSTOMAMOUNT"
    }
}

/** Rappi 2b: por qué el cobro es sólo efectivo, según quién lo abrió. D15: una venta en $0 lo dice primero. */
private fun textoSoloEfectivoDe(origen: com.avoqado.pos.payment.domain.OrigenDelCobro, ventaEnCero: Boolean = false, mesaSinRed: Boolean = false): String =
    if (ventaEnCero) PaymentFlowViewModel.TEXTO_VENTA_EN_CERO
    else if (origen == com.avoqado.pos.payment.domain.OrigenDelCobro.CUENTA_ABIERTA_DESDE_LA_COPIA)
        com.avoqado.pos.payment.domain.TextosDeCuentaSinRed.SOLO_EFECTIVO
    else if (mesaSinRed) PaymentFlowViewModel.TEXTO_MESA_SIN_RED
    else if (origen.esDePlataforma) com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.REPARTO_SOLO_EFECTIVO
    else com.avoqado.pos.onlineorders.presentation.TextosPedidosEnLinea.SOLO_EFECTIVO_SIN_SALDO

/** Codex r5 #2: un abono que el SERVIDOR ya da por PAGADO (cobro repetido) avisa antes de cerrar la pantalla. */
internal fun pideAvisoAntesDeSalir(estadoDeLaVenta: String?): Boolean = estadoDeLaVenta == "PAID"
