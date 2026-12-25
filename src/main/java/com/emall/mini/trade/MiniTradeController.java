package com.emall.mini.trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.emall.mini.auth.MemberContext;
import com.emall.mini.catalog.MiniCatalogService;
import com.emall.trade.AfterSaleService;
import com.emall.trade.MarketingService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MiniTradeController {

    private final MiniCartService cart;
    private final MiniCatalogService catalog;
    private final MiniPointsService points;
    private final MarketingService marketing;
    private final OrderPaymentService payments;
    private final UnpaidOrderCloser unpaidOrders;
    private final AutoReceiveService autoReceive;
    private final AfterSaleService afterSale;
    private final com.emall.trade.AfterSaleReasonService afterSaleReasons;
    private final JdbcTemplate jdbc;

    public MiniTradeController(
            MiniCartService cart,
            MiniCatalogService catalog,
            MiniPointsService points,
            MarketingService marketing,
            OrderPaymentService payments,
            UnpaidOrderCloser unpaidOrders,
            AutoReceiveService autoReceive,
            AfterSaleService afterSale,
            com.emall.trade.AfterSaleReasonService afterSaleReasons,
            JdbcTemplate jdbc
    ) {
        this.cart = cart;
        this.catalog = catalog;
        this.points = points;
        this.marketing = marketing;
        this.payments = payments;
        this.unpaidOrders = unpaidOrders;
        this.autoReceive = autoReceive;
        this.afterSale = afterSale;
        this.afterSaleReasons = afterSaleReasons;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/c/cart")
    public ApiResponse<Map<String, Object>> view() {
        return ApiResponse.ok(cart.cart(MemberContext.id()));
    }

    @PostMapping("/api/c/cart/items")
    public ApiResponse<Map<String, Object>> add(@RequestBody CartBody body) {
        if (body == null || body.skuId() == null) {
            throw new ApiException(400, "请选择商品");
        }
        int quantity = body.quantity() == null ? 1 : body.quantity();
        return ApiResponse.ok(cart.add(MemberContext.id(), body.skuId(), quantity));
    }

    @PutMapping("/api/c/cart/items/{id}")
    public ApiResponse<Map<String, Object>> update(@PathVariable long id, @RequestBody CartBody body) {
        if (body == null) {
            throw new ApiException(400, "参数无效");
        }
        return ApiResponse.ok(cart.update(MemberContext.id(), id, body.quantity(), body.selected()));
    }

    @PutMapping("/api/c/cart/selection")
    public ApiResponse<Map<String, Object>> selectAll(@RequestBody SelectionBody body) {
        return ApiResponse.ok(cart.selectAll(MemberContext.id(), body != null && Boolean.TRUE.equals(body.selected())));
    }

    @GetMapping("/api/c/orders")
    public ApiResponse<List<Map<String, Object>>> orders() {
        unpaidOrders.closeExpired();
        autoReceive.confirmDue();
        afterSale.syncMemberRefunds(MemberContext.id());
        List<Map<String, Object>> orders = jdbc.query("""
                SELECT o.id, o.order_no, o.order_status, o.payable_amount, o.fulfillment_mode, o.pickup_code, o.created_at,
                       TIMESTAMPDIFF(SECOND, NOW(), DATE_ADD(o.created_at, INTERVAL 15 MINUTE)) pay_left_seconds,
                       TIMESTAMPDIFF(SECOND, NOW(), DATE_ADD(o.shipped_at, INTERVAL 10 DAY)) receive_left_seconds,
                       (SELECT product_name_snapshot FROM sales_order_item WHERE order_id = o.id ORDER BY id LIMIT 1) product_name,
                       (SELECT SUM(quantity) FROM sales_order_item WHERE order_id = o.id) quantity,
                       (SELECT COALESCE(SUM(quantity - refund_qty), 0) FROM sales_order_item WHERE order_id = o.id) left_qty,
                       (SELECT COUNT(*) FROM after_sale a
                         WHERE a.order_id = o.id
                           AND a.status IN ('PENDING_MERCHANT', 'WAIT_RETURN', 'ARBITRATING', 'REFUNDING')) open_after_sale,
                       (SELECT a.status FROM after_sale a WHERE a.order_id = o.id ORDER BY a.id DESC LIMIT 1) after_sale_status,
                       (SELECT a.after_sale_type FROM after_sale a WHERE a.order_id = o.id ORDER BY a.id DESC LIMIT 1) after_sale_type,
                       (o.order_status = 'COMPLETED' AND NOT EXISTS (
                           SELECT 1 FROM point_ledger p
                           WHERE p.member_id = o.member_id AND p.change_type = 'REVIEW'
                             AND p.related_no = o.order_no AND p.change_points > 0
                       )) can_review
                FROM sales_order o
                WHERE o.member_id = ?
                ORDER BY o.id DESC
                """, (rs, row) -> {
            String status = rs.getString("order_status");
            String afterStatus = rs.getString("after_sale_status");
            String afterType = rs.getString("after_sale_type");
            int openAfterSale = rs.getInt("open_after_sale");
            int leftQty = rs.getBigDecimal("left_qty") == null ? 0 : rs.getBigDecimal("left_qty").intValue();
            boolean refundable = "WAIT_SHIP".equals(status)
                    || "SHIPPING".equals(status)
                    || "WAIT_RECEIVE".equals(status)
                    || "COMPLETED".equals(status);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("orderNo", rs.getString("order_no"));
            item.put("status", status);
            item.put("statusName", statusName(status));
            item.put("amount", rs.getBigDecimal("payable_amount"));
            item.put("productName", rs.getString("product_name"));
            item.put("quantity", rs.getInt("quantity"));
            item.put("fulfillmentMode", rs.getString("fulfillment_mode"));
            item.put("pickupCode", rs.getString("pickup_code") == null ? "" : rs.getString("pickup_code"));
            java.sql.Timestamp createdAt = rs.getTimestamp("created_at");
            String created = String.valueOf(createdAt);
            item.put("createdAt", created.length() >= 19 ? created.substring(0, 19) : created);
            if ("PENDING_PAY".equals(status)) {
                item.put("payLeftSeconds", rs.getInt("pay_left_seconds"));
            }
            if (openAfterSale == 0
                    && "EXPRESS".equals(rs.getString("fulfillment_mode"))
                    && ("SHIPPING".equals(status) || "WAIT_RECEIVE".equals(status))) {
                int receiveLeft = rs.getInt("receive_left_seconds");
                if (!rs.wasNull() && receiveLeft > 0) {
                    item.put("receiveLeftSeconds", receiveLeft);
                }
            }
            item.put("canReview", rs.getInt("can_review") == 1);
            item.put("canRefund", refundable && openAfterSale == 0 && leftQty > 0);
            item.put("afterSaleOpen", openAfterSale > 0);
            item.put("afterSaleHint", afterSaleHint(afterStatus, afterType));
            return item;
        }, MemberContext.id());
        attachGoods(orders);
        return ApiResponse.ok(orders);
    }

    @GetMapping("/api/c/orders/{id}")
    public ApiResponse<Map<String, Object>> order(@PathVariable long id) {
        autoReceive.confirmDue();
        List<Map<String, Object>> found = jdbc.query("""
                SELECT id, order_no, order_status, fulfillment_mode, pickup_code, remark,
                       goods_amount, full_reduction_amount, coupon_amount, discount_amount,
                       point_discount_amount, freight_amount, payable_amount, paid_amount,
                       created_at, paid_at, shipped_at,
                       TIMESTAMPDIFF(SECOND, NOW(), DATE_ADD(shipped_at, INTERVAL 10 DAY)) receive_left_seconds,
                       (SELECT COUNT(*) FROM after_sale a
                         WHERE a.order_id = sales_order.id
                           AND a.status IN ('PENDING_MERCHANT', 'WAIT_RETURN', 'ARBITRATING', 'REFUNDING')) open_after_sale,
                       (SELECT COALESCE(SUM(quantity - refund_qty), 0) FROM sales_order_item WHERE order_id = sales_order.id) left_qty,
                       JSON_UNQUOTE(JSON_EXTRACT(consignee_snapshot_json, '$.name')) consignee_name,
                       JSON_UNQUOTE(JSON_EXTRACT(consignee_snapshot_json, '$.mobile')) consignee_mobile,
                       JSON_UNQUOTE(JSON_EXTRACT(consignee_snapshot_json, '$.address')) consignee_address,
                       JSON_UNQUOTE(JSON_EXTRACT(consignee_snapshot_json, '$.pickup')) pickup_text
                FROM sales_order
                WHERE id = ? AND member_id = ?
                """, (rs, row) -> {
            Map<String, Object> order = new LinkedHashMap<>();
            order.put("id", rs.getLong("id"));
            order.put("orderNo", rs.getString("order_no"));
            String status = rs.getString("order_status");
            order.put("status", status);
            order.put("statusName", statusName(status));
            String mode = rs.getString("fulfillment_mode");
            order.put("fulfillmentMode", mode == null ? "" : mode);
            order.put("fulfillmentName", "SELF_PICKUP".equals(mode) ? "到店自提" : "配送到家");
            order.put("pickupCode", text(rs.getString("pickup_code")));
            order.put("consigneeName", text(rs.getString("consignee_name")));
            order.put("consigneeMobile", text(rs.getString("consignee_mobile")));
            order.put("consigneeAddress", text(rs.getString("consignee_address")));
            order.put("pickupText", text(rs.getString("pickup_text")));
            order.put("remark", text(rs.getString("remark")));
            BigDecimal goodsAmount = money(rs.getBigDecimal("goods_amount"));
            BigDecimal fullReduction = money(rs.getBigDecimal("full_reduction_amount"));
            BigDecimal coupon = money(rs.getBigDecimal("coupon_amount"));
            BigDecimal discount = money(rs.getBigDecimal("discount_amount"));
            BigDecimal activity = discount.subtract(fullReduction).subtract(coupon);
            if (activity.signum() < 0) {
                activity = BigDecimal.ZERO;
            }
            order.put("goodsAmount", goodsAmount);
            order.put("fullReductionAmount", fullReduction);
            order.put("couponAmount", coupon);
            order.put("activityAmount", activity.setScale(2, RoundingMode.HALF_UP));
            order.put("discountAmount", discount);
            order.put("pointDiscountAmount", money(rs.getBigDecimal("point_discount_amount")));
            order.put("freightAmount", money(rs.getBigDecimal("freight_amount")));
            order.put("amount", money(rs.getBigDecimal("payable_amount")));
            order.put("payableAmount", money(rs.getBigDecimal("payable_amount")));
            order.put("paidAmount", money(rs.getBigDecimal("paid_amount")));
            order.put("createdAt", clock(rs.getTimestamp("created_at")));
            order.put("paidAt", clock(rs.getTimestamp("paid_at")));
            int openAfterSale = rs.getInt("open_after_sale");
            int leftQty = rs.getBigDecimal("left_qty") == null ? 0 : rs.getBigDecimal("left_qty").intValue();
            boolean refundable = "WAIT_SHIP".equals(status)
                    || "SHIPPING".equals(status)
                    || "WAIT_RECEIVE".equals(status)
                    || "COMPLETED".equals(status);
            order.put("afterSaleOpen", openAfterSale > 0);
            order.put("canRefund", refundable && openAfterSale == 0 && leftQty > 0);
            if (openAfterSale == 0
                    && "EXPRESS".equals(mode)
                    && ("SHIPPING".equals(status) || "WAIT_RECEIVE".equals(status))) {
                int receiveLeft = rs.getInt("receive_left_seconds");
                if (!rs.wasNull() && receiveLeft > 0) {
                    order.put("receiveLeftSeconds", receiveLeft);
                }
            }
            return order;
        }, id, MemberContext.id());
        if (found.isEmpty()) {
            throw new ApiException(404, "订单不存在");
        }
        Map<String, Object> order = found.get(0);
        order.put("goods", orderGoods(id));
        return ApiResponse.ok(order);
    }

    @PostMapping("/api/c/orders/{id}/cancel")
    @Transactional
    public ApiResponse<Map<String, Object>> cancel(@PathVariable long id) {
        long memberId = MemberContext.id();
        List<String> found = jdbc.query(
                "SELECT order_status FROM sales_order WHERE id = ? AND member_id = ? FOR UPDATE",
                (rs, row) -> rs.getString("order_status"),
                id,
                memberId
        );
        if (found.isEmpty()) {
            throw new ApiException(404, "订单不存在");
        }
        if (!"PENDING_PAY".equals(found.get(0))) {
            throw new ApiException(400, "只有待付款的订单可以取消");
        }
        int updated = jdbc.update("""
                UPDATE sales_order
                SET order_status = 'CANCELLED', cancelled_at = NOW()
                WHERE id = ? AND member_id = ? AND order_status = 'PENDING_PAY'
                """, id, memberId);
        if (updated == 0) {
            throw new ApiException(400, "只有待付款的订单可以取消");
        }
        marketing.release(id);
        jdbc.update("""
                INSERT INTO order_status_log
                (order_id, from_status, to_status, action, remark, operator_type, member_operator_id)
                VALUES (?, 'PENDING_PAY', 'CANCELLED', 'CANCEL', '会员取消订单', 'MEMBER', ?)
                """, id, memberId);
        return ApiResponse.ok(Map.of("id", id, "status", "CANCELLED", "statusName", "已关闭"));
    }

    @PostMapping("/api/c/orders/{id}/refund")
    public ApiResponse<Map<String, Object>> refund(@PathVariable long id, @RequestBody(required = false) ApplyBody body) {
        return ApiResponse.ok(afterSale.apply(
                MemberContext.id(),
                id,
                body == null ? null : body.type(),
                body == null ? null : body.reasonId()
        ));
    }

    @GetMapping("/api/c/after-sale-reasons")
    public ApiResponse<java.util.List<Map<String, Object>>> afterSaleReasons(
            @RequestParam(required = false) String type
    ) {
        return ApiResponse.ok(afterSaleReasons.enabledList(type));
    }

    @PostMapping("/api/c/orders/preview")
    public ApiResponse<Map<String, Object>> preview(@RequestBody(required = false) OrderBody body) {
        return ApiResponse.ok(priced(MemberContext.id(), body).view());
    }

    @PostMapping("/api/c/orders")
    @Transactional
    public ApiResponse<Map<String, Object>> place(@RequestBody(required = false) OrderBody body) {
        long memberId = MemberContext.id();
        Checkout checkout = priced(memberId, body);
        List<Map<String, Object>> items = checkout.items();
        boolean fromCart = checkout.fromCart();
        BigDecimal goods = checkout.goods();
        BigDecimal payable = checkout.payable();
        MarketingService.Deal deal = checkout.deal();
        String fulfillment = body != null && "SELF_PICKUP".equals(body.fulfillmentMode()) ? "SELF_PICKUP" : "EXPRESS";
        Long pickupPointId = null;
        String consignee;
        if ("SELF_PICKUP".equals(fulfillment)) {
            if (body == null || body.pickupPointId() == null) {
                throw new ApiException(400, "请选择自提点");
            }
            Map<String, Object> point = pickupPoint(body.pickupPointId());
            Map<String, Object> member = memberContact(memberId);
            pickupPointId = body.pickupPointId();
            consignee = "{\"name\":\"" + json(point.get("name")) + "\",\"pickup\":\"" + json(point.get("address"))
                    + "\",\"mobile\":\"" + json(member.get("mobile")) + "\"}";
        } else {
            Map<String, Object> address = address(memberId, body == null ? null : body.addressId());
            consignee = "{\"name\":\"" + json(address.get("name")) + "\",\"mobile\":\"" + json(address.get("mobile"))
                    + "\",\"address\":\"" + json(address.get("address")) + "\"}";
        }
        long shopId = shopOf(items.get(0));
        String orderNo = "YJ" + System.currentTimeMillis();
        Long pointId = pickupPointId;
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO sales_order
                    (order_no, member_id, shop_id, fulfillment_mode, pickup_point_id, consignee_snapshot_json,
                     goods_amount, full_reduction_amount, coupon_amount, discount_amount, payable_amount,
                     order_status, payment_status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_PAY', 'UNPAID')
                    """, new String[]{"id"});
            statement.setString(1, orderNo);
            statement.setLong(2, memberId);
            statement.setLong(3, shopId);
            statement.setString(4, fulfillment);
            if (pointId == null) {
                statement.setNull(5, java.sql.Types.BIGINT);
            } else {
                statement.setLong(5, pointId);
            }
            statement.setString(6, consignee);
            statement.setBigDecimal(7, goods);
            statement.setBigDecimal(8, checkout.fullReduction());
            statement.setBigDecimal(9, checkout.coupon());
            statement.setBigDecimal(10, checkout.discount());
            statement.setBigDecimal(11, payable);
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new ApiException(500, "订单创建失败");
        }
        long orderId = key.longValue();
        for (Map<String, Object> item : items) {
            Map<String, Object> sku = catalog.pricedSku(((Number) item.get("skuId")).longValue());
            if (((Number) sku.get("shopId")).longValue() != shopId) {
                throw new ApiException(400, "请按店铺分开结算");
            }
            int quantity = ((Number) item.get("quantity")).intValue();
            BigDecimal price = ((BigDecimal) sku.get("price")).setScale(2, RoundingMode.HALF_UP);
            Long sharerId = sku.get("sharerMemberId") instanceof Number number ? number.longValue() : null;
            Long offerId = sku.get("shareOfferId") instanceof Number number ? number.longValue() : null;
            BigDecimal shareOff = sku.get("shareDiscount") == null
                    ? BigDecimal.ZERO
                    : new BigDecimal(String.valueOf(sku.get("shareDiscount"))).multiply(BigDecimal.valueOf(quantity));
            jdbc.update("""
                    INSERT INTO sales_order_item
                    (order_id, spu_id, sku_id, product_name_snapshot, spec_snapshot_json, unit_name_snapshot,
                     sale_price, quantity, item_amount, in_points_zone, sharer_member_id, share_offer_id, share_discount_amount)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, orderId, ((Number) sku.get("id")).longValue(), ((Number) sku.get("skuId")).longValue(),
                    sku.get("name"), "{\"name\":\"" + json(sku.get("skuName")) + "\"}", sku.get("unitName"),
                    price, quantity, price.multiply(BigDecimal.valueOf(quantity)),
                    sku.get("pointsZone") == null || String.valueOf(sku.get("pointsZone")).isBlank() ? 0 : 1,
                    sharerId, offerId, shareOff.setScale(2, RoundingMode.HALF_UP));
            if (fromCart) {
                jdbc.update("""
                        DELETE i FROM shopping_cart_item i
                        JOIN shopping_cart c ON c.id = i.cart_id
                        WHERE i.id = ? AND c.member_id = ?
                        """, ((Number) item.get("id")).longValue(), memberId);
            }
        }
        jdbc.update("""
                INSERT INTO order_status_log
                (order_id, to_status, action, remark, operator_type, member_operator_id)
                VALUES (?, 'PENDING_PAY', 'CREATE', '会员提交订单', 'MEMBER', ?)
                """, orderId, memberId);
        marketing.consume(memberId, orderId, deal);
        return ApiResponse.ok(Map.of("id", orderId, "orderNo", orderNo, "amount", payable));
    }

    private Checkout priced(long memberId, OrderBody body) {
        List<Map<String, Object>> items = new ArrayList<>();
        boolean fromCart = body == null || body.skuId() == null;
        if (!fromCart) {
            int quantity = body.quantity() == null ? 1 : body.quantity();
            if (quantity < 1) {
                throw new ApiException(400, "数量至少为 1");
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("skuId", body.skuId());
            item.put("quantity", quantity);
            items.add(item);
        } else {
            Map<String, Object> current = cart.cart(memberId);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> selected = ((List<Map<String, Object>>) current.get("items")).stream()
                    .filter(item -> Boolean.TRUE.equals(item.get("selected")))
                    .toList();
            if (selected.isEmpty()) {
                throw new ApiException(400, "请先选择商品");
            }
            items.addAll(selected);
        }
        List<MarketingService.SaleLine> lines = new ArrayList<>();
        long shopId = 0;
        for (Map<String, Object> item : items) {
            Map<String, Object> sku = catalog.pricedSku(((Number) item.get("skuId")).longValue());
            long lineShop = ((Number) sku.get("shopId")).longValue();
            if (shopId == 0) {
                shopId = lineShop;
            } else if (lineShop != shopId) {
                throw new ApiException(400, "请按店铺分开结算");
            }
            int quantity = ((Number) item.get("quantity")).intValue();
            int stock = ((Number) sku.get("stock")).intValue();
            if (quantity > stock) {
                throw new ApiException(400, sku.get("name") + " 库存不足");
            }
            lines.add(new MarketingService.SaleLine(
                    ((Number) sku.get("skuId")).longValue(),
                    ((Number) sku.get("id")).longValue(),
                    ((Number) sku.get("categoryId")).longValue(),
                    ((BigDecimal) sku.get("price")).setScale(2, RoundingMode.HALF_UP),
                    quantity
            ));
        }
        MarketingService.Deal deal = dealFor(memberId, shopId, lines, body);
        BigDecimal goods = new BigDecimal(deal.goods());
        BigDecimal activity = new BigDecimal(deal.activity());
        BigDecimal fullReduction = new BigDecimal(deal.fullReduction());
        BigDecimal coupon = new BigDecimal(deal.coupon());
        BigDecimal discount = activity.add(fullReduction).add(coupon).setScale(2, RoundingMode.HALF_UP);
        BigDecimal payable = goods.subtract(discount).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        return new Checkout(items, fromCart, shopId, deal, goods, activity, fullReduction, coupon, discount, payable);
    }

    private MarketingService.Deal dealFor(long memberId, long shopId, List<MarketingService.SaleLine> lines, OrderBody body) {
        boolean skip = body != null && Boolean.TRUE.equals(body.skipCoupon());
        Long memberCouponId = !skip && body != null ? body.memberCouponId() : null;
        Long templateId = !skip && body != null ? body.templateId() : null;
        MarketingService.Deal deal = marketing.price(memberId, shopId, lines, memberCouponId, templateId);
        if (skip || memberCouponId != null || templateId != null) {
            return deal;
        }
        Map<String, Object> best = null;
        BigDecimal bestAmount = BigDecimal.ZERO;
        for (Map<String, Object> item : deal.coupons()) {
            if (!Boolean.TRUE.equals(item.get("usable"))) {
                continue;
            }
            BigDecimal amount = new BigDecimal(String.valueOf(item.get("amount")));
            if (best == null || amount.compareTo(bestAmount) > 0) {
                best = item;
                bestAmount = amount;
            }
        }
        if (best == null) {
            return deal;
        }
        return marketing.price(memberId, shopId, lines, (Long) best.get("memberCouponId"), (Long) best.get("templateId"));
    }

    private record Checkout(
            List<Map<String, Object>> items,
            boolean fromCart,
            long shopId,
            MarketingService.Deal deal,
            BigDecimal goods,
            BigDecimal activity,
            BigDecimal fullReduction,
            BigDecimal coupon,
            BigDecimal discount,
            BigDecimal payable
    ) {
        private Map<String, Object> view() {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("goods", goods);
            data.put("activity", activity);
            data.put("activityName", deal.activityName());
            data.put("fullReduction", fullReduction);
            data.put("fullReductionName", deal.fullReductionName());
            data.put("coupon", coupon);
            data.put("couponName", deal.couponName());
            data.put("coupons", couponRows(deal.coupons()));
            data.put("payable", payable);
            return data;
        }

        private static List<Map<String, Object>> couponRows(List<Map<String, Object>> source) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> item : source) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("memberCouponId", item.get("memberCouponId"));
                row.put("templateId", item.get("templateId"));
                row.put("name", item.get("name"));
                row.put("amount", item.get("amount"));
                row.put("threshold", item.get("threshold"));
                row.put("usable", item.get("usable"));
                row.put("reason", item.get("reason"));
                row.put("selected", item.get("selected"));
                rows.add(row);
            }
            return rows;
        }
    }

    @PostMapping("/api/c/orders/{id}/pay")
    public ApiResponse<Map<String, Object>> pay(@PathVariable long id) {
        unpaidOrders.closeExpired();
        return ApiResponse.ok(payments.prepay(MemberContext.id(), id));
    }

    @PostMapping("/api/c/orders/{id}/pay/confirm")
    public ApiResponse<Map<String, Object>> confirmPay(@PathVariable long id) {
        return ApiResponse.ok(payments.confirm(MemberContext.id(), id));
    }

    @PostMapping("/api/c/orders/{id}/receive")
    @Transactional
    public ApiResponse<Map<String, Object>> receive(@PathVariable long id) {
        long memberId = MemberContext.id();
        List<Map<String, Object>> found = jdbc.query("""
                SELECT order_no, payable_amount, order_status, fulfillment_mode
                FROM sales_order
                WHERE id = ? AND member_id = ?
                FOR UPDATE
                """, (rs, row) -> Map.of(
                "orderNo", rs.getString("order_no"),
                "amount", rs.getBigDecimal("payable_amount"),
                "status", rs.getString("order_status"),
                "mode", rs.getString("fulfillment_mode")
        ), id, memberId);
        if (found.isEmpty()) {
            throw new ApiException(404, "订单不存在");
        }
        Map<String, Object> order = found.get(0);
        if (!"EXPRESS".equals(order.get("mode"))) {
            throw new ApiException(400, "自提订单请到自提点核销");
        }
        String status = String.valueOf(order.get("status"));
        if (!"WAIT_RECEIVE".equals(status) && !"SHIPPING".equals(status)) {
            throw new ApiException(400, "当前订单还不能确认收货");
        }
        jdbc.update("""
                UPDATE sales_order SET order_status = 'COMPLETED', completed_at = NOW() WHERE id = ?
                """, id);
        points.grantCompleted(memberId, id, String.valueOf(order.get("orderNo")), (BigDecimal) order.get("amount"));
        jdbc.update("""
                INSERT INTO order_status_log
                (order_id, from_status, to_status, action, remark, operator_type, member_operator_id)
                VALUES (?, ?, 'COMPLETED', 'RECEIVE', '会员确认收货', 'MEMBER', ?)
                """, id, status, memberId);
        return ApiResponse.ok(Map.of("id", id, "status", "COMPLETED", "statusName", "已完成"));
    }

    private long shopOf(Map<String, Object> item) {
        Map<String, Object> sku = catalog.pricedSku(((Number) item.get("skuId")).longValue());
        return ((Number) sku.get("shopId")).longValue();
    }

    private Map<String, Object> address(long memberId, Long addressId) {
        List<Map<String, Object>> rows;
        if (addressId != null && addressId > 0) {
            rows = jdbc.query("""
                    SELECT receiver_name, receiver_mobile, province, city, district, detail_address
                    FROM member_address
                    WHERE id = ? AND member_id = ? AND status = 'ENABLED'
                    LIMIT 1
                    """, (rs, row) -> addressRow(rs), addressId, memberId);
        } else {
            rows = jdbc.query("""
                    SELECT receiver_name, receiver_mobile, province, city, district, detail_address
                    FROM member_address
                    WHERE member_id = ? AND status = 'ENABLED'
                    ORDER BY is_default DESC, id
                    LIMIT 1
                    """, (rs, row) -> addressRow(rs), memberId);
        }
        if (rows.isEmpty()) {
            throw new ApiException(400, "请先添加收货地址");
        }
        return rows.get(0);
    }

    private static Map<String, Object> addressRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", rs.getString("receiver_name"));
        item.put("mobile", rs.getString("receiver_mobile"));
        item.put("address", rs.getString("province") + rs.getString("city") + rs.getString("district") + rs.getString("detail_address"));
        return item;
    }

    private Map<String, Object> pickupPoint(long pointId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT point_name, address FROM pickup_point
                WHERE id = ? AND status = 'ENABLED'
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", rs.getString("point_name"));
            item.put("address", rs.getString("address"));
            return item;
        }, pointId);
        if (rows.isEmpty()) {
            throw new ApiException(400, "自提点不可用");
        }
        return rows.get(0);
    }

    private Map<String, Object> memberContact(long memberId) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT mobile, nickname FROM member_account WHERE id = ?",
                (rs, row) -> Map.of(
                        "mobile", rs.getString("mobile") == null ? "" : rs.getString("mobile"),
                        "nickname", rs.getString("nickname") == null ? "" : rs.getString("nickname")
                ),
                memberId
        );
        if (rows.isEmpty()) {
            return Map.of("mobile", "", "nickname", "");
        }
        return rows.get(0);
    }

    private static String json(Object value) {
        return String.valueOf(value == null ? "" : value).replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String text(String value) {
        if (value == null) {
            return "";
        }
        String text = value.trim();
        if (text.isEmpty() || "null".equalsIgnoreCase(text)) {
            return "";
        }
        return text;
    }

    private static BigDecimal money(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP);
    }

    private static String clock(java.sql.Timestamp value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        return text.length() >= 19 ? text.substring(0, 19) : text;
    }

    private void attachGoods(List<Map<String, Object>> orders) {
        if (orders.isEmpty()) {
            return;
        }
        Map<Long, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> order : orders) {
            List<Map<String, Object>> goods = new ArrayList<>();
            order.put("goods", goods);
            grouped.put((Long) order.get("id"), goods);
        }
        StringBuilder sql = new StringBuilder("""
                SELECT i.order_id, i.spu_id, i.sku_id, i.product_name_snapshot, i.quantity, i.item_amount,
                       COALESCE(
                         NULLIF(i.image_url_snapshot, ''),
                         NULLIF(k.main_image_url, ''),
                         (SELECT f.file_url FROM file_asset f
                           WHERE f.biz_type = 'PRODUCT' AND f.biz_id = i.spu_id
                           ORDER BY f.sort_no, f.id LIMIT 1),
                         '') image_url
                FROM sales_order_item i
                LEFT JOIN product_sku k ON k.id = i.sku_id
                WHERE i.order_id IN (
                """);
        sql.append("?,".repeat(grouped.size()));
        sql.setLength(sql.length() - 1);
        sql.append(") ORDER BY i.id");
        jdbc.query(sql.toString(), rs -> {
            List<Map<String, Object>> goods = grouped.get(rs.getLong("order_id"));
            if (goods == null) {
                return;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("spuId", rs.getLong("spu_id"));
            item.put("skuId", rs.getLong("sku_id"));
            item.put("name", rs.getString("product_name_snapshot"));
            item.put("imageUrl", rs.getString("image_url") == null ? "" : rs.getString("image_url"));
            item.put("quantity", rs.getInt("quantity"));
            item.put("amount", rs.getBigDecimal("item_amount"));
            goods.add(item);
        }, grouped.keySet().toArray());
    }

    private List<Map<String, Object>> orderGoods(long orderId) {
        return jdbc.query("""
                SELECT i.spu_id, i.sku_id, i.product_name_snapshot, i.quantity, i.sale_price, i.item_amount,
                       JSON_UNQUOTE(JSON_EXTRACT(i.spec_snapshot_json, '$.name')) spec_name,
                       COALESCE(
                         NULLIF(i.image_url_snapshot, ''),
                         NULLIF(k.main_image_url, ''),
                         (SELECT f.file_url FROM file_asset f
                           WHERE f.biz_type = 'PRODUCT' AND f.biz_id = i.spu_id
                           ORDER BY f.sort_no, f.id LIMIT 1),
                         '') image_url
                FROM sales_order_item i
                LEFT JOIN product_sku k ON k.id = i.sku_id
                WHERE i.order_id = ?
                ORDER BY i.id
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("spuId", rs.getLong("spu_id"));
            item.put("skuId", rs.getLong("sku_id"));
            item.put("name", rs.getString("product_name_snapshot"));
            item.put("spec", text(rs.getString("spec_name")));
            item.put("imageUrl", rs.getString("image_url") == null ? "" : rs.getString("image_url"));
            item.put("quantity", rs.getInt("quantity"));
            item.put("price", money(rs.getBigDecimal("sale_price")));
            item.put("amount", money(rs.getBigDecimal("item_amount")));
            return item;
        }, orderId);
    }

    private static String afterSaleHint(String status, String type) {
        if (status == null || status.isBlank()) {
            return "";
        }
        return switch (status) {
            case "PENDING_MERCHANT" -> pendingHint(type);
            case "WAIT_RETURN" -> SERVICE_RETURN(type)
                    ? "请把货退回，商家确认收回后继续处理"
                    : "请把货退回，商家确认收回后再退款";
            case "REFUNDING" -> "退款处理中，钱正在退回微信";
            case "REJECTED" -> "商家未同意，可以重新申请";
            case "ARBITRATING" -> "平台正在处理";
            default -> "";
        };
    }

    private static String pendingHint(String type) {
        return switch (type == null ? "" : type) {
            case "REFUND_ONLY" -> "退款还没完成，商家可以在售后里继续处理";
            case "EXCHANGE" -> "已申请换货，等商家处理";
            case "REPAIR" -> "已申请维修，等商家处理";
            case "RESHIP" -> "已申请补寄，等商家处理";
            case "PRICE_PROTECT" -> "已申请价保，等商家处理";
            default -> "已申请退货，等商家确认收回后再退款";
        };
    }

    private static boolean SERVICE_RETURN(String type) {
        return "EXCHANGE".equals(type) || "REPAIR".equals(type);
    }

    private static String statusName(String status) {
        return switch (status == null ? "" : status) {
            case "PENDING_PAY" -> "待付款";
            case "WAIT_SHIP" -> "待发货";
            case "SHIPPING" -> "配送中";
            case "WAIT_RECEIVE" -> "待收货";
            case "COMPLETED" -> "已完成";
            case "CANCELLED" -> "已关闭";
            case "REFUNDING" -> "退款中";
            case "REFUNDED" -> "已退款";
            default -> status;
        };
    }

    public record ApplyBody(String type, Long reasonId) {
    }

    public record CartBody(Long skuId, Integer quantity, Boolean selected) {
    }

    public record SelectionBody(Boolean selected) {
    }

    public record OrderBody(
            Long skuId,
            Integer quantity,
            String fulfillmentMode,
            Long addressId,
            Long pickupPointId,
            Long memberCouponId,
            Long templateId,
            Boolean skipCoupon
    ) {
    }
}
