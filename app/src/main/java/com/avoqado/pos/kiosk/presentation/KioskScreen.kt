package com.avoqado.pos.kiosk.presentation

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Brush
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.delay
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.TextUnit
import com.avoqado.pos.customerdisplay.NumericPad
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.kiosk.domain.KioskCodePanel
import com.avoqado.pos.kiosk.domain.KioskContent
import com.avoqado.pos.kiosk.domain.KioskNotice
import com.avoqado.pos.kiosk.domain.casillasDelCodigo
import com.avoqado.pos.kiosk.domain.contadorDeLlegadas
import com.avoqado.pos.kiosk.domain.textoDeBienvenida
import com.avoqado.pos.kiosk.domain.textoDelPanel
import com.avoqado.pos.kiosk.domain.KioskPack
import com.avoqado.pos.kiosk.domain.KioskPerson
import com.avoqado.pos.kiosk.domain.KioskSession
import com.avoqado.pos.kiosk.domain.KioskState

// MARK: - Escala de la cara del cliente
//
// Se lee de pie, a medio metro, por alguien que trae prisa. Es la misma escala
// que usa el espejo del mostrador (CustomerDisplayScreen) — mismo hardware,
// misma distancia, misma letra.

// 🔴 Calibrados contra la cara del cliente de la Sunmi D3: 1280×800 con densidad 213 dpi.
// Antes venían de un mockup a pantalla completa y en el aparato se veían inflados —
// "muy grande, no se ve estético" (founder, viéndolo en la D3). El tamaño de un kiosco
// se decide EN el kiosco.
private val KTitle = 30.sp
private val KBody = 22.sp
private val KAction = 26.sp
private val KDigits = 46.sp
private val KSmall = 20.sp

/**
 * hz:5e806e4b:D3 — ¿el kiosco cabe apretado? La cara chica de la D3 (962×601 dp, menos el pie) da ~575 dp de alto: ahí la
 * tienda enseñaba paquete y medio, porque los botones y las tarjetas medían lo mismo que en la grande (1280×720 dp). Mismo
 * corte que ya usa la lista de la clase (`apretado` en [Roster]); las piezas compartidas y las pantallas de autoservicio lo leen.
 */
internal val LocalKioskApretado = staticCompositionLocalOf { false }

/**
 * La cara del cliente trabajando como KIOSCO.
 *
 * Vive en la MISMA ventana que el espejo del mostrador y se turnan: quien
 * decide cuál se pinta es [KioskState.enabled], una sola bifurcación arriba de
 * todo. Mientras el kiosco esté apagado, este archivo no se ejecuta.
 *
 * 🔴 **Aquí no hay teclado del sistema.** La ventana de la segunda pantalla es
 * `FLAG_NOT_FOCUSABLE` a propósito, para no robarle el foco a la caja: si el
 * cliente teclea, es con el teclado dibujado por la app ([NumericPad]). Poner un
 * campo de texto normal en esta pantalla se ve bien y nunca recibe una letra.
 */
