package com.emall.mini.auth;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AuthController {

    private final JdbcTemplate jdbc;
    private final MemberToken tokens;

    public AuthController(JdbcTemplate jdbc, MemberToken tokens) {
        this.jdbc = jdbc;
        this.tokens = tokens;
    }

    @GetMapping("/api/c/health")
    public ApiResponse<Map<String, String>> health() {
        Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
        return ApiResponse.ok(Map.of("mysql", one != null && one == 1 ? "ok" : "down"));
    }

    @PostMapping("/api/c/auth/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody LoginBody body) {
        String mobile = body == null || body.mobile() == null ? "" : body.mobile().trim();
        if (!mobile.matches("1\\d{10}")) {
            throw new ApiException(400, "请填写11位手机号");
        }
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id, nickname, member_level, status
                FROM member_account WHERE mobile = ?
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("nickname", rs.getString("nickname"));
            item.put("level", rs.getString("member_level"));
            item.put("status", rs.getString("status"));
            return item;
        }, mobile);
        if (rows.isEmpty() || !"ENABLED".equals(rows.get(0).get("status"))) {
            throw new ApiException(401, "这个手机号还不是会员");
        }
        long id = ((Number) rows.get(0).get("id")).longValue();
        String nickname = String.valueOf(rows.get(0).get("nickname"));
        jdbc.update("UPDATE member_account SET last_login_at = NOW() WHERE id = ?", id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", tokens.issue(id, nickname));
        data.put("nickname", nickname);
        data.put("level", rows.get(0).get("level"));
        data.put("mobile", mobile);
        return ApiResponse.ok(data);
    }

    @GetMapping("/api/c/me")
    public ApiResponse<Map<String, Object>> me() {
        long id = MemberContext.id();
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT nickname, mobile, member_level, birthday,
                       (SELECT points_after FROM point_ledger WHERE member_id = member_account.id ORDER BY id DESC LIMIT 1) points
                FROM member_account WHERE id = ?
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("nickname", rs.getString("nickname"));
            item.put("mobile", rs.getString("mobile"));
            item.put("level", rs.getString("member_level"));
            item.put("birthday", rs.getDate("birthday") == null ? "" : rs.getDate("birthday").toString());
            item.put("points", rs.getObject("points") == null ? 0 : rs.getInt("points"));
            return item;
        }, id);
        if (rows.isEmpty()) {
            throw new ApiException(401, "请先登录");
        }
        return ApiResponse.ok(rows.get(0));
    }

    public record LoginBody(String mobile) {
    }
}
