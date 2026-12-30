package com.avoqado.pos.reservations.presentation.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.avoqado.pos.designsystem.components.PlanGate
import com.avoqado.pos.designsystem.components.PrimaryButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivateReservationsScreen(
    onActivated: () -> Unit,
    onBack: () -> Unit,
    viewModel: ActivateReservationsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // Se detiene en cuanto se toca otra pestaña, antes de que acabe la animación que la quita de la pantalla.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.seFue = true }
    val pantalla = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(state.didSucceed) {
        if (state.didSucceed) onActivated()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Activar reservas") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Volver")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
    ) { padding ->
        // Plan gate (Pro), blur-preview: when this venue's plan doesn't
        // include reservations, the real activation UI renders blurred and
        // inert behind the upsell card (entitlement decision unchanged —
        // the scaffold's back button stays usable above the gate overlay).
        PlanGate(
            locked = !viewModel.hasReservationsFeature,
            featureName = "Reservas",
            requiredTierLabel = viewModel.requiredTierLabel,
            tier = viewModel.requiredTier,
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Filled.CalendarMonth,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(top = 32.dp)
                        .size(96.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "Permite a tu negocio recibir reservas, manejar clases y administrar tu calendario desde Avoqado. " +
                        "El Calendario saldrá en todas las cajas de esta sucursal.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    "Gratis hoy.",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.weight(1f))
                // El botón estándar toma sus colores del tema: con el negro fijo de antes, en modo oscuro quedaba negro
                // sobre negro y con el texto casi negro (WINDOWS, 5-nov, hz:0cf0dda9:D2).
                PrimaryButton(
                    text = if (state.isActivating) "Activando..." else "Activar reservas",
                    // Mientras se va, el botón sigue tomando toques: ése ya no activa (Codex código r4).
                    onClick = { if (pantalla.currentState.isAtLeast(Lifecycle.State.STARTED)) viewModel.activate() },
                    enabled = !state.isActivating,
                    fullWidth = true,
                )
            }
        }
    }
}
