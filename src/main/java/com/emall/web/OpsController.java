package com.emall.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OpsController {

    private final JdbcTemplate jdbc;

    public OpsController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/platform/members")
    public ApiResponse<List<Map<String, Object>>> members() {
        return ApiResponse.ok(jdbc.query("""
                SELECT m.id, m.member_no, m.nickname, m.mobile, m.member_level, m.birthday,
                       (SELECT points_after FROM point_ledger WHERE member_id = m.id ORDER BY id DESC LIMIT 1) points
                FROM member_account m
                ORDER BY m.id
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("memberNo", rs.getString("member_no"));
            item.put("nickname", rs.getString("nickname"));
            item.put("mobile", mask(rs.getString("mobile")));
            item.put("level", rs.getString("member_level"));
            item.put("birthday", rs.getDate("birthday") == null ? "" : rs.getDate("birthday").toString());
            int points = rs.getObject("points") == null ? 0 : rs.getInt("points");
            item.put("points", points);
            return item;
        }));
    }

    @GetMapping("/api/platform/members/{id}/points")
    public ApiResponse<List<Map<String, Object>>> points(@PathVariable long id) {
        return ApiResponse.ok(jdbc.query("""
                SELECT change_type, change_points, point_bucket, points_after, remark, created_at
                FROM point_ledger WHERE member_id = ? ORDER BY id DESC
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", rs.getString("change_type"));
            item.put("points", rs.getInt("change_points"));
            item.put("bucket", bucketName(rs.getString("point_bucket")));
            item.put("balance", rs.getInt("points_after"));
            item.put("remark", rs.getString("remark"));
            item.put("createdAt", String.valueOf(rs.getTimestamp("created_at")).substring(0, 16));
            return item;
        }, id));
    }

    @GetMapping("/api/platform/reviews")
    public ApiResponse<List<Map<String, Object>>> reviews() {
        return ApiResponse.ok(jdbc.query("""
                SELECT r.id, r.review_content, r.product_score, r.delivery_score, r.speed_score, r.status, r.created_at, o.order_no, m.nickname,
                       (SELECT product_name_snapshot FROM sales_order_item WHERE order_id = r.order_id ORDER BY id LIMIT 1) product_name
                FROM product_review r
                JOIN sales_order o ON o.id = r.order_id
                JOIN member_account m ON m.id = r.member_id
                ORDER BY r.id DESC
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("content", rs.getString("review_content"));
            item.put("scores", scoreLine(rs.getObject("product_score"), rs.getObject("delivery_score"), rs.getObject("speed_score")));
            item.put("status", rs.getString("status"));
            item.put("statusName", reviewStatusName(rs.getString("status")));
            item.put("orderNo", rs.getString("order_no"));
            item.put("memberName", rs.getString("nickname"));
            item.put("productName", rs.getString("product_name"));
            item.put("createdAt", String.valueOf(rs.getTimestamp("created_at")).substring(0, 16));
            return item;
        }));
    }

    @PostMapping("/api/platform/reviews/{id}/approve")
    @Transactional
    public ApiResponse<Void> approveReview(@PathVariable long id) {
        int updated = jdbc.update("UPDATE product_review SET status = 'VISIBLE' WHERE id = ? AND status = 'PENDING'", id);
        if (updated == 0) {
            throw new ApiException(400, "这条评价不用再通过");
        }
        return ApiResponse.ok(null);
    }

    @PostMapping("/api/platform/reviews/{id}/reject")
    @Transactional
    public ApiResponse<Void> rejectReview(@PathVariable long id) {
        if (!takeDown(id, "REJECTED", "平台驳回评价并扣回积分")) {
            throw new ApiException(400, "这条评价不用再驳回");
        }
        return ApiResponse.ok(null);
    }

    @PostMapping("/api/platform/reviews/{id}/hide")
    @Transactional
    public ApiResponse<Void> hideReview(@PathVariable long id) {
        List<Map<String, Object>> found = jdbc.query("""
                SELECT r.member_id, r.status, o.order_no
                FROM product_review r JOIN sales_order o ON o.id = r.order_id
                WHERE r.id = ?
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("memberId", rs.getLong("member_id"));
            item.put("status", rs.getString("status"));
            item.put("orderNo", rs.getString("order_no"));
            return item;
        }, id);
        if (found.isEmpty()) {
            throw new ApiException(404, "评价不存在");
        }
        takeDown(id, "HIDDEN", "平台屏蔽评价并扣回积分");
        return ApiResponse.ok(null);
    }

    private boolean takeDown(long id, String status, String remark) {
        List<Map<String, Object>> found = jdbc.query("""
                SELECT r.member_id, r.status, o.order_no
                FROM product_review r JOIN sales_order o ON o.id = r.order_id
                WHERE r.id = ?
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("memberId", rs.getLong("member_id"));
            item.put("status", rs.getString("status"));
            item.put("orderNo", rs.getString("order_no"));
            return item;
        }, id);
        if (found.isEmpty() || status.equals(found.get(0).get("status")) || "HIDDEN".equals(found.get(0).get("status")) || "REJECTED".equals(found.get(0).get("status"))) {
            return false;
        }
        jdbc.update("UPDATE product_review SET status = ? WHERE id = ?", status, id);
        long memberId = ((Number) found.get(0).get("memberId")).longValue();
        String orderNo = String.valueOf(found.get(0).get("orderNo"));
        Integer gained = jdbc.queryForObject("""
                SELECT COALESCE(SUM(change_points), 0) FROM point_ledger
                WHERE member_id = ? AND change_type = 'REVIEW' AND related_no = ?
                """, Integer.class, memberId, orderNo);
        int points = gained == null ? 0 : gained;
        if (points > 0) {
            Integer last = jdbc.queryForObject(
                    "SELECT points_after FROM point_ledger WHERE member_id = ? ORDER BY id DESC LIMIT 1",
                    Integer.class,
                    memberId
            );
            int balance = last == null ? 0 : last;
            int take = Math.min(points, Math.max(balance, 0));
            if (take > 0) {
                jdbc.update("""
                        INSERT INTO point_ledger
                        (ledger_no, member_id, change_type, change_points, point_bucket, points_after, related_no, remark)
                        VALUES (?, ?, 'REVIEW', ?, 'BEHAVIOR', ?, ?, ?)
                        """, "PT" + System.currentTimeMillis(), memberId, -take, balance - take, orderNo, remark);
            }
        }
        return true;
    }

    private static String reviewStatusName(String status) {
        if ("PENDING".equals(status)) {
            return "审核中";
        }
        if ("REJECTED".equals(status)) {
            return "未通过";
        }
        if ("HIDDEN".equals(status)) {
            return "已屏蔽";
        }
        return "已通过";
    }

    @GetMapping("/api/platform/tickets")
    public ApiResponse<List<Map<String, Object>>> tickets() {
        return ApiResponse.ok(jdbc.query("""
                SELECT t.id, t.ticket_no, t.topic, t.content, t.status, t.created_at, m.nickname, m.mobile
                FROM support_ticket t
                JOIN member_account m ON m.id = t.member_id
                ORDER BY t.id DESC
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("ticketNo", rs.getString("ticket_no"));
            item.put("topic", rs.getString("topic"));
            item.put("content", rs.getString("content"));
            item.put("status", rs.getString("status"));
            item.put("memberName", rs.getString("nickname"));
            item.put("mobile", mask(rs.getString("mobile")));
            item.put("createdAt", String.valueOf(rs.getTimestamp("created_at")).substring(0, 16));
            return item;
        }));
    }

    @PostMapping("/api/platform/tickets/{id}/close")
    public ApiResponse<Void> closeTicket(@PathVariable long id) {
        int updated = jdbc.update(
                "UPDATE support_ticket SET status = 'DONE', handled_at = NOW(), handler_id = (SELECT id FROM platform_account ORDER BY id LIMIT 1) WHERE id = ?",
                id
        );
        if (updated == 0) {
            throw new ApiException(404, "工单不存在");
        }
        return ApiResponse.ok(null);
    }

    private static String bucketName(String bucket) {
        return switch (bucket == null ? "" : bucket) {
            case "CONSUMPTION" -> "消费";
            case "CATEGORY" -> "品类加码";
            case "BEHAVIOR" -> "行为";
            default -> bucket;
        };
    }

    private static String scoreLine(Object product, Object delivery, Object speed) {
        if (product == null || delivery == null || speed == null) {
            return "";
        }
        return "商品" + product + "星 · 配送" + delivery + "星 · 速度" + speed + "星";
    }

    private static String mask(String mobile) {
        if (mobile == null || mobile.length() < 7) {
            return mobile == null ? "" : mobile;
        }
        return mobile.substring(0, 3) + "****" + mobile.substring(mobile.length() - 4);
    }

}
