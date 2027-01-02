package com.avoqado.pos.customerdisplay

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import com.avoqado.pos.designsystem.LocalModoLigero
import com.avoqado.pos.designsystem.relojAPasos
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.avoqado.pos.designsystem.components.AvoqadoAuroraBackground
import com.avoqado.pos.designsystem.components.Countries
import com.avoqado.pos.designsystem.components.Country
import com.avoqado.pos.designsystem.components.EstrellasDeCalificacion
import com.avoqado.pos.designsystem.theme.Warning
import com.avoqado.pos.designsystem.theme.AvoqadoLoaderGreen
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.payment.presentation.tipRows
import com.avoqado.pos.pos.presentation.product.MiniaturaConIniciales
import androidx.compose.foundation.border
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale

/**
 * Pantalla de cara al CLIENTE. Pensada para la pantalla CHICA del POS de
 * mostrador: tipografía grande, jerarquía de una sola idea por vista y áreas
 * de toque generosas (el cliente la usa de pie, sin lentes puestos a veces).
 */
@Composable
fun CustomerDisplayScreen(
    state: CustomerDisplayState,
    onTip: (Int) -> Unit,
    onWhatsApp: (String) -> Unit = {},
    onEmail: (String) -> Unit = {},
) {
    val content by state.content.collectAsState()
    val venueName by state.venueName.collectAsState()
    val venueLogoUrl by state.venueLogoUrl.collectAsState()
    // Solo donde el dedo del cliente sí llega a la app (pantalla física táctil):
    // ahí ofrecemos que él mismo teclee su WhatsApp/correo. En pantallas no
    // táctiles queda el QR (lo hace en su teléfono).
    val canInteract by state.customerCapturesInput.collectAsState()
    val receiptSend by state.receiptSend.collectAsState()
    // 🔴 En la MISMA composición que `content`: el paso a reposo y el cambio de diseño caen en el mismo cuadro.
    val design by state.design.collectAsState()
    // Las superficies crean estas lambdas en cada recomposición; el contenido movible de abajo se crea una vez y lee la última.
    val alDejarPropina by rememberUpdatedState(onTip)
    val alPedirWhatsApp by rememberUpdatedState(onWhatsApp)
    val alPedirCorreo by rememberUpdatedState(onEmail)

    // 🔴 UN solo contenido que se MUEVE entre «sin ficha» y «con ficha»: un `clearDesign` a media captura de WhatsApp
    // (logout, desligado) cambia el tema sin recrear lo que el cliente ya tecleó.
    val pantalla = remember(state) { movableContentOf { Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        when (val c = content) {
            is CustomerContent.Idle -> IdleBranding(venueName, venueLogoUrl, design)
            is CustomerContent.Cart -> CartMirror(c)
            is CustomerContent.Upsell ->
                UpsellPrompt(
                    c = c,
                    canInteract = canInteract,
                    onToggle = { state.onUpsellToggled?.invoke(it) },
                    onConfirm = { state.onUpsellConfirmed?.invoke() },
                    onDismiss = { state.onUpsellDismissed?.invoke() },
                )
            // `key`: los botones de otra venta son OTROS; un dedo que ya estaba abajo no los toca al soltar (hz:7fab3d27:D1, Codex r6 #1).
            is CustomerContent.Tip -> key(c.de) { TipPrompt(c) { if (state.sigueEnPantalla(c)) alDejarPropina(it) } }
            is CustomerContent.Total -> TotalOnly(c)
            is CustomerContent.Charging -> ChargingPrompt(c)
            is CustomerContent.Done -> {
                val ticket = c.ticketPorCalificar?.takeIf { canInteract }
                DonePrompt(
                    c, canInteract, receiptSend,
                    onWhatsApp = { if (state.sigueEnPantalla(c)) alPedirWhatsApp(it) },
                    onEmail = { if (state.sigueEnPantalla(c)) alPedirCorreo(it) },
                    pregunta = if (ticket == null) null else { enviado, alPedir ->
                        // Un toque sobre el «Gracias» de otra venta no califica ésta.
                        fun toque(hacer: CalificacionYaPagada.() -> Unit) {
                            if (state.sigueEnPantalla(c)) { state.keepAlive(); state.calificacion?.hacer() }
                        }
                        key(ticket) {
                            DoneConPregunta(c, calificacionDe(ticket, state.calificacion), enviado, alPedir,
                                onEstrellas = { toque { calificar(it) } }, onMotivo = { toque { motivo(it) } },
                                onRespuesta = { cual, n -> toque { responder(cual, n) } })
                        }
                    },
                ) { state.keepAlive() }
            }
        }
    } } }

    // Sin ficha: exactamente lo de hoy (el tema lo pone la superficie por fuera).
    val d = design ?: return pantalla()
    AvoqadoTheme(darkTheme = d.ficha.dark) {
        val accent = d.ficha.accentArgb
        val onAccent = d.ficha.onAccentArgb
        CompositionLocalProvider(LocalFicha provides d.ficha) {
            if (accent != null && onAccent != null) {
                // Los botones que se LLENAN de primary toman el acento; la salida («No, gracias») conserva el de hoy.
                CompositionLocalProvider(LocalPrimarioSinAcento provides MaterialTheme.colorScheme.primary) {
                    MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = Color(accent), onPrimary = Color(onAccent))) {
                        pantalla()
                    }
                }
            } else {
                pantalla()
            }
        }
    }
}

/** La ficha que dibuja la pantalla; `null` = sin diseño (lo de hoy). */
private val LocalFicha = staticCompositionLocalOf<Ficha?> { null }

/** El primary del tema ANTES del acento; `Unspecified` = no hay acento (el primary del tema ya es el de hoy). */
private val LocalPrimarioSinAcento = staticCompositionLocalOf { Color.Unspecified }

/** El acento del negocio, sólo si eligió uno (`custom:false` ⇒ `null` y cada lugar conserva su color de hoy). */
@Composable
private fun acento(): Color? = LocalFicha.current?.accentArgb?.let { Color(it) }

/** El agradecimiento propio del negocio o, si no tiene, el texto de hoy de ESE lugar. */
@Composable
private fun gracias(deHoy: String): String = LocalFicha.current?.thanksText ?: deHoy


/**
 * 🔴 Escala propia, NO la de Material. La escala tipográfica de Material está
 * pensada para UI que se mira a un brazo de distancia; esto es SEÑALIZACIÓN
 * que el cliente lee desde el otro lado del mostrador, en una pantalla de
 * 1280x800. Con los estilos normales todo salía chico y flotando en una banda
 * central, con el 60% de la pantalla vacío.
 */
private val CdTitle = 40.sp        // pregunta principal
private val CdAmount = 76.sp       // el número que importa
private val CdBody = 26.sp         // apoyo
private val CdActionMain = 44.sp   // porcentaje dentro del botón
private val CdActionSub = 26.sp    // monto dentro del botón

// MARK: - Sin venta: la marca

/**
 * Sin sesión no hay negocio del cual mostrar marca: `venueDisplayName` y
 * `venueLogo` viven en el almacenamiento que llena el login, así que mientras
 * la caja está en la pantalla de acceso los dos vienen vacíos. Ese es el ÚNICO
 * momento en que la pantalla del cliente habla por Avoqado; en cuanto alguien
 * entra, la marca vuelve a ser la del negocio.
 */
