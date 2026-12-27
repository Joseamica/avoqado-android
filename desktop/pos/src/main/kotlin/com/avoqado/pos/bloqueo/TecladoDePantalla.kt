package com.avoqado.pos.bloqueo

import androidx.compose.runtime.Composable

/** En la PC se teclea con teclas de verdad, y ésas ya las oye `cuentaComoUso`. */
@Composable
fun OirElTecladoDePantalla(candado: CandadoDePantalla, contenido: @Composable () -> Unit) = contenido()
