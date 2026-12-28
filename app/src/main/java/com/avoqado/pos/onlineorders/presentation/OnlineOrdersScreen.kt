package com.avoqado.pos.onlineorders.presentation

import com.avoqado.pos.core.util.rememberAlGirar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import com.avoqado.pos.bloqueo.PantallaDelPos
import com.avoqado.pos.designsystem.components.AvoqadoAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PantallaPrendida
import com.avoqado.pos.designsystem.components.sinElegirseConTab
import com.avoqado.pos.designsystem.components.sinTeclasDetrasDelCobro
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.onlineorders.domain.ListaPorCobrar
import com.avoqado.pos.onlineorders.domain.OnlineOrder
import com.avoqado.pos.onlineorders.domain.PedidoPorCobrar
import com.avoqado.pos.payment.domain.OrigenDelCobro
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.payment.presentation.PaymentFlowScreen
import com.avoqado.pos.payment.presentation.PaymentFlowViewModel
import java.time.Instant
import kotlinx.coroutines.delay

/**
 * El sondeo de la bandeja vive MIENTRAS la pantalla está a la vista (`STARTED`), no mientras exista la composición: con la app en
 * segundo plano nadie mira. Fuera del Composable para poder probarlo.
 */
internal suspend fun OnlineOrdersViewModel.mientrasEsteALaVista(owner: LifecycleOwner) {
    owner.repeatOnLifecycle(Lifecycle.State.STARTED) { mientrasSeVe() }
}

