package com.avoqado.pos.giftcards.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import com.avoqado.pos.core.util.formatMoney
import com.avoqado.pos.designsystem.components.*
import com.avoqado.pos.designsystem.theme.AvoqadoTheme
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.transactions.data.avisoDelPendiente
import com.avoqado.pos.transactions.data.model.Transaction
import com.avoqado.pos.transactions.presentation.EstadoDelReembolso
import com.avoqado.pos.transactions.presentation.IssueRefundSheet
import com.avoqado.pos.transactions.presentation.ReembolsoEnPantalla
import com.avoqado.pos.transactions.presentation.exchange.TextosCambio
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun CuentaDeTarjetasScreen(orderId: String, onSalir: () -> Unit) {
    ResultadoDeVentaScreen(llave=null,orderId=orderId,onSalir=onSalir)
}

@Composable
internal fun GestionDeCuentaDeTarjetas(orderId: String, onActualizada: () -> Unit,
    viewModel: CuentaDeTarjetasViewModel = hiltViewModel(key="cuenta-tarjetas-$orderId"),
) {
    val cuenta by viewModel.cuenta.collectAsState()
    val pagos by viewModel.pagosPorDevolver.collectAsState()
    val sinConfirmar by viewModel.sinConfirmar.collectAsState()
    val aviso by viewModel.aviso.collectAsState()
    val avisoDeVentana by viewModel.avisoDeVentana.collectAsState()
    val ocupado by viewModel.ocupado.collectAsState()
    val conectado by viewModel.conectado.collectAsState()
    val servidor by viewModel.servidor.collectAsState()
    val exito by viewModel.exito.collectAsState()
    // Permisos 4e-3 (hz:1c2e2347:D7): se lee aquí para que los botones de abajo cambien al prender o apagar «PIN de gerente».
    val pinActivo=viewModel.ajustes.managerPinOverrideEnabled.collectAsState().value
    val scope=rememberCoroutineScope()
    val montada=remember(orderId) { AtomicBoolean(true) }
    var dialogo by remember(orderId) { mutableStateOf<Boolean?>(null) }
    var comprobado by remember(orderId) { mutableStateOf(false) }
    var devolucion by remember(orderId) { mutableStateOf<Transaction?>(null) }
    fun vigente()=montada.get() && viewModel.vigente()
    DisposableEffect(viewModel,orderId) { onDispose {montada.set(false);viewModel.cerrar()} }
    fun releer(siguiente: Boolean) {
        devolucion=null
        scope.launch {
            // La hoja del siguiente cobro se abriría encima de cómo quedó éste.
            if (siguiente) ReembolsoEnPantalla.estado.first { it == null }
            viewModel.refrescar().join()
            if (!vigente()) return@launch
            onActualizada()
            if (siguiente) devolucion=viewModel.pagosPorDevolver.value.firstOrNull()
        }
    }
    LaunchedEffect(viewModel,orderId) {
        // Si la tableta giró con un reembolso en camino, lo que se lea ahora puede ser de antes de que se hiciera; y si contestó mientras
        // giraba, nadie le avisó a la venta de abajo (hz:801a9cf9:D2).
        val girandoConUnReembolso=ReembolsoEnPantalla.estado.value!=null
        viewModel.abrir(orderId).join()
        if (girandoConUnReembolso) {
            ReembolsoEnPantalla.estado.first { it !is EstadoDelReembolso.EnCamino }
            releer(false)
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        cuenta?.let {
            Text("Venta #${it.orderNumber}",style=MaterialTheme.typography.titleLarge)
            Text(formatMoney(it.total),style=MaterialTheme.typography.headlineSmall)
            it.cancel.message?.let { mensaje -> Text(mensaje) }
        }
        if (!conectado || !servidor) Text(TextosDeTarjetas.SIN_RED)
        else if (aviso != cuenta?.cancel?.message) aviso?.let { Text(it) }
        if (ocupado) AvoqadoBrandLoader()
        sinConfirmar?.let { guardado ->
            Text(avisoDelPendiente(guardado),color=MaterialTheme.colorScheme.error)
            TextButton(enabled=!ocupado && conectado && servidor,onClick={
                scope.launch { viewModel.confirmarReembolso()?.join() ?: return@launch;if (vigente()) onActualizada() }
            }) { Text(TextosCambio.CONFIRMAR_ESTADO) }
        }
        if (viewModel.muestraCancelar) TextButton(enabled=!ocupado && conectado && servidor,onClick={
            viewModel.abrirDialogo();dialogo=false;comprobado=false
        }) { Text(TextosDeTarjetas.CANCELAR_VENTA) }
        if (viewModel.muestraLiberar || pagos.isNotEmpty()) {
            pagos.forEach { pago ->
                TextButton(enabled=!ocupado && conectado && servidor && viewModel.roles.canIssueRefund,onClick={
                    // Otra caja pudo devolverlo con esta pantalla abierta: la hoja sólo se abre con lo recién leído (hz:801a9cf9:D2, Codex r15).
                    scope.launch {
                        viewModel.refrescar().join()
                        if (!vigente()) return@launch
                        devolucion=viewModel.pagosPorDevolver.value.firstOrNull { it.id == pago.id }
                        if (devolucion == null) onActualizada()
                    }
                }) { Text("Reembolsar completo · ${pago.methodDescription} · ${formatMoney(pago.remainingRefundable)}") }
            }
            if (!viewModel.roles.canIssueRefund) Text("No tienes permiso para reembolsar. Pídeselo a tu gerente.")
            // Permisos 4e-3 (hz:1c2e2347:D7): sin su fecha (la relectura falló) no se sabe cuál se liberaría: antes se consulta.
            if (viewModel.muestraLiberar) TextButton(enabled=!ocupado && conectado && servidor && cuenta?.cancel?.desde != null && sinConfirmar == null,onClick={
                viewModel.abrirDialogo(liberar=true);dialogo=true;comprobado=false
            }) { Text(TextosDeTarjetas.LIBERAR) }
        }
        if (mostrarReconsultaDeTarjetas(aviso ?: cuenta?.cancel?.message, conectado, servidor)) TextButton(enabled=!ocupado && conectado && servidor,onClick={releer(false)}) { Text(TextosDeTarjetas.VOLVER_A_CONSULTAR_CUENTA) }
        HorizontalDivider()
    }
    dialogo?.let { liberar ->
        val titulo=if (liberar) TextosDeTarjetas.LIBERAR else TextosDeTarjetas.CANCELAR_VENTA
        val seOfrece=if (liberar) viewModel.muestraLiberar else viewModel.muestraCancelar
        AvoqadoDialog(title=titulo,onDismiss={
            dialogo=null
            // Permisos 4e-3 (hz:1c2e2347:D7): si de ella salió algo, la cuenta se relee; con ella, la venta también se vuelve a leer.
            viewModel.cerrarDialogo()?.let { lectura -> scope.launch { lectura.join();if (vigente()) onActualizada() } }
        },actionButton={
            PrimaryButton(text=titulo,enabled=!ocupado && conectado && servidor && seOfrece && (!liberar || comprobado),onClick={
                scope.launch {
                    (if (liberar) viewModel.liberar(comprobado) else viewModel.confirmarCancelacion())?.join() ?: return@launch
                    if (!vigente()) return@launch
                    // Permisos 4e-3 (hz:1c2e2347:D7): la ventana es de UNA cancelación: se cierra cuando ésa terminó, se hiciera o cambiara.
                    if (viewModel.ventanaTerminada) {
                        // Sólo si la de cancelar sigue abierta (`false`): quien la cerró pudo abrir otra («Cambiar destino») y la hoja le
                        // caería encima. La página trae su botón. Y si otra caja ya la había cancelado, primero se lee eso.
                        if (dialogo == false && viewModel.laCancelo && viewModel.muestraLiberar && viewModel.roles.canIssueRefund) devolucion=viewModel.pagosPorDevolver.value.firstOrNull()
                        dialogo=null;comprobado=false;viewModel.cerrarDialogo();onActualizada()
                    }
                }
            })
        }) {
            Column(verticalArrangement=Arrangement.spacedBy(AvoqadoTheme.spacing.md)) {
                if (liberar) Row {
                    Checkbox(checked=comprobado,enabled=!ocupado,onCheckedChange={comprobado=it})
                    Text(TextosDeTarjetas.COMPROBE_NO_DEVUELTO)
                } else viewModel.confirmacion?.let { Text(it) }
                if (!conectado || !servidor) Text(TextosDeTarjetas.SIN_RED) else avisoDeVentana?.let {Text(it)}
                if (ocupado) AvoqadoBrandLoader()
            }
        }
    }
    devolucion?.let { pago ->
        if (vigente()) IssueRefundSheet(transaction=pago,maxRefundable=pago.remainingRefundable,
            refundRepository=viewModel.refundRepository,terminalPaymentService=viewModel.terminalPaymentService,
            puedeDevolverEnEfectivo=viewModel.roles.canRefundToCash,codigoDeEncargadoActivo=pinActivo,soloCompleto=true,
            onDismiss={releer(false)},onRefunded={if (vigente()) releer(true)},enviar=viewModel::enviarReembolso)
    }
    exito?.let { AvoqadoSuccessToast(message=it,onDismiss=viewModel::consumirExito) }
}
