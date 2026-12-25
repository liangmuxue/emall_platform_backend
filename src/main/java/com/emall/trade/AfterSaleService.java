package com.emall.trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import com.emall.api.ApiException;
import com.emall.catalog.CatalogService;
import com.emall.mini.trade.WechatPayClient;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AfterSaleService {

    private static final Set<String> REFUNDABLE = Set.of("WAIT_SHIP", "SHIPPING", "WAIT_RECEIVE", "COMPLETED");
    private static final Set<String> PICKED = Set.of("WAIT_RECEIVE", "COMPLETED");
    private static final Set<String> REASONS = Set.of("NOT_WANTED", "QUALITY", "MISSING", "OTHER");
    private static final Set<String> SERVICE_TYPES = Set.of("EXCHANGE", "REPAIR", "RESHIP", "PRICE_PROTECT");
    private static final Set<String> RETURN_SERVICE = Set.of("EXCHANGE", "REPAIR");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final JdbcTemplate jdbc;
    private final CatalogService catalog;
    private final MarketingService marketing;
    private final WechatPayClient wechat;
    private final AfterSaleReasonService reasons;
    private final TransactionTemplate transactions;

    public AfterSaleService(
            JdbcTemplate jdbc,
            CatalogService catalog,
            MarketingService marketing,
            WechatPayClient wechat,
            AfterSaleReasonService reasons,
            PlatformTransactionManager manager
    ) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.marketing = marketing;
        this.wechat = wechat;
        this.reasons = reasons;
        this.transactions = new TransactionTemplate(manager);
    }

    public List<Map<String, Object>> merchantList(long accountId) {
        long shopId = catalog.merchantShopId(accountId);
        return cases("a.shop_id = ?", shopId);
    }

    public Map<String, Object> merchantDetail(long accountId, long id) {
        long shopId = catalog.merchantShopId(accountId);
        return detail(id, "a.shop_id = ?", shopId);
    }

    public Map<String, Object> agree(long accountId, long id, String reply) {
        long shopId = catalog.merchantShopId(accountId);
        String note = optional(reply);
        boolean money = Boolean.TRUE.equals(transactions.execute(status -> {
            CaseRow row = lockCase(id, "a.shop_id = ?", shopId);
            if (!"PENDING_MERCHANT".equals(row.status())) {
                throw new ApiException(400, "这单售后已经处理过");
            }
            if ("RETURN_REFUND".equals(row.type()) || RETURN_SERVICE.contains(row.type())) {
                jdbc.update("""
                        UPDATE after_sale
                        SET status = 'WAIT_RETURN', merchant_reply = ?, merchant_handled_by = ?, merchant_handled_at = NOW()
                        WHERE id = ?
                        """, note, accountId, id);
                return false;
            }
            if (SERVICE_TYPES.contains(row.type())) {
                markHandled(id, accountId, note);
                closeService(row);
                return false;
            }
            markHandled(id, accountId, note);
            stage(row, !PICKED.contains(row.orderStatus()));
            return true;
        }));
        if (!money) {
            return detail(id, "a.shop_id = ?", shopId);
        }
        return collect(id, "a.shop_id = ?", shopId);
    }

    @Transactional
    public Map<String, Object> reject(long accountId, long id, String reply) {
        long shopId = catalog.merchantShopId(accountId);
        CaseRow row = lockCase(id, "a.shop_id = ?", shopId);
        if (!"PENDING_MERCHANT".equals(row.status()) && !"WAIT_RETURN".equals(row.status())) {
            throw new ApiException(400, "这单售后现在不能拒绝");
        }
        String note = required(reply, "请填写拒绝原因");
        if (note.length() > 200) {
            throw new ApiException(400, "拒绝原因不能超过 200 字");
        }
        jdbc.update("""
                UPDATE after_sale
                SET status = 'REJECTED', merchant_reply = ?, merchant_handled_by = ?, merchant_handled_at = NOW()
                WHERE id = ?
                """, note, accountId, id);
        return detail(id, "a.shop_id = ?", shopId);
    }

    public Map<String, Object> receiveReturn(long accountId, long id, boolean restoreStock) {
        long shopId = catalog.merchantShopId(accountId);
        transactions.executeWithoutResult(status -> {
            CaseRow row = lockCase(id, "a.shop_id = ?", shopId);
            if (!"PENDING_MERCHANT".equals(row.status()) && !"WAIT_RETURN".equals(row.status())) {
                throw new ApiException(400, "这单现在不能处理");
            }
            if (SERVICE_TYPES.contains(row.type())) {
                closeService(row);
                return;
            }
            stage(row, restoreStock);
        });
        return collect(id, "a.shop_id = ?", shopId);
    }

    public List<Map<String, Object>> platformList() {
        return cases("1 = 1");
    }

    public Map<String, Object> platformDetail(long id) {
        return detail(id, "1 = 1");
    }

    public Map<String, Object> verdict(long accountId, long id, String support, String result) {
        String decision = required(result, "请填写仲裁说明");
        if (decision.length() > 200) {
            throw new ApiException(400, "仲裁说明不能超过 200 字");
        }
        boolean buyer = "BUYER".equalsIgnoreCase(text(support));
        if (!buyer && !"MERCHANT".equalsIgnoreCase(text(support))) {
            throw new ApiException(400, "请选择支持顾客或支持商家");
        }
        boolean money = Boolean.TRUE.equals(transactions.execute(status -> {
            CaseRow row = lockCase(id, "1 = 1");
            if (!"ARBITRATING".equals(row.status())) {
                throw new ApiException(400, "这单不在仲裁中");
            }
            jdbc.update("""
                    UPDATE after_sale
                    SET arbitration_result = ?, arbitrated_by = ?, arbitrated_at = NOW(),
                        status = ?
                    WHERE id = ?
                    """, decision, accountId, buyer ? row.status() : "CLOSED", id);
            if (!buyer) {
                return false;
            }
            if (SERVICE_TYPES.contains(row.type())) {
                closeService(row);
                return false;
            }
            stage(row, "RETURN_REFUND".equals(row.type()) || !PICKED.contains(row.orderStatus()));
            return true;
        }));
        if (!money) {
            return detail(id, "1 = 1");
        }
        return collect(id, "1 = 1");
    }

    public Map<String, Object> merchantRefund(long accountId, long orderId) {
        throw new ApiException(400, "请让顾客在小程序发起退款。货收回后，到售后处理里确认退款");
    }

    public void syncMemberRefunds(long memberId) {
        if (!wechat.ready()) {
            return;
        }
        List<Long> ids = jdbc.query("""
                SELECT a.id
                FROM after_sale a
                JOIN sales_order o ON o.id = a.order_id
                WHERE o.member_id = ? AND a.status = 'REFUNDING'
                ORDER BY a.id DESC
                """, (rs, index) -> rs.getLong("id"), memberId);
        for (Long id : ids) {
            try {
                collect(id, "a.member_id = ?", memberId);
            } catch (RuntimeException ignored) {
                // 微信还在处理或暂时查不到时，订单列表照常返回
            }
        }
    }

    public Map<String, Object> apply(long memberId, long orderId) {
        return apply(memberId, orderId, null);
    }

    public Map<String, Object> apply(long memberId, long orderId, String type) {
        return apply(memberId, orderId, type, null);
    }

    public Map<String, Object> apply(long memberId, long orderId, String type, Long reasonId) {
        Outcome outcome = transactions.execute(status -> openMemberCase(memberId, orderId, type, reasonId));
        if (outcome == null) {
            throw new ApiException(500, "退款申请没有提交成功");
        }
        if (outcome.immediate()) {
            return collect(outcome.caseId(), "a.member_id = ?", memberId);
        }
        return detail(outcome.caseId(), "a.member_id = ?", memberId);
    }

    public Map<String, Object> refresh(long accountId, long id) {
        long shopId = catalog.merchantShopId(accountId);
        return collect(id, "a.shop_id = ?", shopId);
    }

    public void notifyRefund(JsonNode transaction) {
        String state = transaction.path("refund_status").asText("");
        String paymentNo = transaction.path("out_refund_no").asText("");
        if (paymentNo.isBlank()) {
            return;
        }
        if ("SUCCESS".equals(state)) {
            int fen = transaction.path("amount").path("refund").asInt(-1);
            String refundId = transaction.path("refund_id").asText("");
            transactions.executeWithoutResult(status -> finishNotified(paymentNo, refundId, fen));
            return;
        }
        if ("CLOSED".equals(state) || "ABNORMAL".equals(state)) {
            transactions.executeWithoutResult(status -> failNotified(paymentNo));
        }
    }

    private void markHandled(long id, long accountId, String note) {
        jdbc.update("""
                UPDATE after_sale
                SET merchant_reply = ?, merchant_handled_by = ?, merchant_handled_at = NOW()
                WHERE id = ?
                """, note, accountId, id);
    }

    private Outcome openMemberCase(long memberId, long orderId, String requested, Long reasonId) {
        OrderRow order = lockOrder(memberId, orderId);
        if (!REFUNDABLE.contains(order.status())) {
            throw new ApiException(400, "这笔订单现在不能申请售后");
        }
        if (!canApply(order)) {
            throw new ApiException(400, "这单已经在售后处理中");
        }
        List<ItemLine> requests = new ArrayList<>();
        for (ItemRow item : itemMap(order.id()).values()) {
            int left = item.quantity() - item.refundedQty();
            if (left > 0) {
                requests.add(new ItemLine(item.id(), left));
            }
        }
        if (requests.isEmpty()) {
            throw new ApiException(400, "这单没有可退商品了");
        }
        List<RefundLine> lines = selected(order, requests);
        boolean immediate = "WAIT_SHIP".equals(order.status());
        BigDecimal amount = order.payable().signum() <= 0 ? BigDecimal.ZERO : cap(order, lines);
        BigDecimal base = BigDecimal.ZERO;
        for (RefundLine line : lines) {
            base = base.add(line.amount());
        }
        String type = chosenType(order.status(), requested, immediate);
        boolean refund = "REFUND_ONLY".equals(type) || "RETURN_REFUND".equals(type);
        if (!refund) {
            amount = BigDecimal.ZERO;
        }
        String note = immediate ? applyNote(type) : reasons.enabledText(reasonId, type);
        String reason = immediate ? reasonOf(type) : "CUSTOM";
        long caseId = insertCase(order, memberId, type, reason, note, amount);
        split(caseId, lines, amount, base.signum() == 0 ? BigDecimal.ONE : base);
        if (immediate && refund) {
            stage(lockCase(caseId, "a.member_id = ?", memberId), true);
        }
        return new Outcome(caseId, immediate && refund);
    }

    private static String chosenType(String status, String requested, boolean immediate) {
        String type = requested == null ? "" : requested.trim();
        if (type.isEmpty()) {
            return immediate ? "REFUND_ONLY" : "RETURN_REFUND";
        }
        if (immediate) {
            if (!"REFUND_ONLY".equals(type)) {
                throw new ApiException(400, "还没发货，只能申请仅退款");
            }
            return type;
        }
        if ("RETURN_REFUND".equals(type) || "EXCHANGE".equals(type)) {
            return type;
        }
        throw new ApiException(400, "请选择售后类型");
    }

    private static String reasonOf(String type) {
        return switch (type) {
            case "EXCHANGE" -> "OTHER";
            case "REPAIR" -> "QUALITY";
            case "RESHIP" -> "MISSING";
            case "PRICE_PROTECT" -> "OTHER";
            default -> "NOT_WANTED";
        };
    }

    private static String applyNote(String type) {
        return switch (type) {
            case "REFUND_ONLY" -> "未发货，申请退款";
            case "RETURN_REFUND" -> "申请退货，收回后请退款";
            case "EXCHANGE" -> "申请换货";
            case "REPAIR" -> "申请维修";
            case "RESHIP" -> "申请补寄";
            case "PRICE_PROTECT" -> "申请价保";
            default -> "申请售后";
        };
    }

    private void closeService(CaseRow row) {
        jdbc.update("""
                UPDATE after_sale
                SET status = 'CLOSED'
                WHERE id = ? AND status <> 'CLOSED'
                """, row.id());
    }

    private void stage(CaseRow row, boolean restoreStock) {
        if ("REFUNDED".equals(row.status())) {
            return;
        }
        if (fen(row.amount()) > 0 && !wechat.ready()) {
            throw new ApiException(503, "微信支付还没有配置");
        }
        if (fen(row.amount()) <= 0) {
            if (restoreStock) {
                noteRestore(row);
            }
            complete(row, "");
            return;
        }
        ensurePayment(row);
        if (!"REFUNDING".equals(row.orderStatus()) && !"REFUNDED".equals(row.orderStatus())) {
            jdbc.update(
                    "UPDATE sales_order SET order_status = 'REFUNDING' WHERE id = ? AND order_status = ?",
                    row.orderId(),
                    row.orderStatus()
            );
            jdbc.update("""
                    INSERT INTO order_status_log
                    (order_id, from_status, to_status, action, remark, operator_type)
                    VALUES (?, ?, 'REFUNDING', 'REFUND', ?, 'SYSTEM')
                    """, row.orderId(), row.orderStatus(), restoreStock ? "退款处理中，退回库存" : "退款处理中");
        }
        jdbc.update(
                "UPDATE after_sale SET status = 'REFUNDING' WHERE id = ? AND status <> 'REFUNDED'",
                row.id()
        );
    }

    private Map<String, Object> collect(long id, String where, Object... scope) {
        CaseRow row = transactions.execute(status -> lockCase(id, where, scope));
        if (row == null || "REFUNDED".equals(row.status()) || !"REFUNDING".equals(row.status())) {
            return detail(id, where, scope);
        }
        if (fen(row.amount()) <= 0) {
            transactions.executeWithoutResult(status -> complete(lockCase(id, where, scope), ""));
            return detail(id, where, scope);
        }
        String paymentNo = paymentNo(id);
        WechatPayClient.RefundTicket ticket = wechat.findRefund(paymentNo);
        if (ticket == null) {
            ticket = wechat.refund(row.orderNo(), paymentNo, fen(row.amount()), fen(row.payable()));
        }
        if ("SUCCESS".equals(ticket.status())) {
            String refundId = ticket.refundId() == null ? "" : ticket.refundId();
            transactions.executeWithoutResult(status -> complete(lockCase(id, where, scope), refundId));
        } else if ("CLOSED".equals(ticket.status()) || "ABNORMAL".equals(ticket.status())) {
            transactions.executeWithoutResult(status -> fail(lockCase(id, where, scope)));
            throw new ApiException(400, "微信退款没有成功，可以再试一次");
        }
        return detail(id, where, scope);
    }

    private void finishNotified(String paymentNo, String refundId, int refundFen) {
        CaseRow row = lockByPayment(paymentNo);
        if (row == null) {
            throw new ApiException(404, "退款单不存在");
        }
        if ("REFUNDED".equals(row.status())) {
            return;
        }
        if (fen(row.amount()) != refundFen) {
            throw new ApiException(400, "退款金额不一致");
        }
        complete(row, refundId);
    }

    private void failNotified(String paymentNo) {
        CaseRow row = lockByPayment(paymentNo);
        if (row == null || "REFUNDED".equals(row.status())) {
            return;
        }
        fail(row);
    }

    private void complete(CaseRow row, String refundId) {
        if (row == null || "REFUNDED".equals(row.status())) {
            return;
        }
        boolean restoreStock = shouldRestore(row);
        List<RefundLine> lines = jdbc.query("""
                SELECT i.order_item_id, i.refund_qty, i.refund_amount, k.sku_id, k.spu_id
                FROM after_sale_item i
                JOIN sales_order_item k ON k.id = i.order_item_id
                WHERE i.after_sale_id = ?
                """, (rs, index) -> new RefundLine(
                rs.getLong("order_item_id"),
                rs.getLong("sku_id"),
                rs.getLong("spu_id"),
                rs.getInt("refund_qty"),
                rs.getBigDecimal("refund_amount")
        ), row.id());
        for (RefundLine line : lines) {
            int updated = jdbc.update(
                    "UPDATE sales_order_item SET refund_qty = refund_qty + ? WHERE id = ? AND quantity >= refund_qty + ?",
                    line.quantity(),
                    line.orderItemId(),
                    line.quantity()
            );
            if (updated == 0) {
                throw new ApiException(400, "可退数量不足");
            }
            if (restoreStock) {
                restore(line, row.orderNo());
            }
        }
        adjustPoints(row);
        String paymentNo = recordedPaymentNo(row.id());
        if (row.amount().signum() > 0) {
            if (paymentNo == null) {
                throw new ApiException(500, "退款单号还没有生成");
            }
            int paid = jdbc.update("""
                    UPDATE payment_record
                    SET status = 'SUCCESS', third_party_no = ?, paid_at = NOW()
                    WHERE payment_no = ? AND status = 'PENDING'
                    """, refundId == null || refundId.isBlank() ? null : refundId, paymentNo);
            if (paid == 0 && !"SUCCESS".equals(paymentState(paymentNo))) {
                throw new ApiException(400, "退款记录状态不对");
            }
        } else if (paymentNo == null) {
            paymentNo = nextNo("RF");
            jdbc.update("""
                    INSERT INTO payment_record
                    (payment_no, member_id, order_id, trade_type, pay_channel, amount, status, related_no, paid_at)
                    VALUES (?, ?, ?, 'REFUND', 'WECHAT', ?, 'SUCCESS', ?, NOW())
                    """, paymentNo, row.memberId(), row.orderId(), row.amount(), row.no());
        }
        jdbc.update(
                "UPDATE after_sale SET status = 'REFUNDED', refund_payment_no = ? WHERE id = ?",
                paymentNo,
                row.id()
        );
        Integer left = jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity - refund_qty), 0) FROM sales_order_item WHERE order_id = ?",
                Integer.class,
                row.orderId()
        );
        if (left != null && left == 0) {
            jdbc.update("UPDATE product_review SET status = 'HIDDEN' WHERE order_id = ?", row.orderId());
            int reviewPoints = sumPoints(row.memberId(), row.orderNo(), "REVIEW");
            if (reviewPoints > 0) {
                int balance = lastPoints(row.memberId());
                int clawReview = Math.min(reviewPoints, Math.max(balance, 0));
                if (clawReview > 0) {
                    writePoints(row.memberId(), -clawReview, balance - clawReview, "BEHAVIOR", row.orderNo(), "整单退款扣回评价积分");
                }
            }
            jdbc.update(
                    "UPDATE sales_order SET order_status = 'REFUNDED' WHERE id = ? AND order_status <> 'REFUNDED'",
                    row.orderId()
            );
            jdbc.update("""
                    INSERT INTO order_status_log
                    (order_id, from_status, to_status, action, remark, operator_type)
                    VALUES (?, ?, 'REFUNDED', 'REFUND', ?, 'SYSTEM')
                    """, row.orderId(), row.orderStatus(), "售后退款完成");
            marketing.release(row.orderId());
        } else if ("REFUNDING".equals(row.orderStatus())) {
            String origin = fromStatus(row.orderId());
            if (origin != null) {
                jdbc.update(
                        "UPDATE sales_order SET order_status = ? WHERE id = ? AND order_status = 'REFUNDING'",
                        origin,
                        row.orderId()
                );
                jdbc.update("""
                        INSERT INTO order_status_log
                        (order_id, from_status, to_status, action, remark, operator_type)
                        VALUES (?, 'REFUNDING', ?, 'REFUND', '部分退款完成', 'SYSTEM')
                        """, row.orderId(), origin);
            }
        }
    }

    private void noteRestore(CaseRow row) {
        Integer marked = jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_status_log
                WHERE order_id = ? AND to_status = 'REFUNDING' AND remark LIKE '%退回库存%'
                """, Integer.class, row.orderId());
        if (marked != null && marked > 0) {
            return;
        }
        jdbc.update("""
                INSERT INTO order_status_log
                (order_id, from_status, to_status, action, remark, operator_type)
                VALUES (?, ?, 'REFUNDING', 'REFUND', '退款处理中，退回库存', 'SYSTEM')
                """, row.orderId(), row.orderStatus());
    }

    private String ensurePayment(CaseRow row) {
        String current = recordedPaymentNo(row.id());
        if (current != null && ("PENDING".equals(paymentState(current)) || "SUCCESS".equals(paymentState(current)))) {
            return current;
        }
        String created = nextNo("RF");
        jdbc.update("""
                INSERT INTO payment_record
                (payment_no, member_id, order_id, trade_type, pay_channel, amount, status, related_no)
                VALUES (?, ?, ?, 'REFUND', 'WECHAT', ?, 'PENDING', ?)
                """, created, row.memberId(), row.orderId(), row.amount(), row.no());
        jdbc.update("UPDATE after_sale SET refund_payment_no = ? WHERE id = ?", created, row.id());
        return created;
    }

    private String paymentNo(long caseId) {
        String no = recordedPaymentNo(caseId);
        if (no == null) {
            throw new ApiException(500, "退款单号还没有生成");
        }
        return no;
    }

    private String recordedPaymentNo(long caseId) {
        List<String> found = jdbc.query(
                "SELECT refund_payment_no FROM after_sale WHERE id = ?",
                (rs, index) -> rs.getString("refund_payment_no"),
                caseId
        );
        if (found.isEmpty() || found.get(0) == null || found.get(0).isBlank()) {
            return null;
        }
        return found.get(0);
    }

    private String paymentState(String paymentNo) {
        List<String> found = jdbc.query(
                "SELECT status FROM payment_record WHERE payment_no = ?",
                (rs, index) -> rs.getString("status"),
                paymentNo
        );
        return found.isEmpty() ? "" : found.get(0);
    }

    private boolean shouldRestore(CaseRow row) {
        List<String> remarks = jdbc.query("""
                SELECT remark FROM order_status_log
                WHERE order_id = ? AND to_status = 'REFUNDING' AND action = 'REFUND'
                ORDER BY id DESC LIMIT 1
                """, (rs, index) -> rs.getString("remark"), row.orderId());
        if (!remarks.isEmpty() && remarks.get(0) != null) {
            return remarks.get(0).contains("退回库存");
        }
        return !PICKED.contains(row.orderStatus());
    }

    private void fail(CaseRow row) {
        if (row == null || "REFUNDED".equals(row.status())) {
            return;
        }
        String paymentNo = recordedPaymentNo(row.id());
        if (paymentNo != null) {
            jdbc.update(
                    "UPDATE payment_record SET status = 'FAILED' WHERE payment_no = ? AND status = 'PENDING'",
                    paymentNo
            );
        }
        String origin = fromStatus(row.orderId());
        if (origin != null && "REFUNDING".equals(row.orderStatus())) {
            jdbc.update(
                    "UPDATE sales_order SET order_status = ? WHERE id = ? AND order_status = 'REFUNDING'",
                    origin,
                    row.orderId()
            );
            jdbc.update("""
                    INSERT INTO order_status_log
                    (order_id, from_status, to_status, action, remark, operator_type)
                    VALUES (?, 'REFUNDING', ?, 'REFUND_FAIL', '微信退款未成功', 'SYSTEM')
                    """, row.orderId(), origin);
        }
        String back = "RETURN_REFUND".equals(row.type()) && row.trackingNo() != null && !row.trackingNo().isBlank()
                ? "WAIT_RETURN"
                : "PENDING_MERCHANT";
        jdbc.update(
                "UPDATE after_sale SET status = ?, refund_payment_no = NULL WHERE id = ? AND status = 'REFUNDING'",
                back,
                row.id()
        );
    }

    private String fromStatus(long orderId) {
        List<String> found = jdbc.query("""
                SELECT from_status FROM order_status_log
                WHERE order_id = ? AND to_status = 'REFUNDING' AND action = 'REFUND'
                ORDER BY id DESC LIMIT 1
                """, (rs, index) -> rs.getString("from_status"), orderId);
        return found.isEmpty() ? null : found.get(0);
    }

    private CaseRow lockByPayment(String paymentNo) {
        List<CaseRow> found = jdbc.query("""
                SELECT a.id, a.after_sale_no, a.order_id, a.member_id, a.after_sale_type, a.status, a.refund_amount,
                       a.return_tracking_no, o.order_no, o.order_status, o.payable_amount, o.point_discount_amount
                FROM after_sale a
                JOIN sales_order o ON o.id = a.order_id
                WHERE a.refund_payment_no = ?
                FOR UPDATE
                """, (rs, row) -> new CaseRow(
                rs.getLong("id"),
                rs.getString("after_sale_no"),
                rs.getLong("order_id"),
                rs.getLong("member_id"),
                rs.getString("after_sale_type"),
                rs.getString("status"),
                rs.getBigDecimal("refund_amount"),
                rs.getString("return_tracking_no"),
                rs.getString("order_no"),
                rs.getString("order_status"),
                rs.getBigDecimal("payable_amount"),
                rs.getBigDecimal("point_discount_amount")
        ), paymentNo);
        return found.isEmpty() ? null : found.get(0);
    }

    private static int fen(BigDecimal yuan) {
        if (yuan == null) {
            return 0;
        }
        return yuan.setScale(2, RoundingMode.HALF_UP).movePointRight(2).intValueExact();
    }

    private void restore(RefundLine line, String orderNo) {
        List<Integer> stock = jdbc.query(
                "SELECT available_qty FROM inventory_stock WHERE sku_id = ? FOR UPDATE",
                (rs, index) -> rs.getInt("available_qty"),
                line.skuId()
        );
        if (stock.isEmpty()) {
            return;
        }
        int available = stock.get(0);
        int after = available + line.quantity();
        jdbc.update(
                "UPDATE inventory_stock SET available_qty = available_qty + ? WHERE sku_id = ?",
                line.quantity(),
                line.skuId()
        );
        jdbc.update("""
                INSERT INTO inventory_log
                (sku_id, change_type, change_qty, before_available_qty, after_available_qty, related_no, remark)
                VALUES (?, 'REFUND_BACK', ?, ?, ?, ?, '售后退回库存')
                """, line.skuId(), line.quantity(), available, after, orderNo);
        jdbc.update(
                "UPDATE product_spu SET sold_count = IF(sold_count >= ?, sold_count - ?, 0) WHERE id = ?",
                line.quantity(),
                line.quantity(),
                line.spuId()
        );
    }

    private void adjustPoints(CaseRow row) {
        if (row.payable().signum() <= 0) {
            return;
        }
        int gained = sumPoints(row.memberId(), row.orderNo(), "ORDER_GAIN");
        int used = row.pointAmount().multiply(BigDecimal.valueOf(100)).setScale(0, RoundingMode.DOWN).intValue();
        int back = share(used, row.amount(), row.payable());
        int claw = share(gained, row.amount(), row.payable());
        int after = lastPoints(row.memberId());
        if (back > 0) {
            after += back;
            writePoints(row.memberId(), back, after, "BEHAVIOR", row.orderNo(), "退回抵现积分");
        }
        int take = Math.min(claw, Math.max(after, 0));
        if (take > 0) {
            after -= take;
            writePoints(row.memberId(), -take, after, "CONSUMPTION", row.orderNo(), "退款扣回消费积分");
        }
    }

    private int share(int points, BigDecimal refund, BigDecimal payable) {
        if (points <= 0) {
            return 0;
        }
        return refund.multiply(BigDecimal.valueOf(points))
                .divide(payable, 0, RoundingMode.DOWN)
                .intValue();
    }

    private int sumPoints(long memberId, String orderNo, String type) {
        Integer sum = jdbc.queryForObject("""
                SELECT COALESCE(SUM(change_points), 0) FROM point_ledger
                WHERE member_id = ? AND change_type = ? AND related_no = ?
                """, Integer.class, memberId, type, orderNo);
        return sum == null ? 0 : sum;
    }

    private int lastPoints(long memberId) {
        List<Integer> last = jdbc.query(
                "SELECT points_after FROM point_ledger WHERE member_id = ? ORDER BY id DESC LIMIT 1",
                (rs, row) -> rs.getInt("points_after"),
                memberId
        );
        return last.isEmpty() ? 0 : last.get(0);
    }

    private void writePoints(long memberId, int change, int after, String bucket, String orderNo, String remark) {
        jdbc.update("""
                INSERT INTO point_ledger
                (ledger_no, member_id, change_type, change_points, point_bucket, points_after, related_no, remark)
                VALUES (?, ?, 'REFUND', ?, ?, ?, ?, ?)
                """, nextNo("PT"), memberId, change, bucket, after, orderNo, remark);
    }

    private long insertCase(OrderRow order, long memberId, String type, String reason, String note, BigDecimal amount) {
        for (int attempt = 0; attempt < 5; attempt++) {
            String no = nextNo("AS");
            try {
                GeneratedKeyHolder keys = new GeneratedKeyHolder();
                jdbc.update(connection -> {
                    var statement = connection.prepareStatement("""
                            INSERT INTO after_sale
                            (after_sale_no, order_id, member_id, shop_id, after_sale_type, reason_code, reason_text, refund_amount, status)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_MERCHANT')
                            """, new String[]{"id"});
                    statement.setString(1, no);
                    statement.setLong(2, order.id());
                    statement.setLong(3, memberId);
                    statement.setLong(4, order.shopId());
                    statement.setString(5, type);
                    statement.setString(6, reason);
                    statement.setString(7, note.isEmpty() ? null : note);
                    statement.setBigDecimal(8, amount);
                    return statement;
                }, keys);
                return keys.getKey().longValue();
            } catch (DuplicateKeyException ignored) {
                // 单号撞了就再取一个
            }
        }
        throw new ApiException(500, "售后单号生成失败，请重试");
    }

    private void split(long afterSaleId, List<RefundLine> lines, BigDecimal amount, BigDecimal max) {
        BigDecimal left = amount;
        for (int index = 0; index < lines.size(); index++) {
            RefundLine line = lines.get(index);
            BigDecimal share = index == lines.size() - 1
                    ? left
                    : amount.multiply(line.amount()).divide(max, 2, RoundingMode.DOWN);
            left = left.subtract(share);
            jdbc.update("""
                    INSERT INTO after_sale_item (after_sale_id, order_item_id, refund_qty, refund_amount)
                    VALUES (?, ?, ?, ?)
                    """, afterSaleId, line.orderItemId(), line.quantity(), share.max(BigDecimal.ZERO));
        }
    }

    private BigDecimal maxAmount(OrderRow order, List<ItemLine> items) {
        return cap(order, selected(order, items));
    }

    private BigDecimal cap(OrderRow order, List<RefundLine> lines) {
        BigDecimal selected = BigDecimal.ZERO;
        for (RefundLine line : lines) {
            selected = selected.add(line.amount());
        }
        BigDecimal refunded = jdbc.queryForObject("""
                SELECT COALESCE(SUM(refund_amount), 0) FROM after_sale
                WHERE order_id = ? AND status = 'REFUNDED'
                """, BigDecimal.class, order.id());
        BigDecimal left = order.payable().subtract(refunded == null ? BigDecimal.ZERO : refunded).max(BigDecimal.ZERO);
        BigDecimal max = selected.min(left).setScale(2, RoundingMode.HALF_UP);
        if (max.signum() <= 0) {
            throw new ApiException(400, "这单没有可退金额了");
        }
        return max;
    }

    private List<RefundLine> selected(OrderRow order, List<ItemLine> requested) {
        if (requested == null || requested.isEmpty()) {
            throw new ApiException(400, "请选择要退的商品");
        }
        Map<Long, ItemRow> items = itemMap(order.id());
        List<RefundLine> lines = new ArrayList<>();
        for (ItemLine request : requested) {
            if (request.orderItemId() == null || request.quantity() == null || request.quantity() < 1) {
                continue;
            }
            ItemRow item = items.get(request.orderItemId());
            if (item == null) {
                throw new ApiException(400, "商品不在这个订单里");
            }
            int left = item.quantity() - item.refundedQty();
            if (request.quantity() > left) {
                throw new ApiException(400, item.name() + " 可退数量不足");
            }
            BigDecimal linePayable = order.goods().signum() == 0
                    ? BigDecimal.ZERO
                    : item.amount().multiply(order.payable()).divide(order.goods(), 2, RoundingMode.HALF_UP);
            BigDecimal refundedAmount = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(i.refund_amount), 0)
                    FROM after_sale_item i
                    JOIN after_sale a ON a.id = i.after_sale_id
                    WHERE i.order_item_id = ? AND a.status = 'REFUNDED'
                    """, BigDecimal.class, item.id());
            BigDecimal leftMoney = linePayable.subtract(refundedAmount == null ? BigDecimal.ZERO : refundedAmount).max(BigDecimal.ZERO);
            BigDecimal share = request.quantity() == left
                    ? leftMoney
                    : leftMoney.multiply(BigDecimal.valueOf(request.quantity())).divide(BigDecimal.valueOf(left), 2, RoundingMode.DOWN);
            lines.add(new RefundLine(item.id(), item.skuId(), item.spuId(), request.quantity(), share));
        }
        if (lines.isEmpty()) {
            throw new ApiException(400, "请选择要退的商品");
        }
        return lines;
    }

    private boolean canApply(OrderRow order) {
        if (!REFUNDABLE.contains(order.status())) {
            return false;
        }
        Integer open = jdbc.queryForObject(
                "SELECT COUNT(*) FROM after_sale WHERE order_id = ? AND status IN ('PENDING_MERCHANT', 'WAIT_RETURN', 'ARBITRATING', 'REFUNDING')",
                Integer.class,
                order.id()
        );
        return open == null || open == 0;
    }

    private List<Map<String, Object>> lines(OrderRow order) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ItemRow item : itemMap(order.id()).values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.id());
            row.put("name", item.name());
            row.put("spec", item.spec());
            row.put("quantity", item.quantity());
            row.put("refundedQty", item.refundedQty());
            row.put("leftQty", item.quantity() - item.refundedQty());
            rows.add(row);
        }
        return rows;
    }

    private Map<Long, ItemRow> itemMap(long orderId) {
        Map<Long, ItemRow> items = new LinkedHashMap<>();
        jdbc.query("""
                SELECT id, sku_id, spu_id, product_name_snapshot, spec_snapshot_json, quantity, item_amount, refund_qty
                FROM sales_order_item WHERE order_id = ? ORDER BY id
                """, rs -> {
            long id = rs.getLong("id");
            items.put(id, new ItemRow(
                    id,
                    rs.getLong("sku_id"),
                    rs.getLong("spu_id"),
                    rs.getString("product_name_snapshot"),
                    specName(rs.getString("spec_snapshot_json")),
                    rs.getInt("quantity"),
                    rs.getInt("refund_qty"),
                    rs.getBigDecimal("item_amount")
            ));
        }, orderId);
        return items;
    }

    private List<Map<String, Object>> cases(String where, Object... args) {
        return jdbc.query("""
                SELECT a.id, a.after_sale_no, a.after_sale_type, a.reason_code, a.reason_text, a.refund_amount, a.status,
                       a.merchant_reply, a.return_tracking_no, a.created_at, o.order_no, m.nickname, m.mobile, s.shop_name
                FROM after_sale a
                JOIN sales_order o ON o.id = a.order_id
                JOIN member_account m ON m.id = a.member_id
                JOIN shop s ON s.id = a.shop_id
                WHERE %s
                ORDER BY a.id DESC
                """.formatted(where), (rs, row) -> brief(rs), args);
    }

    private Map<String, Object> detail(long id, String where, Object... args) {
        Object[] values = new Object[args.length + 1];
        values[0] = id;
        System.arraycopy(args, 0, values, 1, args.length);
        List<Map<String, Object>> found = jdbc.query("""
                SELECT a.id, a.after_sale_no, a.after_sale_type, a.reason_code, a.reason_text, a.refund_amount, a.status,
                       a.merchant_reply, a.return_tracking_no, a.arbitration_reason, a.arbitration_result, a.refund_payment_no,
                       a.created_at, o.order_no, o.order_status, o.payable_amount, m.nickname, m.mobile, s.shop_name
                FROM after_sale a
                JOIN sales_order o ON o.id = a.order_id
                JOIN member_account m ON m.id = a.member_id
                JOIN shop s ON s.id = a.shop_id
                WHERE a.id = ? AND %s
                """.formatted(where), (rs, row) -> {
            Map<String, Object> item = brief(rs);
            item.put("orderStatus", rs.getString("order_status"));
            item.put("orderStatusName", TradeServiceStatus.name(rs.getString("order_status")));
            item.put("payableAmount", money(rs.getBigDecimal("payable_amount")));
            item.put("arbitrationReason", rs.getString("arbitration_reason"));
            item.put("arbitrationResult", rs.getString("arbitration_result"));
            item.put("refundNo", rs.getString("refund_payment_no"));
            return item;
        }, values);
        if (found.isEmpty()) {
            throw new ApiException(404, "售后单不存在");
        }
        Map<String, Object> item = found.get(0);
        item.put("items", jdbc.query("""
                SELECT k.product_name_snapshot, k.spec_snapshot_json, i.refund_qty, i.refund_amount
                FROM after_sale_item i
                JOIN sales_order_item k ON k.id = i.order_item_id
                WHERE i.after_sale_id = ?
                ORDER BY i.id
                """, (rs, row) -> {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("name", rs.getString("product_name_snapshot"));
            line.put("spec", specName(rs.getString("spec_snapshot_json")));
            line.put("quantity", rs.getInt("refund_qty"));
            line.put("amount", money(rs.getBigDecimal("refund_amount")));
            return line;
        }, id));
        return item;
    }

    private Map<String, Object> brief(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        String type = rs.getString("after_sale_type");
        String status = rs.getString("status");
        item.put("id", rs.getLong("id"));
        item.put("no", rs.getString("after_sale_no"));
        item.put("type", type);
        item.put("typeName", typeName(type));
        String reasonCode = rs.getString("reason_code");
        String reasonText = rs.getString("reason_text");
        item.put("reasonCode", reasonCode);
        item.put("reasonName", "CUSTOM".equals(reasonCode) && reasonText != null && !reasonText.isBlank()
                ? reasonText
                : reasonName(reasonCode));
        item.put("reasonText", "CUSTOM".equals(reasonCode) ? "" : reasonText);
        item.put("amount", money(rs.getBigDecimal("refund_amount")));
        item.put("status", status);
        item.put("statusName", statusName(status));
        item.put("reply", rs.getString("merchant_reply"));
        item.put("trackingNo", rs.getString("return_tracking_no"));
        item.put("orderNo", rs.getString("order_no"));
        item.put("buyer", rs.getString("nickname"));
        item.put("mobile", rs.getString("mobile"));
        item.put("shopName", rs.getString("shop_name"));
        item.put("createdAt", rs.getTimestamp("created_at").toLocalDateTime().format(CLOCK));
        return item;
    }

    private OrderRow orderOf(long memberId, long orderId) {
        List<OrderRow> found = jdbc.query("""
                SELECT id, shop_id, order_no, order_status, goods_amount, payable_amount, point_discount_amount, member_id
                FROM sales_order WHERE id = ? AND member_id = ?
                """, (rs, row) -> orderRow(rs), orderId, memberId);
        if (found.isEmpty()) {
            throw new ApiException(404, "订单不存在");
        }
        return found.get(0);
    }

    private OrderRow lockOrder(long memberId, long orderId) {
        List<OrderRow> found = jdbc.query("""
                SELECT id, shop_id, order_no, order_status, goods_amount, payable_amount, point_discount_amount, member_id
                FROM sales_order WHERE id = ? AND member_id = ? FOR UPDATE
                """, (rs, row) -> orderRow(rs), orderId, memberId);
        if (found.isEmpty()) {
            throw new ApiException(404, "订单不存在");
        }
        return found.get(0);
    }

    private OrderRow orderRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new OrderRow(
                rs.getLong("id"),
                rs.getLong("shop_id"),
                rs.getLong("member_id"),
                rs.getString("order_no"),
                rs.getString("order_status"),
                rs.getBigDecimal("goods_amount"),
                rs.getBigDecimal("payable_amount"),
                rs.getBigDecimal("point_discount_amount")
        );
    }

    private CaseRow lockCase(long id, String where, Object... args) {
        Object[] values = new Object[args.length + 1];
        values[0] = id;
        System.arraycopy(args, 0, values, 1, args.length);
        List<CaseRow> found = jdbc.query("""
                SELECT a.id, a.after_sale_no, a.order_id, a.member_id, a.after_sale_type, a.status, a.refund_amount,
                       a.return_tracking_no, o.order_no, o.order_status, o.payable_amount, o.point_discount_amount
                FROM after_sale a
                JOIN sales_order o ON o.id = a.order_id
                WHERE a.id = ? AND %s
                FOR UPDATE
                """.formatted(where), (rs, row) -> new CaseRow(
                rs.getLong("id"),
                rs.getString("after_sale_no"),
                rs.getLong("order_id"),
                rs.getLong("member_id"),
                rs.getString("after_sale_type"),
                rs.getString("status"),
                rs.getBigDecimal("refund_amount"),
                rs.getString("return_tracking_no"),
                rs.getString("order_no"),
                rs.getString("order_status"),
                rs.getBigDecimal("payable_amount"),
                rs.getBigDecimal("point_discount_amount")
        ), values);
        if (found.isEmpty()) {
            throw new ApiException(404, "售后单不存在");
        }
        return found.get(0);
    }

    private static String specName(String json) {
        if (json == null || json.isBlank()) {
            return "";
        }
        int name = json.indexOf("\"skuName\"");
        if (name < 0) {
            return "";
        }
        int colon = json.indexOf(':', name);
        int quote = json.indexOf('"', colon + 1);
        int end = json.indexOf('"', quote + 1);
        if (quote < 0 || end < 0) {
            return "";
        }
        return json.substring(quote + 1, end);
    }

    private static String reasonName(String code) {
        return switch (code == null ? "" : code) {
            case "NOT_WANTED" -> "不想要了";
            case "QUALITY" -> "商品有问题";
            case "MISSING" -> "缺货少件";
            case "CUSTOM" -> "";
            default -> "其他";
        };
    }

    private static String typeName(String type) {
        return switch (type == null ? "" : type) {
            case "RETURN_REFUND" -> "退货退款";
            case "EXCHANGE" -> "换货";
            case "REPAIR" -> "维修";
            case "RESHIP" -> "补寄";
            case "PRICE_PROTECT" -> "价保";
            default -> "仅退款";
        };
    }

    private static String statusName(String status) {
        return switch (status) {
            case "PENDING_MERCHANT" -> "待商家处理";
            case "REJECTED" -> "商家已拒绝";
            case "ARBITRATING" -> "平台仲裁中";
            case "WAIT_RETURN" -> "待寄回";
            case "REFUNDING" -> "退款中";
            case "REFUNDED" -> "已退款";
            case "CLOSED" -> "已关闭";
            default -> status;
        };
    }

    private static String money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String text(String value) {
        return value == null ? "" : value.trim().toUpperCase();
    }

    private static String optional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > 200) {
            throw new ApiException(400, "说明不能超过 200 字");
        }
        return trimmed;
    }

    private static String required(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new ApiException(400, message);
        }
        return value.trim();
    }

    private static String nextNo(String prefix) {
        return prefix + DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(LocalDateTime.now())
                + ThreadLocalRandom.current().nextInt(1000, 10000);
    }

    public record ApplyRequest(String type, String reasonCode, String reasonText, BigDecimal amount, List<ItemLine> items) {
    }

    public record ItemLine(Long orderItemId, Integer quantity) {
    }

    public record ReplyRequest(String reply) {
    }

    public record SettleRequest(Boolean restoreStock) {
    }

    private record Outcome(long caseId, boolean immediate) {
    }

    public record VerdictRequest(String support, String result) {
    }

    private record OrderRow(
            long id,
            long shopId,
            long memberId,
            String orderNo,
            String status,
            BigDecimal goods,
            BigDecimal payable,
            BigDecimal pointAmount
    ) {
    }

    private record ItemRow(
            long id,
            long skuId,
            long spuId,
            String name,
            String spec,
            int quantity,
            int refundedQty,
            BigDecimal amount
    ) {
    }

    private record RefundLine(long orderItemId, long skuId, long spuId, int quantity, BigDecimal amount) {
    }

    private record CaseRow(
            long id,
            String no,
            long orderId,
            long memberId,
            String type,
            String status,
            BigDecimal amount,
            String trackingNo,
            String orderNo,
            String orderStatus,
            BigDecimal payable,
            BigDecimal pointAmount
    ) {
    }

    private static final class TradeServiceStatus {
        private static String name(String status) {
            return switch (status == null ? "" : status) {
                case "PENDING_PAY" -> "待付款";
                case "WAIT_SHIP" -> "待发货";
                case "SHIPPING" -> "配送中";
                case "WAIT_RECEIVE" -> "待收货";
                case "COMPLETED" -> "已完成";
                case "CANCELLED" -> "已关闭";
                case "REFUNDING" -> "退款中";
                case "REFUNDED" -> "已退款";
                default -> status;
            };
        }
    }
}