/**
 * «Pedidos en línea»: cuatro secciones (Por aceptar · En preparación · Listos · Hoy) con las acciones de cada estado.
 * Pantalla completa dentro de «Más» (como Pedidos). Sin plan y sin pedidos abiertos es sólo el teaser.
 *
 * «Cobrar» (A5) abre AQUÍ MISMO el flujo de pago de siempre ([CobroDelPedido]), encima de la bandeja: efectivo (también sin
 * red: se guarda antes del POST y se sube solo) o terminal, contra la orden del pedido y nunca contra una mesa.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnlineOrdersScreen(
    onDismiss: () -> Unit,
    viewModel: OnlineOrdersViewModel = hiltViewModel(),
    planRequerido: String = "Pro",
) {
    val espacio = AvoqadoTheme.spacing
    // Rappi 2b: la lista guardada primero y una lectura con red, aunque la pantalla abra como teaser (descubre pedidos por cobrar).
    val porCobrar by viewModel.porCobrar.collectAsState()
    LaunchedEffect(viewModel) { viewModel.descubrirPorCobrar() }
    // Tienda híbrida: los folios guardados primero (sin red salen de ahí) y una lectura con red.
    LaunchedEffect(viewModel) { viewModel.descubrirPorPagar() }
    val folios by viewModel.porPagar.collectAsState()
    val errorFolios by viewModel.errorFolios.collectAsState()
    val leyendoFolios by viewModel.leyendoFolios.collectAsState()
    val busqueda by viewModel.busqueda.collectAsState()
    // A3: lo cobrado en efectivo en este aparato que la cola aún no sube se pinta en «Por entregar».
    val cobradosEnElAparato by viewModel.cobradosEnElAparato.collectAsState()
    // A5: y lo cobrado aquí con tarjeta que la lista todavía no cuenta.
    val cobradosConTarjeta by viewModel.cobradosConTarjeta.collectAsState()
    // R100: un folio con su acción ya hecha no vuelve con sus botones mientras la lista lo traiga igual que antes.
    val ocultos by viewModel.ocultos.collectAsState()
    // «Vence en N min» se recalcula solo aunque la lista no cambie.
    var ahora by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); ahora = Instant.now() } }
    // hz:a5bfc2b4:D1: «hoy» y «mañana» de una salida van con la hora del SERVIDOR.
    val desfaseDelServidorMs by viewModel.desfaseDelServidorMs.collectAsState()
    // Se relee en cada recomposición: deja de ser teaser en cuanto el descubrimiento encuentra pedidos por cobrar.
    @Suppress("UNUSED_EXPRESSION") porCobrar
    val teaser = viewModel.esTeaser
    val muestraTienda = viewModel.muestraTienda

    if (!teaser) {
        // 🔴 Sólo mientras se ve: cerrada la pantalla o con la app en segundo plano no se consulta (y no late la tienda).
        val owner = LocalLifecycleOwner.current
        LaunchedEffect(owner) { viewModel.mientrasEsteALaVista(owner) }
        // Una caja que atiende pedidos no se apaga sola.
        PantallaPrendida()
    }

    val secciones by viewModel.secciones.collectAsState()
    val sinConexion by viewModel.sinConexion.collectAsState()
    val pausadaSola by viewModel.pausadaSola.collectAsState()
    val aviso by viewModel.aviso.collectAsState()
    val ocupados by viewModel.ocupados.collectAsState()
    val hayMas by viewModel.hayMas.collectAsState()
    val cargandoMas by viewModel.cargandoMas.collectAsState()
    val hoyRecortado by viewModel.hoyRecortado.collectAsState()
    val cargando by viewModel.cargando.collectAsState()
    val leyoAlgunaVez by viewModel.leyoAlgunaVez.collectAsState()
    val noSePudoLeer by viewModel.noSePudoLeer.collectAsState()
    var pausando by remember { mutableStateOf(false) }
    val cobro by viewModel.cobroAbierto.collectAsState()
    var cobroAnteriorResuelto by remember { mutableStateOf<String?>(null) }
    val puedeActualizar = viewModel.puedeActualizar
    val puedeCancelar = viewModel.puedeCancelar
    // Permisos 4e-1 (hz:1c2e2347:D7): lo AUTORIZABLE se ve con el permiso o con el PIN de gerente prendido; «Reimprimir», «Cobrar» y
    // «Abrir y cobrar» siguen con los `puede…` de arriba. Lectura en ESTE ámbito, junto a `ocupados`: un 403 apaga «Ya llegó» y
    // «Cancelar pedido» (los `muestra…` leen los mismos `puede…`) y la tarjeta se recompone sin ellos.
    val muestraAcciones = viewModel.muestraAccionesDePedido
    val muestraCancelar = viewModel.muestraCancelar
    val muestraYaLlego = viewModel.muestraYaLlego
    val muestraYaLlegoPagado = viewModel.muestraYaLlegoPagado
    val muestraCancelarGuardado = viewModel.muestraCancelarGuardado
    val coincidenciasAlLlegar by viewModel.coincidenciasAlLlegar.collectAsState()
    val cambioDeTotal by viewModel.cambioDeTotal.collectAsState()
    // Las ventanas de toda la app («No tienes permiso», el PIN del gerente), el candado y otro cobro también tapan esta lista.
    val ventanasAbiertas by PantallaDelPos.ventanasAbiertas.collectAsState()
    val tapada by PantallaDelPos.tapada.collectAsState()
    val cobrando by PaymentOverlayState.isPaying.collectAsState()
    val dialogo = rememberDialogoDePedido()
    // La sección sale si el servidor la tiene (aunque haya algo guardado, un «no disponible» la esconde) y hay algo que decir.
    // D661: también mientras haya pagados en línea por abrir, aunque el negocio haya cambiado de modo (`seccionDeFoliosVisible`).
    // «Se prepara al llegar» también la abre (con sólo guardados `showTile` es falso): así el buscador y la sección se pintan.
    val seccionFolios = folios?.takeIf { seccionDeFoliosVisible(it) || seccionAlLlegarVisible(it) }
    // R2-6: un pagado en línea con el «confirmando» del SERVIDOR sigue «Cobrándose en otra caja…» hasta que una lectura buena diga dónde quedó.
    val cobrandoEnOtraCaja by viewModel.cobrandoEnOtraCaja.collectAsState()
    val foliosEnPantalla = remember(seccionFolios, cobradosEnElAparato, cobradosConTarjeta, ocultos, cobrandoEnOtraCaja) {
        seccionFolios?.let { conLoCobradoEnElAparato(sinLosYaAtendidos(it, ocultos), cobradosEnElAparato.keys + cobradosConTarjeta.keys) }
            ?.let { l -> l.copy(tarjetasPorAbrir = l.tarjetasPorAbrir.map { conCobrandoEnOtraCaja(it, cobrandoEnOtraCaja) }) }
    }
    // hz:24d26862:D5: lo que tapa la lista o la recorre desde arriba (una ventana, un aviso): al cambiar, sus botones vuelven a esperar.
    val encima = listOf(
        dialogo.tipo, dialogo.orderId, cambioDeTotal, pausando, cobro != null, cobroAnteriorResuelto, sinConexion, noSePudoLeer, pausadaSola, aviso,
        ventanasAbiertas, tapada, cobrando,
    )
    val lugarFolios = lugarDeLosFolios(foliosEnPantalla, coincidenciasAlLlegar, busqueda)

    Box(Modifier.fillMaxSize()) {
        // Con el cobro encima, Enter no oprime la bandeja tapada (hz:24d26862:D7).
        Surface(Modifier.fillMaxSize().sinTeclasDetrasDelCobro { cobro != null }, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = espacio.lg, vertical = espacio.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(TextosPedidosEnLinea.MENU, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!teaser && muestraTienda) {
                            OutlinedButton(onClick = { pausando = true }, enabled = !sinConexion, modifier = Modifier.testTag("pausar")) {
                                Text(TextosPedidosEnLinea.PAUSAR_TIENDA)
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.testTag("cerrar-pedidos")) {
                            Icon(Icons.Outlined.Close, contentDescription = TextosPedidosEnLinea.CERRAR)
                        }
                    }
                }

                if (teaser) {
                    Teaser(planRequerido)
                    return@Column
                }

                // Sin red = estado normal: texto neutro, nunca rojo de error.
                val mostrarFolios = seccionFolios != null || (folios == null && (errorFolios || leyendoFolios))
                // Un solo aviso: con folios dice además qué vuelve con la conexión.
                if (sinConexion) AvisoNeutro(if (seccionFolios != null) TextosPedidosEnLinea.SIN_CONEXION_FOLIOS else TextosPedidosEnLinea.SIN_CONEXION)
                if (noSePudoLeer) AvisoNeutro(TextosPedidosEnLinea.NO_SE_PUDO_LEER)
                // D662 parte 2: «Reanudar» es la misma pausa del piso (`online-orders:pause`, o el PIN del gerente si no lo tiene). Sin red
                // no se ofrece, igual que «Pausar pedidos» (Codex p2-r6 #5): el aviso se queda y el botón vuelve con la conexión.
                if (pausadaSola && !teaser && muestraTienda) {
                    AvisoNeutro(
                        TextosPedidosEnLinea.PAUSADA_SOLA,
                        accion = if (sinConexion) null else TextosPedidosEnLinea.REANUDAR,
                        onAccion = { viewModel.pausar(null) },
                    )
                }
                // «Ya llegó» sin confirmar también va aquí, con «Entendido»: el aviso dice qué hacer (la tarjeta sigue con su botón).
                aviso?.let { texto -> AvisoNeutro(texto, accion = TextosPedidosEnLinea.ENTENDIDO, onAccion = viewModel::cerrarAviso) }

                // Rappi 2b: la sección sale si el servidor la tiene y hay pedidos; sin tienda web, también vacía (con su texto).
                val reparto = porCobrar?.takeIf { it.disponible && viewModel.muestraReparto && (it.pedidos.isNotEmpty() || !muestraTienda) }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    if (reparto == null && !mostrarFolios && cargando && secciones.vacia) {
                        // Primera lectura: nada que mostrar todavía (el banner de sin conexión, si aplica, ya está arriba).
                        Text(
                            "…",
                            Modifier.padding(espacio.xl),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (reparto == null && !mostrarFolios && secciones.vacia) {
                        // «No hay pedidos» sólo dice la verdad tras una lectura buena; sin ella (sin red o fallo) basta el aviso de arriba.
                        if (leyoAlgunaVez) Text(
                            TextosPedidosEnLinea.SIN_PEDIDOS,
                            Modifier.padding(espacio.xl),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        ListaDeBandeja(
                            secciones = secciones,
                            sinConexion = sinConexion,
                            ocupados = ocupados,
                            hayMas = hayMas,
                            cargandoMas = cargandoMas,
                            hoyRecortado = hoyRecortado,
                            puedeActualizar = puedeActualizar,
                            puedeCancelar = puedeCancelar,
                            puedeCobrar = viewModel.puedeCobrar,
                            muestraAcciones = muestraAcciones,
                            muestraCancelar = muestraCancelar,
                            onPedirDialogo = dialogo::abrir,
                            onListo = viewModel::marcarListo,
                            onEntregado = viewModel::marcarEntregado,
                            onCobrar = viewModel::cobrar,
                            onReimprimir = viewModel::reimprimir,
                            onCargarMas = viewModel::cargarMas,
                            ahoraDelServidor = ahora.plusMillis(desfaseDelServidorMs),
                            claveAntes = when {
                                seccionFolios != null -> CLAVE_BUSCADOR_FOLIOS
                                mostrarFolios -> CLAVE_ERROR_FOLIOS // también la del «Leyendo folios…»
                                else -> null
                            },
                            lugarAntes = listOf(encima, lugarFolios, reparto?.pedidos?.map { it.orderId }),
                            foliosAntes = if (!mostrarFolios) null else {
                                {
                                    seccionesDeFolios(
                                        lista = foliosEnPantalla,
                                        error = errorFolios,
                                        leyendo = leyendoFolios,
                                        busqueda = busqueda,
                                        ahora = ahora,
                                        ahoraDelServidor = ahora.plusMillis(desfaseDelServidorMs),
                                        sinConexion = sinConexion,
                                        puedeActualizar = puedeActualizar,
                                        muestraAcciones = muestraAcciones,
                                        ocupados = ocupados,
                                        cargandoMas = cargandoMas,
                                        onBuscar = viewModel::buscarFolio,
                                        onListo = viewModel::marcarListo,
                                        onEntregado = viewModel::entregarFolio,
                                        onCargarMas = viewModel::cargarMasFolios,
                                        onReintentar = viewModel::reintentarFolios,
                                        cobradosEnElAparato = cobradosEnElAparato,
                                        cobradosConTarjeta = cobradosConTarjeta,
                                        puedeCobrar = viewModel.puedeCobrar && puedeActualizar,
                                        puedeCancelar = muestraCancelar,
                                        onCobrar = viewModel::cobrarFolio,
                                        onCancelar = { dialogo.abrir(it, TipoDeDialogo.CANCELAR_FOLIO) },
                                        onAbrirYCobrar = viewModel::abrirYCobrar,
                                        coincidenciasAlLlegar = coincidenciasAlLlegar,
                                        puedeYaLlego = muestraYaLlego,
                                        puedeYaLlegoPagado = muestraYaLlegoPagado,
                                        puedeCancelarGuardado = muestraCancelarGuardado,
                                        onYaLlego = viewModel::yaLlego,
                                        onCancelarGuardado = { g -> g.guardadoId?.let { dialogo.abrir(it, TipoDeDialogo.CANCELAR_GUARDADO) } },
                                        noSePudoLeer = noSePudoLeer,
                                        onPrepararYa = { dialogo.abrir(it, TipoDeDialogo.PREPARAR_YA) },
                                        encima = encima,
                                    )
                                }
                            },
                            claveTrasPorAceptar = if (reparto != null) "h-reparto" else null,
                            trasPorAceptar = reparto?.let { lista ->
                                {
                                    seccionDeReparto(
                                        reparto = lista,
                                        puedeCobrar = viewModel.puedeCobrar && puedeActualizar,
                                        ocupados = ocupados,
                                        cargandoMas = cargandoMas,
                                        sinConexion = sinConexion,
                                        onCobrar = viewModel::cobrarDeReparto,
                                        onCargarMas = viewModel::cargarMasPorCobrar,
                                        lugar = listOf(encima, lugarFolios, secciones.porAceptar.map { it.orderId }),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }

        // El cobro va ENCIMA de la bandeja (que sigue leyendo debajo). Uno a la vez; al cerrarse, la bandeja se relee.
        cobro?.let { abierto ->
            CobroDelPedido(
                cobro = abierto,
                onTerminado = viewModel::cobroTerminado,
                onCobroAnteriorResuelto = { cobroAnteriorResuelto = it },
            )
        }
    }

    cobroAnteriorResuelto?.let { mensaje ->
        // El MISMO ViewModel del cobro (mismo dueño de navegación), como en las mesas: cerrar el aviso lo reconoce.
        val cobroViewModel: PaymentFlowViewModel = hiltViewModel()
        val reconocer = {
            cobroAnteriorResuelto = null
            cobroViewModel.reconocerCobroAnteriorResuelto()
        }
        AvoqadoAlertDialog(
            onDismissRequest = reconocer,
            title = { Text(TextosPedidosEnLinea.COBRO_ANTERIOR_TITULO) },
            text = { Text(TextosPedidosEnLinea.cobroAnteriorResuelto(mensaje)) },
            confirmButton = { Button(onClick = reconocer) { Text(TextosPedidosEnLinea.ENTENDIDO) } },
        )
    }

    // Los diálogos de las tarjetas viven AQUÍ, fuera de la lista: una fila que sale de la ventana ya no se lleva su diálogo.
    DialogosDeLaBandeja(
        dialogo = dialogo,
        secciones = secciones,
        onAceptar = viewModel::aceptar,
        onRechazar = viewModel::rechazar,
        onCancelar = viewModel::cancelar,
        folios = foliosEnPantalla?.porPagar.orEmpty(),
        guardados = (foliosEnPantalla?.alLlegar.orEmpty() + coincidenciasAlLlegar?.alLlegar.orEmpty()).distinctBy { it.clave },
        sinConexion = sinConexion,
        onCancelarGuardado = viewModel::cancelarGuardado,
        porEntregar = foliosEnPantalla?.porEntregar.orEmpty(),
        ahoraDelServidor = ahora.plusMillis(desfaseDelServidorMs),
        onPrepararYa = viewModel::prepararYa,
    )

    cambioDeTotal?.let {
        DialogoDeCambioDeTotal(it, sinConexion, enCurso = hayYaLlegoEnCurso(ocupados), onCobrar = { viewModel.cobrarConElTotalNuevo(it) },
            onNo = viewModel::noCobrarElTotalNuevo)
    }

    if (pausando) {
        AvoqadoAlertDialog(
            onDismissRequest = { pausando = false },
            title = { Text(TextosPedidosEnLinea.PAUSAR_TITULO) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    Text(TextosPedidosEnLinea.PAUSAR_AYUDA, style = MaterialTheme.typography.bodyMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                        TextosPedidosEnLinea.MINUTOS_PAUSA.forEach { minutos ->
                            Button(onClick = { pausando = false; viewModel.pausar(minutos) }, modifier = Modifier.testTag("pausa-$minutos")) {
                                Text(TextosPedidosEnLinea.minutosEtiqueta(minutos))
                            }
                        }
                        OutlinedButton(onClick = { pausando = false; viewModel.pausar(null) }, modifier = Modifier.testTag("pausa-reanudar")) {
                            Text(TextosPedidosEnLinea.REANUDAR)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pausando = false }) { Text(TextosPedidosEnLinea.CERRAR) } },
        )
    }
}

/**
 * El flujo de pago de siempre para un pedido sin mesa (molde: el cobro de `TableOrderScreen`). 🔴 DINERO:
 * - carrito ESTABLE (`remember(cobro)`): es llave del arranque del cobro; uno nuevo por recomposición lo reiniciaba;
 * - la apertura viene del ViewModel de la bandeja: UNA por «Cobrar», aunque la superposición se vuelva a abrir;
 * - `resumeOrderId` = la orden del pedido y origen `PEDIDO_EN_LINEA`: una mesa en PAYING no lo captura;
 * - al terminar (cobrado, encolado o cancelado) sólo se relee la bandeja: nunca `delivered`.
 */
