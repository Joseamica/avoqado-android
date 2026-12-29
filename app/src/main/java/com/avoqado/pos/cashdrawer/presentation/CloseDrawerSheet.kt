package com.avoqado.pos.cashdrawer.presentation

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avoqado.pos.cashdrawer.data.CierreConFondo
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.ConteoSospechoso
import com.avoqado.pos.cashdrawer.data.CuentaDelCierre
import com.avoqado.pos.cashdrawer.data.PreferenciasDelCierre
import com.avoqado.pos.cashdrawer.data.RetiroDelDia
import com.avoqado.pos.cashdrawer.data.SospechaDeConteo
import com.avoqado.pos.designsystem.components.AvoqadoDialog
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.LocalEsEscritorio
import com.avoqado.pos.designsystem.components.sinElSegundoToque
import com.avoqado.pos.designsystem.components.yaSePudoLeer
import com.avoqado.pos.designsystem.components.yaSePudoLeerTrasCambiar
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Error
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.SobranteQueNoLlegaALaHoja
import androidx.compose.ui.input.nestedscroll.nestedScroll

/** Lo que dice la hoja mientras el cierre va en camino ([CashDrawerViewModel.cerrandoCaja]). */
internal const val GUARDANDO_EL_CIERRE = "Guardando el cierre…"

