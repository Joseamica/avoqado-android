package com.avoqado.pos.tables.domain

import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.ServiceChargeOption
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Permisos 4e-5 (hz:1c2e2347:D7): el texto exacto al que se ata cada PIN y el importe que ve el gerente. El SERVIDOR arma los dos por su
 * cuenta y compara: una letra o un centavo distinto rechaza un PIN bueno.
 */
class LlavesDeMesaTest {

    @Test fun `cada llave sale letra por letra como la espera el SERVIDOR, con el UUID en minúsculas`() {
        assertEquals("mesa:abrir:0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", LlavesDeMesa.abrirCuenta("0A1B2C3D-4E5F-4A6B-8C7D-9E0F1A2B3C4D"))
        assertEquals("cuenta:cobrar-ajena:corden1", LlavesDeMesa.cobrarAjena("corden1"))
        assertEquals("cuenta:cortesia:corden1:7:45000", LlavesDeMesa.cortesia("corden1", version = 7, centavos = 45_000))
        assertEquals("cuenta:cargo:corden1:ccargo1:4500", LlavesDeMesa.cargo("corden1", "ccargo1", centavos = 4_500))
        assertEquals("cuenta:cortesia:corden1:0:0", LlavesDeMesa.cortesia("corden1", version = 0, centavos = 0))
    }

    private fun porcentaje(valor: Double) = ServiceChargeOption("sc1", type = "PERCENTAGE", value = valor)
    private fun fijo(pesos: Double) = ServiceChargeOption("sc1", type = "FIXED_AMOUNT", value = pesos)
    private fun cuenta(subtotal: Double, descuento: Double = 0.0) = OrderDetail(id = "o1", subtotal = subtotal, discountAmount = descuento)

    @Test fun `importeSobre da los mismos centavos que importeDeCargo del SERVIDOR`() {
        val casos = listOf(
            porcentaje(10.0).importeSobre(cuenta(450.0)) to 4_500,
            porcentaje(12.5).importeSobre(cuenta(450.0)) to 5_625,
            porcentaje(8.3333).importeSobre(cuenta(450.0)) to 3_750, // 37.49985
            porcentaje(12.5).importeSobre(cuenta(100.20)) to 1_253, // 12.525: la mitad sube
            porcentaje(8.3333).importeSobre(cuenta(100.20)) to 835, // 8.3499666
            fijo(12.345).importeSobre(cuenta(450.0)) to 1_235, // un fijo también a centavos…
            fijo(150.0).importeSobre(cuenta(0.0)) to 15_000, // …y no mira la cuenta
            // El ejemplo de `serviceCharges.ts`: con Double, 100 − 89.95 = 10.049999999999997 y su 10 % salía 100.
            porcentaje(10.0).importeSobre(cuenta(100.0, descuento = 89.95)) to 101,
            // La suma de renglones llega sucia (50.349999999999994): a centavos ANTES del %.
            porcentaje(10.0).importeSobre(cuenta(25.02 + 25.33)) to 504,
            porcentaje(10.0).importeSobre(cuenta(100.0, descuento = 120.0)) to 0, // la base nunca es negativa
        )
        assertEquals(casos.map { it.second }, casos.map { it.first })
    }

    @Test fun `valorExacto dice lo que de verdad se cobra, y la lista enseña el mismo texto`() {
        for ((cargo, texto) in listOf(
            porcentaje(10.0) to "10 %",
            porcentaje(100.0) to "100 %",
            porcentaje(12.5) to "12.5 %",
            porcentaje(8.3333) to "8.3333 %",
            fijo(150.0) to "\$150.00",
            fijo(12.345) to "\$12.35", // lo que cobra: el fijo se redondea a centavos
        )) {
            assertEquals(texto, cargo.valorExacto)
            assertEquals(texto, cargo.valueDisplay)
        }
    }
}