@Composable
fun KioskScreen(
    state: KioskState,
    venueName: String?,
    /** La misma liga del logo que usa el letrero en reposo (`CustomerDisplayState.venueLogoUrl`). Sin ella, sólo el nombre. */
    logoUrl: String? = null,
) {
    val content by state.content.collectAsState()
    val sinRed by state.sinRed.collectAsState()
    val notice by state.notice.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            CompositionLocalProvider(LocalKioskApretado provides (maxHeight < 640.dp)) {
                when (val c = content) {
                    is KioskContent.Welcome -> Welcome(venueName, sinRed, notice, logoUrl = logoUrl) { state.onNoticeOk?.invoke() }

                    is KioskContent.Roster -> Roster(
                        content = c,
                        venueName = venueName,
                        onTap = { state.onCheckIn?.invoke(it) },
                        onSeePacks = state.onSeePacks?.let { cb -> { cb() } },
                        onCodeDigit = { state.onCodeDigit?.invoke(it) },
                        onCodeDelete = { state.onCodeDelete?.invoke() },
                        onCodeResend = { state.onCodeResend?.invoke() },
                        onCodeRetry = { state.onCodeRetry?.invoke() },
                        onCodeCancel = { state.onCodeCancel?.invoke() },
                        notice = notice,
                        onNoticeOk = { state.onNoticeOk?.invoke() },
                    )

                    is KioskContent.Identify -> Identify(
                        content = c,
                        onDigit = { state.onDigit?.invoke(it) },
                        onDelete = { state.onDelete?.invoke() },
                        onSearch = { state.onSearch?.invoke() },
                        onBack = { state.onRestart?.invoke() },
                        onPickCountry = { state.onPickCountry?.invoke() },
                        onCountry = { state.onCountry?.invoke(it) },
                    )

                    is KioskContent.Found -> Found(
                        content = c,
                        onCheckIn = { state.onCheckInSession?.invoke(it) },
                        onSeePacks = { state.onSeePacks?.invoke() },
                        onDone = { state.onRestart?.invoke() },
                    )

                    is KioskContent.CheckedIn -> CheckedIn(c)

                    is KioskContent.Offer -> Offer(
                        content = c,
                        onToggle = { state.onPackToggled?.invoke(it) },
                        onBuy = { state.onBuy?.invoke() },
                        onBack = { state.onRestart?.invoke() },
                    )

                    is KioskContent.Paying -> Paying(c, onBack = { state.onRestart?.invoke() })

                    is KioskContent.Purchased -> Purchased(
                        content = c,
                        onPrint = state.onPrintReceipt?.let { cb -> { cb() } },
                        onDone = { state.onRestart?.invoke() },
                    )

                    is KioskContent.Coach -> Coach(
                        content = c,
                        onDigit = { state.onCoachDigit?.invoke(it) },
                        onDelete = { state.onCoachDelete?.invoke() },
                        onRegister = { state.onCoachRegister?.invoke() },
                        onCancel = { state.onCoachCancel?.invoke() },
                        onDone = { state.onCoachDone?.invoke() },
                    )

                    is KioskContent.Trouble -> Trouble(c) { state.onRestart?.invoke() }
                }
                // Coach (contratos §1): discreto, arriba a la derecha, sólo en las pantallas del reloj y sin el panel del código
                // de una alumna abierto (ahí taparía su nombre). Sin callback no se pinta.
                val coach = state.onCoach
                val c = content
                if (coach != null && (c is KioskContent.Welcome || (c is KioskContent.Roster && c.openPanelId == null))) {
                    CoachCorner(onClick = coach, modifier = Modifier.align(Alignment.TopEnd))
                }
            }
        }
        // D2: al pie de TODAS las pantallas del kiosco, con el logo (founder, 29-nov); fuera del cuerpo, así no empuja la
        // lista ni tapa el pie. Letras negras sobre fondo claro y blancas sobre oscuro, como la pantalla del cliente.
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Powered by", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Image(
                painter = painterResource(
                    if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) com.avoqado.pos.R.drawable.avoqado_logo_inline_white
                    else com.avoqado.pos.R.drawable.avoqado_logo_inline_black,
                ),
                contentDescription = "Avoqado",
                modifier = Modifier.height(14.dp),
                contentScale = ContentScale.FillHeight,
            )
        }
    }
}

// MARK: - 1. Reposo

/**
 * En reposo. **Sin botón a propósito**: aquí no hay nada que empezar, porque la
 * lista de check-in la abre el reloj sola cuando se acerca la clase.
 */
