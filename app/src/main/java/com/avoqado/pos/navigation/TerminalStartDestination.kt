package com.avoqado.pos.navigation

import com.avoqado.pos.settings.domain.PosMode
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings

data class MainNavigationState(
    val startTab: MainTab,
    val contentKey: String,
)

internal data class MainGraphAccess(
    val canAccessPOS: Boolean,
    val canAccessInventory: Boolean,
    val canAccessTransactions: Boolean,
)

internal data class MainGraphSnapshot(
    val visibleTabs: List<MainTab>,
    val startTab: MainTab,
    val allowedTabs: Set<MainTab>,
)

/**
 * Captures the permissions used to show one main navigation.
 *
 * `visibleTabs` and RoleManager can briefly describe two different instants
 * while an invalid session is being cleared. Filtering and choosing the start
 * destination from this one snapshot keeps the app from starting on a tab the
 * user cannot see. Every route is always registered: [MainGraphSnapshot.allowedTabs]
 * only decides which tabs can be opened (hz:d4b40380:D1).
 */
internal fun resolveMainGraphSnapshot(
    visibleTabs: List<MainTab>,
    initialTab: MainTab,
    access: MainGraphAccess,
): MainGraphSnapshot {
    val allowedTabs = buildSet {
        if (access.canAccessPOS) {
            add(MainTab.CHECKOUT)
            add(MainTab.TABLES)
        }
        if (access.canAccessInventory) add(MainTab.INVENTORY)
        if (access.canAccessTransactions) add(MainTab.TRANSACTIONS)
        add(MainTab.NOTIFICATIONS)
        add(MainTab.MORE)
        add(MainTab.CALENDAR)
    }
    val permittedVisibleTabs = visibleTabs.filter { it in allowedTabs }
        .ifEmpty { listOf(MainTab.NOTIFICATIONS, MainTab.MORE) }
    val startTab = initialTab.takeIf { it in permittedVisibleTabs }
        ?: permittedVisibleTabs.first()
    return MainGraphSnapshot(
        visibleTabs = permittedVisibleTabs,
        startTab = startTab,
        allowedTabs = allowedTabs,
    )
}

/**
 * Las pestañas que abre un aviso: las permitidas, y «Calendario» sólo si está en la barra. Si el dueño lo quitó (o el plan ya no lo trae),
 * el aviso sólo queda leído, como uno sin destino (hz:d3f49dab:D1, Codex código r2 #3).
 */
internal fun MainGraphSnapshot.abreDesdeUnAviso(tab: MainTab): Boolean =
    tab in allowedTabs && (tab != MainTab.CALENDAR || tab in visibleTabs)

/**
 * Chooses the first surface for the current physical terminal.
 *
 * STANDARD_POS preserves the venue mode's existing first tab. An
 * AREA_OPERATIONS terminal opens the surface where its assigned job starts:
 * issue/checkout use Cobrar; a delivery-only station uses Más, which currently
 * hosts Entregas por área.
 */
internal fun resolveTerminalStartTab(
    visibleTabs: List<MainTab>,
    terminal: TerminalNavigationSettings,
): MainTab {
    val fallback = visibleTabs.firstOrNull() ?: MainTab.NOTIFICATIONS
    if (terminal.defaultWorkspace != TerminalNavigationSettings.AREA_OPERATIONS) {
        return fallback
    }

    return when {
        (terminal.canIssueAreaTickets || terminal.canCheckoutAreaTickets) &&
            MainTab.CHECKOUT in visibleTabs -> MainTab.CHECKOUT
        terminal.canDeliverAreaTickets && MainTab.MORE in visibleTabs -> MainTab.MORE
        else -> fallback
    }
}

internal fun mainContentKey(
    venueId: String?,
    posMode: PosMode,
    terminal: TerminalNavigationSettings,
    contextVersion: Int,
): String = buildString {
    append(venueId.orEmpty())
    append(':')
    append(posMode.key)
    append(':')
    append(terminal.terminalId.orEmpty())
    append(':')
    append(terminal.defaultWorkspace)
    append(':')
    append(if (terminal.canIssueAreaTickets) '1' else '0')
    append(if (terminal.canCheckoutAreaTickets) '1' else '0')
    append(if (terminal.canDeliverAreaTickets) '1' else '0')
    append(':')
    append(contextVersion)
}
