package com.emall.mini.family;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FamilyService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;

    public FamilyService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> members(long memberId) {
        return jdbc.query("""
                SELECT m.id, m.nickname, m.mobile
                FROM family_binding b
                JOIN member_account m ON m.id = IF(b.member_a_id = ?, b.member_b_id, b.member_a_id)
                WHERE b.member_a_id = ? OR b.member_b_id = ?
                ORDER BY b.id DESC
                """, (rs, row) -> person(rs.getLong("id"), rs.getString("nickname"), rs.getString("mobile")), memberId, memberId, memberId);
    }

    @Transactional
    public Map<String, Object> create(long memberId) {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        String code = HexFormat.of().formatHex(bytes);
        jdbc.update("""
                INSERT INTO family_invitation (inviter_member_id, invite_code, status, expires_at)
                VALUES (?, ?, 'PENDING', DATE_ADD(NOW(), INTERVAL 7 DAY))
                """, memberId, code);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        return data;
    }

    public Map<String, Object> invitation(long memberId, String code) {
        Invite invite = find(code);
        if (invite == null) {
            throw new ApiException(404, "邀请不存在");
        }
        return view(memberId, invite);
    }

    @Transactional
    public Map<String, Object> accept(long memberId, String code) {
        Invite invite = lock(code);
        if (invite == null) {
            throw new ApiException(404, "邀请不存在");
        }
        if (invite.inviterId == memberId) {
            throw new ApiException(400, "不能接受自己的邀请");
        }
        if (invite.expired) {
            throw new ApiException(400, "邀请已过期");
        }
        if ("CANCELLED".equals(invite.status)) {
            throw new ApiException(400, "邀请已失效");
        }
        if ("ACCEPTED".equals(invite.status)) {
            if (invite.acceptedBy != null && invite.acceptedBy == memberId) {
                return done(invite, true);
            }
            throw new ApiException(400, "这条邀请已被使用");
        }
        boolean bound = bound(memberId, invite.inviterId);
        if (!bound) {
            long low = Math.min(memberId, invite.inviterId);
            long high = Math.max(memberId, invite.inviterId);
            jdbc.update("""
                    INSERT INTO family_binding (member_a_id, member_b_id, view_summary)
                    VALUES (?, ?, 0)
                    """, low, high);
        }
        jdbc.update("""
                UPDATE family_invitation
                SET status = 'ACCEPTED', accepted_by = ?, accepted_at = NOW()
                WHERE id = ? AND status = 'PENDING'
                """, memberId, invite.id);
        return done(invite, bound);
    }

    private Map<String, Object> done(Invite invite, boolean alreadyBound) {
        Map<String, Object> data = view(invite.acceptedBy == null ? 0 : invite.acceptedBy, invite);
        data.put("alreadyBound", alreadyBound);
        data.put("accepted", true);
        return data;
    }

    private Map<String, Object> view(long memberId, Invite invite) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("inviterName", invite.inviterName);
        data.put("self", invite.inviterId == memberId);
        data.put("expired", invite.expired);
        data.put("used", "ACCEPTED".equals(invite.status) && (invite.acceptedBy == null || invite.acceptedBy != memberId));
        data.put("accepted", "ACCEPTED".equals(invite.status) && invite.acceptedBy != null && invite.acceptedBy == memberId);
        data.put("alreadyBound", invite.inviterId != memberId && bound(memberId, invite.inviterId));
        data.put("pending", "PENDING".equals(invite.status) && !invite.expired && invite.inviterId != memberId);
        return data;
    }

    private boolean bound(long left, long right) {
        if (left <= 0 || right <= 0 || left == right) {
            return false;
        }
        long low = Math.min(left, right);
        long high = Math.max(left, right);
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM family_binding WHERE member_a_id = ? AND member_b_id = ?
                """, Integer.class, low, high);
        return count != null && count > 0;
    }

    private Invite find(String code) {
        List<Invite> rows = query(code, false);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Invite lock(String code) {
        List<Invite> rows = query(code, true);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<Invite> query(String code, boolean lock) {
        if (code == null || !code.matches("[0-9a-f]{32}")) {
            return List.of();
        }
        String sql = """
                SELECT i.id, i.inviter_member_id, i.status, i.accepted_by, i.expires_at, m.nickname
                FROM family_invitation i
                JOIN member_account m ON m.id = i.inviter_member_id
                WHERE i.invite_code = ?
                """ + (lock ? " FOR UPDATE" : "");
        return jdbc.query(sql, (rs, row) -> {
            Timestamp expires = rs.getTimestamp("expires_at");
            long accepted = rs.getLong("accepted_by");
            boolean hasAccepted = !rs.wasNull();
            boolean expired = expires != null && expires.before(new Timestamp(System.currentTimeMillis()));
            return new Invite(
                    rs.getLong("id"),
                    rs.getLong("inviter_member_id"),
                    nameOf(rs.getString("nickname")),
                    rs.getString("status"),
                    hasAccepted ? accepted : null,
                    expired
            );
        }, code);
    }

    private static Map<String, Object> person(long id, String nickname, String mobile) {
        Map<String, Object> item = new LinkedHashMap<>();
        String name = nameOf(nickname);
        item.put("id", id);
        item.put("name", name);
        item.put("mark", name.substring(0, 1));
        item.put("phone", mask(mobile));
        return item;
    }

    private static String nameOf(String nickname) {
        String name = nickname == null ? "" : nickname.trim();
        return name.isEmpty() ? "会员" : name;
    }

    private static String mask(String mobile) {
        String text = mobile == null ? "" : mobile.trim();
        if (!text.matches("1\\d{10}")) {
            return "";
        }
        return text.substring(0, 3) + "****" + text.substring(7);
    }

    private record Invite(
            long id,
            long inviterId,
            String inviterName,
            String status,
            Long acceptedBy,
            boolean expired
    ) {
    }
}
