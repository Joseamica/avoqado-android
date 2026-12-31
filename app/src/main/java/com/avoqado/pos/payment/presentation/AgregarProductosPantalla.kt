package com.avoqado.pos.payment.presentation

import com.avoqado.pos.designsystem.components.anilloDeFoco
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.avoqado.pos.core.util.aCentavos
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.AvoqadoFullscreenHeader
import com.avoqado.pos.designsystem.components.AvoqadoSuccessToast
import com.avoqado.pos.designsystem.components.AvoqadoWarningToast
import com.avoqado.pos.designsystem.components.ImmersiveWindow
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.components.SecondaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.giftcards.presentation.LectorHidDeLaVentana
import com.avoqado.pos.payment.domain.PaymentOverlayState
import com.avoqado.pos.pos.data.CodigoLeido
import com.avoqado.pos.pos.data.LectorIntegradoSunmi
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ProductCategory
import com.avoqado.pos.pos.data.model.TITULO_AVISO_DE_PRECIO
import com.avoqado.pos.pos.data.model.coincidenciasDeLaLectura
import com.avoqado.pos.pos.presentation.cart.AutomaticoEnElDetalle
import com.avoqado.pos.pos.presentation.cart.LineaDeRebaja
import com.avoqado.pos.pos.presentation.checkout.CheckoutLayoutPrefs
import com.avoqado.pos.pos.presentation.product.CuadriculaDeProductos
import com.avoqado.pos.pos.presentation.product.ProductDetailPanel
import com.avoqado.pos.pos.presentation.product.ProductsGrid
import com.avoqado.pos.pos.presentation.product.productoDeLaFicha
import com.avoqado.pos.pos.presentation.product.variantes.EntradaDeCatalogo
import com.avoqado.pos.pos.presentation.product.variantes.Familia
import com.avoqado.pos.pos.presentation.product.variantes.HojaDeVariantes
import com.avoqado.pos.pos.presentation.product.variantes.ResultadoDeBusqueda
import com.avoqado.pos.pos.presentation.product.variantes.buscarEnCatalogo
import com.avoqado.pos.pos.presentation.product.variantes.familiasDe
import com.avoqado.pos.pos.presentation.scanner.BarcodeScannerView
import com.avoqado.pos.pos.presentation.scanner.pistolaEnElCampo
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.categoriaDelCatalogo
import com.avoqado.pos.tables.data.nombreParaElCobro
import com.avoqado.pos.tables.data.restanteCents
import com.avoqado.pos.tables.presentation.NotaDeLineaPendiente

/**
 * La última lectura de esta cuenta, si acepta productos. Cada consulta vacía el detalle un momento («Consultando…»): sin recordarla, el
 * botón desaparecía en cada toque de «Cobrar» y los demás se recorrían. Sólo sirve para dejarlo en su lugar, en gris.
 */
@Composable
internal fun ultimaQueAceptaProductos(orderId: String, detalle: OrderDetail?): OrderDetail? {
    val ultima = remember(orderId) { arrayOfNulls<OrderDetail>(1) }
    if (detalle?.id == orderId) ultima[0] = detalle.takeIf { it.aceptaProductos == true }
    return ultima[0]
}

