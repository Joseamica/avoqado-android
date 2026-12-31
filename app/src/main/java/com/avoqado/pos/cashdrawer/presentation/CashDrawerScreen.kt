package com.avoqado.pos.cashdrawer.presentation

import com.avoqado.pos.cashdrawer.data.ahoraMs
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.flow.collectLatest
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.DisposableEffect
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ConteoSospechoso
import com.avoqado.pos.cashdrawer.data.CorteTicketBuilder
import com.avoqado.pos.cashdrawer.data.EstadoDeLaApertura
import com.avoqado.pos.cashdrawer.data.TOPE_ANTES_DE_ABRIR_S
import com.avoqado.pos.cashdrawer.data.textoDeAdopcion
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.ManagerOverrideSheet
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.cashdrawer.data.LlegoDespues
import com.avoqado.pos.cashdrawer.data.VentasPorCategoria
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerEventType
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.cashdrawer.data.model.CashDrawerStatus
import com.avoqado.pos.cashdrawer.data.model.horaQueSeEnsena
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Error
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.core.util.findActivity
import java.util.Locale

// MARK: - Entry Point

@Composable
fun CashDrawerScreen(
    isTablet: Boolean,
    onDismiss: () -> Unit,
    viewModel: CashDrawerViewModel = hiltViewModel(),
) {
    // 🔴 Cada entrada pregunta al SERVIDOR, no sólo a Room: el VM de Hilt sobrevive días, y lo que
    // escribe el servidor (el egreso de un reembolso, la venta de la terminal) no llegaba nunca —
    // Testarudo, 28-sep-2026, «Faltante $145» contra $0.00. Ver `CashDrawerViewModel.alEntrar`.
    // Y mientras se ve, se pone al día sola (hz:fb02e3e1:D1). En WINDOWS minimizada sigue RESUMED: se mira la ventana.
    val duenoDelCicloDeVida = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, duenoDelCicloDeVida) {
        duenoDelCicloDeVida.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            VentanaALaVista.aLaVista.collectLatest { seVe -> if (seVe) viewModel.seguirAlDia() }
        }
    }

    // hz:ddb06eb6:D3: la caja pudo abrirla otro aparato. Mientras se pregunta dice «Cargando la caja…» y no «No hay caja abierta». Lo sabe
    // ESTA pantalla y no el ViewModel: así ni «Cierre del día», ni otra ventana, ni la visita anterior le terminan su espera.
    var entroA by rememberSaveable { mutableStateOf(0L) }
    var yaSeSabeSiHayCaja by rememberSaveable { mutableStateOf(false) }
    val otraVisita = remember {
        (entroA == 0L || !viewModel.acabaDeGirar()).also {
            if (it) {
                entroA = ahoraMs()
                yaSeSabeSiHayCaja = !viewModel.hayAQuienPreguntarPorLaCaja()
            }
        }
    }

    // Lo tecleado y las hojas abiertas sobreviven al giro, no a la muerte del proceso: con otro ViewModel la llave cambia y
    // «Entrada» o «Cerrar» no reviven sobre lo que podría ser OTRA caja.
    key(viewModel.instancia) {
        // «Cerrar caja», su corte y el aviso: uno solo para los dos diseños (hz:d07a9dd4:D2).
        val corte by viewModel.corteALaVista.collectAsState()
        // Antes de contar se vuelve a preguntar al servidor: el esperado tiene que incluir
        // lo que él escribió mientras la pantalla estaba abierta.
        val abrirCierre = { viewModel.abrirHojaDeCierre(); viewModel.alEntrar() }
        if (isTablet) {
            TabletCashDrawerLayout(
                viewModel = viewModel,
                onDismiss = onDismiss,
                corteALaVista = corte,
                onVerCorte = viewModel::verCorte,
                onCerrarCaja = abrirCierre,
                preguntandoPorLaCaja = !yaSeSabeSiHayCaja,
            )
        } else {
            PhoneCashDrawerLayout(
                viewModel = viewModel,
                onDismiss = onDismiss,
                corteALaVista = corte,
                onVerCorte = viewModel::verCorte,
                onCerrarCaja = abrirCierre,
                preguntandoPorLaCaja = !yaSeSabeSiHayCaja,
            )
        }
        viewModel.hojaDeCierre.collectAsState().value?.let { apertura -> key(apertura) { CerrarCajaDesdeCaja(viewModel) } }
        // Al final: su ventana nace después de la hoja. Antes, girar con «No se pudo guardar el cierre» lo dejaba debajo.
        AvisoDeTurnoDeCaja(viewModel)
    }
    // Al girar con una hoja abierta no se pregunta: la caja no cambia debajo de lo que se está capturando.
    // 🔴 Va DESPUÉS de los layouts: así las hojas restauradas ya se anunciaron cuando esto corre.
    var yaEntro by rememberSaveable { mutableStateOf(false) }
    // Girar conserva la ventana de cierre y el corte; irse a otra pestaña o salir de «Caja» los olvida: al volver, «Retira $…» de una
    // caja ya cerrada haría sacar el dinero dos veces (hz:d07a9dd4:D2, Codex r3 #1).
    val actividad = LocalContext.current.findActivity()
    DisposableEffect(viewModel) {
        viewModel.cajaALaVista(restaurada = yaEntro)
        onDispose { viewModel.cajaSeVa(gira = actividad?.isChangingConfigurations == true) }
    }
    LaunchedEffect(Unit) {
        // Cuando no toca preguntar (sin red, algo abierto), lo del aparato se relee igual: lo cobrado aquí no puede faltar.
        val pregunta = !yaEntro || viewModel.puedePonerseAlDia(alVolver = otraVisita)
        if (pregunta) viewModel.alEntrar() else launch { viewModel.releerSinTronar() }
        yaEntro = true
        if (!pregunta && otraVisita) yaSeSabeSiHayCaja = true // no se le preguntó a nadie
        if (!yaSeSabeSiHayCaja) viewModel.esperarSiHayCaja(entroA)
        yaSeSabeSiHayCaja = true
    }
}

// MARK: - Tablet Layout

@Composable
private fun TabletCashDrawerLayout(
    viewModel: CashDrawerViewModel,
    onDismiss: () -> Unit,
    corteALaVista: CorteALaVista?,
    onVerCorte: (CorteALaVista?) -> Unit,
    onCerrarCaja: () -> Unit,
    preguntandoPorLaCaja: Boolean,
) {
    val selectedSection by viewModel.selectedSection.collectAsState()

    var showOpenSheet by rememberSaveable { mutableStateOf(false) }
    var showPayInSheet by rememberSaveable { mutableStateOf(false) }

    // Codex llave r3 #5: la marca de «Tu conteo no se guardó» puede nacer con la pantalla abierta (la sincronización recibió el
    // 409): el aviso sale en ese momento. El corte en pantalla se actualiza solo.
    val cambiosDelCajon by viewModel.cambiosDelCajon.collectAsState()
    LaunchedEffect(cambiosDelCajon) { viewModel.alCambiarLasMarcas() }

    // Show DailyReportView if active
    if (corteALaVista != null && CorteDeCajaEnPantalla(viewModel, corteALaVista) { onVerCorte(null) }) return

    Row(modifier = Modifier.fillMaxSize()) {
        // Sidebar (280dp)
        Column(
            modifier = Modifier
                .width(280.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            // Header: back button on its own line, title below
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
            ) {
                CircleBackButton(onClick = onDismiss)
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = "Caja",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            // Section rows
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                CashDrawerSection.entries.forEach { section ->
                    SectionRow(
                        section = section,
                        isSelected = section == selectedSection,
                        onClick = { viewModel.selectSection(section) },
                    )
                }
            }
        }

        // Hairline divider
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Content area
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            SectionContent(
                preguntandoPorLaCaja = preguntandoPorLaCaja,
                section = selectedSection,
                viewModel = viewModel,
                onOpenDrawer = { showOpenSheet = true },
                onPayIn = { showPayInSheet = true },
                onPayOut = { viewModel.tocarRetiro() },
                onCloseDrawer = onCerrarCaja,
                onSessionTap = { session -> onVerCorte(CorteALaVista(session.id)) },
            )
        }
    }

    // Sheets
    if (showOpenSheet) {
        SinPonerseAlDia(viewModel)
        AbrirCajaDesdeCaja(viewModel, onCerrar = { showOpenSheet = false })
    }

    if (showPayInSheet) {
        SinPonerseAlDia(viewModel)
        PayInOutSheet(
            isPayIn = true,
            onConfirm = { amountCents, note ->
                // Dos toques antes de que la hoja se vaya son UNA entrada: el segundo ya la encuentra cerrada.
                if (showPayInSheet) viewModel.addPayIn(amountCents, note)
                showPayInSheet = false
            },
            onDismiss = { showPayInSheet = false },
        )
    }

    RetiroDeCaja(viewModel)

    // Resultado de imprimir el corte. Va aquí, al nivel de la pantalla, porque el
    // corte parcial se lanza desde la caja en curso — dentro del reporte no se
    // vería. Y va en diálogo, nunca en Toast: en la Sunmi el Toast queda detrás de
    // la pantalla del cliente y el cajero no sabría si imprimió.
    PrintCorteResultDialog(viewModel)
}