internal fun idleShowsAvoqadoBrand(venueName: String?, logoUrl: String?): Boolean =
    venueName.isNullOrBlank() && logoUrl.isNullOrBlank()

@Composable
private fun IdleBranding(venueName: String?, logoUrl: String?, design: AppliedDesign?) {
    // Con diseño se dibuja el diseño aunque la marca del negocio aún no llegue (QA F2-1): «hay diseño en el estado» ⇒ «se
    // ve», que es lo que el acuse «mostrado» afirma.
    if (design == null && idleShowsAvoqadoBrand(venueName, logoUrl)) {
        AvoqadoIdleBranding()
        return
    }
    VenueIdleBranding(venueName, logoUrl, design)
}

/**
 * La caja está en el login: del otro lado del mostrador esto es lo primero que
 * ve un cliente, y antes era el nombre "Avoqado" en texto pelón sobre blanco.
 * Ahora es la marca sobre negro con la aurora — el equivalente nativo del video
 * de fondo que iOS tiene en su landing.
 */
@Composable
private fun AvoqadoIdleBranding() {
    // Modo ligero (POS de Windows sin tarjeta de video, hz:a5fa2439:D2): sin entrada y con el halo quieto; lo que se
    // mueve es la aurora, a saltos de 30 s. En Android nunca.
    val ligero = LocalModoLigero.current
    val enter = remember { Animatable(if (ligero) 1f else 0f) }
    LaunchedEffect(ligero) { if (ligero) enter.snapTo(1f) else enter.animateTo(1f, tween(1200)) }
    // El halo late más despacio que el logo para que no se sienta un latido
    // único y mecánico.
    val halo by if (ligero) remember { mutableFloatStateOf(HALO_QUIETO) } else rememberInfiniteTransition(label = "halo").animateFloat(
        initialValue = 0.82f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(tween(5200), RepeatMode.Reverse),
        label = "haloScale",
    )

    AvoqadoAuroraBackground(modifier = Modifier.fillMaxSize()) {
        // Fracciones del alto real, no dp fijos: la pantalla del cliente es de
        // 1280x800 px pero la densidad cambia entre modelos, y un tamaño fijo
        // se veía bien en una terminal y diminuto en la siguiente.
        BoxWithConstraints(contentAlignment = Alignment.Center) {
            val logoSize = maxHeight * 0.30f
            Column(
                modifier = Modifier
                    .padding(AvoqadoTheme.spacing.xxl)
                    .graphicsLayer {
                        alpha = enter.value
                        val s = 0.94f + 0.06f * enter.value
                        scaleX = s; scaleY = s
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Image(
                    painter = painterResource(id = com.avoqado.pos.R.drawable.avoqado_logo_mark),
                    contentDescription = "Avoqado",
                    modifier = Modifier
                        .size(logoSize)
                        // 🔴 El resplandor va en `drawBehind` y NO en un Canvas
                        // aparte: un Canvas del tamaño del halo MIDE, y ese
                        // tamaño empujaba el nombre hasta la orilla de abajo
                        // dejando un hueco enorme en medio. Aquí el halo pinta
                        // fuera de los límites del logo sin ocupar layout.
                        .drawBehind {
                            val r = size.minDimension * 1.15f * halo
                            drawCircle(
                                brush = Brush.radialGradient(
                                    0f to AvoqadoLoaderGreen.copy(alpha = 0.40f),
                                    0.42f to AvoqadoLoaderGreen.copy(alpha = 0.12f),
                                    1f to Color.Transparent,
                                    center = center,
                                    radius = r,
                                ),
                                radius = r,
                                blendMode = BlendMode.Plus,
                            )
                        },
                )
                Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
                Text(
                    text = "Avoqado",
                    fontSize = CdTitle,
                    lineHeight = CdTitle * 1.2f,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                    textAlign = TextAlign.Center,
                    // Blancos explícitos: el tema de esta pantalla es CLARO
                    // (ver CustomerDisplayPresentation), así que `onBackground`
                    // aquí sería negro sobre negro.
                    color = Color.White,
                )
                Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                Text(
                    text = "Bienvenido",
                    fontSize = CdBody,
                    color = Color.White.copy(alpha = 0.68f),
                )
            }
        }
    }
}

/** Modo ligero: el halo del logo de Avoqado se queda a media escala de su latido. */
private const val HALO_QUIETO = 0.97f

/** Modo ligero: la respiración del letrero (1 → 1.04 → 1 en 8 s), leída en el reloj de 30 s en 30 s: 1, 1.02, 1.04, 1.02… */
@Composable
private fun respiracionAPasos(): State<Float> {
    val reloj = relojAPasos()
    return remember(reloj) {
        derivedStateOf {
            val t = reloj.value % 8_000L
            1f + 0.04f * (if (t < 4_000L) t else 8_000L - t) / 4_000f
        }
    }
}

@Composable
private fun VenueIdleBranding(venueName: String?, logoUrl: String?, design: AppliedDesign?) {
    // Screensaver del negocio: entra con un fade + leve zoom, y luego "respira"
    // muy despacio (escala sutil) para que la pantalla no se vea muerta ni queme
    // pixeles. Nada llamativo — es un letrero en reposo, no una animación.
    // Modo ligero (POS de Windows sin tarjeta de video, hz:a5fa2439:D2): sin entrada, y la respiración da un paso cada
    // 30 s en vez de moverse cada cuadro (sigue sin quemar pixeles). En Android nunca.
    val ligero = LocalModoLigero.current
    val enter = remember { Animatable(if (ligero) 1f else 0f) }
    LaunchedEffect(ligero) { if (ligero) enter.snapTo(1f) else enter.animateTo(1f, tween(900)) }
    val breathe by if (ligero) respiracionAPasos() else rememberInfiniteTransition(label = "breathe").animateFloat(
        initialValue = 1f,
        targetValue = 1.04f,
        animationSpec = infiniteRepeatable(tween(4000), RepeatMode.Reverse),
        label = "scale",
    )
    val name = venueName?.takeIf { it.isNotBlank() } ?: "Avoqado"

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(AvoqadoTheme.spacing.xxl)
                .graphicsLayer {
                    alpha = enter.value
                    val s = (0.96f + 0.04f * enter.value) * breathe
                    scaleX = s; scaleY = s
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // 🔴 La marca del NEGOCIO, no la nuestra. El cliente está en la taquería,
            // no en Avoqado. Logo Y nombre juntos: el logo manda, el nombre lo ancla.
            if (design != null) {
                // Con ficha, el logo es el archivo que ya bajó la sincronización (nunca la red desde aquí). Pendiente o
                // ilegible ⇒ sólo el nombre: nunca un hueco en blanco.
                LogoDeLaFicha(design.logoFile, design.logoStamp)?.let { logo ->
                    Image(
                        bitmap = logo,
                        contentDescription = name,
                        modifier = Modifier.fillMaxWidth(0.5f).heightIn(max = 360.dp),
                        contentScale = ContentScale.Fit,
                    )
                    Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
                }
            }
            var logoFailed by remember(logoUrl) { mutableStateOf(false) }
            if (design == null && !logoUrl.isNullOrBlank() && !logoFailed) {
                coil.compose.AsyncImage(
                    model = logoUrl,
                    contentDescription = name,
                    modifier = Modifier.fillMaxWidth(0.5f).heightIn(max = 360.dp),
                    contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                    onError = { logoFailed = true },
                )
                Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
            }
            Text(
                text = name,
                fontSize = CdTitle,
                lineHeight = CdTitle * 1.2f,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = design?.ficha?.welcomeText ?: "Bienvenido",
                fontSize = CdBody,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Fuera de la Column a propósito: el pie no debe "respirar" con el
        // letrero ni empujar su centrado — es firma, no contenido.
        PoweredByAvoqado(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = AvoqadoTheme.spacing.lg),
        )
    }
}

/**
 * Decodifica el logo de la ficha fuera del hilo de la UI. La llave incluye `logoStamp`: un logo que se volvió a bajar a
 * la MISMA ruta se repinta. `null` mientras decodifica, si no hay archivo o si no se puede leer.
 */
@Composable
private fun LogoDeLaFicha(file: java.io.File?, stamp: Long): ImageBitmap? =
    produceState<ImageBitmap?>(null, file?.path, stamp) {
        value = file?.let {
            withContext(Dispatchers.IO) { runCatching { decodificarLogo(it.path)?.asImageBitmap() }.getOrNull() }
        }
    }.value

/**
 * El logo a unos 720 px de lado (entre 720 y 1439 si es más grande; chico, tal cual): ocupa la mitad del ancho de una
 * pantalla de 1280, y decodificar completo un PNG de 4000 px son ~64 MB de memoria en una tablet.
 */
internal fun decodificarLogo(path: String): android.graphics.Bitmap? {
    val lados = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, lados)
    var muestra = 1
    while (maxOf(lados.outWidth, lados.outHeight) / (muestra * 2) >= LADO_DEL_LOGO) muestra *= 2
    val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = muestra }) ?: return null
    // Como Coil (lo de hoy con la URL): la orientación EXIF de la foto, aplicada a los PIXELES (un giro de 90° cambia ancho y
    // alto, y así el `ContentScale` acomoda bien). Le toca a todo logo: el heredado del negocio no pasa por el panel.
    return orientar(bitmap, orientacionExif(java.io.File(path)))
}