/** Junto a «Cobrar», en la cuenta de una cita. En gris dice por qué y a quién pedírselo; [leyendo] la cuenta, en gris y sin más. */
@Composable
internal fun BotonAgregarProductos(detalle: OrderDetail, enLinea: Boolean, viewModel: AgregarProductosViewModel, modifier: Modifier = Modifier, leyendo: Boolean = false) {
    val porQueNo = viewModel.porQueNo(enLinea)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs)) {
        SecondaryButton(TextosDeAgregar.BOTON, onClick = { viewModel.abrir(detalle) }, modifier = Modifier.fillMaxWidth(), enabled = porQueNo == null && !leyendo)
        porQueNo?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/**
 * El selector encima de la cuenta y lo que se dice al volver. Se pinta ANTES de la salida temprana de [AccionesDeCuentaAbierta], como los
 * cobros abiertos: si otra caja la cobra mientras se elige, el selector sigue a la vista y lo dice. [alCerrar] vuelve a leer la cuenta.
 */
@Composable
internal fun AgregarProductosEncima(orderId: String, enLinea: Boolean, viewModel: AgregarProductosViewModel, alCerrar: () -> Unit) {
    val estado by viewModel.estado.collectAsState()
    val agregado by viewModel.agregado.collectAsState()
    val abierto = estado.cuenta?.id == orderId
    var estuvoAbierto by rememberSaveable(orderId) { mutableStateOf(false) }
    val volverALeer by rememberUpdatedState(alCerrar)
    LaunchedEffect(abierto) {
        if (abierto) estuvoAbierto = true
        else if (estuvoAbierto) {
            estuvoAbierto = false
            volverALeer()
        }
    }
    if (abierto) SelectorDeProductos(estado, enLinea, viewModel)
    agregado?.takeIf { it.orderId == orderId }?.let { hecho ->
        if (hecho.cambioDePrecio == null) AvoqadoSuccessToast(message = TextosDeAgregar.LISTO, onDismiss = viewModel::descartarAgregado)
        else AvoqadoWarningToast(message = TITULO_AVISO_DE_PRECIO, subtitle = hecho.cambioDePrecio, onDismiss = viewModel::descartarAgregado, durationMs = 5_000L)
    }
}

@Composable
private fun SelectorDeProductos(estado: AgregarProductosViewModel.Estado, enLinea: Boolean, viewModel: AgregarProductosViewModel) {
    val productos by viewModel.productos.collectAsState()
    val categorias by viewModel.categorias.collectAsState()
    val cargando by viewModel.cargando.collectAsState()
    // Por peso no: su renglón pide la pesada. Se cobra aparte, y se dice cuando alguien lo busca.
    val vendibles = remember(productos) { productos.filter { it.active != false && it.categoriaEncendida && !it.soldByWeight } }
    val familias = remember(vendibles) { familiasDe(vendibles) }
    val conProductos = remember(vendibles, categorias) { vendibles.mapNotNull(::categoriaDelCatalogo).toSet().let { ids -> categorias.filter { it.id in ids } } }

    var busqueda by rememberSaveable { mutableStateOf("") }
    var camara by rememberSaveable { mutableStateOf(false) }
    var preguntaSalir by rememberSaveable { mutableStateOf(false) }
    // Se guardan los ids: si el catálogo se refresca y ya no está, su hoja se cierra sola.
    var fichaDe by rememberSaveable { mutableStateOf<String?>(null) }
    var familiaDe by rememberSaveable { mutableStateOf<String?>(null) }
    var notaDe by rememberSaveable { mutableStateOf<String?>(null) }
    val ficha = fichaDe?.let { id -> vendibles.firstOrNull { it.id == id } }
    val familia = familiaDe?.let { familias[it] }
    val vendeComida = remember { viewModel.vendeComida }
    val lineaConNota = notaDe?.let { id -> estado.lineas.firstOrNull { it.id == id } }

    val agregar: (Product, AutomaticoDelRenglon?) -> Unit = { p, automatico ->
        if (estado.congelado) Unit else if (p.hasModifiers) fichaDe = p.id else viewModel.tocar(p, automatico)
    }
    val tocar: (Product) -> Unit = { agregar(it, viewModel.automaticoDe(it)) }
    val salir = { if (!estado.enviando) { if (estado.lineas.isEmpty()) viewModel.cerrar() else preguntaSalir = true } }
    // La pistola: un código de un solo producto entra directo; los demás se quedan escritos en el buscador, a la vista. Con una hoja encima
    // la CAJERA está eligiendo: se ignora, como en «Cambio».
    val alLeer by rememberUpdatedState<(CodigoLeido) -> Unit> { leido ->
        if (!estado.congelado && ficha == null && familia == null && lineaConNota == null && !preguntaSalir) {
            camara = false
            val lecturas = listOfNotNull(leido.texto, leido.lecturaUs)
            val hallados = lecturas.flatMap { vendibles.coincidenciasDeLaLectura(it) }.distinctBy { it.id }
            busqueda = if (hallados.size == 1) "" else lecturas.firstOrNull { vendibles.coincidenciasDeLaLectura(it).isNotEmpty() } ?: leido.texto
            hallados.singleOrNull()?.let(tocar)
        }
    }
    // Con el cursor en el buscador la misma lectura puede llegar por los dos caminos, y el teclado todavía escribe sus últimas teclas: medio
    // segundo se ignora lo repetido (el trato de «Cambio», hz:f28a005c:D8).
    var enElCampo by remember { mutableStateOf("" to -1_000L) }
    fun recien() = SystemClock.uptimeMillis() - enElCampo.second <= 500
    val ciclo = LocalLifecycleOwner.current
    LaunchedEffect(ciclo) {
        ciclo.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.codigosEscaneados.collect { if (!(recien() && enElCampo.first == it.texto)) alLeer(it) }
        }
    }

    Dialog(onDismissRequest = salir, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        ImmersiveWindow()
        com.avoqado.pos.designsystem.components.VentanaSigueElGiro()
        LectorHidDeLaVentana(viewModel::procesarTecla)
        // Como el cobro: sin la barra de pestañas asomando debajo, y una recarga que falle no desmonta la cuenta con lo elegido.
        DisposableEffect(Unit) {
            PaymentOverlayState.setPaying(true)
            onDispose { PaymentOverlayState.setPaying(false) }
        }
        BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).imePadding().anilloDeFoco()) {
            val tableta = maxWidth >= 600.dp
            val altoDelPanel = maxHeight * 0.45f
            Column(Modifier.fillMaxSize()) {
                AvoqadoFullscreenHeader(title = TextosDeAgregar.BOTON, onNav = salir, navEnabled = !estado.enviando, showDivider = true)
                val elegir = @Composable { modifier: Modifier ->
                    // Con un envío en camino o en duda no se elige nada más, y se ve.
                    Column(modifier.alpha(if (estado.congelado) 0.38f else 1f)) {
                        Row(Modifier.padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                            SearchPillField(
                                query = busqueda,
                                onQueryChange = { if (it.isEmpty() || !recien()) busqueda = it },
                                placeholder = "Buscar producto",
                                modifier = Modifier.weight(1f),
                                textFieldModifier = Modifier.pistolaEnElCampo { enElCampo = it.texto to SystemClock.uptimeMillis(); alLeer(it) },
                            )
                            IconButton(onClick = { camara = true }, enabled = !estado.congelado) { Icon(Icons.Filled.QrCodeScanner, contentDescription = "Escanear") }
                        }
                        Catalogo(busqueda, vendibles, conProductos, familias, cargando, onProducto = tocar, onFamilia = { if (!estado.congelado) familiaDe = it.groupId })
                    }
                }
                if (tableta) Row(Modifier.weight(1f)) {
                    elegir(Modifier.weight(3f).fillMaxHeight())
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    PanelDeLaCuenta(estado, enLinea, viewModel, onNota = { notaDe = it }, llenar = true, modifier = Modifier.weight(2f).fillMaxHeight())
                } else {
                    elegir(Modifier.weight(1f))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    PanelDeLaCuenta(estado, enLinea, viewModel, onNota = { notaDe = it }, llenar = false, modifier = Modifier.heightIn(max = altoDelPanel))
                }
            }
            ficha?.let { elegido ->
                val producto = productoDeLaFicha(elegido)
                BackHandler { fichaDe = null }
                // El que enseña la ficha es el que entra (hz:3d4be3d8:D3).
                val automatico = remember(producto.id, estado.cuenta?.grupoId) { viewModel.automaticoDe(producto) }
                ProductDetailPanel(
                    product = producto, isTablet = tableta, soloOpciones = true, automatico = automatico,
                    onAddToCart = { cantidad, opciones, nota, _, _, _, _, _ ->
                        fichaDe = null
                        viewModel.agregarConOpciones(producto, cantidad, opciones, nota, automatico)
                    },
                    onDismiss = { fichaDe = null },
                    teclasDeLaHoja = viewModel::procesarTecla,
                    conNotasRapidas = vendeComida,
                )
            }
            familia?.let { f ->
                HojaDeVariantes(familia = f, automaticoDe = viewModel::automaticoDe, grupoId = estado.cuenta?.grupoId, onElegir = { p, automatico -> familiaDe = null; agregar(p, automatico) }, onCerrar = { familiaDe = null }, teclas = viewModel::procesarTecla)
            }
            lineaConNota?.let { linea ->
                NotaDeLineaPendiente(isTablet = tableta, nota = linea.itemNote.orEmpty(),
                    onGuardar = { viewModel.ponerNota(linea.id, it); notaDe = null }, onCerrar = { notaDe = null }, conNotasRapidas = vendeComida)
            }
            if (camara) {
                BackHandler { camara = false }
                // Con lector integrado (Sunmi) abre con la cámara apagada: la cámara lo duerme.
                BarcodeScannerView(onBarcodeScanned = { alLeer(CodigoLeido(it)) }, onDismiss = { camara = false }, lectorIntegrado = remember { LectorIntegradoSunmi.hay() })
            }
        }
        if (preguntaSalir) AvoqadoDialog(
            title = "¿Salir sin agregar?",
            description = "Lo que elegiste y no se agregó se pierde. La cuenta enseña lo que sí entró.",
            onDismiss = { preguntaSalir = false },
            actionButton = { PrimaryButton(text = "Salir", onClick = { preguntaSalir = false; viewModel.cerrar() }, fullWidth = true) },
        ) {}
    }
}

