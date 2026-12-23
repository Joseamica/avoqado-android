package com.avoqado.pos.settings.ajustes

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Storefront
import androidx.compose.material.icons.outlined.Tablet
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.avoqado.pos.designsystem.components.AvoqadoModalBottomSheet
import com.avoqado.pos.designsystem.components.CircleBackButton
import com.avoqado.pos.designsystem.components.CircularIconButton
import com.avoqado.pos.designsystem.components.SearchPillField
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

// MARK: - Estado

/**
 * Lo que recuerda la pantalla de Ajustes: la pila de niveles, el texto del buscador y lo que registró la página abierta
 * ([AlSalir], [AlRegresar], [ConTitulo]). Cada registro lleva el id de su página y sólo cuenta el de la página que está en
 * la pila (F9): lo de una página que ya salió no se consulta aunque su desmontaje todavía no haya corrido.
 * Varios [AlSalir] de la misma página: basta uno que diga que no. Varios [AlRegresar]: el último registrado va primero.
 */
@Stable
class EstadoDeAjustes internal constructor(pilaInicial: List<Nivel>) {
    var pila: List<Nivel> by mutableStateOf(pilaInicial)
        internal set
    var busqueda: String by mutableStateOf("")
        internal set

    private class Registro<T>(val pagina: String, val valor: T)

    private val salidas = mutableListOf<Registro<() -> Boolean>>()
    private val regresos = mutableListOf<Registro<() -> Boolean>>()
    private val titulos = mutableStateListOf<Registro<String>>()

    val paginaAbierta: String? get() = (pila.lastOrNull() as? Nivel.Pagina)?.id

    /** Le pregunta a la página abierta, EN ESTE MOMENTO, si se puede salir de ella (F1). Sin página, siempre sí. */
    fun puedeSalir(): Boolean {
        val id = paginaAbierta ?: return true
        return salidas.filter { it.pagina == id }.all { it.valor() }
    }

    internal fun interceptaRegreso(): Boolean {
        val id = paginaAbierta ?: return false
        return regresos.filter { it.pagina == id }.asReversed().any { it.valor() }
    }

    internal fun tituloDe(id: String): String? = titulos.lastOrNull { it.pagina == id }?.valor

    /** Pasa a [nueva] si la página abierta deja salir. true si quedó ahí (también si ya estaba). */
    internal fun ir(nueva: List<Nivel>): Boolean {
        if (nueva == pila) return true
        if (!puedeSalir()) return false
        pila = nueva
        return true
    }

    internal fun registrarSalida(pagina: String, puedeSalir: () -> Boolean) = registrar(salidas, pagina, puedeSalir)
    internal fun registrarRegreso(pagina: String, intercepta: () -> Boolean) = registrar(regresos, pagina, intercepta)
    internal fun registrarTitulo(pagina: String, titulo: String) = registrar(titulos, pagina, titulo)

    private fun <T> registrar(lista: MutableList<Registro<T>>, pagina: String, valor: T): () -> Unit {
        val registro = Registro(pagina, valor)
        lista += registro
        return { lista.remove(registro) } // por identidad: quitarlo dos veces no hace nada
    }
}

/**
 * «←», Atrás (ANDROID) y Esc (WINDOWS): si la página no deja salir, nada; si tiene un nivel interno abierto, lo cierra; si
 * no, sube un nivel, y desde la raíz sale de Ajustes con [alCerrar].
 */
fun EstadoDeAjustes.intentarRegresar(alCerrar: () -> Unit) {
    if (!puedeSalir() || interceptaRegreso()) return
    pila = pila.regresar() ?: run { alCerrar(); return }
}

/**
 * La pila se guarda SIEMPRE (girar la tablet o reconstruir la actividad vuelve al ajuste donde estaba) y lo guardado gana a
 * [idInicial]. [idInicial] abre directo en ese ajuste con el camino completo, así «←» sube igual que si se hubiera llegado
 * tocando; si es una liga o no está disponible, abre en la raíz.
 */
@Composable
fun rememberEstadoDeAjustes(entradas: List<EntradaDeAjuste>, idInicial: String?): EstadoDeAjustes {
    val raiz = listOf<Nivel>(Nivel.Secciones)
    val saver = Saver<EstadoDeAjustes, ArrayList<String>>(
        save = { ArrayList(it.pila.aTexto()) },
        restore = { guardada -> EstadoDeAjustes(pilaDesdeTexto(guardada)?.let { sinPaginaPerdida(it, entradas) } ?: raiz) },
    )
    return rememberSaveable(saver = saver) {
        val inicial = entradas.firstOrNull { it.id == idInicial }
            ?.let { (accionAlTocar(it, raiz, deVecinos = false) as? AccionDeAjuste.Navegar)?.pila }
        EstadoDeAjustes(inicial ?: raiz)
    }
}

