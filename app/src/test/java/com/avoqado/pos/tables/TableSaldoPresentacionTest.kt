package com.avoqado.pos.tables

import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.SaldoDeLaCuenta
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.presentation.SaldoDeLaHoja
import com.avoqado.pos.tables.presentation.etiquetaDeTarjetaDeMesa
import com.avoqado.pos.tables.presentation.motivoParaNoImprimirPreCuenta
import com.avoqado.pos.tables.presentation.motivoPreCuentaEnPanel
import com.avoqado.pos.tables.presentation.textoCobrarCuenta
import com.avoqado.pos.tables.presentation.textoCuentaEnPlano
import com.avoqado.pos.tables.presentation.textoDeTarjetaDeMesa
import com.avoqado.pos.tables.presentation.textoSubtotalDeMesa
import com.avoqado.pos.tables.presentation.textoTotalDeCuenta
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.Assert.*

/** Presentation policies called by the real floor/check/action components; no alternate money formula. */
class TableSaldoPresentacionTest {
    @Test fun cuenta_provisional_no_presenta_cero_ni_cache_como_saldo_confirmado() {
        for(total in listOf(0.0,80.0,160.0)) {
            assertEquals("Por sincronizar",textoCuentaEnPlano(OpenCheckSummary("local_L",total=total,isProvisional=true)))
        }
    }
    /** hz:14c40593:D4: a la separada sin red sí se le sabe el importe, también si es $0.00. */
    @Test fun cuenta_separada_sin_red_dice_su_importe_si_se_sabe() {
        for((total,texto) in listOf(0.0 to "$0.00",89.1 to "$89.10")) {
            val separada=OpenCheckSummary("local_K",total=total,isProvisional=true,importeSabido=true)
            assertEquals(texto,textoCuentaEnPlano(separada))
            assertEquals("Cobrar cuenta • $texto",textoCobrarCuenta(separada,null))
        }
    }
    /** hz:14c40593:D4 (H50): con un abono sin red, su [OpenCheckSummary.total] ya es lo que falta y lo dice como las del SERVIDOR, sin restar otra vez. */
    @Test fun cuenta_separada_sin_red_con_un_abono_dice_por_pagar() {
        val conAbono=OpenCheckSummary("local_K",total=64.35,isProvisional=true,importeSabido=true,saldo=SaldoDeLaCuenta(128.7,64.35,64.35))
        assertEquals("Por pagar $64.35",textoCuentaEnPlano(conAbono))
        assertEquals("Cobrar cuenta • $64.35",textoCobrarCuenta(conAbono,null))
        val mesa=DiningTable("t4","4",status="OCCUPIED",openOrders=listOf(conAbono))
        assertEquals("Por pagar $64.35",textoDeTarjetaDeMesa(mesa,0L))
        assertTrue(etiquetaDeTarjetaDeMesa(mesa,0L,null).endsWith(", Por pagar $64.35"))
    }
    @Test fun cuenta_del_servidor_conserva_cero_conocido_y_total() {
        assertEquals("$0.00",textoCuentaEnPlano(OpenCheckSummary("R",total=0.0)))
        assertEquals("$80.00",textoCuentaEnPlano(OpenCheckSummary("R",total=80.0)))
    }
    /** hz:403fe421:D3: lo que manda el SERVIDOR en `openOrders[]`. [saldo] es el JSON del campo; null = servidor viejo, no viene. */
    private fun delServidor(saldo: String?, total: String = "199", extra: String = "") = Json { ignoreUnknownKeys = true }
        .decodeFromString<OpenCheckSummary>("""{"id":"R","total":$total${saldo?.let { ",\"saldo\":$it" }.orEmpty()}$extra}""")
    @Test fun cuenta_con_abono_dice_lo_que_falta_en_el_plano_y_su_total_no_cambia() {
        val conAbono=delServidor("""{"total":199,"pagado":160,"restante":39}""")
        assertEquals("Por pagar $39.00",textoCuentaEnPlano(conAbono))
        assertEquals("$199.00",textoTotalDeCuenta(conAbono))
    }
    @Test fun cuenta_sin_abono_o_sin_saldo_del_servidor_dice_su_total_como_antes() {
        for(saldo in listOf(null,"null","""{"total":199,"pagado":0,"restante":199}""")) {
            assertEquals("$199.00",textoCuentaEnPlano(delServidor(saldo)))
        }
        // `Order.total` a veces trae la propina: sin nada pagado no hay «Por pagar», aunque los dos totales no coincidan.
        assertEquals("$219.00",textoCuentaEnPlano(delServidor("""{"total":199,"pagado":0,"restante":199}""",total="219")))
    }
    @Test fun un_pago_en_curso_sin_nada_pagado_no_es_un_abono() {
        assertEquals("$199.00",textoCuentaEnPlano(delServidor("""{"total":199,"pagado":0,"restante":0}""")))
    }
    @Test fun cuenta_pagada_que_sigue_abierta_dice_por_pagar_cero() {
        assertEquals("Por pagar $0.00",textoCuentaEnPlano(delServidor("""{"total":199,"pagado":199,"restante":0}""")))
    }
    @Test fun cuenta_abierta_sin_red_sigue_por_sincronizar_aunque_traiga_saldo() {
        assertEquals("Por sincronizar",textoCuentaEnPlano(OpenCheckSummary("local_L",total=199.0,isProvisional=true,
            saldo=SaldoDeLaCuenta(199.0,160.0,39.0))))
    }
    @Test fun boton_de_la_hoja_sin_abonos_al_dia_no_toma_el_por_pagar_viejo_del_plano() {
        // El abono se devolvió y el plano todavía no se relee: manda el saldo recién leído.
        val viejo=delServidor("""{"total":199,"pagado":160,"restante":39}""")
        assertEquals("Cobrar cuenta • $199.00",textoCobrarCuenta(viejo,SaldoDeLaHoja("R",19900,0,19900)))
    }
    @Test fun subtotal_sin_cheque_es_por_confirmar() {
        assertEquals("Por confirmar",textoSubtotalDeMesa(null))
    }
    @Test fun subtotal_con_cheque_preserva_cero_formula_y_fallback_existentes() {
        assertEquals("$0.00",textoSubtotalDeMesa(OrderDetail("R")))
        assertEquals("$100.00",textoSubtotalDeMesa(OrderDetail("R",subtotal=100.0,total=80.0)))
        assertEquals("$160.00",textoSubtotalDeMesa(OrderDetail("R",subtotal=0.0,total=160.0)))
        // hz:28d26371:D2: sólo un descorche de $50.
        assertEquals("$0.00",textoSubtotalDeMesa(OrderDetail("R",subtotal=0.0,total=50.0,serviceChargeAmount=50.0)))
    }
    @Test fun precuenta_provisional_usa_motivo_canonico_aunque_no_haya_items_servidor() {
        val canon=motivoParaNoImprimirPreCuenta(true,null,"local_L",false,false,
            TrabajoSinResolver(2,0,setOf("OPEN_TABLE","ADD_ITEMS"),0))
        assertEquals("La cuenta todavía no se puede leer del servidor. Sin conexión no se imprime la precuenta.",
            motivoPreCuentaEnPanel(false,canon))
    }
    @Test fun precuenta_con_ronda_encolada_no_dice_nada_enviado() {
        val canon=motivoParaNoImprimirPreCuenta(true,OrderDetail("R",total=80.0),"R",true,false,
            TrabajoSinResolver(1,0,setOf("ADD_ITEMS"),0))
        assertEquals("Esta mesa tiene cambios sin sincronizar: la precuenta sale cuando se sincronicen.",
            motivoPreCuentaEnPanel(false,canon))
        assertEquals(canon,motivoPreCuentaEnPanel(true,canon))
    }
    @Test fun precuenta_lista_y_cuenta_realmente_vacia_preservan_estados_del_panel() {
        assertNull(motivoPreCuentaEnPanel(true,null))
        assertEquals("Todavía no hay nada enviado a cocina, así que no hay cuenta que imprimir.",motivoPreCuentaEnPanel(false,null))
    }
}
