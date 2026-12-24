package com.emall.trade;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AfterSaleReasonService {

    private static final int MAX_REASONS = 20;

    private final JdbcTemplate jdbc;

    public AfterSaleReasonService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> platformList() {
        return jdbc.query("""
                SELECT id, reason_text, sort_no, enabled
                FROM after_sale_reason
                ORDER BY sort_no, id
                """, (rs, index) -> row(
                rs.getLong("id"),
                rs.getString("reason_text"),
                rs.getInt("sort_no"),
                rs.getInt("enabled") == 1
        ));
    }

    public List<Map<String, Object>> enabledList() {
        return jdbc.query("""
                SELECT id, reason_text
                FROM after_sale_reason
                WHERE enabled = 1
                ORDER BY sort_no, id
                """, (rs, index) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("text", rs.getString("reason_text"));
            return item;
        });
    }

    public String enabledText(Long id) {
        if (id == null || id <= 0) {
            throw new ApiException(400, "请选择申请原因");
        }
        List<String> found = jdbc.query(
                "SELECT reason_text FROM after_sale_reason WHERE id = ? AND enabled = 1",
                (rs, index) -> rs.getString("reason_text"),
                id
        );
        if (found.isEmpty() || found.get(0) == null || found.get(0).isBlank()) {
            throw new ApiException(400, "请选择申请原因");
        }
        return found.get(0).trim();
    }

    @Transactional
    public List<Map<String, Object>> save(List<ReasonBody> reasons) {
        if (reasons == null || reasons.isEmpty() || reasons.size() > MAX_REASONS) {
            throw new ApiException(400, "申请原因请保留 1 到 20 条");
        }
        List<Prepared> prepared = new ArrayList<>();
        boolean anyEnabled = false;
        for (ReasonBody reason : reasons) {
            String text = textOf(reason);
            boolean enabled = reason == null || reason.enabled() == null || reason.enabled();
            if (enabled) {
                anyEnabled = true;
            }
            prepared.add(new Prepared(reason == null ? null : reason.id(), text, enabled));
        }
        if (!anyEnabled) {
            throw new ApiException(400, "请至少启用一条申请原因");
        }
        List<Long> keep = new ArrayList<>();
        int sort = 1;
        for (Prepared reason : prepared) {
            if (reason.id() != null && reason.id() > 0) {
                int updated = jdbc.update(
                        "UPDATE after_sale_reason SET reason_text = ?, sort_no = ?, enabled = ? WHERE id = ?",
                        reason.text(),
                        sort,
                        reason.enabled() ? 1 : 0,
                        reason.id()
                );
                if (updated == 0) {
                    throw new ApiException(400, "申请原因不存在");
                }
                keep.add(reason.id());
            } else {
                jdbc.update(
                        "INSERT INTO after_sale_reason (reason_text, sort_no, enabled) VALUES (?, ?, ?)",
                        reason.text(),
                        sort,
                        reason.enabled() ? 1 : 0
                );
                Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                if (id != null) {
                    keep.add(id);
                }
            }
            sort++;
        }
        if (keep.isEmpty()) {
            throw new ApiException(400, "申请原因请保留 1 到 20 条");
        }
        jdbc.update(
                "DELETE FROM after_sale_reason WHERE id NOT IN (" + placeholders(keep.size()) + ")",
                keep.toArray()
        );
        return platformList();
    }

    private static String textOf(ReasonBody reason) {
        String text = reason == null || reason.text() == null ? "" : reason.text().trim();
        if (text.isEmpty() || text.length() > 40) {
            throw new ApiException(400, "申请原因请填写 1 到 40 个字");
        }
        return text;
    }

    private static Map<String, Object> row(long id, String text, int sortNo, boolean enabled) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("text", text);
        item.put("sortNo", sortNo);
        item.put("enabled", enabled);
        return item;
    }

    private static String placeholders(int size) {
        return String.join(",", java.util.Collections.nCopies(size, "?"));
    }

    public record ReasonBody(Long id, String text, Boolean enabled) {
    }

    private record Prepared(Long id, String text, boolean enabled) {
    }
}
