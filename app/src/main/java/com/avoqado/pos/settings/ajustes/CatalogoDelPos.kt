package com.avoqado.pos.settings.ajustes

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.LocalAtm
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.Tune
import com.avoqado.pos.maquina.TEXTO_SIN_PERMISO
import com.avoqado.pos.settings.domain.EnElPanelWeb
import com.avoqado.pos.settings.domain.PreferenciasDelMenu

/** Los ids de las entradas de hoy; los de las ligas al panel son `panel:<NOMBRE_DEL_ENUM>`. */
object IdsDeAjustes {
    const val PROPINAS = "propinas"
    const val IMPRESORAS = "impresoras"
    const val PANTALLA_DEL_CLIENTE = "pantalla-del-cliente"
    const val MODO = "modo"
    const val PERSONALIZAR_MENU = "personalizar-menu"
    const val ESCONDER_BARRAS = "esconder-barras"
    const val MAQUINA_DE_EFECTIVO = "maquina-de-efectivo"

    fun panel(destino: EnElPanelWeb): String = "panel:${destino.name}"
}

/** Lo que el catálogo necesita saber del aparato y de quien lo usa; sin Android, para poder probarlo en la JVM. */
data class ContextoDeAjustes(
    val esEscritorio: Boolean,
    val esAdministrador: Boolean,
    val puedeConfigurarMaquina: Boolean,
    val venueSlug: String?,
    val impresorasGuardadas: Int,
    val pantallaDelClienteDetectada: Boolean,
    val barrasEscondidas: Boolean,
    val modoActual: String,
)

/** Qué se abre al tocar cada entrada de la tablet: las pantallas que hoy abre la hoja de Ajustes. */
data class ContenidosDelPos(
    val propinas: DestinoDeAjuste.Pagina,
    val impresoras: DestinoDeAjuste.Pagina,
    val pantallaDelCliente: DestinoDeAjuste.Pagina,
    val modo: DestinoDeAjuste.Pagina,
    val personalizarMenu: DestinoDeAjuste.Pagina,
    val esconderBarras: DestinoDeAjuste.Pagina,
    val maquinaDeEfectivo: DestinoDeAjuste.Pagina,
)

fun valorDeImpresoras(guardadas: Int): String = when (guardadas) {
    0 -> "Ninguna"
    1 -> "1 guardada"
    else -> "$guardadas guardadas"
}

/**
 * Lo que hoy trae `SettingsHubSheet` (textos y permisos copiados tal cual) más el «Modo» del aparato.
 *
 * Primero lo que se abre en la tablet, luego las ligas al panel web (que `EnElPanelWeb` ya filtra por sucursal);
 * a un cajero no se le ofrece ninguna liga `soloAdministradores`, tampoco por el buscador, que sólo ve este catálogo.
 * `palabras` lleva lo que se ve DENTRO de cada página (interruptores y botones) para que el buscador lo encuentre.
 */
