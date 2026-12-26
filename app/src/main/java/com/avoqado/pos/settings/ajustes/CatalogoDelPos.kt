package com.avoqado.pos.settings.ajustes

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.LocalAtm
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.Tune
import com.avoqado.pos.bloqueo.AjusteDelBloqueo
import com.avoqado.pos.bloqueo.subtituloDelBloqueo
import com.avoqado.pos.dactilar.ajustes.TextosDelLector
import com.avoqado.pos.maquina.TEXTO_SIN_PERMISO
import com.avoqado.pos.printing.data.model.PaperWidth
import com.avoqado.pos.printing.data.model.PrinterConnectionType
import com.avoqado.pos.printing.data.model.TablaDeAcentos
import com.avoqado.pos.printing.presentation.AYUDA_IMPRESORA_GENERICA
import com.avoqado.pos.printing.presentation.PINES_DEL_CAJON
import com.avoqado.pos.printing.presentation.TEXTO_IMPRESORA_GENERICA
import com.avoqado.pos.printing.presentation.esteAparato
import com.avoqado.pos.printing.presentation.rolesConfigurables
import com.avoqado.pos.settings.domain.AjustesDelAparato
import com.avoqado.pos.settings.domain.Aspecto
import com.avoqado.pos.settings.domain.EnElPanelWeb
import com.avoqado.pos.settings.domain.PosMode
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
    const val BLOQUEO_DE_PANTALLA = "bloqueo-de-pantalla"
    const val LECTOR_DE_HUELLAS = "lector-de-huellas"
    const val ASPECTO = "aspecto"
    const val LADO_DEL_CARRITO = "lado-del-carrito"
    const val SONIDO_SIN_COBRO = "sonido-sin-cobro"
    const val ESCANER_CON_CAMARA = "escaner-con-camara"
    const val ACTUALIZAR_APP = "actualizar-app"

    fun panel(destino: EnElPanelWeb): String = "panel:${destino.name}"
}