@Composable
fun Welcome(
    venueName: String?,
    sinRed: Boolean? = false,
    notice: KioskNotice? = null,
    logoUrl: String? = null,
    reintentoDelLogoMs: Long = REINTENTO_DEL_LOGO_MS,
    onNoticeOk: () -> Unit = {},
) {
    Screen {
        Spacer(Modifier.weight(1f))
        LogoDeBienvenida(logoUrl, venueName, reintentoDelLogoMs)
        venueName?.let {
            Text(
                text = it.uppercase(),
                fontSize = KSmall,
                fontWeight = FontWeight.Medium,
                letterSpacing = 3.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(AvoqadoTheme.spacing.xxl))
        }
        Big("Bienvenida")
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        // Sin red va en GRIS (Sub), nunca en rojo: no es error, es un estado (Codex r4 #8).
        Sub(textoDeBienvenida(sinRed))
        Spacer(Modifier.weight(1f))
        // La lista caducó con un «¡Listo!» a la vista: el aviso termina sus 5 s aquí.
        if (notice != null) Notice(notice, onNoticeOk)
    }
}

/** Cada cuánto se reintenta el logo que falló. */
const val REINTENTO_DEL_LOGO_MS = 30_000L

/** El logo se busca por esta etiqueta en las pruebas de pantalla. */
const val LOGO_DE_BIENVENIDA = "kiosco-logo-bienvenida"

/**
 * El logo del negocio arriba de «Bienvenida» (~112 dp, sin deformar). Es el mismo que ya baja el letrero en reposo (Coil, con
 * su caché: sin red se usa lo que haya). No ocupa lugar hasta que de verdad cargó: sin logo, o si no baja, queda el nombre en
 * letras, nunca un hueco ni un ícono roto.
 */
@Composable
private fun LogoDeBienvenida(logoUrl: String?, nombre: String?, reintentoMs: Long) {
    if (logoUrl.isNullOrBlank()) return
    var intento by remember(logoUrl) { mutableIntStateOf(0) }
    var cargado by remember(logoUrl, intento) { mutableStateOf(false) }
    var fallo by remember(logoUrl, intento) { mutableStateOf(false) }
    if (fallo) {
        // Codex contacto r1 #4: un fallo (sin red, error) no deja el nombre hasta salir de la pantalla: se reintenta solo.
        LaunchedEffect(logoUrl, intento) {
            delay(reintentoMs)
            intento++
        }
        return
    }
    coil.compose.AsyncImage(
        model = logoUrl,
        contentDescription = nombre,
        modifier = Modifier.heightIn(max = 112.dp).widthIn(max = 360.dp).testTag(LOGO_DE_BIENVENIDA),
        contentScale = ContentScale.Fit,
        onSuccess = { cargado = true },
        onError = { fallo = true },
    )
    if (cargado) Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
}

// MARK: - La lista de la clase en curso

/**
 * Quién viene a la clase de ahorita. Tocas tu nombre, te mandamos un código y lo tecleas.
 *
 * 🔴 Con el panel del código abierto, la lista se queda a la izquierda y el panel ocupa la derecha de punta a punta
 * (~40 %, ancho fijo): nunca tapa la lista ni la empuja. Al confirmar NO se cambia de pantalla.
 */
