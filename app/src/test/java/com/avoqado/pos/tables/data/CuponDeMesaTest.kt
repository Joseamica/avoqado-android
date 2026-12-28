package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import io.mockk.*
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * hz:9520ac8a:D2 · «Cupón» en la cuenta de MESAS. Desde hz:3f9045b4:D2 el descuento con cupón no sale en la lista: se teclea su código.
 * - Sólo en línea: el cupón se valida contra el contador de usos del SERVIDOR. Nunca se encola (ni con la red caída a media llamada).
 * - El código viaja limpio (sin espacios y en mayúsculas), como lo guarda el SERVIDOR.
 * - Sin red o en una cuenta abierta sin red, la pantalla lo dice ANTES de tocar la red, con el mismo texto de «Cupones» de Cobrar.
 */
class CuponDeMesaTest {
    private val coloresDeMesa = com.avoqado.pos.tables.data.coloresDeMesaEnMemoria()
    private val venue = "venue-d2"

    private class Mundo(val repo: TableServiceRepository, val api: ApiService, val outbox: SyncOutbox)

    private fun mundo(): Mundo {
        val api = mockk<ApiService>()
        val outbox = mockk<SyncOutbox>(relaxed = true)
        val repo = TableServiceRepository(
            api, PayloadCache(mockk<CachedPayloadDao>(relaxed = true)), outbox, TableSession(), mockk(relaxed = true), mockk(relaxed = true),
            coloresDeMesa,
        )
        return Mundo(repo, api, outbox)
    }

    @Test fun `en linea manda el codigo limpio a la cuenta y no encola nada`() = runTest {
        val m = mundo()
        val cuerpo = slot<ApplyOrderCouponRequest>()
        coEvery { m.api.applyOrderCoupon(venue, "orden-1", capture(cuerpo)) } returns SimpleSuccessResponse(success = true)
        assertTrue(m.repo.applyOrderCoupon(venue, "orden-1", "  cumple20 ").isSuccess)
        assertEquals(ApplyOrderCouponRequest("CUMPLE20"), cuerpo.captured)
        coVerify(exactly = 0) { m.outbox.enqueue(any(), any(), any(), any()) }
    }

    @Test fun `P1 la red cae a media llamada - falla y NO se encola (el cupon es solo en linea)`() = runTest {
        val m = mundo()
        coEvery { m.api.applyOrderCoupon(any(), any(), any()) } throws java.net.SocketTimeoutException("sin respuesta")
        val r = m.repo.applyOrderCoupon(venue, "orden-1", "CUMPLE20")
        assertTrue(r.isFailure)
        assertTrue(m.repo.esFalloDeRed(r.exceptionOrNull()!!))
        coVerify(exactly = 0) { m.outbox.enqueue(any(), any(), any(), any()) }
    }

    @Test fun `un rechazo del SERVIDOR sube tal cual y no se encola`() = runTest {
        val m = mundo()
        coEvery { m.api.applyOrderCoupon(any(), any(), any()) } throws
            retrofit2.HttpException(retrofit2.Response.error<Any>(400, """{"success":false,"error":"Este cupón ya venció."}""".toResponseBody()))
        val r = m.repo.applyOrderCoupon(venue, "orden-1", "VIEJO")
        assertTrue(r.isFailure)
        assertEquals("Este cupón ya venció.", com.avoqado.pos.core.data.network.ServerErrorText.humanize(r.exceptionOrNull(), "x"))
        coVerify(exactly = 0) { m.outbox.enqueue(any(), any(), any(), any()) }
    }

    private fun fuente(ruta: String): String {
        val path = "src/main/java/com/avoqado/pos/tables/presentation/$ruta"
        return listOf(File(path), File("app/$path")).first { it.exists() }.readText()
    }

    private fun cupon() = fuente("TableOrderViewModel.kt").substringAfter("fun applyCoupon(").substringBefore("\n    }\n")

    /**
     * Permisos 4e-5 (hz:1c2e2347:D7): lo que el cupón revisa antes de salir vive en `cuentaSinPendientes`, que comparte con la cortesía y el
     * cobro por servicio con el PIN de un gerente. El cupón la corre ANTES de tocar la red y le pasa sus propios textos.
     */
    private fun revisionDelCupon(): String {
        val cupon = cupon().replace(Regex("""\s+"""), " ")
        val revisa = cupon.indexOf("if (!cuentaSinPendientes(vId, session, AvisosDePendientes(com.avoqado.pos.pos.data.CUPON_SIN_RED_AL_VALIDAR, " +
            "CUPON_CON_CAMBIOS_POR_SUBIR, CUPON_CON_COBRO_ABIERTO, CUPON_CON_EFECTIVO_POR_REVISAR))) return@gesto")
        assertTrue("el cupón sale sin revisar la cuenta", revisa in 0 until cupon.indexOf("repository.applyOrderCoupon("))
        return fuente("TableOrderViewModel.kt").substringAfter("private suspend fun cuentaSinPendientes(").substringBefore("\n    }\n")
    }

