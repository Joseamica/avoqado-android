package com.avoqado.pos.printing.presentation

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.DiscoveredPrinter
import com.avoqado.pos.printing.data.model.PrinterConnectionType
import com.avoqado.pos.printing.data.model.PrinterStatus
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.settings.ajustes.AlRegresar
import com.avoqado.pos.settings.ajustes.ConTitulo
import com.avoqado.pos.settings.ajustes.ControlDePagina
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrinterSettingsSheet(
    printerService: PrinterService,
    onDismiss: () -> Unit,
    /** La config del panel: sus impresoras (las de las estaciones) se enseñan aparte. */
    printConfig: PrintConfig = PrintConfig(),
    /** Cómo se llama este aparato en el panel; null = no se sabe y se dice «esta computadora» / «este aparato». */
    nombreDelAparato: String? = null,
    /** La pantalla del panel donde se editan las de cocina; null = quien mira no puede editarlas (cajero). */
    ligaDelPanel: String? = null,
) {
    val sesion = rememberSesionDeImpresoras(printerService, printConfig)

    // If config sheet is open, render only that — avoid stacked ModalBottomSheets
    sesion.configPrinter?.let { printer ->
        PrinterConfigSheet(
            printer = printer,
            printerService = printerService,
            onDismiss = { sesion.configPrinter = null },
        )
        return
    }

    AvoqadoModalBottomSheet(
        onDismissRequest = {
            printerService.stopDiscovery()
            onDismiss()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        ListaDeImpresoras(
            sesion = sesion,
            printerService = printerService,
            printConfig = printConfig,
            nombreDelAparato = nombreDelAparato,
            ligaDelPanel = ligaDelPanel,
        )
    }
}

/**
 * «Impresoras y cajón» como página de Ajustes: la lista o, si se abrió una, «Configurar impresora» en su lugar.
 * «←» con una impresora abierta regresa a la lista; sin ella, Ajustes sube un nivel.
 */
@Composable
fun PaginaDeImpresoras(
    control: ControlDePagina,
    printerService: PrinterService,
    printConfig: PrintConfig,
    nombreDelAparato: String?,
    ligaDelPanel: String?,
) {
    val sesion = rememberSesionDeImpresoras(printerService, printConfig)
    control.AlRegresar { sesion.configPrinter?.let { sesion.configPrinter = null; true } ?: false }
    // Lo que en la hoja hace su `onDismissRequest`: al salir de la página se deja de buscar.
    DisposableEffect(Unit) {
        onDispose { printerService.stopDiscovery() }
    }
    val printer = sesion.configPrinter
    if (printer != null) {
        control.ConTitulo("Configurar impresora")
        PrinterConfigContent(
            printer = printer,
            printerService = printerService,
            onListo = { sesion.configPrinter = null },
            mostrarEncabezado = false,
        )
    } else {
        ListaDeImpresoras(
            sesion = sesion,
            printerService = printerService,
            printConfig = printConfig,
            nombreDelAparato = nombreDelAparato,
            ligaDelPanel = ligaDelPanel,
            mostrarEncabezado = false,
        )
    }
}

/**
 * Lo que vive mientras la hoja (o la página) de impresoras está abierta, esté en la lista o en «Configurar impresora».
 * La hoja y la página la crean al mismo nivel con [rememberSesionDeImpresoras].
 */
@Stable
class SesionDeImpresoras internal constructor(
    /** Sobrevive al pasar a «Configurar impresora»: ahí sigue, p. ej., el `connect` de una recién agregada. */
    val alcance: CoroutineScope,
    private val permisoBluetooth: State<Boolean>,
    /** Pide los permisos de Bluetooth; si los dan, busca de nuevo. */
    val pedirBluetooth: () -> Unit,
) {
    /** La impresora abierta en «Configurar impresora»; null = la lista. */
    var configPrinter by mutableStateOf<SavedPrinter?>(null)

    val tienePermisoBluetooth: Boolean get() = permisoBluetooth.value
}

@Composable
fun rememberSesionDeImpresoras(printerService: PrinterService, printConfig: PrintConfig): SesionDeImpresoras {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Bluetooth permission handling
    val hasBluetoothPermission = remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            },
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { permissions ->
        hasBluetoothPermission.value = permissions.values.all { it }
        if (hasBluetoothPermission.value) {
            printerService.startDiscovery()
        }
    }

    // Config sheet state
    val sesion = remember {
        SesionDeImpresoras(
            alcance = scope,
            permisoBluetooth = hasBluetoothPermission,
            pedirBluetooth = {
                permissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_SCAN,
                    ),
                )
            },
        )
    }

    // Search automatically on open (Square-style): USB appears instantly, network
    // results stream in. Without BT permission the scan still covers USB + WiFi
    // (the Bluetooth leg skips itself); the button below can request BT explicitly.
    //
    // 🔴 Task 7 — probarTodas() corre EN PARALELO con startDiscovery() (que ya
    // no bloquea: lanza su propio trabajo y regresa). Sustituye el "no sé
    // todavía" (SinComprobar) de cada impresora WiFi guardada por la verdad
    // medida, con espera corta — así el cajero deja de ver "Desconectada" en
    // una impresora que nadie ha probado. Bluetooth/USB se quedan en
    // SinComprobar hasta "Conectar" a mano (ronda 1 de revisión: conectar sin
    // que nadie lo pida filtraba el socket Bluetooth, que no se libera tras
    // imprimir, y podía disparar el diálogo de permiso de USB solo).
    LaunchedEffect(Unit) { printerService.startDiscovery() }
    // También al VOLVER de «Configurar impresora»: esa hoja cierra todas las conexiones al salir y
    // las deja en «No responde», aunque la impresora siga bien (D3 de la guía, 8-oct).
    LaunchedEffect(sesion.configPrinter == null) {
        if (sesion.configPrinter == null) printerService.probarTodas()
    }
    // Las del panel se comprueban aparte (y se buscan si se movieron): pueden tardar más.
    LaunchedEffect(printConfig.printers) {
        printerService.probarDelPanel(printConfig.printers)
    }

    // 🔴 La conexion con la impresora NO se queda abierta al salir. Muchas impresoras de
    // puerto 9100 aceptan UNA sola conexion: dejarla colgada es el telefono descolgado, y la
    // siguiente comanda no entra. Un POS de Windows imprime por el spooler — conecta,
    // imprime y cuelga, cada vez. Vive en la sesión (y no en la lista) para que cubra la hoja
    // ENTERA (lista + configuración de una impresora), no sólo la lista.
    DisposableEffect(Unit) {
        onDispose { printerService.disconnectAll() }
    }

    return sesion
}

