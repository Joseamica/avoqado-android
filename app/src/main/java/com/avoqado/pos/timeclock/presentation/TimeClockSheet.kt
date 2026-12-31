package com.avoqado.pos.timeclock.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.dactilar.TecladoConHuella
import com.avoqado.pos.dactilar.alTeclado
import com.avoqado.pos.dactilar.rememberDelDedo
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoAdaptiveSizeClass
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.timeclock.data.ChecadaRegistrada
import com.avoqado.pos.timeclock.data.TimeEntryRepository
import com.avoqado.pos.timeclock.data.TipoDeChecada
import com.avoqado.pos.timeclock.data.model.StaffData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet

// MARK: - Screen state machine (matching iOS: 3 screens)

internal enum class TimeClockScreen {
    PIN_ENTRY,
    IDENTIFIED,
    BREAK_SELECTION,
    /** «Foto de entrada» del negocio: la selfie antes de registrar la Entrada. */
    SELFIE,
}

// MARK: - Break type (matching iOS: 3 predefined break types)

private data class BreakType(
    val name: String,
    val duration: String,
)

private val defaultBreakTypes = listOf(
    BreakType("Descanso para comer", "30 min"),
    BreakType("Descanso", "20 min"),
    BreakType("Descanso rápido", "10 min"),
)

