package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.avoqado.pos.pos.data.model.CartItem

// Aparte de TipoDeOrden.kt a propósito (hz:0dc01bdd:D3): aquél lo leen los recibos y no debe arrastrar Compose (ver su cabecera).

/** hz:0dc01bdd:D3: cómo se entrega la cuenta, siempre a la vista; tocarla lo cambia. */
@Composable
internal fun PastillaDeTipo(orderType: String?, onClick: () -> Unit) {}

/** hz:0dc01bdd:D3: la ventana «Tipo de pedido». */
@Composable
internal fun VentanaDeTipo(actual: String?, onDismiss: () -> Unit, onGuardar: (String) -> Unit) {}

/** hz:0dc01bdd:D3: ¿a este renglón se le puede poner «Para llevar»? */
internal val CartItem.admiteNotaDeEntrega: Boolean get() = true

/** hz:0dc01bdd:D3: «Para llevar» en UN producto, a un toque. Es su nota de siempre: así llega a la comanda, al ticket y a las apps viejas. */
@Composable
internal fun PastillaDelProducto(item: CartItem, orderType: String?, onNota: (String?) -> Unit, modifier: Modifier = Modifier) {}
