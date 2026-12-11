package com.emall.mini.trade;

import java.util.Map;

import com.emall.trade.AfterSaleService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class WechatPayNotifyController {

    private final WechatPayClient wechat;
    private final OrderPaymentService payments;
    private final AfterSaleService afterSale;

    public WechatPayNotifyController(WechatPayClient wechat, OrderPaymentService payments, AfterSaleService afterSale) {
        this.wechat = wechat;
        this.payments = payments;
        this.afterSale = afterSale;
    }

    @PostMapping("/api/c/pay/wechat/notify")
    public ResponseEntity<Map<String, String>> notify(
            @RequestBody String body,
            @RequestHeader(value = "Wechatpay-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "Wechatpay-Nonce", required = false) String nonce,
            @RequestHeader(value = "Wechatpay-Signature", required = false) String signature,
            @RequestHeader(value = "Wechatpay-Serial", required = false) String serial
    ) {
        try {
            payments.notifyPaid(wechat.notify(body, timestamp, nonce, signature, serial));
            return ResponseEntity.ok(Map.of("code", "SUCCESS", "message", "成功"));
        } catch (Exception exception) {
            return ResponseEntity.internalServerError().body(Map.of("code", "FAIL", "message", "失败"));
        }
    }

    @PostMapping("/api/c/pay/wechat/refund-notify")
    public ResponseEntity<Map<String, String>> refundNotify(
            @RequestBody String body,
            @RequestHeader(value = "Wechatpay-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "Wechatpay-Nonce", required = false) String nonce,
            @RequestHeader(value = "Wechatpay-Signature", required = false) String signature,
            @RequestHeader(value = "Wechatpay-Serial", required = false) String serial
    ) {
        try {
            afterSale.notifyRefund(wechat.notify(body, timestamp, nonce, signature, serial));
            return ResponseEntity.ok(Map.of("code", "SUCCESS", "message", "成功"));
        } catch (Exception exception) {
            return ResponseEntity.internalServerError().body(Map.of("code", "FAIL", "message", "失败"));
        }
    }
}
