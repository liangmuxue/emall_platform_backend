package com.emall.mini.content;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import java.sql.ResultSet;
import java.sql.SQLException;

import com.emall.api.ApiResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniVideoController {

    private final JdbcTemplate jdbc;

    public MiniVideoController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/c/videos")
    public ApiResponse<List<Map<String, Object>>> videos() {
        return ApiResponse.ok(jdbc.query(PUBLISHED + " ORDER BY published_at DESC, id DESC", (rs, row) -> map(rs)));
    }

    @GetMapping("/api/c/videos/home")
    public ApiResponse<Map<String, Object>> homeVideo() {
        List<Map<String, Object>> rows = jdbc.query(
                PUBLISHED + " AND home_show = 1 ORDER BY published_at DESC, id DESC LIMIT 1",
                (rs, row) -> map(rs));
        if (rows.isEmpty()) {
            return ApiResponse.ok(null);
        }
        return ApiResponse.ok(rows.get(0));
    }

    private static final String PUBLISHED = """
            SELECT id, title, summary, cover_url, media_url, duration_sec, speaker, category
            FROM content_video
            WHERE status = 'PUBLISHED'
            """;

    private static Map<String, Object> map(ResultSet rs) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        Integer duration = rs.getObject("duration_sec") == null ? null : rs.getInt("duration_sec");
        String category = text(rs.getString("category"));
        item.put("id", rs.getLong("id"));
        item.put("title", text(rs.getString("title")));
        item.put("summary", text(rs.getString("summary")));
        item.put("coverUrl", text(rs.getString("cover_url")));
        item.put("mediaUrl", text(rs.getString("media_url")));
        item.put("durationSec", duration);
        item.put("durationText", durationText(duration));
        item.put("speaker", text(rs.getString("speaker")));
        item.put("category", category);
        item.put("categoryName", categoryName(category));
        return item;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String categoryName(String category) {
        return switch (category) {
            case "PRESSURE" -> "三高管理";
            case "DIET" -> "营养饮食";
            case "SLEEP" -> "睡眠养护";
            case "MALL" -> "商城介绍";
            case "GENERAL" -> "健康科普";
            default -> "科普视频";
        };
    }

    private static String durationText(Integer seconds) {
        if (seconds == null || seconds < 0) {
            return "";
        }
        int minutes = seconds / 60;
        int rest = seconds % 60;
        if (minutes <= 0) {
            return rest + " 秒";
        }
        if (rest == 0) {
            return minutes + " 分钟";
        }
        return minutes + " 分 " + rest + " 秒";
    }
}
