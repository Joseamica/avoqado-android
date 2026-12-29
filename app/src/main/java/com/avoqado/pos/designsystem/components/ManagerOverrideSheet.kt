package com.avoqado.pos.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.avoqado.pos.core.data.network.ManagerOverrideCoordinator
import com.avoqado.pos.core.data.network.OverrideResult
import com.avoqado.pos.core.domain.PermissionLabels
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DelDedo
import com.avoqado.pos.dactilar.EscuchaDelDedo
import com.avoqado.pos.dactilar.TecladoConHuella
import com.avoqado.pos.dactilar.alTeclado
import com.avoqado.pos.dactilar.rememberDelDedo
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import kotlinx.coroutines.launch

/** Cuadros que espera [yaVolvieronLasVentanas]: cada ventana dentro de otra tarda uno en volver a abrirse. */
private const val CUADROS_PARA_LAS_DEMAS = 10

/** false mientras se rehace la pantalla: lo que va en la raíz y encima de todo espera a que las demás ventanas ya estén. */
@Composable
internal fun yaVolvieronLasVentanas(): Boolean {
    var yaVolvieron by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // ponytail: cuadros fijos; una ventana que lea algo antes de volver a abrirse quedaría encima, como antes.
        repeat(CUADROS_PARA_LAS_DEMAS) { withFrameNanos { } }
        yaVolvieron = true
    }
    return yaVolvieron
}

/**
 * El teclado del gerente de TODA la app: va UNA vez, en la raíz, para cualquier acción bloqueada.
 *
 * 🔴 Al girar la tableta, Android vuelve a abrir las ventanas en el orden en que se componen y la raíz va primero: el teclado quedaba DETRÁS
 * del formulario y no había dónde teclear el código hasta cerrarlo (hz:1c2e2347:D7, 22-dic). Por eso, al rehacerse la pantalla, espera a que
 * las demás ya estén; con la pantalla hecha sale en el acto, como siempre.
 */
@Composable
fun TecladoDelGerente(coordinator: ManagerOverrideCoordinator, venueId: () -> String?) {
    val actual by coordinator.prompt.collectAsState()
    if (!yaVolvieronLasVentanas()) return
    actual?.let { prompt ->
        ManagerOverrideSheet(
            prompt = prompt,
            // hz:45c542ef:D1: el dedo del encargado, en la sucursal activa.
            venueId = venueId(),
            // El venue se lee AL ENVIAR, no al componer: si alguien cambió de
            // sucursal, el código tiene que validarse contra la sucursal activa.
            // Con el id del teclado (D24, Codex r1 #2): si éste ya se cerró y otra acción de la fila instaló el suyo, el
            // PIN tecleado aquí no la autoriza.
            onSubmit = { pin, dedo -> coordinator.submitPin(venueId().orEmpty(), pin, prompt.id, dedo) },
            // Con el id: una cancelación que llega tarde (el teclado ya se cerró
            // solo al autorizar o al vencer) no tumba la espera de la siguiente
            // acción de la fila.
            onDismiss = { coordinator.cancel(prompt.id) },
        )
    }
}

/**
 * "Se necesita autorización": el teclado donde un gerente teclea SU PIN
 * para dejar pasar UNA acción.
 *
 * 🔴 Espejo EXACTO de `ManagerOverrideSheet.swift`. Mismos textos en español.
 *
 * Cerrar = cancelar: la acción falla como fallaba antes. Nunca se pinta como
 * éxito ni se encola.
 *
 * El error del código va INLINE, aquí dentro: un flujo que va bien —alguien
 * tecleó mal y va a volver a teclear— no puede terminar en una pantalla de
 * error.
 */
@Composable
fun ManagerOverrideSheet(
    prompt: ManagerOverrideCoordinator.Prompt,
    onSubmit: suspend (String) -> OverrideResult,
    onDismiss: () -> Unit,
    /**
     * C4 (22-oct): el título. El de siempre por omisión; la declaración «no se cobró» del mesero pasa
     * `CancelacionDeCobro.PIN_DE_GERENTE_TITULO`. El teclado, los textos de error y el cuerpo no cambian.
     */
    title: String = "Se necesita autorización",
    /** El texto bajo el título. Por omisión, «Para <acción>…»; el retiro pasa el suyo («Retiro de $X · concepto…»). */
    description: String = "${prompt.contexto ?: "Para ${prompt.actionLabel}"}. ${aQuienPedirElPin(prompt.permission)}",
) = ManagerOverrideSheet(prompt, venueId = null, onSubmit = { pin, _ -> onSubmit(pin) }, onDismiss, title, description)

/**
 * El mismo teclado, que además escucha el dedo del encargado en [venueId] (hz:45c542ef:D1): si la caja ya tiene su PIN, se manda
 * solo; si es su «Primera vez», teclea su PIN y [onSubmit] lo recibe junto con ese dedo. `null` = sólo PIN, como el de arriba.
 */
@Composable
fun ManagerOverrideSheet(
    prompt: ManagerOverrideCoordinator.Prompt,
    venueId: String?,
    onSubmit: suspend (pin: String, dedo: DelDedo?) -> OverrideResult,
    onDismiss: () -> Unit,
    title: String = "Se necesita autorización",
    description: String = "${prompt.contexto ?: "Para ${prompt.actionLabel}"}. ${aQuienPedirElPin(prompt.permission)}",
) {
    val dactilar = rememberDelDedo(venueId)
    ManagerOverrideSheet(prompt, venueId, dactilar?.first, dactilar?.second, onSubmit, onDismiss, title, description)
}

/**
 * De fábrica las traen el administrador y el dueño, no el gerente (`DEFAULT_PERMISSIONS` del SERVIDOR, 22-dic); y la del cajón, que
 * también la trae el cajero (hz:e255fb63:D1): puede autorizar él.
 */
