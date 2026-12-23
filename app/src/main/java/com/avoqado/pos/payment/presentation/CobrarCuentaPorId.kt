package com.avoqado.pos.payment.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.hilt.navigation.compose.hiltViewModel

/**
 * hz:97e5caff:D1 · El «Cobrar $X» de una pantalla que sólo sabe el id de la cuenta y lo que faltaba ([saldoTocado]). Como en «Cuentas»: la
 * relee al tocarlo y, si sigue debiendo eso, abre de una vez las formas de pago; si cambió, ya se pagó o no se puede cobrar, la ventana
 * de [CobroDeCuentaScreen] dice por qué.
 */
@Composable
fun CobrarCuentaPorId(
    orderId: String,
    saldoTocado: Int,
    onSalir: (pagada: Boolean) -> Unit,
    viewModel: CobroDeCuentaViewModel = hiltViewModel(key = "cuenta-$orderId"),
) {
    val cuentaDelCarrito = LocalCuentaDelCarrito.current
    // Guardados: girar la tablet con el cobro abierto no vuelve a tocar «Cobrar».
    var leida by rememberSaveable(orderId) { mutableStateOf(false) }
    var aviso by rememberSaveable(orderId) { mutableStateOf<String?>(null) }
    LaunchedEffect(orderId) {
        if (leida) return@LaunchedEffect
        aviso = viewModel.tocarCobrar(orderId, saldoTocado, cuentaDelCarrito() == orderId)?.aviso
        leida = true
    }
    // Se fue de la pestaña antes de que abriera: ese toque se olvida, para que el cobro no salga solo al volver.
    DisposableEffect(orderId) { onDispose { if (!leida) onSalir(false) } }
    if (leida) CobroDeCuentaScreen(orderId, onSalir = { onSalir(it == CierreDeCuenta.PAGADA) }, viewModel = viewModel, avisoDelToque = aviso)
}