@Composable
private fun CobroDelPedido(cobro: CobroDePedido, onTerminado: () -> Unit, onCobroAnteriorResuelto: (String) -> Unit) {
    val carrito = rememberAlGirar(cobro) { carritoDelCobro(cobro) }
    // Mientras se cobra, la barra de pestañas no se puede tocar (igual que el cobro de mesas).
    DisposableEffect(Unit) {
        PaymentOverlayState.setPaying(true)
        onDispose { PaymentOverlayState.setPaying(false) }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .sinElegirseConTab()
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }, onClick = {})
            .testTag("cobro-pedido-${cobro.orderId}"),
    ) {
        PaymentFlowScreen(
            cartState = carrito,
            onPaymentCommitted = { /* El saldo y la entrega los dice el servidor: la bandeja se relee al cerrar. */ },
            onDone = onTerminado,
            onCancel = onTerminado,
            onPreviousChargeResolved = { mensaje ->
                onTerminado()
                onCobroAnteriorResuelto(mensaje)
            },
            resumeOrderId = cobro.orderId,
            preselectedCustomerId = cobro.cliente?.id,
            preselectedCustomerName = cobro.cliente?.nombre,
            origen = cobro.origen,
            apertura = cobro.apertura,
            // m1: se decide al fallar (venció o lo canceló otra caja), no al abrir.
            textoSiLaCuentaSeCancelo = { cobro.textoSiLaCuentaSeCancelo(Instant.now()) },
            // R100: folio o «Mi equipo», la tarjeta lleva el saldo de la bandeja: su positivo deja la marca «aquí ya se cobró».
            cobroDeLaBandeja = com.avoqado.pos.onlineorders.data.CobroDeLaBandeja(cobro.saldoCents.toLong(), cobro.esFolio),
            // D13: lo que el saldo de la bandeja ya contaba; lo que llegue después lo frena la puerta del efectivo.
            dineroConocido = cobro.dineroConocido,
        )
    }
}