/** Una página guardada que ya no se puede abrir (p. ej. le quitaron el permiso) se cambia por su sección. */
private fun sinPaginaPerdida(pila: List<Nivel>, entradas: List<EntradaDeAjuste>): List<Nivel> {
    val pagina = pila.last() as? Nivel.Pagina ?: return pila
    val abre = entradas.any { it.id == pagina.id && it.destino is DestinoDeAjuste.Pagina && it.razonNoDisponible == null }
    return if (abre) pila else pila.dropLast(1)
}

// MARK: - La ventana

/** La ventana real: tapa las pestañas y conecta Atrás (ANDROID) y Esc (WINDOWS) con [intentarRegresar] (Codex r4 #1). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VentanaDeAjustes(
    entradas: List<EntradaDeAjuste>,
    ancha: Boolean,
    alCerrar: () -> Unit,
    abrirEnlace: (String) -> Unit,
    idInicial: String? = null,
) {
    val estado = rememberEstadoDeAjustes(entradas, idInicial)
    val alCerrarActual by rememberUpdatedState(alCerrar)
    AvoqadoModalBottomSheet(
        onDismissRequest = {},
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = null,
        conXPropia = true,
        aPantallaCompleta = true,
        alAtras = { estado.intentarRegresar(alCerrarActual) },
    ) {
        AjustesScreen(estado, entradas, ancha, alCerrar, abrirEnlace)
    }
}

// MARK: - La pantalla

/**
 * «Ajustes» como Square: dos columnas desde 840 dp, una en pantallas angostas. Un solo árbol para cualquier ancho (F4): la
 * página abierta está siempre en el mismo lugar con `key(id)`, así cruzar los 840 dp no borra lo escrito.
 *
 * Toda salida (✕, «←», un vecino, un resultado del buscador, la tarjeta del modo, una liga al panel) pregunta antes a la
 * página (F1) y todo
 * toque pasa por [accionAlTocar] (F7). El buscador nunca tapa la página: en ancha sus resultados van en la izquierda y en
 * angosta sólo existe en la raíz.
 */