/**
 * El corte de una caja cerrada en pantalla: la hoja que se abre al cerrar y el detalle desde Historial. Lo lee de la ÚNICA fuente
 * ([CashDrawerViewModel.corte]; Codex llave r4 #3, #5 y #6), viva: si a media pantalla llega el 409, el 200 corto o el corte oficial,
 * la fila, los movimientos y «por confirmar» cambian juntos, y el papel sale de la misma fuente. `false` = todavía no hay corte.
 */
@Composable
private fun CorteDeCajaEnPantalla(
    viewModel: CashDrawerViewModel,
    aLaVista: CorteALaVista,
    onDismiss: () -> Unit,
): Boolean {
    val fuente = remember(aLaVista.sessionId) { viewModel.corte(aLaVista.sessionId) }
    val corte = fuente.collectAsState(initial = null).value ?: return false
    SinPonerseAlDia(viewModel)
    val caja = corte.caja
    // hz:nube0000:na12fc7f: sólo el desglose de ESTE corte; mientras no llega, «Consultando…» (nunca el del corte anterior).
    val llave = llaveDelCorte(caja)
    val desgloses by viewModel.desgloses.collectAsState()
    val propio = desgloses[llave]
    val tenderBreakdown = propio?.filas
    // Y otra vez si resulta que el SERVIDOR no conoce esta caja: sus ventas ya no se le preguntan (hz:ae1ef5f1:D7).
    LaunchedEffect(llave, corte.estado.noRegistrada) {
        viewModel.loadTenderBreakdown(llave, caja.openedAt, caja.closedAt, caja.id)
    }
    val categorias by viewModel.categorias.collectAsState()
    // Otra vez cuando el SERVIDOR confirma el cierre: hasta entonces contestaba por la caja abierta.
    LaunchedEffect(llave, corte.estado.porConfirmar, corte.estado.noRegistrada) { viewModel.loadCategorias(llave, caja.id) }
    // D68 #13: si el corte se abrió sin red, al volver la red se pide el desglose otra vez (sólo si falta).
    val enLineaDelCorte by viewModel.enLinea.collectAsState()
    LaunchedEffect(caja.id, enLineaDelCorte) {
        if (enLineaDelCorte) {
            viewModel.recargarDesgloseSiFalta(llave, caja.openedAt, caja.closedAt, caja.id)
            viewModel.recargarCategoriasSiFaltan(llave, caja.id)
        }
        viewModel.redDelCorteCambio(caja.id, enLineaDelCorte, cerrada = caja.status == CashDrawerStatus.CLOSED.name)
    }
    val cargandoLlegoDespues by viewModel.cargandoLlegoDespues.collectAsState()
    val masLlegoDespues by viewModel.masLlegoDespues.collectAsState()
    val llegoDespues = corte.llegoDespues?.let { LlegoDespues.enPantalla(it, masLlegoDespues, caja.id) }
    val isPrintingCorte by viewModel.isPrintingCorte.collectAsState()
    BackHandler(onBack = onDismiss)   // el corte: «Atrás» regresa a la caja, como su flecha (hz:94a235df:D12)
    DailyReportView(
        session = caja,
        textoSinConteo = corte.estado.textoSinConteo,
        conteoNoGuardado = corte.estado.conteoNoGuardado,
        events = corte.movimientos,
        // Sin esto la PANTALLA del corte decía "Avoqado" mientras el ticket
        // impreso llevaba el nombre real del negocio: el mismo corte, dos
        // encabezados distintos según dónde lo mires.
        venueName = viewModel.venueName,
        tenderBreakdown = tenderBreakdown,
        cargandoDesglose = estaConsultando(propio),
        isPrinting = isPrintingCorte,
        onRetryBreakdown = { viewModel.loadTenderBreakdown(llave, caja.openedAt, caja.closedAt, caja.id) },
        sinConfirmar = corte.estado.porConfirmar,
        firmado = corte.firmaDelServidor,
        llegoDespues = llegoDespues,
        llegoDespuesEnElPanel = corte.llegoDespuesEnElPanel,
        onVerMasLlegoDespues = { corte.llegoDespues?.let { viewModel.verMasLlegoDespues(caja.id, it) } },
        cargandoLlegoDespues = cargandoLlegoDespues,
        cuentaRecienCerrada = aLaVista.cuenta,
        puedeRetirar = aLaVista.puedeRetirar,
        cierreRechazado = aLaVista.cuenta != null && viewModel.cierreRechazado(caja.id),
        porConfirmarPorRechazo = corte.estado.rechazado,
        noRegistrada = corte.estado.noRegistrada,
        ventasPorCategoria = categorias[llave] ?: VentasPorCategoria.Consultando,
        onRetryCategorias = { viewModel.loadCategorias(llave, caja.id) },
        onPrint = { viewModel.printCorte(sessionId = caja.id, tenders = tenderBreakdown, venueName = viewModel.venueName) },
        onDismiss = onDismiss,
    )
    // El `return` del layout se salta el diálogo del final: sin esta línea, «Imprimir corte»
    // sin impresora (o con ella apagada) no decía nada.
    PrintCorteResultDialog(viewModel)
    return true
}

/** Mientras esto está en pantalla, la caja no se pone al día sola ([CashDrawerViewModel.seguirAlDia]). */
@Composable
private fun SinPonerseAlDia(viewModel: CashDrawerViewModel) {
    DisposableEffect(Unit) {
        viewModel.pausarAlDia()
        onDispose { viewModel.seguirDespuesDeLaPausa() }
    }
}

/** El diálogo de los avisos de Caja (errores y «Tu conteo no se guardó», que puede llegar con el corte en pantalla): sobre todo lo demás. */
@Composable
private fun AvisoDeTurnoDeCaja(viewModel: CashDrawerViewModel) {
    val aviso = viewModel.errorMessage.collectAsState().value ?: return
    AvoqadoDialog(
        title = "Caja",
        description = aviso,
        onDismiss = { viewModel.cerrarAviso() },
        actionButton = {
            PrimaryButton(text = "Entendido", onClick = { viewModel.cerrarAviso() })
        },
        content = {},
    )
}

// MARK: - Retiro de efectivo

