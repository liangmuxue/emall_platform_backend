package com.emall.mini.auth;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AuthController {

    private static final DateTimeFormatter MEMBER_NO_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final JdbcTemplate jdbc;
    private final MemberToken tokens;
    private final WechatAuthService wechat;
    private final MiniReferralService referral;

    public AuthController(JdbcTemplate jdbc, MemberToken tokens, WechatAuthService wechat, MiniReferralService referral) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.wechat = wechat;
        this.referral = referral;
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
        data.put("id", id);
        data.put("nickname", nickname);
        data.put("level", rows.get(0).get("level"));
        data.put("mobile", mobile);
        return ApiResponse.ok(data);
    }

    @PostMapping("/api/c/auth/wechat-phone")
    public ApiResponse<Map<String, Object>> wechatPhone(@RequestBody WechatPhoneBody body) {
        String mobile = wechat.phoneNumber(body == null ? null : body.code());
        String openid = wechat.openid(body == null ? null : body.loginCode());
        List<Map<String, Object>> rows = findMember(mobile);
        long id;
        String nickname;
        Object level;
        boolean created = false;
        if (rows.isEmpty()) {
            nickname = "会员" + mobile.substring(mobile.length() - 4);
            Created member = createMember(mobile, nickname, openid);
            id = member.id();
            created = member.created();
            level = "普通会员";
        } else {
            if (!"ENABLED".equals(rows.get(0).get("status"))) {
                throw new ApiException(400, "这个账号已停用");
            }
            id = ((Number) rows.get(0).get("id")).longValue();
            nickname = String.valueOf(rows.get(0).get("nickname"));
            level = rows.get(0).get("level");
            jdbc.update("UPDATE member_account SET last_login_at = NOW() WHERE id = ?", id);
            bindOpenid(id, openid);
        }
        if (created && body != null) {
            referral.bindNewMember(id, body.inviterId(), body.channel(), body.sourceType(), body.sourceId());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", tokens.issue(id, nickname));
        data.put("id", id);
        data.put("created", created);
        data.put("nickname", nickname);
        data.put("level", level);
        data.put("mobile", mobile);
        return ApiResponse.ok(data);
    }

    private List<Map<String, Object>> findMember(String mobile) {
        return jdbc.query("""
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
    }

    private Created createMember(String mobile, String nickname, String openid) {
        String[] bound = new String[] { openid == null ? "" : openid };
        for (int attempt = 0; attempt < 2; attempt++) {
            String current = bound[0];
            try {
                GeneratedKeyHolder keys = new GeneratedKeyHolder();
                jdbc.update(connection -> {
                    PreparedStatement statement = connection.prepareStatement("""
                            INSERT INTO member_account
                            (member_no, mobile, wechat_openid, nickname, member_level, status, last_login_at)
                            VALUES (?, ?, ?, ?, '普通会员', 'ENABLED', NOW())
                            """, Statement.RETURN_GENERATED_KEYS);
                    statement.setString(1, memberNo());
                    statement.setString(2, mobile);
                    if (current.isBlank()) {
                        statement.setObject(3, null);
                    } else {
                        statement.setString(3, current);
                    }
                    statement.setString(4, nickname);
                    return statement;
                }, keys);
                Number key = keys.getKey();
                if (key == null) {
                    throw new ApiException(500, "登录没有完成");
                }
                return new Created(key.longValue(), true);
            } catch (DataIntegrityViolationException exception) {
                List<Map<String, Object>> rows = findMember(mobile);
                if (!rows.isEmpty()) {
                    return new Created(((Number) rows.get(0).get("id")).longValue(), false);
                }
                bound[0] = "";
            }
        }
        throw new ApiException(500, "登录没有完成");
    }

    private void bindOpenid(long memberId, String openid) {
        if (openid == null || openid.isBlank()) {
            return;
        }
        try {
            jdbc.update(
                    "UPDATE member_account SET wechat_openid = ? WHERE id = ? AND wechat_openid IS NULL",
                    openid,
                    memberId
            );
        } catch (DataIntegrityViolationException ignored) {
            // 这个微信身份已经绑在别的会员上，手机号登录仍然有效。
        }
    }

    private static String memberNo() {
        int suffix = ThreadLocalRandom.current().nextInt(10000);
        return "M" + LocalDateTime.now().format(MEMBER_NO_TIME) + String.format("%04d", suffix);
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
            item.put("id", id);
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

    public record WechatPhoneBody(
            String code,
            String loginCode,
            Long inviterId,
            String channel,
            String sourceType,
            Long sourceId
    ) {
    }

    private record Created(long id, boolean created) {
    }
}
