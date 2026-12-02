package com.emall.mini.auth;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import javax.crypto.SecretKey;

import com.emall.api.ApiException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MemberToken {

    private final SecretKey key;

    public MemberToken(@Value("${emall.jwt-secret:}") String secret) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("emall.jwt-secret 至少要 32 个字节");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    public String issue(long memberId, String nickname) {
        Instant expires = Instant.now().plusSeconds(60L * 60 * 24 * 14);
        return Jwts.builder()
                .subject(Long.toString(memberId))
                .claim("client", "c")
                .claim("name", nickname)
                .issuedAt(new Date())
                .expiration(Date.from(expires))
                .signWith(key)
                .compact();
    }

    public long parse(String token) {
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            if (!"c".equals(claims.get("client", String.class))) {
                throw new ApiException(401, "请先登录");
            }
            return Long.parseLong(claims.getSubject());
        } catch (ApiException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new ApiException(401, "登录已失效");
        }
    }
}