private const val LADO_DEL_LOGO = 720

/**
 * La orientación EXIF (1-8) de un JPEG: recorre los segmentos desde SOI leyendo sólo su cabecera de 4 bytes y saltando por su
 * largo (otros metadatos o comentarios pueden empujar el EXIF más allá de 64 KB, Codex bloque 3 r2); lee entero sólo el APP1
 * «Exif» (≤64 KB; un APP1 de XMP se salta) y busca en su IFD0 la etiqueta 0x0112. Termina en SOS/EOI, con una marca o un largo
 * inválidos o al acabarse el archivo: nunca lee todo. Sin EXIF, otro formato (PNG) o algo ilegible ⇒ 1, nunca truena. Kotlin
 * puro, para que Android y Windows lean igual (el mismo criterio que `enderezarLogo.ts` del panel).
 * ponytail: sólo JPEG; un WebP con EXIF (raro en un logo) sale tal cual. Agregar su fragmento «EXIF» de RIFF si aparece.
 */
internal fun orientacionExif(archivo: java.io.File): Int = runCatching {
    java.io.RandomAccessFile(archivo, "r").use { f ->
        val cabecera = ByteArray(4)
        fun u8(i: Int) = cabecera[i].toInt() and 0xFF
        f.readFully(cabecera, 0, 2)
        if (u8(0) != 0xFF || u8(1) != 0xD8) return 1
        val total = f.length()
        var pos = 2L
        while (pos + 4 <= total) {
            f.seek(pos)
            f.readFully(cabecera)
            if (u8(0) != 0xFF) return 1
            val marca = u8(1)
            if (marca == 0xFF) { pos++; continue }               // relleno entre segmentos
            if (marca == 0xDA || marca == 0xD9) return 1         // empiezan los datos de la imagen: ya no hay EXIF
            val largo = (u8(2) shl 8) or u8(3)
            if (largo < 2) return 1
            if (marca == 0xE1 && largo >= 8) {
                val id = ByteArray(6).also { f.readFully(it) }
                if (String(id, Charsets.ISO_8859_1) == "Exif\u0000\u0000") {
                    return orientacionTiff(ByteArray(largo - 8).also { f.readFully(it) }, tiff = 0)
                }
            }
            pos += 2 + largo
        }
        1
    }
}.getOrDefault(1)

private fun orientacionTiff(b: ByteArray, tiff: Int): Int {
    val intel = when (String(b, tiff, 2, Charsets.ISO_8859_1)) {
        "II" -> true
        "MM" -> false
        else -> return 1
    }
    fun u16(i: Int): Int {
        val p = b[i].toInt() and 0xFF
        val s = b[i + 1].toInt() and 0xFF
        return if (intel) p or (s shl 8) else (p shl 8) or s
    }
    fun u32(i: Int): Long = if (intel) u16(i).toLong() or (u16(i + 2).toLong() shl 16) else (u16(i).toLong() shl 16) or u16(i + 2).toLong()
    if (u16(tiff + 2) != 42) return 1
    val ifd0 = Math.toIntExact(tiff + u32(tiff + 4))
    repeat(u16(ifd0)) { k ->
        val entrada = ifd0 + 2 + 12 * k
        // Orientation es SHORT (tipo 3): el valor va en los primeros 2 bytes del campo de valor.
        if (u16(entrada) == 0x0112) return if (u16(entrada + 2) == 3) u16(entrada + 8).takeIf { it in 1..8 } ?: 1 else 1
    }
    return 1
}

/**
 * Aplica la orientación EXIF girando/reflejando los PIXELES. 1 (o algo fuera de 2-8) ⇒ el mismo bitmap, sin copia. Con
 * `getPixels`/`setPixels`, que Android y el sustituto de Windows ya tienen: un solo camino para los dos.
 */
internal fun orientar(bitmap: android.graphics.Bitmap, orientacion: Int): android.graphics.Bitmap {
    if (orientacion !in 2..8) return bitmap
    val w = bitmap.width
    val h = bitmap.height
    val origen = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
    // 5-8 cambian ancho por alto.
    val nw = if (orientacion >= 5) h else w
    val nh = if (orientacion >= 5) w else h
    val destino = IntArray(nw * nh)
    for (y in 0 until h) for (x in 0 until w) {
        // A dónde va el pixel (x, y): índice = fila destino * nw + columna destino.
        val i = when (orientacion) {
            2 -> y * nw + (w - 1 - x)                // espejo horizontal
            3 -> (h - 1 - y) * nw + (w - 1 - x)      // 180°
            4 -> (h - 1 - y) * nw + x                // espejo vertical
            5 -> x * nw + y                          // transpuesta
            6 -> x * nw + (h - 1 - y)                // 90° a la derecha
            7 -> (w - 1 - x) * nw + (h - 1 - y)      // transversa
            else -> (w - 1 - x) * nw + y             // 8: 90° a la izquierda
        }
        destino[i] = origen[y * w + x]
    }
    return android.graphics.Bitmap.createBitmap(nw, nh, android.graphics.Bitmap.Config.ARGB_8888)
        .apply { setPixels(destino, 0, nw, 0, 0, nw, nh) }
}

/**
 * "Powered by Avoqado", muy chico y hasta abajo (founder, 2026-09-01). Sólo en
 * el reposo con marca del negocio: la pantalla sin sesión ya habla entera por
 * Avoqado y ahí el pie sobraría.
 */
