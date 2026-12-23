package com.avoqado.pos.settings.ajustes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.vector.ImageVector
import com.avoqado.pos.settings.domain.GrupoDelPanel

/**
 * Las secciones de la columna izquierda de «Ajustes», en el orden en que se ven.
 * Reusan los títulos de [GrupoDelPanel] para que el panel web y el POS llamen igual a lo mismo.
 */
enum class SeccionDeAjustes(val titulo: String) {
    COBRO(GrupoDelPanel.COBRO.titulo),
    CATALOGO(GrupoDelPanel.CATALOGO.titulo),
    PERSONAL(GrupoDelPanel.PERSONAL.titulo),
    HARDWARE(GrupoDelPanel.OPERACION.titulo),
    NEGOCIO(GrupoDelPanel.NEGOCIO.titulo),
    ESTE_APARATO("Este aparato"),
    PLAN(GrupoDelPanel.PLAN.titulo);

    companion object {
        fun de(grupo: GrupoDelPanel): SeccionDeAjustes = when (grupo) {
            GrupoDelPanel.COBRO -> COBRO
            GrupoDelPanel.CATALOGO -> CATALOGO
            GrupoDelPanel.PERSONAL -> PERSONAL
            GrupoDelPanel.OPERACION -> HARDWARE
            GrupoDelPanel.NEGOCIO -> NEGOCIO
            GrupoDelPanel.PLAN -> PLAN
        }
    }
}

/** Lo que la pantalla de Ajustes le da a cada página que aloja. */
interface ControlDePagina {
    fun regresar()

    /** Cierra Ajustes entero (p. ej. tras «Invertir pantallas», que mueve la caja). Respeta el veto. (Codex r1 #4) */
    fun cerrarAjustes()

    /** No se llaman directo: los usan AlSalir/AlRegresar. Devuelven con qué quitar el registro. */
    fun registrarSalida(puedeSalir: () -> Boolean): () -> Unit
    fun registrarRegreso(intercepta: () -> Boolean): () -> Unit

    /** No se llama directo: lo usa ConTitulo. Devuelve con qué quitar el registro. */
    fun registrarTitulo(titulo: String): () -> Unit
}

/** La página dice si se puede salir; se pregunta EN EL MOMENTO de cada intento. Se quita sola al desmontarse. (F1, F9) */
@Composable
fun ControlDePagina.AlSalir(puedeSalir: () -> Boolean) {
    val control = this
    val actual by rememberUpdatedState(puedeSalir)
    DisposableEffect(control) {
        val quitar = control.registrarSalida { actual() }
        onDispose { quitar() }
    }
}

/**
 * «←»/Atrás/Esc: si la página tiene un nivel interno abierto (p. ej. «Configurar impresora») lo cierra y devuelve true;
 * si devuelve false, Ajustes sube un nivel. Se quita sola al desmontarse. (F2, F9)
 */
@Composable
fun ControlDePagina.AlRegresar(intercepta: () -> Boolean) {
    val control = this
    val actual by rememberUpdatedState(intercepta)
    DisposableEffect(control) {
        val quitar = control.registrarRegreso { actual() }
        onDispose { quitar() }
    }
}

/** Mientras esté compuesta, el encabezado de Ajustes muestra este título en vez del de la entrada. Se quita sola al desmontarse. */
@Composable
fun ControlDePagina.ConTitulo(titulo: String) {
    val control = this
    DisposableEffect(control, titulo) {
        val quitar = control.registrarTitulo(titulo)
        onDispose { quitar() }
    }
}

sealed interface DestinoDeAjuste {
    data class Pagina(
        val contenido: @Composable (ControlDePagina) -> Unit,
        /** Se compone mientras la página esté abierta (sólo para lo que hoy hacía el cierre de la hoja, p. ej. releer el menú). */
        val mientrasEstaAbierta: (@Composable () -> Unit)? = null,
    ) : DestinoDeAjuste

    data class Panel(val url: String) : DestinoDeAjuste
}

data class EntradaDeAjuste(
    val id: String,
    val seccion: SeccionDeAjustes,
    val titulo: String,
    val descripcion: String,
    val icono: ImageVector,
    val destino: DestinoDeAjuste,
    val palabras: List<String> = emptyList(),
    val valor: String? = null,
    /** null = disponible; si no, se ve en gris con este texto y no se abre. */
    val razonNoDisponible: String? = null,
    /** Id de otra entrada que ésta sustituye (p. ej. la liga `panel:ESTACIONES_DE_IMPRESION`); ver [combinar]. */
    val reemplaza: String? = null,
    /** A qué cajas llega lo de esta página, debajo de su título («Sólo en este aparato»); null = la página no lo dice. */
    val alcance: String? = null,
)

/** Las secciones que tienen al menos una entrada, en el orden del enum. */
fun seccionesVisibles(entradas: List<EntradaDeAjuste>): List<SeccionDeAjustes> {
    val conEntradas = entradas.mapTo(HashSet()) { it.seccion }
    return SeccionDeAjustes.entries.filter { it in conEntradas }
}

/** Los renglones de una sección: primero lo que se abre en la tablet, luego las ligas al panel; orden estable. */
fun renglonesDe(entradas: List<EntradaDeAjuste>, seccion: SeccionDeAjustes): List<EntradaDeAjuste> =
    entradas.filter { it.seccion == seccion }
        .sortedBy { it.destino is DestinoDeAjuste.Panel } // sortedBy es estable

/**
 * `base` sin las entradas que algún extra reemplaza, y luego los extras.
 * Orden: el de `base`, después el de `extras`.
 */
fun combinar(base: List<EntradaDeAjuste>, extras: List<EntradaDeAjuste>): List<EntradaDeAjuste> {
    val reemplazadas = extras.mapNotNullTo(HashSet()) { it.reemplaza }
    return base.filterNot { it.id in reemplazadas } + extras
}

/** Un ajuste de cualquier paquete entra así: su fuente + una línea en FUENTES_DE_AJUSTES. (Codex r1 #7) */
interface FuenteDeAjuste {
    @Composable
    fun entradas(): List<EntradaDeAjuste>
}

val FUENTES_DE_AJUSTES: List<FuenteDeAjuste> = emptyList()

@Composable
fun entradasDe(fuentes: List<FuenteDeAjuste>): List<EntradaDeAjuste> = fuentes.flatMap { it.entradas() }