@Composable
private fun Roster(
    content: KioskContent.Roster,
    venueName: String?,
    onTap: (KioskPerson) -> Unit,
    onSeePacks: (() -> Unit)? = null,
    onCodeDigit: (String) -> Unit = {},
    onCodeDelete: () -> Unit = {},
    onCodeResend: () -> Unit = {},
    onCodeRetry: () -> Unit = {},
    onCodeCancel: () -> Unit = {},
    notice: KioskNotice? = null,
    onNoticeOk: () -> Unit = {},
) {
    // 🔴 LOS TAMAÑOS SE ADAPTAN A LA PANTALLA QUE TOCÓ: 962 × 601 dp (normal) y 1280 × 720 dp (invertida).
    // Lo que hay que mirar es el alto disponible, no un número mágico.
    // 🔴 Quien ve la lista desde arriba la sigue viendo desde arriba. Una lista perezosa se queda «pegada» al primer nombre
    // que veía: si llega una reserva tarde que va antes en el orden, el nombre nuevo se esconde ARRIBA y nada lo dice (visto
    // en la D3, F1). El estado vive aquí para que abrir o cerrar el panel no mueva la lista.
    val listState = rememberLazyGridState()
    val ids = content.people.map { it.reservationId }
    val idsVistos = remember { arrayOf(ids) }
    // 🔴 Un toque cuenta sólo si el dedo se APOYÓ medio segundo después de que algo movió la lista (cambian los nombres, abre
    // o cierra el panel, aparece o se va el aviso): el dedo que ya venía no cae en el nombre de otra alumna. Se mide al
    // apoyar, no al levantar: con el clic al levantar, un dedo apoyado justo antes del cambio pasaba (Codex r7 #4 #5, r8).
    val movidaEn = remember { longArrayOf(0L) }
    val apoyoEn = remember { longArrayOf(0L) }
    if (idsVistos[0] != ids) {
        if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) listState.requestScrollToItem(0)
        idsVistos[0] = ids
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val apretado = maxHeight < 640.dp
        val ancha = maxWidth > maxHeight
        val panel = content.openPanelId?.let { content.panels[it] }

        val tamTitulo = if (apretado) 30.sp else 40.sp
        val tamNombre = if (apretado) 22.sp else 28.sp
        val tamSub = if (apretado) 18.sp else KBody
        val margen = if (apretado) AvoqadoTheme.spacing.lg else AvoqadoTheme.spacing.xl
        val aire = if (apretado) AvoqadoTheme.spacing.sm else AvoqadoTheme.spacing.xl
        val altoFila = if (apretado) AvoqadoTheme.spacing.md else AvoqadoTheme.spacing.lg

        @Composable
        fun cuerpoIzquierdo(modifier: Modifier) {
            Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = listOfNotNull(venueName?.uppercase(), content.timeLabel).joinToString("  ·  "),
                    fontSize = if (apretado) 13.sp else 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 3.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
                Text(
                    text = content.classTitle,
                    fontSize = tamTitulo,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.8).sp,
                    lineHeight = tamTitulo * 1.1f,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                // Lugares del SERVIDOR, no renglones (Codex r4 #6).
                val subtitulo = listOfNotNull(content.staffLabel, contadorDeLlegadas(content)).joinToString("  ·  ")
                if (subtitulo.isNotBlank()) {
                    Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
                    Text(subtitulo, fontSize = tamSub, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                Spacer(Modifier.height(aire))

                if (content.people.isEmpty()) {
                    // Sólo pasa con un SERVIDOR viejo, que no manda nombres (o una clase que se vació justo al refrescar: el
                    // «¡Listo!» de quien acaba de llegar termina aquí sus 5 s, Codex r7 #7).
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Sub("Pide que te registren en el mostrador")
                        if (notice != null) Notice(notice, onNoticeOk, Modifier.align(Alignment.BottomCenter))
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            // Sólo mira cuándo se apoya el dedo; no se queda con el toque (Initial, sin consumir).
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val e = awaitPointerEvent(PointerEventPass.Initial)
                                        if (e.changes.any { it.changedToDown() }) apoyoEn[0] = android.os.SystemClock.uptimeMillis()
                                    }
                                }
                            },
                    ) {
                        // Dos columnas si la pantalla es más ancha que alta. Con el panel abierto, UNA: a dos columnas en el 60 %
                        // los nombres se cortaban («FULLTES…») y el de un grupo desaparecía detrás de sus camas (D3, F1).
                        val columnas = if (ancha && panel == null) 2 else 1
                        LaunchedEffect(ids, columnas, notice != null) { movidaEn[0] = android.os.SystemClock.uptimeMillis() }
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(columnas),
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm, Alignment.CenterVertically),
                            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
                            contentPadding = PaddingValues(bottom = AvoqadoTheme.spacing.sm),
                        ) {
                            items(content.people, key = { it.reservationId }) { p ->
                                PersonRow(
                                    person = p,
                                    selected = p.reservationId == content.openPanelId,
                                    porSubir = p.reservationId in content.porSubir,
                                    nameSize = tamNombre,
                                    rowPadding = altoFila,
                                    onTap = { if (apoyoEn[0] - movidaEn[0] >= QUIETO_MS) onTap(p) },
                                )
                            }
                        }
                        // Un desvanecido delgado sobre la última fila dice que la lista sigue. Sin toque propio: la fila de abajo
                        // responde igual y deslizar desde ahí mueve la lista.
                        if (listState.canScrollForward && notice == null) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(28.dp)
                                    .background(Brush.verticalGradient(listOf(Color.Transparent, MaterialTheme.colorScheme.surface))),
                            )
                        }
                        // 🔴 El aviso («¡Listo!», «Ya habías…») va ENCIMA del final de la lista, no en una franja apartada: esa franja
                        // vacía se comía dos filas de nombres casi siempre (founder, 29-nov). Encima tampoco mueve nada bajo el dedo
                        // de nadie, y se toca entero para cerrarlo, así que un toque no cae en el nombre de abajo.
                        if (notice != null) Notice(notice, onNoticeOk, Modifier.align(Alignment.BottomCenter))
                    }
                    // «Desliza para ver más nombres» en SU línea, debajo de la lista y no encima de un nombre (Codex r7 #6, r8):
                    // no tapa a nadie ni se queda con el arrastre. La línea existe mientras la lista no quepa, haya o no
                    // texto, para que la lista no cambie de alto al deslizar.
                    if (listState.canScrollForward || listState.canScrollBackward) {
                        Text(
                            text = if (listState.canScrollForward) "Desliza para ver más nombres" else "",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth().height(24.dp),
                        )
                    }
                }

                if (content.failed) {
                    Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
                    Note("No se pudo confirmar. Avisa en el mostrador.")
                }
                // Sin red NO es error (la llegada quedó guardada): en gris, nunca en el rojo de [Note].
                if (content.offline) {
                    Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
                    Sub("Sin conexión · Tu llegada quedó guardada y se envía sola.")
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    if (onSeePacks != null) FooterAction("Comprar paquete", onClick = onSeePacks)
                }
            }
        }

        val modIzq = Modifier.padding(horizontal = margen, vertical = AvoqadoTheme.spacing.sm)
        if (panel == null) {
            cuerpoIzquierdo(modIzq.fillMaxSize())
        } else if (ancha) {
            Row(modifier = Modifier.fillMaxSize()) {
                cuerpoIzquierdo(modIzq.weight(0.6f).fillMaxHeight())
                CodePanel(
                    panel = panel,
                    compact = apretado,
                    onDigit = onCodeDigit,
                    onDelete = onCodeDelete,
                    onResend = onCodeResend,
                    onRetry = onCodeRetry,
                    onCancel = onCodeCancel,
                    modifier = Modifier.weight(0.4f).fillMaxHeight(),
                )
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                cuerpoIzquierdo(modIzq.weight(1f).fillMaxWidth())
                CodePanel(
                    panel = panel,
                    compact = true,
                    onDigit = onCodeDigit,
                    onDelete = onCodeDelete,
                    onResend = onCodeResend,
                    onRetry = onCodeRetry,
                    onCancel = onCodeCancel,
                    modifier = Modifier.fillMaxWidth().height(420.dp),
                )
            }
        }
    }
}

