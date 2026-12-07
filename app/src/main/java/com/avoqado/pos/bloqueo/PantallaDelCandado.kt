package com.avoqado.pos.bloqueo

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.timeclock.presentation.PinPadView
import kotlinx.coroutines.launch

/*
 * Bloqueo de pantalla con PIN (hz:5e806e4b). Lo que se ve, igual en ANDROID y en WINDOWS: el candado (lo pone en su ventana
 * `VentanaDelCandado` de cada plataforma), la franja del POS y el ajuste de Más › Ajustes › Este aparato, como en los mockups
 * aprobados (Bloqueada, OtraPersona, Main y SinPermiso).
 */

/** ¿El candado deja escribir y mandar un PIN? No mientras manda uno, en la espera de 3 rechazados ni mientras sube lo de reservas. */
internal fun aceptaPin(estado: EstadoDelCandado, ocupado: Boolean): Boolean =
    !estado.enviando && estado.esperaSegundos <= 0 && !ocupado

/**
 * El candado: teclado de PIN que se usa con el dedo o el mouse (en WINDOWS el teclado físico se descarta) y cabe en la ventana; si
 * es chica, se desplaza. «Cerrar sesión» siempre a la vista, con el aviso de su freno ([avisoDeSesion]) aquí mismo.
 */
@Composable
fun PantallaDelCandado(
    estado: EstadoDelCandado,
    encabezado: String,
    avisoDeSesion: String?,
    onEntrar: suspend (String) -> Unit,
    onCerrarSesion: () -> Unit,
    onCerrarAviso: () -> Unit,
    /** hz:ea4f509b:D6: el freno por cambios de reservas sin subir trae «Reintentar». */
    onReintentar: (() -> Unit)? = null,
    /** hz:ea4f509b:D6 (Codex r4 #7 y #9): sube lo de reservas antes de salir; nadie entra ni vuelve a tocar «Cerrar sesión». */
    ocupado: Boolean = false,
) {
    var pin by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val enEspera = estado.esperaSegundos > 0
    // Con la espera de 3 PIN rechazados, dígitos y «Entrar» en gris con la cuenta regresiva; «Cerrar sesión» siempre activo.
    val puedeEntrar = pin.length in 4..10 && aceptaPin(estado, ocupado)
    val entrar: () -> Unit = entrar@{
        if (!puedeEntrar) return@entrar
        // Se manda el PIN que se confirmó y se borra de la pantalla en el mismo toque (como «Cambiar usuario»).
        val confirmado = pin
        pin = ""
        scope.launch { onEntrar(confirmado) }
    }
    val loQueDice: @Composable () -> Unit = {
        Icon(
            imageVector = Icons.Outlined.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(32.dp),
        )
        Text(
            text = encabezado,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Text(
            text = "Escribe tu PIN",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = "Entra quien lo escriba, con su nombre y sus permisos.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        // Si otra persona no puede entrar, se dice ANTES de escribir.
        estado.avisoDelRelevo?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
    val teclado: @Composable () -> Unit = {
        Column(modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            // La cuenta regresiva se lee completa; los dígitos, en gris, no hacen nada mientras corre.
            if (enEspera) {
                Text(
                    text = textoDeEspera(estado.esperaSegundos),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }
            Box(modifier = Modifier.alpha(if (enEspera) 0.38f else 1f)) {
                PinPadView(
                    pin = pin,
                    leerPin = { pin },
                    onPinChange = { if (aceptaPin(estado, ocupado)) pin = it },
                    maxLength = 10,
                    minLength = 4,
                    compact = true,
                    onConfirmar = entrar,
                    aviso = if (enEspera) null else estado.error,
                )
            }
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            PrimaryButton(
                text = "Entrar",
                onClick = entrar,
                enabled = puedeEntrar,
                isLoading = estado.enviando,
                fullWidth = true,
            )
        }
    }
    val aNombreDe: @Composable () -> Unit = {
        if (estado.nombre.isNotBlank()) {
            Text(
                text = "Ahora está a nombre de ${estado.nombre}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                // QA D3 (1-dic): en la HDMI de la D3 (1280×800 px ≈ 853×533 dp) una columna no cabía: «Entrar» salía cortado y «Ahora
                // está a nombre de…» quedaba escondido. Apaisada y baja ⇒ dos columnas: lo que dice a la izquierda, el teclado a la derecha.
                // Dos columnas sólo si a cada una le alcanza para el teclado completo; si no, una que se desplaza (Codex bloqueo r4).
                val anchoDeColumna = (maxWidth - AvoqadoTheme.spacing.lg * 2 - AvoqadoTheme.spacing.xl) / 2
                val dosColumnas = maxWidth > maxHeight && maxHeight < ALTO_PARA_UNA_COLUMNA && anchoDeColumna >= ANCHO_DEL_TECLADO
                val separacion = Arrangement.spacedBy(AvoqadoTheme.spacing.md, Alignment.CenterVertically)
                if (dosColumnas) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xl),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = separacion,
                        ) {
                            loQueDice()
                            aNombreDe()
                        }
                        Column(
                            modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = separacion,
                        ) { teclado() }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.xl),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = separacion,
                    ) {
                        loQueDice()
                        teclado()
                        aNombreDe()
                    }
                }
            }
            // «Cerrar sesión» y el aviso de su freno, fijos abajo y fuera de lo que se desplaza: siempre a la vista, también en una ventana
            // chica de WINDOWS (Codex bloqueo r2; founder, «A, en reposo»).
            avisoDeSesion?.let { aviso ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                    modifier = Modifier.widthIn(max = 420.dp).padding(horizontal = AvoqadoTheme.spacing.md),
                ) {
                    Column(modifier = Modifier.padding(AvoqadoTheme.spacing.md), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(aviso, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!ocupado) Row {
                            onReintentar?.let { TextButton(onClick = it) { Text("Reintentar") } }
                            TextButton(onClick = onCerrarAviso) { Text(if (onReintentar == null) "Entendido" else "Cerrar") }
                        }
                    }
                }
            }
            TextButton(onClick = onCerrarSesion, enabled = !ocupado, modifier = Modifier.padding(bottom = AvoqadoTheme.spacing.sm)) {
                Text("Cerrar sesión")
            }
        }
    }
}

