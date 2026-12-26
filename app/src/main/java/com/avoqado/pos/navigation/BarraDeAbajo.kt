package com.avoqado.pos.navigation

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Cómo se acomodan las pestañas de la barra de la tableta y de WINDOWS. */
internal enum class FormaDeLaBarra {
    /** En fila, al centro de toda la barra. */
    AL_CENTRO,
    /** En fila, al centro de lo que dejan libre el reloj y las iniciales. */
    JUNTO_AL_RELOJ,
    /** No caben en fila: ícono arriba y nombre abajo. */
    ANGOSTA,
}

/** [izquierda] es lo que ocupan el reloj y las iniciales (con su aire); [pestanas], lo que piden todas en fila. */
internal fun formaDeLaBarra(ancho: Dp, izquierda: Dp, pestanas: Dp): FormaDeLaBarra = when {
    (ancho - pestanas) / 2 >= izquierda -> FormaDeLaBarra.AL_CENTRO
    pestanas <= ancho - izquierda -> FormaDeLaBarra.JUNTO_AL_RELOJ
    else -> FormaDeLaBarra.ANGOSTA
}

private val ANCHO_DE_BOTON = 48.dp
private val IZQUIERDA = ANCHO_DE_BOTON * 2 + 12.dp
private val ENTRE_PESTANAS = 8.dp
private val ORILLA_DE_PASTILLA = 18.dp
private val ICONO_DE_PESTANA = 20.dp
private val ICONO_A_NOMBRE = 8.dp

/**
 * La barra de abajo en tableta y en WINDOWS (founder, 23-dic: «B: botón y barra»): el reloj checador, las iniciales de quien tiene la
 * sesión —un toque abre «Cambiar usuario»— y las pestañas al centro. En teléfono la barra es otra y no lleva ni reloj ni iniciales.
 */
