package com.emall.web;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.emall.auth.Session;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PlatformContentController {

    private static final Set<String> CATEGORIES = Set.of("PRESSURE", "DIET", "SLEEP", "MALL", "GENERAL");
    private static final Set<String> NOTICE_KINDS = Set.of("ANNOUNCEMENT", "NEWS", "HELP", "POINTS");
    private static final Set<String> STATUSES = Set.of("DRAFT", "PUBLISHED", "OFFLINE");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public PlatformContentController(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping("/api/platform/contents")
    public ApiResponse<List<Map<String, Object>>> contents() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            rows.addAll(query(kind, null));
        }
        rows.sort((left, right) -> {
            int byTime = Long.compare((Long) right.get("_sort"), (Long) left.get("_sort"));
            return byTime == 0 ? Long.compare((Long) right.get("id"), (Long) left.get("id")) : byTime;
        });
        rows.forEach(row -> row.remove("_sort"));
        return ApiResponse.ok(rows);
    }

    @GetMapping("/api/platform/contents/{type}/{id}")
    public ApiResponse<Map<String, Object>> content(@PathVariable String type, @PathVariable long id) {
        return ApiResponse.ok(one(kindOf(type), id));
    }

    @PostMapping("/api/platform/contents")
    @Transactional
    public ApiResponse<List<Map<String, Object>>> createContent(
            HttpServletRequest request,
            @RequestBody ContentBody body
    ) {
        Kind kind = kindOf(blank(body.type()));
        Draft draft = draft(body, kind, true);
        String status = draft.status();
        Timestamp publishedAt = "PUBLISHED".equals(status) ? new Timestamp(System.currentTimeMillis()) : null;
        long operatorId = operatorId(request);
        keepSingleHome(kind, draft.homeShow(), null);
        switch (kind) {
            case VIDEO -> jdbc.update("""
                    INSERT INTO content_video
                    (title, summary, cover_url, media_url, duration_sec, speaker, category, home_show,
                     content_html, status, published_at, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, draft.title(), draft.summary(), draft.coverUrl(), draft.mediaUrl(), draft.durationSec(),
                    draft.speaker(), draft.category(), draft.homeShow() ? 1 : 0, draft.html(), status, publishedAt, operatorId);
            case LIVE -> jdbc.update("""
                    INSERT INTO content_live
                    (title, summary, cover_url, media_url, content_html, start_at, end_at, status, published_at, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, draft.title(), draft.summary(), draft.coverUrl(), draft.mediaUrl(), draft.html(),
                    draft.startAt(), draft.endAt(), status, publishedAt, operatorId);
            case TOPIC -> jdbc.update("""
                    INSERT INTO content_topic
                    (title, summary, cover_url, content_html, extra_json, home_show, status, published_at, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, draft.title(), draft.summary(), draft.coverUrl(), draft.html(), draft.extraJson(),
                    draft.homeShow() ? 1 : 0, status, publishedAt, operatorId);
            case NOTICE -> jdbc.update("""
                    INSERT INTO content_notice
                    (notice_kind, title, summary, cover_url, content_html, status, published_at, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, noticeKind(draft, null), draft.title(), draft.summary(), draft.coverUrl(), draft.html(),
                    status, publishedAt, operatorId);
        }
        return contents();
    }

    @PutMapping("/api/platform/contents/{type}/{id}")
    @Transactional
    public ApiResponse<Map<String, Object>> updateContent(
            @PathVariable String type,
            @PathVariable long id,
            @RequestBody ContentBody body
    ) {
        Kind kind = kindOf(type);
        Map<String, Object> current = one(kind, id);
        Draft draft = draft(body, kind, false);
        String status = draft.status() == null ? String.valueOf(current.get("status")) : draft.status();
        Timestamp publishedAt = publishedAt(current, status);
        keepSingleHome(kind, draft.homeShow(), id);
        int updated = switch (kind) {
            case VIDEO -> jdbc.update("""
                    UPDATE content_video
                    SET title = ?, summary = ?, cover_url = ?, media_url = ?, duration_sec = ?, speaker = ?,
                        category = ?, home_show = ?, content_html = ?, status = ?, published_at = ?
                    WHERE id = ?
                    """, draft.title(), draft.summary(), draft.coverUrl(), draft.mediaUrl(), draft.durationSec(),
                    draft.speaker(), draft.category(), draft.homeShow() ? 1 : 0, draft.html(), status, publishedAt, id);
            case LIVE -> jdbc.update("""
                    UPDATE content_live
                    SET title = ?, summary = ?, cover_url = ?, media_url = ?, content_html = ?,
                        start_at = ?, end_at = ?, status = ?, published_at = ?
                    WHERE id = ?
                    """, draft.title(), draft.summary(), draft.coverUrl(), draft.mediaUrl(), draft.html(),
                    draft.startAt(), draft.endAt(), status, publishedAt, id);
            case TOPIC -> jdbc.update("""
                    UPDATE content_topic
                    SET title = ?, summary = ?, cover_url = ?, content_html = ?, extra_json = ?, home_show = ?,
                        status = ?, published_at = ?
                    WHERE id = ?
                    """, draft.title(), draft.summary(), draft.coverUrl(), draft.html(), draft.extraJson(),
                    draft.homeShow() ? 1 : 0, status, publishedAt, id);
            case NOTICE -> jdbc.update("""
                    UPDATE content_notice
                    SET notice_kind = ?, title = ?, summary = ?, cover_url = ?, content_html = ?,
                        status = ?, published_at = ?
                    WHERE id = ?
                    """, noticeKind(draft, String.valueOf(current.get("noticeKind"))), draft.title(), draft.summary(),
                    draft.coverUrl(), draft.html(), status, publishedAt, id);
        };
        if (updated == 0) {
            throw new ApiException(404, "内容不存在");
        }
        return ApiResponse.ok(one(kind, id));
    }

    @PostMapping("/api/platform/contents/{type}/{id}/status")
    public ApiResponse<Map<String, Object>> changeStatus(
            @PathVariable String type,
            @PathVariable long id,
            @RequestBody StatusBody body
    ) {
        Kind kind = kindOf(type);
        Map<String, Object> current = one(kind, id);
        String status = enumOrNull(blank(body.status()), STATUSES, "状态不正确");
        if (status == null) {
            throw new ApiException(400, "请选择状态");
        }
        Timestamp publishedAt = publishedAt(current, status);
        String table = switch (kind) {
            case VIDEO -> "content_video";
            case LIVE -> "content_live";
            case TOPIC -> "content_topic";
            case NOTICE -> "content_notice";
        };
        int updated = jdbc.update(
                "UPDATE " + table + " SET status = ?, published_at = ? WHERE id = ?",
                status,
                publishedAt,
                id
        );
        if (updated == 0) {
            throw new ApiException(404, "内容不存在");
        }
        return ApiResponse.ok(one(kind, id));
    }

    private void keepSingleHome(Kind kind, boolean homeShow, Long exceptId) {
        if (!homeShow || (kind != Kind.VIDEO && kind != Kind.TOPIC)) {
            return;
        }
        String table = kind == Kind.VIDEO ? "content_video" : "content_topic";
        if (exceptId == null) {
            jdbc.update("UPDATE " + table + " SET home_show = 0 WHERE home_show = 1");
            return;
        }
        jdbc.update("UPDATE " + table + " SET home_show = 0 WHERE home_show = 1 AND id <> ?", exceptId);
    }

    private List<Map<String, Object>> query(Kind kind, Long id) {
        String sql = switch (kind) {
            case VIDEO -> """
                    SELECT id, title, summary, cover_url, media_url, duration_sec, speaker, category, home_show,
                           content_html, status, published_at, created_at
                    FROM content_video
                    """;
            case LIVE -> """
                    SELECT id, title, summary, cover_url, media_url, content_html, start_at, end_at,
                           status, published_at, created_at
                    FROM content_live
                    """;
            case TOPIC -> """
                    SELECT id, title, summary, cover_url, content_html, extra_json, home_show, status, published_at, created_at
                    FROM content_topic
                    """;
            case NOTICE -> """
                    SELECT id, notice_kind, title, summary, cover_url, content_html,
                           status, published_at, created_at
                    FROM content_notice
                    """;
        };
        if (id != null) {
            sql += " WHERE id = ?";
            return jdbc.query(sql, (rs, row) -> mapRow(rs, kind), id);
        }
        return jdbc.query(sql, (rs, row) -> mapRow(rs, kind));
    }

    private Map<String, Object> one(Kind kind, long id) {
        List<Map<String, Object>> rows = query(kind, id);
        if (rows.isEmpty()) {
            throw new ApiException(404, "内容不存在");
        }
        Map<String, Object> item = rows.get(0);
        item.remove("_sort");
        return item;
    }

    private Map<String, Object> mapRow(ResultSet rs, Kind kind) throws SQLException {
        long id = rs.getLong("id");
        String noticeKind = kind == Kind.NOTICE ? rs.getString("notice_kind") : "";
        String extra = kind == Kind.TOPIC ? rs.getString("extra_json") : null;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("rowKey", kind.name() + "-" + id);
        item.put("type", "POINTS".equals(noticeKind) ? "POINTS_ACTIVITY" : kind.name());
        item.put("typeName", typeName(kind.name(), noticeKind));
        item.put("title", rs.getString("title"));
        item.put("summary", text(rs.getString("summary")));
        item.put("content", rs.getString("content_html"));
        item.put("coverUrl", text(rs.getString("cover_url")));
        item.put("mediaUrl", kind == Kind.VIDEO || kind == Kind.LIVE ? text(rs.getString("media_url")) : "");
        Integer durationSec = null;
        if (kind == Kind.VIDEO && rs.getObject("duration_sec") != null) {
            durationSec = rs.getInt("duration_sec");
        }
        item.put("durationSec", durationSec);
        item.put("speaker", kind == Kind.VIDEO ? text(rs.getString("speaker")) : "");
        item.put("category", kind == Kind.VIDEO ? text(rs.getString("category")) : "");
        item.put("homeShow", (kind == Kind.VIDEO || kind == Kind.TOPIC) && rs.getBoolean("home_show"));
        item.put("startAt", kind == Kind.LIVE ? timeText(rs.getTimestamp("start_at")) : "");
        item.put("endAt", kind == Kind.LIVE ? timeText(rs.getTimestamp("end_at")) : "");
        item.put("productIds", kind == Kind.TOPIC ? productIds(extra) : List.of());
        item.put("noticeKind", noticeKind == null ? "" : noticeKind);
        item.put("status", rs.getString("status"));
        item.put("statusName", statusName(rs.getString("status")));
        item.put("publishedAt", timeText(rs.getTimestamp("published_at")));
        item.put("createdAt", timeText(rs.getTimestamp("created_at")));
        Timestamp createdAt = rs.getTimestamp("created_at");
        item.put("_sort", createdAt == null ? 0L : createdAt.getTime());
        return item;
    }

    private Draft draft(ContentBody body, Kind kind, boolean creating) {
        String title = required(body.title(), "请填写标题");
        if (title.length() > 200) {
            throw new ApiException(400, "标题请控制在 200 字以内");
        }
        Integer duration = body.durationSec();
        if (duration != null && (duration < 0 || duration > 86400)) {
            throw new ApiException(400, "时长请填写 0 到 86400 秒");
        }
        Timestamp startAt = time(body.startAt(), "开始时间");
        Timestamp endAt = time(body.endAt(), "结束时间");
        if (startAt != null && endAt != null && !endAt.after(startAt)) {
            throw new ApiException(400, "结束时间要晚于开始时间");
        }
        String status = blank(body.status());
        if (status == null && creating) {
            status = "PUBLISHED";
        }
        String html = blank(body.content());
        return new Draft(
                title,
                limit(blank(body.summary()), 500, "摘要请控制在 500 字以内"),
                html == null ? "<p></p>" : html,
                limit(blank(body.coverUrl()), 500, "封面地址过长"),
                limit(blank(body.mediaUrl()), 500, "播放地址过长"),
                kind == Kind.VIDEO ? duration : null,
                kind == Kind.VIDEO ? limit(blank(body.speaker()), 80, "讲师姓名请控制在 80 字以内") : null,
                kind == Kind.VIDEO ? enumOrNull(blank(body.category()), CATEGORIES, "视频分类不正确") : null,
                (kind == Kind.VIDEO || kind == Kind.TOPIC) && Boolean.TRUE.equals(body.homeShow()),
                kind == Kind.LIVE ? startAt : null,
                kind == Kind.LIVE ? endAt : null,
                extraJson(body, kind),
                noticeKindOf(body, kind),
                enumOrNull(status, STATUSES, "状态不正确")
        );
    }

    private String extraJson(ContentBody body, Kind kind) {
        if (kind == Kind.TOPIC) {
            return productJson(body.productIds() == null ? List.of() : body.productIds());
        }
        return null;
    }

    private static String noticeKindOf(ContentBody body, Kind kind) {
        if (kind != Kind.NOTICE) {
            return null;
        }
        if ("POINTS_ACTIVITY".equals(body.type())) {
            return "POINTS";
        }
        return enumOrNull(blank(body.noticeKind()), NOTICE_KINDS, "通知类型不正确");
    }

    private static String noticeKind(Draft draft, String current) {
        if (draft.noticeKind() != null) {
            return draft.noticeKind();
        }
        if (current != null && !current.isBlank()) {
            return current;
        }
        return "ANNOUNCEMENT";
    }

    private String productJson(List<Long> productIds) {
        List<Long> ids = new ArrayList<>();
        for (Long productId : productIds) {
            if (productId == null || productId <= 0) {
                throw new ApiException(400, "商品编号不正确");
            }
            if (!ids.contains(productId)) {
                ids.add(productId);
            }
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("productIds", ids);
        try {
            return json.writeValueAsString(extra);
        } catch (JsonProcessingException exception) {
            throw new ApiException(400, "商品编号不正确");
        }
    }

    private List<Long> productIds(String extra) {
        if (extra == null || extra.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = json.readTree(extra).path("productIds");
            if (!node.isArray()) {
                return List.of();
            }
            List<Long> ids = new ArrayList<>();
            for (JsonNode item : node) {
                if (item.canConvertToLong()) {
                    ids.add(item.longValue());
                }
            }
            return ids;
        } catch (JsonProcessingException exception) {
            return List.of();
        }
    }

    private Timestamp publishedAt(Map<String, Object> current, String status) {
        String text = String.valueOf(current.get("publishedAt"));
        Timestamp currentValue = text.isBlank() || "null".equals(text) ? null : Timestamp.valueOf(text);
        if ("PUBLISHED".equals(status) && currentValue == null) {
            return new Timestamp(System.currentTimeMillis());
        }
        return currentValue;
    }

    private long operatorId(HttpServletRequest request) {
        Object value = request.getAttribute(Session.ATTR);
        if (value instanceof Session session) {
            return session.accountId();
        }
        Long id = jdbc.queryForObject("SELECT id FROM platform_account ORDER BY id LIMIT 1", Long.class);
        if (id == null) {
            throw new ApiException(400, "还没有平台账号");
        }
        return id;
    }

    private static Kind kindOf(String type) {
        return switch (type == null ? "" : type.trim().toUpperCase()) {
            case "VIDEO" -> Kind.VIDEO;
            case "LIVE" -> Kind.LIVE;
            case "TOPIC" -> Kind.TOPIC;
            case "NOTICE", "POINTS_ACTIVITY" -> Kind.NOTICE;
            default -> throw new ApiException(400, "请选择类型");
        };
    }

    private static String typeName(String type, String noticeKind) {
        if ("NOTICE".equals(type)) {
            return switch (noticeKind == null ? "" : noticeKind) {
                case "NEWS" -> "资讯";
                case "HELP" -> "帮助";
                case "POINTS" -> "积分活动";
                default -> "公告";
            };
        }
        return switch (type) {
            case "VIDEO" -> "科普视频";
            case "LIVE" -> "直播";
            case "TOPIC" -> "专题";
            default -> type;
        };
    }

    private static String statusName(String status) {
        return switch (status == null ? "" : status) {
            case "DRAFT" -> "草稿";
            case "PUBLISHED" -> "已发布";
            case "OFFLINE" -> "已下线";
            default -> status;
        };
    }

    private static Timestamp time(String value, String label) {
        String text = blank(value);
        if (text == null) {
            return null;
        }
        text = text.replace('T', ' ');
        if (text.length() == 16) {
            text = text + ":00";
        }
        try {
            return Timestamp.valueOf(text);
        } catch (IllegalArgumentException exception) {
            throw new ApiException(400, label + "格式应为 2026-12-04 19:30:00");
        }
    }

    private static String timeText(Timestamp value) {
        if (value == null) {
            return "";
        }
        String text = value.toString();
        return text.length() >= 19 ? text.substring(0, 19) : text;
    }

    private static String text(String value) {
        return value == null ? "" : value;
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

    private static String limit(String value, int max, String message) {
        if (value != null && value.length() > max) {
            throw new ApiException(400, message);
        }
        return value;
    }

    private static String enumOrNull(String value, Set<String> allowed, String message) {
        if (value == null) {
            return null;
        }
        if (!allowed.contains(value)) {
            throw new ApiException(400, message);
        }
        return value;
    }

    private enum Kind {
        VIDEO, LIVE, TOPIC, NOTICE
    }

    private record Draft(
            String title,
            String summary,
            String html,
            String coverUrl,
            String mediaUrl,
            Integer durationSec,
            String speaker,
            String category,
            boolean homeShow,
            Timestamp startAt,
            Timestamp endAt,
            String extraJson,
            String noticeKind,
            String status
    ) {
    }

    public record ContentBody(
            String type,
            String title,
            String summary,
            String content,
            String coverUrl,
            String mediaUrl,
            Integer durationSec,
            String speaker,
            String category,
            Boolean homeShow,
            String startAt,
            String endAt,
            List<Long> productIds,
            String noticeKind,
            String status
    ) {
    }

    public record StatusBody(String status) {
    }
}