    @Test fun `sin red o en cuenta abierta sin red - avisa antes de tocar la red con el texto de Cupones de Cobrar`() {
        val cuerpo = revisionDelCupon()
        assertTrue(cuerpo.contains("if (!connectivityMonitor.isConnected.value || session.isProvisional) { showSinRed(avisos.sinRed); return false }"))
        assertTrue(cuerpo.contains("bloqueoDeSaldo("))
    }

    @Test fun `Codex r1 3 - con cambios o cobros de la cuenta por subir no se adelanta a la cola`() {
        val cuerpo = revisionDelCupon()
        val cola = cuerpo.indexOf("syncOutbox.filasSinResolverDeLaOrden(vId, idsEnLaCola(session))")
        val cobros = cuerpo.indexOf("cobrosEnColaDeCobros(session)")
        val sigue = cuerpo.indexOf("return true")
        assertTrue(cola in 0 until sigue && cobros in 0 until sigue)
        assertTrue(cuerpo.contains("showError(avisos.porSubir)"))
        // si no se pudo leer la cola, tampoco se adelanta
        assertTrue(cuerpo.contains("catch (_: Exception) { null }"))
        assertTrue(cuerpo.contains("val porSubir = filas == null ||"))
    }

    @Test fun `la ventana de Descuentos de la mesa ofrece Cupon con su campo y Aplicar cupon`() {
        val source = fuente("TableOrderScreen.kt")
        assertTrue(source.contains("\"Aplicar cupón\""))
        assertTrue(source.contains("viewModel.applyCoupon("))
        // Codex r2 #5: con red lenta dice que está validando y no deja mandar otro
        assertTrue(source.contains("Text(if (aplicandoCupon) \"Validando cupón…\" else \"Cupón\")"))
        assertTrue(source.contains("enabled = !aplicandoCupon"))
    }

    @Test fun `Codex r2 1 2 5 - no se adelanta a un cambio en camino ni a otro cupon, y una fila rechazada no lo frena`() {
        val cuerpo = revisionDelCupon()
        assertTrue(cuerpo.contains("if (hayMutacionEnVuelo) { showError(avisos.porSubir); return false }"))
        assertTrue(cuerpo.contains("filas.any { it.estado != SyncIntentEntity.STATUS_REJECTED"))
        val cupon = cupon()
        assertTrue(cupon.indexOf("if (_aplicandoCupon.value) { showError(CUPON_CON_CAMBIOS_POR_SUBIR); return }") in
            0 until cupon.indexOf("_aplicandoCupon.value = true"))
        assertTrue(cupon.contains("_aplicandoCupon.value = false"))
    }

    @Test fun `Codex r3 2 3 - un efectivo rechazado frena el cupon, y se revisa otra vez lo que esta en camino justo antes de enviar`() {
        val cuerpo = revisionDelCupon()
        assertTrue(cuerpo.contains("it.estado != SyncIntentEntity.STATUS_REJECTED || it.tipo == SyncIntentTypes.PAY_CASH || it.requiereRevision"))
        // Codex r4 #3: con un efectivo por revisar, el aviso dice que lo resuelve un gerente (esperar no lo arregla)
        assertTrue(cuerpo.indexOf("showError(avisos.porRevisar)") in 0 until cuerpo.indexOf("return true"))
        // la última revisión antes de `mutar` es la de lo que está en camino, después de toda lectura que suspende
        val ultima = cuerpo.indexOf("if (porSubir || cobrosPorSubir || hayMutacionEnVuelo)")
        assertTrue(ultima > cuerpo.indexOf("val cobros = cobrosEnColaDeCobros(session)"))
        assertEquals("de ahí a mandarlo ya no hay nada que suspenda", "return true", cuerpo.substring(ultima).substringAfter("\n").trim())
    }

