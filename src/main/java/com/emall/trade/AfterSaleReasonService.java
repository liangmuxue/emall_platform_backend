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
                SELECT id, apply_type, reason_text, sort_no, enabled
                FROM after_sale_reason
                ORDER BY apply_type, sort_no, id
                """, (rs, index) -> row(
                rs.getLong("id"),
                rs.getString("apply_type"),
                rs.getString("reason_text"),
                rs.getInt("sort_no"),
                rs.getInt("enabled") == 1
        ));
    }

    public List<Map<String, Object>> enabledList(String type) {
        String applyType = applyType(type);
        return jdbc.query("""
                SELECT id, reason_text
                FROM after_sale_reason
                WHERE enabled = 1 AND apply_type = ?
                ORDER BY sort_no, id
                """, (rs, index) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("text", rs.getString("reason_text"));
            return item;
        }, applyType);
    }

    public String enabledText(Long id, String type) {
        if (id == null || id <= 0) {
            throw new ApiException(400, "请选择申请原因");
        }
        String applyType = applyType(type);
        List<String> found = jdbc.query(
                "SELECT reason_text FROM after_sale_reason WHERE id = ? AND enabled = 1 AND apply_type = ?",
                (rs, index) -> rs.getString("reason_text"),
                id,
                applyType
        );
        if (found.isEmpty() || found.get(0) == null || found.get(0).isBlank()) {
            throw new ApiException(400, "请选择申请原因");
        }
        return found.get(0).trim();
    }

    @Transactional
    public List<Map<String, Object>> save(String type, List<ReasonBody> reasons) {
        String applyType = applyType(type);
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
                        "UPDATE after_sale_reason SET reason_text = ?, sort_no = ?, enabled = ? WHERE id = ? AND apply_type = ?",
                        reason.text(),
                        sort,
                        reason.enabled() ? 1 : 0,
                        reason.id(),
                        applyType
                );
                if (updated == 0) {
                    throw new ApiException(400, "申请原因不存在");
                }
                keep.add(reason.id());
            } else {
                jdbc.update(
                        "INSERT INTO after_sale_reason (apply_type, reason_text, sort_no, enabled) VALUES (?, ?, ?, ?)",
                        applyType,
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
        Object[] args = new Object[keep.size() + 1];
        args[0] = applyType;
        for (int index = 0; index < keep.size(); index++) {
            args[index + 1] = keep.get(index);
        }
        jdbc.update(
                "DELETE FROM after_sale_reason WHERE apply_type = ? AND id NOT IN (" + placeholders(keep.size()) + ")",
                args
        );
        return platformList();
    }

    static String applyType(String type) {
        return "EXCHANGE".equals(type) ? "EXCHANGE" : "RETURN_REFUND";
    }

    private static String textOf(ReasonBody reason) {
        String text = reason == null || reason.text() == null ? "" : reason.text().trim();
        if (text.isEmpty() || text.length() > 40) {
            throw new ApiException(400, "申请原因请填写 1 到 40 个字");
        }
        return text;
    }

    private static Map<String, Object> row(long id, String applyType, String text, int sortNo, boolean enabled) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("applyType", applyType == null || applyType.isBlank() ? "RETURN_REFUND" : applyType);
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