/** Cuántos retiros se listan en la hoja antes de resumir «y N más». */
private const val RETIROS_VISIBLES = 4

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloseDrawerSheet(
    expectedAmountCents: Int,
    onConfirm: (actualAmountCents: Int, note: String?, fondoCents: Int?) -> Unit,
    onDismiss: () -> Unit,
    onClosed: ((actualAmountCents: Int) -> Unit)? = null,
    /**
     * Los retiros de la sesión y el efectivo cobrado (Testarudo 6-sep, ver [ConteoSospechoso]).
     * Sirven para dos cosas: listar en la hoja lo que YA salió del cajón, y reconocer un «conteo»
     * que en realidad es uno de esos números. Ninguno revela el esperado.
     */
    retiros: List<RetiroDelDia> = emptyList(),
    efectivoCobradoCents: Int = 0,
    /**
     * El cierre va en camino ([CashDrawerViewModel.cerrandoCaja]): el botón se apaga. Si falla (Codex llave r5 #4: la cola no lo
     * guardó en WINDOWS), vuelve a prenderse con el importe capturado para reintentar aquí mismo.
     */
    cerrando: Boolean = false,
    /** Lo que este aparato recuerda del «fondo para mañana» (D6): el interruptor y el campo empiezan ahí. */
    preferencias: PreferenciasDelCierre = PreferenciasDelCierre(),
    /**
     * Plan v12 §9 (hz:de3ca3e4:D1): «Última actividad de Barra: 20:45» por cada otra caja POS callada que dice el SERVIDOR. Sólo
     * informa (lo que cobraron sin red llegará después del corte); vacía si la lectura falló o no hay ninguna.
     */
    actividadDeOtrosAparatos: List<String> = emptyList(),
    /** hz:0e9fdf20:D24: dinero que se movió en esta caja y no se sabe si quedó registrado. No impide cerrar. */
    porRevisar: List<String> = emptyList(),
) {
    var amountText by rememberSaveable { mutableStateOf("") }
    // hz:1d0a1223:D1: contar pieza por pieza, opcional. Vive y muere con la hoja: guardado fuera de ella podía aparecer en otro turno.
    var conteo by rememberSaveable(stateSaver = ConteoSaver) { mutableStateOf(ConteoDeEfectivo()) }
    var contando by rememberSaveable { mutableStateOf(false) }
    var noteText by rememberSaveable { mutableStateOf("") }
    var sospechaPendiente by remember { mutableStateOf<SospechaDeConteo?>(null) }
    var conFondo by rememberSaveable { mutableStateOf(preferencias.prendido) }
    var fondoText by rememberSaveable { mutableStateOf(preferencias.fondoCents?.let { "${it / 100}.${(it % 100).toString().padStart(2, '0')}" }.orEmpty()) }

    // P2 Codex: `toInt()` TRUNCA — $128.14 → 12813.999… → $128.13 y un centavo de faltante inventado. iOS redondea.
    // Funciones y no valores: el botón los lee AL TOCARLO; los de cuando se pintó pueden ir una cifra atrás (como en [OpenDrawerSheet]).
    fun contadoCents(): Int? = amountText.toDoubleOrNull()?.let { (it * 100).roundToInt() }
    // Lo tecleado en el campo del fondo (`0` es válido: se retira todo). `fondoCents` es `null` con el interruptor apagado.
    fun fondoTecleado(): Int? = CierreConFondo.fondoDeTexto(fondoText)
    fun fondoCents(): Int? = if (conFondo) fondoTecleado() else null

    fun confirmar() {
        // Doble toque (visto en /full-testing 27-ago): el botón se apaga con [cerrando] y el ViewModel ignora un segundo cierre en
        // vuelo ([CashDrawerViewModel.closeSession]).
        if (!CierreConFondo.puedeCerrar(contadoCents(), conFondo, fondoTecleado(), cerrando)) return
        val contado = contadoCents() ?: return
        onConfirm(contado, noteText.ifBlank { null }, fondoCents())
        onClosed?.invoke(contado)
    }

    // Mientras guarda no se esconde (arrastrar, tocar fuera, Atrás, Esc): si falla, lo contado sigue aquí (hz:d07a9dd4:D2).
    val cerrandoAhora by rememberUpdatedState(cerrando)
    val contandoAhora by rememberUpdatedState(contando)
    // El segundo toque de un doble toque no contesta la pantalla que acaba de salir: al volver de contar o del aviso no contesta nada de la hoja ni la
    // cierra; al entrar a contar no cae en otra pieza. Una sola regla para todas: botón por botón siempre faltaba uno (Codex r5, r6 y r7).
    val sinRebote = yaSePudoLeerTrasCambiar(contando to (sospechaPendiente != null))
    val sinReboteAhora by rememberUpdatedState(sinRebote)
    val filtro = sinElSegundoToque(ya = sinRebote, soloAhiMismo = contando)
    // Contando, «atrás» y Esc regresan a la hoja. Contando o con algo contado, arrastrar o tocar fuera no la bajan: se perdería la cuenta.
    val quitar = { if (contandoAhora) contando = false else if (!cerrandoAhora && sinReboteAhora) onDismiss() }
    val hoja = estadoDeHojaDeCaja { it != SheetValue.Hidden || !(cerrandoAhora || contandoAhora || !conteo.vacio || !sinReboteAhora) }
    // Si ya venía bajando cuando empezó a guardar (la X de Windows), o Material la acomoda escondida al cambiar de alto a medio
    // arrastre, regresa: escondida taparía la app sin verse.
    LaunchedEffect(cerrando, hoja.currentValue) { if (cerrando) hoja.show() }
    AvoqadoModalBottomSheet(
        onDismissRequest = quitar,
        sheetState = hoja,
        anchoDeLaHoja = if (contando) ANCHO_AL_CONTAR else BottomSheetDefaults.SheetMaxWidth,
        // En Windows la X baja la hoja sin preguntar: mientras guarda, sin X.
        conXPropia = cerrando || contando,
        xApagada = !sinRebote,
        // Atrás y Esc tampoco preguntan: con [alAtras] la hoja no se esconde sola.
        alAtras = quitar,
    ) {
        com.avoqado.pos.designsystem.components.ImmersiveWindow()
        if (contando) {
            ContarEfectivo(
                conteo = conteo,
                instruccion = "Cuenta lo que hay dentro del cajón, incluido el fondo.",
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
        Column(
            modifier = Modifier
                // El teclado no tapa esta hoja: Material3 le fija ADJUST_NOTHING
                // a su ventana, asi que el ajuste va en el contenido.
                .imePadding()
                .fillMaxWidth()
                .then(filtro)
                // La rueda del mouse baja la hoja sin «soltarla», así que nada la regresa (Codex r3 #2): mientras guarda no le llega.
                .then(if (cerrando || !conteo.vacio) Modifier.nestedScroll(SobranteQueNoLlegaALaHoja) else Modifier)
                // En una ventana baja (WINDOWS) «Cerrar caja» sigue al alcance con el interruptor y el fondo a la vista.
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AvoqadoTheme.spacing.lg)
                .padding(bottom = AvoqadoTheme.spacing.xxxl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Cerrar caja",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

            // 🔴 «Cuenta todo el efectivo de la caja» se leía igual de bien como «todo el efectivo
            // que pasó por la caja hoy» — y así lo leyó Testarudo dos días seguidos. Se dice qué
            // contar (lo que hay DENTRO ahora, con el fondo) y qué no (lo que ya salió).
            Text(
                text = ConteoSospechoso.INSTRUCCION,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (retiros.isNotEmpty()) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                RetirosDelDia(retiros)
            }

            porRevisar.forEach { linea ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(text = linea, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            }

            if (actividadDeOtrosAparatos.isNotEmpty()) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                actividadDeOtrosAparatos.forEach { linea ->
                    Text(text = linea, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = CierreConFondo.ETIQUETA_INTERRUPTOR,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = CierreConFondo.AYUDA_INTERRUPTOR,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = conFondo, onCheckedChange = { conFondo = it }, enabled = !cerrando)
            }

            if (conFondo) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                OutlinedTextField(
                    value = fondoText,
                    onValueChange = { newValue ->
                        if (newValue.isEmpty() || newValue.matches(Regex("^\\d*\\.?\\d{0,2}$"))) fondoText = newValue
                    },
                    enabled = !cerrando,
                    label = { Text(CierreConFondo.ETIQUETA_FONDO) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            // 🔴 CONTEO CIEGO (fase 5 de la unificación de caja). Antes el sheet enseñaba el
            // "Monto esperado" ANTES de contar y el sobrante/faltante EN VIVO mientras se tecleaba:
            // el cajero podía "contar hacia el sistema" y ajustar la cifra hasta cuadrar. Un
            // faltante es evidencia con peso laboral (LFT 107/110), así que el esperado y la
            // diferencia se enseñan DESPUÉS de confirmar, en el reporte de cierre — igual que el
            // cierre ciego de Toast. El dato sigue viajando (`expectedAmountCents`) porque el
            // reporte lo necesita; sólo deja de mostrarse aquí.
            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.lg))

            OutlinedTextField(
                value = amountText,
                onValueChange = { newValue ->
                    // Nada que no quepa en centavos (son Int): lo que se ve es lo que se guarda.
                    if (newValue.matches(Regex("^\\d*\\.?\\d{0,2}$")) && (newValue.toDoubleOrNull() ?: 0.0) * 100 <= Int.MAX_VALUE) {
                        amountText = newValue
                    }
                },
                // Se manda lo que contó al confirmar: cambiarlo mientras guarda enseñaría otro retiro.
                enabled = !cerrando,
                label = { Text("Conteo real ($)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            )
            LlamadaAContar(conteo, contadoCents(), enabled = !cerrando) { contando = true }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))

            OutlinedTextField(
                value = noteText,
                onValueChange = { noteText = it },
                enabled = !cerrando,
                label = { Text("Nota (opcional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
            )

            val contado = contadoCents()
            val fondo = fondoCents()
            if (fondo != null && contado != null) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = CierreConFondo.textoAntesDeCerrar(CuentaDelCierre(contado, fondo)),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxl))

            Button(
                onClick = {
                    // Un «conteo» que es exactamente lo que acaba de retirar, o el efectivo
                    // cobrado del día, no se manda a ciegas: se pregunta UNA vez. Si insiste,
                    // se cierra con su número — es su conteo y su responsabilidad.
                    val sospecha = ConteoSospechoso.evaluar(contadoCents() ?: 0, retiros, efectivoCobradoCents, fondoCents())
                    if (sospecha != null) sospechaPendiente = sospecha else confirmar()
                },
                enabled = CierreConFondo.puedeCerrar(contadoCents(), conFondo, fondoTecleado(), cerrando) && sinRebote,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text(
                    text = "Cerrar caja",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (!conteo.vacio && !LocalEsEscritorio.current) {
                // Con algo contado, tocar fuera ya no la cierra: la salida tiene que verse (en WINDOWS está la X).
                TextButton(onClick = quitar, enabled = !cerrando && sinRebote, modifier = Modifier.fillMaxWidth().padding(top = AvoqadoTheme.spacing.sm)) {
                    Text("Cancelar", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                }
            }

            // W2 (prueba en la D3): con el botón gris la cajera sabe que su toque sí entró y no toca otra vez.
            if (cerrando) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))
                Text(
                    text = GUARDANDO_EL_CIERRE,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    sospechaPendiente?.let { sospecha ->
        // El segundo toque de «Cerrar caja» caía en «Cerrar con este conteo» y cerraba sin leer el aviso.
        val leido = yaSePudoLeer(sospecha)
        AvoqadoDialog(
            title = ConteoSospechoso.TITULO,
            onDismiss = { sospechaPendiente = null },
            // 🔴 Las dos salidas van abajo, donde siempre caben: en el contenido, con letra grande o una ventana baja, «Cerrar con este conteo»
            // quedaba escondido y no había forma de cerrar con un conteo correcto (Codex r14 #4). Si falta lugar, se desliza el texto; y en una
            // pantalla baja van lado a lado, para que no se coman la pregunta ni la X (r15).
            actionButton = {
                val cerrarAsi: @Composable (Modifier) -> Unit = { ancho ->
                    TextButton(
                        onClick = {
                            sospechaPendiente = null
                            confirmar()
                        },
                        enabled = leido,
                        modifier = ancho,
                    ) {
                        Text(
                            text = ConteoSospechoso.CERRAR_ASI,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                val volverAContar: @Composable (Modifier) -> Unit = { ancho ->
                    PrimaryButton(
                        text = ConteoSospechoso.VOLVER_A_CONTAR,
                        onClick = {
                            sospechaPendiente = null
                            amountText = ""
                            conteo = ConteoDeEfectivo()
                        },
                        enabled = leido,
                        modifier = ancho,
                        horizontalPadding = AvoqadoTheme.spacing.md,
                    )
                }
                if (LocalConfiguration.current.screenHeightDp < 480) {
                    Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                        cerrarAsi(Modifier.weight(1f))
                        volverAContar(Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                        cerrarAsi(Modifier.fillMaxWidth())
                        volverAContar(Modifier.fillMaxWidth())
                    }
                }
            },
            content = {
                Text(
                    text = ConteoSospechoso.mensaje(sospecha),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
        )
    }
}

/** Lo que ya salió del cajón hoy, para que el cajero no lo vuelva a «contar». */
@Composable
private fun RetirosDelDia(retiros: List<RetiroDelDia>) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xxs),
    ) {
        Text(
            text = ConteoSospechoso.ENCABEZADO_DE_RETIROS,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        retiros.takeLast(RETIROS_VISIBLES).forEach { retiro ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = ConteoSospechoso.etiqueta(retiro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = ConteoSospechoso.pesos(retiro.amountCents),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (retiros.size > RETIROS_VISIBLES) {
            Text(
                text = "y ${retiros.size - RETIROS_VISIBLES} retiros más",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = ConteoSospechoso.TOTAL_RETIRADO,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = ConteoSospechoso.pesos(retiros.sumOf { it.amountCents }),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
