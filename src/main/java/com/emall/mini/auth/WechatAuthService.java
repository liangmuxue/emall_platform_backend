package com.emall.mini.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import com.emall.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class WechatAuthService {

    private final String appId;
    private final String secret;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final Object tokenLock = new Object();
    private String accessToken = "";
    private long accessExpireAt;

    public WechatAuthService(
            @Value("${emall.wx-app-id:}") String appId,
            @Value("${emall.wx-app-secret:}") String secret
    ) {
        this.appId = appId == null ? "" : appId.trim();
        this.secret = secret == null ? "" : secret.trim();
    }

    public String phoneNumber(String code) {
        ready();
        if (code == null || code.isBlank()) {
            throw new ApiException(400, "请先授权手机号");
        }
        JsonNode root = post(
                "https://api.weixin.qq.com/wxa/business/getuserphonenumber?access_token=" + accessToken(),
                Map.of("code", code)
        );
        if (root.path("errcode").asInt(0) != 0) {
            throw new ApiException(502, "微信没有返回手机号");
        }
        String mobile = root.path("phone_info").path("purePhoneNumber").asText("").trim();
        if (!mobile.matches("1\\d{10}")) {
            throw new ApiException(502, "微信没有返回手机号");
        }
        return mobile;
    }

    public String openid(String loginCode) {
        if (loginCode == null || loginCode.isBlank() || secret.isBlank() || appId.isBlank()) {
            return "";
        }
        try {
            JsonNode root = get(
                    "https://api.weixin.qq.com/sns/jscode2session?appid=" + appId
                            + "&secret=" + secret
                            + "&js_code=" + loginCode
                            + "&grant_type=authorization_code"
            );
            if (root.path("errcode").asInt(0) != 0) {
                return "";
            }
            return root.path("openid").asText("").trim();
        } catch (ApiException exception) {
            return "";
        }
    }

    private void ready() {
        if (appId.isBlank() || secret.isBlank()) {
            throw new ApiException(503, "微信登录还没有配置");
        }
    }

    private String accessToken() {
        synchronized (tokenLock) {
            if (!accessToken.isBlank() && System.currentTimeMillis() < accessExpireAt) {
                return accessToken;
            }
            JsonNode root = get(
                    "https://api.weixin.qq.com/cgi-bin/token?grant_type=client_credential&appid="
                            + appId + "&secret=" + secret
            );
            String token = root.path("access_token").asText("");
            if (token.isBlank()) {
                throw new ApiException(502, "微信登录暂时不可用");
            }
            long expires = root.path("expires_in").asLong(7200);
            accessToken = token;
            accessExpireAt = System.currentTimeMillis() + Math.max(60, expires - 120) * 1000;
            return accessToken;
        }
    }

    private JsonNode get(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return json.readTree(response.body());
        } catch (Exception exception) {
            throw new ApiException(502, "微信登录暂时不可用");
        }
    }

    private Map<String, Object> codePayload(String scene, String page) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("scene", scene);
        payload.put("page", page);
        payload.put("check_path", false);
        payload.put("width", 280);
        return payload;
    }

    public byte[] unlimitedCode(String scene, String page) {
        ready();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(
                            "https://api.weixin.qq.com/wxa/getwxacodeunlimit?access_token=" + accessToken()
                    ))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(codePayload(scene, page))))
                    .build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            byte[] body = response.body();
            if (body == null || body.length == 0 || body[0] == '{') {
                throw new ApiException(502, "分享码暂时生成不了");
            }
            return body;
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ApiException(502, "分享码暂时生成不了");
        }
    }

    private JsonNode post(String url, Map<String, String> body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return json.readTree(response.body());
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ApiException(502, "微信登录暂时不可用");
        }
    }
}