/** Lo que el catálogo necesita saber del aparato y de quien lo usa; sin Android, para poder probarlo en la JVM. */
data class ContextoDeAjustes(
    val esEscritorio: Boolean,
    val esAdministrador: Boolean,
    val puedeConfigurarMaquina: Boolean,
    val venueSlug: String?,
    val impresorasGuardadas: Int,
    /** Los roles (`PrinterRole.value`) que trae alguna impresora guardada: «Bar» sólo se ofrece en «Funciones» si alguna ya lo tiene. */
    val rolesDeImpresoras: Set<String>,
    /** «Impresoras» enseña «Otras impresoras de …»: hay guardadas que no son de recibos. */
    val hayOtrasImpresoras: Boolean,
    /** «Impresoras» enseña «Comandas de la sucursal»: hay impresoras del panel que esta caja no tiene guardadas. */
    val hayImpresorasDelLocal: Boolean,
    /** Quien mira puede cambiarlas en el panel: ve «Editar en el panel web» (si no, «Pídele a tu gerente…»). */
    val puedeEditarImpresorasEnElPanel: Boolean,
    val pantallaDelClienteDetectada: Boolean,
    val barrasEscondidas: Boolean,
    val modoActual: String,
    /** El ajuste del candado de ESTE aparato; la entrada sólo sale si `soportado` (el SERVIDOR ya lo manda). (hz:5e806e4b) */
    val bloqueoDePantalla: AjusteDelBloqueo,
    /** ADMIN_UP: lo cambia. Los demás lo abren en gris y leen otra frase de permiso; se indexa sólo la que ve. */
    val puedeCambiarBloqueo: Boolean,
    /** La ventana mide 600 dp o más: Cobrar y Mesas enseñan el carrito al lado (sólo ahí tiene sentido «Lado del carrito»). */
    val esTablet: Boolean = true,
    val versionDeLaApp: String = "",
    val esSunmi: Boolean = false,
    /** Lo que este aparato tiene guardado de sí mismo (Ajustes › Este aparato). */
    val delAparato: AjustesDelAparato = AjustesDelAparato(),
    /** Hay cajas sin cámara (Sunmi D3): ahí «Escáner con la cámara» no tiene qué ajustar (hz:f28a005c:D7). */
    val tieneCamara: Boolean = true,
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
    val bloqueoDePantalla: DestinoDeAjuste.Pagina,
    val lectorDeHuellas: DestinoDeAjuste.Pagina,
    val aspecto: DestinoDeAjuste.Pagina,
    val ladoDelCarrito: DestinoDeAjuste.Pagina,
    val sonidoSinCobro: DestinoDeAjuste.Pagina,
    val escanerConCamara: DestinoDeAjuste.Pagina,
    val actualizarApp: DestinoDeAjuste.Pagina,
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
 *
 * `palabras` lleva TODO lo que se lee dentro de cada página, tal cual, para que el buscador lo encuentre (F8, Codex código
 * r1-r3). Lo fija `BuscadorEncuentraLoDeAdentroTest` de WINDOWS: rinde cada página y truena si un texto no la trae. Una
 * opción que sale de una lista del código entra desde esa lista, nunca copiada; y lo que sólo ve cierta persona, o sólo
 * aparece en cierto caso, entra sólo cuando [ContextoDeAjustes] dice que se ve.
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
                "Pantallas del cobro", "Qué se le muestra al cliente durante el cobro, en este aparato.",
                "Pedir calificación", "estrellas", "reseñas",
                "Este aparato no tiene pantalla para el cliente: aquí no se piden estrellas.", "No se le piden estrellas al cliente.",
                "Sale sólo si el cliente puede tocar su pantalla: prende «El cliente elige propina y calificación» en «Pantalla del cliente».",
                "Ya pagado, el cliente toca de 1 a 5 estrellas en su pantalla.",
                "Pedir propina", "Se muestra la pantalla de propina antes de confirmar.", "No se ofrece propina en el cobro.",
                "Estos ajustes se cambian desde el panel web de Avoqado.", "Se guarda en tu cuenta, así que necesita conexión.",
                "Porcentajes sugeridos", "Los botones que verá el cliente al dejar propina.", "Agregar %", "Agregar",
                "Ya son seis: quita uno para agregar otro.", "Se cambian desde el panel web de Avoqado.",
                "Cómo se calcula",
                "El porcentaje de propina se calcula sobre el total de la cuenta, con IVA, como en las terminales de cobro. " +
                    "En una cuenta de $116 pesos, el 10 % sugerido son $11.60.",
                "Lo de arriba es de ESTE aparato: otra caja del mismo negocio puede tener otros porcentajes. " +
                    "El panel web de Avoqado los cambia para todas de una vez.",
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
            palabras = palabrasDeImpresoras(ctx),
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
                "monitor",
                "Segunda pantalla detectada. El cliente ve su carrito y el total.",
                "No se detecta una segunda pantalla en este equipo.",
                "El cliente elige propina y calificación",
                "Actívalo solo si el cliente alcanza la segunda pantalla. El cajero espera mientras elige la propina; las estrellas salen ya pagado.",
                "Kiosco de llegadas", "check-in",
                "La pantalla del cliente muestra los nombres de la clase: cada quien toca el suyo y confirma su llegada con un " +
                    "código que le llega por WhatsApp y correo. Se abre 20 minutos antes de la clase y se cierra pasada la " +
                    "tolerancia que pusiste en Ajustes de Reservaciones. Necesita que el cliente alcance la segunda pantalla.",
                "Invertir pantallas", "No disponible",
                "Este equipo no permitió mover la caja a la otra pantalla.",
                "Este equipo no tiene una segunda pantalla; no hay nada que invertir.",
                "El cliente sí puede tocar su pantalla (Avoqado le reenvía los toques), pero el cajero no podría escribir ahí: " +
                    "Android no le da teclado a esa pantalla.",
                "Termina la venta en curso para poder cambiar de pantalla.",
                "El cliente ve la pantalla grande y el cajero trabaja en la chica.",
                "¿Volver a la pantalla normal?",
            ),
        ),
        // El lector de huellas sólo se conecta a la PC (WINDOWS; hz:45c542ef:D1). Todos la abren: activar, registrar y quitar piden
        // `teams:update` o la autorización de un gerente adentro.
        EntradaDeAjuste(
            id = IdsDeAjustes.LECTOR_DE_HUELLAS,
            seccion = SeccionDeAjustes.HARDWARE,
            titulo = "Lector de huellas",
            descripcion = "Entrar con el dedo en esta caja",
            icono = Icons.Outlined.Fingerprint,
            destino = contenidos.lectorDeHuellas,
            palabras = listOf("huella", "dedo", "lector", "biometrico") + TextosDelLector.fijos,
        ).takeIf { ctx.esEscritorio },
        EntradaDeAjuste(
            id = IdsDeAjustes.MODO,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Modo",
            descripcion = "Mostrador, Mesas o Citas",
            icono = Icons.Outlined.Tune,
            destino = contenidos.modo,
            valor = ctx.modoActual,
            palabras = listOf(
                "punto de venta", "Elige el modo de operación para este dispositivo", "Sugerido para tu giro",
                "Activo en 1 dispositivo", "¡Listo!",
                // Los avisos del candado del modo (hz:66afeac5): «¿por qué no me deja cambiar el modo?» lleva aquí.
                com.avoqado.pos.settings.domain.AVISO_SIN_PERMISO_CAMBIAR_MODO,
            ) + PosMode.entries.flatMap { listOf(it.displayName, it.description) },
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.PERSONALIZAR_MENU,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Personalizar menú",
            descripcion = "Qué opciones aparecen en Más",
            icono = Icons.Outlined.GridView,
            destino = contenidos.personalizarMenu,
            // Y los interruptores de adentro: cada opción de «Más» que se puede esconder.
            palabras = listOf("Elige qué opciones aparecen en el menú principal de este aparato", "Guardar") +
                PreferenciasDelMenu.configurables.map { it.second },
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.ESCONDER_BARRAS,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Esconder barras de Android",
            descripcion = "Que no se pueda salir de la app",
            icono = Icons.Outlined.Lock,
            destino = contenidos.esconderBarras,
            valor = if (ctx.barrasEscondidas) "Activado" else "Desactivado",
            palabras = listOf(
                "Fijar Avoqado en pantalla",
                "Oculta la barra del sistema y evita que se salgan de la app. Para salir se usa el botón de abajo.",
                "Salir de la app", "No cierra tu sesión: al volver sigues donde estabas.",
            ),
        ).takeIf { !ctx.esEscritorio }, // la PC no tiene barras de Android ni fija la pantalla (hz:24296dac:D4)
        // Bloqueo de pantalla con PIN (hz:5e806e4b): sólo si el SERVIDOR ya lo manda para este aparato. Quien no puede cambiarlo
        // también lo abre y lo ve en gris (sin `razonNoDisponible`, como la hoja de antes).
        EntradaDeAjuste(
            id = IdsDeAjustes.BLOQUEO_DE_PANTALLA,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Bloqueo de pantalla",
            descripcion = "Pedir PIN si nadie la toca",
            icono = Icons.Outlined.Lock,
            destino = contenidos.bloqueoDePantalla,
            valor = subtituloDelBloqueo(ctx.bloqueoDePantalla),
            palabras = listOf(
                "Bloquear la pantalla con PIN",
                "Si nadie toca la pantalla, se tapa y pide PIN para volver a entrar. Viene apagado.",
                "Se bloquea después de", "sin que nadie la toque",
                "Se tapa sólo la pantalla del POS (la que usa el personal), sea la chica o la grande. La pantalla del cliente y el " +
                    "kiosco nunca se tapan.",
                // Con nombre en la sesión termina «… la sesión (hoy, <nombre>).»: el nombre no se busca.
                "Para entrar, cada quien escribe su propio PIN: el sistema reconoce quién es y entra con su nombre y sus permisos, " +
                    "como «Cambiar usuario». Sin internet sólo entra quien tiene la sesión.",
                if (ctx.puedeCambiarBloqueo) {
                    "Sólo administradores, propietarios y superadmin pueden cambiar esto. En todos los planes."
                } else {
                    "Sólo un administrador o propietario puede cambiarlo. Pídeselo, o lo cambian desde el DASHBOARD."
                },
            ) + AjusteDelBloqueo.MINUTOS.map { "$it min" },
        ).takeIf { ctx.bloqueoDePantalla.soportado },
        // La QuickPay sólo se conecta a la PC (WINDOWS). Sin permiso se ve en gris y dice cómo entrar.
        EntradaDeAjuste(
            id = IdsDeAjustes.MAQUINA_DE_EFECTIVO,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Máquina de efectivo",
            descripcion = "QuickPay Mini: IP y emparejar esta PC",
            icono = Icons.Outlined.LocalAtm,
            destino = contenidos.maquinaDeEfectivo,
            palabras = listOf(
                "deuda", "sin emparejar",
                "Conecta esta PC con la QuickPay Mini de la tienda. Sólo una PC por máquina registra sus cobros: " +
                    "emparejar ésta se la quita a la que la tenía.",
                "IP de la máquina, por ejemplo 192.168.1.50", "Probar conexión", "Emparejar esta PC con la máquina",
                "Desemparejar", "Emparejar y desemparejar necesitan internet.",
                "Lo que la máquina les debe a clientes", "Se paga con un retiro de caja, con el folio en la nota.",
                "Imprimir comprobante",
            ),
            razonNoDisponible = if (ctx.puedeConfigurarMaquina) null else TEXTO_SIN_PERMISO,
        ).takeIf { ctx.esEscritorio },
        EntradaDeAjuste(
            id = IdsDeAjustes.ASPECTO,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Aspecto",
            descripcion = "Claro, oscuro o como el sistema",
            icono = Icons.Outlined.Palette,
            destino = contenidos.aspecto,
            valor = ctx.delAparato.aspecto.etiqueta,
            palabras = listOf("tema", "modo oscuro", TextosDelAparato.ASPECTO) + Aspecto.entries.map { it.etiqueta },
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.LADO_DEL_CARRITO,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Lado del carrito",
            descripcion = "Derecha o izquierda",
            icono = Icons.Outlined.SwapHoriz,
            destino = contenidos.ladoDelCarrito,
            valor = if (ctx.delAparato.carritoALaIzquierda) TextosDelAparato.IZQUIERDA else TextosDelAparato.DERECHA,
            palabras = listOf("zurdo", "cuenta", TextosDelAparato.LADO_DEL_CARRITO, TextosDelAparato.DERECHA, TextosDelAparato.IZQUIERDA),
        ).takeIf { ctx.esTablet },
        EntradaDeAjuste(
            id = IdsDeAjustes.SONIDO_SIN_COBRO,
            seccion = SeccionDeAjustes.HARDWARE,
            titulo = "Sonidos",
            descripcion = TextosDelAparato.SONAR,
            icono = Icons.Outlined.VolumeUp,
            destino = contenidos.sonidoSinCobro,
            valor = prendido(ctx.delAparato.sonarSiNoSeCobra),
            palabras = listOf("rechazo", "tarjeta rechazada", "tono", TextosDelAparato.SONAR, TextosDelAparato.SONAR_DESCRIPCION),
        ),
        EntradaDeAjuste(
            id = IdsDeAjustes.ESCANER_CON_CAMARA,
            seccion = SeccionDeAjustes.HARDWARE,
            titulo = "Escáner con la cámara",
            descripcion = "Leer códigos con la cámara",
            icono = Icons.Outlined.QrCodeScanner,
            destino = contenidos.escanerConCamara,
            valor = prendido(ctx.delAparato.escanerConCamara),
            palabras = listOf("pistola", "código de barras", "lector", TextosDelAparato.ESCANER, TextosDelAparato.ESCANER_DESCRIPCION),
        ).takeIf { !ctx.esEscritorio && ctx.tieneCamara }, // la PC no tiene cámara: usa su propio escáner
        EntradaDeAjuste(
            id = IdsDeAjustes.ACTUALIZAR_APP,
            seccion = SeccionDeAjustes.ESTE_APARATO,
            titulo = "Actualizar la app",
            descripcion = "Versión ${ctx.versionDeLaApp}",
            icono = Icons.Outlined.SystemUpdate,
            destino = contenidos.actualizarApp,
            palabras = listOf("versión", "actualización", TextosDelAparato.VERSION_INSTALADA, ctx.versionDeLaApp) + when {
                ctx.esEscritorio -> listOf(TextosDelAparato.BUSCAR_EN_STORE, TextosDelAparato.SI_NO_SE_ABRE)
                ctx.esSunmi -> listOf(TextosDelAparato.SUNMI)
                else -> listOf(TextosDelAparato.BUSCAR_EN_PLAY)
            },
        ),
    ).map { e ->
        // «Sólo en este aparato» sólo donde es verdad: lo que guarda únicamente esta caja. Las que mezclan (huellas, máquina de
        // efectivo, impresoras, propinas, pantalla del cliente, bloqueo) se quedan sin letrero: su texto ya dice qué llega a
        // otras cajas (Codex r1 #13, r2 #12).
        if (e.id !in PAGINAS_DE_ESTE_APARATO) e
        else "Sólo en ${esteAparato(ctx.esEscritorio)}".let { a -> e.copy(alcance = a, palabras = e.palabras + a) }
    }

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