/**
 * El panel del código de UNA alumna: su nombre, a dónde salió el código, 2 casillas y el teclado propio (sin teclado
 * del sistema: la ventana es `FLAG_NOT_FOCUSABLE`). Sin red va en GRIS, nunca en el rojo del error.
 */
@Composable
private fun CodePanel(
    panel: KioskCodePanel,
    compact: Boolean,
    onDigit: (String) -> Unit,
    onDelete: () -> Unit,
    onResend: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val gris = panel.note == KioskCodePanel.Note.OfflineSend || panel.note == KioskCodePanel.Note.OfflineConfirm
    val sinSalida = panel.stage == KioskCodePanel.Stage.Mostrador
    val aviso = panel.note != null
    // «Tu clase cambió» tampoco es error (gris), pero no lleva «Reintentar»: se vuelve a tocar el nombre.
    val claseCambio = panel.note == KioskCodePanel.Note.ClassChanged
    val colorAviso = when {
        gris || claseCambio || !aviso -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = panel.firstName,
            fontSize = if (compact) 26.sp else 32.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
        Text(
            text = textoDelPanel(panel),
            fontSize = if (compact) 17.sp else 19.sp,
            fontWeight = if (aviso && !gris && !claseCambio) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            color = colorAviso,
        )
        // En el tope de entregas el SERVIDOR no dice cuántos intentos quedan: no se inventa un número (Codex r7 #2).
        // Mientras se pide el código tampoco: un panel nuevo trae 3 de fábrica y el SERVIDOR aún no contesta (Codex r8 #2).
        if (!sinSalida && panel.note == null && !panel.sinEntregas && panel.stage != KioskCodePanel.Stage.Sending) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (panel.attemptsLeft == 1) "Te queda 1 intento" else "Te quedan ${panel.attemptsLeft} intentos",
                fontSize = if (compact) 15.sp else 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!sinSalida) {
            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                for (casilla in casillasDelCodigo(panel)) {
                    Box(
                        modifier = Modifier
                            .size(if (compact) 48.dp else 56.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(casilla, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
            val tecleando = panel.stage == KioskCodePanel.Stage.Enter
            Box(Modifier.widthIn(max = 300.dp)) {
                // En 601 dp de alto, con teclas de 72 dp «Reenviar» y «Cancelar» quedaban fuera y había que deslizar (D3, F1).
                NumericPad(
                    onKey = { if (tecleando) onDigit(it) },
                    onDelete = { if (tecleando) onDelete() },
                    compact = true,
                    keyHeight = if (compact) 60.dp else null,
                )
            }
        }
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            if (gris) PanelButton("Reintentar", enabled = true, onClick = onRetry)
            if (!sinSalida && !panel.sinEntregas) PanelButton("Reenviar", enabled = panel.canResend, onClick = onResend)
            PanelButton("Cancelar", enabled = true, onClick = onCancel)
        }
    }
}

@Composable
private fun PanelButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
    }
}

