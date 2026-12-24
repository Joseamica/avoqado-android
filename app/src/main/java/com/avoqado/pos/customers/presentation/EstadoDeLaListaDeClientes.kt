package com.avoqado.pos.customers.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.avoqado.pos.customers.data.model.Customer
import com.avoqado.pos.designsystem.components.yaSePudoLeer
import com.avoqado.pos.designsystem.theme.AvoqadoTheme

/** Qué se pinta debajo del buscador de clientes. */
internal enum class ContenidoDeLaLista { CARGANDO, SIN_RESULTADOS, LISTA }

internal data class EstadoDeLaListaDeClientes(
    val contenido: ContenidoDeLaLista,
    /** La barra delgada bajo el buscador: el servidor va en camino, también cuando ya hay una lista a la vista. */
    val barraDeCarga: Boolean,
)

/**
 * Una sola decisión para los TRES layouts de la lista de clientes (checkout/cobro/mesa, tablet y teléfono).
 *
 * 🔴 Cargando con la lista vacía es el cargador, NUNCA «No se encontraron» + «Crear cliente»: entre teclas, o mientras
 * el servidor contesta en WiFi malo, eso empujaba a dar de alta OTRA VEZ a un cliente que sí existe (duplicado).
 */
internal fun estadoDeLaListaDeClientes(cargando: Boolean, hayClientes: Boolean, texto: String): EstadoDeLaListaDeClientes =
    EstadoDeLaListaDeClientes(
        contenido = when {
            cargando && !hayClientes -> ContenidoDeLaLista.CARGANDO
            !hayClientes && texto.isNotBlank() -> ContenidoDeLaLista.SIN_RESULTADOS
            else -> ContenidoDeLaLista.LISTA
        },
        barraDeCarga = cargando,
    )

/**
 * La búsqueda va al servidor y en WiFi malo tarda (hasta el plazo del cliente HTTP compartido, 30 s): mientras tanto
 * la lista enseña lo guardado que cumple el texto y esta barra dice que viene la respuesta. Ocupa su alto siempre, para
 * que la lista no brinque con cada tecla.
 */
@Composable
internal fun BarraDeCargaDeClientes(cargando: Boolean, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth().height(2.dp)) {
        if (cargando) LinearProgressIndicator(modifier = Modifier.fillMaxSize())
    }
}

/**
 * hz:99e19f75:D12 (auditoría r1 #1): lo buscado se acomoda solo cuando contesta el SERVIDOR (entra arriba alguien más nuevo, sale o se quita un
 * aviso) y el toque que ya iba en camino caía en otra persona: en una clase la inscribía sin preguntar y descontaba su paquete. Falso el primer
 * medio segundo desde que cambian los [visibles] o sus avisos. También sin texto (r2 #1): al borrarlo con la ✕ salen los de siempre bajo el
 * segundo toque de un doble toque.
 */
@Composable
internal fun sePuedeElegir(buscador: CustomersViewModel, visibles: List<Customer>): Boolean {
    val avisoDeGuardados by buscador.avisoDeGuardados.collectAsState()
    val avisoDeMas by buscador.avisoDeMasResultados.collectAsState()
    return yaSePudoLeer(Triple(visibles.map { it.id }, avisoDeGuardados, avisoDeMas))
}

/**
 * hz:99e19f75:D12: lo que va debajo de «Buscar cliente» en las hojas de Reservas (clase, cita y lista de espera) mientras hay [texto]:
 * la misma barra y los mismos avisos que «Clientes», y nunca «Sin resultados» con la respuesta en camino. Sin texto, nada: la hoja
 * enseña su lista de siempre.
 */
@Composable
internal fun EstadoDeLaBusqueda(buscador: CustomersViewModel, texto: String, modifier: Modifier = Modifier) {
    if (texto.isBlank()) return
    val clientes by buscador.customers.collectAsState()
    val cargando by buscador.isLoading.collectAsState()
    val avisoDeGuardados by buscador.avisoDeGuardados.collectAsState()
    val avisoDeMas by buscador.avisoDeMasResultados.collectAsState()
    val estado = estadoDeLaListaDeClientes(cargando = cargando, hayClientes = clientes.isNotEmpty(), texto = texto)
    val renglon = when (estado.contenido) {
        ContenidoDeLaLista.CARGANDO -> "Buscando cliente…"
        ContenidoDeLaLista.SIN_RESULTADOS -> "Sin resultados para \"$texto\""
        ContenidoDeLaLista.LISTA -> avisoDeMas
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(AvoqadoTheme.spacing.sm)) {
        BarraDeCargaDeClientes(cargando = estado.barraDeCarga)
        avisoDeGuardados?.let { AvisoSinRedDeClientes(texto = it) }
        renglon?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
