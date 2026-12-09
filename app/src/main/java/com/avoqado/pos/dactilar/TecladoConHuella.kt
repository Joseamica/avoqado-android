package com.avoqado.pos.dactilar

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.timeclock.presentation.PinPadView
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DactilarEntryPoint {
    fun escuchaDelDedo(): EscuchaDelDedo
    fun dedoAPin(): DedoAPin
}

/**
 * El teclado de PIN que además escucha el lector de huellas (hz:45c542ef:D1). Recibe los mismos parámetros que [PinPadView], tal cual.
 *
 * - Con lector, caja activada y huellas en la sucursal, arriba del teclado dice «Pon tu dedo o escribe tu PIN» (o «No reconocí…»,
 *   las dos de la pausa). Sin eso se ve exactamente el teclado de hoy, y el PIN sigue igual en los dos casos.
 * - Al reconocer a alguien llama [alDedo] con lo que decidió [DedoAPin]: con `PrimeraVez` dice «Hola, {nombre}. Primera vez con tu
 *   huella en esta caja: escribe tu PIN» (o «Hola, {nombre}. Tu PIN cambió: escríbelo una vez», si el SERVIDOR rechazó el que la caja
 *   tenía) y deja teclear.
 * - Mientras está en pantalla quiere el dedo con [prioridad]; el candado usa [Prioridad.CANDADO].
 * - [venueId] `null`: sólo el teclado de hoy, sin escuchar el dedo (un PIN que no puede viajar con huella).
 */
@Composable
fun TecladoConHuella(
    venueId: String?,
    prioridad: Prioridad = Prioridad.TECLADO,
    alDedo: (DelDedo) -> Unit,
    aviso: String?,
    pin: String,
    onPinChange: (String) -> Unit,
    leerPin: () -> String,
    maxLength: Int = 10,
    minLength: Int = 4,
    compact: Boolean = false,
    onConfirmar: (() -> Unit)? = null,
) {
    val dactilar = rememberDelDedo(venueId)
    TecladoConHuella(
        dactilar?.first, dactilar?.second, venueId, prioridad, alDedo, aviso,
        pin, onPinChange, leerPin, maxLength, minLength, compact, onConfirmar,
    )
}

/** El lector y qué hace con un dedo, del inyector de la app. Sin inyector (una vista previa, una prueba sin la app armada) o sin sucursal, null. */
@Composable
internal fun rememberDelDedo(venueId: String?): Pair<EscuchaDelDedo, DedoAPin>? {
    val contexto = LocalContext.current
    val sinDedo = venueId == null
    return remember(contexto, sinDedo) {
        if (sinDedo) return@remember null
        runCatching {
            EntryPointAccessors.fromApplication(contexto.applicationContext, DactilarEntryPoint::class.java)
                .let { it.escuchaDelDedo() to it.dedoAPin() }
        }.onFailure {
            // El teclado sigue sólo con PIN; que no sea en silencio (revisión final). Sólo la clase: nada del lector ni del PIN.
            Log.w("TecladoConHuella", "El lector de huellas no se pudo conectar al teclado (${it.javaClass.simpleName})")
        }.getOrNull()
    }
}

@Composable
internal fun TecladoConHuella(
    escucha: EscuchaDelDedo?,
    dedoAPin: DedoAPin?,
    venueId: String?,
    prioridad: Prioridad = Prioridad.TECLADO,
    alDedo: (DelDedo) -> Unit,
    aviso: String?,
    pin: String,
    onPinChange: (String) -> Unit,
    leerPin: () -> String,
    maxLength: Int = 10,
    minLength: Int = 4,
    compact: Boolean = false,
    onConfirmar: (() -> Unit)? = null,
    /** El candado ya dice «Pon tu dedo o escribe tu PIN» en su título: aquí sólo lo demás («No reconocí…», «Hola…», la pausa). */
    ponTuDedoEnElTitulo: Boolean = false,
) {
    var linea by remember { mutableStateOf(AvisoDelDedo.PON_TU_DEDO.texto) }
    val disponible = if (escucha != null && dedoAPin != null && venueId != null) {
        val alDedoVigente by rememberUpdatedState(alDedo)
        LaunchedEffect(escucha, venueId, prioridad) {
            // El aviso y quien puso el dedo llegan en orden, en este mismo hilo: el «Hola» queda hasta el siguiente aviso.
            escucha.escuchar(venueId, prioridad) { huella ->
                val que = dedoAPin.que(venueId, huella)
                linea = if (que is DelDedo.PrimeraVez) textoDePrimeraVez(que) else AvisoDelDedo.PON_TU_DEDO.texto
                alDedoVigente(que)
            }.collect { linea = it.texto }
        }
        remember(escucha, venueId) { escucha.disponible(venueId) }.collectAsState().value
    } else {
        false
    }

    // Un solo lugar para el teclado: que aparezca o se vaya la línea del dedo no le quita el foco ni lo que lleva tecleado.
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        if (disponible && !(ponTuDedoEnElTitulo && linea == AvisoDelDedo.PON_TU_DEDO.texto)) {
            Text(
                text = linea,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        PinPadView(
            pin = pin,
            onPinChange = onPinChange,
            leerPin = leerPin,
            maxLength = maxLength,
            minLength = minLength,
            compact = compact,
            onConfirmar = onConfirmar,
            aviso = aviso,
        )
    }
}

/**
 * Lo que cada teclado hace con un dedo, igual en todos: el PIN de la cajita se manda solo y sin pintarlo, como si se hubiera tecleado
 * y confirmado ([enviarPin] revisa si ya se manda algo); la «Primera vez» se recuerda, si no se está mandando nada, para que viaje
 * con lo que se teclee después.
 */
fun DelDedo.alTeclado(enviando: Boolean, enviarPin: (pin: String, dedo: DelDedo) -> Unit, recordar: (DelDedo.PrimeraVez) -> Unit) {
    when (this) {
        is DelDedo.MandarPin -> enviarPin(pin, this)
        is DelDedo.PrimeraVez -> if (!enviando) recordar(this)
    }
}

/** «{nombre}» es el nombre de pila. Con el PIN cambiado, lo dice (sesión del dedo, 9-dic): no es su primera vez. */
private fun textoDePrimeraVez(dedo: DelDedo.PrimeraVez): String {
    val hola = "Hola, ${dedo.huella.nombre.trim().substringBefore(' ')}."
    return if (dedo.pinCambio) "$hola Tu PIN cambió: escríbelo una vez" else "$hola Primera vez con tu huella en esta caja: escribe tu PIN"
}