/**
 * El aviso de la llegada: «¡Listo, Sofía!» + «Cama 4», o «Ya habías registrado tu llegada», con su botón OK. El conductor
 * lo cierra solo a los 5 s ([KioskState.NOTICE_MS]).
 *
 * 🔴 Va ENCIMA del final de la lista (no aparta espacio): al aparecer nada se mueve, y se toca entero para cerrarlo.
 */
@Composable
private fun Notice(notice: KioskNotice?, onOk: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (notice == null) return@Box
        val (titulo, detalle) = when (notice) {
            is KioskNotice.Arrived -> "¡Listo, ${notice.firstName}!" to notice.spotLabel
            KioskNotice.AlreadyArrived -> "Ya habías registrado tu llegada" to null
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .clickable(onClick = onOk)
                .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(50)).background(Success),
                contentAlignment = Alignment.Center,
            ) {
                Text("✓", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color.White)
            }
            Spacer(Modifier.width(AvoqadoTheme.spacing.lg))
            Column(modifier = Modifier.weight(1f)) {
                Text(titulo, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                if (detalle != null) {
                    Text(detalle, fontSize = KBody, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            PanelButton("OK", enabled = true, onClick = onOk)
        }
    }
}

/** «Coach» de la esquina: texto chico, sin fondo; lo encuentra quien lo busca y las alumnas no lo confunden con su lista. */
@Composable
private fun CoachCorner(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .padding(AvoqadoTheme.spacing.xs)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = AvoqadoTheme.spacing.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "Coach",
            fontSize = if (LocalKioskApretado.current) 14.sp else 16.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Acción discreta del pie: el kiosco es para llegar, comprar es lo secundario. */
@Composable
private fun FooterAction(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        fontSize = 20.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.sm),
    )
}