/** Banda neutra (nunca rojo de error): sin conexión, o lo último que pasó con una acción. */
@Composable
private fun AvisoNeutro(texto: String, accion: String? = null, onAccion: () -> Unit = {}, accionActiva: Boolean = true) {
    val espacio = AvoqadoTheme.spacing
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = espacio.lg, vertical = espacio.xxs),
        shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.md),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(Modifier.padding(horizontal = espacio.md, vertical = espacio.sm), verticalAlignment = Alignment.CenterVertically) {
            Text(texto, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (accion != null) TextButton(onClick = onAccion, enabled = accionActiva) { Text(accion) }
        }
    }
}

@Composable
private fun Teaser(plan: String) {
    val espacio = AvoqadoTheme.spacing
    Column(
        Modifier.fillMaxSize().padding(espacio.xl).testTag("teaser-pedidos"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Outlined.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(TextosPedidosEnLinea.TEASER_TITULO, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = espacio.sm))
        Text(
            TextosPedidosEnLinea.TEASER_CUERPO,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = espacio.xs),
        )
        Text(
            TextosPedidosEnLinea.teaserPlan(plan),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(top = espacio.sm),
        )
    }
}

/**
 * La clave de la primera fila que la lista va a emitir: la cabecera de la primera sección con pedidos (`h-$titulo`).
 * [claveTrasPorAceptar] es la cabecera de una sección que se emite justo después de «Por aceptar» cuando se muestra (Rappi 2b:
 * `h-reparto`); «Por aceptar» siempre va primero (Ruling 29). Sin ella, una sección que aparece arriba no movería el detector.
 */
