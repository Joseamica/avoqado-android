package com.avoqado.pos.sync
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.*
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.sync.presentation.HistorialDelCobroViewModel
import com.avoqado.pos.sync.presentation.RevisionParaQuienNoRevisa
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class Q15HistorialViewModelTest {
    @get:Rule val main=MainDispatcherRule()
    private val dao=mockk<PendingPaymentDao>(relaxed=true)
    private val storage=mockk<SecureStorage>(relaxed=true)
    private val session=mockk<TableSession>(relaxed=true)
    private val staff=mockk<com.avoqado.pos.pos.data.StaffRepository>(relaxed=true)
    @Before fun personalPorDefecto() { coEvery { staff.getActiveStaff(any()) } returns Result.success(emptyList()) }
    private var venue="FULLTEST-A";private var role="MANAGER";private var epoch=1L
    private fun row(id:String,reason:String="DIFERENCIA_DE_COBRO",state:String="SYNCED")=RevisionDelCobroRecord("PAYMENT",id,"FULLTEST-A",state,"capture",null,null,reason,10,null,null,null,"o1")
    private fun vm():HistorialDelCobroViewModel {
        every { storage.venueId } answers { venue };every { storage.userId } returns "staff";every { storage.userRole } answers { role }
        every { session.contextoActual() } answers { epoch }
        return HistorialDelCobroViewModel(dao,storage,RoleManager(storage),session,staff)
    }
    @Test fun pagina_y_cursor_conservan_total_y_no_cargan_todo()=runTest {
        coEvery { dao.contarRevisionesQ15("FULLTEST-A",false,"") } returns 121
        coEvery { dao.paginaRevisionesQ15("FULLTEST-A",false,"",null,null,null) } returns (0..49).map { row("p$it") }
        coEvery { dao.paginaRevisionesQ15("FULLTEST-A",false,"",10,"PAYMENT","p49") } returns (50..99).map { row("p$it") }
        val subject=vm();subject.cargar();advanceUntilIdle()
        assertEquals(121,subject.total.value);assertEquals(50,subject.filas.value.size)
        subject.cargarMas();advanceUntilIdle();assertEquals(100,subject.filas.value.size);assertEquals(121,subject.total.value)
        coVerify(exactly=1) { dao.paginaRevisionesQ15("FULLTEST-A",false,"",10,"PAYMENT","p49") }
    }
    @Test fun cajero_no_lee_historia_ni_marca_revisado()=runTest {
        role="CASHIER";val subject=vm();subject.cargar();subject.marcarRevisado(row("p1"));advanceUntilIdle()
        assertTrue(subject.filas.value.isEmpty())
        coVerify(exactly=0) { dao.paginaRevisionesQ15(any(),any(),any(),any(),any(),any()) }
        coVerify(exactly=0) { dao.revisarPagoQ15(any(),any(),any(),any(),any()) }
    }
    @Test fun gerente_revisa_aplicado_sin_delete_retry_ni_price_release()=runTest {
        val r=row("p1")
        coEvery { dao.contarRevisionesQ15(any(),any(),any()) } returns 1
        coEvery { dao.paginaRevisionesQ15(any(),any(),any(),any(),any(),any()) } returns listOf(r)
        coEvery { dao.revisarPagoQ15("FULLTEST-A","p1","staff","MANAGER",any()) } returns 1
        val subject=vm();subject.cargar();advanceUntilIdle();subject.marcarRevisado(r);advanceUntilIdle()
        coVerify(exactly=1) { dao.revisarPagoQ15("FULLTEST-A","p1","staff","MANAGER",any()) }
        subject.marcarRevisado(row("p2","PRICE_PROOF_PENDING","PENDING"));advanceUntilIdle()
        coVerify(exactly=0) { dao.revisarPagoQ15(any(),"p2",any(),any(),any()) }
        coVerify(exactly=0) { dao.deleteFailed(any()) };coVerify(exactly=0) { dao.retryFailed(any()) }
    }
    @Test fun respuesta_vieja_tras_cambio_sesion_no_publica_filas_del_otro_venue()=runTest {
        val deferred=CompletableDeferred<List<RevisionDelCobroRecord>>()
        coEvery { dao.contarRevisionesQ15(any(),any(),any()) } returns 1
        coEvery { dao.paginaRevisionesQ15(any(),any(),any(),any(),any(),any()) } coAnswers { deferred.await() }
        val subject=vm();subject.cargar();runCurrent();venue="FULLTEST-B";epoch=2
        deferred.complete(listOf(row("p1")));advanceUntilIdle()
        assertTrue(subject.filas.value.isEmpty());assertEquals(0,subject.total.value)
        subject.marcarRevisado(row("p1"));advanceUntilIdle()
        coVerify(exactly=0) { dao.revisarPagoQ15(any(),any(),any(),any(),any()) }
    }
    @Test fun filtro_nuevo_descarta_lectura_anterior_y_reinicia_cursor()=runTest {
        val first=CompletableDeferred<List<RevisionDelCobroRecord>>()
        coEvery { dao.contarRevisionesQ15(any(),any(),any()) } returns 1
        coEvery { dao.paginaRevisionesQ15("FULLTEST-A",false,"",null,null,null) } coAnswers { first.await() }
        coEvery { dao.paginaRevisionesQ15("FULLTEST-A",true,"folio",null,null,null) } returns listOf(row("actual"))
        val subject=vm();subject.cargar();runCurrent();subject.cambiarFiltro(true,"folio");runCurrent()
        first.complete(listOf(row("vieja")));advanceUntilIdle()
        assertEquals(listOf("actual"),subject.filas.value.map { it.id })
    }
    // hz:52819893:D9 (Codex r3 #3): lo que el SERVIDOR rechazó (la cola lo retuvo con su motivo) no tiene resultado «Sin confirmar».
    @Test fun d9_el_detalle_de_un_cobro_rechazado_por_el_servidor_dice_que_no_se_registro() {
        for(motivo in listOf(com.avoqado.pos.payment.data.ConciliacionDelCobro.CUENTA_CAMBIO,com.avoqado.pos.payment.data.ConciliacionDelCobro.CUENTA_YA_PAGADA)) {
            val detail=vm().detalle(row("p1",reason=motivo,state="FAILED"))
            assertTrue(motivo,detail.contains("Importe del servidor: no se registró"))
            assertFalse(motivo,detail.any {it.startsWith("Primer resultado")})
            assertTrue(vm().rechazadoPorElServidor(row("p1",reason=motivo,state="FAILED")))
        }
        // Cualquier otro motivo conserva su «Primer resultado».
        assertTrue(vm().detalle(row("p1",state="FAILED")).any {it.startsWith("Primer resultado")})
        assertFalse(vm().rechazadoPorElServidor(row("p1",state="FAILED")))
    }
    @Test fun detalle_usa_evidencia_original_y_resultado_no_saldo_o_change() {
        val capture=com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(com.avoqado.pos.payment.data.CapturaDelCobro("FULLTEST-A","p1","o1",10005,500,changeCents=12345))
        val r=row("p1").copy(q15CaptureJson=capture,q15InitialResultJson="""{"paymentId":"sp1","amountCents":9505,"tipCents":1000}""",q15ResultJson="""{"paymentId":"sp1","amountCents":9505,"tipCents":1000}""")
        val detail=vm().detalle(r)
        assertTrue(detail.any {it.contains("100.05") && it.contains("5.00")})
        assertTrue(detail.any {it.contains("95.05") && it.contains("10.00")})
        assertFalse(detail.any {it.contains("123.45")})
    }
    // Q16/C2: el gerente VE cuánto se cobró y cuánto dice el servidor (mismo texto en iOS).
    @Test fun detalle_muestra_total_al_cobrar_y_total_en_el_servidor_si_el_precio_cambio() {
        val capture=com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(com.avoqado.pos.payment.data.CapturaDelCobro("FULLTEST-A","p1",null,10000,500))
        val resultado="""{"paymentId":"sp1","orderId":"o1","amountCents":10000,"tipCents":500,"camposDiferentes":["totalDeLaOrden"],"camposNoComprobados":[],"totalAlCobrarCents":10000,"totalEnElServidorCents":12000}"""
        val detail=vm().detalle(row("p1").copy(q15CaptureJson=capture,q15InitialResultJson=resultado,q15ResultJson=resultado))
        assertTrue(detail.toString(),detail.contains("Total al cobrar $100.00 · total en el servidor $120.00"))
        assertTrue(detail.toString(),detail.contains("Campos distintos: total de la orden"))
        val igual=vm().detalle(row("p1").copy(q15CaptureJson=capture,q15ResultJson="""{"paymentId":"sp1","amountCents":10000,"tipCents":500}"""))
        assertFalse(igual.any { it.startsWith("Total al cobrar") })
    }
    // Mesa sin red (19-oct, Codex r2): el gerente ve el saldo esperado contra el del servidor y cuánto se cobró de más (igual iOS).
    @Test fun detalle_muestra_saldo_de_la_mesa_y_lo_cobrado_de_mas() {
        val capture=com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(com.avoqado.pos.payment.data.CapturaDelCobro("FULLTEST-A","p1",null,10000,0,localOrderId="L",restanteEsperadoCents=0))
        val resultado="""{"paymentId":"sp1","orderId":"o1","amountCents":10000,"tipCents":0,"camposDiferentes":["saldoDeLaMesa"],"camposNoComprobados":[],"saldoEsperadoCents":0,"saldoEnElServidorCents":0,"cobradoDeMasCents":2000}"""
        val detail=vm().detalle(row("p1").copy(q15CaptureJson=capture,q15InitialResultJson=resultado,q15ResultJson=resultado))
        assertTrue(detail.toString(),detail.contains("Saldo esperado $0.00 · saldo en el servidor $0.00"))
        assertTrue(detail.toString(),detail.contains("Se cobró de más: $20.00"))
        assertTrue(detail.toString(),detail.contains("Campos distintos: saldo de la mesa"))
    }
    // D12 (Codex r1 #1): la cuenta cobrada con la copia que creció en otra caja; el gerente ve cuánto quedó debiendo.
    @Test fun `D12 detalle dice cuanto quedo debiendo la cuenta`() {
        val capture=com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(com.avoqado.pos.payment.data.CapturaDelCobro("FULLTEST-A","p1","o1",10000,0,restanteEsperadoCents=0))
        val resultado="""{"paymentId":"sp1","orderId":"o1","amountCents":10000,"tipCents":0,"camposDiferentes":["saldoDeLaCuenta"],"camposNoComprobados":[],"saldoEsperadoCents":0,"saldoEnElServidorCents":20000}"""
        val detail=vm().detalle(row("p1").copy(q15CaptureJson=capture,q15InitialResultJson=resultado,q15ResultJson=resultado))
        assertTrue(detail.toString(),detail.contains("Campos distintos: saldo de la cuenta"))
        assertTrue(detail.toString(),detail.contains("Saldo esperado $0.00 · saldo en el servidor $200.00"))
        assertTrue(detail.toString(),detail.contains("La cuenta quedó debiendo $200.00"))
    }
    // Ronda 1 (Important #1): la MESA cobrada por partes espera un saldo > 0; el detalle da los dos saldos y no dice «debiendo».
    @Test fun `D12 detalle de una mesa con saldo distinto no dice debiendo`() {
        val capture=com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(com.avoqado.pos.payment.data.CapturaDelCobro("FULLTEST-A","p1",null,10000,0,localOrderId="L",restanteEsperadoCents=20000))
        val resultado="""{"paymentId":"sp1","orderId":"o1","amountCents":10000,"tipCents":0,"camposDiferentes":["saldoDeLaMesa"],"camposNoComprobados":[],"saldoEsperadoCents":20000,"saldoEnElServidorCents":25000}"""
        val detail=vm().detalle(row("p1").copy(q15CaptureJson=capture,q15InitialResultJson=resultado,q15ResultJson=resultado))
        assertTrue(detail.toString(),detail.contains("Saldo esperado $200.00 · saldo en el servidor $250.00"))
        assertFalse(detail.toString(),detail.any { it.contains("debiendo") })
    }
    @Test fun detalle_legacy_o_campo_ausente_nunca_muestra_cero_como_prueba() {
        val r=row("p1").copy(q15CaptureJson=null,q15ResultJson="""{"paymentId":"sp1"}""")
        val detail=vm().detalle(r)
        assertTrue(detail.any {it.contains("Captura original: sin evidencia")})
        assertTrue(detail.any {it.contains("Sin confirmar")})
        assertFalse(detail.any {it.contains("$0.00")})
    }
    // 16-oct (guías): el gerente veía «Método original: CASH · reparto FULLPAYMENT · tipo Sin confirmar · versión Sin confirmar»,
    // «Revisado por cmv5dvge…» y el folio en UUID. Mismos textos que iOS.
    @Test fun detalle_dice_metodo_y_reparto_en_espanol_sin_relleno() {
        val capture=com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(com.avoqado.pos.payment.data.CapturaDelCobro(
            "FULLTEST-A","p1","o1",10000,0,splitType="FULLPAYMENT",method="CASH"))
        val r=row("p1").copy(q15CaptureJson=capture,q15ResultJson="""{"paymentId":"sp1","amountCents":10000,"tipCents":0,"method":"CREDIT_CARD","splitType":"EQUALPARTS","tenderTypeId":"tt-1"}""")
        val detail=vm().detalle(r)
        assertTrue(detail.toString(),detail.contains("Método original: Efectivo · cuenta completa"))
        assertTrue(detail.toString(),detail.contains("Método registrado: Tarjeta de crédito · partes iguales · tipo de pago personalizado"))
        assertFalse(detail.toString(),detail.any { it.contains("CASH") || it.contains("FULLPAYMENT") || it.contains("EQUALPARTS") || it.contains("tt-1") })
        assertFalse(detail.toString(),detail.any { it.startsWith("Método") && it.contains("Sin confirmar") })
    }
    @Test fun revisado_por_dice_el_nombre_y_nunca_el_id()=runTest {
        coEvery { staff.getActiveStaff(any()) } returns Result.success(listOf(com.avoqado.pos.pos.data.StaffMember("staff-9","Ana","López")))
        val subject=vm();subject.cargar();advanceUntilIdle()
        assertEquals("Ana López",subject.revisor(row("p1").copy(q15ReviewedBy="staff-9")))
        assertEquals("otro usuario",subject.revisor(row("p1").copy(q15ReviewedBy="cmv5dvge6000ewah0la9zdplv")))
        // Codex r1: la lista se pide de fondo (sin aviso de permisos) y una sola vez, no en cada letra de la búsqueda.
        subject.cambiarFiltro(false,"a");subject.cambiarFiltro(false,"ab");subject.cambiarFiltro(true,"ab");advanceUntilIdle()
        coVerify(exactly=1) { staff.getActiveStaff(true) }
    }
    @Test fun nombres_del_negocio_anterior_no_se_publican_ni_se_quedan()=runTest {
        val tarde=CompletableDeferred<Result<List<com.avoqado.pos.pos.data.StaffMember>>>()
        coEvery { staff.getActiveStaff(any()) } coAnswers { tarde.await() }
        val subject=vm();subject.cargar();runCurrent()
        venue="FULLTEST-B";epoch=2
        tarde.complete(Result.success(listOf(com.avoqado.pos.pos.data.StaffMember("staff-9","Ana","López"))));advanceUntilIdle()
        assertTrue(subject.nombres.value.isEmpty())
        subject.cargar();advanceUntilIdle()
        coVerify(exactly=2) { staff.getActiveStaff(true) } // el negocio nuevo pide SU lista
    }
    @Test fun tipo_de_pago_personalizado_sin_metodo_no_dice_sin_confirmar() {
        val capture=com.avoqado.pos.payment.data.ConciliacionDelCobro.guardarCaptura(com.avoqado.pos.payment.data.CapturaDelCobro(
            "FULLTEST-A","p1","o1",10000,0,splitType="FULLPAYMENT",tenderTypeId="tt-1",tenderRevision=1))
        val detail=vm().detalle(row("p1").copy(q15CaptureJson=capture))
        assertTrue(detail.toString(),detail.contains("Método original: Tipo de pago personalizado · cuenta completa"))
    }
    @Test fun sin_lista_de_personal_no_muestra_el_id()=runTest {
        coEvery { staff.getActiveStaff(any()) } returns Result.failure(java.io.IOException("sin red"))
        val subject=vm();subject.cargar();advanceUntilIdle()
        assertEquals("otro usuario",subject.revisor(row("p1").copy(q15ReviewedBy="staff-9")))
    }
    @Test fun folio_corto_sigue_encontrandose_con_la_busqueda() {
        val id="a1b2c3d4-e5f6-7890-abcd-ef0123456789"
        val folio=vm().folio(row(id))
        assertEquals("a1b2c3d4",folio)
        assertTrue(id.contains(folio)) // la búsqueda es instr(id, texto): lo que se ve, se encuentra
    }
    // Recorrido en la D3 (19-oct): «Folio caf6c0a3 · cuenta caf6c0a3-ecd5-…» repetía el código largo en mostrador.
    @Test fun referencia_no_repite_el_folio_y_la_cuenta_va_corta() {
        val id="caf6c0a3-ecd5-44c9-8fcd-60f32bb83abb"
        assertEquals("Folio caf6c0a3",vm().referencia(row(id).copy(capturedOrderRef=id)))
        assertEquals("Folio caf6c0a3",vm().referencia(row(id).copy(capturedOrderRef=null)))
        assertEquals("Folio caf6c0a3 · cuenta cmvffzy9",vm().referencia(row(id).copy(capturedOrderRef="cmvffzy9b00djwa3zmbgnnfkp")))
    }

    // MARK: - D1/A4 (ensayo 16-nov, `hz:033d44ca:D9`): la mesera sin permiso abría la lista y sólo leía «Un gerente debe revisar este pago.»

    private fun fila(motivo:String="DIFERENCIA_DE_COBRO",resultado:String="")=PorRevisarQ15(motivo,resultado)
    private val deMas25=fila(resultado="""{"camposDiferentes":["saldoDeLaMesa"],"cobradoDeMasCents":2500}""")

    @Test fun D1_sin_permiso_dice_cuanto_se_cobro_de_mas_sin_leer_el_historial()=runTest {
        role="CASHIER"
        every { dao.observarPorRevisarQ15("FULLTEST-A") } returns kotlinx.coroutines.flow.flowOf(listOf(deMas25))
        val subject=vm();subject.cargar();advanceUntilIdle()
        val texto=subject.resumenSinPermiso.value
        assertNotNull(texto)
        assertTrue(texto!!,texto.startsWith("Hay 1 operación por revisar: se cobraron \$25.00 de más"))
        assertTrue(texto,texto.contains("Más › Cambiar usuario"))
        assertTrue("el historial sigue siendo del gerente",subject.filas.value.isEmpty())
        coVerify(exactly=0) { dao.paginaRevisionesQ15(any(),any(),any(),any(),any(),any()) }
    }
    @Test fun D1_codex_r1_2_el_aviso_sigue_a_la_cola_con_la_hoja_abierta()=runTest {
        role="CASHIER"
        val cola=kotlinx.coroutines.flow.MutableStateFlow(listOf(deMas25))
        every { dao.observarPorRevisarQ15("FULLTEST-A") } returns cola
        val subject=vm();subject.cargar();runCurrent()
        assertTrue(subject.resumenSinPermiso.value!!.startsWith("Hay 1 operación"))
        // Sube otro cobro con diferencia mientras la hoja sigue abierta.
        cola.value=listOf(deMas25,fila(resultado="""{"cobradoDeMasCents":1000}"""));runCurrent()
        assertTrue(subject.resumenSinPermiso.value!!,subject.resumenSinPermiso.value!!.startsWith("Hay 2 operaciones por revisar: se cobraron \$35.00 de más"))
        // El gerente las revisó en otra sesión: ya no hay nada.
        cola.value=emptyList();runCurrent()
        assertNull(subject.resumenSinPermiso.value)
        // Cambia la persona del aparato: el aviso de la anterior no se queda.
        cola.value=listOf(deMas25);epoch=2;subject.cargar();runCurrent()
        venue="FULLTEST-B";subject.cargar();runCurrent()
        assertNull("otra sucursal sin filas",subject.resumenSinPermiso.value)
    }
    @Test fun D1_sin_permiso_y_sin_nada_por_revisar_no_inventa_un_pago()=runTest {
        role="CASHIER"
        every { dao.observarPorRevisarQ15("FULLTEST-A") } returns kotlinx.coroutines.flow.flowOf(emptyList())
        val subject=vm();subject.cargar();advanceUntilIdle()
        assertNull(subject.resumenSinPermiso.value)
    }
    @Test fun D1_el_gerente_no_usa_el_resumen()=runTest {
        coEvery { dao.contarRevisionesQ15(any(),any(),any()) } returns 1
        coEvery { dao.paginaRevisionesQ15(any(),any(),any(),any(),any(),any()) } returns listOf(row("p1"))
        val subject=vm();subject.cargar();advanceUntilIdle()
        assertNull(subject.resumenSinPermiso.value)
        verify(exactly=0) { dao.observarPorRevisarQ15(any()) }
    }
    @Test fun D1_textos_para_quien_no_revisa() {
        assertNull(RevisionParaQuienNoRevisa.texto(emptyList()))
        // Codex r1 #1: una ronda retenida por el precio no es un cobro registrado distinto: no se dice «cobro» ni «servidor».
        val ronda=RevisionParaQuienNoRevisa.texto(listOf(fila("PRICE_PROOF_PENDING")))!!
        assertEquals("Hay 1 operación por revisar. Sólo un gerente puede verla y resolverla: avísale para que la revise aquí (Más › Cambiar usuario).",ronda)
        val dos=RevisionParaQuienNoRevisa.texto(listOf(deMas25,fila("PRICE_PROOF_PENDING")))!!
        assertTrue(dos,dos.startsWith("Hay 2 operaciones por revisar: se cobraron \$25.00 de más"))
        assertTrue(dos,dos.contains("las revisa"))
        // Más de las que se leen (tope de 200): la suma no se presenta como total.
        val tope=RevisionParaQuienNoRevisa.texto(List(201) { deMas25 })!!
        assertTrue(tope,tope.startsWith("Hay más de 200 operaciones por revisar: se cobraron \$5,000.00 o más de más"))
        // Basura, vacío o centavos negativos no suman.
        assertNull(RevisionParaQuienNoRevisa.cobradoDeMasCents(""))
        assertNull(RevisionParaQuienNoRevisa.cobradoDeMasCents("no es json"))
        assertNull(RevisionParaQuienNoRevisa.cobradoDeMasCents("""{"cobradoDeMasCents":-5}"""))
        assertNull(RevisionParaQuienNoRevisa.cobradoDeMasCents("""{"cobradoDeMasCents":"25"}"""))
    }
}
