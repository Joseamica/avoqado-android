package com.avoqado.pos.reports.data.model

import kotlinx.serialization.Serializable
import java.util.Locale

// MARK: - Period Enum

enum class ReportPeriod(val label: String, val shortLabel: String) {
    TODAY("Hoy", "1D"),
    THIS_WEEK("Esta semana", "1S"),
    THIS_MONTH("Este mes", "1M"),
    THREE_MONTHS("3 meses", "3M"),
    THIS_YEAR("Este año", "1A"),
    CUSTOM("Personalizado", "");

    val chartReportType: String
        get() = when (this) {
            TODAY -> "hours"
            THIS_WEEK, THIS_MONTH -> "days"
            THREE_MONTHS -> "weeks"
            THIS_YEAR -> "months"
            CUSTOM -> "days"
        }
}

// MARK: - Sales Summary

@Serializable
data class SalesSummaryReport(
    val grossSales: Double = 0.0,
    val netSales: Double = 0.0,
    val discounts: Double = 0.0,
    val refunds: Double = 0.0,
    val taxes: Double = 0.0,
    val tips: Double = 0.0,
    val platformFees: Double = 0.0,
    val staffCommissions: Double = 0.0,
    val totalCollected: Double = 0.0,
    val netProfit: Double = 0.0,
    /** Cobros: una venta pagada en dos partes cuenta 2. */
    val transactionCount: Int = 0,
    /** Ventas de `netSales`; null con un SERVIDOR que todavía no las cuenta (hz:57ef22f9:D5). */
    val orderCount: Int? = null,
    val giftCardLoads: Double? = null,
    val giftCardLoadsCount: Int? = null,
    val paidWithGiftCardBalance: Double? = null,
) {
    val averageTicket: Double
        get() = (orderCount ?: transactionCount).let { if (it > 0) netSales / it else 0.0 }

    val grossSalesFormatted: String
        get() = String.format(Locale.US, "$%,.2f", grossSales)

    val netSalesFormatted: String
        get() = String.format(Locale.US, "$%,.2f", netSales)

    val discountsFormatted: String
        get() = String.format(Locale.US, "$%,.2f", discounts)

    val refundsFormatted: String
        get() = String.format(Locale.US, "$%,.2f", refunds)

    val taxesFormatted: String
        get() = String.format(Locale.US, "$%,.2f", taxes)

    val tipsFormatted: String
        get() = String.format(Locale.US, "$%,.2f", tips)

    val platformFeesFormatted: String
        get() = String.format(Locale.US, "$%,.2f", platformFees)

    val staffCommissionsFormatted: String
        get() = String.format(Locale.US, "$%,.2f", staffCommissions)

    val totalCollectedFormatted: String
        get() = String.format(Locale.US, "$%,.2f", totalCollected)

    val netProfitFormatted: String
        get() = String.format(Locale.US, "$%,.2f", netProfit)

    val averageTicketFormatted: String
        get() = String.format(Locale.US, "$%,.2f", averageTicket)
}

// MARK: - Payment Method Breakdown

@Serializable
data class PaymentMethodBreakdown(
    val id: String = "",
    val method: String = "",
    val amount: Double = 0.0,
    val count: Int = 0,
    val percentage: Double = 0.0,
) {
    // Todos los valores del enum `PaymentMethod` del servidor tienen nombre: «BANK_TRANSFER» salía crudo en el informe
    // (visto en iOS el 30-oct, igual aquí). Crédito y débito se llaman «Tarjeta» porque el informe los junta en un renglón
    // (`conTarjetasEnUnRenglon`), como el «Resumen de ventas» del DASHBOARD.
    val label: String
        get() = when (method.uppercase()) {
            "CASH" -> "Efectivo"
            "CARD", "CREDIT_CARD", "DEBIT_CARD" -> "Tarjeta"
            "TRANSFER", "BANK_TRANSFER" -> "Transferencia"
            "WALLET" -> "Cartera digital"
            "DIGITAL_WALLET" -> "Cartera digital"
            "GIFT_CARD" -> "Tarjeta de regalo"
            "CRYPTOCURRENCY" -> "Criptomoneda"
            "QR_LEGACY" -> "QR"
            "OTHER" -> "Otro"
            else -> method
        }

    val iconName: String
        get() = when (method.uppercase()) {
            "CASH" -> "banknote"
            "CARD", "CREDIT_CARD", "DEBIT_CARD" -> "creditcard"
            "TRANSFER", "BANK_TRANSFER" -> "arrow_forward"
            "WALLET", "DIGITAL_WALLET" -> "wallet"
            "GIFT_CARD" -> "giftcard"
            else -> "creditcard"
        }
}

/**
 * hz:e9a05344:D1: un día con crédito y débito pintaba DOS renglones «Tarjeta». Como el «Resumen de ventas» del DASHBOARD,
 * crédito, débito y el «CARD» viejo van en UN renglón «Tarjeta» que suma importe (al centavo), conteo y porcentaje. El orden
 * sigue siendo el del servidor: de mayor a menor importe.
 */
internal fun List<PaymentMethodBreakdown>.conTarjetasEnUnRenglon(): List<PaymentMethodBreakdown> {
    val (tarjetas, resto) = partition { it.method.uppercase() in setOf("CARD", "CREDIT_CARD", "DEBIT_CARD") }
    if (tarjetas.size < 2) return this
    val tarjeta = PaymentMethodBreakdown(
        id = "CARD",
        method = "CARD",
        amount = Math.round(tarjetas.sumOf { it.amount } * 100) / 100.0,
        count = tarjetas.sumOf { it.count },
        percentage = tarjetas.sumOf { it.percentage },
    )
    return (resto + tarjeta).sortedByDescending { it.amount }
}

// MARK: - Period Sales

@Serializable
data class PeriodSales(
    val id: String = "",
    val period: String = "",
    val periodLabel: String = "",
    val grossSales: Double = 0.0,
    val transactionCount: Int = 0,
)

// MARK: - Hourly Sales

@Serializable
data class HourlySales(
    val id: String = "",
    val hour: String = "",
    val grossSales: Double = 0.0,
    val transactionCount: Int = 0,
) {
    val hourLabel: String
        get() {
            return try {
                // Parse "HH:mm" or "HH:MM" format
                val parts = hour.split(":")
                if (parts.isEmpty()) return hour
                val h = parts[0].toInt()
                when {
                    h == 0 -> "12 AM"
                    h < 12 -> "$h AM"
                    h == 12 -> "12 PM"
                    else -> "${h - 12} PM"
                }
            } catch (_: Exception) {
                hour
            }
        }
}

// MARK: - Top Product

@Serializable
data class TopProduct(
    val id: String = "",
    val productName: String = "",
    val categoryName: String? = null,
    val unitsSold: Int = 0,
    val grossSales: Double = 0.0,
    val netSales: Double = 0.0,
)

// MARK: - Category Sales

@Serializable
data class CategorySales(
    val id: String = "",
    val categoryName: String = "",
    val unitsSold: Int = 0,
    val grossSales: Double = 0.0,
)

// MARK: - Assembled Report (not serializable)

data class ReportData(
    val summary: SalesSummaryReport,
    val paymentMethods: List<PaymentMethodBreakdown>,
    val hourlySales: List<HourlySales>,
    val periodSales: List<PeriodSales>,
    val topProducts: List<TopProduct>,
    val categories: List<CategorySales>,
)