/**
 * El retiro, igual en los dos layouts: la hoja, el aviso de «más de lo que hay», el teclado del gerente y los avisos. Sólo pinta
 * `viewModel.retiro` / `avisoDelRetiro` y llama al ViewModel; el camino (directo, con PIN, sin red, sólo gerente) lo decide él.
 */
@Composable
private fun RetiroDeCaja(viewModel: CashDrawerViewModel) {
    val retiro by viewModel.retiro.collectAsState()
    val aviso by viewModel.avisoDelRetiro.collectAsState()
    val expectedAmountCents by viewModel.expectedAmountCents.collectAsState()
    // Retiro que dejaría la caja en negativo, a la espera de confirmación (camino directo).
    var masDeLoQueHay by remember { mutableStateOf<Pair<Int, String>?>(null) }

    val hoja = (retiro as? RetiroUi.Hoja) ?: (retiro as? RetiroUi.PidiendoPin)?.hoja
    // La hoja sigue debajo del teclado del gerente: al cancelar vuelve con lo escrito.
    if (hoja != null) {
        // Lo tecleado es de ESTE retiro: si terminó mientras se giraba, el siguiente sale en blanco.
        key(hoja.localId) {
            PayInOutSheet(
                isPayIn = false,
                ocupado = hoja.ocupado,
                error = hoja.error,
                conPin = hoja.conPin,
                onConfirm = { amountCents, concepto ->
                    // 🔴 Sacar más efectivo del que hay deja la caja en NEGATIVO.
                    //
                    // Medido en la tablet: con $600 en caja se registró un egreso de
                    // $10,000 y el efectivo esperado quedó en -$9,400, sin un solo
                    // aviso. Un cero de más al teclear descuadra el corte del día y
                    // nadie se entera hasta contar el dinero.
                    //
                    // Se AVISA en vez de bloquear: el esperado puede ir corto si hay
                    // ventas en efectivo sin sincronizar, y un guard duro dejaría al
                    // cajero sin poder registrar un egreso legítimo.
                    if (!hoja.conPin && viewModel.puedeVerEsperado && amountCents > expectedAmountCents) { // sin permiso no hay aviso: sería un oráculo del esperado (Codex 3ª)
                        masDeLoQueHay = amountCents to concepto.orEmpty()
                    } else {
                        viewModel.confirmarRetiro(amountCents, concepto.orEmpty())
                    }
                },
                onDismiss = { viewModel.cerrarRetiro() },
            )
        }
    }

    masDeLoQueHay?.let { (amountCents, concepto) ->
        AvoqadoDialog(
            title = "Más de lo que hay en caja",
            description = "En caja hay ${formatCurrency(expectedAmountCents)} y vas a sacar " +
                "${formatCurrency(amountCents)}. La caja quedaría en " +
                "${formatCurrency(expectedAmountCents - amountCents)}.\n\n" +
                "Si es un error de captura, corrígelo. Si el efectivo real no coincide " +
                "con lo que muestra la caja, revisa los movimientos antes de continuar.",
            onDismiss = { masDeLoQueHay = null },
            actionButton = {
                PrimaryButton(
                    text = "Sacar de todos modos",
                    onClick = {
                        viewModel.confirmarRetiro(amountCents, concepto)
                        masDeLoQueHay = null
                    },
                )
            },
            content = {},
        )
    }

    (retiro as? RetiroUi.PidiendoPin)?.let { p ->
        ManagerOverrideSheet(
            // El gerente ve QUÉ autoriza («Retiro de $5,000.00 · Bajada»): no firma en blanco.
            prompt = ManagerOverrideCoordinator.Prompt(id = p.hashCode().toLong(), permission = PERMISO_RETIRAR, actionLabel = p.etiqueta),
            venueId = viewModel.venueId,
            onSubmit = { pin, dedo -> viewModel.teclearPinDelRetiro(pin, dedo) },
            onDismiss = { viewModel.cancelarPin() },
            title = "Autorizar retiro",
            description = "${p.etiqueta}. Pide a un gerente su PIN.",
        )
    }

    (retiro as? RetiroUi.Aviso)?.let { a ->
        AvoqadoDialog(
            title = "Retiro de efectivo",
            description = a.texto,
            onDismiss = { viewModel.cerrarRetiro() },
            actionButton = { PrimaryButton(text = "Entendido", onClick = { viewModel.cerrarRetiro() }) },
            content = {},
        )
    }

    aviso?.let { texto ->
        AvoqadoDialog(
            title = "Retiro de efectivo",
            description = texto,
            onDismiss = { viewModel.descartarAvisoDelRetiro() },
            actionButton = { PrimaryButton(text = "Entendido", onClick = { viewModel.descartarAvisoDelRetiro() }) },
            content = {},
        )
    }

    val reimpreso by viewModel.retiroReimpreso.collectAsState()
    if (reimpreso) {
        AvoqadoSuccessToast(message = "¡Retiro reimpreso!", onDismiss = { viewModel.descartarRetiroReimpreso() })
    }

    val aperturaEnviada by viewModel.aperturaEnviada.collectAsState()
    if (aperturaEnviada) {
        AvoqadoSuccessToast(message = "Comprobante enviado a la impresora", onDismiss = { viewModel.quitarAperturaEnviada() })
    }
}

/**
 * «Abrir caja» desde la pantalla Caja, la misma pieza en tableta y teléfono (hz:nube0000:nadb8e1e): le pregunta al SERVIDOR lo ya cobrado
 * en efectivo con la caja cerrada (4 s como mucho; mientras, el botón dice «Revisando…»). Contar el cajón tarda y otro aparato puede cobrar:
 * con la hoja abierta el importe se pone al día solo, y la línea dice hasta qué hora cuenta. Tocar «Abrir caja» no pregunta ni espera nada.
 */
@Composable
private fun AbrirCajaDesdeCaja(viewModel: CashDrawerViewModel, onCerrar: () -> Unit) {
    var revisando by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        // De la pantalla y con el reloj de verdad, no sólo de la red: aunque la consulta no termine, nadie se queda sin poder abrir.
        withContext(Dispatchers.Default) { delay(TOPE_ANTES_DE_ABRIR_S * 1_000) }
        revisando = false
    }
    val antes by produceState<EfectivoAntesDeAbrir?>(initialValue = null) {
        // ponytail: sigue aunque la app quede en segundo plano con la hoja abierta (una lectura chica cada 5 s); `repeatOnLifecycle` si pesa.
        while (true) coroutineScope {
            launch { delay(5_000) } // 5 s desde que EMPIEZA la consulta: con la red lenta el importe no envejece de más
            viewModel.efectivoAntesDeAbrir()?.let { value = it } // sin respuesta se queda lo último que dijo, con su hora
            revisando = false
        }
    }
    OpenDrawerSheet(
        onConfirm = { fondoCents, papel ->
            viewModel.openSession(fondoCents, papel)
            onCerrar()
        },
        onDismiss = onCerrar,
        antes = antes,
        revisando = revisando,
        imprimir = viewModel.imprimeAlAbrir(),
    )
}

/** «Cerrar caja», una sola para tableta y teléfono. La ventana y su corte son del ViewModel ([CashDrawerViewModel.cerrarCaja]). */
@Composable
private fun CerrarCajaDesdeCaja(viewModel: CashDrawerViewModel) {
    SinPonerseAlDia(viewModel)
    val eventos = viewModel.events.collectAsState().value
    CloseDrawerSheet(
        expectedAmountCents = viewModel.expectedAmountCents.collectAsState().value,
        retiros = ConteoSospechoso.retirosDelDia(eventos),
        efectivoCobradoCents = ConteoSospechoso.efectivoCobradoCents(eventos),
        cerrando = viewModel.cerrandoCaja.collectAsState().value,
        preferencias = viewModel.preferenciasDelCierre.collectAsState().value,
        porRevisar = viewModel.anticiposPorRevisar.collectAsState(emptyList()).value, // «Listo» sale encima de esta hoja y quita su renglón
        actividadDeOtrosAparatos = produceState(emptyList<String>()) { value = viewModel.actividadDeOtrosAparatos() }.value,
        onConfirm = viewModel::cerrarCaja,
        onDismiss = viewModel::quitarHojaDeCierre,
    )
}