/** Un renglón: nombre corto, cama si hay y ✓ si ya llegó. Un renglón con ✓ también se toca (avisa «Ya habías registrado…»). */
@Composable
private fun PersonRow(
    person: KioskPerson,
    selected: Boolean,
    porSubir: Boolean,
    nameSize: androidx.compose.ui.unit.TextUnit,
    rowPadding: androidx.compose.ui.unit.Dp,
    onTap: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(
                when {
                    selected -> MaterialTheme.colorScheme.surfaceVariant
                    person.checkedIn -> MaterialTheme.colorScheme.surfaceContainerLowest
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                },
            )
            .clickable(onClick = onTap)
            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = rowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 🔴 Una sola línea y de alto fijo: la lista no puede moverse bajo el dedo de nadie.
        Text(
            text = person.displayName,
            fontSize = nameSize,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.3).sp,
            color = if (person.checkedIn) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        person.spotLabel?.let {
            // Con tope: las camas de un grupo («Cama 4, Cama 5, Cama 6») no pueden sacar el nombre del renglón.
            Text(
                it,
                fontSize = KSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp),
            )
            Spacer(Modifier.width(AvoqadoTheme.spacing.sm))
        }
        if (porSubir) {
            Text("por subir", fontSize = KSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            Spacer(Modifier.width(AvoqadoTheme.spacing.sm))
        }
        if (person.checkedIn) Text("✓", fontSize = KAction, fontWeight = FontWeight.Bold, color = Success)
    }
}

/** Lo que la lista no toma toques después de moverse. */
private const val QUIETO_MS = 500L

// MARK: - Se cayó algo

@Composable
private fun Trouble(content: KioskContent.Trouble, onRestart: () -> Unit) {
    Screen {
        Spacer(Modifier.weight(1f))
        Big(content.title)
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Sub(content.message)
        Spacer(Modifier.weight(1f))
        // Siempre hay salida: un kiosco atorado en un error es un kiosco muerto.
        PrimaryAction("Empezar de nuevo", onClick = onRestart)
    }
}

// MARK: - Piezas compartidas

@Composable
internal fun Screen(
    scrollable: Boolean = false,
    body: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    // 🔴 `scrollable` existe por la cara del cliente de la D3: 800 px de alto. El teclado
    // del teléfono NO cabía y su última fila —el 0, el borrar y el botón "Buscar"— quedaba
    // CORTADA fuera de la pantalla, sin aviso. Nadie podía teclear un número con cero ni
    // buscar: el respaldo entero era inservible en el aparato real.
    //
    // Se vio mirando la pantalla, no compilando: una Column que se pasa de alto no falla,
    // sólo recorta en silencio. En una pantalla de autoservicio eso es una función muerta.
    //
    // 🔴 Ojo: dentro de un Column con scroll, `Modifier.weight()` no vale (la altura deja
    // de estar acotada). Las pantallas que scrollean usan espaciadores fijos.
    val base = Modifier
        .fillMaxSize()
        .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier)
        .padding(if (LocalKioskApretado.current) AvoqadoTheme.spacing.lg else AvoqadoTheme.spacing.xl)

    Column(
        modifier = base,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
        content = body,
    )
}

