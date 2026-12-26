package com.avoqado.pos.transactions.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.avoqado.pos.core.util.formatMoneyFromCents
import com.avoqado.pos.designsystem.components.AvoqadoBrandLoader
import com.avoqado.pos.designsystem.components.AvoqadoFullScreenModal
import com.avoqado.pos.designsystem.components.PrimaryButton
import com.avoqado.pos.designsystem.components.yaSePudoLeer
import com.avoqado.pos.designsystem.components.yaVolvieronLasVentanas
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.designsystem.theme.Success
import com.avoqado.pos.transactions.data.DesenlaceDeReembolso
import com.avoqado.pos.transactions.data.EnvioDeReembolso
import com.avoqado.pos.transactions.data.PendingRefund
import com.avoqado.pos.transactions.data.RefundPendingStore
import com.avoqado.pos.transactions.data.RefundRepository
import com.avoqado.pos.transactions.data.borrarALoMejor
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import com.avoqado.pos.transactions.presentation.exchange.exchangeStoreCreditNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Lo que dice [PantallaDelReembolso]. [sesion]: de quién es (`SecureStorage.generacion`); quien entra después no lo ve. */
sealed interface EstadoDelReembolso {
    val sesion: Long

    /** No es `data`: dos envíos del mismo importe no son el mismo, y el que termina sólo cambia el suyo. */
    class EnCamino(override val sesion: Long, val texto: String) : EstadoDelReembolso
    /** [sobra]: se hizo, y lo guardado en el aparato ya no hace falta en cuanto alguien lea esto. */
    data class Termino(
        override val sesion: Long, val titulo: String, val detalle: String?, val hecho: Boolean, val sobra: Sobra? = null,
    ) : EstadoDelReembolso

    class Sobra(val llave: String, val borrar: suspend () -> Unit)
}

/**
 * hz:801a9cf9:D2: el reembolso que se está mandando, o cómo quedó el que acaba de contestar. Es el dueño del envío: girar la tableta,
 * achicar la ventana o que se vaya quien lo pidió no lo cortan ni le quitan su resultado.
 */
object ReembolsoEnPantalla {
    val estado = MutableStateFlow<EstadoDelReembolso?>(null)
    // Sin hilo propio: nada de lo que corre aquí toca la pantalla.
    private val duenno = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Cubre la app mientras corre [enviar], y al terminar dice ahí mismo [comoQuedo]. */
    suspend fun <T> mientras(sesion: Long, texto: String, comoQuedo: (T) -> EstadoDelReembolso.Termino, enviar: suspend () -> T): T {
        val enCamino = EstadoDelReembolso.EnCamino(sesion, texto)
        estado.value = enCamino
        return duenno.async {
            var termino: EstadoDelReembolso.Termino? = null
            try { enviar().also { termino = comoQuedo(it) } } finally { estado.compareAndSet(enCamino, termino) }
        }.await()
    }

    /** El envío de cada llave que todavía no contesta, y con qué sesión salió. */
    private val vivos = ConcurrentHashMap<String, Pair<Long, Deferred<DesenlaceDeReembolso>>>()

    /**
     * Todo reembolso sale por aquí, de una venta o de una de tarjetas de regalo: se guarda en el aparato ANTES de tocar la red ([reenvio] = ya
     * estaba, es «Confirmar estado») y, si se hizo, lo guardado se queda hasta que alguien lo lea.
     *
     * 🔴 Nunca hay dos envíos vivos de la misma llave en el aparato: si entró otra persona con el primero en camino, su «Confirmar estado» espera
     * ESE y recibe su respuesta. Con dos, el «no» de uno borraba lo que el otro acababa de lograr, en cualquier orden (Codex r8 #5, r10 #1 a #3).
     */
    suspend fun reembolsar(repo: RefundRepository, store: RefundPendingStore, pending: PendingRefund, sesion: Long, reenvio: Boolean): DesenlaceDeReembolso =
        mientras(
            sesion,
            if (reenvio) TextosCambio.confirmandoReembolso(pending.importeCents) else TextosCambio.reembolsando(pending.importeCents),
            { desenlace ->
                val sobra = EstadoDelReembolso.Sobra(pending.idempotencyKey) { borrarALoMejor(store, pending) }
                comoQuedo(desenlace, pending, sesion, reenvio).copy(sobra = sobra.takeIf { desenlace is DesenlaceDeReembolso.Hecho })
            },
        ) {
            val (deQuien, envio) = vivos.computeIfAbsent(pending.idempotencyKey) { llave ->
                sesion to duenno.async(start = CoroutineStart.LAZY) {
                    try { EnvioDeReembolso(repo, store).enviar(pending, sesion, reenvio) } finally { vivos.remove(llave) }
                }
            }
            envio.await().let { if (deQuien == sesion) it else paraOtraPersona(it) }.also {
                // Lo escrito se olvida con el envío: la hoja que se abra después no debe traer lo que ya se reembolsó.
                if (it is DesenlaceDeReembolso.Hecho || it is DesenlaceDeReembolso.Pendiente) BorradorDelReembolso.olvidarDe(pending.paymentId)
            }
        }