/** La lista de «Impresoras y cajón»: el cuerpo de la hoja. Tocar una impresora la abre en `sesion.configPrinter`. */
@Composable
fun ListaDeImpresoras(
    sesion: SesionDeImpresoras,
    printerService: PrinterService,
    printConfig: PrintConfig,
    nombreDelAparato: String?,
    ligaDelPanel: String?,
    mostrarEncabezado: Boolean = true,
) {
    val savedPrinters by printerService.savedPrinters.collectAsState()
    val statuses by printerService.printerStatuses.collectAsState()
    val isDiscovering by printerService.isDiscovering.collectAsState()
    val discoveredPrinters by printerService.discoveredPrinters.collectAsState()
    val scope = sesion.alcance

    com.avoqado.pos.designsystem.components.ImmersiveWindow()
    Column(
        modifier = Modifier
            // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
            // a su ventana, asi que el ajuste va en el contenido.
            .imePadding()
            .fillMaxWidth()
            // 🔴 UN solo scroll para toda la hoja. Antes la lista de encontradas era un
            // LazyColumn metido en esta columna SIN scroll: con muchas impresoras en la red
            // (una oficina con HP, Kyocera, Ricoh…) la lista se quedaba con todo el alto y
            // el alta manual por IP quedaba debajo de la pantalla, imposible de alcanzar
            // —justo la salida para una ticketera que no se anuncia (Testarudo, 2-oct).
            .verticalScroll(rememberScrollState())
            .padding(AvoqadoTheme.spacing.lg),
    ) {
        if (mostrarEncabezado) {
            Text(
                text = "Impresoras y cajón",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
        }

        // 🔴 Una impresora ya agregada NO se repite abajo. Es el modelo del
        // WiFi del sistema: la red conectada vive arriba y desaparece de "otras
        // redes"; nadie espera verla en las dos listas.
        //
        // Repetirla hacía que la pantalla se contradijera sola: arriba decía
        // "Desconectada" y abajo la misma impresora salía con palomita verde.
        // Se puede explicar el duplicado con etiquetas, pero la solución real
        // es no producirlo.
        // 🔴 Tampoco se repite una impresora que ya está en el PANEL (la de una estación): darla
        // de alta otra vez aquí la duplica y la comanda puede salir dos veces. Se encontró
        // haciendo la guía de impresoras (2-oct): la Epson de «Cocina» salía como disponible.
        val delPanelPorDireccion = remember(printConfig.printers) {
            printConfig.printers.filter { it.active }.mapNotNull { info ->
                info.address?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    val host = raw.substringBeforeLast(':').takeIf { raw.substringAfterLast(':').toIntOrNull() != null } ?: raw
                    listOf(host, printerService.direccionVigente(info.id, host))
                }
            }.flatten().toSet()
        }
        val disponibles = remember(discoveredPrinters, savedPrinters, delPanelPorDireccion) {
            discoveredPrinters.filter { encontrada ->
                savedPrinters.none { it.address == encontrada.address } && encontrada.address !in delPanelPorDireccion
            }
        }

        // 🔴 Lo de ESTA caja va primero y en grande: la de recibos (con su cajón) o, si no hay, el aviso. La segunda
        // caja de La Galeterie (8-oct) enseñaba en verde las de cocina, el cajero la creyó lista y no tenía impresora
        // de recibos: no salió el ticket ni abrió el cajón.
        val aparato = esteAparato(com.avoqado.pos.designsystem.components.LocalEsEscritorio.current)
        TarjetaDeRecibos(
            recibos = impresorasDeRecibos(savedPrinters),
            statuses = statuses,
            nombreDelAparato = nombreDelAparato(nombreDelAparato),
            aparato = aparato,
            printerService = printerService,
            onAbrir = { sesion.configPrinter = it },
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
        // D2: el aviso «No salió la comanda» de un vale manda aquí; la cremería la apaga sin ir al panel.
        TarjetaComandaDeVales()
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

        // D2 (founder, 28-oct): sin cocina el cobro ya no avisa «No salió la comanda» en cada venta (una tienda no
        // tiene cocina). Aquí se dice una vez, para el restaurante que nunca configuró la suya.
        if (sinImpresoraDeCocina(savedPrinters, printConfig)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.xl))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                Column {
                    Text(text = "Comandas de cocina: sin impresora", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "Al cobrar no se manda comanda a cocina. Si tu negocio prepara pedidos, agrega una impresora de cocina abajo o configúrala en el panel.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
        }

        val otras = otrasDeEstaCaja(savedPrinters)
        if (otras.isNotEmpty()) {
            Text(
                text = "Otras impresoras de $aparato",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            otras.forEach { printer ->
                SavedPrinterRow(
                    printer = printer,
                    status = statuses[printer.id] ?: PrinterStatus.Disconnected,
                    onClick = { sesion.configPrinter = printer },
                )
                HorizontalDivider()
            }
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
        }

        // 🔴 Las impresoras del PANEL (las de las estaciones). Antes no salían aquí y el local
        // creía que «Cocina no está conectada» mientras imprimía perfecto (Testarudo, 2-oct).
        val delPanel = printConfig.printers.filter { info ->
            info.active && savedPrinters.none { it.id == info.id }
        }
        if (delPanel.isNotEmpty()) {
            // Lo del LOCAL: en gris y de sólo lectura, con el camino al panel (o a quién pedírselo).
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.xl))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(AvoqadoTheme.spacing.lg),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
                    Text(text = "Comandas del local", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                Text(
                    text = "Llegan a todas las cajas. Si cambian de dirección, la app las encuentra sola.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                if (ligaDelPanel != null) {
                    Text(
                        text = "Editar en el panel web ↗",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                        modifier = Modifier
                            .padding(top = AvoqadoTheme.spacing.xs)
                            .clickable { runCatching { uriHandler.openUri(ligaDelPanel) } },
                    )
                } else {
                    Text(
                        text = "Pídele a tu gerente que las cambie en el panel web.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = AvoqadoTheme.spacing.xs),
                    )
                }
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                delPanel.forEach { info ->
                    PanelPrinterRow(
                        info = info,
                        estaciones = printConfig.stations.filter { it.active && it.printerId == info.id }.map { it.name },
                        status = statuses[info.id],
                        direccionVigente = info.address?.let { raw ->
                            val host = raw.substringBeforeLast(':').takeIf { raw.substringAfterLast(':').toIntOrNull() != null } ?: raw
                            printerService.direccionVigente(info.id, host)
                        },
                    )
                    HorizontalDivider()
                }
            }
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))
        }

        // Discovery section — the scan runs automatically on open; this row
        // shows live progress and the button re-runs / stops the scan.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Disponibles para agregar",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Conectadas a ${nombreDelAparato(nombreDelAparato) ?: aparato} o en la red del local",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isDiscovering) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.xs))
                Text(
                    text = "Buscando…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                TextButton(onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !sesion.tienePermisoBluetooth) {
                        sesion.pedirBluetooth()
                    } else {
                        printerService.startDiscovery()
                    }
                }) {
                    Text("Buscar de nuevo")
                }
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        if (disponibles.isEmpty() && isDiscovering) {
            // Scanning, nothing found yet — placeholder instead of a blank gap.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AvoqadoTheme.spacing.xl),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Buscando impresoras por USB, red y Bluetooth…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (disponibles.isEmpty() && discoveredPrinters.isNotEmpty()) {
            // Sí se encontraron impresoras, sólo que todas ya están agregadas.
            // Decir "No se encontraron impresoras" aquí sería mentir, y
            // mandaría a alguien a revisar el WiFi de una impresora que la app
            // acaba de ver perfectamente.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AvoqadoTheme.spacing.xl),
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = "Todas las impresoras que se encontraron ya están agregadas arriba",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (disponibles.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = AvoqadoTheme.spacing.xxl),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Filled.Print,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = "No se encontraron impresoras",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Conecta la impresora por USB, o asegúrate que esté encendida y en la misma red WiFi o emparejada por Bluetooth",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column {
                disponibles.forEach { printer ->
                    DiscoveredPrinterRow(
                        printer = printer,
                        onClick = {
                            val saved = printer.toSavedPrinter()
                            printerService.savePrinter(saved)
                            scope.launch {
                                try {
                                    printerService.connect(saved)
                                } catch (_: Exception) {}
                            }
                            // Open config for the new printer
                            sesion.configPrinter = saved
                        },
                    )
                    HorizontalDivider()
                }
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

        ManualIpSection(printerService = printerService, scope = scope) { saved ->
            sesion.configPrinter = saved
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxxl))
    }
}