@Composable
internal fun TabletTabBar(
    visibleTabs: List<MainTab>,
    selectedTab: MainTab,
    onTabSelected: (MainTab) -> Unit,
    onClockTap: () -> Unit,
    /** null = la sesión no trae nombre ni correo: sale el ícono de persona. */
    iniciales: String?,
    onUserTap: () -> Unit,
    pendingPaymentCount: Int = 0,
    pendingSalesCount: Int = 0,
    notificacionesSinLeer: Int = 0,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface),
        // 🔴 SIN navigationBarsPadding a propósito. La app esconde el navbar
        // (modo inmersivo), pero el sistema lo muestra TRANSITORIO al pasar
        // el mouse por la orilla — y con ese padding la barra de pestañas
        // saltaba hacia arriba justo debajo del cursor: el cajero apunta a
        // un botón y le cambia de lugar al tocarlo. La barra transitoria se
        // superpone unos segundos y se va sola; mover la interfaz es peor.
    ) {
        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        // Se mide con el texto más ancho (SemiBold, el de la activa) y ese ancho se fija: elegir otra pestaña no mueve a las demás ni
        // cambia la forma de la barra.
        val estilo = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        val medidor = rememberTextMeasurer()
        val densidad = LocalDensity.current
        val anchos = remember(visibleTabs, estilo, densidad, medidor) {
            visibleTabs.map { with(densidad) { medidor.measure(it.shortLabel, estilo, maxLines = 1, softWrap = false).size.width.toDp() } + 1.dp }
        }
        val enFila = anchos.fold(ENTRE_PESTANAS * (anchos.size - 1)) { suma, texto ->
            suma + ORILLA_DE_PASTILLA * 2 + ICONO_DE_PESTANA + ICONO_A_NOMBRE + texto
        }
        // Un teléfono o una terminal acostados tienen ancho de tableta y ~360 dp de alto: ahí la barra no puede comerse la pantalla.
        val alto = if (LocalConfiguration.current.screenHeightDp < 480) 44.dp else 56.dp
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = alto)) {
            val forma = formaDeLaBarra(maxWidth, IZQUIERDA, enFila)
            val angosta = forma == FormaDeLaBarra.ANGOSTA
            Row(Modifier.align(Alignment.CenterStart)) {
                BotonDelReloj(alto, onClockTap)
                BotonDeUsuario(iniciales, alto, onUserTap)
            }
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(start = if (forma == FormaDeLaBarra.AL_CENTRO) 0.dp else IZQUIERDA)
                    .then(if (angosta) Modifier.fillMaxWidth() else Modifier)
                    .selectableGroup(),
                horizontalArrangement = if (angosta) Arrangement.Start else Arrangement.spacedBy(ENTRE_PESTANAS),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                visibleTabs.forEachIndexed { i, tab ->
                    PestanaDeTableta(
                        tab = tab,
                        elegida = selectedTab == tab,
                        onClick = { onTabSelected(tab) },
                        insignia = when (tab) {
                            MainTab.CHECKOUT -> pendingPaymentCount
                            MainTab.TRANSACTIONS -> pendingSalesCount
                            MainTab.NOTIFICATIONS -> notificacionesSinLeer
                            else -> 0
                        },
                        anchoDelNombre = anchos[i].takeUnless { angosta },
                        alto = alto,
                        modifier = if (angosta) Modifier.weight(1f) else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun BotonDelReloj(alto: Dp, onClick: () -> Unit) {
    Box(
        modifier = Modifier.size(ANCHO_DE_BOTON, alto).clip(CircleShape).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Outlined.Schedule,
            contentDescription = "Reloj checador",
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun BotonDeUsuario(iniciales: String?, alto: Dp, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(ANCHO_DE_BOTON, alto)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Cambiar usuario" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(32.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            if (iniciales != null) {
                // Del tamaño del círculo y no de la letra del sistema: con letra grande las iniciales se salían.
                val letra = with(LocalDensity.current) { 12.dp.toSp() }
                Text(
                    text = iniciales,
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = letra, lineHeight = letra),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimary,
                    maxLines = 1,
                    softWrap = false,
                )
            } else {
                Icon(
                    Icons.Outlined.Person,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** [anchoDelNombre] null = barra angosta: ícono arriba y nombre abajo. */
@Composable
private fun PestanaDeTableta(
    tab: MainTab,
    elegida: Boolean,
    onClick: () -> Unit,
    insignia: Int,
    anchoDelNombre: Dp?,
    alto: Dp,
    modifier: Modifier = Modifier,
) {
    val fondo by animateColorAsState(
        targetValue = if (elegida) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent,
        animationSpec = tween(durationMillis = 150),
        label = "tab_bg",
    )
    val tinta by animateColorAsState(
        targetValue = if (elegida) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(durationMillis = 150),
        label = "tab_content",
    )
    val peso = if (elegida) FontWeight.SemiBold else FontWeight.Medium
    val toque = remember { MutableInteractionSource() }
    val pastilla = Modifier
        .clip(RoundedCornerShape(50))
        .background(fondo)
        .indication(toque, LocalIndication.current)
    // Se toca toda la altura; sólo la pastilla se pinta.
    Box(
        modifier = modifier
            .heightIn(min = alto)
            .selectable(selected = elegida, interactionSource = toque, indication = null, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (anchoDelNombre != null) {
            Row(
                modifier = pastilla.heightIn(min = 40.dp).padding(horizontal = ORILLA_DE_PASTILLA),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconoDePestana(tab, elegida, tinta, insignia)
                Spacer(Modifier.width(ICONO_A_NOMBRE))
                Text(
                    text = tab.shortLabel,
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp),
                    fontWeight = peso,
                    color = tinta,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.width(anchoDelNombre),
                )
            }
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(pastilla.width(48.dp).height(28.dp), contentAlignment = Alignment.Center) {
                    IconoDePestana(tab, elegida, tinta, insignia)
                }
                androidx.compose.runtime.CompositionLocalProvider(
                    LocalTextStyle provides MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = peso, color = tinta),
                ) { EtiquetaDePestana(tab.shortLabel) }
            }
        }
    }
}

@Composable
private fun IconoDePestana(tab: MainTab, elegida: Boolean, tinta: Color, insignia: Int) {
    val icono = @Composable {
        Icon(
            imageVector = if (elegida) tab.selectedIcon else tab.unselectedIcon,
            contentDescription = tab.label,
            tint = tinta,
            modifier = Modifier.size(ICONO_DE_PESTANA),
        )
    }
    val texto = if (tab == MainTab.NOTIFICATIONS) com.avoqado.pos.notifications.data.textoDeSinLeer(insignia) else "$insignia"
    if (insignia > 0) BadgedBox(badge = { Badge { Text(texto) } }) { icono() } else icono()
}

/**
 * Un solo renglón en la barra de abajo: en pantalla angosta o con letra grande se achica lo justo,
 * en vez de partir «Inventari/o» o cortarlo con «…».
 */
@Composable
internal fun EtiquetaDePestana(texto: String) {
    // ponytail: sólo se achica; si la ventana de WINDOWS crece, se queda chica hasta reabrir la pantalla.
    var escala by remember(texto) { mutableFloatStateOf(1f) }
    val estilo = LocalTextStyle.current
    Text(
        text = texto,
        style = estilo.copy(fontSize = estilo.fontSize * escala),
        maxLines = 1,
        softWrap = false,
        onTextLayout = { if (it.didOverflowWidth && escala > 0.7f) escala -= 0.05f },
    )
}
