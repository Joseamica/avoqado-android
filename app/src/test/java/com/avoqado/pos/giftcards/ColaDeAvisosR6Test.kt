package com.avoqado.pos.giftcards

import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.presentation.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ColaDeAvisosR6Test {
    private val cobro=CobroConSaldo("pay", "order", "V123", 250.0, 0.0,
        listOf(Redimido("card", "8BMV", 250.0, 50.0)), 100.0, "PARTIAL", null, null)
    @Test fun `aviso espera mientras otra pantalla esta abierta y luego se ofrece`() {
        val contexto="staff" to "venue"
        assertNull(siguienteAvisoDeSaldo(contexto, contexto, listOf(cobro), emptyList(), emptyList(), otraPantallaAbierta=true))
        assertNotNull(siguienteAvisoDeSaldo(contexto, contexto, listOf(cobro), emptyList(), emptyList(), otraPantallaAbierta=false))
    }
    @Test fun `cuenta abierta por aviso sobrevive rotacion y la raiz entrega el turno`() {
        var dir: File?=File(System.getProperty("user.dir") ?: ".").absoluteFile
        var raiz: String?=null
        while(dir!=null) {
            val f=File(dir,"app/src/main/java/com/avoqado/pos/navigation/AvoqadoNavGraph.kt")
            if(f.isFile) {raiz=f.readText().replace(Regex("\\s+"), ""); break};dir=dir.parentFile
        }
        val venta=dir?.let { File(it,"app/src/main/java/com/avoqado/pos/giftcards/presentation/VentaPorRecuperar.kt").readText().replace(Regex("\\s+"), "") }
        val fuente=raiz ?: throw AssertionError("Falta raiz")
        assertTrue(fuente.contains("cuentaConSaldoDeArranquebyrememberSaveable"))
        // hz:a23ac506:D1: con la caja tapada (bloqueo de pantalla) los avisos de saldo esperan a que se destape; hz:d1835da2:D1: y
        // en el arranque, hasta que el candado decide.
        assertTrue(fuente.contains("otraPantallaAbierta=avisosEsperan||resultadosDeTarjetas.isNotEmpty()||cuentaConSaldoDeArranque!=null"))
        // hz:e2e4d9ec:D1: y con el cobro de una mesa o el de «Cobrar» a la vista; su «Continuar» abría otro cobro encima.
        assertTrue(fuente.contains("cuentaConSaldoDeArranque!=null||isPaying||cobrandoEnCobrar)"))
        val cobrar=File(dir,"app/src/main/java/com/avoqado/pos/pos/presentation/checkout/CheckoutScreen.kt").readText().replace(Regex("\\s+"), "")
        assertTrue(cobrar.substringAfter("funproceedToPayment(").substringBefore("consumePendingTableCobrar()").contains("PaymentOverlayState.isPaying.value)return"))
        assertTrue(fuente.contains("LaunchedEffect(resultadosRecuperados,pendientesDeTarjetas,avisosEsperan){if(avisosEsperan)return@LaunchedEffect"))
        assertTrue(venta!!.contains("PantallaDelPos.avisosEsperan.collectAsState()if(avisosEsperan)return"))
    }
}