@Composable
internal fun Big(text: String) {
    val tam = if (LocalKioskApretado.current) 26.sp else KTitle
    Text(
        text = text,
        fontSize = if (LocalKioskApretado.current) 26.sp else KTitle,
        // Sin esto hereda el alto de renglón del tema (24 sp) y dos renglones de 26-30 sp se enciman (D3, panel Coach, 30-nov).
        lineHeight = tam * 1.2f,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
internal fun Sub(text: String) {
    Text(
        text = text,
        fontSize = if (LocalKioskApretado.current) 18.sp else KBody,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun Note(text: String) {
    Text(
        text = text,
        fontSize = if (LocalKioskApretado.current) 18.sp else KBody,
        textAlign = TextAlign.Center,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
internal fun PrimaryAction(
    label: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val apretado = LocalKioskApretado.current
    // Alto fijo (Codex r8 #40): el SERVIDOR no limita el largo del nombre del paquete, y un «Comprar …» que crece se comía la
    // lista. El nombre entero se lee en su tarjeta.
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(if (apretado) 60.dp else 88.dp)
            .clip(RoundedCornerShape(50))
            .background(
                if (enabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceContainerHighest,
            )
            .clickable(enabled = enabled, onClick = onClick)
            // Que un texto largo no llegue a las orillas redondas, donde se recorta.
            .padding(horizontal = AvoqadoTheme.spacing.lg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = if (apretado) 20.sp else KAction,
            fontWeight = FontWeight.Bold,
            // Codex r1 #18: el recorte sólo en la cara chica; en la grande el nombre largo del paquete sigue completo.
            maxLines = if (apretado) 2 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            lineHeight = if (apretado) 22.sp else TextUnit.Unspecified,
            color = if (enabled) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun GhostAction(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val apretado = LocalKioskApretado.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(if (apretado) 60.dp else 72.dp)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = if (apretado) 18.sp else KBody, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
internal fun Checkmark() {
    val apretado = LocalKioskApretado.current
    Box(
        modifier = Modifier
            .size(if (apretado) 84.dp else 120.dp)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "✓",
            fontSize = if (apretado) 44.sp else 64.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

// MARK: - Vistas previas de la D3 (normal 962×601 dp; invertida 1280×720 dp)

private fun previewGente(n: Int) = List(n) { i ->
    KioskPerson(
        reservationId = "r$i",
        displayName = listOf("Sofía R.", "Ana G.", "Ñuño P.", "Lupita M.", "Diego H.")[i % 5],
        checkedIn = i % 4 == 0,
        spotLabel = if (i % 3 == 0) "Cama ${i + 1}" else null,
    )
}

private fun previewRoster(n: Int, panel: KioskCodePanel? = null, notice: KioskNotice? = null) = KioskContent.Roster(
    classTitle = "Reformer Flow",
    timeLabel = "7:00 PM",
    staffLabel = "con Marta",
    people = previewGente(n),
    panels = panel?.let { mapOf("r1" to it) } ?: emptyMap(),
    openPanelId = panel?.let { "r1" },
) to notice

private val previewPanel = KioskCodePanel(
    reservationId = "r1", firstName = "Sofía", stage = KioskCodePanel.Stage.Enter, digits = "4",
    phoneHint = "65", viaWhatsapp = true, viaEmail = true, canResend = true,
)

@Composable
private fun PreviewKiosco(c: Pair<KioskContent.Roster, KioskNotice?>) {
    AvoqadoTheme { Box(Modifier.background(MaterialTheme.colorScheme.surface)) { Roster(c.first, "Mindform", onTap = {}, onSeePacks = {}, notice = c.second) } }
}

@androidx.compose.ui.tooling.preview.Preview(widthDp = 962, heightDp = 601, name = "D3 normal · 8")
@Composable
private fun PreviewNormal8() = PreviewKiosco(previewRoster(8))

@androidx.compose.ui.tooling.preview.Preview(widthDp = 962, heightDp = 601, name = "D3 normal · 20 + panel")
@Composable
private fun PreviewNormalPanel() = PreviewKiosco(previewRoster(20, previewPanel))

@androidx.compose.ui.tooling.preview.Preview(widthDp = 962, heightDp = 601, name = "D3 normal · sin red")
@Composable
private fun PreviewNormalSinRed() = PreviewKiosco(previewRoster(8, previewPanel.copy(note = KioskCodePanel.Note.OfflineConfirm)))

@androidx.compose.ui.tooling.preview.Preview(widthDp = 962, heightDp = 601, name = "D3 normal · aviso")
@Composable
private fun PreviewNormalAviso() = PreviewKiosco(previewRoster(8, notice = KioskNotice.Arrived("Sofía", "Cama 4")))

@androidx.compose.ui.tooling.preview.Preview(widthDp = 1280, heightDp = 720, name = "D3 invertida · 20")
@Composable
private fun PreviewGrande20() = PreviewKiosco(previewRoster(20))

@androidx.compose.ui.tooling.preview.Preview(widthDp = 1280, heightDp = 720, name = "D3 invertida · panel + aviso")
@Composable
private fun PreviewGrandePanel() = PreviewKiosco(previewRoster(8, previewPanel, KioskNotice.AlreadyArrived))
