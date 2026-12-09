package com.emall.mini.auth;

import java.util.Set;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class MiniReferralService {

    private static final Set<String> SOURCES = Set.of(
            "PRODUCT", "VIDEO", "TOPIC", "CONSULTANT", "HOME", "SHOP", "PROFILE", "NOTICE"
    );

    private final JdbcTemplate jdbc;

    public MiniReferralService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void bindNewMember(long memberId, Long inviterId, String channel, String sourceType, Long sourceId) {
        if (inviterId == null || inviterId <= 0 || inviterId == memberId) {
            return;
        }
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM member_account WHERE id = ? AND status = 'ENABLED'",
                Integer.class,
                inviterId
        );
        if (exists == null || exists == 0) {
            return;
        }
        String savedChannel = "QR".equals(channel) ? "QR" : "SHARE";
        String savedSource = sourceType != null && SOURCES.contains(sourceType) ? sourceType : null;
        Long savedSourceId = sourceId != null && sourceId > 0 ? sourceId : null;
        try {
            jdbc.update(
                    """
                    INSERT INTO member_referral
                    (member_id, inviter_member_id, channel, source_type, source_id)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    memberId,
                    inviterId,
                    savedChannel,
                    savedSource,
                    savedSourceId
            );
        } catch (DataIntegrityViolationException ignored) {
            // 这个会员已经有分享人，不再改。
        }
    }
}
