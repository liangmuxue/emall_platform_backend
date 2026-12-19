package com.emall.mini.family;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.mini.catalog.MiniCatalogService;
import com.emall.mini.trade.MiniCartService;
import com.emall.trade.MarketingService;
import com.emall.trade.ShareOfferService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FamilyProcurementService {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbc;
    private final MiniCartService cart;
    private final MiniCatalogService catalog;
    private final MarketingService marketing;
    private final ShareOfferService shareOffers;

    public FamilyProcurementService(
            JdbcTemplate jdbc,
            MiniCartService cart,
            MiniCatalogService catalog,
            MarketingService marketing,
            ShareOfferService shareOffers
    ) {
        this.jdbc = jdbc;
        this.cart = cart;
        this.catalog = catalog;
        this.marketing = marketing;
        this.shareOffers = shareOffers;
    }

    @Transactional
    public Map<String, Object> create(long requesterId, Request body) {
        if (body == null || body.payerId() == null || body.payerId() <= 0) {
            throw new ApiException(400, "请选择家人");
        }
        long payerId = body.payerId();
        if (payerId == requesterId) {
            throw new ApiException(400, "请选其他家人");
        }
        if (!bound(requesterId, payerId)) {
            throw new ApiException(400, "还不是家人");
        }
        List<Line> lines = lines(requesterId, body);
        String mode = null;
        Long pickupId = null;
        String consignee = null;
        if ("SELF_PICKUP".equals(body.fulfillmentMode())) {
            if (body.pickupPointId() != null && body.pickupPointId() > 0) {
                mode = "SELF_PICKUP";
                pickupId = body.pickupPointId();
                consignee = pickupSnapshot(requesterId, pickupId);
            }
        } else if ("EXPRESS".equals(body.fulfillmentMode()) && body.addressId() != null && body.addressId() > 0) {
            mode = "EXPRESS";
            consignee = expressSnapshot(requesterId, body.addressId());
        }
        String remark = blank(body.remark());
        if (remark.length() > 500) {
            remark = remark.substring(0, 500);
        }
        String savedMode = mode;
        Long savedPickup = pickupId;
        String savedConsignee = consignee;
        String savedRemark = remark.isEmpty() ? null : remark;
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO family_procurement
                    (requester_member_id, payer_member_id, status, fulfillment_mode, pickup_point_id, consignee_snapshot_json, remark)
                    VALUES (?, ?, 'PENDING', ?, ?, ?, ?)
                    """, new String[]{"id"});
            statement.setLong(1, requesterId);
            statement.setLong(2, payerId);
            if (savedMode == null) {
                statement.setNull(3, java.sql.Types.VARCHAR);
            } else {
                statement.setString(3, savedMode);
            }
            if (savedPickup == null) {
                statement.setNull(4, java.sql.Types.BIGINT);
            } else {
                statement.setLong(4, savedPickup);
            }
            if (savedConsignee == null) {
                statement.setNull(5, java.sql.Types.VARCHAR);
            } else {
                statement.setString(5, savedConsignee);
            }
            if (savedRemark == null) {
                statement.setNull(6, java.sql.Types.VARCHAR);
            } else {
                statement.setString(6, savedRemark);
            }
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new ApiException(500, "代购没发出去");
        }
        long procurementId = key.longValue();
        for (Line line : lines) {
            jdbc.update("""
                    INSERT INTO family_procurement_item (procurement_id, sku_id, quantity, source)
                    VALUES (?, ?, ?, 'CART')
                    """, procurementId, line.skuId(), line.quantity());
            if (line.cartItemId() > 0) {
                jdbc.update("""
                        DELETE i FROM shopping_cart_item i
                        JOIN shopping_cart c ON c.id = i.cart_id
                        WHERE i.id = ? AND c.member_id = ?
                        """, line.cartItemId(), requesterId);
            }
        }
        return Map.of("id", procurementId);
    }

    public Map<String, Object> list(long memberId) {
        List<Map<String, Object>> incoming = new ArrayList<>();
        List<Map<String, Object>> outgoing = new ArrayList<>();
        jdbc.query("""
                SELECT p.id, p.status, p.created_at, p.requester_member_id, p.payer_member_id,
                       req.nickname requester_name, pay.nickname payer_name, o.payable_amount,
                       (SELECT COALESCE(SUM(i.quantity), 0) FROM family_procurement_item i WHERE i.procurement_id = p.id) pieces
                FROM family_procurement p
                JOIN member_account req ON req.id = p.requester_member_id
                JOIN member_account pay ON pay.id = p.payer_member_id
                LEFT JOIN sales_order o ON o.id = p.order_id
                WHERE p.requester_member_id = ? OR p.payer_member_id = ?
                ORDER BY p.id DESC
                LIMIT 40
                """, rs -> {
            long requesterId = rs.getLong("requester_member_id");
            boolean mine = requesterId == memberId;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("status", rs.getString("status"));
            item.put("statusName", statusName(rs.getString("status")));
            item.put("pieceCount", rs.getInt("pieces"));
            item.put("otherName", nameOf(mine ? rs.getString("payer_name") : rs.getString("requester_name")));
            Timestamp createdAt = rs.getTimestamp("created_at");
            String created = createdAt == null ? "" : String.valueOf(createdAt);
            item.put("createdAt", created.length() >= 19 ? created.substring(0, 19) : created);
            item.put("createdText", clock(createdAt));
            BigDecimal paid = rs.getBigDecimal("payable_amount");
            if (paid != null) {
                item.put("amount", paid);
            }
            if (mine) {
                outgoing.add(item);
            } else {
                incoming.add(item);
            }
        }, memberId, memberId);
        attachCards(incoming, outgoing);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("incoming", incoming);
        data.put("outgoing", outgoing);
        return data;
    }

    private void attachCards(List<Map<String, Object>> incoming, List<Map<String, Object>> outgoing) {
        List<Map<String, Object>> cards = new ArrayList<>();
        cards.addAll(incoming);
        cards.addAll(outgoing);
        Map<Long, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        Map<Long, BigDecimal> totals = new LinkedHashMap<>();
        for (Map<String, Object> card : cards) {
            long id = ((Number) card.get("id")).longValue();
            grouped.put(id, new ArrayList<>());
            totals.put(id, BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
        }
        if (!cards.isEmpty()) {
            String marks = "?,".repeat(cards.size());
            marks = marks.substring(0, marks.length() - 1);
            List<Map<String, Object>> lines = jdbc.query("""
                    SELECT i.procurement_id, i.sku_id, i.quantity, k.spu_id, k.sale_price, k.member_price, s.product_name
                    FROM family_procurement_item i
                    JOIN product_sku k ON k.id = i.sku_id
                    JOIN product_spu s ON s.id = k.spu_id
                    WHERE i.procurement_id IN (%s)
                    ORDER BY i.id
                    """.formatted(marks), (rs, index) -> {
                BigDecimal sale = rs.getBigDecimal("sale_price");
                BigDecimal member = rs.getBigDecimal("member_price");
                BigDecimal price = member != null && sale != null && member.signum() > 0 && member.compareTo(sale) <= 0
                        ? member
                        : sale;
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("procurementId", rs.getLong("procurement_id"));
                line.put("skuId", rs.getLong("sku_id"));
                line.put("spuId", rs.getLong("spu_id"));
                line.put("name", rs.getString("product_name"));
                line.put("quantity", rs.getInt("quantity"));
                line.put("price", price == null ? BigDecimal.ZERO : price);
                return line;
            }, grouped.keySet().toArray());
            List<Long> spuIds = lines.stream().map(line -> ((Number) line.get("spuId")).longValue()).distinct().toList();
            Map<Long, String> covers = catalog.coversForSpus(spuIds);
            for (Map<String, Object> line : lines) {
                long id = ((Number) line.get("procurementId")).longValue();
                int quantity = ((Number) line.get("quantity")).intValue();
                BigDecimal price = (BigDecimal) line.get("price");
                totals.put(id, totals.get(id).add(price.multiply(BigDecimal.valueOf(quantity))));
                String cover = covers.get(((Number) line.get("spuId")).longValue());
                Map<String, Object> goods = new LinkedHashMap<>();
                goods.put("skuId", line.get("skuId"));
                goods.put("name", line.get("name"));
                goods.put("imageUrl", cover == null ? "" : cover);
                goods.put("quantity", quantity);
                grouped.get(id).add(goods);
            }
        }
        for (Map<String, Object> card : cards) {
            long id = ((Number) card.get("id")).longValue();
            card.put("goods", grouped.get(id));
            if (!card.containsKey("amount")) {
                card.put("amount", totals.get(id).setScale(2, RoundingMode.HALF_UP));
            }
        }
    }

    public Map<String, Object> detail(long memberId, long id) {
        Row row = load(id);
        if (row.requesterId() != memberId && row.payerId() != memberId) {
            throw new ApiException(404, "代购不存在");
        }
        boolean payer = row.payerId() == memberId;
        List<Map<String, Object>> items = itemViews(row.id());
        Quote quote = quote(payer ? row.payerId() : 0, items, payer && "PENDING".equals(row.status()));
        Map<String, Object> data = base(row, payer);
        data.put("items", quote.items());
        data.put("pieceCount", quote.pieceCount());
        data.put("referenceAmount", quote.goods());
        if (payer) {
            data.put("goods", quote.goods());
            data.put("payable", quote.payable());
            data.put("coupon", quote.coupon());
            data.put("activity", quote.activity());
            data.put("fullReduction", quote.fullReduction());
        }
        return data;
    }

    @Transactional
    public Map<String, Object> place(long payerId, long id, Request body) {
        Row row = lock(id);
        if (row.payerId() != payerId) {
            throw new ApiException(404, "代购不存在");
        }
        if (!"PENDING".equals(row.status())) {
            throw new ApiException(400, "代购已结束");
        }
        Shipment shipment = shipment(payerId, row, body);
        if (row.orderId() != null) {
            List<Map<String, Object>> orders = jdbc.query("""
                    SELECT id, order_no, order_status, payable_amount
                    FROM sales_order WHERE id = ?
                    """, (rs, index) -> {
                Map<String, Object> order = new LinkedHashMap<>();
                order.put("id", rs.getLong("id"));
                order.put("orderNo", rs.getString("order_no"));
                order.put("status", rs.getString("order_status"));
                order.put("amount", rs.getBigDecimal("payable_amount"));
                return order;
            }, row.orderId());
            if (!orders.isEmpty()) {
                Map<String, Object> order = orders.get(0);
                String status = String.valueOf(order.get("status"));
                if ("PENDING_PAY".equals(status)) {
                    long pendingId = ((Number) order.get("id")).longValue();
                    jdbc.update("""
                            UPDATE sales_order
                            SET fulfillment_mode = ?, pickup_point_id = ?, consignee_snapshot_json = ?
                            WHERE id = ? AND order_status = 'PENDING_PAY'
                            """, (java.sql.PreparedStatement statement) -> {
                        statement.setString(1, shipment.mode());
                        if (shipment.pickupId() == null) {
                            statement.setNull(2, java.sql.Types.BIGINT);
                        } else {
                            statement.setLong(2, shipment.pickupId());
                        }
                        statement.setString(3, shipment.consignee());
                        statement.setLong(4, pendingId);
                    });
                    return Map.of("id", order.get("id"), "orderNo", order.get("orderNo"), "amount", order.get("amount"));
                }
                if (!"CANCELLED".equals(status)) {
                    jdbc.update("""
                            UPDATE family_procurement SET status = 'ORDERED' WHERE id = ? AND status = 'PENDING'
                            """, id);
                    throw new ApiException(400, "已经下过单");
                }
            }
        }
        List<Map<String, Object>> items = itemViews(id);
        if (items.isEmpty()) {
            throw new ApiException(400, "没有可买商品");
        }
        Quote quote = quote(payerId, items, true);
        String orderNo = "YJ" + System.currentTimeMillis();
        String savedMode = shipment.mode();
        Long savedPickup = shipment.pickupId();
        String savedConsignee = shipment.consignee();
        String savedRemark = row.remark();
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO sales_order
                    (order_no, member_id, recipient_member_id, proxy_order, shop_id, fulfillment_mode, pickup_point_id,
                     consignee_snapshot_json, goods_amount, full_reduction_amount, coupon_amount, discount_amount,
                     payable_amount, order_status, payment_status, remark)
                    VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING_PAY', 'UNPAID', ?)
                    """, new String[]{"id"});
            statement.setString(1, orderNo);
            statement.setLong(2, row.requesterId());
            statement.setLong(3, row.requesterId());
            statement.setLong(4, quote.shopId());
            statement.setString(5, savedMode);
            if (savedPickup == null) {
                statement.setNull(6, java.sql.Types.BIGINT);
            } else {
                statement.setLong(6, savedPickup);
            }
            statement.setString(7, savedConsignee);
            statement.setBigDecimal(8, quote.goodsAmount());
            statement.setBigDecimal(9, quote.fullReductionAmount());
            statement.setBigDecimal(10, quote.couponAmount());
            statement.setBigDecimal(11, quote.discountAmount());
            statement.setBigDecimal(12, quote.payableAmount());
            if (savedRemark == null || savedRemark.isBlank()) {
                statement.setNull(13, java.sql.Types.VARCHAR);
            } else {
                statement.setString(13, savedRemark);
            }
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new ApiException(500, "订单创建失败");
        }
        long orderId = key.longValue();
        for (Priced priced : quote.priced()) {
            jdbc.update("""
                    INSERT INTO sales_order_item
                    (order_id, spu_id, sku_id, product_name_snapshot, spec_snapshot_json, unit_name_snapshot,
                     sale_price, quantity, item_amount, in_points_zone, sharer_member_id, share_offer_id, share_discount_amount)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, orderId, priced.spuId(), priced.skuId(), priced.name(),
                    "{\"name\":\"" + json(priced.spec()) + "\"}", priced.unitName(),
                    priced.price(), priced.quantity(), priced.price().multiply(BigDecimal.valueOf(priced.quantity())),
                    priced.pointsZone() ? 1 : 0, priced.sharerId(), priced.offerId(),
                    priced.shareDiscount().multiply(BigDecimal.valueOf(priced.quantity())).setScale(2, RoundingMode.HALF_UP));
        }
        jdbc.update("""
                INSERT INTO order_status_log
                (order_id, to_status, action, remark, operator_type, member_operator_id)
                VALUES (?, 'PENDING_PAY', 'CREATE', '家人代购', 'MEMBER', ?)
                """, orderId, payerId);
        marketing.consume(payerId, orderId, quote.deal());
        jdbc.update("UPDATE family_procurement SET order_id = ? WHERE id = ? AND status = 'PENDING'", orderId, id);
        return Map.of("id", orderId, "orderNo", orderNo, "amount", quote.payableAmount());
    }

    @Transactional
    public Map<String, Object> cancel(long memberId, long id) {
        Row row = lock(id);
        if (row.requesterId() != memberId) {
            throw new ApiException(404, "代购不存在");
        }
        if (!"PENDING".equals(row.status())) {
            throw new ApiException(400, "代购已结束");
        }
        if (row.orderId() != null) {
            List<String> statuses = jdbc.query(
                    "SELECT order_status FROM sales_order WHERE id = ? FOR UPDATE",
                    (rs, index) -> rs.getString("order_status"),
                    row.orderId()
            );
            if (!statuses.isEmpty()) {
                String orderStatus = statuses.get(0);
                if ("PENDING_PAY".equals(orderStatus)) {
                    jdbc.update("""
                            UPDATE sales_order
                            SET order_status = 'CANCELLED', cancelled_at = NOW()
                            WHERE id = ? AND order_status = 'PENDING_PAY'
                            """, row.orderId());
                    marketing.release(row.orderId());
                    jdbc.update("""
                            INSERT INTO order_status_log
                            (order_id, from_status, to_status, action, remark, operator_type, member_operator_id)
                            VALUES (?, 'PENDING_PAY', 'CANCELLED', 'CANCEL', '发起人取消代付', 'MEMBER', ?)
                            """, row.orderId(), memberId);
                } else if (!"CANCELLED".equals(orderStatus)) {
                    throw new ApiException(400, "对方已付款");
                }
            }
        }
        int updated = jdbc.update(
                "UPDATE family_procurement SET status = 'CANCELLED' WHERE id = ? AND status = 'PENDING'",
                id
        );
        if (updated == 0) {
            throw new ApiException(400, "代购已结束");
        }
        restore(memberId, id);
        return Map.of("id", id, "status", "CANCELLED");
    }

    private void restore(long memberId, long procurementId) {
        List<long[]> lines = jdbc.query("""
                SELECT i.sku_id, i.quantity, s.shop_id
                FROM family_procurement_item i
                JOIN product_sku k ON k.id = i.sku_id
                JOIN product_spu s ON s.id = k.spu_id
                WHERE i.procurement_id = ?
                """, (rs, index) -> new long[]{rs.getLong("sku_id"), rs.getInt("quantity"), rs.getLong("shop_id")}, procurementId);
        for (long[] line : lines) {
            long cartId = ensureCart(memberId, line[2]);
            List<Long> existing = jdbc.query(
                    "SELECT id FROM shopping_cart_item WHERE cart_id = ? AND sku_id = ?",
                    (rs, index) -> rs.getLong("id"),
                    cartId,
                    line[0]
            );
            if (existing.isEmpty()) {
                jdbc.update(
                        "INSERT INTO shopping_cart_item (cart_id, sku_id, quantity, selected) VALUES (?, ?, ?, 1)",
                        cartId,
                        line[0],
                        (int) line[1]
                );
            } else {
                jdbc.update(
                        "UPDATE shopping_cart_item SET quantity = quantity + ?, selected = 1 WHERE id = ?",
                        (int) line[1],
                        existing.get(0)
                );
            }
        }
    }

    private long ensureCart(long memberId, long shopId) {
        List<Long> found = jdbc.query(
                "SELECT id FROM shopping_cart WHERE member_id = ? AND shop_id = ?",
                (rs, index) -> rs.getLong("id"),
                memberId,
                shopId
        );
        if (!found.isEmpty()) {
            return found.get(0);
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(
                    "INSERT INTO shopping_cart (member_id, shop_id) VALUES (?, ?)",
                    new String[]{"id"}
            );
            statement.setLong(1, memberId);
            statement.setLong(2, shopId);
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new ApiException(500, "购物车创建失败");
        }
        return key.longValue();
    }

    private Shipment shipment(long payerId, Row row, Request body) {
        String mode = body != null && body.fulfillmentMode() != null && !body.fulfillmentMode().isBlank()
                ? body.fulfillmentMode()
                : row.mode();
        if ("SELF_PICKUP".equals(mode)) {
            Long pointId = body != null && body.pickupPointId() != null && body.pickupPointId() > 0
                    ? body.pickupPointId()
                    : row.pickupId();
            if (pointId == null) {
                throw new ApiException(400, "请选择自提点");
            }
            String consignee;
            if (body != null && body.pickupPointId() != null && body.pickupPointId() > 0) {
                consignee = pickupSnapshot(payerId, pointId);
            } else if (row.consignee() != null && !row.consignee().isBlank()) {
                consignee = row.consignee();
            } else {
                consignee = pickupSnapshot(payerId, pointId);
            }
            return new Shipment("SELF_PICKUP", pointId, consignee);
        }
        if ("EXPRESS".equals(mode)) {
            if (body != null && body.addressId() != null && body.addressId() > 0) {
                return new Shipment("EXPRESS", null, expressSnapshot(payerId, body.addressId()));
            }
            if (row.consignee() != null && !row.consignee().isBlank() && row.consignee().contains("\"address\"")) {
                return new Shipment("EXPRESS", null, row.consignee());
            }
            throw new ApiException(400, "请选收货地址");
        }
        throw new ApiException(400, "请填收货信息");
    }

    private List<Line> lines(long requesterId, Request body) {
        List<Line> lines = new ArrayList<>();
        if (body.skuId() != null) {
            int quantity = body.quantity() == null ? 1 : body.quantity();
            if (quantity < 1) {
                throw new ApiException(400, "数量至少为1");
            }
            checkSku(body.skuId(), quantity);
            lines.add(new Line(0, body.skuId(), quantity));
            return lines;
        }
        Map<String, Object> current = cart.cart(requesterId);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> selected = ((List<Map<String, Object>>) current.get("items")).stream()
                .filter(item -> Boolean.TRUE.equals(item.get("selected")))
                .toList();
        if (selected.isEmpty()) {
            throw new ApiException(400, "请先选商品");
        }
        for (Map<String, Object> item : selected) {
            long skuId = ((Number) item.get("skuId")).longValue();
            int quantity = ((Number) item.get("quantity")).intValue();
            checkSku(skuId, quantity);
            lines.add(new Line(((Number) item.get("id")).longValue(), skuId, quantity));
        }
        return lines;
    }

    private void checkSku(long skuId, int quantity) {
        Map<String, Object> sku = catalog.pricedSku(skuId);
        int stock = ((Number) sku.get("stock")).intValue();
        if (quantity > stock) {
            throw new ApiException(400, "库存不足");
        }
    }

    private List<Map<String, Object>> itemViews(long procurementId) {
        List<Map<String, Object>> items = jdbc.query("""
                SELECT i.sku_id, i.quantity, k.spu_id, k.sku_name, k.unit_name, k.sale_price, k.member_price,
                       k.status sku_status, s.product_name, s.shop_id, s.category_id, s.points_zone, s.sales_status,
                       IFNULL(st.available_qty, 0) stock,
                       (SELECT COUNT(*) FROM product_sku child WHERE child.parent_sku_id = k.id) child_count
                FROM family_procurement_item i
                JOIN product_sku k ON k.id = i.sku_id
                JOIN product_spu s ON s.id = k.spu_id
                LEFT JOIN inventory_stock st ON st.sku_id = k.id
                WHERE i.procurement_id = ?
                ORDER BY i.id
                """, (rs, index) -> {
            BigDecimal sale = rs.getBigDecimal("sale_price");
            BigDecimal member = rs.getBigDecimal("member_price");
            BigDecimal price = member != null && sale != null && member.signum() > 0 && member.compareTo(sale) <= 0
                    ? member
                    : sale;
            boolean onSale = "ON_SALE".equals(rs.getString("sales_status"))
                    && "ENABLED".equals(rs.getString("sku_status"))
                    && sale != null
                    && rs.getInt("child_count") == 0;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("skuId", rs.getLong("sku_id"));
            item.put("spuId", rs.getLong("spu_id"));
            item.put("name", rs.getString("product_name"));
            item.put("spec", rs.getString("sku_name") == null ? "" : rs.getString("sku_name"));
            item.put("unitName", rs.getString("unit_name") == null || rs.getString("unit_name").isBlank() ? "件" : rs.getString("unit_name"));
            item.put("price", price == null ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : price.setScale(2, RoundingMode.HALF_UP));
            item.put("shopId", rs.getLong("shop_id"));
            item.put("categoryId", rs.getLong("category_id"));
            item.put("stock", rs.getInt("stock"));
            item.put("pointsZone", rs.getString("points_zone"));
            item.put("onSale", onSale);
            item.put("quantity", rs.getInt("quantity"));
            return item;
        }, procurementId);
        if (items.isEmpty()) {
            return items;
        }
        List<Long> spuIds = items.stream().map(item -> ((Number) item.get("spuId")).longValue()).distinct().toList();
        Map<Long, String> covers = catalog.coversForSpus(spuIds);
        for (Map<String, Object> item : items) {
            String cover = covers.get(((Number) item.get("spuId")).longValue());
            item.put("imageUrl", cover == null ? "" : cover);
        }
        return items;
    }

    private Quote quote(long memberId, List<Map<String, Object>> items, boolean priceIt) {
        shareOffers.applyAll(items, memberId > 0 ? memberId : null);
        List<Map<String, Object>> views = new ArrayList<>();
        List<Priced> priced = new ArrayList<>();
        List<MarketingService.SaleLine> lines = new ArrayList<>();
        long shopId = 0;
        int pieceCount = 0;
        BigDecimal catalogAmount = BigDecimal.ZERO;
        for (Map<String, Object> item : items) {
            long lineShop = ((Number) item.get("shopId")).longValue();
            if (shopId == 0) {
                shopId = lineShop;
            } else if (lineShop != shopId) {
                throw new ApiException(400, "请分开结算");
            }
            int quantity = ((Number) item.get("quantity")).intValue();
            int stock = ((Number) item.get("stock")).intValue();
            if (priceIt && !Boolean.TRUE.equals(item.get("onSale"))) {
                throw new ApiException(400, "商品已下架");
            }
            if (priceIt && quantity > stock) {
                throw new ApiException(400, "库存不足");
            }
            BigDecimal price = ((BigDecimal) item.get("price")).setScale(2, RoundingMode.HALF_UP);
            catalogAmount = catalogAmount.add(price.multiply(BigDecimal.valueOf(quantity)));
            pieceCount += quantity;
            String zone = item.get("pointsZone") == null ? "" : String.valueOf(item.get("pointsZone"));
            Long sharerId = item.get("sharerMemberId") instanceof Number number ? number.longValue() : null;
            Long offerId = item.get("shareOfferId") instanceof Number number ? number.longValue() : null;
            BigDecimal shareDiscount = item.get("shareDiscount") == null
                    ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP)
                    : new BigDecimal(String.valueOf(item.get("shareDiscount"))).setScale(2, RoundingMode.HALF_UP);
            priced.add(new Priced(
                    ((Number) item.get("spuId")).longValue(),
                    ((Number) item.get("skuId")).longValue(),
                    String.valueOf(item.get("name")),
                    String.valueOf(item.get("spec") == null ? "" : item.get("spec")),
                    String.valueOf(item.get("unitName") == null ? "件" : item.get("unitName")),
                    price,
                    quantity,
                    !zone.isBlank(),
                    sharerId,
                    offerId,
                    shareDiscount
            ));
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("name", item.get("name"));
            view.put("spec", item.get("spec"));
            view.put("quantity", quantity);
            view.put("price", price);
            view.put("imageUrl", item.get("imageUrl"));
            views.add(view);
            lines.add(new MarketingService.SaleLine(
                    ((Number) item.get("skuId")).longValue(),
                    ((Number) item.get("spuId")).longValue(),
                    ((Number) item.get("categoryId")).longValue(),
                    price,
                    quantity
            ));
        }
        catalogAmount = catalogAmount.setScale(2, RoundingMode.HALF_UP);
        if (!priceIt || memberId <= 0 || lines.isEmpty()) {
            return new Quote(views, priced, null, shopId, pieceCount, catalogAmount, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, catalogAmount, catalogAmount);
        }
        MarketingService.Deal deal = marketing.price(memberId, shopId, lines, null, null);
        Map<String, Object> best = null;
        BigDecimal bestAmount = BigDecimal.ZERO;
        for (Map<String, Object> coupon : deal.coupons()) {
            if (!Boolean.TRUE.equals(coupon.get("usable"))) {
                continue;
            }
            BigDecimal amount = new BigDecimal(String.valueOf(coupon.get("amount")));
            if (best == null || amount.compareTo(bestAmount) > 0) {
                best = coupon;
                bestAmount = amount;
            }
        }
        if (best != null) {
            deal = marketing.price(memberId, shopId, lines, (Long) best.get("memberCouponId"), (Long) best.get("templateId"));
        }
        BigDecimal goods = new BigDecimal(deal.goods()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal activity = new BigDecimal(deal.activity()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal fullReduction = new BigDecimal(deal.fullReduction()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal coupon = new BigDecimal(deal.coupon()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal discount = activity.add(fullReduction).add(coupon).setScale(2, RoundingMode.HALF_UP);
        BigDecimal payable = goods.subtract(discount).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        return new Quote(views, priced, deal, shopId, pieceCount, goods, activity, fullReduction, coupon, discount, payable);
    }

    private Map<String, Object> base(Row row, boolean payer) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", row.id());
        data.put("status", row.status());
        data.put("statusName", statusName(row.status()));
        data.put("role", payer ? "payer" : "requester");
        data.put("canPay", payer && "PENDING".equals(row.status()));
        data.put("canCancel", !payer && "PENDING".equals(row.status()));
        data.put("otherName", payer ? row.requesterName() : row.payerName());
        data.put("remark", row.remark() == null ? "" : row.remark());
        data.put("orderId", row.orderId());
        String mode = "";
        if ("SELF_PICKUP".equals(row.mode())) {
            mode = "pickup";
        } else if ("EXPRESS".equals(row.mode())) {
            mode = "express";
        }
        data.put("mode", mode);
        if ("EXPRESS".equals(row.mode()) && row.consigneeName() != null) {
            Map<String, Object> consignee = new LinkedHashMap<>();
            consignee.put("name", row.consigneeName());
            consignee.put("mobile", row.consigneeMobile() == null ? "" : row.consigneeMobile());
            consignee.put("text", row.consigneeAddress() == null ? "" : row.consigneeAddress());
            data.put("consignee", consignee);
        } else {
            data.put("consignee", null);
        }
        if ("SELF_PICKUP".equals(row.mode()) && row.pickupId() != null) {
            Map<String, Object> pickup = new LinkedHashMap<>();
            pickup.put("id", row.pickupId());
            pickup.put("name", row.consigneeName() == null ? "" : row.consigneeName());
            pickup.put("text", row.pickupText() == null ? "" : row.pickupText());
            data.put("pickup", pickup);
        } else {
            data.put("pickup", null);
        }
        return data;
    }

    private Row load(long id) {
        List<Row> rows = query(id, false);
        if (rows.isEmpty()) {
            throw new ApiException(404, "代购不存在");
        }
        return rows.get(0);
    }

    private Row lock(long id) {
        List<Row> rows = query(id, true);
        if (rows.isEmpty()) {
            throw new ApiException(404, "代购不存在");
        }
        return rows.get(0);
    }

    private List<Row> query(long id, boolean lock) {
        String sql = """
                SELECT p.id, p.requester_member_id, p.payer_member_id, p.status, p.fulfillment_mode, p.pickup_point_id,
                       p.consignee_snapshot_json, p.remark, p.order_id,
                       JSON_UNQUOTE(JSON_EXTRACT(p.consignee_snapshot_json, '$.name')) consignee_name,
                       JSON_UNQUOTE(JSON_EXTRACT(p.consignee_snapshot_json, '$.mobile')) consignee_mobile,
                       JSON_UNQUOTE(JSON_EXTRACT(p.consignee_snapshot_json, '$.address')) consignee_address,
                       JSON_UNQUOTE(JSON_EXTRACT(p.consignee_snapshot_json, '$.pickup')) pickup_text,
                       req.nickname requester_name, pay.nickname payer_name
                FROM family_procurement p
                JOIN member_account req ON req.id = p.requester_member_id
                JOIN member_account pay ON pay.id = p.payer_member_id
                WHERE p.id = ?
                """ + (lock ? " FOR UPDATE" : "");
        return jdbc.query(sql, (rs, index) -> {
            long pickupId = rs.getLong("pickup_point_id");
            Long pickup = rs.wasNull() ? null : pickupId;
            long orderId = rs.getLong("order_id");
            Long order = rs.wasNull() ? null : orderId;
            return new Row(
                    rs.getLong("id"),
                    rs.getLong("requester_member_id"),
                    rs.getLong("payer_member_id"),
                    nameOf(rs.getString("requester_name")),
                    nameOf(rs.getString("payer_name")),
                    rs.getString("status"),
                    rs.getString("fulfillment_mode"),
                    pickup,
                    rs.getString("consignee_snapshot_json"),
                    text(rs.getString("consignee_name")),
                    text(rs.getString("consignee_mobile")),
                    text(rs.getString("consignee_address")),
                    text(rs.getString("pickup_text")),
                    rs.getString("remark"),
                    order
            );
        }, id);
    }

    private String expressSnapshot(long memberId, long addressId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT receiver_name, receiver_mobile, province, city, district, detail_address
                FROM member_address
                WHERE id = ? AND member_id = ? AND status = 'ENABLED'
                LIMIT 1
                """, (rs, index) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", rs.getString("receiver_name"));
            item.put("mobile", rs.getString("receiver_mobile"));
            item.put("address", rs.getString("province") + rs.getString("city") + rs.getString("district") + rs.getString("detail_address"));
            return item;
        }, addressId, memberId);
        if (rows.isEmpty()) {
            throw new ApiException(400, "请选收货地址");
        }
        Map<String, Object> address = rows.get(0);
        return "{\"name\":\"" + json(address.get("name")) + "\",\"mobile\":\"" + json(address.get("mobile"))
                + "\",\"address\":\"" + json(address.get("address")) + "\"}";
    }

    private String pickupSnapshot(long memberId, long pointId) {
        List<Map<String, Object>> points = jdbc.query("""
                SELECT point_name, address FROM pickup_point WHERE id = ? AND status = 'ENABLED'
                """, (rs, index) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", rs.getString("point_name"));
            item.put("address", rs.getString("address"));
            return item;
        }, pointId);
        if (points.isEmpty()) {
            throw new ApiException(400, "请选择自提点");
        }
        List<String> mobiles = jdbc.query(
                "SELECT mobile FROM member_account WHERE id = ?",
                (rs, index) -> rs.getString("mobile") == null ? "" : rs.getString("mobile"),
                memberId
        );
        String mobile = mobiles.isEmpty() ? "" : mobiles.get(0);
        Map<String, Object> point = points.get(0);
        return "{\"name\":\"" + json(point.get("name")) + "\",\"pickup\":\"" + json(point.get("address"))
                + "\",\"mobile\":\"" + json(mobile) + "\"}";
    }

    private boolean bound(long left, long right) {
        if (left <= 0 || right <= 0 || left == right) {
            return false;
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM family_binding WHERE member_a_id = ? AND member_b_id = ?",
                Integer.class,
                Math.min(left, right),
                Math.max(left, right)
        );
        return count != null && count > 0;
    }

    private static String statusName(String status) {
        if ("ORDERED".equals(status)) {
            return "已下单";
        }
        if ("CANCELLED".equals(status)) {
            return "已取消";
        }
        return "待付款";
    }

    private static String nameOf(String nickname) {
        String name = nickname == null ? "" : nickname.trim();
        return name.isEmpty() ? "会员" : name;
    }

    private static String blank(String value) {
        return value == null ? "" : value.trim();
    }

    private static String text(String value) {
        if (value == null || "null".equals(value)) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String clock(Timestamp time) {
        if (time == null) {
            return "";
        }
        return CLOCK.format(time.toInstant().atZone(ZONE));
    }

    private static String json(Object value) {
        return String.valueOf(value == null ? "" : value)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    public record Request(
            Long payerId,
            String fulfillmentMode,
            Long addressId,
            Long pickupPointId,
            Long skuId,
            Integer quantity,
            String remark
    ) {
    }

    private record Shipment(String mode, Long pickupId, String consignee) {
    }

    private record Line(long cartItemId, long skuId, int quantity) {
    }

    private record Priced(
            long spuId,
            long skuId,
            String name,
            String spec,
            String unitName,
            BigDecimal price,
            int quantity,
            boolean pointsZone,
            Long sharerId,
            Long offerId,
            BigDecimal shareDiscount
    ) {
    }

    private record Quote(
            List<Map<String, Object>> items,
            List<Priced> priced,
            MarketingService.Deal deal,
            long shopId,
            int pieceCount,
            BigDecimal goodsAmount,
            BigDecimal activityAmount,
            BigDecimal fullReductionAmount,
            BigDecimal couponAmount,
            BigDecimal discountAmount,
            BigDecimal payableAmount
    ) {
        private BigDecimal goods() {
            return goodsAmount;
        }

        private BigDecimal activity() {
            return activityAmount;
        }

        private BigDecimal fullReduction() {
            return fullReductionAmount;
        }

        private BigDecimal coupon() {
            return couponAmount;
        }

        private BigDecimal payable() {
            return payableAmount;
        }
    }

    private record Row(
            long id,
            long requesterId,
            long payerId,
            String requesterName,
            String payerName,
            String status,
            String mode,
            Long pickupId,
            String consignee,
            String consigneeName,
            String consigneeMobile,
            String consigneeAddress,
            String pickupText,
            String remark,
            Long orderId
    ) {
    }
}
