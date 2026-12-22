package com.emall.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.emall.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HomeSectionService {

    static final List<Section> DEFAULTS = List.of(
            new Section("tasks", "今日健康任务"),
            new Section("featured", "新品与爆品"),
            new Section("recommended", "营养好物推荐"),
            new Section("science", "科普视频"),
            new Section("hot", "热卖榜单"),
            new Section("advisor", "健康顾问"),
            new Section("topic", "本周选购专题"),
            new Section("notices", "健康咨询")
    );

    private final JdbcTemplate jdbc;

    public HomeSectionService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> all() {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT section_key, title, sort_no, hidden
                FROM home_section
                ORDER BY sort_no, section_key
                """, (rs, index) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", rs.getString("section_key"));
            item.put("title", rs.getString("title"));
            item.put("sortNo", rs.getInt("sort_no"));
            item.put("hidden", rs.getInt("hidden") == 1);
            return item;
        });
        if (rows.isEmpty()) {
            return defaults(false);
        }
        return rows;
    }

    public List<String> visibleKeys() {
        List<String> keys = new ArrayList<>();
        for (Map<String, Object> row : all()) {
            if (!Boolean.TRUE.equals(row.get("hidden"))) {
                keys.add(String.valueOf(row.get("key")));
            }
        }
        return keys;
    }

    @Transactional
    public List<Map<String, Object>> save(List<SectionBody> sections) {
        if (sections == null || sections.size() != DEFAULTS.size()) {
            throw new ApiException(400, "请提交全部首页板块");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (SectionBody section : sections) {
            String key = section == null || section.key() == null ? "" : section.key().trim();
            if (!known(key) || !seen.add(key)) {
                throw new ApiException(400, "首页板块不正确");
            }
        }
        int sort = 1;
        for (SectionBody section : sections) {
            jdbc.update(
                    "UPDATE home_section SET sort_no = ?, hidden = ? WHERE section_key = ?",
                    sort,
                    Boolean.TRUE.equals(section.hidden()) ? 1 : 0,
                    section.key().trim()
            );
            sort += 1;
        }
        return all();
    }

    private static boolean known(String key) {
        for (Section section : DEFAULTS) {
            if (section.key().equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static List<Map<String, Object>> defaults(boolean hidden) {
        List<Map<String, Object>> rows = new ArrayList<>();
        int sort = 1;
        for (Section section : DEFAULTS) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", section.key());
            item.put("title", section.title());
            item.put("sortNo", sort);
            item.put("hidden", hidden);
            rows.add(item);
            sort += 1;
        }
        return rows;
    }

    record Section(String key, String title) {
    }

    public record SectionBody(String key, Boolean hidden) {
    }
}
