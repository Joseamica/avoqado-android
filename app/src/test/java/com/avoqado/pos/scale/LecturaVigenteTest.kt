package com.avoqado.pos.scale

import com.avoqado.pos.pos.data.model.DEFAULT_SCALE_READING_MAX_AGE_MILLIS
import com.avoqado.pos.pos.data.model.NormalizedScaleReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * D15: la báscula calla con el cable puesto (apagada) y la ventana «Peso» seguía en «Lectura estable» con el último peso;
 * al abrir otro producto, «Agregar» cobraba el peso del anterior. Una lectura sólo cuenta si es NUEVA (distinta de la que
 * ya estaba al abrir el producto) y de hace ≤ 2 s; si no, se pinta «Lista» (no hay peso que ofrecer).
 */
class LecturaVigenteTest {
    private val t = 100_000L

    private fun lectura(observedAt: Long, kg: String = "0.435") = NormalizedScaleReading(
        deviceId = "rhino",
        netKg = kg,
        stable = true,
        observedAtEpochMillis = observedAt,
    )

    private fun estable(observedAt: Long, kg: String = "0.435") = ScaleConnectionState.Stable("Rhino", lectura(observedAt, kg))

    @Test
    fun `un peso estable nuevo de hace un instante se ofrece igual`() {
        val estado = estable(t + 500)
        assertSame(estado, estado.vigente(lecturaAlAbrir = null, ahoraEpochMillis = t + 600))
        assertSame("también si al abrir había otra lectura", estado, estado.vigente(lectura(t), t + 600))
    }

    @Test
    fun `la bascula calla - a los 2 s el peso estable ya no se ofrece`() {
        val estado = estable(t + 500)
        val limite = t + 500 + DEFAULT_SCALE_READING_MAX_AGE_MILLIS
        assertSame("justo a los 2 s todavía cuenta", estado, estado.vigente(null, limite))
        assertEquals(ScaleConnectionState.Ready("Rhino"), estado.vigente(null, limite + 1))
    }

    @Test
    fun `la lectura que ya estaba al abrir el producto no se ofrece aunque sea de hace un instante`() {
        val delAnterior = estable(t - 1)
        assertEquals(ScaleConnectionState.Ready("Rhino"), delAnterior.vigente(delAnterior.reading, t + 10))
    }

    /** Codex r1: otro producto se abre en el MISMO milisegundo en que llegó la lectura. */
    @Test
    fun `la lectura del mismo milisegundo en que se abrio el producto tampoco cuenta`() {
        val alAbrir = estable(t)
        assertEquals(ScaleConnectionState.Ready("Rhino"), alAbrir.vigente(alAbrir.reading, t))
    }

    /** Codex r1: con la hora, un reloj que se atrasa un minuto dejaba «Agregar» apagado hasta reabrir. */
    @Test
    fun `si el reloj se atrasa, una lectura nueva se ofrece igual`() {
        val alAbrir = lectura(t)
        val nueva = estable(t - 60_000, kg = "0.500")
        assertSame(nueva, nueva.vigente(alAbrir, t - 59_900))
    }

    @Test
    fun `una lectura inestable vieja tampoco se queda en pantalla`() {
        val estado = ScaleConnectionState.Unstable("Rhino", lectura(t).copy(stable = false))
        assertEquals(ScaleConnectionState.Ready("Rhino"), estado.vigente(null, t + DEFAULT_SCALE_READING_MAX_AGE_MILLIS + 1))
        assertSame(estado, estado.vigente(null, t + 1))
    }

    @Test
    fun `una lectura del futuro (reloj movido) no cuenta`() {
        assertEquals(ScaleConnectionState.Ready("Rhino"), estable(t + 5_000).vigente(null, t + 1_000))
    }

    /** Codex r1: «Agregar» y F12 vuelven a preguntar al tocarse; justo al caducar ya no hay peso. */
    @Test
    fun `el peso para agregar se pregunta en el instante del toque`() {
        val estado = estable(t)
        assertEquals("0.435", estado.pesoEstableVigente(null, t + DEFAULT_SCALE_READING_MAX_AGE_MILLIS)?.netKg)
        assertNull(estado.pesoEstableVigente(null, t + DEFAULT_SCALE_READING_MAX_AGE_MILLIS + 1))
        assertNull("inestable no se agrega", ScaleConnectionState.Unstable("Rhino", lectura(t).copy(stable = false)).pesoEstableVigente(null, t))
        assertNull("la del producto anterior no se agrega", estado.pesoEstableVigente(estado.reading, t))
    }

    @Test
    fun `los estados sin lectura no cambian`() {
        listOf(
            ScaleConnectionState.NotConfigured,
            ScaleConnectionState.Connecting("Rhino"),
            ScaleConnectionState.Ready("Rhino"),
            ScaleConnectionState.Problem("Rhino", "sin cable"),
        ).forEach { assertSame(it, it.vigente(null, t + 60_000)) }
    }

    // hz:a9657299:D1: la fila de «Repetir»; la pieza anterior sigue en el plato cuando se abre la ventana siguiente.

    @Test
    fun `la pieza que se acaba de agregar no se ofrece otra vez mientras siga en el plato`() {
        val plato = PlatoPorCambiar(0.85)
        listOf(0L, 250L, 1_750L, 3_600L).forEach { assertEquals(ScaleConnectionState.Ready("Rhino"), plato.filtra(estable(t + it, "0.850"))) }
        // auditoría r2: la Rhino brinca hasta 5 g con la pieza quieta, y un golpe a la mesa la vuelve inestable un instante
        assertEquals(ScaleConnectionState.Ready("Rhino"), plato.filtra(estable(t + 3_700, "0.852")))
        assertEquals(ScaleConnectionState.Ready("Rhino"), plato.filtra(ScaleConnectionState.Unstable("Rhino", lectura(t + 3_750, "0.850"))))
        assertEquals(ScaleConnectionState.Ready("Rhino"), plato.filtra(estable(t + 3_800, "0.845")))
        val otra = estable(t + 3_850, "0.500")
        assertSame("la siguiente sí", otra, plato.filtra(otra))
    }

    @Test
    fun `una pieza que pesa lo mismo se ofrece si el plato se movio o se quedo vacio`() {
        val movido = PlatoPorCambiar(0.85)
        movido.filtra(estable(t, "0.850"))
        movido.filtra(ScaleConnectionState.Unstable("Rhino", lectura(t + 250, "0.410")))
        val igual = estable(t + 500, "0.850")
        assertSame(igual, movido.filtra(igual))

        val vacio = PlatoPorCambiar(0.85) // el plato vacío no manda tramas: sólo se nota el hueco
        vacio.filtra(estable(t, "0.850"))
        val despues = estable(t + DEFAULT_SCALE_READING_MAX_AGE_MILLIS + 1, "0.850")
        assertSame(despues, vacio.filtra(despues))
    }

    /** Auditoría r2: girar la tableta reconecta la báscula; la primera trama después sigue siendo la pieza anterior. */
    @Test
    fun `reconectar la bascula no suelta la pieza anterior`() {
        val plato = PlatoPorCambiar(0.85)
        listOf(ScaleConnectionState.NotConfigured, ScaleConnectionState.Connecting("Rhino"), ScaleConnectionState.Ready("Rhino")).forEach { assertSame(it, plato.filtra(it)) }
        assertEquals(ScaleConnectionState.Ready("Rhino"), plato.filtra(estable(t, "0.850")))
    }

    @Test
    fun `sin una pesada anterior no espera nada`() {
        val estado = estable(t, "0.850")
        assertSame(estado, PlatoPorCambiar(null).filtra(estado))
    }
}
