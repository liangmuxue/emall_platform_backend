package com.emall.mini.content;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniNoticeController {

    private static final String PUBLISHED = """
            SELECT id, notice_kind, title, summary, cover_url, content_html
            FROM content_notice
            WHERE status = 'PUBLISHED'
            """;

    private final JdbcTemplate jdbc;

    public MiniNoticeController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/c/notices")
    public ApiResponse<List<Map<String, Object>>> notices() {
        List<Map<String, Object>> rows = jdbc.query(
                PUBLISHED + " ORDER BY published_at DESC, id DESC",
                (rs, row) -> card(rs.getLong("id"), rs.getString("notice_kind"), rs.getString("title"),
                        rs.getString("summary"), rs.getString("cover_url")));
        return ApiResponse.ok(rows);
    }

    @GetMapping("/api/c/notices/{id}")
    public ApiResponse<Map<String, Object>> notice(@PathVariable long id) {
        List<Map<String, Object>> rows = jdbc.query(
                PUBLISHED + " AND id = ?",
                (rs, row) -> {
                    Map<String, Object> item = card(rs.getLong("id"), rs.getString("notice_kind"),
                            rs.getString("title"), rs.getString("summary"), rs.getString("cover_url"));
                    String html = rs.getString("content_html");
                    item.put("contentHtml", html == null ? "" : html);
                    return item;
                },
                id);
        if (rows.isEmpty()) {
            throw new ApiException(404, "内容不存在");
        }
        return ApiResponse.ok(rows.get(0));
    }

    private Map<String, Object> card(long id, String kind, String title, String summary, String coverUrl) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("kindName", kindName(kind));
        item.put("title", title == null ? "" : title);
        item.put("summary", summary == null ? "" : summary);
        item.put("coverUrl", coverUrl == null ? "" : coverUrl);
        return item;
    }

    private static String kindName(String kind) {
        return switch (kind == null ? "" : kind) {
            case "NEWS" -> "资讯";
            case "HELP" -> "帮助";
            case "POINTS" -> "积分活动";
            default -> "公告";
        };
    }
}