internal fun primeraClaveDeLaLista(secciones: SeccionesBandeja, claveTrasPorAceptar: String? = null, claveAntes: String? = null): String? = when {
    claveAntes != null -> claveAntes
    secciones.porAceptar.isNotEmpty() -> "h-${TextosPedidosEnLinea.SECCION_POR_ACEPTAR}"
    claveTrasPorAceptar != null -> claveTrasPorAceptar
    secciones.enPreparacion.isNotEmpty() -> "h-${TextosPedidosEnLinea.SECCION_EN_PREPARACION}"
    secciones.listos.isNotEmpty() -> "h-${TextosPedidosEnLinea.SECCION_LISTOS}"
    secciones.hoy.isNotEmpty() -> "h-${TextosPedidosEnLinea.SECCION_HOY}"
    else -> null
}

/** «Si estabas hasta arriba, te quedas hasta arriba»: sólo si la primera fila de la lista cambió respecto a la composición anterior. PURA. */
internal fun debeQuedarseArriba(estabaArriba: Boolean, primeraClaveAntes: String?, primeraClaveAhora: String?): Boolean =
    estabaArriba && primeraClaveAntes != null && primeraClaveAntes != primeraClaveAhora

/**
 * El pedido de un diálogo abierto, o `null` si ya no vale: ACEPTAR y RECHAZAR sólo mientras siga en «Por aceptar»; CANCELAR mientras
 * siga en «En preparación» o «Listos» y sin dinero; CANCELAR_FOLIO mientras el folio siga en «Por pagar» ([folios]) y sin dinero;
 * PREPARAR_YA mientras siga esperando su hora en «Por entregar» ([porEntregar]). PURA.
 */
internal fun pedidoDelDialogo(
    orderId: String,
    tipo: TipoDeDialogo,
    secciones: SeccionesBandeja,
    folios: List<OnlineOrder> = emptyList(),
    porEntregar: List<OnlineOrder> = emptyList(),
): OnlineOrder? = when (tipo) {
    TipoDeDialogo.ACEPTAR -> secciones.porAceptar.firstOrNull { it.orderId == orderId && sePuedeAceptar(it) }
    TipoDeDialogo.RECHAZAR -> secciones.porAceptar.firstOrNull { it.orderId == orderId }
    TipoDeDialogo.CANCELAR ->
        (secciones.enPreparacion + secciones.listos).firstOrNull { it.orderId == orderId && sinDinero(it) }
    TipoDeDialogo.CANCELAR_FOLIO -> folios.firstOrNull { it.orderId == orderId && sinDinero(it) }
    TipoDeDialogo.PREPARAR_YA -> porEntregar.firstOrNull { it.orderId == orderId && it.salida?.sale != null && marcaDelPedido(it) == null }
    // Un guardado no es un pedido: su diálogo lo resuelve [DialogosDeLaBandeja] con la lista de guardados.
    TipoDeDialogo.CANCELAR_GUARDADO -> null
}

