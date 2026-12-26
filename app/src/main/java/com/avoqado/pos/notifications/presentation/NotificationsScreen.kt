package com.avoqado.pos.notifications.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.navigation.MainTab
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.announcements.presentation.AnnouncementDialog
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.notifications.data.model.AppNotification
import com.avoqado.pos.notifications.data.model.NotificationCategory
import com.avoqado.pos.notifications.data.model.NotificationTab
import com.avoqado.pos.notifications.data.model.NotificationType
import kotlinx.coroutines.launch

@Composable
fun NotificationsScreen(
    viewModel: NotificationsViewModel = hiltViewModel(),
    /**
     * A dónde llevar al tocar una notificación con acción.
     *
     * El aviso trae su destino en `actionUrl` ("/inventory/raw-materials?…",
     * "/orders/ORD-…") y la app lo ignoraba: tocar "Gestionar Inventario" sólo
     * marcaba el aviso como leído. Una llamada a la acción que no lleva a
     * ninguna parte enseña a no tocarla, y entonces el aviso deja de servir.
     */
    onOpenTab: (MainTab) -> Unit = {},
    /** «Ver reserva» (`reservations/<id>`): el detalle de ESA reserva, donde está «Marcar resuelto». */
    onOpenReservation: (String) -> Unit = {},
) {
    // «Ver reserva» de otra sucursal sale como aviso pasajero en el Snackbar de la pantalla, no en un Toast (en la Sunmi
    // con pantalla de cliente no se ve). Uno a la vez: tocar dos avisos seguidos no los encola.
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize()) {
        NotificationsContent(viewModel, onOpenTab, onOpenReservation) { texto ->
            scope.launch {
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(texto)
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun NotificationsContent(
    viewModel: NotificationsViewModel,
    onOpenTab: (MainTab) -> Unit,
    onOpenReservation: (String) -> Unit,
    onAvisoPasajero: (String) -> Unit,
) {
    val notifications by viewModel.notifications.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    var selectedTabIndex by remember { mutableIntStateOf(0) }
    // El anuncio de plataforma abierto. Se reconoce por `entityType`, no por una ruta:
    // el aviso llega sin destino propio y su detalle vive DENTRO de la app.
    var anuncioAbierto by remember { mutableStateOf<String?>(null) }

    // Al llegar y otra vez al entrar alguien: entrar vacía la lista, y con tu PROPIO PIN desde la barra esta pantalla no se rehace.
    val sesion by viewModel.generacionDeSesion.collectAsState()
    LaunchedEffect(sesion) { viewModel.refresh() }

    val filteredNotifications = when (NotificationTab.entries[selectedTabIndex]) {
        NotificationTab.ALL -> notifications
        NotificationTab.ACCOUNT -> notifications.filter {
            it.notificationType.category == NotificationCategory.ACCOUNT
        }
        NotificationTab.UPDATES -> notifications.filter {
            it.notificationType.category == NotificationCategory.UPDATES
        }
    }

    // Sólo la que está en el filtro que se ve: en «Cuenta» una reserva no aparece, y su franja sale al salir de aquí (hz:9a208117:D1).
    val avisoDeMesa by viewModel.avisoDeMesa.collectAsState()
    LaunchedEffect(avisoDeMesa?.id, filteredNotifications) {
        avisoDeMesa?.id?.let { id -> if (filteredNotifications.any { it.id == id }) viewModel.yaLaVe(id) }
    }

    val unreadCount = notifications.count { !it.isRead }

    anuncioAbierto?.let { id ->
        AnnouncementDialog(announcementId = id, onCerrar = { anuncioAbierto = null })
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Header with "Marcar todo como leido" button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = AvoqadoTheme.spacing.lg,
                    vertical = AvoqadoTheme.spacing.md,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Notificaciones",
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.weight(1f),
            )
            if (unreadCount > 0) {
                TextButton(onClick = { viewModel.markAllAsRead() }) {
                    Text("Marcar todo como leido")
                }
            }
        }

        // Tab selector (matching iOS: pill style)
        Row(
            modifier = Modifier
                .padding(horizontal = AvoqadoTheme.spacing.lg)
                .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.md))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(3.dp),
        ) {
            NotificationTab.entries.forEachIndexed { index, tab ->
                val isSelected = selectedTabIndex == index
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(AvoqadoTheme.cornerRadius.sm))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.surface
                            else Color.Transparent,
                        )
                        .clickable { selectedTabIndex = index }
                        .padding(vertical = AvoqadoTheme.spacing.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isSelected) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.sm))

        when {
            isLoading && notifications.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        AvoqadoBrandLoader(size = 72.dp)
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                        Text(
                            text = "Cargando notificaciones...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            filteredNotifications.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Filled.Notifications,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        )
                        Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.md))
                        Text(
                            text = "No hay notificaciones",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "Vuelve pronto para nuevas actualizaciones",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(
                        horizontal = AvoqadoTheme.spacing.lg,
                        vertical = AvoqadoTheme.spacing.sm,
                    ),
                ) {
                    items(filteredNotifications, key = { it.id }) { notification ->
                        NotificationRow(
                            notification = notification,
                            onClick = {
                                if (!notification.isRead) {
                                    viewModel.markAsRead(notification.id)
                                }
                                if (notification.entityType == "PlatformAnnouncement" &&
                                    notification.entityId != null
                                ) {
                                    anuncioAbierto = notification.entityId
                                } else {
                                    when (val destino = viewModel.destinoDe(notification)) {
                                        is DestinoDelAviso.Pestana -> onOpenTab(destino.tab)
                                        is DestinoDelAviso.Reserva -> onOpenReservation(destino.id)
                                        is DestinoDelAviso.OtraSucursal -> onAvisoPasajero(destino.mensaje)
                                        null -> Unit
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

// MARK: - Notification Row (matching iOS: icon circle + title + body + time + unread dot)

@Composable
private fun NotificationRow(
    notification: AppNotification,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = AvoqadoTheme.spacing.md),
        verticalAlignment = Alignment.Top,
    ) {
        // Type icon circle (matching iOS: blue when unread, gray when read)
        val iconTint = if (!notification.isRead) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
        val iconBg = if (!notification.isRead) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        }

        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(iconBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = notification.notificationType.toIcon(),
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = notification.title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (!notification.isRead) FontWeight.SemiBold else FontWeight.Normal,
            )
            Text(
                text = notification.body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
            // Action label (matching iOS: blue tappable text)
            notification.actionLabel?.let { label ->
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        Spacer(modifier = Modifier.width(AvoqadoTheme.spacing.sm))

        // Time + unread dot
        Column(horizontalAlignment = Alignment.End) {
            notification.timeAgo?.let { time ->
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Unread dot (matching iOS: small blue circle)
            if (!notification.isRead) {
                Spacer(modifier = Modifier.height(AvoqadoTheme.spacing.xxs))
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                )
            }
        }
    }
}

// MARK: - Icon mapping

private fun NotificationType.toIcon(): ImageVector = when (this) {
    NotificationType.ORDER -> Icons.AutoMirrored.Filled.ReceiptLong
    NotificationType.PAYMENT -> Icons.Filled.CreditCard
    NotificationType.REFUND -> Icons.Filled.CurrencyExchange
    NotificationType.REVIEW -> Icons.Filled.Star
    NotificationType.STAFF -> Icons.Filled.Group
    NotificationType.CONNECTION -> Icons.Filled.WifiOff
    NotificationType.ALERT -> Icons.Filled.Warning
    NotificationType.SYSTEM -> Icons.Filled.Settings
    NotificationType.PROMOTION -> Icons.Filled.Campaign
    NotificationType.TIME_CLOCK -> Icons.Filled.Schedule
    NotificationType.GENERAL -> Icons.Filled.Notifications
}

/** A dónde lleva un aviso: una pestaña, el detalle de UNA reserva, o (si la reserva es de otra sucursal) sólo un aviso. */
internal sealed interface DestinoDelAviso {
    data class Pestana(val tab: MainTab) : DestinoDelAviso
    data class Reserva(val id: String) : DestinoDelAviso
    data class OtraSucursal(val mensaje: String) : DestinoDelAviso
}

/**
 * El destino del aviso, sabiendo de qué sucursal es. La campanita junta los de TODAS las sucursales del usuario, pero el
 * detalle de la reserva es de la ACTIVA («Sí llegó», check-in, cancelar y reprogramar van contra ella): una reserva de otra
 * no se abre (daría 404) y se dice a cuál cambiarse, con el nombre del selector de sucursal si lo hay. Sin sucursal en el
 * aviso, o con la activa, abre como siempre; las demás rutas no cambian. Mismo texto en iOS.
 */
internal fun decidirDestino(aviso: AppNotification, sucursalActiva: String?, sucursales: List<StoredVenue>): DestinoDelAviso? {
    val destino = destinoDe(aviso.actionUrl)
    val suya = aviso.venueId?.takeIf { it.isNotBlank() }
    if (destino !is DestinoDelAviso.Reserva || suya == null || suya == sucursalActiva) return destino
    val nombre = sucursales.firstOrNull { it.id == suya }?.name?.trim()?.takeIf { it.isNotEmpty() } ?: "esa sucursal"
    return DestinoDelAviso.OtraSucursal("Este aviso es de otra sucursal: cámbiate a $nombre para abrir la reserva.")
}

/** Las subrutas fijas de `reservations/` en el DASHBOARD (`venueRoutes.tsx`): todo lo demás ahí es `:reservationId`. */
private val SUBRUTAS_DE_RESERVAS = setOf("calendar", "waitlist", "passes", "settings", "online-booking", "branding")

/**
 * Traduce el `actionUrl` del aviso a un destino de la app.
 *
 * Las rutas vienen en formato del dashboard web ("/inventory/raw-materials?…"),
 * así que se mapea por el PRIMER segmento: es lo único estable entre las dos
 * superficies. Un destino desconocido devuelve null y la fila sólo se marca
 * como leída, en vez de llevar a un sitio equivocado.
 *
 * Las de reservas llegan también SIN «/» («reservations/<id>», como el SERVIDOR las arma para el DASHBOARD): con id abren
 * el detalle de esa reserva; sin id, o con una subruta del DASHBOARD, la pestaña Calendario. Las demás, sólo con «/».
 */
internal fun destinoDe(actionUrl: String?): DestinoDelAviso? {
    val url = actionUrl?.trim() ?: return null
    val segmentos = url.removePrefix("/").substringBefore('?').split('/')
    if (!url.startsWith("/") && segmentos.first() != "reservations") return null
    return when (segmentos.first()) {
        "inventory" -> DestinoDelAviso.Pestana(MainTab.INVENTORY)
        "orders", "payments", "transactions" -> DestinoDelAviso.Pestana(MainTab.TRANSACTIONS)
        "tables" -> DestinoDelAviso.Pestana(MainTab.TABLES)
        "reservations" -> segmentos.getOrNull(1)?.takeIf { it.isNotBlank() && it !in SUBRUTAS_DE_RESERVAS }
            ?.let { DestinoDelAviso.Reserva(it) } ?: DestinoDelAviso.Pestana(MainTab.CALENDAR)
        "calendar" -> DestinoDelAviso.Pestana(MainTab.CALENDAR)
        else -> null
    }
}