/**
 * La franja del POS cuando el ajuste está prendido pero el candado todavía no se arma: sin verificador ⇒ con teclado (se aprende el
 * PIN con el SERVIDOR); sin PIN ⇒ sin teclado. Sin franja ⇒ no pinta nada.
 */
@Composable
fun FranjaDelBloqueo(armado: Armado, onAprender: suspend (String) -> String?) {
    val texto = textoDeLaFranja(armado) ?: return
    var conTeclado by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(AvoqadoTheme.spacing.sm))
            Text(
                text = texto,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            if (armado == Armado.FALTA_APRENDER) {
                TextButton(onClick = { conTeclado = true }) { Text("Escribir PIN") }
            }
        }
    }
    if (conTeclado && armado == Armado.FALTA_APRENDER) {
        AprenderPin(onAprender = onAprender, onListo = { conTeclado = false })
    }
}

@Composable
private fun AprenderPin(onAprender: suspend (String) -> String?, onListo: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var enviando by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val activar: () -> Unit = activar@{
        if (enviando || pin.length !in 4..10) return@activar
        enviando = true
        val confirmado = pin
        scope.launch {
            val resultado = onAprender(confirmado)
            enviando = false
            pin = ""
            if (resultado == null) onListo() else error = resultado
        }
    }
    AvoqadoDialog(
        title = "Activar el bloqueo",
        description = "Escribe tu PIN para activar el bloqueo en este aparato.",
        onDismiss = onListo,
        dismissOnClickOutside = false,
        actionButton = {
            PrimaryButton(text = "Activar", onClick = activar, enabled = pin.length in 4..10 && !enviando, isLoading = enviando, fullWidth = true)
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            PinPadView(
                pin = pin,
                leerPin = { pin },
                onPinChange = { if (!enviando) { pin = it; error = null } },
                maxLength = 10,
                minLength = 4,
                compact = true,
                onConfirmar = activar,
                aviso = error,
            )
        }
    }
}

/**
 * Más › Ajustes › Este aparato › «Bloqueo de pantalla»: la página (el título lo pone Ajustes). Editable con ADMIN_UP; los demás lo ven
 * en gris. Sólo con red: un 403 se dice con su mensaje y el interruptor vuelve a su valor (lo que se ve es lo que el SERVIDOR ya
 * guardó). Lo que se lee aquí lo busca el buscador de Ajustes (`catalogoDelPos`, F8).
 */
@Composable
fun ContenidoDelBloqueoDePantalla(
    ajuste: AjusteDelBloqueo,
    puedeCambiar: Boolean,
    nombreDeLaSesion: String?,
    onGuardar: suspend (prendido: Boolean?, minutos: Int?) -> String?,
    modifier: Modifier = Modifier,
) {
    var guardando by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun guardar(prendido: Boolean? = null, minutos: Int? = null) {
        if (guardando || !puedeCambiar) return
        guardando = true
        error = null
        scope.launch {
            error = onGuardar(prendido, minutos)
            guardando = false
        }
    }
    val activo = puedeCambiar && !guardando
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(AvoqadoTheme.spacing.lg),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Bloquear la pantalla con PIN", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Si nadie toca la pantalla, se tapa y pide PIN para volver a entrar. Viene apagado.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = ajuste.prendido, onCheckedChange = { guardar(prendido = it) }, enabled = activo)
        }
        Text("Se bloquea después de", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            AjusteDelBloqueo.MINUTOS.forEach { m ->
                FilterChip(
                    selected = ajuste.minutos == m,
                    onClick = { if (ajuste.minutos != m) guardar(minutos = m) },
                    label = { Text("$m min") },
                    enabled = activo && ajuste.prendido,
                )
            }
        }
        Text("sin que nadie la toque", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "Se tapa sólo la pantalla del POS (la que usa el personal), sea la chica o la grande. La pantalla del cliente y el kiosco nunca se tapan.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Para entrar, cada quien escribe su propio PIN: el sistema reconoce quién es y entra con su nombre y sus permisos, como " +
                "«Cambiar usuario». Sin internet sólo entra quien tiene la sesión" +
                (nombreDeLaSesion?.let { " (hoy, $it)." } ?: "."),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            if (puedeCambiar) {
                "Sólo administradores, propietarios y superadmin pueden cambiar esto. En todos los planes."
            } else {
                "Sólo un administrador o propietario puede cambiarlo. Pídeselo, o lo cambian desde el DASHBOARD."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    }
}

/** El subtítulo del renglón de Ajustes. */
fun subtituloDelBloqueo(a: AjusteDelBloqueo): String =
    if (a.prendido) "Prendido · se bloquea a los ${a.minutos} min" else "Apagado"

/** Más bajo que esto y apaisada, el candado va en dos columnas (QA D3: la HDMI de la D3 mide ~533 dp de alto). */
private val ALTO_PARA_UNA_COLUMNA = 640.dp

/** Lo menos que necesita el teclado compacto: tres teclas de 56 dp en el 82 % del ancho (≈ 205 dp) y «Entrar» con aire. */
private val ANCHO_DEL_TECLADO = 240.dp
