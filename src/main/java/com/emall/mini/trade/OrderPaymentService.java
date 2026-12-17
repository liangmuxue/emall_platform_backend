package com.emall.mini.trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderPaymentService {

    private final JdbcTemplate jdbc;
    private final WechatPayClient wechat;

    public OrderPaymentService(JdbcTemplate jdbc, WechatPayClient wechat) {
        this.jdbc = jdbc;
        this.wechat = wechat;
    }

    @Transactional
    public Map<String, Object> prepay(long memberId, long orderId) {
        Map<String, Object> order = lock(orderId, memberId);
        if (!"PENDING_PAY".equals(order.get("status"))) {
            if ("CANCELLED".equals(order.get("status"))) {
                throw new ApiException(400, "订单已关闭");
            }
            throw new ApiException(400, "这笔订单不用再支付");
        }
        BigDecimal payable = (BigDecimal) order.get("amount");
        int fen = fen(payable);
        if (fen <= 0) {
            settle(orderId, memberId, payable, "", "PENDING_PAY");
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("paid", true);
            done.put("id", orderId);
            done.put("status", "WAIT_SHIP");
            return done;
        }
        String openid = jdbc.query(
                "SELECT wechat_openid FROM member_account WHERE id = ?",
                (rs, row) -> rs.getString("wechat_openid"),
                memberId
        ).stream().findFirst().orElse("");
        if (openid == null || openid.isBlank()) {
            throw new ApiException(400, "请重新登录后再支付");
        }
        String name = jdbc.query(
                "SELECT product_name_snapshot FROM sales_order_item WHERE order_id = ? ORDER BY id LIMIT 1",
                (rs, row) -> rs.getString("product_name_snapshot"),
                orderId
        ).stream().findFirst().orElse("颐健优选");
        if (name == null || name.isBlank()) {
            name = "颐健优选";
        }
        if (name.length() > 40) {
            name = name.substring(0, 40);
        }
        Map<String, String> params = wechat.jsapi(String.valueOf(order.get("orderNo")), name, fen, openid);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("paid", false);
        data.put("id", orderId);
        data.putAll(params);
        return data;
    }

    @Transactional
    public Map<String, Object> confirm(long memberId, long orderId) {
        Map<String, Object> order = lock(orderId, memberId);
        if (!"PENDING_PAY".equals(order.get("status"))) {
            if ("PAID".equals(order.get("payment"))) {
                return Map.of("id", orderId, "status", "WAIT_SHIP", "statusName", "待发货");
            }
            if ("CANCELLED".equals(order.get("status"))
                    && "SUCCESS".equals(wechat.tradeState(String.valueOf(order.get("orderNo"))))) {
                settle(orderId, memberId, (BigDecimal) order.get("amount"), "", "CANCELLED");
                return Map.of("id", orderId, "status", "WAIT_SHIP", "statusName", "待发货");
            }
            throw new ApiException(400, "这笔订单不用再支付");
        }
        String state = wechat.tradeState(String.valueOf(order.get("orderNo")));
        if (!"SUCCESS".equals(state)) {
            throw new ApiException(400, "支付尚未完成");
        }
        settle(orderId, memberId, (BigDecimal) order.get("amount"), "", "PENDING_PAY");
        return Map.of("id", orderId, "status", "WAIT_SHIP", "statusName", "待发货");
    }

    @Transactional
    public void notifyPaid(JsonNode transaction) {
        if (!"SUCCESS".equals(transaction.path("trade_state").asText())) {
            return;
        }
        String orderNo = transaction.path("out_trade_no").asText("");
        int fen = transaction.path("amount").path("total").asInt(-1);
        String transactionId = transaction.path("transaction_id").asText("");
        List<Map<String, Object>> found = jdbc.query("""
                SELECT id, member_id, payable_amount, order_status
                FROM sales_order WHERE order_no = ? FOR UPDATE
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("memberId", rs.getLong("member_id"));
            item.put("amount", rs.getBigDecimal("payable_amount"));
            item.put("status", rs.getString("order_status"));
            return item;
        }, orderNo);
        if (found.isEmpty()) {
            throw new ApiException(404, "订单不存在");
        }
        Map<String, Object> order = found.get(0);
        String status = String.valueOf(order.get("status"));
        if (!"PENDING_PAY".equals(status) && !"CANCELLED".equals(status)) {
            return;
        }
        if (fen( (BigDecimal) order.get("amount")) != fen) {
            throw new ApiException(400, "支付金额和订单不一致");
        }
        long paidBy = payerOf(transaction.path("payer").path("openid").asText(""));
        if (paidBy <= 0) {
            paidBy = ((Number) order.get("memberId")).longValue();
        }
        settle(((Number) order.get("id")).longValue(), paidBy,
                (BigDecimal) order.get("amount"), transactionId, status);
    }

    private long payerOf(String openid) {
        if (openid == null || openid.isBlank()) {
            return 0;
        }
        List<Long> found = jdbc.query(
                "SELECT id FROM member_account WHERE wechat_openid = ? LIMIT 1",
                (rs, row) -> rs.getLong("id"),
                openid
        );
        return found.isEmpty() ? 0 : found.get(0);
    }

    private Map<String, Object> lock(long orderId, long memberId) {
        List<Map<String, Object>> found = jdbc.query("""
                SELECT order_no, member_id, payable_amount, order_status, payment_status
                FROM sales_order WHERE id = ? FOR UPDATE
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("orderNo", rs.getString("order_no"));
            item.put("ownerId", rs.getLong("member_id"));
            item.put("amount", rs.getBigDecimal("payable_amount"));
            item.put("status", rs.getString("order_status"));
            item.put("payment", rs.getString("payment_status"));
            return item;
        }, orderId);
        if (found.isEmpty() || !canPay(found.get(0), orderId, memberId)) {
            throw new ApiException(404, "订单不存在");
        }
        return found.get(0);
    }

    private boolean canPay(Map<String, Object> order, long orderId, long memberId) {
        if (((Number) order.get("ownerId")).longValue() == memberId) {
            return true;
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM family_procurement WHERE order_id = ? AND payer_member_id = ?",
                Integer.class,
                orderId,
                memberId
        );
        return count != null && count > 0;
    }

    private void settle(long orderId, long memberId, BigDecimal amount, String transactionId, String fromStatus) {
        List<Map<String, Object>> lines = jdbc.query(
                "SELECT sku_id, spu_id, quantity FROM sales_order_item WHERE order_id = ?",
                (rs, row) -> Map.of(
                        "skuId", rs.getLong("sku_id"),
                        "spuId", rs.getLong("spu_id"),
                        "quantity", rs.getInt("quantity")
                ),
                orderId
        );
        for (Map<String, Object> line : lines) {
            int updated = jdbc.update(
                    "UPDATE inventory_stock SET available_qty = available_qty - ? WHERE sku_id = ? AND available_qty >= ?",
                    line.get("quantity"),
                    line.get("skuId"),
                    line.get("quantity")
            );
            if (updated == 0) {
                throw new ApiException(400, "库存不足");
            }
            jdbc.update(
                    "UPDATE product_spu SET sold_count = sold_count + ? WHERE id = ?",
                    line.get("quantity"),
                    line.get("spuId")
            );
        }
        jdbc.update("""
                UPDATE sales_order
                SET order_status = 'WAIT_SHIP', payment_status = 'PAID', paid_amount = payable_amount, paid_at = NOW(),
                    cancelled_at = NULL
                WHERE id = ? AND order_status = ?
                """, orderId, fromStatus);
        String paymentNo = transactionId == null || transactionId.isBlank()
                ? "PAY" + System.currentTimeMillis()
                : transactionId;
        jdbc.update("""
                INSERT INTO payment_record
                (payment_no, member_id, order_id, trade_type, pay_channel, amount, status, paid_at)
                VALUES (?, ?, ?, 'ORDER_PAY', 'WECHAT', ?, 'SUCCESS', NOW())
                """, paymentNo, memberId, orderId, amount);
        jdbc.update("""
                INSERT INTO order_status_log
                (order_id, from_status, to_status, action, remark, operator_type, member_operator_id)
                VALUES (?, ?, 'WAIT_SHIP', 'PAY', '微信支付成功', 'MEMBER', ?)
                """, orderId, fromStatus, memberId);
        jdbc.update("""
                UPDATE family_procurement
                SET status = 'ORDERED'
                WHERE order_id = ? AND status = 'PENDING'
                """, orderId);
    }

    private static int fen(BigDecimal amount) {
        if (amount == null) {
            return 0;
        }
        return amount.movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValue();
    }
}