// MARK: - Recibos y cajón de esta caja

/**
 * La tarjeta de lo que es de ESTA caja: la impresora de recibos y su cajón. Sin ninguna, lo DICE en naranja (antes no
 * había aviso y la caja parecía lista); con una, su estado y las dos pruebas a la mano. La config completa (funciones,
 * pin del cajón, abrir al cobrar) sigue en la hoja de la impresora.
 */
@Composable
private fun TarjetaDeRecibos(
    recibos: List<SavedPrinter>,
    statuses: Map<String, PrinterStatus>,
    nombreDelAparato: String?,
    aparato: String,
    printerService: PrinterService,
    onAbrir: (SavedPrinter) -> Unit,
) {
    val aviso = androidx.compose.ui.graphics.Color(0xFFD97706)
    val configurada = recibos.isNotEmpty()
    val scope = rememberCoroutineScope()
    var mensaje by remember { mutableStateOf<String?>(null) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.xl))
            .background(MaterialTheme.colorScheme.surface)
            .then(
                Modifier.border(
                    width = 2.dp,
                    color = if (configurada) Success else aviso,
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.xl),
                ),
            )
            .padding(AvoqadoTheme.spacing.lg),
    ) {
        Text(text = "Recibos y cajón de esta caja", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        nombreDelAparato?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
        if (!configurada) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                    .background(aviso.copy(alpha = 0.10f))
                    .padding(AvoqadoTheme.spacing.md),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = aviso, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))
                Column {
                    Text(text = "No configurada", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "${aparato.replaceFirstChar { it.uppercase() }} no tiene impresora de tickets: sin ella no sale el ticket ni abre el cajón. Agrégala abajo, en «Disponibles para agregar».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            return@Column
        }
        recibos.forEach { printer ->
            SavedPrinterRow(
                printer = printer,
                status = statuses[printer.id] ?: PrinterStatus.Disconnected,
                onClick = { onAbrir(printer) },
            )
        }
        val principal = recibos.first()
        Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
            androidx.compose.material3.OutlinedButton(
                onClick = {
                    scope.launch {
                        mensaje = try {
                            printerService.printTestPage(principal); "Prueba enviada a ${principal.name}"
                        } catch (e: Exception) {
                            "No se pudo imprimir: ${e.message}"
                        }
                    }
                },
                shape = RoundedCornerShape(50),
            ) { Text("Imprimir prueba") }
            androidx.compose.material3.OutlinedButton(
                onClick = {
                    scope.launch {
                        mensaje = try {
                            printerService.openCashDrawer(principal); "Orden enviada al cajón"
                        } catch (e: Exception) {
                            "No se pudo abrir el cajón: ${e.message}"
                        }
                    }
                },
                shape = RoundedCornerShape(50),
            ) { Text("Abrir cajón") }
        }
        mensaje?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// MARK: - Panel Printer Row