// MARK: - Phone Layout

@Composable
private fun PhoneCashDrawerLayout(
    viewModel: CashDrawerViewModel,
    onDismiss: () -> Unit,
    corteALaVista: CorteALaVista?,
    onVerCorte: (CorteALaVista?) -> Unit,
    onCerrarCaja: () -> Unit,
    preguntandoPorLaCaja: Boolean,
) {
    var showingSection by remember { mutableStateOf<CashDrawerSection?>(null) }
    BackHandler(enabled = showingSection != null) { showingSection = null }   // como su flecha (hz:94a235df:D12)
    var showOpenSheet by rememberSaveable { mutableStateOf(false) }
    var showPayInSheet by rememberSaveable { mutableStateOf(false) }

    // Codex llave r3 #5: la marca de «Tu conteo no se guardó» puede nacer con la pantalla abierta (la sincronización recibió el
    // 409): el aviso sale en ese momento. El corte en pantalla se actualiza solo.
    val cambiosDelCajon by viewModel.cambiosDelCajon.collectAsState()
    LaunchedEffect(cambiosDelCajon) { viewModel.alCambiarLasMarcas() }

    // Show DailyReportView if active
    if (corteALaVista != null && CorteDeCajaEnPantalla(viewModel, corteALaVista) { onVerCorte(null) }) return

    if (showingSection != null) {
        val section = showingSection!!
        Column(modifier = Modifier.fillMaxSize()) {
            // Header with back button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleBackButton(onClick = { showingSection = null })
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                Text(
                    text = section.label,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Box(modifier = Modifier.weight(1f)) {
                SectionContent(
                    preguntandoPorLaCaja = preguntandoPorLaCaja,
                    section = section,
                    viewModel = viewModel,
                    onOpenDrawer = { showOpenSheet = true },
                    onPayIn = { showPayInSheet = true },
                    onPayOut = { viewModel.tocarRetiro() },
                    onCloseDrawer = onCerrarCaja,
                    onSessionTap = { session -> onVerCorte(CorteALaVista(session.id)) },
                )
            }
        }
    } else {
        // Section list
        Column(modifier = Modifier.fillMaxSize()) {
            // Header with back button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.md,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleBackButton(onClick = onDismiss)
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
                Text(
                    text = "Caja",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                CashDrawerSection.entries.forEach { section ->
                    SectionRow(
                        section = section,
                        isSelected = false,
                        onClick = {
                            viewModel.selectSection(section)
                            showingSection = section
                        },
                    )
                }
            }
        }
    }

    // Sheets
    if (showOpenSheet) {
        SinPonerseAlDia(viewModel)
        AbrirCajaDesdeCaja(viewModel, onCerrar = { showOpenSheet = false })
    }

    if (showPayInSheet) {
        SinPonerseAlDia(viewModel)
        PayInOutSheet(
            isPayIn = true,
            onConfirm = { amountCents, note ->
                // Dos toques antes de que la hoja se vaya son UNA entrada: el segundo ya la encuentra cerrada.
                if (showPayInSheet) viewModel.addPayIn(amountCents, note)
                showPayInSheet = false
            },
            onDismiss = { showPayInSheet = false },
        )
    }

    RetiroDeCaja(viewModel)

    // Resultado de imprimir el corte. Va aquí, al nivel de la pantalla, porque el
    // corte parcial se lanza desde la caja en curso — dentro del reporte no se
    // vería. Y va en diálogo, nunca en Toast: en la Sunmi el Toast queda detrás de
    // la pantalla del cliente y el cajero no sabría si imprimió.
    PrintCorteResultDialog(viewModel)
}

// MARK: - Section Row

@Composable
private fun SectionRow(
    section: CashDrawerSection,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val bgColor = if (isSelected) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left border bar for selected state
        if (isSelected) {
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(48.dp)
                    .background(MaterialTheme.colorScheme.primary),
            )
        }

        Text(
            text = section.label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isSelected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier
                .weight(1f)
                .padding(
                    horizontal = if (isSelected) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.md,
                ),
        )
    }
}

// MARK: - Section Content Dispatcher

@Composable
private fun SectionContent(
    section: CashDrawerSection,
    viewModel: CashDrawerViewModel,
    onOpenDrawer: () -> Unit,
    onPayIn: () -> Unit,
    onPayOut: () -> Unit,
    onCloseDrawer: () -> Unit,
    onSessionTap: (CashDrawerSessionEntity) -> Unit = {},
    preguntandoPorLaCaja: Boolean,
) {
    when (section) {
        CashDrawerSection.CURRENT -> CurrentDrawerContent(
            preguntandoPorLaCaja = preguntandoPorLaCaja,
            viewModel = viewModel,
            onOpenDrawer = onOpenDrawer,
            onPayIn = onPayIn,
            onPayOut = onPayOut,
            onCloseDrawer = onCloseDrawer,
        )
        CashDrawerSection.HISTORY -> HistoryContent(
            viewModel = viewModel,
            onSessionTap = onSessionTap,
        )
    }
}

// MARK: - Current Drawer Content

