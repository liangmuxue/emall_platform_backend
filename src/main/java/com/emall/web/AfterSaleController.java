package com.emall.web;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.emall.auth.Session;
import com.emall.trade.AfterSaleService;
import com.emall.trade.AfterSaleService.ReplyRequest;
import com.emall.trade.AfterSaleService.SettleRequest;
import com.emall.trade.AfterSaleService.VerdictRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AfterSaleController {

    private final AfterSaleService afterSale;

    public AfterSaleController(AfterSaleService afterSale) {
        this.afterSale = afterSale;
    }

    @GetMapping("/api/merchant/after-sales")
    public ApiResponse<List<Map<String, Object>>> merchantList(HttpServletRequest request) {
        return ApiResponse.ok(afterSale.merchantList(account(request)));
    }

    @GetMapping("/api/merchant/after-sales/{id}")
    public ApiResponse<Map<String, Object>> merchantDetail(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(afterSale.merchantDetail(account(request), id));
    }

    @PostMapping("/api/merchant/after-sales/{id}/agree")
    public ApiResponse<Map<String, Object>> agree(
            HttpServletRequest request,
            @PathVariable long id,
            @RequestBody(required = false) ReplyRequest body
    ) {
        return ApiResponse.ok(afterSale.agree(account(request), id, body == null ? null : body.reply()));
    }

    @PostMapping("/api/merchant/after-sales/{id}/reject")
    public ApiResponse<Map<String, Object>> reject(
            HttpServletRequest request,
            @PathVariable long id,
            @RequestBody ReplyRequest body
    ) {
        return ApiResponse.ok(afterSale.reject(account(request), id, body == null ? null : body.reply()));
    }

    @PostMapping("/api/merchant/after-sales/{id}/receive")
    public ApiResponse<Map<String, Object>> receive(
            HttpServletRequest request,
            @PathVariable long id,
            @RequestBody(required = false) SettleRequest body
    ) {
        boolean restore = body == null || body.restoreStock() == null || Boolean.TRUE.equals(body.restoreStock());
        return ApiResponse.ok(afterSale.receiveReturn(account(request), id, restore));
    }

    @PostMapping("/api/merchant/after-sales/{id}/refresh")
    public ApiResponse<Map<String, Object>> refresh(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(afterSale.refresh(account(request), id));
    }

    @GetMapping("/api/platform/after-sales")
    public ApiResponse<List<Map<String, Object>>> platformList() {
        return ApiResponse.ok(afterSale.platformList());
    }

    @GetMapping("/api/platform/after-sales/{id}")
    public ApiResponse<Map<String, Object>> platformDetail(@PathVariable long id) {
        return ApiResponse.ok(afterSale.platformDetail(id));
    }

    @PostMapping("/api/platform/after-sales/{id}/arbitrate")
    public ApiResponse<Map<String, Object>> verdict(
            HttpServletRequest request,
            @PathVariable long id,
            @RequestBody VerdictRequest body
    ) {
        return ApiResponse.ok(afterSale.verdict(
                account(request),
                id,
                body == null ? null : body.support(),
                body == null ? null : body.result()
        ));
    }

    private static long account(HttpServletRequest request) {
        return ((Session) request.getAttribute(Session.ATTR)).accountId();
    }

}