/**
 * Una impresora de la config del panel. Sólo lectura: se edita en el panel web. Dice si responde
 * y, si la app la encontró en otra dirección, cuál («el panel dice …»).
 */
@Composable
private fun PanelPrinterRow(
    info: com.avoqado.pos.printing.routing.PrinterInfo,
    estaciones: List<String>,
    status: PrinterStatus?,
    direccionVigente: String?,
) {
    val esDeRed = info.connectionType.trim().uppercase() == "NETWORK"
    val responde = status?.isConnected == true
    val direccionDelPanel = info.address?.let { raw ->
        raw.substringBeforeLast(':').takeIf { raw.substringAfterLast(':').toIntOrNull() != null } ?: raw
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(if (responde) Success.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (esDeRed) Icons.Filled.Wifi else Icons.Filled.Print,
                contentDescription = null,
                tint = if (responde) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = info.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (esDeRed) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(
                                when (status) {
                                    is PrinterStatus.Connected, is PrinterStatus.Printing -> Success
                                    is PrinterStatus.Connecting -> MaterialTheme.colorScheme.tertiary
                                    null -> MaterialTheme.colorScheme.outlineVariant
                                    else -> MaterialTheme.colorScheme.error
                                },
                                CircleShape,
                            ),
                    )
                    Text(
                        text = when (status) {
                            null, PrinterStatus.Connecting -> "Comprobando…"
                            else -> if (responde) "Responde" else "No responde"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val detalle = buildList {
                if (estaciones.isNotEmpty()) add(estaciones.joinToString(", "))
                direccionVigente?.let { add(it) }
            }.joinToString(" · ")
            if (detalle.isNotEmpty()) {
                Text(text = detalle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (direccionVigente != null && direccionDelPanel != null && direccionVigente != direccionDelPanel) {
                Text(
                    text = "La app la encontró en $direccionVigente (el panel dice $direccionDelPanel)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

// MARK: - Saved Printer Row

@Composable
private fun SavedPrinterRow(
    printer: SavedPrinter,
    status: PrinterStatus,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Icon
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(
                    if (status.isConnected) Success.copy(alpha = 0.15f)
                    else MaterialTheme.colorScheme.surfaceVariant,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                when (printer.connectionTypeEnum) {
                    PrinterConnectionType.WIFI -> Icons.Filled.Wifi
                    PrinterConnectionType.BLUETOOTH -> Icons.Filled.Bluetooth
                    PrinterConnectionType.USB -> Icons.Filled.Usb
                        PrinterConnectionType.INTERNAL -> Icons.Filled.Print
                },
                contentDescription = null,
                tint = if (status.isConnected) Success
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        // Info
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = printer.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(
                            when (status) {
                                is PrinterStatus.Connected, is PrinterStatus.Printing -> Success
                                is PrinterStatus.Connecting -> MaterialTheme.colorScheme.tertiary
                                is PrinterStatus.Error -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.outlineVariant
                            },
                            CircleShape,
                        ),
                )
                Text(
                    text = status.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Roles
            Text(
                text = printer.roleEnums.joinToString(", ") { it.displayName },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Icon(
            Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// MARK: - Discovered Printer Row

@Composable
private fun DiscoveredPrinterRow(
    printer: DiscoveredPrinter,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Sin estado "ya guardada": el llamador filtra las que ya están, como
            // hace el WiFi del sistema. Así este renglón SIEMPRE agrega, y nunca
            // se ve tocable sin responder.
            .clickable(onClick = onClick)
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                when (printer.connectionType) {
                    PrinterConnectionType.WIFI -> Icons.Filled.Wifi
                    PrinterConnectionType.BLUETOOTH -> Icons.Filled.Bluetooth
                    PrinterConnectionType.USB -> Icons.Filled.Usb
                        PrinterConnectionType.INTERNAL -> Icons.Filled.Print
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = printer.displayName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "${printer.connectionType.displayName} - ${printer.address}${printer.port?.let { ":$it" } ?: ""}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // «Agregar», no «Usar para recibos»: al tocarlo se elige para qué sirve (recibos viene marcado).
        androidx.compose.material3.OutlinedButton(onClick = onClick, shape = RoundedCornerShape(50)) {
            Text("Agregar")
        }
    }
}

// MARK: - Alta manual por IP

/**
 * El último recurso cuando el descubrimiento no la encuentra.
 *
 * Sin esto, una impresora que no se anuncia por mDNS —VLAN separada,
 * aislamiento de cliente en el WiFi, IP fija sin anuncio— era INCONFIGURABLE, y
 * el local se quedaba sin comandas aunque la impresora estuviera encendida y en
 * la misma red. Era el hueco de instalación más grande que quedaba.
 *
 * Espejo de la sección "Entrada manual" de `PrinterDiscoverySheet` en iOS.
 *
 * 🔴 Se PRUEBA la conexión antes de guardar: guardar una impresora que no
 * responde deja al local con una entrada que dice "Conectada" y nunca imprime
 * —ya pasó con la impresora fantasma de las Sunmi—. Si falla, no se guarda
 * nada y se dice por qué.
 */
@Composable
private fun ManualIpSection(
    printerService: PrinterService,
    scope: kotlinx.coroutines.CoroutineScope,
    onAdded: (SavedPrinter) -> Unit,
) {
    var ip by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("9100") }
    var name by remember { mutableStateOf("") }
    var isAdding by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "¿No aparece tu impresora?",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
        Text(
            text = "Agrégala escribiendo su dirección IP. El puerto estándar es 9100.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            OutlinedTextField(
                value = ip,
                onValueChange = { ip = it.trim(); error = null },
                label = { Text("Dirección IP") },
                placeholder = { Text("192.168.1.50") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(2f),
            )
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter { c -> c.isDigit() }; error = null },
                label = { Text("Puerto") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Nombre (opcional)") },
            placeholder = { Text("Cocina") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        error?.let {
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

        Button(
            onClick = {
                val direccion = ip.trim()
                if (direccion.isEmpty() || isAdding) return@Button
                isAdding = true
                error = null
                val printer = SavedPrinter(
                    name = name.trim().ifEmpty { "Impresora $direccion" },
                    connectionType = "wifi",
                    address = direccion,
                    port = port.toIntOrNull() ?: DEFAULT_MANUAL_PORT,
                )
                scope.launch {
                    try {
                        // Probar ANTES de guardar.
                        printerService.connect(printer)
                        printerService.savePrinter(printer)
                        ip = ""; name = ""; port = "$DEFAULT_MANUAL_PORT"
                        isAdding = false
                        onAdded(printer)
                    } catch (e: Exception) {
                        isAdding = false
                        error = "No se pudo conectar con $direccion. " +
                            "Revisa que la impresora esté encendida, en esta misma red y que el puerto sea el correcto."
                    }
                }
            },
            enabled = ip.isNotBlank() && !isAdding,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (isAdding) "Conectando…" else "Agregar impresora")
        }
    }
}

private const val DEFAULT_MANUAL_PORT = 9100
