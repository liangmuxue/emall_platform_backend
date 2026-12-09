package com.emall.auth;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ClientKind;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final TokenStore tokenStore;
    private final AccessService access;

    public AuthService(
            JdbcTemplate jdbc,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            TokenStore tokenStore,
            AccessService access
    ) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.tokenStore = tokenStore;
        this.access = access;
    }

    public Map<String, String> login(ClientKind client, String username, String password, String mobile) {
        Session draft = switch (client) {
            case MER, MERCHANT -> loginPassword(client, "merchant_account", username, password, true);
            case PICKUP -> loginPassword(client, "pickup_point_account", username, password, false);
            case PLATFORM -> loginPassword(client, "platform_account", username, password, true);
        };
        Session session = new Session(
                JwtService.newJti(),
                draft.accountId(),
                draft.username(),
                draft.realName(),
                draft.avatar(),
                client
        );
        String token = jwtService.issue(session, Instant.now().plus(TokenStore.TTL));
        tokenStore.save(session);
        return Map.of("accessToken", token);
    }

    public void logout(Session session) {
        tokenStore.remove(session);
    }

    public void changePassword(Session session, String oldPassword, String newPassword) {
        if (session.client() != ClientKind.PLATFORM) {
            throw new ApiException(404, "未知入口");
        }
        updateOwnPassword(session, oldPassword, newPassword, "platform_account");
    }

    public void changeMerchantPassword(Session session, String oldPassword, String newPassword) {
        if (session.client() != ClientKind.MERCHANT && session.client() != ClientKind.MER) {
            throw new ApiException(404, "未知入口");
        }
        updateOwnPassword(session, oldPassword, newPassword, "merchant_account");
    }

    private void updateOwnPassword(Session session, String oldPassword, String newPassword, String table) {
        if (oldPassword == null || oldPassword.isBlank() || newPassword == null || newPassword.isBlank()) {
            throw new ApiException(400, "请填写旧密码和新密码");
        }
        if (newPassword.length() < 6) {
            throw new ApiException(400, "新密码至少 6 位");
        }
        if (newPassword.length() > 64) {
            throw new ApiException(400, "新密码过长");
        }
        if (newPassword.equals(oldPassword)) {
            throw new ApiException(400, "新密码不能与旧密码相同");
        }
        List<AccountRow> rows = jdbc.query(
                "SELECT id, username, password_hash, real_name, NULL AS avatar_url, status FROM " + table + " WHERE id = ?",
                (rs, rowNum) -> new AccountRow(
                        rs.getLong("id"),
                        rs.getString("username"),
                        rs.getString("password_hash"),
                        rs.getString("real_name"),
                        rs.getString("avatar_url"),
                        rs.getString("status")
                ),
                session.accountId()
        );
        if (rows.isEmpty()) {
            throw new ApiException(400, "账号不存在");
        }
        AccountRow account = rows.get(0);
        if (!"ENABLED".equals(account.status())) {
            throw new ApiException(403, "账号已停用");
        }
        if (!passwordEncoder.matches(oldPassword, account.passwordHash())) {
            throw new ApiException(400, "旧密码不正确");
        }
        jdbc.update(
                "UPDATE " + table + " SET password_hash = ? WHERE id = ?",
                passwordEncoder.encode(newPassword),
                account.id()
        );
    }

    public Map<String, Object> userInfo(Session session, String token) {
        boolean platform = session.client() == ClientKind.PLATFORM;
        boolean merchant = session.client() == ClientKind.MERCHANT || session.client() == ClientKind.MER;
        List<String> roles = platform || merchant
                ? access.codes(session)
                : List.of(session.client().path());
        String home = platform
                ? AccessCatalog.home(true, roles)
                : merchant ? AccessCatalog.home(false, roles) : "";
        return Map.of(
                "userId", Long.toString(session.accountId()),
                "username", session.username(),
                "realName", session.realName(),
                "avatar", session.avatar(),
                "roles", roles,
                "desc", session.client().path(),
                "homePath", home,
                "token", token
        );
    }

    private Session loginPassword(
            ClientKind client,
            String table,
            String username,
            String password,
            boolean avatarColumn
    ) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            throw new ApiException(400, "请填写账号和密码");
        }
        String avatarSelect = avatarColumn ? "avatar_url" : "NULL AS avatar_url";
        List<AccountRow> rows = jdbc.query(
                "SELECT id, username, password_hash, real_name, " + avatarSelect + ", status FROM " + table + " WHERE username = ?",
                (rs, rowNum) -> new AccountRow(
                        rs.getLong("id"),
                        rs.getString("username"),
                        rs.getString("password_hash"),
                        rs.getString("real_name"),
                        rs.getString("avatar_url"),
                        rs.getString("status")
                ),
                username.trim()
        );
        if (rows.isEmpty() || !passwordEncoder.matches(password, rows.get(0).passwordHash())) {
            throw new ApiException(401, "账号或密码不正确");
        }
        AccountRow account = rows.get(0);
        if (!"ENABLED".equals(account.status())) {
            throw new ApiException(403, "账号已停用");
        }
        jdbc.update("UPDATE " + table + " SET last_login_at = NOW() WHERE id = ?", account.id());
        return new Session("", account.id(), account.username(), account.realName(), blank(account.avatar()), client);
    }

    private static String blank(String value) {
        return value == null ? "" : value;
    }

    private record AccountRow(
            long id,
            String username,
            String passwordHash,
            String realName,
            String avatar,
            String status
    ) {
    }
}