private val SIN_EL_GERENTE = setOf("tpv-terminal:settings", "giftCards:enable", "cash-drawer:open-no-sale")

/** A quién pedirle el PIN: decir «un gerente» donde de fábrica no puede manda con alguien a quien el teclado va a rechazar. */
internal fun aQuienPedirElPin(permission: String): String =
    if (permission in SIN_EL_GERENTE) "Pide su PIN a alguien con permiso." else "Pide a un gerente su PIN."

/**
 * Lo que dice el teclado tras un intento; `null` si autorizó. Con [OverrideResult.Insufficient] nombra la acción del [permission]
 * (hz:a3cf9914:D28), nunca la etiqueta del teclado: en el retiro esa etiqueta es «Retiro de $… · concepto».
 */
internal fun textoDelRechazo(result: OverrideResult, permission: String): String? = when (result) {
    is OverrideResult.Granted -> null
    OverrideResult.WrongPin -> "PIN incorrecto"
    OverrideResult.Insufficient -> "Ese PIN no autoriza «${PermissionLabels.of(permission)}»"
    OverrideResult.TooManyAttempts -> "Demasiados intentos. Espera 15 minutos."
    is OverrideResult.Failed -> result.message
}

/** El mismo, con el lector y [DedoAPin] dados (las pruebas de escritorio los arman sin la app). */
@Composable
internal fun ManagerOverrideSheet(
    prompt: ManagerOverrideCoordinator.Prompt,
    venueId: String?,
    escucha: EscuchaDelDedo?,
    dedoAPin: DedoAPin?,
    onSubmit: suspend (pin: String, dedo: DelDedo?) -> OverrideResult,
    onDismiss: () -> Unit,
    title: String,
    description: String,
) {
    // 🔴 Keyed por el teclado, no por el slot de composición.
    //
    // Sin la key, el estado sobrevivía al cambio de prompt: dos acciones en fila
    // y el `StateFlow` conflatando el null intermedio hacían que el teclado de
    // la SEGUNDA apareciera con el PIN que el encargado había tecleado en la
    // primera, con "Autorizar" ya habilitado. Limpiarlo sólo en `Granted` no
    // bastaba —el teclado también se cierra al vencer y al cancelarse, y por
    // esos dos caminos el PIN seguía ahí—, así que la limpieza vive en la key.
    var pin by remember(prompt.id) { mutableStateOf("") }
    var error by remember(prompt.id) { mutableStateOf<String?>(null) }
    var isLoading by remember(prompt.id) { mutableStateOf(false) }
    // La «Primera vez» de quien puso el dedo: viaja con lo que teclee después, en ESTE teclado.
    var primeraVez by remember(prompt.id) { mutableStateOf<DelDedo.PrimeraVez?>(null) }
    val scope = rememberCoroutineScope()
    // 🔴 Se marca ANTES del `launch`: dos toques en el mismo cuadro (antes de que el botón se pinte deshabilitado), o un toque y
    // un dedo, pedían dos autorizaciones.
    val enviarPin: (String, DelDedo?) -> Unit = enviarPin@{ confirmado, dedo ->
        if (isLoading) return@enviarPin
        isLoading = true
        scope.launch {
            error = null
            val result = onSubmit(confirmado, dedo)
            isLoading = false
            // El código se borra en TODO desenlace, también al autorizar: el coordinator cierra el diálogo, pero si otra acción
            // venía en la fila, su teclado reusa este mismo slot de composición y el `remember` conservaba el PIN del encargado
            // ya tecleado, con "Autorizar" habilitado — el mesero podía aprobar solo una segunda acción que el encargado nunca vio.
            pin = ""
            error = textoDelRechazo(result, prompt.permission)
        }
    }
    // hz:6ee38407:D3: lo mismo para el botón «Autorizar» y para Enter. Se manda el PIN que se confirmó (Codex r4 #2).
    val autorizar: () -> Unit = autorizar@{
        if (pin.length !in 4..10) return@autorizar
        enviarPin(pin, primeraVez)
    }

    AvoqadoDialog(
        title = title,
        description = description,
        onDismiss = onDismiss,
        // Tocar fuera NO cancela: hay una acción esperando del otro lado y el
        // encargado suele estar tecleando sobre una tablet compartida.
        dismissOnClickOutside = false,
        actionButton = {
            PrimaryButton(
                text = "Autorizar",
                onClick = autorizar,
                enabled = pin.length in 4..10 && !isLoading,
                isLoading = isLoading,
                fullWidth = true,
            )
        },
    ) {
        // na7673f8 (como D68 #1 en «Cambiar usuario», PR #266): el aviso iba ABAJO del teclado y, en la N86, el diálogo (tope
        // del 85 % de la pantalla) lo cortaba: el PIN se borraba sin decir nada. Ahora va en el renglón de los puntos, que tras
        // el intento queda vacío, el contenido se desplaza si no cabe, y al fallar se sube para que el aviso se vea.
        val desplazamiento = rememberScrollState()
        LaunchedEffect(error) { if (error != null) desplazamiento.animateScrollTo(0) }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(desplazamiento),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.md),
        ) {
            // hz:45c542ef:D1 (Codex windows r1 #1): la escucha del dedo es de ESTE teclado. Sin la key seguía viva al cambiar de acción y
            // una toma que empezó con la acción A se mandaba con el botón de la B (A venció y B de la fila tomó el mismo diálogo).
            key(prompt.id) {
                TecladoConHuella(
                    escucha = escucha,
                    dedoAPin = dedoAPin,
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
                    onConfirmar = autorizar,
                    aviso = error,
                    ocupado = { isLoading },
                )
            }
        }
    }
}
