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
import org.springframework.web.bind.annotation.PutMapping;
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

    @GetMapping("/api/platform/contents")
    public ApiResponse<List<Map<String, Object>>> contents() {
        return ApiResponse.ok(jdbc.query("""
                SELECT id, article_type, title, summary, status, start_at, published_at
                FROM content_article ORDER BY id DESC
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("type", rs.getString("article_type"));
            item.put("typeName", typeName(rs.getString("article_type")));
            item.put("title", rs.getString("title"));
            item.put("summary", rs.getString("summary"));
            item.put("status", rs.getString("status"));
            item.put("startAt", rs.getTimestamp("start_at") == null ? "" : String.valueOf(rs.getTimestamp("start_at")).substring(0, 16));
            return item;
        }));
    }

    @PostMapping("/api/platform/contents")
    public ApiResponse<List<Map<String, Object>>> createContent(@RequestBody ContentBody body) {
        String title = required(body.title(), "请填写标题");
        String type = required(body.type(), "请选择类型");
        jdbc.update("""
                INSERT INTO content_article
                (article_type, title, summary, content_html, start_at, status, published_at, created_by)
                VALUES (?, ?, ?, ?, ?, 'PUBLISHED', NOW(), (SELECT id FROM platform_account ORDER BY id LIMIT 1))
                """, type, title, blank(body.summary()), blank(body.content()) == null ? "<p></p>" : body.content(), blank(body.startAt()));
        return contents();
    }

    @GetMapping("/api/platform/reviews")
    public ApiResponse<List<Map<String, Object>>> reviews() {
        return ApiResponse.ok(jdbc.query("""
                SELECT r.id, r.review_content, r.status, r.created_at, o.order_no, m.nickname,
                       (SELECT product_name_snapshot FROM sales_order_item WHERE order_id = r.order_id ORDER BY id LIMIT 1) product_name
                FROM product_review r
                JOIN sales_order o ON o.id = r.order_id
                JOIN member_account m ON m.id = r.member_id
                ORDER BY r.id DESC
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("content", rs.getString("review_content"));
            item.put("status", rs.getString("status"));
            item.put("statusName", "HIDDEN".equals(rs.getString("status")) ? "已屏蔽" : "展示中");
            item.put("orderNo", rs.getString("order_no"));
            item.put("memberName", rs.getString("nickname"));
            item.put("productName", rs.getString("product_name"));
            item.put("createdAt", String.valueOf(rs.getTimestamp("created_at")).substring(0, 16));
            return item;
        }));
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
        if (!"HIDDEN".equals(found.get(0).get("status"))) {
            jdbc.update("UPDATE product_review SET status = 'HIDDEN' WHERE id = ?", id);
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
                            VALUES (?, ?, 'REVIEW', ?, 'BEHAVIOR', ?, ?, '平台屏蔽评价并扣回积分')
                            """, "PT" + System.currentTimeMillis(), memberId, -take, balance - take, orderNo);
                }
            }
        }
        return ApiResponse.ok(null);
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

    private static String typeName(String type) {
        return switch (type == null ? "" : type) {
            case "VIDEO" -> "科普视频";
            case "LIVE" -> "直播";
            case "TOPIC" -> "专题";
            case "POINTS_ACTIVITY" -> "积分活动";
            case "NOTICE" -> "公告";
            default -> type;
        };
    }

    private static String mask(String mobile) {
        if (mobile == null || mobile.length() < 7) {
            return mobile == null ? "" : mobile;
        }
        return mobile.substring(0, 3) + "****" + mobile.substring(mobile.length() - 4);
    }

    private static String required(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new ApiException(400, message);
        }
        return value.trim();
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public record ContentBody(String type, String title, String summary, String content, String startAt) {
    }
}
