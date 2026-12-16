package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.avoqado.pos.auth.data.SwitchUserResult
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.TecladoConHuella
import com.avoqado.pos.dactilar.alTeclado
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import kotlinx.coroutines.launch

/**
 * «Cambiar usuario»: la persona que toma el aparato teclea SU PIN y la sesión pasa a ser suya —
 * su rol, sus permisos, lo que ve.
 *
 * Lo pidió el founder así (2026-08-29): *«en lugar de que tenga que cerrar sesión, poner su mail y
 * contraseña nuevamente… que salga el pinpad»*, y **«es como un logout login pero con pin»**.
 *
 * 🔴 NO confundir con el selector «Vendiendo: X» de la pantalla de cobro: ése atribuye la venta y
 * sigue siendo libre y sin PIN, porque cambiar de vendedor rápido no puede tener fricción. Esto
 * otro es tomar posesión del aparato.
 *
 * Espejo de `SwitchUserSheet.swift`. Mismos textos en español, y misma estructura que
 * `ManagerOverrideSheet`: el error va INLINE —alguien tecleó mal y va a volver a teclear, eso no
 * es una pantalla de error— y el PIN se borra en cada desenlace.
 *
 * hz:45c542ef:D1: con lector de huellas en [venueId], el teclado también escucha el dedo. Si la caja ya tiene el PIN de esa persona,
 * se manda solo; si es su «Primera vez», teclea su PIN y [onSubmit] lo recibe junto con ese dedo.
 */
@Composable
fun SwitchUserSheet(
    venueId: String?,
    onSubmit: suspend (pin: String, dedo: DelDedo?) -> SwitchUserResult,
    onSuccess: (SwitchUserResult.Success) -> Unit,
    onDismiss: () -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    // La «Primera vez» de quien puso el dedo: viaja con lo que teclee después (pase lo que pase, se queda hasta otro dedo).
    var primeraVez by remember { mutableStateOf<DelDedo.PrimeraVez?>(null) }
    val scope = rememberCoroutineScope()
    // Se marca ANTES del `launch` (hz:6ee38407:D3, como «Autorizar»): dos Enter seguidos, o un Enter y un dedo, no mandan dos veces.
    val enviarPin: (String, DelDedo?) -> Unit = enviarPin@{ confirmado, dedo ->
        if (isLoading) return@enviarPin
        isLoading = true
        scope.launch {
            error = null
            val result = onSubmit(confirmado, dedo)
            isLoading = false
            // El PIN se borra pase lo que pase: si el diálogo se reusa, el siguiente
            // no puede encontrarse el código de la persona anterior ya escrito.
            pin = ""
            when (result) {
                is SwitchUserResult.Success -> onSuccess(result)
                is SwitchUserResult.Error -> error = result.message
            }
        }
    }
    // hz:6ee38407:D3: lo mismo para el botón y para Enter. Se manda el PIN que se confirmó (Codex r4 #2).
    val cambiar: () -> Unit = cambiar@{
        if (pin.length !in 4..10) return@cambiar
        enviarPin(pin, primeraVez)
    }

    AvoqadoDialog(
        title = "Cambiar usuario",
        description = "Teclea tu PIN para tomar el aparato con tus permisos.",
        // hz:83064746:D3: con el PIN ya en camino no se cierra (a lo más ~20 s: la merma y PLAZO_DEL_PIN_MS): cerrarla cortaba el cambio a la mitad y quien
        // entraba se quedaba con la pantalla y la venta de la persona anterior.
        onDismiss = { if (!isLoading) onDismiss() },
        // Tocar fuera NO cancela: se teclea sobre una tablet compartida y en el mostrador es fácil
        // rozar la pantalla con la mano que sostiene el aparato.
        dismissOnClickOutside = false,
        actionButton = {
            PrimaryButton(
                text = "Cambiar",
                onClick = cambiar,
                enabled = pin.length in 4..10 && !isLoading,
                isLoading = isLoading,
                fullWidth = true,
            )
        },
    ) {
        // D68 #1 (prueba final del 13-nov): el error iba ABAJO del teclado y, en la N86, el diálogo (tope del 85 % de la pantalla)
        // lo cortaba: el PIN se borraba sin decir nada. Ahora va en el renglón de los puntos, que tras el intento queda vacío
        // (no cambia el alto), y si algo no cabe se desplaza en vez de perderse.
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            TecladoConHuella(
                venueId = venueId,
                alDedo = { dedo ->
                    dedo.alTeclado(isLoading, enviarPin) {
                        primeraVez = it
                        error = null
                    }
                },
                pin = pin,
                leerPin = { pin },
                // hz:6ee38407:D3: mientras se manda el PIN, no cambia (teclado ni dedo).
                onPinChange = {
                    if (!isLoading) {
                        pin = it
                        error = null
                    }
                },
                maxLength = 10,
                minLength = 4,
                compact = true,
                onConfirmar = cambiar,
                aviso = error,
                ocupado = { isLoading },   // otro dedo mientras entra quien puso el suyo no cambia el «Hola» (hz:45c542ef:D1)
            )
        }
    }
}
