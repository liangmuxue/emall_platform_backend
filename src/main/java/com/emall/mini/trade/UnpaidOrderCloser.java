package com.emall.mini.trade;

import java.util.List;

import com.emall.trade.MarketingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UnpaidOrderCloser {

    public static final long PAY_WINDOW_MS = 15L * 60 * 1000;

    private final JdbcTemplate jdbc;
    private final MarketingService marketing;

    public UnpaidOrderCloser(JdbcTemplate jdbc, MarketingService marketing) {
        this.jdbc = jdbc;
        this.marketing = marketing;
    }

    @Transactional
    public void closeExpired() {
        List<Long> ids = jdbc.query("""
                SELECT id FROM sales_order
                WHERE order_status = 'PENDING_PAY'
                  AND created_at <= DATE_SUB(NOW(), INTERVAL 15 MINUTE)
                FOR UPDATE
                """, (rs, row) -> rs.getLong("id"));
        for (Long id : ids) {
            int updated = jdbc.update("""
                    UPDATE sales_order
                    SET order_status = 'CANCELLED', cancelled_at = NOW()
                    WHERE id = ? AND order_status = 'PENDING_PAY'
                    """, id);
            if (updated == 0) {
                continue;
            }
            marketing.release(id);
            jdbc.update("""
                    INSERT INTO order_status_log
                    (order_id, from_status, to_status, action, remark, operator_type)
                    VALUES (?, 'PENDING_PAY', 'CANCELLED', 'TIMEOUT', '超过15分钟未支付，自动取消', 'SYSTEM')
                    """, id);
        }
    }
}