    /** Cómo quedó es de todos; «no tienes permiso» o «tu sesión venció» le tocaba a quien lo mandó, no a quien esperó (Codex r11 #3). */
    private fun paraOtraPersona(desenlace: DesenlaceDeReembolso): DesenlaceDeReembolso = when {
        desenlace is DesenlaceDeReembolso.Rechazado && !desenlace.definitivo -> desenlace.copy(mensaje = TextosCambio.REEMBOLSO_DE_OTRA_PERSONA_NO_SE_HIZO)
        desenlace == DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_PIDE_GERENTE) -> DesenlaceDeReembolso.Pendiente(TextosCambio.REEMBOLSO_NO_CONFIRMADO)
        else -> desenlace
    }

    /** La llave del que ya se hizo y sólo falta que quien está toque «Listo»: para esa persona ya no está «sin confirmar». */
    fun sabido(sesion: Long): String? = (estado.value as? EstadoDelReembolso.Termino)?.takeIf { it.sesion == sesion }?.sobra?.llave

    /** «Listo» o «Entendido». Lo guardado se borra antes de quitar la pantalla: el siguiente reembolso ya no lo encuentra. */
    fun leido(termino: EstadoDelReembolso.Termino): Job = duenno.launch {
        termino.sobra?.borrar?.invoke()
        estado.compareAndSet(termino, null)
    }
}

/**
 * Todo desenlace lo dice esta pantalla: de la hoja, de «Confirmar estado» y de una venta de tarjetas de regalo. La hoja se queda abajo con lo
 * capturado cuando hay algo que corregir.
 */
fun comoQuedo(desenlace: DesenlaceDeReembolso, pending: PendingRefund, sesion: Long, reenvio: Boolean = false): EstadoDelReembolso.Termino {
    fun falta(titulo: String, detalle: String) = EstadoDelReembolso.Termino(sesion, titulo, detalle, hecho = false)
    return when (desenlace) {
        is DesenlaceDeReembolso.Hecho -> EstadoDelReembolso.Termino(
            sesion,
            when {
                pending.porFuera -> TextosCambio.REEMBOLSO_REGISTRADO
                reenvio -> TextosCambio.REEMBOLSO_CONFIRMADO
                else -> TextosCambio.REEMBOLSO_COMPLETADO
            },
            (listOfNotNull(pending.importeCents?.let(::formatMoneyFromCents), pending.conQue, pending.aviso) + avisosDelAbono(desenlace))
                .joinToString("\n").ifEmpty { null },
            hecho = true,
        )
        is DesenlaceDeReembolso.Pendiente -> falta(TextosCambio.REEMBOLSO_QUEDO_SIN_CONFIRMAR, desenlace.mensaje)
        is DesenlaceDeReembolso.Rechazado -> falta(TextosCambio.REEMBOLSO_NO_SE_HIZO, desenlace.mensaje)
        DesenlaceDeReembolso.YaSeSupo -> falta(TextosCambio.REEMBOLSO_YA_SE_SUPO, TextosCambio.REEMBOLSO_YA_SE_SUPO_DETALLE)
        DesenlaceDeReembolso.OtroPendiente -> falta(TextosCambio.REEMBOLSO_NO_SE_HIZO, TextosCambio.REEMBOLSO_SIN_CONFIRMAR)
        DesenlaceDeReembolso.GuardadoFallido -> falta(TextosCambio.REEMBOLSO_NO_SE_HIZO, TextosCambio.REEMBOLSO_GUARDADO_FALLIDO)
    }
}

/** A quién se le abonó, cuánto y su saldo nuevo. */
fun avisosDelAbono(hecho: DesenlaceDeReembolso.Hecho): List<String> = hecho.data.storeCredit?.let(::exchangeStoreCreditNotice).orEmpty()

/**
 * Como en Square, una sola pantalla lleva el reembolso de principio a fin: «Reembolsando…», sin salida, y ahí mismo cómo quedó, hasta que la
 * cajera toca «Listo». Quien se iba a otra venta a medio envío nunca se enteraba. Va UNA vez, en la raíz y antes del teclado del gerente,
 * que sale encima. Siempre termina: el envío tiene un tope (`RefundRepository.topeDelEnvioMs`). [sesion]: la de quien está ahora.
 */
@Composable
fun PantallaDelReembolso(sesion: Long) {
    val actual by ReembolsoEnPantalla.estado.collectAsState()
    if (!yaVolvieronLasVentanas()) return
    val estado = actual?.takeIf { it.sesion == sesion } ?: return
    // Medio segundo sin poder quitarlo: el toque impaciente de la espera (la X, Atrás o el botón) no lo contesta sin leer.
    val sePuedeQuitar = yaSePudoLeer(estado) && estado is EstadoDelReembolso.Termino
    val cerrar: () -> Unit = { if (estado is EstadoDelReembolso.Termino) ReembolsoEnPantalla.leido(estado) }
    AvoqadoFullScreenModal(title = "Reembolso", onDismiss = cerrar, enviando = !sePuedeQuitar) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(AvoqadoTheme.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.lg, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (estado) {
                is EstadoDelReembolso.EnCamino -> {
                    AvoqadoBrandLoader()
                    Text(estado.texto, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    Text(TextosCambio.NO_CIERRES_LA_APP, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                is EstadoDelReembolso.Termino -> {
                    Icon(if (estado.hecho) Icons.Filled.CheckCircle else Icons.Filled.Warning, contentDescription = null,
                        tint = if (estado.hecho) Success else MaterialTheme.colorScheme.error, modifier = Modifier.size(72.dp))
                    Text(estado.titulo, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    estado.detalle?.let { Text(it, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
                    PrimaryButton(text = if (estado.hecho) TextosCambio.LISTO else TextosCambio.ENTENDIDO, onClick = cerrar,
                        enabled = sePuedeQuitar, modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth())
                }
            }
        }
    }
}