@Composable
fun AjustesScreen(
    estado: EstadoDeAjustes,
    entradas: List<EntradaDeAjuste>,
    ancha: Boolean,
    alCerrar: () -> Unit,
    abrirEnlace: (url: String) -> Unit,
    idDeLaTarjeta: String? = IdsDeAjustes.MODO, // la entrada que se pinta como tarjeta arriba de la izquierda
) {
    val alCerrarActual = rememberUpdatedState(alCerrar)
    val porId = remember(entradas) { entradas.associateBy { it.id } }
    val secciones = seccionesVisibles(entradas)
    val distribucion = distribucion(estado.pila, ancha, secciones.firstOrNull() ?: SeccionDeAjustes.entries.first())
    val acciones = Acciones(
        estado = estado,
        cerrar = { if (estado.puedeSalir()) alCerrarActual.value() },
        regresar = { estado.intentarRegresar(alCerrarActual.value) },
        tocar = { entrada, deVecinos ->
            when (val accion = accionAlTocar(entrada, estado.pila, deVecinos)) {
                is AccionDeAjuste.Navegar -> estado.ir(accion.pila)
                // Abrir el navegador también es salir: lo veta la página abierta, desde la lista, los vecinos o el buscador.
                is AccionDeAjuste.AbrirEnlace -> { if (estado.puedeSalir()) abrirEnlace(accion.url); false }
                AccionDeAjuste.Nada -> false
            }
        },
    )
    val tarjeta = idDeLaTarjeta?.let(porId::get)

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        // Fuera de las columnas: cambiar de ancha a angosta no lo reinicia.
        estado.paginaAbierta?.let { id ->
            key(id) { (porId[id]?.destino as? DestinoDeAjuste.Pagina)?.mientrasEstaAbierta?.invoke() }
        }
        Row(Modifier.fillMaxSize()) {
            val izquierda = distribucion.izquierda
            if (ancha && izquierda != null) {
                Izquierda(izquierda, entradas, secciones, tarjeta, acciones)
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Derecha(
                columna = distribucion.derecha,
                ancha = ancha,
                entradas = entradas,
                porId = porId,
                secciones = secciones,
                tarjeta = tarjeta,
                acciones = acciones,
                alCerrar = alCerrarActual,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Lo que hace cada toque; todo pasa por aquí para que el veto y [accionAlTocar] valgan desde cualquier lugar. */
private class Acciones(
    val estado: EstadoDeAjustes,
    val cerrar: () -> Unit,
    val regresar: () -> Unit,
    /** true si navegó (o ya estaba ahí). */
    val tocar: (EntradaDeAjuste, deVecinos: Boolean) -> Boolean,
) {
    fun irA(pila: List<Nivel>) { estado.ir(pila) }
    fun tocarResultado(entrada: EntradaDeAjuste) { if (tocar(entrada, false)) estado.busqueda = "" }
}

private class ControlDeLaPagina(
    private val id: String,
    private val estado: EstadoDeAjustes,
    private val alCerrar: State<() -> Unit>,
) : ControlDePagina {
    /** Una página que ya salió de la pila no mueve nada (p. ej. un «Listo» que llega tarde). */
    private val abierta get() = estado.paginaAbierta == id

    override fun regresar() { if (abierta) estado.intentarRegresar(alCerrar.value) }
    override fun cerrarAjustes() { if (abierta && estado.puedeSalir()) alCerrar.value() }
    override fun registrarSalida(puedeSalir: () -> Boolean) = estado.registrarSalida(id, puedeSalir)
    override fun registrarRegreso(intercepta: () -> Boolean) = estado.registrarRegreso(id, intercepta)
    override fun registrarTitulo(titulo: String) = estado.registrarTitulo(id, titulo)
}

// MARK: - Columna izquierda (ancha)

@Composable
private fun Izquierda(
    columna: Columna,
    entradas: List<EntradaDeAjuste>,
    secciones: List<SeccionDeAjustes>,
    tarjeta: EntradaDeAjuste?,
    acciones: Acciones,
) {
    val espacio = AvoqadoTheme.spacing
    Column(
        Modifier
            .width(280.dp)
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .testTag("ajustes-izquierda"),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = espacio.lg, vertical = espacio.md)) {
            BotonCerrar(acciones.cerrar)
            Spacer(Modifier.height(espacio.md))
            Text(
                text = "Ajustes",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(espacio.md))
            Buscador(acciones.estado)
            tarjeta?.let {
                Spacer(Modifier.height(espacio.sm))
                TarjetaDelModo(it) { acciones.tocar(it, false) }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (acciones.estado.busqueda.isNotBlank()) {
                Resultados(entradas, acciones)
            } else when (columna) {
                is Columna.ListaDeSecciones -> ListaDeSecciones(secciones, columna.seleccionada, acciones)
                is Columna.RenglonesDe -> {
                    RegresarALasSecciones(columna.seccion) {
                        acciones.irA(listOf(Nivel.Secciones, Nivel.Seccion(columna.seccion)))
                    }
                    renglonesDe(entradas, columna.seccion).forEach { entrada ->
                        Renglon(entrada, compacto = true, seleccionado = entrada.id == columna.seleccionado) {
                            acciones.tocar(entrada, true)
                        }
                    }
                }
                is Columna.Pagina -> Unit // la izquierda nunca lleva una página
            }
        }
    }
}

@Composable
private fun RegresarALasSecciones(seccion: SeccionDeAjustes, alTocar: () -> Unit) {
    val espacio = AvoqadoTheme.spacing
    Row(
        Modifier.fillMaxWidth().clickable(onClick = alTocar).padding(horizontal = espacio.lg, vertical = espacio.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Sin descripción propia: en ancha, «Regresar» es sólo el «←» de la página (a la derecha).
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(espacio.sm))
        Text(seccion.titulo, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    }
}

// MARK: - Columna derecha (o la única, en angosta)

@Composable
private fun Derecha(
    columna: Columna,
    ancha: Boolean,
    entradas: List<EntradaDeAjuste>,
    porId: Map<String, EntradaDeAjuste>,
    secciones: List<SeccionDeAjustes>,
    tarjeta: EntradaDeAjuste?,
    acciones: Acciones,
    alCerrar: State<() -> Unit>,
    modifier: Modifier,
) {
    val titulo = when (columna) {
        is Columna.ListaDeSecciones -> "Ajustes"
        is Columna.RenglonesDe -> columna.seccion.titulo
        is Columna.Pagina -> acciones.estado.tituloDe(columna.id) ?: porId[columna.id]?.titulo.orEmpty()
    }
    // En angosta, todo nivel menos la raíz dice a dónde regresa (F5); en ancha, «←» sólo en una página. Con un nivel interno
    // abierto (la página puso su `ConTitulo`), «←» lo cierra y regresa a la página misma: dice el título de su entrada.
    val nivelInterno = (columna as? Columna.Pagina)?.id?.takeIf { acciones.estado.tituloDe(it) != null }
    val anterior = when {
        ancha -> null
        nivelInterno != null -> porId[nivelInterno]?.titulo
        else -> acciones.estado.pila.dropLast(1).lastOrNull()?.let(::tituloDelNivel)
    }
    Column(modifier.fillMaxHeight().testTag("ajustes-derecha")) {
        Cabecera(
            titulo = titulo,
            conCerrar = !ancha,
            anterior = anterior,
            conRegresar = ancha && columna is Columna.Pagina,
            acciones = acciones,
            // A qué cajas llega lo de esta página («Sólo en este aparato»); sólo en una página, nunca en una lista.
            alcance = (columna as? Columna.Pagina)?.let { porId[it.id]?.alcance },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (columna) {
                is Columna.ListaDeSecciones -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    // La raíz en angosta: el buscador y la tarjeta sólo viven aquí, así nunca tapan una página (F1).
                    Column(Modifier.padding(AvoqadoTheme.spacing.lg)) {
                        Buscador(acciones.estado)
                        tarjeta?.let {
                            Spacer(Modifier.height(AvoqadoTheme.spacing.sm))
                            TarjetaDelModo(it) { acciones.tocar(it, false) }
                        }
                    }
                    if (acciones.estado.busqueda.isNotBlank()) Resultados(entradas, acciones)
                    else ListaDeSecciones(secciones, columna.seleccionada, acciones)
                }
                is Columna.RenglonesDe -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    renglonesDe(entradas, columna.seccion).forEach { entrada ->
                        Renglon(entrada) { acciones.tocar(entrada, false) }
                    }
                }
                is Columna.Pagina -> key(columna.id) {
                    val destino = porId[columna.id]?.destino as? DestinoDeAjuste.Pagina
                    val control = remember { ControlDeLaPagina(columna.id, acciones.estado, alCerrar) }
                    Box(Modifier.fillMaxSize().imePadding()) { destino?.contenido?.invoke(control) }
                }
            }
        }
    }
}

private fun tituloDelNivel(nivel: Nivel): String = when (nivel) {
    is Nivel.Secciones -> "Ajustes"
    is Nivel.Seccion -> nivel.seccion.titulo
    is Nivel.Pagina -> "" // nunca es el nivel anterior: la pila llega a lo más a una página
}

@Composable
private fun Cabecera(
    titulo: String,
    conCerrar: Boolean,
    anterior: String?,
    conRegresar: Boolean,
    acciones: Acciones,
    alcance: String? = null,
) {
    val espacio = AvoqadoTheme.spacing
    Column(Modifier.fillMaxWidth().padding(horizontal = espacio.lg, vertical = espacio.md)) {
        if (conCerrar) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BotonCerrar(acciones.cerrar)
                if (anterior != null) {
                    Spacer(Modifier.width(espacio.md))
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable(onClick = acciones.regresar)
                            .padding(horizontal = espacio.sm, vertical = espacio.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Regresar", modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(espacio.xs))
                        Text(anterior, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            Spacer(Modifier.height(espacio.md))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (conRegresar) {
                CircleBackButton(onClick = acciones.regresar)
                Spacer(Modifier.width(espacio.md))
            }
            Text(
                text = titulo,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("ajustes-titulo"),
            )
        }
        if (alcance != null) {
            Text(
                text = alcance,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("ajustes-alcance"),
            )
        }
    }
}

// MARK: - Piezas

@Composable
private fun BotonCerrar(alTocar: () -> Unit) =
    CircularIconButton(onClick = alTocar, icon = Icons.Filled.Close, contentDescription = "Cerrar ajustes")

@Composable
private fun Buscador(estado: EstadoDeAjustes) {
    SearchPillField(
        query = estado.busqueda,
        onQueryChange = { estado.busqueda = it },
        placeholder = "Buscar ajustes",
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(AvoqadoTheme.cornerRadius.md)),
        textFieldModifier = Modifier.testTag("ajustes-buscador"),
    )
}

@Composable
private fun TarjetaDelModo(entrada: EntradaDeAjuste, alTocar: () -> Unit) {
    val espacio = AvoqadoTheme.spacing
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(enabled = entrada.razonNoDisponible == null, onClick = alTocar)
            .padding(horizontal = espacio.md, vertical = espacio.sm)
            .testTag("ajustes-tarjeta"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(entrada.icono, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(espacio.sm))
        Text(
            text = entrada.valor?.let { "${entrada.titulo}: $it" } ?: entrada.titulo,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ListaDeSecciones(secciones: List<SeccionDeAjustes>, seleccionada: SeccionDeAjustes?, acciones: Acciones) {
    val espacio = AvoqadoTheme.spacing
    secciones.forEach { seccion ->
        val marcada = seccion == seleccionada
        Row(
            Modifier
                .fillMaxWidth()
                .background(if (marcada) MaterialTheme.colorScheme.surfaceContainerLow else Color.Transparent)
                .semantics { selected = marcada }
                .clickable { acciones.irA(listOf(Nivel.Secciones, Nivel.Seccion(seccion))) }
                .padding(horizontal = espacio.lg, vertical = espacio.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(espacio.md),
        ) {
            Icon(iconoDe(seccion), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
            Text(
                text = seccion.titulo,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (marcada) FontWeight.SemiBold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

private fun iconoDe(seccion: SeccionDeAjustes): ImageVector = when (seccion) {
    SeccionDeAjustes.COBRO -> Icons.Outlined.Payments
    SeccionDeAjustes.CATALOGO -> Icons.Outlined.Category
    SeccionDeAjustes.PERSONAL -> Icons.Outlined.People
    SeccionDeAjustes.HARDWARE -> Icons.Outlined.Devices
    SeccionDeAjustes.NEGOCIO -> Icons.Outlined.Storefront
    SeccionDeAjustes.ESTE_APARATO -> Icons.Outlined.Tablet
    SeccionDeAjustes.PLAN -> Icons.Outlined.WorkspacePremium
}

@Composable
private fun Resultados(entradas: List<EntradaDeAjuste>, acciones: Acciones) {
    val texto = acciones.estado.busqueda.trim()
    val encontrados = buscar(entradas, texto)
    if (encontrados.isEmpty()) {
        Text(
            text = "No hay ajustes con «$texto»",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(AvoqadoTheme.spacing.lg),
        )
        return
    }
    encontrados.forEach { entrada ->
        Renglon(entrada, compacto = true, conSeccion = true) { acciones.tocarResultado(entrada) }
    }
}

/**
 * Un ajuste: ícono, título, descripción (o por qué no está disponible), su valor a la derecha y «>» (o «↗» si abre el panel
 * web). Sin disponibilidad se ve en gris, dice por qué y no hace nada. [compacto] = la lista de la izquierda (título y, si
 * está en gris, su razón).
 */
@Composable
private fun Renglon(
    entrada: EntradaDeAjuste,
    compacto: Boolean = false,
    seleccionado: Boolean = false,
    conSeccion: Boolean = false,
    alTocar: () -> Unit,
) {
    val espacio = AvoqadoTheme.spacing
    val disponible = entrada.razonNoDisponible == null
    val apagado = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .testTag("ajuste:${entrada.id}")
            .background(if (seleccionado) MaterialTheme.colorScheme.surfaceContainerLow else Color.Transparent)
            .semantics { selected = seleccionado }
            .clickable(enabled = disponible, onClick = alTocar)
            .alpha(if (disponible) 1f else 0.38f)
            .padding(horizontal = espacio.lg, vertical = espacio.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(espacio.md),
    ) {
        Icon(entrada.icono, contentDescription = null, tint = apagado, modifier = Modifier.size(if (compacto) 20.dp else 24.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = entrada.titulo,
                style = if (compacto) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                fontWeight = if (seleccionado) FontWeight.SemiBold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!compacto) {
                Text(entrada.razonNoDisponible ?: entrada.descripcion, style = MaterialTheme.typography.bodySmall, color = apagado)
            } else if (!disponible) {
                Text(entrada.razonNoDisponible.orEmpty(), style = MaterialTheme.typography.labelSmall, color = apagado)
            }
            if (conSeccion) Text(entrada.seccion.titulo, style = MaterialTheme.typography.labelSmall, color = apagado)
        }
        if (!compacto) entrada.valor?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = apagado) }
        Icon(
            imageVector = if (entrada.destino is DestinoDeAjuste.Panel) {
                Icons.AutoMirrored.Filled.OpenInNew
            } else {
                Icons.AutoMirrored.Filled.KeyboardArrowRight
            },
            contentDescription = null,
            tint = apagado,
            modifier = Modifier.size(20.dp),
        )
    }
}