@Composable
private fun CurrentDrawerContent(
    viewModel: CashDrawerViewModel,
    onOpenDrawer: () -> Unit,
    onPayIn: () -> Unit,
    onPayOut: () -> Unit,
    onCloseDrawer: () -> Unit,
    preguntandoPorLaCaja: Boolean,
) {
    val session by viewModel.currentSession.collectAsState()
    val cajaLeida by viewModel.cajaLeida.collectAsState()
    val events by viewModel.events.collectAsState()
    val expectedCents by viewModel.expectedAmountCents.collectAsState()
    val isPrintingCorte by viewModel.isPrintingCorte.collectAsState()
    val reimprimiendoRetiro by viewModel.reimprimiendoRetiro.collectAsState()
    val rechazadas by viewModel.rechazadas.collectAsState()
    val cajasAdoptadas by viewModel.cajasAdoptadas.collectAsState()
    val estadoDeLaApertura by viewModel.estadoDeLaApertura.collectAsState()
    val abriendoCaja by viewModel.abriendoCaja.collectAsState()
    // Corte PARCIAL en pantalla. Antes el botón sólo mandaba a imprimir: sin
    // impresora configurada —o con ella caída— no había forma de ver cómo iba la
    // caja a media jornada, que es justo para lo que sirve.
    var showPartialReport by remember { mutableStateOf(false) }

    val partialSession = session
    if (showPartialReport && partialSession != null) {
        SinPonerseAlDia(viewModel)
        // hz:nube0000:na12fc7f: sólo el desglose de ESTE parcial; mientras no llega, «Consultando…».
        val corteParcial = llaveDelCorte(partialSession)
        val desgloses by viewModel.desgloses.collectAsState()
        val propioDelParcial = desgloses[corteParcial]
        val confirmado by viewModel.confirmadoConServidor.collectAsState()
        LaunchedEffect(partialSession.id) {
            // El corte parcial también pregunta al servidor: sin eso enseña el esperado sin el
            // reembolso o la venta de la terminal que sólo él conoce.
            viewModel.alEntrar()
            viewModel.cargarParcial(partialSession)
        }
        val categorias by viewModel.categorias.collectAsState()
        // D68 #13: lo mismo en el corte parcial.
        val enLineaDelParcial by viewModel.enLinea.collectAsState()
        LaunchedEffect(partialSession.id, enLineaDelParcial) {
            if (enLineaDelParcial) viewModel.recargarParcialSiFalta(partialSession)
        }
        DailyReportView(
            session = partialSession,
            events = events,
            venueName = viewModel.venueName,
            tenderBreakdown = propioDelParcial?.filas,
            cargandoDesglose = estaConsultando(propioDelParcial),
            isPartial = true,
            showExpected = viewModel.puedeVerEsperado,
            isPrinting = isPrintingCorte,
            onRetryBreakdown = { viewModel.cargarParcial(partialSession) },
            sinConfirmar = !confirmado,
            ventasPorCategoria = categorias[corteParcial] ?: VentasPorCategoria.Consultando,
            onRetryCategorias = { viewModel.cargarParcial(partialSession) },
            onPrint = { viewModel.printPartialCorte(partialSession, events) },
            onDismiss = { showPartialReport = false },
        )
        return
    }

    // 🔴 EN COLUMNA, no sueltos. El padre de esta pantalla es un `Box`, así que dos composables
    // hermanos se DIBUJAN ENCIMA uno del otro: el aviso salía tapando el encabezado "Caja abierta"
    // y su propio texto quedaba ilegible. Sólo se ve corriéndolo en el aparato — el compilador y
    // las pruebas dan por bueno un layout que se pisa a sí mismo.
    Column(modifier = Modifier.fillMaxSize()) {
    // 🔴 Antes que nada: si hay dinero que el servidor RECHAZÓ, se dice. Va arriba de todo y
    // no se puede ignorar sin tocarlo — es la diferencia entre un faltante explicado y uno que
    // nadie sabe de dónde salió.
    if (rechazadas.isNotEmpty()) {
        AvisoDeMovimientosRechazados(
            rechazadas = rechazadas,
            onDescartar = { viewModel.descartarRechazada(it) },
            onReintentar = { viewModel.reintentarApertura(it) },
        )
    }

    // 🔴 Y si esta caja se ADOPTÓ del servidor en vez de abrirse, también se dice: el fondo que el
    // cajero contó no quedó registrado en ninguna parte (hallazgo I1).
    if (cajasAdoptadas.isNotEmpty()) {
        AvisoDeCajaAdoptada(
            cajas = cajasAdoptadas,
            onDescartar = { viewModel.descartarAvisoDeAdopcion(it) },
        )
    }

    if (session == null && !abriendoCaja && (!cajaLeida || preguntandoPorLaCaja)) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = "Cargando la caja…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    } else if (session == null) {
        // Empty state
        // M2: con el aparato en «Ninguna» no se ofrece «Abrir caja» (abriría la principal en el servidor y aquí no se vería).
        EmptyDrawerState(onOpenDrawer = onOpenDrawer.takeUnless { viewModel.aparatoEnNinguna }, abriendo = abriendoCaja)
    } else {
        // Open drawer view
        OpenDrawerContent(
            session = session!!,
            porSincronizar = estadoDeLaApertura == EstadoDeLaApertura.PENDIENTE,
            events = events,
            expectedCents = expectedCents,
            cashSalesCents = viewModel.cashSalesTotal(),
            redondeoCents = viewModel.redondeoALaVista(),
            payInsCents = viewModel.payInsTotal(),
            payOutsCents = viewModel.payOutsTotal(),
            onPayIn = onPayIn,
            onPayOut = onPayOut,
            onCloseDrawer = onCloseDrawer,
            isPrintingCorte = isPrintingCorte,
            onPrintPartial = { showPartialReport = true },
            showExpected = viewModel.puedeVerEsperado,
            onReimprimirRetiro = viewModel::reimprimirRetiro,
            reimprimiendoRetiro = reimprimiendoRetiro,
            onImprimirApertura = viewModel::imprimirApertura,
            imprimiendoApertura = viewModel.imprimiendoApertura.collectAsState().value,
        )
    }
    }
}

// MARK: - Empty State

