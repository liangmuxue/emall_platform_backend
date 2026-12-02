package com.emall.mini.trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class MiniPointsService {

    private final JdbcTemplate jdbc;

    public MiniPointsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void grantCompleted(long memberId, long orderId, String orderNo, BigDecimal paid) {
        Integer exists = jdbc.queryForObject("""
                SELECT COUNT(*) FROM point_ledger
                WHERE member_id = ? AND change_type = 'ORDER_GAIN' AND related_no = ?
                """, Integer.class, memberId, orderNo);
        if (exists != null && exists > 0) {
            refreshLevel(memberId);
            return;
        }
        BigDecimal goods = jdbc.queryForObject(
                "SELECT goods_amount FROM sales_order WHERE id = ?",
                BigDecimal.class,
                orderId
        );
        BigDecimal zone = jdbc.queryForObject(
                "SELECT COALESCE(SUM(item_amount), 0) FROM sales_order_item WHERE order_id = ? AND in_points_zone = 1",
                BigDecimal.class,
                orderId
        );
        List<MemberRate> members = jdbc.query(
                "SELECT member_level, birthday FROM member_account WHERE id = ?",
                (rs, row) -> new MemberRate(rs.getString("member_level"), rs.getDate("birthday")),
                memberId
        );
        MemberRate member = members.isEmpty() ? new MemberRate("普通会员", null) : members.get(0);
        BigDecimal amount = paid == null ? BigDecimal.ZERO : paid;
        int consumption = Math.min(500, amount.multiply(rateOf(member)).setScale(0, RoundingMode.DOWN).intValue());
        BigDecimal zonePaid = goods == null || goods.signum() == 0 || zone == null
                ? BigDecimal.ZERO
                : amount.multiply(zone).divide(goods, 2, RoundingMode.DOWN);
        int category = Math.min(1000, zonePaid.setScale(0, RoundingMode.DOWN).intValue() * 2);
        int after = lastPoints(memberId);
        if (consumption > 0) {
            after += consumption;
            writeGain(memberId, consumption, after, "CONSUMPTION", orderNo, "订单完成获得消费积分");
        }
        if (category > 0) {
            after += category;
            writeGain(memberId, category, after, "CATEGORY", orderNo, "订单完成获得品类加码");
        }
        refreshLevel(memberId);
    }

    private void refreshLevel(long memberId) {
        BigDecimal paid = jdbc.queryForObject("""
                SELECT COALESCE(SUM(paid_amount), 0) FROM sales_order
                WHERE member_id = ? AND order_status = 'COMPLETED'
                  AND completed_at >= DATE_SUB(NOW(), INTERVAL 12 MONTH)
                """, BigDecimal.class, memberId);
        BigDecimal total = paid == null ? BigDecimal.ZERO : paid;
        String level = total.compareTo(new BigDecimal("2000")) >= 0
                ? "金卡会员"
                : total.compareTo(new BigDecimal("500")) >= 0 ? "银卡会员" : "普通会员";
        jdbc.update("UPDATE member_account SET member_level = ? WHERE id = ?", level, memberId);
    }

    private static BigDecimal rateOf(MemberRate member) {
        boolean birthdayMonth = member.birthday() != null
                && member.birthday().toLocalDate().getMonthValue() == LocalDate.now().getMonthValue();
        return switch (member.level() == null ? "" : member.level()) {
            case "金卡会员" -> new BigDecimal("1.5");
            case "银卡会员" -> birthdayMonth ? new BigDecimal("2") : new BigDecimal("1.2");
            default -> BigDecimal.ONE;
        };
    }

    private int lastPoints(long memberId) {
        List<Integer> last = jdbc.query(
                "SELECT points_after FROM point_ledger WHERE member_id = ? ORDER BY id DESC LIMIT 1",
                (rs, row) -> rs.getInt("points_after"),
                memberId
        );
        return last.isEmpty() ? 0 : last.get(0);
    }

    private void writeGain(long memberId, int points, int after, String bucket, String orderNo, String remark) {
        jdbc.update("""
                INSERT INTO point_ledger
                (ledger_no, member_id, change_type, change_points, point_bucket, points_after, expire_at, related_no, remark)
                VALUES (?, ?, 'ORDER_GAIN', ?, ?, ?, DATE_ADD(NOW(), INTERVAL 1 YEAR), ?, ?)
                """, nextNo(), memberId, points, bucket, after, orderNo, remark);
    }

    private static String nextNo() {
        return "PT" + DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(LocalDateTime.now())
                + ThreadLocalRandom.current().nextInt(1000, 10000);
    }

    private record MemberRate(String level, Date birthday) {
    }
}