/** El diálogo abierto de la bandeja (de qué pedido y cuál). Sobrevive a un giro de la tableta: se guarda como dos textos. */
@Stable
internal class DialogoDePedido(orderId: String? = null, tipo: TipoDeDialogo? = null) {
    var orderId by mutableStateOf(orderId)
        private set
    var tipo by mutableStateOf(tipo)
        private set

    fun abrir(orderId: String, tipo: TipoDeDialogo) {
        this.orderId = orderId
        this.tipo = tipo
    }

    fun cerrar() {
        orderId = null
        tipo = null
    }

    companion object {
        val Guardador: Saver<DialogoDePedido, ArrayList<String>> = Saver(
            save = { arrayListOf(it.orderId.orEmpty(), it.tipo?.name.orEmpty()) },
            restore = { (id, nombre) ->
                val tipo = TipoDeDialogo.entries.firstOrNull { it.name == nombre }
                if (id.isEmpty() || tipo == null) DialogoDePedido() else DialogoDePedido(id, tipo)
            },
        )
    }
}

@Composable
internal fun rememberDialogoDePedido(): DialogoDePedido = rememberSaveable(saver = DialogoDePedido.Guardador) { DialogoDePedido() }

/** La lista de la bandeja: las cuatro secciones con sus tarjetas. Los diálogos de las tarjetas NO viven aquí ([DialogosDeLaBandeja]). */
@Composable
internal fun ListaDeBandeja(
    secciones: SeccionesBandeja,
    sinConexion: Boolean,
    ocupados: Set<String>,
    hayMas: Boolean,
    cargandoMas: Boolean,
    hoyRecortado: Boolean,
    puedeActualizar: Boolean,
    puedeCancelar: Boolean,
    puedeCobrar: Boolean,
    /** Permisos 4e-1: ver las acciones autorizables (permiso o PIN de gerente prendido); por defecto, los `puede…` de hoy. */
    muestraAcciones: Boolean = puedeActualizar,
    muestraCancelar: Boolean = puedeCancelar,
    onPedirDialogo: (orderId: String, tipo: TipoDeDialogo) -> Unit,
    onListo: (String) -> Unit,
    onEntregado: (String) -> Unit,
    onCobrar: (OnlineOrder) -> Unit,
    onReimprimir: (String) -> Unit,
    onCargarMas: () -> Unit,
    estadoLista: LazyListState = rememberLazyListState(),
    /** Cabecera de una sección que se emite justo después de «Por aceptar» mientras se muestra (Rappi 2b: `h-reparto`). */
    claveTrasPorAceptar: String? = null,
    /** Rappi 2b: las filas de «Rappi · por cobrar», justo después de «Por aceptar» (lo único que suena y vence va primero). */
    trasPorAceptar: (LazyListScope.() -> Unit)? = null,
    /** hz:be9ff982:D1: la hora del SERVIDOR, para decir el día de uno que no se pidió hoy. */
    ahoraDelServidor: Instant = Instant.now(),
    /** Tienda híbrida: la clave de la primera fila de [foliosAntes] (buscador o error) y sus filas, ANTES de «Por aceptar». */
    claveAntes: String? = null,
    foliosAntes: (LazyListScope.() -> Unit)? = null,
    /** hz:24d26862:D4: lo que pintan [foliosAntes] y [trasPorAceptar]: al cambiar, mueve los pedidos de abajo ([sinToqueRepetido]). */
    lugarAntes: Any? = null,
) {
    val espacio = AvoqadoTheme.spacing

    // 🔴 «Si estabas hasta arriba, te quedas hasta arriba» (W77Q9). El anclaje por clave de LazyColumn deja como primera fila a la que
    // ya estaba (`h-En preparación`) y un pendiente que llega ARRIBA queda fuera de la ventana. Se mira ANTES de la medición nueva:
    // sin gesto en curso y en 0/0 hay que seguir en 0; con la primera fila distinta, `requestScrollToItem(0)` salta el anclaje sólo
    // en esa medición. Las claves de las filas no se tocan, y si la persona está más abajo (o deslizando) manda el anclaje de siempre.
    val estabaArriba = estadoLista.firstVisibleItemIndex == 0 && estadoLista.firstVisibleItemScrollOffset == 0 && !estadoLista.isScrollInProgress
    val primeraClaveAhora = primeraClaveDeLaLista(secciones, claveTrasPorAceptar, claveAntes)
    val primeraClaveAntes = remember { arrayOfNulls<String>(1) }
    val quedarseArriba = debeQuedarseArriba(estabaArriba, primeraClaveAntes[0], primeraClaveAhora)
    SideEffect {
        if (quedarseArriba) estadoLista.requestScrollToItem(0)
        primeraClaveAntes[0] = primeraClaveAhora
    }

    LazyColumn(
        state = estadoLista,
        modifier = Modifier.fillMaxSize().widthIn(max = 720.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(espacio.lg),
        verticalArrangement = Arrangement.spacedBy(espacio.md),
    ) {
        /** [arriba]: las secciones de pedidos que van antes que ésta. */
        fun tarjetas(
            titulo: String, lista: List<OnlineOrder>, seccion: SeccionDePedido, arriba: List<List<OnlineOrder>> = emptyList(), pie: (@Composable () -> Unit)? = null,
        ) {
            if (lista.isEmpty()) return
            val lugar = lugarAntes to arriba.plusElement(lista).map { pedidos -> pedidos.map { it.orderId } }
            item(key = "h-$titulo") {
                Text(
                    "$titulo (${lista.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = espacio.sm).testTag("seccion-$titulo"),
                )
            }
            items(lista, key = { "$titulo-${it.orderId}" }) { pedido ->
                OnlineOrderCard(
                    pedido = pedido,
                    seccion = seccion,
                    puedeActualizar = puedeActualizar,
                    puedeCancelar = puedeCancelar,
                    puedeCobrar = puedeCobrar,
                    muestraAcciones = muestraAcciones,
                    muestraCancelar = muestraCancelar,
                    sinConexion = sinConexion,
                    ocupado = pedido.orderId in ocupados,
                    onPedirDialogo = { onPedirDialogo(pedido.orderId, it) },
                    onListo = { onListo(pedido.orderId) },
                    onEntregado = { onEntregado(pedido.orderId) },
                    onCobrar = { onCobrar(pedido) },
                    onReimprimir = { onReimprimir(pedido.orderId) },
                    ahoraDelServidor = ahoraDelServidor,
                    lugar = lugar,
                )
            }
            if (pie != null) item(key = "pie-$titulo") { pie() }
        }

        val cargarMas: @Composable () -> Unit = {
            if (hayMas) {
                OutlinedButton(
                    onClick = onCargarMas,
                    enabled = !cargandoMas && !sinConexion,
                    modifier = Modifier.fillMaxWidth().testTag("cargar-mas"),
                ) { Text(TextosPedidosEnLinea.CARGAR_MAS) }
            }
        }
        foliosAntes?.invoke(this)
        tarjetas(TextosPedidosEnLinea.SECCION_POR_ACEPTAR, secciones.porAceptar, SeccionDePedido.POR_ACEPTAR)
        trasPorAceptar?.invoke(this)
        tarjetas(TextosPedidosEnLinea.SECCION_EN_PREPARACION, secciones.enPreparacion, SeccionDePedido.EN_PREPARACION, listOf(secciones.porAceptar), cargarMas)
        tarjetas(TextosPedidosEnLinea.SECCION_LISTOS, secciones.listos, SeccionDePedido.LISTOS, listOf(secciones.porAceptar, secciones.enPreparacion), cargarMas)
        tarjetas(
            TextosPedidosEnLinea.SECCION_HOY, secciones.hoy, SeccionDePedido.HOY,
            pie = if (hoyRecortado) {
                {
                    Text(
                        TextosPedidosEnLinea.SE_MUESTRAN_ULTIMOS,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().testTag("hoy-recortado"),
                        textAlign = TextAlign.Center,
                    )
                }
            } else null,
        )
    }
}

/** Los diálogos de las tarjetas (aceptar, rechazar, cancelar, preparar ya), fuera de la lista. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DialogosDeLaBandeja(
    dialogo: DialogoDePedido,
    secciones: SeccionesBandeja,
    onAceptar: (orderId: String, minutos: Int) -> Unit,
    onRechazar: (orderId: String, motivo: String) -> Unit,
    onCancelar: (orderId: String) -> Unit,
    /** A3: los folios de «Por pagar» (lo que se pinta), para «Cancelar folio». */
    folios: List<OnlineOrder> = emptyList(),
    /** «Se prepara al llegar»: los guardados que se ven (el id del diálogo es el `guardadoId`). */
    guardados: List<com.avoqado.pos.onlineorders.domain.GuardadoParaCaja> = emptyList(),
    sinConexion: Boolean = false,
    onCancelarGuardado: (com.avoqado.pos.onlineorders.domain.GuardadoParaCaja) -> Unit = {},
    /** hz:a5bfc2b4:D1: los de «Por entregar» (lo que se pinta), para «Preparar ya», y la hora del SERVIDOR para «hoy» y «mañana». */
    porEntregar: List<OnlineOrder> = emptyList(),
    ahoraDelServidor: Instant = Instant.now(),
    onPrepararYa: (OnlineOrder) -> Unit = {},
) {
    val orderId = dialogo.orderId
    val tipo = dialogo.tipo
    if (orderId == null || tipo == null) return
    if (tipo == TipoDeDialogo.CANCELAR_GUARDADO) {
        // Si el guardado ya no está vivo (se canceló, venció o salió de la lista), el diálogo se cierra solo.
        val guardado = guardados.firstOrNull { it.guardadoId == orderId && it.desenlace == null }
        if (guardado == null) {
            SideEffect { dialogo.cerrar() }
        } else {
            DialogoDeCancelarGuardado(guardado, sinConexion, onSi = { dialogo.cerrar(); onCancelarGuardado(guardado) }, onNo = dialogo::cerrar)
        }
        return
    }
    // Si el pedido ya no está donde la acción vale (otro aparato lo atendió), el diálogo se cierra, igual que cuando vivía en la tarjeta.
    val pedido = pedidoDelDialogo(orderId, tipo, secciones, folios, porEntregar)
    if (pedido == null) {
        SideEffect { dialogo.cerrar() }
        return
    }
    val cerrar = dialogo::cerrar
    // hz:24d26862:D5: el segundo toque de quien abrió la pregunta cae en ella: se contesta después de verla.
    val tocar = sinToqueRepetido(orderId to tipo)
    when (tipo) {
        TipoDeDialogo.ACEPTAR -> AvoqadoAlertDialog(
            onDismissRequest = cerrar,
            title = { Text(TextosPedidosEnLinea.ACEPTAR_TITULO) },
            text = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    TextosPedidosEnLinea.MINUTOS_ACEPTAR.forEach { minutos ->
                        Button(onClick = { tocar { cerrar(); onAceptar(orderId, minutos) } }, modifier = Modifier.testTag("minutos-$minutos")) {
                            Text(TextosPedidosEnLinea.minutosEtiqueta(minutos))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = cerrar) { Text(TextosPedidosEnLinea.CERRAR) } },
        )
        TipoDeDialogo.RECHAZAR -> AvoqadoAlertDialog(
            onDismissRequest = cerrar,
            title = { Text(TextosPedidosEnLinea.RECHAZAR_TITULO) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                    TextosPedidosEnLinea.MOTIVOS.forEach { (texto, codigo) ->
                        OutlinedButton(
                            onClick = { tocar { cerrar(); onRechazar(orderId, codigo) } },
                            modifier = Modifier.fillMaxWidth().testTag("motivo-$codigo"),
                        ) { Text(texto) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = cerrar) { Text(TextosPedidosEnLinea.CERRAR) } },
        )
        TipoDeDialogo.CANCELAR -> AvoqadoAlertDialog(
            onDismissRequest = cerrar,
            title = { Text(TextosPedidosEnLinea.CANCELAR_TITULO) },
            text = { Text(TextosPedidosEnLinea.pedidoNumero(pedido.orderNumber)) },
            confirmButton = {
                TextButton(onClick = { tocar { cerrar(); onCancelar(orderId) } }, modifier = Modifier.testTag("cancelar-confirma")) {
                    Text(TextosPedidosEnLinea.CANCELAR_CONFIRMA, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = cerrar) { Text(TextosPedidosEnLinea.CANCELAR_VOLVER) } },
        )
        // A3: siempre pregunta, con el folio y el nombre de quien lo verá cancelado.
        TipoDeDialogo.CANCELAR_FOLIO -> AvoqadoDialog(
            title = TextosPedidosEnLinea.cancelarFolioTitulo(pedido.orderNumber),
            description = TextosPedidosEnLinea.cancelarFolioCuerpo(pedido.customerName),
            onDismiss = cerrar,
            actionButton = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                    OutlinedButton(onClick = cerrar, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("cancelar-folio-no")) {
                        Text(TextosPedidosEnLinea.NO)
                    }
                    Button(
                        onClick = { tocar { cerrar(); onCancelar(orderId) } },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("cancelar-folio-si"),
                    ) { Text(TextosPedidosEnLinea.SI_CANCELAR) }
                }
            },
        ) {}
        // hz:a5bfc2b4:D1: siempre pregunta: su comanda sale en este momento y ya no se detiene.
        TipoDeDialogo.PREPARAR_YA -> AvoqadoDialog(
            title = TextosPedidosEnLinea.prepararTitulo(pedido.orderNumber),
            description = pedido.salida?.let { preguntaDePrepararYa(it, ahoraDelServidor) },
            onDismiss = cerrar,
            actionButton = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                    OutlinedButton(onClick = cerrar, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("preparar-no")) {
                        Text(TextosPedidosEnLinea.NO)
                    }
                    Button(onClick = { tocar { cerrar(); onPrepararYa(pedido) } }, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("preparar-si")) {
                        Text(TextosPedidosEnLinea.SI_PREPARAR)
                    }
                }
            },
        ) {}
        // Ya se atendió arriba (no es un pedido).
        TipoDeDialogo.CANCELAR_GUARDADO -> Unit
    }
}

