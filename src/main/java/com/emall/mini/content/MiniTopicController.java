package com.emall.mini.content;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniTopicController {

    private static final String PUBLISHED = """
            SELECT id, title, summary, cover_url, content_html, extra_json
            FROM content_topic
            WHERE status = 'PUBLISHED'
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    public MiniTopicController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/c/topics")
    public ApiResponse<List<Map<String, Object>>> topics() {
        List<Map<String, Object>> rows = jdbc.query(
                PUBLISHED + " ORDER BY published_at DESC, id DESC",
                (rs, row) -> map(rs.getLong("id"), rs.getString("title"), rs.getString("summary"),
                        rs.getString("cover_url"), rs.getString("extra_json")));
        return ApiResponse.ok(rows);
    }

    @GetMapping("/api/c/topics/home")
    public ApiResponse<Map<String, Object>> homeTopic() {
        List<Map<String, Object>> rows = jdbc.query(
                PUBLISHED + " AND home_show = 1 ORDER BY published_at DESC, id DESC LIMIT 1",
                (rs, row) -> detail(rs.getLong("id"), rs.getString("title"), rs.getString("summary"),
                        rs.getString("cover_url"), rs.getString("extra_json"), rs.getString("content_html")));
        if (rows.isEmpty()) {
            return ApiResponse.ok(null);
        }
        return ApiResponse.ok(rows.get(0));
    }

    @GetMapping("/api/c/topics/{id}")
    public ApiResponse<Map<String, Object>> topic(@PathVariable long id) {
        List<Map<String, Object>> rows = jdbc.query(
                PUBLISHED + " AND id = ?",
                (rs, row) -> detail(rs.getLong("id"), rs.getString("title"), rs.getString("summary"),
                        rs.getString("cover_url"), rs.getString("extra_json"), rs.getString("content_html")),
                id);
        if (rows.isEmpty()) {
            throw new ApiException(404, "专题不存在");
        }
        return ApiResponse.ok(rows.get(0));
    }

    private Map<String, Object> map(long id, String title, String summary, String coverUrl, String extra) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("title", title == null ? "" : title);
        item.put("summary", summary == null ? "" : summary);
        item.put("coverUrl", coverUrl == null ? "" : coverUrl);
        item.put("productIds", productIds(extra));
        return item;
    }

    private Map<String, Object> detail(long id, String title, String summary, String coverUrl, String extra, String contentHtml) {
        Map<String, Object> item = map(id, title, summary, coverUrl, extra);
        item.put("contentHtml", contentHtml == null ? "" : contentHtml);
        return item;
    }

    private List<Long> productIds(String extra) {
        List<Long> ids = new ArrayList<>();
        if (extra == null || extra.isBlank()) {
            return ids;
        }
        try {
            JsonNode node = json.readTree(extra).path("productIds");
            if (node.isArray()) {
                node.forEach(item -> {
                    if (item.canConvertToLong()) {
                        ids.add(item.longValue());
                    }
                });
            }
        } catch (Exception ignored) {
            return List.of();
        }
        return ids;
    }
}
