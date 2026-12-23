package com.avoqado.pos.payment

import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * La comanda de «Cobrar» sale en el ámbito de la app, que tiene sus propios hilos. En una prueba, uno de ellos puede contestar
 * cuando ya se soltó el `Main` de mentira, y la excepción le cae a la prueba SIGUIENTE. Aquí corre en el `Main` de la prueba.
 */
internal fun ComandaDispatcher.enElHiloDeLaPrueba() = also { it.fondo = CoroutineScope(SupervisorJob() + Dispatchers.Main) }