    @Test fun `Codex r4 1 - mientras un cupon se valida no sale otro descuento de la cuenta (ni del catalogo, ni manual, ni cortesia)`() {
        val vm = fuente("TableOrderViewModel.kt")
        for (firma in listOf("fun compWholeCheck(", "fun applyDiscount(", "fun applyManualDiscount(")) {
            val cuerpo = vm.substringAfter(firma).substringBefore("\n    }\n")
            assertTrue(firma, cuerpo.contains("if (_aplicandoCupon.value) { showError(CUPON_VALIDANDOSE); return }"))
        }
        val pantalla = fuente("TableOrderScreen.kt")
        // hz:39c8d06e:D2: el renglón también se apaga mientras otro descuento va en camino; con cupón sigue apagado.
        assertTrue(pantalla.contains("botonDelDescuento(d.id, enLaCola, enCurso, aplicandoCupon)"))
        fun libre(enCurso: String?, cupon: Boolean) = com.avoqado.pos.tables.domain.botonDelDescuento("d1", emptySet(), enCurso, cupon).second
        assertTrue(libre(enCurso = null, cupon = false))
        assertFalse(libre(enCurso = null, cupon = true))
        assertFalse(libre(enCurso = "d2", cupon = false))
        assertTrue(pantalla.contains(".clickable(enabled = libre) { onApply(d.id) }"))
    }

    @Test fun `Codex r5 1 - todo cambio de la cuenta pasa por mutarCuenta y se rechaza mientras el cupon se valida, menos el propio cupon`() {
        val vm = fuente("TableOrderViewModel.kt")
        val puerta = vm.substringAfter("private suspend fun <T> mutarCuenta(").substringBefore("\n    }\n")
        assertTrue(puerta.contains("if (_aplicandoCupon.value && !pasaConCupon) return Result.failure(IllegalStateException(CUPON_VALIDANDOSE))"))
        assertTrue(vm.contains("mutarCuenta(vId, session, pasaConCupon = true, pasaConDinero = true) {\n                    mutar { repository.applyOrderCoupon("))
        // Codex r6 #1: sólo pasan el cupón y la ronda (ya guardada en la cola; sube la cuenta). Nada más se salta el freno.
        assertEquals(3, Regex("pasaConCupon = true").findAll(vm).count())
        assertEquals(2, Regex("""mutarCuenta\(vId, session, revisarSaldo = false, pasaConCupon = true\) \{ mutar \{ repository\.addRound\(""").findAll(vm).count())
        // Los cambios de la cuenta de esta pantalla (cortesía de renglón, separar, descuentos…) entran por mutarCuenta: un `mutar {` suelto
        // sólo existe dentro de un mutarCuenta. Los comentarios de en medio no cuentan, y cambiar SÓLO el tipo no es un `mutar` (hz:0dc01bdd:D1).
        val codigo = vm.lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        val mutaciones = Regex("""mutar \{""").findAll(codigo).count()
        val dentroDePuerta = Regex("""mutarCuenta\([^\n]*\{\s*(?:\n\s*)?(?:if \(soloElTipo\) guardar\(\) else )?mutar \{""").findAll(codigo).count()
        assertEquals(mutaciones, dentroDePuerta)
    }

    @Test fun `Codex r6 2 - el cobro no arranca con un cupon validandose y el cupon no sale con el cobro preparandose o abierto`() {
        val vm = fuente("TableOrderViewModel.kt")
        val pagar = vm.substringAfter("suspend fun preparePagar(saldoConfirmadoCents: Int? = null): Boolean {").substringBefore("\n    }\n")
        assertTrue(pagar.trimStart().startsWith("if (_aplicandoCupon.value) { showBlockedReason(CUPON_VALIDANDOSE); return false }"))
        assertTrue(pagar.contains("preparandoCobro++") && pagar.contains("preparandoCobro--"))
        assertTrue(revisionDelCupon().contains("if (preparandoCobro > 0 || cobroDeLaMesa.abierto) { showError(avisos.conCobro); return false }"))
        // «Dividir la cuenta» pasa por el mismo preparePagar
        assertTrue(vm.substringAfter("suspend fun preparePagar(openSplit: Boolean): Boolean {").substringBefore("\n    }\n").contains("val ok = preparePagar()"))
    }

    @Test fun `Codex r7 2 - el freno se suelta al contestar el SERVIDOR, antes del refresco del plano`() {
        val cupon = fuente("TableOrderViewModel.kt").substringAfter("fun applyCoupon(").substringBefore("\n    }\n")
        val suelta = cupon.indexOf("_aplicandoCupon.value = false\n                resultado.fold(")
        assertTrue(suelta in 0 until cupon.indexOf("repository.refresh(vId)"))
    }

    @Test fun `visto en la D3 - el campo del cupon no pasa lo tecleado por uppercase (se comia letras), el teclado escribe en mayusculas`() {
        val mesa = fuente("TableOrderScreen.kt")
        assertFalse(mesa.contains("codigoDelCupon = it.uppercase()"))
        assertTrue(mesa.contains("capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Characters"))
        val path = "src/main/java/com/avoqado/pos/pos/presentation/checkout/ShortcutsGridView.kt"
        val cobrar = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        assertFalse(cobrar.contains("couponCode = it.uppercase()"))
    }
}