/** Rappi 2b: «Rappi · por cobrar» (claves `h-reparto`, `reparto-vacio`, `reparto-…`, `reparto-mas`), dentro de [ListaDeBandeja]. */
internal fun LazyListScope.seccionDeReparto(
    reparto: ListaPorCobrar,
    puedeCobrar: Boolean,
    ocupados: Set<String>,
    cargandoMas: Boolean,
    sinConexion: Boolean,
    onCobrar: (PedidoPorCobrar) -> Unit,
    onCargarMas: () -> Unit,
    /** hz:24d26862:D5: lo que se pinta arriba de esta sección, ver [sinToqueRepetido]. */
    lugar: Any? = null,
) {
    item(key = "h-reparto") {
        Text(
            "${TextosPedidosEnLinea.SECCION_REPARTO_POR_COBRAR} (${reparto.total})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = AvoqadoTheme.spacing.sm).testTag("seccion-reparto"),
        )
    }
    if (reparto.pedidos.isEmpty()) {
        item(key = "reparto-vacio") {
            Text(
                TextosPedidosEnLinea.REPARTO_VACIO,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    items(reparto.pedidos, key = { "reparto-${it.orderId}" }) { pedido ->
        PedidoPorCobrarCard(
            pedido = pedido,
            puedeCobrar = puedeCobrar,
            ocupado = pedido.orderId in ocupados,
            onCobrar = { onCobrar(pedido) },
            lugar = lugar to reparto.pedidos.map { it.orderId },
        )
    }
    if (reparto.truncated) {
        item(key = "reparto-mas") {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    TextosPedidosEnLinea.mostrandoDe(reparto.pedidos.size, reparto.total),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = onCargarMas,
                    enabled = !cargandoMas && !sinConexion,
                    modifier = Modifier.fillMaxWidth().testTag("cargar-mas-reparto"),
                ) { Text(TextosPedidosEnLinea.CARGAR_MAS) }
            }
        }
    }
}