@Composable
private fun EmptyDrawerState(onOpenDrawer: (() -> Unit)?, abriendo: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(AvoqadoTheme.spacing.xxxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Inventory2,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
        Text(
            text = if (abriendo) "Abriendo caja…" else "No hay caja abierta",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
        Text(
            text = if (onOpenDrawer == null) {
                "Este aparato está en «Ninguna»: no pide caja; su efectivo sólo sale en «Cierre del día»."
            } else {
                "Abre la caja para comenzar a registrar movimientos de efectivo."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (onOpenDrawer != null) {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
            Button(
                onClick = onOpenDrawer,
                enabled = !abriendo,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.height(48.dp),
            ) {
                Text(
                    text = if (abriendo) "Abriendo…" else "Abrir caja",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/**
 * Cuatro piezas en una fila, o 2×2 si no caben: en la OrderPAD vertical (~500 dp) y en la tablet vertical
 * (el panel izquierdo le quita 280 dp) partían la palabra o la cifra («Ingre/so», «$600./00»). Igual que iOS.
 * 520 dp a tamaño de letra normal deja ~10 dp de aire por botón.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilaDeCuatro(content: @Composable FlowRowScope.(enDosFilas: Boolean) -> Unit) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val enDosFilas = maxWidth < 520.dp * LocalDensity.current.fontScale
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
            maxItemsInEachRow = if (enDosFilas) 2 else 4,
        ) {
            content(enDosFilas)
        }
    }
}

// MARK: - Open Drawer Content

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OpenDrawerContent(
    session: CashDrawerSessionEntity,
    porSincronizar: Boolean,
    events: List<CashDrawerEventEntity>,
    expectedCents: Int,
    cashSalesCents: Int,
    /** Redondeo de efectivo de la caja (null = no se enseña: sin permiso de ver el esperado, o 0). */
    redondeoCents: Int? = null,
    payInsCents: Int,
    payOutsCents: Int,
    onPayIn: () -> Unit,
    onPayOut: () -> Unit,
    onCloseDrawer: () -> Unit,
    isPrintingCorte: Boolean = false,
    onPrintPartial: () -> Unit = {},
    showExpected: Boolean = true,
    onReimprimirRetiro: (CashDrawerEventEntity) -> Unit = {},
    reimprimiendoRetiro: Boolean = false,
    onImprimirApertura: () -> Unit,
    imprimiendoApertura: Boolean,
) {
    // En orden del más nuevo al más viejo por la hora que enseña cada renglón (hz:ddb06eb6:D2), sin la apertura.
    val displayEvents = remember(events) {
        events.filter { it.type != CashDrawerEventType.OPEN.name }.reversed().sortedByDescending { it.horaQueSeEnsena }
    }

    // Lo normal es que confirme en un instante: se dice sólo si tarda, para que no parpadee (hz:8095744c:D10).
    // Cuenta desde que se abrió: al volver a Caja no empieza otra vez.
    val yaTardo by produceState(initialValue = faltaParaDecirPorSincronizar(session.openedAt) == 0L, session.openedAt) {
        delay(faltaParaDecirPorSincronizar(session.openedAt))
        value = true
    }

    // hz:14c40593:D16: sólo existen las filas que caben. Con todas en una columna, miles de ventas congelaban la tableta.
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(AvoqadoTheme.spacing.lg),
    ) {
        item {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Expected amount header — sólo para quien tiene el permiso de back-office de turnos.
                // Conteo CIEGO (P1 Codex 27-ago): un cajero que ve el esperado todo el día no cuenta a ciegas.
                // Apagado se VE y se EXPLICA, nunca desaparece en silencio.
                if (showExpected) {
                    Text(
                        text = "Efectivo esperado",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = formatCurrency(expectedCents),
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                } else {
                    Text(
                        text = "Caja abierta",
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Conteo ciego: el efectivo esperado se revela al cerrar la caja.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                // Opened info
                val openedDisplay = remember(session.openedAt) {
                    com.avoqado.pos.core.util.VenueDateTimeFormatter.SPANISH_MX
                        .let { locale ->
                            java.time.Instant.ofEpochMilli(session.openedAt)
                                .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
                                .format(java.time.format.DateTimeFormatter.ofPattern("dd MMM, HH:mm", locale))
                        }
                }
                RenglonDeApertura(
                    texto = lineaDeApertura(openedDisplay, session.openedByName, session.deviceName, porSincronizar && yaTardo),
                    imprimiendo = imprimiendoApertura,
                    onImprimir = onImprimirApertura,
                )

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

                // Summary cards row
                FilaDeCuatro { _ ->
                    SummaryCard(
                        label = "Monto inicial",
                        amountCents = session.startingAmountCents,
                        modifier = Modifier.weight(1f),
                    )
                    // Conteo ciego: con las ventas a la vista se reconstruye el esperado (fondo + ventas + ingresos − egresos).
                    if (showExpected) {
                        SummaryCard(
                            label = "Ventas",
                            amountCents = cashSalesCents,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    SummaryCard(
                        label = "Entradas",
                        amountCents = payInsCents,
                        modifier = Modifier.weight(1f),
                    )
                    SummaryCard(
                        label = "Retiros",
                        amountCents = payOutsCents,
                        modifier = Modifier.weight(1f),
                    )
                }

                if (showExpected && redondeoCents != null) {
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        text = "Redondeo de efectivo ${com.avoqado.pos.payment.domain.importeDeRedondeo(redondeoCents)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

                // Action buttons
                FilaDeCuatro { enDosFilas ->
                    val rellenoDeBoton = PaddingValues(horizontal = AvoqadoTheme.spacing.md)
                    Button(
                        onClick = onPayIn,
                        shape = RoundedCornerShape(50),
                        contentPadding = rellenoDeBoton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xxs))
                        Text(
                            text = "Entrada",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Button(
                        onClick = onPayOut,
                        shape = RoundedCornerShape(50),
                        contentPadding = rellenoDeBoton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Remove,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xxs))
                        Text(
                            text = "Retiro",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // Corte PARCIAL: revisar el turno a media jornada sin cerrar la caja.
                    // Antes la única forma de ver un corte era CERRANDO, o sea que para
                    // saber cómo iba el turno había que terminarlo.
                    Button(
                        onClick = onPrintPartial,
                        enabled = !isPrintingCorte,
                        shape = RoundedCornerShape(50),
                        contentPadding = rellenoDeBoton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ),
                        modifier = Modifier
                            .weight(if (enDosFilas) 1f else 1.4f)
                            .height(44.dp),
                    ) {
                        Text(
                            text = if (isPrintingCorte) "Imprimiendo…" else "Corte parcial",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Button(
                        onClick = onCloseDrawer,
                        shape = RoundedCornerShape(50),
                        contentPadding = rellenoDeBoton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Error.copy(alpha = 0.1f),
                            contentColor = Error,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Text(
                            text = "Cerrar caja",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

                // Events list
                if (events.isNotEmpty()) {
                    Text(
                        text = "Movimientos",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                    if (!showExpected) {
                        Text(
                            text = "Las ventas en efectivo salen sin importe. El total se revela al cerrar la caja.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (displayEvents.isEmpty()) {
                        // Sin esto quedaba el título "Movimientos" flotando sobre un hueco
                        // enorme, que se lee como si la pantalla estuviera a medio cargar.
                        Text(
                            text = "Todavía no hay movimientos. Los cobros en efectivo, entradas y retiros aparecerán aquí.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = AvoqadoTheme.spacing.md),
                        )
                    }
                }
            }
        }

        items(displayEvents, key = { it.id }) { event ->
            EventRow(
                event = event,
                importeOculto = CorteTicketBuilder.importeOculto(event, puedeVerEsperado = showExpected),
                // Sólo los retiros llevan papel (para las firmas): se reimprime el mismo, sin registrar nada.
                onReimprimir = if (event.type == CashDrawerEventType.PAY_OUT.name) { { onReimprimirRetiro(event) } } else null,
                reimprimiendo = reimprimiendoRetiro,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

// MARK: - Summary Card

@Composable
private fun SummaryCard(
    label: String,
    amountCents: Int,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
    ) {
        Column(
            modifier = Modifier.padding(AvoqadoTheme.spacing.md),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
            Text(
                text = formatCurrency(amountCents),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

// MARK: - Event Row

/**
 * hz:a41e2e94:D38: en los movimientos, lo que la cajera saca con el botón es un «Retiro»; lo que escribe el SERVIDOR al reembolsar en
 * efectivo llega también como salida, con la nota «Reembolso: …» ([CorteTicketBuilder.PREFIJO_REEMBOLSO]), y no es un retiro.
 */
internal fun nombreDeLaSalida(note: String?): String =
    if (note?.startsWith(CorteTicketBuilder.PREFIJO_REEMBOLSO) == true) "Reembolso en efectivo" else "Retiro de efectivo"

@Composable
private fun EventRow(
    event: CashDrawerEventEntity,
    importeOculto: Boolean,
    onReimprimir: (() -> Unit)? = null,
    reimprimiendo: Boolean = false,
) {
    // Con el día si se cobró otro día que el que subió, igual que «Llegó después».
    val timeText = remember(event.horaQueSeEnsena, event.createdAt) { LlegoDespues.horaDelCobro(event.horaQueSeEnsena, event.createdAt) }

    val (label, color, sign) = when (event.type) {
        CashDrawerEventType.CASH_SALE.name -> Triple("Venta en efectivo", Success, "+")
        CashDrawerEventType.PAY_IN.name -> Triple("Entrada de efectivo", Success, "+")
        CashDrawerEventType.PAY_OUT.name -> Triple(nombreDeLaSalida(event.note), Error, "-")
        CashDrawerEventType.CLOSE.name -> Triple("Cierre de caja", MaterialTheme.colorScheme.onSurface, "")
        CashDrawerEventType.PAY_IN_NO_REGISTRADA.name -> Triple("Entrada no registrada", MaterialTheme.colorScheme.onSurfaceVariant, "")
        CashDrawerEventType.PAY_OUT_NO_REGISTRADO.name -> Triple("Retiro no registrado", MaterialTheme.colorScheme.onSurfaceVariant, "")
        else -> Triple("Apertura", MaterialTheme.colorScheme.onSurface, "")
    }
    // hz:da5edf63:D1: el servidor lo rechazó. Se ve, pero no suma ni resta.
    val noCuenta = event.type == CashDrawerEventType.PAY_IN_NO_REGISTRADA.name || event.type == CashDrawerEventType.PAY_OUT_NO_REGISTRADO.name

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (noCuenta) color else MaterialTheme.colorScheme.onSurface,
            )
            if (noCuenta) {
                Text(
                    text = "El servidor no lo aceptó: no cuenta en esta caja.",
                    style = MaterialTheme.typography.bodySmall,
                    color = color,
                )
            }
            if (!event.note.isNullOrBlank()) {
                Text(
                    text = event.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = "$timeText - ${event.staffName}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (importeOculto) {
            Text(
                text = CierreDelDiaPorCaja.SE_REVELA,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                // Con la letra más grande del teléfono se parte en dos renglones en vez de aplastar el nombre.
                modifier = Modifier.widthIn(max = 170.dp),
            )
        } else {
            Text(
                text = "$sign${formatCurrency(event.amountCents)}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = color,
                textDecoration = if (noCuenta) TextDecoration.LineThrough else null,
            )
        }
        if (onReimprimir != null) {
            IconButton(onClick = onReimprimir, enabled = !reimprimiendo) {
                Icon(imageVector = Icons.Filled.Print, contentDescription = "Reimprimir retiro")
            }
        }
    }
}

// MARK: - History Content

@Composable
private fun HistoryContent(
    viewModel: CashDrawerViewModel,
    onSessionTap: (CashDrawerSessionEntity) -> Unit = {},
) {
    // Codex llave r4: cada tarjeta dice lo mismo que su corte (la misma regla), y la lista se actualiza sola.
    val historial = remember { viewModel.historial() }
    val closedSessions = historial.collectAsState(initial = null).value ?: return

    if (closedSessions.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(AvoqadoTheme.spacing.xxxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Inventory2,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
            Text(
                text = "Sin historial",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                text = "Aquí aparecerán los cortes de caja.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    } else {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(AvoqadoTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            items(closedSessions) { cerrada ->
                ClosedSessionCard(
                    session = cerrada.caja,
                    textoSinConteo = cerrada.estado.textoSinConteo,
                    conteoNoGuardado = cerrada.estado.conteoNoGuardado,
                    sinConfirmar = cerrada.estado.porConfirmar,
                    noRegistrada = cerrada.estado.noRegistrada,
                    onClick = { onSessionTap(cerrada.caja) },
                )
            }
        }
    }
}

// MARK: - Closed Session Card

@Composable
private fun ClosedSessionCard(
    session: CashDrawerSessionEntity,
    textoSinConteo: String = com.avoqado.pos.cashdrawer.data.CorteTicketBuilder.SIN_CONTEO,
    /** Codex llave r3 #6: bajo el conteo oficial de una caja que contó este aparato y cerró otro. */
    conteoNoGuardado: String? = null,
    /** D2: su cierre sigue en la cola (cerrado sin internet). */
    sinConfirmar: Boolean = false,
    /** hz:ae1ef5f1:D7: el SERVIDOR no conoce esta caja: lo dice en lugar de la diferencia. */
    noRegistrada: Boolean = false,
    onClick: () -> Unit = {},
) {
    val closedAtMillis = session.closedAt ?: session.openedAt
    val sessionDateText = remember(closedAtMillis) {
        java.time.Instant.ofEpochMilli(closedAtMillis)
            .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
            .format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm", Locale("es", "MX")))
    }

    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
    ) {
        Column(
            modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
        ) {
            // Date and who closed
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = sessionDateText,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = session.closedByName ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            // Amounts row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        text = "Monto inicial",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = formatCurrency(session.startingAmountCents),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "Conteo real",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        // Cerrada por otro aparato sin conteo aquí: nunca «$0.00» (hz:de3ca3e4:D1).
                        text = session.actualAmountCents?.let(::formatCurrency) ?: textoSinConteo,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            if (session.actualAmountCents != null && conteoNoGuardado != null) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                Text(
                    text = conteoNoGuardado,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.End,
                )
            }

            if (noRegistrada) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = com.avoqado.pos.cashdrawer.data.CorteTicketBuilder.CAJA_NO_REGISTRADA,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.End,
                )
            }

            // Over/short
            val overShort = if (session.actualAmountCents == null || noRegistrada) 0 else session.overShortCents ?: 0
            if (overShort != 0) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                // D2 (Codex r1 #4): un cierre que no ha subido no acusa sobrante ni faltante (faltan los cobros de otras tablets).
                val overShortLabel = com.avoqado.pos.cashdrawer.data.CorteTicketBuilder.etiquetaDeDiferencia(overShort, sinConfirmar)
                val overShortColor = when {
                    sinConfirmar -> MaterialTheme.colorScheme.onSurfaceVariant
                    overShort > 0 -> Success
                    else -> Error
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(
                        text = "$overShortLabel: " + (if (sinConfirmar) (if (overShort > 0) "+" else "-") else "") +
                            formatCurrency(kotlin.math.abs(overShort)),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = overShortColor,
                    )
                }
            }

            // Note
            if (!session.closingNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = session.closingNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// MARK: - Helpers

/** `-12900` → `"-$129.00"`: el signo va ANTES del símbolo (`formatMoneyFromCents`). */
fun formatCurrency(cents: Int): String = com.avoqado.pos.core.util.formatMoneyFromCents(cents)

/**
 * "Quién lo abrió y desde qué aparato" (Task 6, plan turno-de-caja fase 2-3). `openedByName` y
 * `deviceName` ya viven en [CashDrawerSessionEntity] — la sesión local los llena de fábrica al
 * abrir la caja, ANTES de tocar la red, así que el dato es correcto incluso en la fila provisional
 * que nace sin conexión. `deviceName` puede llegar `null` o en blanco desde un server viejo: se
 * degrada mostrando sólo el nombre, nunca "· null" ni un punto medio suelto.
 */
private const val MS_PARA_DECIR_POR_SINCRONIZAR = 3_000L

/** Si le atrasaron la hora al aparato, la caja «abrió en el futuro»: se dice de inmediato, en vez de volver a esperar en cada regreso. */
internal fun faltaParaDecirPorSincronizar(abiertaEn: Long, ahora: Long = System.currentTimeMillis()): Long =
    if (ahora < abiertaEn) 0 else (abiertaEn + MS_PARA_DECIR_POR_SINCRONIZAR - ahora).coerceAtLeast(0)

/**
 * 🔴 La línea completa, para que «por» no quede colgando (P3 #11 de la auditoría de apps).
 *
 * `formatOpenedBy` ya degradaba bien, pero el renglón que la envolvía imprimía «Abierta {fecha}
 * por {resultado}» pasara lo que pasara: con el nombre vacío quedaba «Abierta … por SM-X133» (el
 * aparato haciéndose pasar por persona) y con los dos vacíos, «Abierta … por » a secas. Armar la
 * línea entera aquí es lo que permite omitir el «por» cuando no hay a quién nombrar.
 *
 * [porSincronizar] (hz:8095744c:D10): la cola sabe que el SERVIDOR no ha confirmado la apertura, no si hay internet. Antes una banda decía
 * «Caja abierta sin conexión» y salía con internet, con la apertura en camino. Lo demás lo dice la banda de arriba: «Sin conexión» si no
 * hay red y [com.avoqado.pos.cashdrawer.data.textoDeCobrosRetenidos] si con red no llegó.
 */
internal fun lineaDeApertura(fecha: String, openedByName: String, deviceName: String?, porSincronizar: Boolean): String {
    val quien = formatOpenedBy(openedByName, deviceName)
    val linea = when {
        quien.isEmpty() -> "Abierta $fecha"
        openedByName.isBlank() -> "Abierta $fecha · $quien"
        else -> "Abierta $fecha por $quien"
    }
    return if (porSincronizar) "$linea · Por sincronizar" else linea
}

internal fun formatOpenedBy(openedByName: String, deviceName: String?): String =
    listOfNotNull(
        openedByName.trim().takeIf { it.isNotEmpty() },
        deviceName?.trim()?.takeIf { it.isNotEmpty() },
    ).joinToString(" · ")

@Composable
private fun PrintCorteResultDialog(viewModel: CashDrawerViewModel) {
    val printResult by viewModel.printCorteResult.collectAsState()
    printResult?.let { r ->
        val (titulo, texto) = when (r) {
            is CashDrawerViewModel.PrintCorteResult.Success ->
                if (r.wasPartial) {
                    "Corte parcial impreso" to
                        "Salió en la impresora de tickets. La caja sigue abierta: " +
                        "el corte definitivo se genera al cerrarla."
                } else {
                    "Corte impreso" to "El corte salió en la impresora de tickets."
                }
            is CashDrawerViewModel.PrintCorteResult.Failure ->
                "No se imprimió el corte" to r.reason
        }
        AvoqadoDialog(
            title = titulo,
            description = texto,
            onDismiss = { viewModel.clearPrintCorteResult() },
            actionButton = {
                PrimaryButton(text = "Entendido", onClick = { viewModel.clearPrintCorteResult() })
            },
            content = {},
        )
    }
}


/**
 * 🔴 El aviso que evita un faltante inexplicable.
 *
 * Un ingreso o retiro que el servidor rechazó de plano (monto inválido, caja de otro negocio,
 * permiso revocado) YA ocurrió en el cajón físico: el dinero se movió. Descartarlo en silencio
 * —que es lo que se hacía— dejaba al cajero cerrando con una diferencia que no podía explicar,
 * y al dueño con un arqueo que no cuadra sin causa visible.
 *
 * Dice CUÁNTO, de QUÉ tipo, y POR QUÉ lo rechazó el servidor. El botón no "arregla" nada: sólo
 * reconoce que ya se vio, porque corregirlo es un movimiento nuevo que alguien tiene que hacer
 * a conciencia.
 *
 * 🔴 **Una APERTURA es el caso contrario y por eso ofrece «Reintentar», no «Ya lo vi»** (hallazgo
 * I4): ahí no se movió dinero en el cajón —«anótalo antes de cerrar» sería falso— y descartarla
 * dejaba la caja en un limbo sin salida: sus movimientos darían 404 para siempre y su cierre queda
 * bloqueado, sin ninguna forma de volver a intentar la apertura desde la pantalla.
 */
@Composable
private fun AvisoDeMovimientosRechazados(
    rechazadas: List<CashDrawerRepository.OperacionRechazada>,
    onDescartar: (CashDrawerRepository.OperacionRechazada) -> Unit,
    onReintentar: (CashDrawerRepository.OperacionRechazada) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(AvoqadoTheme.spacing.lg)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        val (titulo, explicacion) = encabezadoDeRechazos(rechazadas.map { it.kind })
        Text(
            text = titulo,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
        Text(
            text = explicacion,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
        rechazadas.forEach { op ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${etiquetaDeOperacion(op.kind)} · ${formatCurrency(op.amountCents)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Text(
                        text = op.motivo,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
                if (op.kind == "OPEN") {
                    TextButton(onClick = { onReintentar(op) }) {
                        Text(text = "Reintentar", color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                } else {
                    TextButton(onClick = { onDescartar(op) }) {
                        Text(text = "Ya lo vi", color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
        }
    }
}

/**
 * 🔴 EL ENCABEZADO HABLA DEL TIPO DEL PRIMER RECHAZO PENDIENTE, Y CUENTA SÓLO LOS SUYOS (N5).
 *
 * Con una APERTURA y un retiro rechazados a la vez, `soloAperturas` era `false` y el aviso volvía
 * a decir «El dinero ya se movió en el cajón» — falso para el renglón de la apertura, que es justo
 * el copy que I4 vino a corregir. Y contar los dos habría producido «2 cajas no se registraron»,
 * una mentira nueva en la otra dirección: se cuentan sólo los del tipo del que manda.
 *
 * Con una sola clase de rechazo el resultado es idéntico al de antes (regresión fijada en prueba).
 */
internal fun encabezadoDeRechazos(kinds: List<String>): Pair<String, String> {
    val primeroEsApertura = kinds.firstOrNull() == "OPEN"
    val cuantos = kinds.count { (it == "OPEN") == primeroEsApertura }
    return tituloDeRechazos(cuantos, primeroEsApertura) to explicacionDeRechazos(kinds.filter { (it == "OPEN") == primeroEsApertura })
}

/**
 * 🔴 El encabezado del aviso no puede hablar de «movimientos» cuando lo único rechazado es una
 * APERTURA: ahí no se movió dinero en el cajón. Puro texto, para poder probarlo sin pantalla.
 */
internal fun tituloDeRechazos(cuantos: Int, soloAperturas: Boolean): String = when {
    soloAperturas && cuantos == 1 -> "La caja no se registró en el servidor"
    soloAperturas -> "$cuantos cajas no se registraron en el servidor"
    cuantos == 1 -> "Un movimiento no se registró"
    else -> "$cuantos movimientos no se registraron"
}

/**
 * hz:da5edf63:D1: dice que NO cuenta y qué va a pasar en el corte, que es lo que la cajera puede anotar. Sólo habla de lo que sobra o
 * falta por ESE movimiento, nunca del esperado (conteo ciego). Y nunca de «esta caja»: la tarjeta junta los rechazos de la sucursal, y
 * uno puede ser de la caja anterior (Codex r1 #6).
 */
internal fun explicacionDeRechazos(kinds: List<String>): String = when {
    kinds.all { it == "OPEN" } ->
        "El servidor no aceptó la apertura de esta caja. Sus cobros van a quedar fuera de la caja: " +
            "toca Reintentar, y si sigue fallando avísale a tu administrador antes de seguir cobrando."
    kinds.all { it == "PAY_IN" } ->
        "El servidor no lo aceptó, así que no cuenta en el corte. Si ya metiste ese dinero al cajón, en ese corte te va a sobrar: anótalo."
    kinds.all { it == "PAY_OUT" } ->
        "El servidor no lo aceptó, así que no cuenta en el corte. Si ya sacaste ese dinero del cajón, en ese corte te va a faltar: anótalo."
    kinds.all { it == "PAY_IN" || it == "PAY_OUT" } ->
        "El servidor no los aceptó, así que no cuentan en el corte. Si ya moviste ese dinero en el cajón, en ese corte te va a sobrar o a faltar: anótalo."
    else -> "El dinero ya se movió en el cajón, pero el servidor no lo aceptó. Anótalo antes de cerrar la caja."
}

/**
 * 🔴 EL AVISO DE QUE ESTA CAJA ES DE OTRO (hallazgo I1).
 *
 * El servidor liga en vez de rebotar cuando ya hay un turno abierto, y **nunca pisa el fondo de lo
 * que ya estaba**: el cajero que contó $2,000 se queda operando sobre una caja de $500 y sólo se
 * entera al cerrar, como un sobrante de $1,500 sin explicación. Es ámbar, no rojo: no es un error
 * —el dinero está donde debe— pero tiene que decirse, y persiste hasta que él lo cierre.
 *
 * No se crea ningún movimiento automáticamente: meter el fondo local como un ingreso sería
 * inventar dinero que nadie autorizó.
 */
@Composable
private fun AvisoDeCajaAdoptada(
    cajas: List<CashDrawerRepository.CajaAdoptada>,
    onDescartar: (CashDrawerRepository.CajaAdoptada) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(AvoqadoTheme.spacing.lg)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .background(MaterialTheme.colorScheme.tertiaryContainer)
            .padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Text(
            text = "Esta caja ya estaba abierta",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
        )
        cajas.forEach { caja ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    modifier = Modifier.weight(1f),
                    text = textoDeAdopcion(
                        quien = caja.openedByName,
                        hora = horaDelVenue(caja.openedAtMillis),
                        fondoServidorCents = caja.fondoServidorCents,
                        fondoLocalCents = caja.fondoLocalCents,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                TextButton(onClick = { onDescartar(caja) }) {
                    Text(text = "Entendido", color = MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
        }
    }
}

/** La hora en el reloj del NEGOCIO, no en el del aparato (regla del workspace). */
private fun horaDelVenue(millis: Long): String =
    java.time.Instant.ofEpochMilli(millis)
        .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale("es", "MX")))

private fun etiquetaDeOperacion(kind: String): String = when (kind) {
    "OPEN" -> "Apertura de caja"
    "PAY_IN" -> "Entrada de efectivo"
    "PAY_OUT" -> "Retiro de efectivo"
    "CLOSE" -> "Cierre de caja"
    else -> kind
}