@Composable
private fun Catalogo(busqueda: String, vendibles: List<Product>, categorias: List<ProductCategory>, familias: Map<String, Familia>, cargando: Boolean,
    onProducto: (Product) -> Unit, onFamilia: (Familia) -> Unit) {
    val contexto = LocalContext.current
    val tamano = remember { CheckoutLayoutPrefs.tileSize(contexto) }
    if (busqueda.isBlank()) return CuadriculaDeProductos(
        allProductsUnfiltered = vendibles, categoriesUnfiltered = categorias, isLoading = cargando, familias = familias, packs = emptyList(),
        onPackTap = null, menuCategoryIds = null, onVerTodo = null, tileSize = tamano, onProductTap = onProducto, onFamiliaTap = onFamilia)
    val hallados = remember(vendibles, familias, busqueda) {
        buscarEnCatalogo(vendibles, familias, busqueda).map {
            when (it) {
                is ResultadoDeBusqueda.DeProducto -> EntradaDeCatalogo.Suelto(it.producto)
                is ResultadoDeBusqueda.DeFamilia -> EntradaDeCatalogo.DeFamilia(it.familia)
            }
        }
    }
    if (hallados.isNotEmpty()) ProductsGrid(hallados, onProducto, onFamilia, tamano)
    else Text("No encontramos «$busqueda». ${TextosDeAgregar.SE_COBRA_APARTE}", Modifier.padding(AvoqadoTheme.spacing.lg),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Lo que se va a agregar, lo que la cuenta ya trae (si otra caja la cambió, así se ve cómo quedó) y el botón con su total. */
@Composable
private fun PanelDeLaCuenta(estado: AgregarProductosViewModel.Estado, enLinea: Boolean, viewModel: AgregarProductosViewModel, onNota: (String) -> Unit,
    /** En tableta el botón va abajo; en el teléfono el panel mide lo que trae. */
    llenar: Boolean, modifier: Modifier) {
    val cuenta = estado.cuenta ?: return
    val gris = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.lg), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
        LazyColumn(Modifier.weight(1f, fill = llenar), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
            item {
                Text(listOfNotNull(cuenta.orderNumber.ifBlank { null }, cuenta.nombreParaElCobro()?.ifBlank { null }).joinToString(" · "),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            item { Text("Por agregar", style = MaterialTheme.typography.labelLarge, color = gris) }
            if (estado.lineas.isEmpty()) item { Text("Toca o escanea un producto.", style = MaterialTheme.typography.bodyMedium, color = gris) }
            items(estado.lineas, key = { it.id }) { linea ->
                RenglonPorAgregar(linea, activo = !estado.congelado, onCantidad = { viewModel.cambiarCantidad(linea.id, it) }, onNota = { onNota(linea.id) },
                    onAutomatico = { quitar -> if (quitar) viewModel.quitarAutomatico(linea.id) else viewModel.volverAPonerAutomatico(linea.id) })
            }
            item { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant) }
            item { Text("Ya en la cuenta", style = MaterialTheme.typography.labelLarge, color = gris) }
            items(cuenta.items, key = { "cuenta:" + it.id }) { item ->
                Importe("${item.quantity} × ${item.productName.orEmpty()}", formatMoney(item.total), gris)
                cuenta.discounts.filter { it.itemId == item.id }.forEach { LineaDeRebaja(it.name, it.amount.aCentavos()) }
            }
            restanteCents(cuenta)?.let { porCobrar -> item { Importe("Por cobrar", formatMoneyFromCents(porCobrar), MaterialTheme.colorScheme.onSurface) } }
        }
        estado.aviso?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (!enLinea) Text(TextosDeAgregar.SIN_RED, style = MaterialTheme.typography.bodySmall, color = gris)
        PrimaryButton(
            text = when {
                estado.enviando -> TextosDeAgregar.ENVIANDO
                estado.lineas.isEmpty() -> TextosDeAgregar.SIN_NADA
                else -> TextosDeAgregar.agregar(estado.totalCents)
            },
            onClick = viewModel::agregar, enabled = enLinea && estado.puedeAgregar && !estado.enviando, fullWidth = true,
        )
    }
}

@Composable
private fun Importe(que: String, cuanto: String, color: Color) = Row(Modifier.fillMaxWidth()) {
    Text(que, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = color)
    Text(cuanto, style = MaterialTheme.typography.bodyMedium, color = color)
}

@Composable
private fun RenglonPorAgregar(linea: CartItem, activo: Boolean, onCantidad: (Int) -> Unit, onNota: () -> Unit, onAutomatico: (quitar: Boolean) -> Unit) = Column {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(enabled = activo, onClick = onNota)) {
            Text(linea.name, style = MaterialTheme.typography.bodyLarge)
            linea.modifiersSummary?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text(linea.itemNote?.takeIf { it.isNotBlank() } ?: "Agregar nota", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = { onCantidad(linea.quantity - 1) }, enabled = activo) {
            if (linea.quantity > 1) Icon(Icons.Filled.Remove, contentDescription = "Menos ${linea.name}")
            else Icon(Icons.Filled.Delete, contentDescription = "Quitar ${linea.name}")
        }
        Text("${linea.quantity}", style = MaterialTheme.typography.titleMedium)
        IconButton(onClick = { onCantidad(linea.quantity + 1) }, enabled = activo) { Icon(Icons.Filled.Add, contentDescription = "Más ${linea.name}") }
        // El de lista, como en Cobrar y como ya en la cuenta: la rebaja se lee en su propia línea (hz:3d4be3d8:D3).
        Text(formatMoneyFromCents(linea.grossPrice), style = MaterialTheme.typography.bodyLarge)
    }
    AutomaticoEnElDetalle(linea, onAutomatico.takeIf { activo }, enElRenglon = true)
}
