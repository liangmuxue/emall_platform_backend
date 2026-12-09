package com.emall.mini.auth;

import java.util.Base64;
import java.util.Map;

import com.emall.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniQrcodeController {

    private final WechatAuthService wechat;

    public MiniQrcodeController(WechatAuthService wechat) {
        this.wechat = wechat;
    }

    @GetMapping("/api/c/me/qrcode")
    public ApiResponse<Map<String, String>> qrcode() {
        long id = MemberContext.id();
        byte[] png = wechat.unlimitedCode("q" + id, "pages/home/home");
        return ApiResponse.ok(Map.of("image", Base64.getEncoder().encodeToString(png)));
    }
}
