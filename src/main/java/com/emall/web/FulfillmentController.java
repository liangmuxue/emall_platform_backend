package com.emall.web;

import java.util.List;
import java.util.Map;

import com.emall.api.ApiResponse;
import com.emall.auth.Session;
import com.emall.trade.AfterSaleService;
import com.emall.trade.FulfillmentService;
import com.emall.trade.FulfillmentService.CodeBody;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class FulfillmentController {

    private final FulfillmentService fulfillment;
    private final AfterSaleService afterSale;

    public FulfillmentController(FulfillmentService fulfillment, AfterSaleService afterSale) {
        this.fulfillment = fulfillment;
        this.afterSale = afterSale;
    }

    @GetMapping({"/api/merchant/orders", "/api/mer/orders"})
    public ApiResponse<List<Map<String, Object>>> merchantOrders(HttpServletRequest request) {
        return ApiResponse.ok(fulfillment.merchantOrders(account(request)));
    }

    @GetMapping({"/api/merchant/orders/{id}", "/api/mer/orders/{id}"})
    public ApiResponse<Map<String, Object>> merchantOrder(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(fulfillment.merchantOrder(account(request), id));
    }

    @PostMapping({"/api/merchant/orders/{id}/ship", "/api/mer/orders/{id}/ship"})
    public ApiResponse<Map<String, Object>> ship(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(fulfillment.ship(account(request), id));
    }

    @PostMapping({"/api/merchant/orders/{id}/arrive", "/api/mer/orders/{id}/arrive"})
    public ApiResponse<Map<String, Object>> arrive(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(fulfillment.arrive(account(request), id));
    }

    @PostMapping({"/api/merchant/orders/{id}/refund", "/api/mer/orders/{id}/refund"})
    public ApiResponse<Map<String, Object>> refund(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(afterSale.merchantRefund(account(request), id));
    }

    @GetMapping("/api/pickup/orders")
    public ApiResponse<Map<String, Object>> pickupBoard(HttpServletRequest request) {
        return ApiResponse.ok(fulfillment.pickupBoard(account(request)));
    }

    @GetMapping("/api/pickup/orders/{id}")
    public ApiResponse<Map<String, Object>> pickupOrder(HttpServletRequest request, @PathVariable long id) {
        return ApiResponse.ok(fulfillment.pickupOrder(account(request), id));
    }

    @PostMapping("/api/pickup/orders/lookup")
    public ApiResponse<Map<String, Object>> lookup(HttpServletRequest request, @RequestBody CodeBody body) {
        return ApiResponse.ok(fulfillment.lookup(account(request), body == null ? null : body.code()));
    }

    @PostMapping("/api/pickup/orders/{id}/confirm")
    public ApiResponse<Map<String, Object>> confirm(
            HttpServletRequest request,
            @PathVariable long id,
            @RequestBody CodeBody body
    ) {
        return ApiResponse.ok(fulfillment.confirmPickup(account(request), id, body == null ? null : body.code()));
    }

    private static long account(HttpServletRequest request) {
        return ((Session) request.getAttribute(Session.ATTR)).accountId();
    }
}