fun catalogoDelPos(ctx: ContextoDeAjustes, contenidos: ContenidosDelPos): List<EntradaDeAjuste> {
    val tablet = listOfNotNull(
        EntradaDeAjuste(
            id = IdsDeAjustes.PROPINAS,
            seccion = SeccionDeAjustes.COBRO,
            titulo = "Propinas",
            descripcion = "Sobre qué base se calcula el porcentaje",
            icono = Icons.Outlined.Payments,
            destino = contenidos.propinas,
            palabras = listOf(
                "propina", "calificación", "estrellas", "pedir calificación", "pedir propina",
                "porcentajes sugeridos", "pantallas del cobro", "cómo se calcula", "agregar %",
            ),
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.IMPRESORAS,
            seccion = SeccionDeAjustes.HARDWARE,
            // El cajón abre por la impresora de recibos: quien busca «cajón» lo encuentra aquí.
            titulo = "Impresoras y cajón",
            descripcion = "Tickets, comandas y cajón de dinero",
            icono = Icons.Outlined.Print,
            destino = contenidos.impresoras,
            valor = valorDeImpresoras(ctx.impresorasGuardadas),
            // Los títulos de lo que hay DENTRO de «Impresoras» (la lista) y de «Configurar impresora»: sus secciones, botones,
            // interruptores y opciones, y cómo se conecta (bluetooth, usb, red, puerto).
            palabras = listOf(
                "impresora", "cajón", "comanda", "ticket", "cocina", "etiquetas",
                "imprimir recibos automáticamente", "imprimir comandas automáticamente",
                "abrir cajón en ventas de efectivo", "conector del cajón", "copias", "ancho de papel",
                "recorrer a la derecha", "tabla de acentos", "página de prueba", "imprimir prueba", "abrir cajón", "impresión",
                "bluetooth", "usb", "puerto", "dirección ip", "buscar de nuevo", "agregar impresora",
                "otras impresoras", "comandas del local", "editar en el panel web", "disponibles para agregar",
                "recibos y cajón de esta caja", "no aparece tu impresora",
                "configurar impresora", "conectar", "desconectar", "funciones", "58mm", "80mm", "pc850", "pc437",
                "eliminar impresora",
            ),
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.PANTALLA_DEL_CLIENTE,
            seccion = SeccionDeAjustes.HARDWARE,
            titulo = "Pantalla del cliente",
            descripcion = "La segunda pantalla de esta caja",
            icono = Icons.Outlined.Monitor,
            destino = contenidos.pantallaDelCliente,
            valor = if (ctx.pantallaDelClienteDetectada) "Detectada" else "No detectada",
            palabras = listOf(
                "segunda pantalla", "monitor", "invertir pantallas", "kiosco de check-in",
                "el cliente elige propina y calificación", "volver a la pantalla normal",
            ),
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.MODO,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Modo",
            descripcion = "Mostrador, Mesas o Citas",
            icono = Icons.Outlined.Tune,
            destino = contenidos.modo,
            valor = ctx.modoActual,
            palabras = listOf(
                "mesas", "mostrador", "citas", "punto de venta", "giro", "operación", "dispositivo", "agenda", "clases",
            ),
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.PERSONALIZAR_MENU,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Personalizar menú",
            descripcion = "Qué opciones aparecen en Más",
            icono = Icons.Outlined.GridView,
            destino = contenidos.personalizarMenu,
            // Y los interruptores de adentro: cada opción de «Más» que se puede esconder.
            palabras = listOf("menú", "más", "opciones", "menú principal") + PreferenciasDelMenu.configurables.map { it.second },
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.ESCONDER_BARRAS,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Esconder barras de Android",
            descripcion = "Que no se pueda salir de la app",
            icono = Icons.Outlined.Lock,
            destino = contenidos.esconderBarras,
            valor = if (ctx.barrasEscondidas) "Activado" else "Desactivado",
            palabras = listOf("fijar", "fijar avoqado en pantalla", "salir de la app", "barras"),
        ),
        // La QuickPay sólo se conecta a la PC (WINDOWS). Sin permiso se ve en gris y dice cómo entrar.
        EntradaDeAjuste(
            id = IdsDeAjustes.MAQUINA_DE_EFECTIVO,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Máquina de efectivo",
            descripcion = "QuickPay Mini: IP y emparejar esta PC",
            icono = Icons.Outlined.LocalAtm,
            destino = contenidos.maquinaDeEfectivo,
            palabras = listOf(
                "quickpay", "emparejar", "desemparejar", "sin emparejar", "probar conexión", "imprimir comprobante",
                "lo que la máquina les debe a clientes", "deuda", "folio", "retiro de caja",
            ),
            razonNoDisponible = if (ctx.puedeConfigurarMaquina) null else TEXTO_SIN_PERMISO,
        ).takeIf { ctx.esEscritorio },
    )

    val ligas = EnElPanelWeb.entries.mapNotNull { destino ->
        if (destino.soloAdministradores && !ctx.esAdministrador) return@mapNotNull null
        val url = destino.url(ctx.venueSlug) ?: return@mapNotNull null
        EntradaDeAjuste(
            id = IdsDeAjustes.panel(destino),
            seccion = SeccionDeAjustes.de(destino.grupo),
            titulo = destino.etiqueta,
            descripcion = destino.subtitulo + " · en el panel web",
            icono = Icons.Outlined.OpenInNew,
            destino = DestinoDeAjuste.Panel(url),
        )
    }

    return tablet + ligas
}
