package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.PedidoDelPapel
import com.avoqado.pos.cashdrawer.domain.EfectivoAntesDeAbrir
import com.avoqado.pos.cashdrawer.domain.PuertaDeLaCaja
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.sinElSegundoToque
import com.avoqado.pos.designsystem.components.yaSePudoLeerTrasCambiar
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.SobranteQueNoLlegaALaHoja

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OpenDrawerSheet(
    onConfirm: (amountCents: Int, papel: PedidoDelPapel) -> Unit,
    onDismiss: () -> Unit,
    /**
     * Lo ya cobrado en efectivo con la caja cerrada: el SERVIDOR lo suma solo al abrir, así que se pide el fondo SIN eso. 🔴 Sin valor por
     * default a propósito (hz:nube0000:nadb8e1e): «Caja» no lo pasaba, compilaba igual y un corte firmó un faltante que no existía.
     */
    antes: EfectivoAntesDeAbrir?,
    /** vc-r3-final #4: todavía no se sabe lo cobrado antes de abrir: el botón dice «Revisando…» y no se puede tocar. */
    revisando: Boolean,
    /** hz:308c6202:D1: el interruptor del papel para firmar, como lo dejó este aparato. Sin default por lo mismo que [antes]. */
    imprimir: Boolean,
    // Task 16 (hz:de3ca3e4:D1): lo que cambia cuando la hoja la pide un COBRO.
    titulo: String = "Abrir caja",
    abriendo: Boolean = false,
    error: String? = null,
) {
    var amountText by rememberSaveable { mutableStateOf("") }
    // null = todavía no es un importe. Función y no valor: el botón lo lee AL TOCARLO; el de cuando se pintó puede ir una cifra atrás.
    fun fondoCents(): Int? = amountText.toDoubleOrNull()?.let { (it * 100).roundToInt() } // Codex 3ª: toInt() truncaba centavos al abrir

    // hz:1d0a1223:D1: contar el fondo pieza por pieza, opcional (ver [CloseDrawerSheet]).
    var conteo by rememberSaveable(stateSaver = ConteoSaver) { mutableStateOf(ConteoDeEfectivo()) }
    var contando by rememberSaveable { mutableStateOf(false) }
    var conPapel by rememberSaveable { mutableStateOf(imprimir) }

    val abriendoAhora by rememberUpdatedState(abriendo)
    val contandoAhora by rememberUpdatedState(contando)
    // El segundo toque de un doble toque no contesta la pantalla que acaba de salir: al volver de contar no contesta nada de la hoja ni la
    // cierra; al entrar a contar no cae en otra pieza. Una sola regla para todas: botón por botón siempre faltaba uno (Codex r5, r6 y r7).
    val sinRebote = yaSePudoLeerTrasCambiar(contando)
    val sinReboteAhora by rememberUpdatedState(sinRebote)
    val filtro = sinElSegundoToque(ya = sinRebote, soloAhiMismo = contando)
    val quitar = { if (contandoAhora) contando = false else if (sinReboteAhora) onDismiss() }
    AvoqadoModalBottomSheet(
        onDismissRequest = quitar,
        // Mientras abre no se esconde (atrás, Esc, arrastrar, tocar fuera ni la X de Windows): quedaba invisible encima del cobro, se
        // tragaba los toques y, si fallaba, nadie veía el error (hz:7bbc2870:D1). Igual que [PayInOutSheet].
        sheetState = estadoDeHojaDeCaja { it != SheetValue.Hidden || !(abriendoAhora || contandoAhora || !conteo.vacio || !sinReboteAhora) },
        anchoDeLaHoja = if (contando) ANCHO_AL_CONTAR else BottomSheetDefaults.SheetMaxWidth,
        conXPropia = abriendo || contando,
        xApagada = !sinRebote,
        alAtras = quitar,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        if (contando) {
            ContarEfectivo(
                conteo = conteo,
                // Lo ya cobrado se suma solo: contarlo también aquí firmaría un faltante que no existe. Texto fijo, sin el importe: ése llega
                // después o cambia, y al crecer el renglón los «+» se movían bajo el dedo (Codex r10 #2). El importe está en la hoja.
                instruccion = "Cuenta sólo el fondo con el que empieza la caja, sin lo que ya se cobró hoy.",
                onCambiar = { cambio -> conteo = cambio(conteo) },
                onVolver = { contando = false },
                onUsar = {
                    amountText = conteo.textoDelCampo
                    contando = false
                },
                modifier = filtro,
            )
            return@AvoqadoModalBottomSheet
        }
        val foco = LocalFocusManager.current // el de la ventana de la hoja, no el de la pantalla de atrás
        Column(
            modifier = Modifier
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .fillMaxWidth()
                .then(filtro)
                // Al deslizarse, la rueda del mouse bajaría la hoja sin «soltarla»: mientras abre no le llega, como en [CloseDrawerSheet].
                .then(if (abriendo || !conteo.vacio) Modifier.nestedScroll(SobranteQueNoLlegaALaHoja) else Modifier)
                // En una ventana baja (WINDOWS) «Abrir caja» sigue al alcance con los renglones de lo ya cobrado, como en «Cerrar caja».
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AvoqadoTheme.spacing.lg)
                .padding(bottom = AvoqadoTheme.spacing.xxxl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = titulo,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            Text(
                text = "Ingresa el monto inicial de efectivo en caja.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            PuertaDeLaCaja.lineaAntesDeAbrir(antes)?.let { linea ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = linea,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            OutlinedTextField(
                value = amountText,
                onValueChange = { newValue ->
                    // Sólo dígitos y un punto, y nada que no quepa en centavos (son Int): lo que se ve es lo que se guarda.
                    if (newValue.matches(Regex("^\\d*\\.?\\d{0,2}$")) && (newValue.toDoubleOrNull() ?: 0.0) * 100 <= Int.MAX_VALUE) {
                        amountText = newValue
                    }
                },
                label = { Text(PuertaDeLaCaja.etiquetaDelFondo(antes) ?: "Monto inicial ($)") },
                supportingText = PuertaDeLaCaja.conCuantoEmpieza(fondoCents() ?: 0, antes)?.let { cuenta ->
                    { Text(cuenta, style = MaterialTheme.typography.bodyMedium) }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            )
            LlamadaAContar(conteo, fondoCents(), enabled = !abriendo) { contando = true }
            InterruptorDelPapel(conPapel, enabled = !abriendo) { conPapel = it }

            if (error != null) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            Button(
                onClick = {
                    foco.clearFocus() // baja el teclado: si no abrió, el motivo quedaba debajo
                    fondoCents()?.let { onConfirm(it, PedidoDelPapel(conPapel, conteo)) }
                },
                enabled = sinRebote && !abriendo && !revisando && fondoCents() != null,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text(
                    text = if (revisando) "Revisando…" else "Abrir caja",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (!conteo.vacio && !LocalEsEscritorio.current) {
                // Con algo contado, tocar fuera ya no la cierra: la salida tiene que verse (en WINDOWS está la X).
                TextButton(onClick = quitar, enabled = !abriendo && sinRebote, modifier = Modifier.fillMaxWidth().padding(top = AvoqadoTheme.spacing.sm)) {
                    Text("Cancelar", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
