package com.avoqado.pos.tables.presentation

import com.avoqado.pos.printing.data.EstadoDeComanda
import com.avoqado.pos.printing.data.ReintentoDeComanda
import com.avoqado.pos.printing.data.TrabajoPendiente
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.tables.domain.TextosDeMesaConPin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** D16 (2.ª pasada con aparatos, B9): «No salió la comanda de: …» pide avisar a cocina; en 2.2 s no da tiempo de leerlo. */
class AvisoDeComandaEnLaMesaTest {
    @Test fun `el aviso de la comanda que no salio se queda 60 s y los demas como siempre`() {
        assertEquals(60_000L, TableOrderViewModel.duracionDelAvisoDeError(TableOrderViewModel.PISTA_COMANDA_SIN_IMPRESORA))
        assertEquals(60_000L, TableOrderViewModel.duracionDelAvisoDeError(TableOrderViewModel.PISTA_COMANDA_REINTENTO))
        assertEquals(2_200L, TableOrderViewModel.duracionDelAvisoDeError(null))
        assertEquals(2_200L, TableOrderViewModel.duracionDelAvisoDeError("Revisa la conexión"))
        // hz:d8f737a3:D3 y hz:15ec4b14:D12: un rechazo largo del SERVIDOR se deja lo que se tarda en leerlo; uno corto, como siempre.
        val largo = "Esta cuenta ya recibió un pago y lleva un descuento o un canje que sólo es de la clienta actual, así que no se puede cambiar de clienta. Cóbrala a su nombre: el saldo lo puede pagar cualquiera."
        assertEquals(tiempoDeLeer(largo), TableOrderViewModel.duracionDelAvisoDeError(null, largo))
        val conAbono = "Esta cuenta ya tiene pagos registrados y ya no se puede cancelar. Si hay que devolver dinero, alguien con permiso lo hace con Reembolso en el POS o en el panel."
        assertTrue("163 letras no se leen en 5 s", TableOrderViewModel.duracionDelAvisoDeError(null, conAbono) > 9_000L)
        assertEquals(2_200L, TableOrderViewModel.duracionDelAvisoDeError(null, "No se pudo actualizar la cuenta"))
    }

    /** hz:dcc82294:D6 (auditoría r1 #2): el «no» que llega al plano con la mesa ya cerrada duraba 2.2 s. */
    @Test fun `en el plano, el rojo que dice la mesa y el motivo da tiempo de leerlo`() {
        assertEquals(6_000L, duracionDelRojoEnElPlano(null, "Mesa 5: No se pudo mover la cuenta: Esa mesa está ocupada"))
        assertEquals(6_000L, duracionDelRojoEnElPlano("Ábrela otra vez", "No se pudo abrir «Mesa 5»"))
        assertEquals("los cortos, como siempre", 2_200L, duracionDelRojoEnElPlano(null, "No se pudo unir"))
    }

    /** hz:1c2e2347:D7 (visto en WINDOWS): si la cuenta cambia con el teclado del gerente abierto, el mesero tiene que alcanzar a leer que no se hizo. */
    @Test fun `los avisos del PIN que piden hacer algo se quedan al menos 5 s`() {
        listOf(TextosDeMesaConPin.CUENTA_CAMBIO, TextosDeMesaConPin.EFECTIVO_POR_REVISAR, TextosDeMesaConPin.CAMBIOS_SIN_SUBIR).forEach {
            assertTrue(it, TableOrderViewModel.duracionDelAvisoDeError(null, it) >= 5_000L)
        }
    }

    /** hz:74e85c6b:D2: sin impresora y con la pantalla apagada, el mesero lee que la comanda llega sola, no que revise las impresoras. */
    @Test fun `la mesa dice con sus palabras que a su pantalla le llega sola, y da tiempo de leerlo`() {
        fun pista(causa: String?, conHoja: Boolean = false) = TableOrderViewModel.pistaDeComanda(
            EstadoDeComanda.NoSalio(listOf("Barra"), causa, "1234", if (conHoja) TrabajoPendiente(
                planes = emptyList(), config = PrintConfig(), orderNumber = "1234", orderType = "Mesa 5", serverName = null, comboNames = emptyMap(), venueId = "v", orderId = null,
            ) else null),
        )
        val suPantalla = "Su pantalla no contesta. En cuanto la prendan, la comanda le llega sola."
        assertEquals(suPantalla, pista(ReintentoDeComanda.CAUSA_SU_PANTALLA))
        assertEquals(60_000L, TableOrderViewModel.duracionDelAvisoDeError(suPantalla))
        assertEquals(TableOrderViewModel.PISTA_COMANDA_SIN_IMPRESORA, pista(ReintentoDeComanda.CAUSA_SIN_IMPRESORA))
        assertEquals("sin hoja y por otra causa, como siempre", TableOrderViewModel.PISTA_COMANDA_SIN_IMPRESORA, pista("No hay ninguna impresora de cocina configurada."))
        assertEquals(TableOrderViewModel.PISTA_COMANDA_REINTENTO, pista("timeout", conHoja = true))
    }
}
