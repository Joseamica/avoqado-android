package com.avoqado.pos.sync
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.PendingPaymentEntity
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.payment.data.*
import com.avoqado.pos.reservations.data.ReservationRepository
import com.avoqado.pos.sync.presentation.QuarantineViewModel
import io.mockk.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class Q15QuarantineOutcomeTest {
 @get:Rule val main=MainDispatcherRule()
 private val cash=mockk<CashPaymentRepository>(relaxed=true);private val sync=mockk<PaymentSyncService>(relaxed=true)
 private fun vm():QuarantineViewModel {
  val storage=mockk<SecureStorage>(relaxed=true);every {storage.userRole} returns "MANAGER";every {storage.venueId} returns "FULLTEST-A"
  val outbox=mockk<SyncOutbox>(relaxed=true);every {outbox.rejectedCount} returns kotlinx.coroutines.flow.MutableStateFlow(0)
  every {outbox.q15ReviewCount} returns kotlinx.coroutines.flow.MutableStateFlow(0)
  every {cash.observarSinConfirmar()} returns flowOf(emptyList())
  return QuarantineViewModel(outbox,storage,sync,mockk<ReservationRepository>(relaxed=true),RoleManager(storage),cash)
 }
 @Test fun confirmacion_retenida_no_dispara_sync_ni_canta_enviado()=runTest {
  coEvery {cash.confirmarQueSeCobro("old")} returns false
  val subject=vm();subject.confirmarCobroInterrumpido("old");advanceUntilIdle()
  verify(exactly=0){sync.syncNow()};assertNull(subject.successMessage.value);assertNotNull(subject.errorMessage.value)
 }
 @Test fun delete_rechazado_no_canta_resuelto_ni_se_pierde_error()=runTest {
  coEvery {sync.dismissFailedPayment("old")} returns false
  val subject=vm();subject.dismissPayment("old");advanceUntilIdle()
  assertNull(subject.successMessage.value);assertTrue(subject.errorMessage.value?.contains("conserva")==true)
 }
 @Test fun resultado_incierto_no_promete_retry_automatico()=runTest {
  coEvery {sync.retryFailedPayment("held")} returns PaymentSyncService.RetryOutcome.StillQueued
  val subject=vm();subject.retryPayment("held");advanceUntilIdle()
  assertNull(subject.successMessage.value);assertTrue(subject.errorMessage.value?.contains("No vuelvas a cobrar")==true)
 }
 @Test fun cuenta_ausente_no_hace_descartable_un_pago_capturado() {
  val hint=vm().resolutionHint("ORDER_NOT_FOUND","PAY_CASH")
  assertTrue(hint.contains("No vuelvas a cobrar"));assertFalse(hint.contains("No requiere acción"))
 }
 @Test fun cortesia_no_confirmada_conserva_motivo_local_y_no_promete_que_vuelva_el_servidor() {
  assertEquals(CortesiaPersistida.AVISO,vm().detalleRechazo(CortesiaPersistida.AVISO))
 }
 @Test fun fila_failed_de_cortesia_muestra_el_motivo_persistido() {
  val payment=PendingPaymentEntity(id="c000000000000000000000001",venueId="FULLTEST-A",staffId="staff",amountCents=0,
   tipCents=0,method="CASH",paymentType="ORDER",syncStatus="FAILED",lastError=CortesiaPersistida.AVISO)
  assertEquals(CortesiaPersistida.AVISO,vm().paymentResolutionHint(payment))
 }
 @Test fun reintento_rechazado_de_cortesia_conserva_motivo_y_no_canta_exito()=runTest {
  coEvery {sync.retryFailedPayment("held")} returns PaymentSyncService.RetryOutcome.Rejected(CortesiaPersistida.AVISO)
  val subject=vm();subject.retryPayment("held");advanceUntilIdle()
  assertEquals(CortesiaPersistida.AVISO,subject.errorMessage.value);assertNull(subject.successMessage.value)
 }
 @Test fun errores_locales_desconocidos_o_avisos_alterados_no_se_imprimen_crudos() {
  val fallback="El cobro no logró confirmarse. Conserva el efectivo registrado y reintenta cuando el servidor esté disponible."
  for(error in listOf("<b>privado</b>\u0000",CortesiaPersistida.AVISO+" privado","prefijo "+CortesiaPersistida.AVISO,
   CortesiaPersistida.AVISO.lowercase()," "+CortesiaPersistida.AVISO)) {
   assertEquals(fallback,vm().detalleRechazo(error))
  }
 }
 /** hz:nube0000:na6aaa61: el efectivo ya se recibió; «elige a otra y vuelve a cobrar» es para quien está cobrando, no para quien revisa. */
 @Test fun `un vendedor dado de baja en un cobro guardado no pide volver a cobrar`() {
  val hint=vm().detalleRechazo("Error 400: {\"message\":\"Staff cmt1 is not assigned to venue cmt2 or is inactive\"}")
  assertEquals("La persona a cuyo nombre iba ya no está activa en esta sucursal.",hint)
 }
 @Test fun detalle400_conserva_causa_real_sin_json_html_ni_controles() {
  val hint=vm().detalleRechazo("Error 400: {\"message\":\"<b>No se puede pagar una cuenta cancelada</b>\\u0000\",\"stack\":\"interno\"}")
  assertTrue(hint.contains("No se puede pagar una cuenta cancelada"))
  assertFalse(hint.contains("<b>"));assertFalse(hint.contains("stack"));assertFalse(hint.contains('\u0000'))
 }
 @Test fun importes40100_40300_40400_en_cuerpo400_no_cambian_el_codigo_http() {
  for(amount in listOf(40100,40300,40400)) {
   val cause="Payment amount (0) is less than remaining balance ($amount)"
   for(prefix in listOf("Error 400:","Order recreate failed (400):")) {
    val hint=vm().detalleRechazo("$prefix {\"message\":\"$cause\"}")
    assertTrue(hint,hint.contains(cause))
   }
  }
 }
 // hz:ddfcd1d0:D5 (full-testing en la D3, F1): el cobro que llegó con las ventas apagadas no manda a revisar el rol.
 @Test fun rechazo403_por_ventas_apagadas_dice_como_recuperarlo_y_no_habla_del_rol() {
  val hint=vm().detalleRechazo("Error 403: {\"message\":\"La sucursal \\\"Centro\\\" no está habilitada para registrar ventas\",\"code\":\"VENUE_SALES_DISABLED\",\"errorName\":\"Error\"}")
  assertTrue(hint,hint.contains("ventas apagadas"));assertTrue(hint,hint.contains("Reintentar"))
  assertFalse(hint,hint.contains("permiso"));assertFalse(hint,hint.contains("rol"))
 }
 @Test fun rechazo403_que_solo_menciona_el_codigo_en_su_mensaje_sigue_siendo_de_permiso() {
  val hint=vm().detalleRechazo("Error 403: {\"message\":\"VENUE_SALES_DISABLED\",\"required\":\"payments:create\"}")
  assertTrue(hint,hint.contains("no tenía permiso"))
 }
 @Test fun codigos401_403_404_reales_con400_en_cuerpo_conservan_su_guia() {
  for((code,message) in listOf(401 to "La sesión expiró",403 to "no tenía permiso",404 to "ya no existe")) {
   val hint=vm().detalleRechazo("Error $code: {\"message\":\"Folio400\"}")
   assertTrue(hint,hint.contains(message))
  }
 }
 // hz:d4a69b04:D3: con la hoja abierta, el SERVIDOR rechaza después del toque y la hoja decía «No hay operaciones pendientes».
 private val rechazados=kotlinx.coroutines.flow.MutableStateFlow(0)
 private val rechazado=PendingPaymentEntity(id="old",venueId="FULLTEST-A",staffId="staff",amountCents=5000,tipCents=0,method="CASH",
  paymentType="FAST",syncStatus="FAILED",lastError="Error 400: {}")
 private fun rechazadosEnElAparato(vararg filas:PendingPaymentEntity) {
  every {sync.failedCount} returns rechazados
  coEvery {sync.failedPayments()} returns filas.toList();coEvery {sync.retenidasSinOtraVista()} returns emptyList()
  coEvery {sync.pendientesDeOtrasSucursales(any())} returns emptyList();rechazados.value=filas.size
 }
 @Test fun un_si_se_cobro_que_el_servidor_rechaza_sale_sin_cerrar_la_hoja()=runTest {
  rechazadosEnElAparato();coEvery {cash.confirmarQueSeCobro("old")} returns true
  val subject=vm();backgroundScope.launch {subject.alCambiarLoPorRevisar(subject::load)}
  subject.confirmarCobroInterrumpido("old");runCurrent()
  verify {sync.syncNow()};assertTrue(subject.failedPayments.value.isEmpty())
  rechazadosEnElAparato(rechazado);runCurrent()
  assertEquals(listOf("old"),subject.failedPayments.value.map {it.id})
 }
 @Test fun durante_un_reintento_la_tarjeta_no_se_va()=runTest {
  rechazadosEnElAparato(rechazado);val desenlace=kotlinx.coroutines.CompletableDeferred<PaymentSyncService.RetryOutcome>()
  coEvery {sync.retryFailedPayment("old")} coAnswers {desenlace.await()}
  val subject=vm();backgroundScope.launch {subject.alCambiarLoPorRevisar(subject::load)};runCurrent()
  subject.retryPayment("old");runCurrent()
  rechazadosEnElAparato();runCurrent()
  assertEquals("sigue a la vista mientras contesta el servidor",listOf("old"),subject.failedPayments.value.map {it.id})
  desenlace.complete(PaymentSyncService.RetryOutcome.Applied);runCurrent()
  assertTrue(subject.failedPayments.value.isEmpty());assertEquals("Cobro sincronizado",subject.successMessage.value)
 }
}
