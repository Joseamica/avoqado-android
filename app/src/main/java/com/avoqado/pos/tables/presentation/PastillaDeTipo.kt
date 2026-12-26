package com.avoqado.pos.tables.presentation

import androidx.compose.runtime.Composable

// Aparte de TipoDeOrden.kt a propósito (hz:0dc01bdd:D3): aquél lo leen los recibos y no debe arrastrar Compose (ver su cabecera).

/** hz:0dc01bdd:D3: cómo se entrega la cuenta, siempre a la vista; tocarla lo cambia. */
@Composable
internal fun PastillaDeTipo(orderType: String?, onClick: () -> Unit) {}

/** hz:0dc01bdd:D3: la ventana «Tipo de pedido». */
@Composable
internal fun VentanaDeTipo(actual: String?, onDismiss: () -> Unit, onGuardar: (String) -> Unit) {}
