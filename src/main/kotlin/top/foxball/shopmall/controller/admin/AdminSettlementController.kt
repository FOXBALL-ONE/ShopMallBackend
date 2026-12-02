package top.foxball.shopmall.controller.admin

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import top.foxball.shopmall.service.AdminAccessService
import top.foxball.shopmall.service.SettlementService
import top.foxball.shopmall.shared.Response
import top.foxball.shopmall.shared.ResponseBuilder
import java.time.LocalDate
import java.time.LocalDateTime

@RestController
@RequestMapping("/admin/api/settlements")
class AdminSettlementController(
    private val settlements: SettlementService,
    private val access: AdminAccessService,
    private val builder: ResponseBuilder,
) {
    @PostMapping
    fun importStatement(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("provider") provider: String,
        @RequestParam("day") day: LocalDate,
        @RequestParam("statement") statement: String,
    ): ResponseEntity<Response> {
        data class Response(@param:JsonProperty("batch_id") val batchId: String)
        val rs = Response(settlements.importStatement(adminId, provider, day, statement))
        return builder.ok().data(rs).build()
    }

    @GetMapping
    fun history(
        @AuthenticationPrincipal adminId: Long,
        @RequestParam("provider") provider: String,
        @RequestParam("day") day: LocalDate,
    ): ResponseEntity<Response> {
        data class CurrencyData(
            val currency: String,
            @param:JsonProperty("local_receipts") val localReceipts: String,
            @param:JsonProperty("local_refunds") val localRefunds: String,
            @param:JsonProperty("local_net") val localNet: String,
            @param:JsonProperty("channel_receipts") val channelReceipts: String,
            @param:JsonProperty("channel_refunds") val channelRefunds: String,
            val fees: String,
            val net: String,
        )
        data class BatchData(
            val id: String,
            @param:JsonProperty("imported_by") val importedBy: Long,
            @param:JsonProperty("imported_at") val importedAt: LocalDateTime,
            @param:JsonProperty("line_count") val lineCount: Int,
            @param:JsonProperty("difference_count") val differenceCount: Int,
            val totals: List<CurrencyData>,
        )
        data class Response(val batches: List<BatchData>)
        access.requireAdmin(adminId)
        val rs = Response(settlements.history(provider, day).map {
            BatchData(it.id, it.importedBy, it.importedAt, it.transactionCount, it.differenceCount, it.totals.map { total ->
                CurrencyData(total.currency, total.localReceipts.toPlainString(), total.localRefunds.toPlainString(),
                    (total.localReceipts - total.localRefunds).toPlainString(), total.channelReceipts.toPlainString(),
                    total.channelRefunds.toPlainString(), total.fees.toPlainString(), total.net.toPlainString())
            })
        })
        return builder.ok().data(rs).build()
    }

    @GetMapping("/{batch_id}")
    fun details(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("batch_id") batchId: String,
        @RequestParam("page", defaultValue = "0") page: Int,
        @RequestParam("differences_only", defaultValue = "false") differencesOnly: Boolean,
    ): ResponseEntity<Response> {
        data class LineData(
            val id: Long,
            val kind: String,
            @param:JsonProperty("payment_ref") val paymentRef: String,
            @param:JsonProperty("refund_ref") val refundRef: String,
            @param:JsonProperty("order_no") val orderNo: String?,
            @param:JsonProperty("local_currency") val localCurrency: String?,
            @param:JsonProperty("local_gross") val localGross: String?,
            @param:JsonProperty("channel_currency") val channelCurrency: String?,
            @param:JsonProperty("channel_gross") val channelGross: String?,
            val fee: String?,
            val net: String?,
            val difference: String,
            @param:JsonProperty("resolved_by") val resolvedBy: Long?,
            @param:JsonProperty("resolved_at") val resolvedAt: LocalDateTime?,
            val resolution: String?,
        )
        data class Response(
            val lines: List<LineData>,
            val outstanding: Long,
            val settled: Boolean,
        )
        access.requireAdmin(adminId)
        val lines = settlements.lines(batchId, page, differencesOnly).map {
            LineData(requireNotNull(it.id), it.kind, it.paymentRef, it.refundRef, it.orderNo,
                it.localCurrency, it.localGross?.toPlainString(), it.channelCurrency, it.channelGross?.toPlainString(),
                it.channelFee?.toPlainString(), it.channelNet?.toPlainString(), it.difference, it.resolvedBy, it.resolvedAt, it.resolution)
        }
        val outstanding = settlements.outstanding(batchId)
        val rs = Response(lines, outstanding, outstanding == 0L)
        return builder.ok().data(rs).build()
    }

    @PostMapping("/lines/{line_id}/resolve")
    fun resolve(
        @AuthenticationPrincipal adminId: Long,
        @PathVariable("line_id") lineId: Long,
        @RequestParam("reason") reason: String,
    ): ResponseEntity<Response> {
        data class Response(@param:JsonProperty("line_id") val lineId: Long)
        settlements.resolve(adminId, lineId, reason)
        val rs = Response(lineId)
        return builder.ok().data(rs).build()
    }
}