@Composable
private fun PoweredByAvoqado(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
    ) {
        Text(
            text = "Powered by",
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
        )
        // Logo horizontal (founder, 21-oct): letras negras sobre fondo claro, blancas sobre oscuro. Se decide por el
        // fondo que de verdad se pinta, así sigue al tema de la ficha y al de fábrica sin preguntar de dónde vino.
        val fondoOscuro = MaterialTheme.colorScheme.background.luminance() < 0.5f
        Image(
            painter = painterResource(
                id = if (fondoOscuro) com.avoqado.pos.R.drawable.avoqado_logo_inline_white
                     else com.avoqado.pos.R.drawable.avoqado_logo_inline_black,
            ),
            contentDescription = "Avoqado",
            modifier = Modifier.height(20.dp),
            contentScale = ContentScale.FillHeight,
        )
    }
}

// MARK: - Carrito en vivo

@Composable
private fun CartMirror(cart: CustomerContent.Cart) {
    // Mientras el cajero teclea: mismo desglose, sin propina (aún no se pide).
    ReceiptBreakdown(
        title = "Tu compra",
        renglones = cart.renglones,
        subtotalCents = cart.subtotalCents,
        descuentos = cart.descuentos,
        taxCents = cart.taxCents,
        tipCents = 0,
        totalCents = cart.totalCents,
    )
}

/**
 * Desglose tipo recibo para la pantalla del cliente: lista de productos arriba
 * (cada uno con su detalle debajo, y los combos agrupados como en el ticket) y,
 * abajo, subtotal + un renglón por descuento + impuestos + propina + total. Cada
 * línea opcional aparece solo cuando aplica. Lo usan tanto el espejo del carrito
 * como el paso de cobro.
 */
