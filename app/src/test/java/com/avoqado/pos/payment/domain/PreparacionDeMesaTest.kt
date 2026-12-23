package com.avoqado.pos.payment.domain

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PreparacionDeMesaTest {
    private val tarjeta = FormaPreparadaDeMesa.Tarjeta("terminal-qa", "Barra")
    private val exacto = FormaPreparadaDeMesa.Efectivo()
    private val sinPropina = FormaPreparadaDeMesa.Otro(ManualPaymentChoice.Tender(
        TenderTypeOption("tender-qa", 7, "Vale", false, "OTHER", false, "MORE", 2, true),
    ))

    @Test fun `$100 consumo y $20 propina salen como 20 efectivo y 80 mas 20 en tarjeta`() {
        val plan = PreparacionDeMesa(propinaPendienteCents = 2_000)
            .agregar(2_000, exacto)!!.agregar(10_000, tarjeta)!!
        val r = repartirPreparacion(plan, 10_000) as ResultadoPreparacionDeMesa.Valida

        assertEquals(listOf(2_000 to 0, 8_000 to 2_000), r.partes.map { it.baseCents to it.propinaCents })
        assertEquals(listOf(2_000, 10_000), r.partes.map { it.montoCents })
        assertTrue(r.alcanzaParaFinalizar)
    }

    @Test fun `un abono de veinte conserva toda la propina para el resto del consumo`() {
        val plan = PreparacionDeMesa(propinaPendienteCents = 2_000).agregar(2_000, exacto)!!
        val r = repartirPreparacion(plan, 10_000) as ResultadoPreparacionDeMesa.Valida

        assertEquals(2_000 to 0, r.partes.single().let { it.baseCents to it.propinaCents })
        assertEquals(8_000, r.saldoBaseSinPrepararCents)
        assertEquals(2_000, r.propinaSinAsignarCents)
        assertEquals(10_000, r.faltaSinPrepararCents)
        assertFalse(r.alcanzaParaFinalizar)
    }

    @Test fun `la propina va al ultimo compatible con base y nunca queda huerfana`() {
        val propina = PreparacionDeMesa(propinaPendienteCents = 2_000)
        val viable = propina.agregar(10_000, exacto)!!.agregar(2_000, tarjeta)!!
        val r = repartirPreparacion(viable, 10_000) as ResultadoPreparacionDeMesa.Valida
        assertEquals(listOf(8_000 to 2_000, 2_000 to 0), r.partes.map { it.baseCents to it.propinaCents })

        val sinSalida = propina.agregar(10_000, sinPropina)!!
        assertEquals(ResultadoPreparacionDeMesa.Invalida(MotivoPreparacionDeMesa.PROPINA_SIN_MEDIO),
            repartirPreparacion(sinSalida, 10_000))
    }

    @Test fun `R4 el lapiz solo se frena por un efectivo corto y no por la propina`() {
        // Codex v5 r4 #4: la propina sin medio la revisa el registro; el lápiz no debe culpar a un efectivo.
        val sinSalida = PreparacionDeMesa(propinaPendienteCents = 2_000).agregar(10_000, sinPropina)!!
        assertFalse(repartirPreparacion(sinSalida, 10_000).dejaUnEfectivoCorto())
        val corto = PreparacionDeMesa().agregar(4_013, exacto)!!.agregar(6_008, FormaPreparadaDeMesa.Efectivo(5_999))!!
        assertTrue(repartirPreparacion(corto, 10_021, ModoDeRedondeo.DOWN).dejaUnEfectivoCorto())
        assertFalse(repartirPreparacion(PreparacionDeMesa().agregar(2_000, exacto)!!, 10_000).dejaUnEfectivoCorto())
    }

    @Test fun `seis partes de veinte no reparten una propina de veinte entre varias formas`() {
        val plan = (1..6).fold(PreparacionDeMesa(propinaPendienteCents = 2_000)) { p, _ ->
            p.agregar(2_000, tarjeta)!!
        }
        val resultado = repartirPreparacion(plan, 10_000) as ResultadoPreparacionDeMesa.Invalida
        assertEquals(MotivoPreparacionDeMesa.PROPINA_SIN_MEDIO, resultado.motivo)
        assertTrue(resultado.motivo.mensaje.contains("aumenta", ignoreCase = true))
    }

    @Test fun `el billete insuficiente falla y el redondeo solo corresponde al efectivo final`() {
        val plan = PreparacionDeMesa().agregar(4_013, exacto)!!
            .agregar(6_008, FormaPreparadaDeMesa.Efectivo(7_000))!!
        val r = repartirPreparacion(plan, 10_021, ModoDeRedondeo.DOWN) as ResultadoPreparacionDeMesa.Valida

        assertEquals(listOf(0, -8), r.partes.map { it.redondeoCents })
        assertEquals(1_000, r.partes.last().cambioCents)
        val insuficiente = plan.editar(2L, 6_008, FormaPreparadaDeMesa.Efectivo(5_999))!!
        assertEquals(ResultadoPreparacionDeMesa.Invalida(MotivoPreparacionDeMesa.EFECTIVO_INSUFICIENTE),
            repartirPreparacion(insuficiente, 10_021, ModoDeRedondeo.DOWN))
    }

    @Test fun `se rechaza la foto vencida incluso con saldo igual y la suma se calcula sin desborde`() {
        val plan = PreparacionDeMesa(saldoBaseEsperadoCents = 10_000, pagosAntesIds = setOf("pago-anterior"))
            .agregar(200, tarjeta)!!
        assertEquals(ResultadoPreparacionDeMesa.Invalida(MotivoPreparacionDeMesa.CUENTA_CAMBIO),
            repartirPreparacion(plan, 10_000, pagosActualesIds = setOf("pago-distinto")))
        val enorme = PreparacionDeMesa().agregar(Int.MAX_VALUE, tarjeta)!!.agregar(1, exacto)!!
        assertEquals(ResultadoPreparacionDeMesa.Invalida(MotivoPreparacionDeMesa.IMPORTE_INVALIDO),
            repartirPreparacion(enorme, Int.MAX_VALUE))
    }

    @Test fun `se edita o quita una fila por numero y el intento reclamado congela el plan`() {
        val original = PreparacionDeMesa().agregar(2_000, exacto)!!.agregar(3_000, tarjeta)!!
        assertNull(original.agregar(0, exacto))
        assertNull(original.editar(1, -1, exacto))
        val editado = original.editar(2, 2_500, tarjeta)!!.quitar(1)!!.agregar(600, exacto)!!
        assertEquals(listOf(2L, 3L), editado.pagos.map { it.numero })
        assertEquals(2_500, editado.pagos.first().montoCents)
        val enCurso = original.copy(
            numerosAutorizados = listOf(1L, 2L),
            intento = IntentoDePagoPreparado(1L, "llave-qa", 2_000, 0, 10_000, operadorId = "staff-qa"),
        )
        assertNull(enCurso.editar(2, 400, exacto))
        assertNull(enCurso.quitar(1))
    }

    @Test fun `el disco conserva medio revision centavos y correlacion exacta sin mezclar operadores`() {
        val elegido = PreparacionDeMesa(propinaPendienteCents = 875, calificacionPendiente = 4, saldoBaseEsperadoCents = 3_200)
            .agregar(1_100, sinPropina)!!.agregar(1_100, tarjeta)!!.copy(
                numerosAutorizados = listOf(1L, 2L),
                intento = IntentoDePagoPreparado(1L, "llave-qa", 1_100, 0, 3_200, setOf("pago-previo"), "staff-qa", "turno-qa"),
            )
        val distinto = PreparacionDeMesa().agregar(300, exacto)!!
        val datos = mapOf("staff-qa" to elegido, "staff-2" to distinto)
        assertEquals(datos, PersistenciaPreparacionDeMesa.leer(PersistenciaPreparacionDeMesa.escribir(datos)))
    }

    // hz:0e17ea18:D2: lo que otro cobró de la cuenta después de preparar (otro usuario en este aparato, otra caja).
    private fun pago(id: String, cents: Int) = PagoDeLaCuenta(id, "Efectivo", cents, 0, esEfectivo = true)

    @Test fun `D2 un pago que la cuenta no tenia al preparar cuenta como cobrado por otros`() {
        val plan = PreparacionDeMesa(pagosVistosIds = setOf("p-antes")).agregar(10_000, exacto)!!
        assertEquals(0, plan.cobradoPorOtrosCents(listOf(pago("p-antes", 5_000))))
        assertEquals(10_000, plan.cobradoPorOtrosCents(listOf(pago("p-antes", 5_000), pago("p-de-b", 10_000))))
    }

    @Test fun `D2 sin filas preparadas no se avisa`() {
        assertEquals(0, PreparacionDeMesa().cobradoPorOtrosCents(listOf(pago("p-de-b", 10_000))))
    }

    @Test fun `D2 el disco conserva los pagos vistos y un plan de la version anterior avisa con los pagos que ya trae la cuenta`() {
        val conVistos = PreparacionDeMesa(pagosVistosIds = setOf("p-1", "p-2")).agregar(1_000, exacto)!!
        val sinPagos = PreparacionDeMesa().agregar(2_000, exacto)!!
        val datos = mapOf("staff-qa" to conVistos, "staff-2" to sinPagos)
        assertEquals(datos, PersistenciaPreparacionDeMesa.leer(PersistenciaPreparacionDeMesa.escribir(datos)))

        // Codex promesa r1 #1: un plan con filas guardado antes de la actualización no sabe qué pagos vio: revisa una vez.
        val anterior = JSONObject(PersistenciaPreparacionDeMesa.escribir(mapOf("staff-qa" to sinPagos)))
        anterior.getJSONObject("operadores").getJSONObject("staff-qa").remove("vistos")
        val leido = PersistenciaPreparacionDeMesa.leer(anterior.toString()).getValue("staff-qa")
        assertEquals(emptySet<String>(), leido.pagosVistosIds)
        assertEquals(5_000, leido.cobradoPorOtrosCents(listOf(pago("p-viejo", 5_000))))
    }

    @Test fun `D4 un plan sin estrellas o con unas imposibles se lee igual y no trae calificacion`() {
        val plan = PreparacionDeMesa(propinaPendienteCents = 500, calificacionPendiente = 5)
        val crudo = JSONObject(PersistenciaPreparacionDeMesa.escribir(mapOf("staff-qa" to plan)))
        val guardado = crudo.getJSONObject("operadores").getJSONObject("staff-qa")
        guardado.put("estrellas", 9)
        assertEquals(plan.copy(calificacionPendiente = null), PersistenciaPreparacionDeMesa.leer(crudo.toString()).getValue("staff-qa"))
        guardado.remove("estrellas")
        assertEquals(plan.copy(calificacionPendiente = null), PersistenciaPreparacionDeMesa.leer(crudo.toString()).getValue("staff-qa"))
    }

    @Test fun `un numero repetido no acredita dos filas y una version ilegible no equivale a un plan nuevo`() {
        val fila = PagoPreparadoDeMesa(1L, 1_000, exacto)
        val repetida = PreparacionDeMesa(pagos = listOf(fila, fila))
        assertEquals(ResultadoPreparacionDeMesa.Invalida(MotivoPreparacionDeMesa.IMPORTE_INVALIDO),
            repartirPreparacion(repetida, 3_000))
        assertThrows(IllegalArgumentException::class.java) {
            PersistenciaPreparacionDeMesa.leer("""{"version":200,"operadores":{}}""")
        }
    }

}