/** Las páginas que sólo guardan en este aparato: llevan el letrero «Sólo en este aparato». */
val PAGINAS_DE_ESTE_APARATO: Set<String> = setOf(
    IdsDeAjustes.ASPECTO, IdsDeAjustes.LADO_DEL_CARRITO, IdsDeAjustes.SONIDO_SIN_COBRO, IdsDeAjustes.ESCANER_CON_CAMARA,
    IdsDeAjustes.ACTUALIZAR_APP, IdsDeAjustes.MODO, IdsDeAjustes.ESCONDER_BARRAS, IdsDeAjustes.PERSONALIZAR_MENU,
)

/** Lo que se lee en «Impresoras y cajón» (la lista) y en «Configurar impresora». */
private fun palabrasDeImpresoras(ctx: ContextoDeAjustes): List<String> {
    val aparato = esteAparato(ctx.esEscritorio)
    val lista = listOf(
        "Tickets y cajón de esta caja", "Imprimir prueba", "Abrir cajón", "No configurada",
        "${aparato.replaceFirstChar { it.uppercase() }} no tiene impresora de tickets: sin ella no sale el ticket ni abre el " +
            "cajón. Agrégala abajo, en «Disponibles para agregar».",
        "Comandas de cocina: sin impresora",
        "Al cobrar no se manda comanda a cocina. Si tu negocio prepara pedidos, agrega una impresora de cocina abajo o " +
            "configúrala en el panel.",
        "Disponibles para agregar", "Conectadas a $aparato o en la red del local", "Buscar de nuevo", "Buscando…",
        "Buscando impresoras por USB, red y Bluetooth…", "Todas las impresoras que se encontraron ya están agregadas arriba",
        "No se encontraron impresoras",
        "Conecta la impresora por USB, o asegúrate que esté encendida y en la misma red WiFi o emparejada por Bluetooth",
        "Agregar", "¿No aparece tu impresora?", "Agrégala escribiendo su dirección IP. El puerto estándar es 9100.",
        "Dirección IP", "Puerto", "Nombre (opcional)", "Agregar impresora",
    )
    val otras = if (ctx.hayOtrasImpresoras) listOf("Otras impresoras de $aparato") else emptyList()
    // «Editar en el panel web» sólo lo ve quien puede editarlas (Codex código r3): la cajera ve «Pídele a tu gerente…».
    val delLocal = if (!ctx.hayImpresorasDelLocal) emptyList() else listOf(
        "Comandas de la sucursal", "Llegan a todas las cajas. Si cambian de dirección, la app las encuentra sola.",
        if (ctx.puedeEditarImpresorasEnElPanel) "Editar en el panel web ↗" else "Pídele a tu gerente que las cambie en el panel web.",
    )
    val configurar = listOf(
        "Configurar impresora", "Conectar", "Desconectar",
        "Funciones", "Selecciona para qué tipo de impresiones usar esta impresora.",
        "Ancho de papel", "Recorrer a la derecha",
        "Déjalo en 0 salvo que el ticket salga mocho de la izquierda. Eso pasa con un rollo angosto puesto con adaptadores en " +
            "una impresora más ancha. Imprime la página de prueba, cuenta el primer número de la regla que alcances a ver y " +
            "ponlo aquí.",
        "Tabla de acentos",
        "Déjala en Normal salvo que los acentos salgan como símbolos (CAFETER═A). Imprime la página de prueba: trae una línea " +
            "con acentos por cada tabla. Elige aquí la que salga bien.",
        TEXTO_IMPRESORA_GENERICA, AYUDA_IMPRESORA_GENERICA,
        "Impresión automática", "Imprimir tickets automáticamente", "Imprimir comandas automáticamente",
        "Abrir cajón en ventas de efectivo", "Conector del cajón",
        "Elige el conector que indica el cable de tu cajón; el 2 es el más común. Si eliges el equivocado, el cajón no abre o " +
            "puede abrirse otro cajón conectado. Pruébalo con «Abrir cajón de dinero».",
        "Copias", "Imprimir página de prueba", "Abrir cajón de dinero", "Eliminar impresora",
    )
    // Las opciones de cada selector, desde su lista: la que se agregue ahí se busca sola. Los roles, los mismos que ofrece la
    // hoja (`rolesConfigurables`): «Bar» sólo si una impresora guardada ya lo trae, para no mandar a buscar lo que no se ve.
    val opciones = rolesConfigurables(ctx.rolesDeImpresoras).map { it.displayName } + PaperWidth.entries.map { it.displayName } +
        TablaDeAcentos.entries.map { it.etiqueta } + PINES_DEL_CAJON.map { it.second } +
        PrinterConnectionType.entries.map { it.displayName }
    return lista + otras + delLocal + configurar + opciones
}