@Composable
private fun ReceiptBreakdown(
    title: String,
    renglones: List<RenglonCliente>,
    subtotalCents: Int,
    descuentos: List<DescuentoCliente>,
    taxCents: Int,
    tipCents: Int,
    totalCents: Int,
    etiqueta: String = "Total",
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(
                horizontal = AvoqadoTheme.spacing.xl,
                vertical = AvoqadoTheme.spacing.lg,
            ),
        )
        HorizontalDivider()

        // El último artículo agregado importa más que el primero: la lista
        // crece hacia abajo y el cliente sigue lo que acaba de pasar.
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = AvoqadoTheme.spacing.xl,
                vertical = AvoqadoTheme.spacing.md,
            ),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
        ) {
            items(renglones, key = { it.key }) { renglon ->
                // Un producto de combo va con sangría, más chico y sin precio: el precio
                // es el del combo, en el renglón de arriba (igual que el ticket impreso).
                val estilo = if (renglon.esComponente) MaterialTheme.typography.bodyLarge
                             else MaterialTheme.typography.titleMedium
                Row(verticalAlignment = Alignment.Top) {
                    Text(
                        text = if (renglon.esComponente || renglon.cantidad == 0) "" else "${renglon.cantidad}×",
                        style = estilo,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(52.dp),
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = if (renglon.esComponente) AvoqadoTheme.spacing.lg else 0.dp),
                    ) {
                        Text(
                            text = if (renglon.esComponente && renglon.cantidad > 1) {
                                "${renglon.cantidad}× ${renglon.nombre}"
                            } else {
                                renglon.nombre
                            },
                            style = estilo,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // Lo que explica el precio: modificadores, peso, cortesía,
                        // descuento del producto, nota.
                        renglon.detalle?.let { detalle ->
                            Text(
                                text = detalle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    renglon.precioCents?.let { precio ->
                        Text(
                            // BRUTO: abajo se pinta Subtotal y cada descuento por separado,
                            // así que la línea va a precio de lista o los renglones no
                            // sumarían el subtotal que ve el cliente.
                            text = money(precio),
                            style = estilo,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        // Totales: lo que el cliente revisa antes de pagar.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(AvoqadoTheme.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xs),
        ) {
            // Subtotal se muestra cuando hay algo que restar/sumar aparte (para
            // que "Total" no sea idéntico y confunda).
            if (descuentos.isNotEmpty() || taxCents > 0 || tipCents > 0) {
                TotalRow("Subtotal", money(subtotalCents))
            }
            // Cada descuento con su nombre y DESTACADO en verde: que el cliente vea
            // qué le rebajaron y por qué, no un «Descuento» suelto.
            descuentos.forEach { descuento ->
                TotalRow(
                    label = descuento.etiqueta,
                    value = "−${money(descuento.cents)}",
                    highlight = true,
                )
            }
            if (taxCents > 0) TotalRow("Impuestos", money(taxCents))
            // Propina: solo si el cliente dejó algo.
            if (tipCents > 0) TotalRow("Propina", money(tipCents))
            Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = etiqueta,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = money(totalCents),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun TotalRow(label: String, value: String, highlight: Boolean = false) {
    val color = if (highlight) com.avoqado.pos.designsystem.theme.Success
                else MaterialTheme.colorScheme.onSurfaceVariant
    val weight = if (highlight) FontWeight.Bold else FontWeight.Normal
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = color,
            fontWeight = weight,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
            color = color,
            fontWeight = weight,
        )
    }
}

// MARK: - Estrellas

// MARK: - "¿Algo más?" — el momento de upsell

/**
 * 🔴 Regla de oro de una pantalla de cliente: NUNCA tapar el total. La barra de
 * arriba se queda fija y el "+ $X" de la vista previa aparece a su lado, para que el
 * cliente siempre sepa cuánto va a pagar.
 *
 * 🔴 Marcar NO cobra. El botón primario nace APAGADO y sólo se prende cuando hay algo
 * marcado: la pantalla nunca invita a confirmar la nada, y refuerza que el toque
 * marca en vez de agregar.
 *
 * En pantallas no táctiles (`canInteract=false`) se pinta lo mismo SIN botones: es
 * señalización para que el cajero la señale. Cero controles muertos esperando un
 * toque que el firmware de la NP511 se queda.
 */
@Composable
private fun UpsellPrompt(
    c: CustomerContent.Upsell,
    canInteract: Boolean,
    onToggle: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // D12 (18-nov): en una pantalla baja (la de la D3: 1280×800, ~533 dp) los dos botones apilados no cabían y «No, gracias»
    // quedaba fuera, sin verse. Ahí van lado a lado.
    UpsellPromptContenido(c, canInteract, onToggle, onConfirm, onDismiss, botonesEnFila = maxHeight < 640.dp)
}

@Composable
private fun UpsellPromptContenido(
    c: CustomerContent.Upsell,
    canInteract: Boolean,
    onToggle: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    botonesEnFila: Boolean,
) {
    val upsellAccent = acento() ?: UpsellAccent
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xxl),
    ) {
        // El total, siempre visible.
        Row(verticalAlignment = Alignment.Bottom) {
            Text("Tu total", fontSize = CdBody, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(AvoqadoTheme.spacing.md))
            Text(money(c.cartTotalCents), fontSize = CdAmount, lineHeight = CdAmount * 1.1f, fontWeight = FontWeight.Bold, color = acento() ?: Color.Unspecified)
            Spacer(Modifier.weight(1f))
            if (c.selectedDeltaCents > 0) {
                Text(
                    "+ ${money(c.selectedDeltaCents)}",
                    fontSize = CdBody,
                    fontWeight = FontWeight.Bold,
                    color = upsellAccent,
                )
            }
        }
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.surfaceVariant)

        Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
        Text(
            text = "¿Algo más?",
            fontSize = CdTitle,
            lineHeight = CdTitle * 1.2f,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.lg))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            c.cards.forEach { card ->
                UpsellCardView(
                    card = card,
                    selected = card.ruleId in c.selectedRuleIds,
                    enabled = canInteract,
                    modifier = Modifier.weight(1f),
                    onClick = { onToggle(card.ruleId) },
                )
            }
        }

        Spacer(Modifier.weight(1f))

        if (canInteract) {
            val hasSelection = c.selectedRuleIds.isNotEmpty()
            val agregar: @Composable (Modifier) -> Unit = { modifier ->
                Button(
                    onClick = onConfirm,
                    enabled = hasSelection,
                    modifier = modifier.height(96.dp),
                    shape = RoundedCornerShape(AvoqadoTheme.cornerRadius.lg),
                ) {
                    Text(
                        // Codex r11: lado a lado en una pantalla angosta, «Agregar · $12,499.00» no cabe en una línea; el importe ya se
                        // ve arriba, así que en fila el botón dice sólo «Agregar».
                        text = if (hasSelection && !botonesEnFila) "Agregar · ${money(c.selectedDeltaCents)}" else "Agregar",
                        fontSize = CdActionMain,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            // "No, gracias" es una salida legítima, no letra chica gris — la misma
            // postura que ya tomó "Sin propina" más abajo en este archivo.
            val noGracias: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = modifier,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = LocalPrimarioSinAcento.current.takeOrElse { MaterialTheme.colorScheme.primary },
                    ),
                ) {
                    Text("No, gracias", fontSize = CdBody, fontWeight = FontWeight.Bold)
                }
            }
            if (botonesEnFila) {
                Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                    noGracias(Modifier.weight(1f).height(96.dp))
                    agregar(Modifier.weight(1.4f))
                }
            } else {
                agregar(Modifier.fillMaxWidth())
                Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                noGracias(Modifier.fillMaxWidth().height(74.dp))
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(vertical = AvoqadoTheme.spacing.lg),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Pídelo en la caja",
                    fontSize = CdBody,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** El verde de marca aparece SÓLO en el estado marcado: un acento único significa algo. */
private val UpsellAccent = Color(0xFF7ADD2C)

@Composable
private fun UpsellCardView(
    card: com.avoqado.pos.pos.data.model.UpsellCard,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val upsellAccent = acento() ?: UpsellAccent
    Card(
        modifier = modifier
            .height(190.dp)
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
            .then(if (enabled) Modifier.clickable { onClick() } else Modifier)
            .then(
                if (selected) {
                    Modifier.border(4.dp, upsellAccent, RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                } else {
                    Modifier
                },
            )
            .alpha(if (enabled) 1f else 0.62f),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            // D16 (3-nov): sin foto, o si no carga (sin red), las iniciales del producto, como Square; antes, un recuadro gris vacío.
            MiniaturaConIniciales(
                url = card.imageUrl,
                nombre = card.name,
                modifier = Modifier
                    .size(104.dp)
                    .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md)),
            )
            Column(verticalArrangement = Arrangement.Center, modifier = Modifier.weight(1f)) {
                Text(
                    card.name,
                    fontSize = CdBody,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        money(card.displayPriceCents),
                        fontSize = CdBody,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    card.badge?.let {
                        Spacer(Modifier.width(AvoqadoTheme.spacing.sm))
                        Text(it, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = upsellAccent)
                    }
                }
                card.headline?.let {
                    Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
                    Text(
                        it,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                }
            }
        }
    }
}

// MARK: - Propina

@Composable
private fun TipPrompt(c: CustomerContent.Tip, onTip: (Int) -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "¿Deseas dejar propina?",
            fontSize = CdTitle,
            lineHeight = CdTitle * 1.2f,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        Text(
            text = money(c.amountCents),
            fontSize = CdAmount,
            lineHeight = CdAmount * 1.1f,
            fontWeight = FontWeight.Bold,
            color = acento() ?: Color.Unspecified,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.xl))
        // Los botones ocupan el ANCHO de la pantalla. Antes medían ~115px en
        // una pantalla de 1280 y quedaban pegados entre sí: un blanco difícil
        // para alguien que toca de paso, y errarle cuesta dinero al mesero.
        // Hasta 6 porcentajes: una fila (≤ 4, de 150 dp) o dos filas parejas. Con dos filas las tarjetas toman el alto que
        // quede en la pantalla (hasta 120 dp): en la 2.ª pantalla de la D3 (853×533 dp) con 120 fijos «Sin propina» salía cortado.
        val filas = tipRows(c.options)
        val dosFilas = filas.size > 1
        Column(
            modifier = if (dosFilas) Modifier.weight(1f, fill = false) else Modifier,
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
        ) {
            filas.forEach { fila ->
                Row(
                    modifier = Modifier.fillMaxWidth().then(if (dosFilas) Modifier.weight(1f, fill = false).heightIn(max = 120.dp) else Modifier),
                    horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg),
                ) {
                    fila.forEach { option ->
                        Card(
                            modifier = Modifier
                                .weight(1f)
                                .then(if (dosFilas) Modifier.fillMaxHeight() else Modifier.height(150.dp))
                                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.lg))
                                .then(acento()?.let { Modifier.border(3.dp, it, RoundedCornerShape(AvoqadoTheme.cornerRadius.lg)) } ?: Modifier)
                                .clickable { onTip(option.tipCents) },
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text("${option.percent}%", fontSize = CdActionMain, fontWeight = FontWeight.Bold)
                                Text(money(option.tipCents), fontSize = CdActionSub, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    // Con 5, la fila corta se completa con huecos: todas las tarjetas miden lo mismo.
                    repeat(filas[0].size - fila.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
        // "Sin propina" es una salida legítima, no letra chica gris.
        Text(
            text = "Sin propina",
            fontSize = CdBody,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { onTip(0) }
                .padding(horizontal = AvoqadoTheme.spacing.xxl, vertical = AvoqadoTheme.spacing.lg),
        )
    }
}

// MARK: - Le toca al cajero: solo el total, nada tocable

@Composable
private fun TotalOnly(c: CustomerContent.Total) {
    // Con productos: desglose tipo recibo (lo que el cliente revisa antes de
    // pagar). Sin productos (monto personalizado, o una parte de una cuenta
    // dividida): el total en grande con su etiqueta («Total» o «Tu parte»).
    if (c.renglones.isNotEmpty()) {
        ReceiptBreakdown(
            title = "Tu compra",
            renglones = c.renglones,
            subtotalCents = c.subtotalCents,
            descuentos = c.descuentos,
            taxCents = c.taxCents,
            tipCents = c.tipCents,
            totalCents = c.totalCents,
            etiqueta = c.etiqueta,
        )
        return
    }
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = c.etiqueta,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Text(
            text = money(c.totalCents),
            fontSize = CdAmount,
            lineHeight = CdAmount * 1.1f,
            fontWeight = FontWeight.Bold,
            color = acento() ?: Color.Unspecified,
        )
    }
}

// MARK: - Cobrando

@Composable
private fun ChargingPrompt(c: CustomerContent.Charging) {
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = money(c.totalCents),
            fontSize = CdAmount,
            lineHeight = CdAmount * 1.1f,
            fontWeight = FontWeight.Bold,
            color = acento() ?: Color.Unspecified,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
        Text(
            text = c.message,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

// MARK: - Gracias + recibo

@Composable
private fun DonePrompt(
    c: CustomerContent.Done,
    canInteract: Boolean,
    receiptSend: CustomerDisplayState.ReceiptSend,
    onWhatsApp: (String) -> Unit,
    onEmail: (String) -> Unit,
    /** Las estrellas ya pagado ([DoneConPregunta]); null = este cobro no se califica o el cliente no puede tocar. */
    pregunta: (@Composable (enviado: Boolean, alPedir: ((DoneMode) -> Unit)?) -> Unit)?,
    onKeepAlive: () -> Unit,
) {
    // «Ofrecer recibo» apagado: sin QR ni envío, sólo el gracias y el total.
    val url = c.receiptUrl?.takeIf { c.offerReceipt }
    // Pantalla TÁCTIL + hay recibo → el cliente elige y TECLEA aquí mismo su
    // WhatsApp/correo (teclado propio). Si no es táctil (o no hay recibo), queda
    // el QR: el cliente lo hace en su teléfono. La detección de táctil es por
    // hardware (ver CustomerDisplayState.setTouchCapable).
    if (canInteract && url != null && c.conFormulario) {
        // Un formulario por ticket: el número que tecleó el cliente de una venta no se queda para el ticket de otra (hz:7fab3d27:D1).
        key(url) { DoneInteractive(c.totalCents, url, receiptSend, onWhatsApp, onEmail, onKeepAlive, c.lineaBajoElTotal, pregunta) }
    } else if (pregunta != null) {
        pregunta(false, null)
    } else {
        DoneQrOnly(c.totalCents, url, c.lineaBajoElTotal)
    }
}

/** Redondeo de efectivo: la línea gris bajo lo cobrado («Venta $39.92 · Redondeo +$0.08»). Nada sin redondeo. */
@Composable
private fun LineaDeRedondeo(texto: String?) {
    if (texto == null) return
    Text(text = texto, fontSize = CdBody, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
}

@Composable
private fun DoneQrOnly(totalCents: Int, url: String?, lineaDeRedondeo: String? = null) {
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = gracias("¡Gracias por tu compra!"),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        Text(
            text = money(totalCents),
            fontSize = if (url != null) 52.sp else CdAmount,
            lineHeight = (if (url != null) 52.sp else CdAmount) * 1.1f,
            fontWeight = FontWeight.Bold,
            color = acento() ?: Color.Unspecified,
        )
        LineaDeRedondeo(lineaDeRedondeo)
        url?.let { link ->
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = "Escanea tu ticket",
                fontSize = CdActionMain,
                lineHeight = CdActionMain * 1.15f,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            // El QR cede alto antes que el renglón de abajo, que en la D3 salía cortado (hz:7fab3d27:D2).
            BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                val margen = AvoqadoTheme.spacing.md
                val lado = (maxHeight - margen * 2).coerceIn(1.dp, 240.dp)
                Box(modifier = Modifier.clip(RoundedCornerShape(24.dp)).background(Color.White).padding(margen)) {
                    QrCode(content = link, size = lado)
                }
            }
            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
            Text(
                text = "Recíbelo por WhatsApp o correo,\ncalifícanos y factura",
                fontSize = CdBody,
                lineHeight = CdBody * 1.3f,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private enum class DoneMode { Options, WhatsApp, Email }

@Composable
private fun DoneInteractive(
    totalCents: Int,
    url: String,
    receiptSend: CustomerDisplayState.ReceiptSend,
    onWhatsApp: (String) -> Unit,
    onEmail: (String) -> Unit,
    onKeepAlive: () -> Unit,
    lineaDeRedondeo: String? = null,
    pregunta: (@Composable (enviado: Boolean, alPedir: ((DoneMode) -> Unit)?) -> Unit)? = null,
) {
    var mode by remember { mutableStateOf(DoneMode.Options) }
    var input by remember { mutableStateOf("") }
    // Mismo país/lada que el cajero (misma lista de Countries). México por default.
    var country by remember { mutableStateOf(com.avoqado.pos.designsystem.components.Countries.pinned[0]) }
    var showCountryPicker by remember { mutableStateOf(false) }
    // Cada interacción reinicia el temporizador de regreso al reposo: mientras el
    // cliente teclea, la pantalla NO se le desaparece.
    fun touched() = onKeepAlive()

    fun abrir(teclado: DoneMode) { touched(); input = ""; mode = teclado }

    // Enviado con éxito: confirmación y ya (el timer de la pantalla la regresa
    // sola al reposo). Con pregunta, la confirmación va en el lugar del ticket: mandárselo no le quita las estrellas.
    if (receiptSend == CustomerDisplayState.ReceiptSend.Sent) {
        if (pregunta != null) pregunta(true, null) else SentConfirmation()
        return
    }

    when (mode) {
        DoneMode.Options -> if (pregunta != null) pregunta(false, ::abrir) else DoneOptions(
            totalCents = totalCents,
            url = url,
            lineaDeRedondeo = lineaDeRedondeo,
            onWhatsApp = { abrir(DoneMode.WhatsApp) },
            onEmail = { abrir(DoneMode.Email) },
        )
        DoneMode.WhatsApp -> Box(modifier = Modifier.fillMaxSize()) {
            PhoneEntryPad(
                country = country,
                national = input,
                sending = receiptSend == CustomerDisplayState.ReceiptSend.Sending,
                error = receiptSend == CustomerDisplayState.ReceiptSend.Error,
                // Lo que lleva su país, como el kiosco (México = 10 exactos; hz:nube0000:nae727f6): antes 8 a 15 con
                // cualquier país y «+5212345678» salía a un número que no existe.
                canSend = whatsAppDelClienteCompleto(input, country),
                aviso = avisoDelWhatsAppDelCliente(input, country),
                onPickCountry = { touched(); showCountryPicker = true },
                // Hasta 15 (E.164) y no hasta el tope del país: cortar en silencio volvía bueno un número incompleto al cambiar la bandera.
                onKey = { touched(); if (input.length < 15) input += it },
                onDelete = { touched(); input = input.dropLast(1) },
                onBack = { touched(); mode = DoneMode.Options },
                // Mismo formato que el cajero: "+{lada}{dígitos}", y sólo si está completo.
                onSend = { touched(); whatsAppDelCliente(input, country)?.let(onWhatsApp) },
            )
            if (showCountryPicker) {
                CountryPicker(
                    onPick = { touched(); country = it; showCountryPicker = false },
                    onClose = { touched(); showCountryPicker = false },
                )
            }
        }
        DoneMode.Email -> EntryPad(
            title = "Tu correo",
            value = input,
            placeholder = "correo@ejemplo.com",
            sending = receiptSend == CustomerDisplayState.ReceiptSend.Sending,
            error = receiptSend == CustomerDisplayState.ReceiptSend.Error,
            canSend = input.contains("@") && input.substringAfter("@").contains("."),
            onKey = { touched(); input += it },
            onDelete = { touched(); input = input.dropLast(1) },
            onBack = { touched(); mode = DoneMode.Options },
            onSend = { touched(); onEmail(input) },
        )
    }
}

/** Pregunta por [ticket] y da su calificación, o null mientras (o si) no se puede calificar. */
@Composable
private fun calificacionDe(ticket: String, dueño: CalificacionYaPagada?): Calificacion? {
    if (dueño == null) return null
    LaunchedEffect(ticket) { dueño.preguntar(ticket) }
    val estado by dueño.estado.collectAsState()
    return estado?.takeIf { it.ticket == ticket && it.sePregunta }
}

/**
 * El «Gracias» con las estrellas: lo pagado y la pregunta a un lado; su ticket (o Google, con 5) al otro. En la D3 (853×533 dp) no cabe en
 * una columna. El acomodo es el mismo antes de que llegue la pregunta: «WhatsApp» y «Correo» no se mueven bajo el dedo del cliente.
 * ponytail: pensado para pantallas acostadas, como todas las de hoy; en una vertical saldría apretado.
 */
@Composable
private fun DoneConPregunta(
    c: CustomerContent.Done,
    calificacion: Calificacion?,
    enviado: Boolean,
    alPedir: ((DoneMode) -> Unit)?,
    onEstrellas: (Int) -> Unit,
    onMotivo: (String) -> Unit,
    onRespuesta: (Int, Int) -> Unit,
) {
    val google = calificacion?.aGoogle
    val faltanExtras = calificacion != null && calificacion.extras.isNotEmpty() && !calificacion.enviada
    val ticket = c.receiptUrl?.takeIf { c.offerReceipt }
    Row(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.xl),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1.6f).fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Las estrellas quedan clavadas: si subieran al pedir el motivo, el segundo toque del cliente caería en un motivo que no
            // eligió (auditoría del código r1 #1). Arriba caben tres renglones de pregunta y abajo dos filas de motivos, en los 533 dp de la D3.
            Column(
                modifier = Modifier.weight(ARRIBA_DE_LAS_ESTRELLAS).padding(bottom = AvoqadoTheme.spacing.md),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = if (calificacion == null) Arrangement.Center else Arrangement.Bottom,
            ) {
                Text(
                    text = gracias("¡Gracias por tu compra!"),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = money(c.totalCents),
                    fontSize = 44.sp,
                    lineHeight = 44.sp * 1.1f,
                    fontWeight = FontWeight.Bold,
                    color = acento() ?: Color.Unspecified,
                )
                LineaDeRedondeo(c.lineaBajoElTotal)
                if (calificacion != null) {
                    val texto = when {
                        calificacion.estrellas == 0 || faltanExtras -> calificacion.pregunta ?: "¿Cómo te atendimos?"
                        calificacion.pideMotivo -> "¿Qué podemos mejorar?"
                        google != null -> "¡Gracias! ¿Nos ayudas en Google?"
                        else -> "¡Gracias por tu opinión!"
                    }
                    val letra = if (texto.length > 40) 28.sp else 34.sp
                    Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                    Text(text = texto, fontSize = letra, lineHeight = letra * 1.2f, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                }
            }
            if (calificacion != null) {
                EstrellasDeCalificacion(
                    seleccion = calificacion.estrellas,
                    onToque = onEstrellas,
                    tamano = 80.dp,
                    separacion = AvoqadoTheme.spacing.md,
                    colorLleno = acento() ?: Warning,
                    colorVacio = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                )
                Column(Modifier.weight(1f)) {
                    if (faltanExtras) {
                        calificacion.extras.forEachIndexed { cual, texto ->
                            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val letra = if (texto.length > 24) 17.sp else 22.sp
                                Text(text = texto, modifier = Modifier.weight(1f), fontSize = letra, lineHeight = letra * 1.2f, fontWeight = FontWeight.Bold)
                                EstrellasDeCalificacion(
                                    seleccion = calificacion.respuestas[cual] ?: 0,
                                    onToque = { onRespuesta(cual, it) },
                                    tamano = 48.dp,
                                    separacion = 0.dp,
                                    colorLleno = acento() ?: Warning,
                                    colorVacio = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                                    modifier = Modifier.width(240.dp),
                                    de = texto,
                                )
                            }
                        }
                    }
                    if (calificacion.pideMotivo) {
                        calificacion.motivos.chunked(2).forEach { par ->
                            Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                                par.forEach { BotonDelGracias(it, Modifier.weight(1f)) { onMotivo(it) } }
                            }
                        }
                    }
                }
            }
        }
        if (google != null || ticket != null) {
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (enviado && google == null) {
                    Text(text = "✓", fontSize = 72.sp, color = com.avoqado.pos.designsystem.theme.Success, fontWeight = FontWeight.Bold)
                    Text(text = "¡Ticket enviado!", fontSize = CdBody, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                } else {
                    Box(Modifier.clip(RoundedCornerShape(20.dp)).background(Color.White).padding(AvoqadoTheme.spacing.sm).size(190.dp)) {
                        QrCode(content = google ?: ticket.orEmpty(), size = 190.dp)
                    }
                    Text(
                        // Con más preguntas pendientes, el título todavía es la pregunta: aquí se dice a dónde lleva el QR.
                        text = if (google == null) "Tu ticket" else if (faltanExtras) "¿Nos ayudas en Google?" else "Escanea con tu celular",
                        fontSize = 22.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                if (alPedir != null) {
                    Spacer(Modifier.height(AvoqadoTheme.spacing.md))
                    BotonDelGracias("WhatsApp", Modifier.fillMaxWidth()) { alPedir(DoneMode.WhatsApp) }
                    Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
                    BotonDelGracias("Correo", Modifier.fillMaxWidth()) { alPedir(DoneMode.Email) }
                }
            }
        }
    }
}

/** De lo que sobra junto a las estrellas, cuánto va arriba por cada parte de abajo. */
private const val ARRIBA_DE_LAS_ESTRELLAS = 1.3f

@Composable
private fun BotonDelGracias(texto: String, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .height(64.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = texto, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

@Composable
private fun SentConfirmation() {
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(text = "✓", fontSize = 96.sp, color = com.avoqado.pos.designsystem.theme.Success, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
        Text(
            text = "¡Ticket enviado!",
            fontSize = CdTitle,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        Text(
            text = gracias("Gracias por tu compra"),
            fontSize = CdBody,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DoneOptions(
    totalCents: Int,
    url: String,
    onWhatsApp: () -> Unit,
    onEmail: () -> Unit,
    lineaDeRedondeo: String? = null,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = gracias("¡Gracias por tu compra!"),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
        Text(text = money(totalCents), fontSize = 44.sp, fontWeight = FontWeight.Bold)
        LineaDeRedondeo(lineaDeRedondeo)
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Text(
            text = "¿Cómo quieres tu ticket?",
            fontSize = CdActionMain,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            BigChoice("📱", "WhatsApp", Modifier.weight(1f), onWhatsApp)
            BigChoice("✉️", "Correo", Modifier.weight(1f), onEmail)
        }
        Spacer(Modifier.height(AvoqadoTheme.spacing.lg))
        Text(
            text = "o escanéalo con tu teléfono",
            fontSize = CdBody,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(Color.White)
                .padding(AvoqadoTheme.spacing.sm),
        ) {
            QrCode(content = url, size = 150.dp)
        }
    }
}

@Composable
private fun BigChoice(emoji: String, label: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier
            .height(150.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(text = emoji, fontSize = 52.sp)
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        Text(text = label, fontSize = CdActionSub, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun EntryPad(
    title: String,
    value: String,
    placeholder: String,
    sending: Boolean,
    error: Boolean,
    canSend: Boolean,
    onKey: (String) -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
    onSend: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Text(text = title, fontSize = CdActionMain, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        // Lo tecleado, grande; si está vacío, la pista.
        Text(
            text = value.ifBlank { placeholder },
            fontSize = 40.sp,
            fontWeight = FontWeight.Bold,
            color = if (value.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (error) {
            Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
            Text(
                text = "No se pudo enviar. Revisa e intenta de nuevo.",
                fontSize = CdBody,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        TeclasQueCaben(filas = 5, separacion = 6.dp, altoDeSiempre = 72.dp) { EmailPad(onKey, onDelete, keyHeight = it) }
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            PadButton(
                label = "Atrás",
                modifier = Modifier.weight(1f),
                filled = false,
                enabled = !sending,
                onClick = onBack,
            )
            PadButton(
                label = if (sending) "Enviando…" else "Enviar",
                modifier = Modifier.weight(2f),
                filled = true,
                enabled = canSend && !sending,
                onClick = onSend,
            )
        }
    }
}

/**
 * El teclado toma el alto que dejan los demás renglones, y «Atrás» y «Enviar» siempre se ven. Con las teclas de alto fijo, en la D3
 * (533 dp de alto) los botones quedaban fuera de la pantalla, sin poder deslizar (hz:7fab3d27:D2). Donde sobra alto, miden lo de siempre.
 */
@Composable
private fun ColumnScope.TeclasQueCaben(filas: Int, separacion: Dp, altoDeSiempre: Dp, teclado: @Composable (altoDeTecla: Dp) -> Unit) {
    BoxWithConstraints(Modifier.weight(1f, fill = false)) {
        // En pixeles enteros, hacia abajo: con medios pixeles cada fila se redondea hacia arriba y la última sale más baja.
        val alto = with(LocalDensity.current) { ((constraints.maxHeight - separacion.roundToPx() * (filas - 1)) / filas).toDp() }
        teclado(alto.coerceIn(0.dp, altoDeSiempre))
    }
}

@Composable
private fun PhoneEntryPad(
    country: Country,
    national: String,
    sending: Boolean,
    error: Boolean,
    canSend: Boolean,
    aviso: String?,
    onPickCountry: () -> Unit,
    onKey: (String) -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
    onSend: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(AvoqadoTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Text(text = "Tu WhatsApp", fontSize = CdActionMain, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CountryChip(country = country, onClick = onPickCountry)
            // Número nacional tecleado.
            Text(
                text = national.ifBlank { "número" },
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
                color = if (national.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        // Qué le falta al número, en su país («Falta 1 dígito: un número de México lleva 10»): gris mientras falta, rojo si
        // sobra o empieza mal. Si ya está completo, que no se pudo enviar. La línea siempre ocupa su lugar: las teclas toman
        // el alto que sobra (hz:7fab3d27:D2) y, si apareciera y se quitara, se moverían bajo el dedo del cliente. Sin nada que
        // decir va un espacio y no "": a un texto vacío Android le da menos alto y las teclas brincaban 14 px (visto en la D3).
        Spacer(Modifier.height(AvoqadoTheme.spacing.xs))
        Text(
            text = aviso ?: if (error) "No se pudo enviar. Revisa e intenta de nuevo." else " ",
            fontSize = CdBody,
            color = if (aviso?.startsWith("Falta") == true) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
        TeclasQueCaben(filas = 4, separacion = AvoqadoTheme.spacing.sm, altoDeSiempre = 96.dp) { NumericPad(onKey, onDelete, keyHeight = it) }
        Spacer(Modifier.height(AvoqadoTheme.spacing.md))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            PadButton("Atrás", Modifier.weight(1f), filled = false, enabled = !sending, onClick = onBack)
            PadButton(
                label = if (sending) "Enviando…" else "Enviar",
                modifier = Modifier.weight(2f),
                filled = true,
                enabled = canSend && !sending,
                onClick = onSend,
            )
        }
    }
}

/** Chip de país + lada, tocable → abre el selector. Lo comparten el recibo por WhatsApp y el teclado del kiosco. */
@Composable
internal fun CountryChip(country: Country, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = AvoqadoTheme.spacing.md, vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm),
    ) {
        Text(text = country.flag, fontSize = 30.sp)
        Text(text = "+${country.dialCode}", fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(text = "▾", fontSize = 26.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun CountryPicker(onPick: (Country) -> Unit, onClose: () -> Unit) {
    // Overlay a pantalla completa con un scrim; la lista se toca con el dedo.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .fillMaxHeight(0.9f)
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surface)
                // Consumir el clic para que tocar dentro NO cierre.
                .clickable(enabled = false) {},
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(AvoqadoTheme.spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Elige tu país",
                    fontSize = CdActionMain,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "✕", fontSize = 30.sp)
                }
            }
            HorizontalDivider()
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(Countries.all, key = { it.isoCode + it.dialCode }) { c ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(c) }
                            .padding(horizontal = AvoqadoTheme.spacing.lg, vertical = AvoqadoTheme.spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
                    ) {
                        Text(text = c.flag, fontSize = 32.sp)
                        Text(text = c.name, fontSize = 26.sp, modifier = Modifier.weight(1f))
                        Text(
                            text = "+${c.dialCode}",
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
internal fun NumericPad(
    onKey: (String) -> Unit,
    onDelete: () -> Unit,
    compact: Boolean = false,
    // El panel del código del kiosco (601 dp de alto) necesita teclas más bajas para que «Reenviar» y «Cancelar» quepan
    // sin deslizar (visto en la D3, F1 del kiosco con código). Sin valor, el alto de siempre.
    keyHeight: Dp? = null,
) {
    // `compact` existe por la cara del cliente de la Sunmi D3: 800 px de alto. Con teclas
    // de 96 dp el teclado NO cabía y su última fila —el 0, el borrar y el botón de abajo—
    // quedaba fuera de la pantalla. Con 72 dp entra completo, que es lo que hace usable el
    // respaldo de "no aparezco en la lista" en el aparato real.
    val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"))
    Column(verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
                row.forEach { k -> Key(k, Modifier.weight(1f), small = compact, height = keyHeight) { onKey(k) } }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
            Spacer(Modifier.weight(1f))
            Key("0", Modifier.weight(1f), small = compact, height = keyHeight) { onKey("0") }
            Key("⌫", Modifier.weight(1f), small = compact, height = keyHeight, onClick = onDelete)
        }
    }
}

@Composable
private fun EmailPad(onKey: (String) -> Unit, onDelete: () -> Unit, keyHeight: Dp) {
    val rows = listOf(
        "1234567890".map { it.toString() },
        "qwertyuiop".map { it.toString() },
        "asdfghjkl".map { it.toString() },
        "zxcvbnm".map { it.toString() },
        listOf("@", ".", "_", "-"),
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { k -> Key(k, Modifier.weight(1f), small = true, height = keyHeight) { onKey(k) } }
                if (row === rows.last()) Key("⌫", Modifier.weight(1f), small = true, height = keyHeight, onClick = onDelete)
            }
        }
    }
}

@Composable
internal fun Key(label: String, modifier: Modifier, small: Boolean = false, height: Dp? = null, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .height(height ?: if (small) 72.dp else 96.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, fontSize = if (small) 26.sp else 34.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun PadButton(label: String, modifier: Modifier, filled: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val bg = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainer
        filled -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
        filled -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier = modifier
            .height(84.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, fontSize = CdActionSub, fontWeight = FontWeight.Bold, color = fg)
    }
}
