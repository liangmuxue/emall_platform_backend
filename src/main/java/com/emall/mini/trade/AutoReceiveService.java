package com.emall.mini.trade;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AutoReceiveService {

    public static final int RECEIVE_DAYS = 10;

    private final JdbcTemplate jdbc;
    private final MiniPointsService points;

    public AutoReceiveService(JdbcTemplate jdbc, MiniPointsService points) {
        this.jdbc = jdbc;
        this.points = points;
    }

    @Transactional
    public void confirmDue() {
        List<Map<String, Object>> due = jdbc.query("""
                SELECT id, member_id, order_no, payable_amount, order_status
                FROM sales_order
                WHERE fulfillment_mode = 'EXPRESS'
                  AND order_status IN ('SHIPPING', 'WAIT_RECEIVE')
                  AND shipped_at IS NOT NULL
                  AND shipped_at <= DATE_SUB(NOW(), INTERVAL 10 DAY)
                  AND NOT EXISTS (
                    SELECT 1 FROM after_sale a
                    WHERE a.order_id = sales_order.id
                      AND a.status IN ('PENDING_MERCHANT', 'WAIT_RETURN', 'ARBITRATING', 'REFUNDING')
                  )
                FOR UPDATE
                """, (rs, row) -> Map.of(
                "id", rs.getLong("id"),
                "memberId", rs.getLong("member_id"),
                "orderNo", rs.getString("order_no"),
                "amount", rs.getBigDecimal("payable_amount"),
                "status", rs.getString("order_status")
        ));
        for (Map<String, Object> order : due) {
            long id = ((Number) order.get("id")).longValue();
            String status = String.valueOf(order.get("status"));
            int updated = jdbc.update("""
                    UPDATE sales_order
                    SET order_status = 'COMPLETED', completed_at = NOW()
                    WHERE id = ? AND order_status IN ('SHIPPING', 'WAIT_RECEIVE')
                    """, id);
            if (updated == 0) {
                continue;
            }
            points.grantCompleted(
                    ((Number) order.get("memberId")).longValue(),
                    id,
                    String.valueOf(order.get("orderNo")),
                    (BigDecimal) order.get("amount")
            );
            jdbc.update("""
                    INSERT INTO order_status_log
                    (order_id, from_status, to_status, action, remark, operator_type)
                    VALUES (?, ?, 'COMPLETED', 'RECEIVE', '发货满10天未确认，自动确认收货', 'SYSTEM')
                    """, id, status);
        }
    }
}
