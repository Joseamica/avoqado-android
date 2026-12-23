package com.avoqado.pos.reports

import com.avoqado.pos.reports.data.leerResumenDeVentas
import com.avoqado.pos.reports.data.model.PaymentMethodBreakdown
import com.avoqado.pos.reports.data.model.ReportPeriod
import com.avoqado.pos.reports.data.model.SalesSummaryReport
import org.junit.Assert.assertEquals
import org.junit.Test

class ReportModelsTest {

    // MARK: - SalesSummaryReport

    @Test
    fun `averageTicket divides netSales by transactionCount`() {
        val report = SalesSummaryReport(netSales = 1000.0, transactionCount = 4)
        assertEquals(250.0, report.averageTicket, 0.001)
    }

    @Test
    fun `averageTicket returns zero when no transactions`() {
        val report = SalesSummaryReport(netSales = 500.0, transactionCount = 0)
        assertEquals(0.0, report.averageTicket, 0.001)
    }

    // MARK: - ReportPeriod

    @Test
    fun `TODAY chartReportType is hours`() {
        assertEquals("hours", ReportPeriod.TODAY.chartReportType)
    }

    @Test
    fun `THIS_WEEK chartReportType is days`() {
        assertEquals("days", ReportPeriod.THIS_WEEK.chartReportType)
    }

    @Test
    fun `THIS_YEAR chartReportType is months`() {
        assertEquals("months", ReportPeriod.THIS_YEAR.chartReportType)
    }

    // MARK: - PaymentMethodBreakdown

    @Test
    fun `payment method CASH label is Efectivo`() {
        val breakdown = PaymentMethodBreakdown(method = "CASH")
        assertEquals("Efectivo", breakdown.label)
    }

    @Test
    fun `payment method CREDIT_CARD label is Tarjeta`() {
        val breakdown = PaymentMethodBreakdown(method = "CREDIT_CARD")
        assertEquals("Tarjeta", breakdown.label)
    }

    @Test
    fun `payment method unknown returns raw method string`() {
        val breakdown = PaymentMethodBreakdown(method = "CRYPTO")
        assertEquals("CRYPTO", breakdown.label)
    }
    @Test
    fun `GIFT_CARD se llama Tarjeta de regalo con su icono`() {
        val breakdown = PaymentMethodBreakdown(method = "GIFT_CARD")
        assertEquals("Tarjeta de regalo", breakdown.label)
        assertEquals("giftcard", breakdown.iconName)
    }

    @Test
    fun `PaymentMethodDisplay nombra GIFT_CARD`() {
        assertEquals("Tarjeta de regalo", com.avoqado.pos.transactions.data.model.PaymentMethodDisplay.label("GIFT_CARD"))
    }

    // Revisión visual (30-oct): el informe decía «BANK_TRANSFER». Ningún valor del enum PaymentMethod del servidor sale crudo.
    @Test
    fun `el informe nombra en espanol todos los metodos del enum del servidor`() {
        assertEquals("Transferencia", PaymentMethodBreakdown(method = "BANK_TRANSFER").label)
        assertEquals("arrow_forward", PaymentMethodBreakdown(method = "BANK_TRANSFER").iconName)
        assertEquals("Cartera digital", PaymentMethodBreakdown(method = "DIGITAL_WALLET").label)
        assertEquals("wallet", PaymentMethodBreakdown(method = "DIGITAL_WALLET").iconName)
        assertEquals("Criptomoneda", PaymentMethodBreakdown(method = "CRYPTOCURRENCY").label)
        assertEquals("Otro", PaymentMethodBreakdown(method = "OTHER").label)
    }

    // hz:e9a05344:D1 (WINDOWS, 4-dic): un día con crédito y débito pintaba DOS renglones «Tarjeta». Como el «Resumen de ventas»
    // del DASHBOARD, crédito, débito y el «CARD» viejo van en UN renglón que suma importe, conteo y porcentaje.
    @Test
    fun `P1 credito debito y CARD salen en un solo renglon Tarjeta que suma todo`() {
        val body = """{"success":true,"data":{"summary":{"grossSales":1351.25},"byPaymentMethod":[""" +
            """{"method":"CASH","amount":500.10,"count":4,"percentage":37.0},""" +
            """{"method":"CREDIT_CARD","amount":300.20,"count":2,"percentage":22.2},""" +
            """{"method":"DEBIT_CARD","amount":250.35,"count":3,"percentage":18.5},""" +
            """{"method":"BANK_TRANSFER","amount":200.50,"count":1,"percentage":14.8},""" +
            """{"method":"CARD","amount":100.10,"count":1,"percentage":7.4}]}}"""
        val (_, metodos) = requireNotNull(leerResumenDeVentas(body))

        assertEquals(listOf("Tarjeta", "Efectivo", "Transferencia"), metodos.map { it.label })
        val tarjeta = metodos.first()
        assertEquals(650.65, tarjeta.amount, 0.0)
        assertEquals(6, tarjeta.count)
        assertEquals(48.1, tarjeta.percentage, 1e-9)
        assertEquals(1351.25, metodos.sumOf { it.amount }, 1e-9)
        assertEquals(99.9, metodos.sumOf { it.percentage }, 1e-9)
    }

    @Test
    fun `P2 sin dos tarjetas la lista queda igual`() {
        val body = """{"success":true,"data":{"summary":{},"byPaymentMethod":[""" +
            """{"method":"CASH","amount":80.0,"count":2,"percentage":80.0},""" +
            """{"method":"DEBIT_CARD","amount":20.0,"count":1,"percentage":20.0}]}}"""
        val (_, metodos) = requireNotNull(leerResumenDeVentas(body))

        assertEquals(listOf("CASH", "DEBIT_CARD"), metodos.map { it.method })
        assertEquals(listOf(80.0, 20.0), metodos.map { it.amount })
    }
}