/**
 * El reloj checador. hz:45c542ef:D1: con lector de huellas en la sucursal, el teclado también escucha el dedo; quien se identifica con
 * él checa con el PIN que la caja tiene de esa persona (ver [EstadoDelChecador]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimeClockSheet(
    repository: TimeEntryRepository,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val venueId = remember(repository) { repository.venueId }
    val dedoAPin = rememberDelDedo(venueId)?.second   // si el cableado falla, lo dice y el checador sigue sólo con PIN
    val checador = remember(repository, venueId) {
        // El olvido de un PIN viejo corre aparte: no muere si se cierra la hoja.
        EstadoDelChecador(repository, venueId, dedoAPin, CoroutineScope(SupervisorJob() + Dispatchers.Default), ::formatClockInTime)
    }
    // Quién se identificó, su PIN, el aviso y el paso viven en [checador]: un `HUELLA_PIN_VIEJO` los regresa al teclado.
    var pin by checador::pin
    val staffData by checador::staffData
    var error by checador::error
    var currentScreen by checador::pantalla
    var isLoading by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    /**
     * Acuse de lo que acaba de quedar registrado.
     *
     * Sin esto la hoja se cerraba de golpe al marcar y el empleado no tenía cómo
     * saber si su entrada quedó: para comprobarlo había que volver a abrir el
     * reloj y teclear el PIN otra vez. Y es la prueba de las horas que le pagan.
     */
    var acuse by remember { mutableStateOf<String?>(null) }
    val configuration = LocalConfiguration.current
    val adaptive = AvoqadoTheme.adaptive
    val compactSheetLayout = adaptive.isAggressiveCompact ||
        (adaptive.sizeClass == AvoqadoAdaptiveSizeClass.Compact && configuration.screenHeightDp < 860) ||
        configuration.screenHeightDp < 740
    val clockFontSize = if (compactSheetLayout) 52.sp else 64.sp

    // Live clock in venue timezone (matching iOS: ticks every second)
    var currentTime by remember { mutableStateOf(com.avoqado.pos.core.util.VenueTimeZone.now().toLocalTime()) }
    LaunchedEffect(Unit) {
        while (true) {
            currentTime = com.avoqado.pos.core.util.VenueTimeZone.now().toLocalTime()
            delay(1000)
        }
    }
    val timeDisplay = currentTime.format(DateTimeFormatter.ofPattern("HH:mm"))

    /**
     * Toda checada sale de aquí. Con la firma de la persona se guarda en la caja antes de mandarla (hz:45c542ef:D4). El acuse dice la hora
     * del toque, que es la que se registra, aunque el SERVIDOR tarde en contestar.
     */
    fun checar(
        tipo: TipoDeChecada,
        foto: ByteArray? = null,
        llave: String = java.util.UUID.randomUUID().toString(),
        dicho: (hora: String, r: ChecadaRegistrada) -> String,
    ) {
        val staff = checador.staffData
        if (isLoading || staff == null) return
        val nota = note.ifBlank { null }
        val hora = horaActual()
        val accion: suspend (String, HuellaDelPin?) -> Result<ChecadaRegistrada> =
            { suPin, huella -> repository.checar(staff, tipo, suPin, huella, nota, foto, llave) }
        isLoading = true
        scope.launch {
            when (tipo) {
                TipoDeChecada.ENTRADA -> checador.checarEntrada(accion)
                TipoDeChecada.SALIDA -> checador.checarSalida { suPin, huella, _ -> accion(suPin, huella) }
                TipoDeChecada.INICIO_DESCANSO, TipoDeChecada.FIN_DESCANSO -> checador.checarDescanso(accion)
            }.onSuccess { acuse = dicho(hora, it) }
            isLoading = false
        }
    }
    fun marcarEntrada() {
        // El negocio pide foto: primero la selfie; la Entrada sale desde esa pantalla.
        if (staffData?.requireClockInPhoto == true) {
            error = null
            currentScreen = TimeClockScreen.SELFIE
        } else {
            checar(TipoDeChecada.ENTRADA) { hora, r -> acuseDeLaChecada("Entrada", " registrada", hora, r) }
        }
    }
    fun iniciarDescanso(tipo: BreakType) = checar(TipoDeChecada.INICIO_DESCANSO, llave = checador.llaveDelDescanso) { hora, r ->
        acuseDeLaChecada("Descanso iniciado", "", hora, r, " (${tipo.duration} ${tipo.name})")
    }
    fun terminarDescanso() = checar(TipoDeChecada.FIN_DESCANSO) { hora, r -> acuseDeLaChecada("Descanso terminado", "", hora, r) }
    /** «Terminar descanso» de quien aquí aparece trabajando: no se dice que terminó uno que esta caja no conoce. */
    fun marcarRegreso() = checar(TipoDeChecada.FIN_DESCANSO) { hora, r -> acuseDeLaChecada("Regreso", " registrado", hora, r) }
    fun marcarSalida() = checar(TipoDeChecada.SALIDA) { hora, r -> acuseDeLaSalida(hora, r, r.cerradoA?.let(::formatClockInTime)) }

    // T2: identificado y 60 s sin tocar nada, de vuelta al teclado (como un kiosco). Con el acuse en pantalla no corre: «Entendido»
    // cierra la hoja.
    LaunchedEffect(checador, acuse == null) {
        if (acuse == null) checador.volverAlInicioSinTocar { note = "" }
    }
    // T2 · punto 3 (hz:45c542ef:D1): la hoja salió una vez de la pantalla con una identificación en curso y no se supo quién la
    // quitó. Si nadie la cerró (X, Esc, tocar afuera, «Entendido»), la quitó la pantalla de atrás: lo deja dicho en la bitácora.
    val cerradaPor = remember { arrayOfNulls<String>(1) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { android.util.Log.i("⏰", "Hoja del checador fuera de la pantalla: ${cerradaPor[0] ?: "no la cerró nadie (la pantalla de atrás se rehízo)"}") }
    }

    AvoqadoModalBottomSheet(
        onDismissRequest = {
            cerradaPor[0] = "X, Esc o tocar afuera"
            checador.empezarDeNuevo()
            note = ""
            onDismiss()
        },
        sheetState = sheetState,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                // T2: cualquier toque (dedo o mouse) en la hoja cuenta como «alguien la está usando». Initial: antes que los botones.
                .pointerInput(checador) {
                    awaitPointerEventScope {
                        while (true) {
                            if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) checador.tocaron()
                        }
                    }
                }
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(
                    horizontal = AvoqadoTheme.spacing.lg,
                    vertical = if (compactSheetLayout) {
                        AvoqadoTheme.spacing.md
                    } else {
                        AvoqadoTheme.spacing.lg
                    },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Acuse de lo que acabó de registrarse. Ocupa la hoja entera para que
            // no haya duda: antes se cerraba de golpe y el empleado se quedaba sin
            // saber si su entrada quedó, en la pantalla que prueba sus horas.
            acuse?.let { mensaje ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = com.avoqado.pos.designsystem.theme.Success,
                    modifier = Modifier.size(64.dp),
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = "Listo, ${staffData?.name ?: "compañero"}",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                Text(
                    text = mensaje,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))
                PrimaryButton(
                    text = "Entendido",
                    onClick = {
                        cerradaPor[0] = "Entendido"
                        acuse = null
                        checador.empezarDeNuevo()
                        note = ""
                        onDismiss()
                    },
                    fullWidth = true,
                )
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xl))
                return@Column
            }

            // Live clock display (matching iOS: 72pt font)
            Text(
                text = timeDisplay,
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = clockFontSize,
                    fontWeight = FontWeight.Light,
                ),
            )

            Spacer(modifier = Modifier.height(if (compactSheetLayout) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg))

            when (currentScreen) {
                TimeClockScreen.PIN_ENTRY -> {
                    // MARK: - PIN Entry Screen

                    Text(
                        text = "Reloj checador",
                        style = MaterialTheme.typography.headlineMedium,
                    )

                    Spacer(modifier = Modifier.height(if (compactSheetLayout) AvoqadoTheme.spacing.lg else AvoqadoTheme.spacing.xxl))

                    // hz:6ee38407:D3: lo mismo para «Identificar» y para Enter; dos Enter seguidos no identifican dos veces. Tras
                    // identificar, este teclado sigue vivo hasta el siguiente cuadro (con el PIN todavía escrito y `isLoading` ya
                    // libre): por eso también se revisa que la pantalla siga siendo la del PIN.
                    // hz:6ee38407:D3 (Codex r4): se identifica con el PIN que se confirmó; uno rechazado se borra (Codex r2), como en
                    // «Cambiar usuario» y la autorización: si no, sostener Enter repetía la identificación con el mismo PIN.
                    val enviarPin: (String, DelDedo?) -> Unit = enviarPin@{ confirmado, dedo ->
                        if (isLoading || currentScreen != TimeClockScreen.PIN_ENTRY || confirmado.length !in 4..10) return@enviarPin
                        isLoading = true
                        scope.launch {
                            checador.identificar(confirmado, dedo)
                            isLoading = false
                        }
                    }
                    val identificar: () -> Unit = { enviarPin(pin, checador.primeraVez) }

                    TecladoConHuella(
                        venueId = venueId,
                        alDedo = { dedo -> dedo.alTeclado(isLoading, enviarPin) { checador.recordar(it) } },
                        pin = pin,
                        leerPin = { pin },
                        // hz:6ee38407:D3 (Codex r3 #2 y r4 #1): mientras identifica, y ya identificada la persona (este teclado vive
                        // hasta el siguiente cuadro), el PIN no cambia (teclado ni dedo). Si cambiaba, salía «Hola, Ana» y la Entrada
                        // se registraba con el PIN editado, de otra persona.
                        onPinChange = { if (!isLoading && currentScreen == TimeClockScreen.PIN_ENTRY) pin = it },
                        maxLength = 10,
                        minLength = 4,
                        compact = compactSheetLayout,
                        onConfirmar = identificar,
                        aviso = null,   // el error va en su renglón de abajo, como hoy
                        fallo = error,   // y si rechaza el PIN que mandó el dedo, la palomita del «Hola» se quita
                        ocupado = { isLoading || currentScreen != TimeClockScreen.PIN_ENTRY },
                    )

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))

                    // "N dígitos (mínimo 4)" se leía como si 4 fuera el TOPE: con 4
                    // marcados el texto ya no pedía nada más y nadie intentaba un PIN
                    // más largo. El rango real es 4 a 10 en todo el stack.
                    Text(
                        text = if (pin.isEmpty()) {
                            "Entre 4 y 10 dígitos"
                        } else {
                            "${pin.length} de 4 a 10 dígitos"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    error?.let {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                        Text(
                            text = it,
                            color = if (checador.neutro) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

                    PrimaryButton(
                        text = "Identificar",
                        onClick = identificar,
                        enabled = pin.length in 4..10,
                        isLoading = isLoading,
                        fullWidth = true,
                    )
                }

                TimeClockScreen.IDENTIFIED -> {
                    // MARK: - Identified Screen (matching iOS: name + status + actions)

                    val staff = staffData!!

                    Text(
                        text = "Hola, ${staff.name}",
                        style = MaterialTheme.typography.headlineMedium,
                    )

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                    // Status indicator (matching iOS: green/orange dot + label)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                    ) {
                        // El chip tiene que mirar PRIMERO si marcó entrada: antes sólo
                        // miraba onBreak, así que a quien apenas llega —sin registro
                        // alguno— lo saludaba con un punto verde y "Trabajando", justo
                        // encima del botón "Entrada". Un empleado que confía en eso se
                        // va sin marcar y pierde su turno del día.
                        // Una Entrada o Salida sin respuesta pudo quedar: no se presenta lo de antes como actual (Codex r4).
                        val statusColor = when {
                            checador.sinConfirmar -> Warning
                            !staff.clockedIn -> MaterialTheme.colorScheme.onSurfaceVariant
                            staff.onBreak -> Warning
                            else -> Success
                        }
                        // Mismo texto que iOS, que ya lo hacía bien.
                        val statusText = when {
                            checador.sinConfirmar -> "Sin confirmar"
                            !staff.clockedIn -> "No tienes entrada registrada"
                            staff.onBreak -> "En descanso"
                            else -> "Trabajando"
                        }

                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .background(statusColor, CircleShape),
                        )
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = statusColor,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    // Desde qué hora lleva trabajando, como en iOS. Sin esto el
                    // empleado no tiene forma de notar una entrada de ayer que quedó
                    // abierta, y descubre el problema hasta que le pagan mal.
                    staff.clockInTime?.takeIf { staff.clockedIn }?.let { iso ->
                        formatClockInTime(iso)?.let { hora ->
                            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                            Text(
                                text = "Entrada: $hora",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // Role display — traducido, nunca el enum crudo ("WAITER").
                    staff.role?.let { role ->
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                        Text(
                            text = com.avoqado.pos.core.util.RoleDisplay.label(staff.roleDisplayName, role) ?: role,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

                    error?.let {
                        Text(
                            text = it,
                            // Lo que el SERVIDOR tiene («Ya tienes entrada desde…») informa, no es un error (hz:45c542ef:D1).
                            color = if (checador.neutro) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                    }

                    // Optional note field
                    OutlinedTextField(
                        value = note,
                        onValueChange = {
                            note = it
                            checador.tocaron()
                        },
                        placeholder = {
                            Text(
                                "Agregar nota (opcional)",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodyMedium,
                        singleLine = true,
                    )

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

                    // Clock actions (matching iOS)
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                    ) {
                        if (!staff.clockedIn) {
                            PrimaryButton(
                                text = "Entrada",
                                onClick = ::marcarEntrada,
                                isLoading = isLoading,
                                fullWidth = true,
                            )
                        } else {
                            if (!staff.onBreak) {
                                PrimaryButton(
                                    text = "Iniciar descanso",
                                    onClick = checador::elegirDescanso,
                                    isLoading = isLoading,
                                    fullWidth = true,
                                )
                            } else {
                                PrimaryButton(
                                    text = "Terminar descanso",
                                    onClick = ::terminarDescanso,
                                    isLoading = isLoading,
                                    fullWidth = true,
                                )
                            }
                            PrimaryButton(
                                text = "Salida",
                                onClick = ::marcarSalida,
                                isLoading = isLoading,
                                fullWidth = true,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

                    // hz:45c542ef:D4: sin internet la caja no sabe si checó en otro aparato: la persona sí.
                    if (staff.sinInternet) {
                        Text(
                            text = "Sin conexión: es lo último que supo este aparato. ¿No es así?",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        TextButton(onClick = { if (staff.clockedIn) marcarEntrada() else marcarSalida() }, enabled = !isLoading) {
                            Text(if (staff.clockedIn) "Marcar entrada" else "Marcar salida")
                        }
                    }
                    // Su descanso (o hasta su entrada) pudo empezar en otro aparato que todavía no lo sube (hz:47a60776:D7).
                    if (ofreceRegreso(staff)) {
                        if (!staff.sinInternet) {
                            Text(
                                text = "¿Regresas de un descanso?",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                        TextButton(onClick = ::marcarRegreso, enabled = !isLoading) { Text("Terminar descanso") }
                    }

                    // "Cambiar usuario" button (matching iOS)
                    TextButton(onClick = {
                        checador.empezarDeNuevo()
                        note = ""
                    }) {
                        Text("Cambiar usuario")
                    }
                }

                TimeClockScreen.SELFIE -> {
                    // MARK: - Foto de entrada (el negocio la pide; se ve en Asistencia del panel)

                    Text(
                        text = "Foto de entrada",
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xs))
                    Text(
                        text = "Este negocio pide una foto al marcar tu entrada.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

                    // hz:45c542ef:D1: un `HUELLA_PIN_VIEJO` aquí también regresa al teclado (nunca se reintenta con ese PIN).
                    fun marcarEntradaCon(selfie: ByteArray?) = checar(TipoDeChecada.ENTRADA, foto = selfie) { hora, r ->
                        when {
                            selfie == null -> acuseDeLaChecada("Entrada", " registrada", hora, r, ", sin foto (este aparato no pudo tomarla)")
                            r.guardadaAqui || r.fotoGuardada -> acuseDeLaChecada("Entrada", " registrada", hora, r, ", con tu foto")
                            else -> acuseDeLaChecada("Entrada", " registrada", hora, r) + " Tu foto no se pudo guardar: tu gerente la verá «Sin foto»."
                        }
                    }

                    SelfieDeEntrada(
                        enviando = isLoading,
                        onFoto = { jpeg -> marcarEntradaCon(jpeg) },
                        onSinCamara = { marcarEntradaCon(null) },
                        onCancelar = {
                            error = null
                            currentScreen = TimeClockScreen.IDENTIFIED
                        },
                    )

                    error?.let {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                        Text(
                            text = it,
                            color = if (checador.neutro) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                TimeClockScreen.BREAK_SELECTION -> {
                    // MARK: - Break Selection Screen (matching iOS: 3 break types)

                    Text(
                        text = "Tipo de descanso",
                        style = MaterialTheme.typography.headlineMedium,
                    )

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                    ) {
                        defaultBreakTypes.forEach { breakType ->
                            PrimaryButton(
                                text = "${breakType.duration} ${breakType.name}",
                                onClick = { iniciarDescanso(breakType) },
                                isLoading = isLoading,
                                fullWidth = true,
                            )
                        }
                    }

                    error?.let {
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                        Text(
                            text = it,
                            color = if (checador.neutro) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

                    TextButton(onClick = {
                        currentScreen = TimeClockScreen.IDENTIFIED
                    }) {
                        Text("Cancelar")
                    }
                }
            }

            Spacer(modifier = Modifier.height(if (compactSheetLayout) AvoqadoTheme.spacing.lg else AvoqadoTheme.spacing.xxxl))
        }
    }
}

/**
 * "2026-07-28T21:39:00.000Z" → "15:39" en la zona del local.
 *
 * Devuelve null si el server manda algo que no se puede leer: es preferible no
 * pintar la hora a pintar una equivocada en un dato que decide cuánto se le
 * paga a alguien.
 */
/** Hora del NEGOCIO para el acuse — no la del aparato: un reloj mal puesto haría que
 *  el acuse de una checada cante una hora que no cuadra con lo que registró el server. */
private fun horaActual(): String =
    com.avoqado.pos.core.util.VenueTimeZone.now()
        .format(DateTimeFormatter.ofPattern("HH:mm"))

/**
 * Lo que se le dice al registrarse. Si se quedó guardada en la caja (hz:45c542ef:D4), con todas sus letras; sin «Sin conexión» cuando hay
 * internet y el SERVIDOR sólo tardó.
 */
internal fun acuseDeLaChecada(que: String, verbo: String, hora: String, r: ChecadaRegistrada, detalle: String = ""): String {
    if (!r.guardadaAqui) return "$que$verbo a las $hora$detalle."
    val sola = if (verbo.endsWith("a")) "sola" else "solo"   // la entrada, la salida · el descanso, el regreso
    return "$que a las $hora$detalle · ${if (r.sinConexion) "Sin conexión: se" else "Se"} guardó en este aparato y sube $sola."
}

/** «Terminar descanso» para quien aquí no aparece en uno. Sin firma no: esa ruta contesta que no está en descanso. */
internal fun ofreceRegreso(staff: StaffData): Boolean =
    staff.firma != null && !staff.onBreak && (staff.clockedIn || staff.sinInternet || staff.entradaEnEspera)

/** [cerradoA]: el turno ya estaba cerrado a esa hora (a las 4:00, o lo corrigió el gerente) y esta salida no lo cambió. No se dice «registrada». */
internal fun acuseDeLaSalida(hora: String, r: ChecadaRegistrada, cerradoA: String?): String {
    if (r.cerradoA != null) return "Ese turno ya se cerró${cerradoA?.let { " a las $it" }.orEmpty()}. Tu salida de las $hora quedó anotada para tu gerente."
    // Las horas netas del SERVIDOR (sin descansos); la caja nunca las resta a mano (W3).
    return acuseDeLaChecada("Salida", " registrada", hora, r) + r.horas?.let { " Trabajaste ${horasEnPalabras(it)}." }.orEmpty()
}

/** Las horas netas del SERVIDOR en palabras: 5.33 → «5 h 20 min». */
internal fun horasEnPalabras(horas: Double): String {
    val minutos = Math.round(horas * 60)
    val h = minutos / 60
    val resto = minutos % 60
    return when {
        h > 0 && resto > 0 -> "$h h $resto min"
        h > 0 -> "$h h"
        else -> "$resto min"
    }
}

private fun formatClockInTime(iso: String): String? = try {
    java.time.Instant.parse(iso)
        .let { com.avoqado.pos.core.util.VenueTimeZone.at(it) }
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
} catch (_: Exception) {
    null
}
