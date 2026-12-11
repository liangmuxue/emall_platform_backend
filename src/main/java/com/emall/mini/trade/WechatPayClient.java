package com.emall.mini.trade;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.emall.api.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WechatPayClient {

    private final String appId;
    private final String mchId;
    private final String serial;
    private final String apiV3Key;
    private final String notifyUrl;
    private final PrivateKey privateKey;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final Object certLock = new Object();
    private volatile Map<String, PublicKey> certificates = Map.of();
    private volatile Instant certificatesAt = Instant.EPOCH;

    public WechatPayClient(
            @Value("${emall.wx-app-id:}") String appId,
            @Value("${emall.wx-pay-mch-id:}") String mchId,
            @Value("${emall.wx-pay-cert-serial:}") String serial,
            @Value("${emall.wx-pay-api-v3-key:}") String apiV3Key,
            @Value("${emall.wx-pay-private-key:}") String privateKeyPem,
            @Value("${emall.wx-pay-private-key-path:}") String privateKeyPath,
            @Value("${emall.wx-pay-notify-url:}") String notifyUrl
    ) {
        this.appId = text(appId);
        this.mchId = text(mchId);
        this.serial = text(serial);
        this.apiV3Key = text(apiV3Key);
        this.notifyUrl = text(notifyUrl);
        this.privateKey = readPrivate(text(privateKeyPem), text(privateKeyPath));
    }

    public boolean ready() {
        return !appId.isBlank()
                && !mchId.isBlank()
                && !serial.isBlank()
                && apiV3Key.length() == 32
                && !notifyUrl.isBlank()
                && privateKey != null;
    }

    public Map<String, String> jsapi(String orderNo, String description, int totalFen, String openid) {
        if (!ready()) {
            throw new ApiException(503, "微信支付还没有配置");
        }
        Map<String, Object> amount = new LinkedHashMap<>();
        amount.put("total", totalFen);
        amount.put("currency", "CNY");
        Map<String, Object> payer = Map.of("openid", openid);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appid", appId);
        body.put("mchid", mchId);
        body.put("description", description);
        body.put("out_trade_no", orderNo);
        body.put("notify_url", notifyUrl);
        body.put("amount", amount);
        body.put("payer", payer);
        JsonNode root = post("/v3/pay/transactions/jsapi", body);
        String prepayId = root.path("prepay_id").asText("");
        if (prepayId.isBlank()) {
            throw new ApiException(502, "微信没有返回预支付单");
        }
        String timeStamp = String.valueOf(Instant.now().getEpochSecond());
        String nonce = nonce();
        String pack = "prepay_id=" + prepayId;
        String message = appId + "\n" + timeStamp + "\n" + nonce + "\n" + pack + "\n";
        Map<String, String> params = new LinkedHashMap<>();
        params.put("timeStamp", timeStamp);
        params.put("nonceStr", nonce);
        params.put("package", pack);
        params.put("signType", "RSA");
        params.put("paySign", sign(message));
        return params;
    }

    public String tradeState(String orderNo) {
        if (!ready()) {
            throw new ApiException(503, "微信支付还没有配置");
        }
        String path = "/v3/pay/transactions/out-trade-no/" + orderNo + "?mchid=" + mchId;
        JsonNode root = get(path);
        return root.path("trade_state").asText("");
    }

    public RefundTicket refund(String orderNo, String refundNo, int refundFen, int totalFen) {
        if (!ready()) {
            throw new ApiException(503, "微信支付还没有配置");
        }
        Map<String, Object> amount = new LinkedHashMap<>();
        amount.put("refund", refundFen);
        amount.put("total", totalFen);
        amount.put("currency", "CNY");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("out_trade_no", orderNo);
        body.put("out_refund_no", refundNo);
        body.put("reason", "商户退款");
        body.put("notify_url", refundNotifyUrl());
        body.put("amount", amount);
        return ticket(post("/v3/refund/domestic/refunds", body));
    }

    public RefundTicket findRefund(String refundNo) {
        if (!ready()) {
            throw new ApiException(503, "微信支付还没有配置");
        }
        HttpResponse<String> response = send("GET", "/v3/refund/domestic/refunds/" + refundNo, "");
        String body = response.body() == null ? "" : response.body();
        if (response.statusCode() == 404 || (response.statusCode() / 100 != 2 && body.contains("RESOURCE_NOT_EXISTS"))) {
            return null;
        }
        if (response.statusCode() / 100 != 2) {
            throw new ApiException(502, errorMessage(body));
        }
        verifyResponse(response, body, keysFor(header(response, "Wechatpay-Serial")));
        return ticket(read(body));
    }

    public JsonNode notify(String body, String timestamp, String nonce, String signature, String serialNo) {
        if (!ready()) {
            throw new ApiException(503, "微信支付还没有配置");
        }
        long now = Instant.now().getEpochSecond();
        long sent;
        try {
            sent = Long.parseLong(timestamp == null ? "" : timestamp.trim());
        } catch (NumberFormatException exception) {
            throw new ApiException(401, "微信支付通知无效");
        }
        if (Math.abs(now - sent) > 300) {
            throw new ApiException(401, "微信支付通知已过期");
        }
        String message = timestamp + "\n" + nonce + "\n" + body + "\n";
        if (!verify(message, signature, certificate(serialNo))) {
            throw new ApiException(401, "微信支付通知验签失败");
        }
        try {
            JsonNode root = json.readTree(body);
            JsonNode resource = root.path("resource");
            String plain = decrypt(
                    resource.path("associated_data").asText(""),
                    resource.path("nonce").asText(""),
                    resource.path("ciphertext").asText("")
            );
            return json.readTree(plain);
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ApiException(400, "微信支付通知无法解密");
        }
    }

    private JsonNode post(String path, Object body) {
        return exchange("POST", path, write(body));
    }

    private JsonNode get(String path) {
        return exchange("GET", path, "");
    }

    private JsonNode exchange(String method, String path, String body) {
        HttpResponse<String> response = send(method, path, body);
        String text = response.body() == null ? "" : response.body();
        if (response.statusCode() / 100 != 2) {
            throw new ApiException(502, errorMessage(text));
        }
        verifyResponse(response, text, keysFor(header(response, "Wechatpay-Serial")));
        return read(text);
    }

    private HttpResponse<String> send(String method, String path, String body) {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String nonce = nonce();
        String message = method + "\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + body + "\n";
        String authorization = "WECHATPAY2-SHA256-RSA2048 "
                + "mchid=\"" + mchId + "\","
                + "nonce_str=\"" + nonce + "\","
                + "signature=\"" + sign(message) + "\","
                + "timestamp=\"" + timestamp + "\","
                + "serial_no=\"" + serial + "\"";
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("https://api.mch.weixin.qq.com" + path))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json")
                    .header("Authorization", authorization)
                    .header("User-Agent", "emall-platform");
            if ("GET".equals(method)) {
                builder.GET();
            } else {
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body));
            }
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ApiException(502, "微信支付没有连上");
        }
    }

    private Map<String, PublicKey> certificates() {
        Map<String, PublicKey> current = certificates;
        if (!current.isEmpty() && certificatesAt.plus(Duration.ofHours(12)).isAfter(Instant.now())) {
            return current;
        }
        synchronized (certLock) {
            current = certificates;
            if (!current.isEmpty() && certificatesAt.plus(Duration.ofHours(12)).isAfter(Instant.now())) {
                return current;
            }
            certificates = downloadCertificates();
            certificatesAt = Instant.now();
            return certificates;
        }
    }

    private Map<String, PublicKey> keysFor(String serialNo) {
        String serial = normalizeSerial(serialNo);
        if (serial.startsWith("PUB_KEY_ID")) {
            throw new ApiException(502, "这个商户号在用微信支付公钥，需要公钥 ID 和公钥文件");
        }
        Map<String, PublicKey> keys = certificates();
        if (keys.containsKey(serial)) {
            return keys;
        }
        synchronized (certLock) {
            certificates = downloadCertificates();
            certificatesAt = Instant.now();
            return certificates;
        }
    }

    private PublicKey certificate(String serialNo) {
        String serial = normalizeSerial(serialNo);
        PublicKey key = keysFor(serialNo).get(serial);
        if (key == null) {
            throw new ApiException(401, "微信支付证书不匹配");
        }
        return key;
    }

    private Map<String, PublicKey> downloadCertificates() {
        HttpResponse<String> response = send("GET", "/v3/certificates", "");
        String body = response.body() == null ? "" : response.body();
        if (response.statusCode() / 100 != 2) {
            throw new ApiException(502, errorMessage(body));
        }
        JsonNode root = read(body);
        Map<String, PublicKey> loaded = new LinkedHashMap<>();
        for (JsonNode item : root.path("data")) {
            JsonNode encrypted = item.path("encrypt_certificate");
            String pem = decrypt(
                    encrypted.path("associated_data").asText(""),
                    encrypted.path("nonce").asText(""),
                    encrypted.path("ciphertext").asText("")
            );
            String serialNo = normalizeSerial(item.path("serial_no").asText(""));
            if (!serialNo.isBlank()) {
                loaded.put(serialNo, certificateKey(pem));
            }
        }
        if (loaded.isEmpty()) {
            throw new ApiException(502, "没有拿到微信支付平台证书");
        }
        verifyResponse(response, body, loaded);
        return Map.copyOf(loaded);
    }

    private void verifyResponse(HttpResponse<String> response, String body, Map<String, PublicKey> keys) {
        String timestamp = header(response, "Wechatpay-Timestamp");
        String nonce = header(response, "Wechatpay-Nonce");
        String signature = header(response, "Wechatpay-Signature");
        String serialNo = normalizeSerial(header(response, "Wechatpay-Serial"));
        if (serialNo.startsWith("PUB_KEY_ID")) {
            throw new ApiException(502, "这个商户号在用微信支付公钥，需要公钥 ID 和公钥文件");
        }
        long sent;
        try {
            sent = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException exception) {
            throw new ApiException(502, "微信支付应答验签失败");
        }
        if (Math.abs(Instant.now().getEpochSecond() - sent) > 300) {
            throw new ApiException(502, "微信支付应答验签失败");
        }
        PublicKey key = keys.get(serialNo);
        String message = timestamp + "\n" + nonce + "\n" + body + "\n";
        if (key == null || !verify(message, signature, key)) {
            throw new ApiException(502, "微信支付应答验签失败");
        }
    }

    private String sign(String message) {
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey);
            signature.update(message.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (Exception exception) {
            throw new ApiException(500, "微信支付签名失败");
        }
    }

    private boolean verify(String message, String signatureText, PublicKey key) {
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(key);
            signature.update(message.getBytes(StandardCharsets.UTF_8));
            return signature.verify(Base64.getDecoder().decode(signatureText));
        } catch (Exception exception) {
            return false;
        }
    }

    private String decrypt(String associated, String nonce, String ciphertext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(apiV3Key.getBytes(StandardCharsets.UTF_8), "AES"),
                    new GCMParameterSpec(128, nonce.getBytes(StandardCharsets.UTF_8))
            );
            if (!associated.isBlank()) {
                cipher.updateAAD(associated.getBytes(StandardCharsets.UTF_8));
            }
            byte[] plain = cipher.doFinal(Base64.getDecoder().decode(ciphertext));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception exception) {
            throw new ApiException(400, "微信支付通知无法解密");
        }
    }

    private static PublicKey certificateKey(String pem) {
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            X509Certificate certificate = (X509Certificate) factory.generateCertificate(
                    new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8))
            );
            return certificate.getPublicKey();
        } catch (Exception exception) {
            throw new ApiException(502, "没有拿到微信支付平台证书");
        }
    }

    private String errorMessage(String body) {
        try {
            if (body == null || body.isBlank()) {
                return "微信支付没有受理";
            }
            return json.readTree(body).path("message").asText("微信支付没有受理");
        } catch (Exception exception) {
            return "微信支付没有受理";
        }
    }

    private JsonNode read(String body) {
        try {
            return body == null || body.isBlank() ? json.createObjectNode() : json.readTree(body);
        } catch (Exception exception) {
            throw new ApiException(502, "微信支付没有受理");
        }
    }

    private String write(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (Exception exception) {
            throw new ApiException(500, "微信支付请求无法生成");
        }
    }

    private static PrivateKey readPrivate(String pem, String path) {
        String material = pem;
        if (material.isBlank() && !path.isBlank()) {
            try {
                material = Files.readString(Path.of(path));
            } catch (Exception exception) {
                return null;
            }
        }
        if (material.isBlank()) {
            return null;
        }
        try {
            String body = material.replace("\\n", "\n")
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replaceAll("\\s", "");
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
        } catch (Exception exception) {
            return null;
        }
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse("");
    }

    private static String normalizeSerial(String serialNo) {
        return serialNo == null ? "" : serialNo.trim().toUpperCase();
    }

    private String refundNotifyUrl() {
        if (notifyUrl.endsWith("/notify")) {
            return notifyUrl.substring(0, notifyUrl.length() - "notify".length()) + "refund-notify";
        }
        return notifyUrl;
    }

    private static RefundTicket ticket(JsonNode root) {
        return new RefundTicket(root.path("status").asText(""), root.path("refund_id").asText(""));
    }

    public record RefundTicket(String status, String refundId) {
    }

    private static String nonce() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }
}
