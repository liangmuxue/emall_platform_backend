package com.emall.trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.catalog.CatalogService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ShareOfferService {

    private static final BigDecimal MIN_PRICE = new BigDecimal("0.01");
    private static final BigDecimal TEN = BigDecimal.TEN;

    private final JdbcTemplate jdbc;
    private final CatalogService catalog;

    public ShareOfferService(JdbcTemplate jdbc, CatalogService catalog) {
        this.jdbc = jdbc;
        this.catalog = catalog;
    }

    public Map<String, Object> merchantOffer(long accountId, long spuId) {
        long shopId = catalog.merchantShopId(accountId);
        requireShopProduct(shopId, spuId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("spuId", spuId);
        data.put("productName", productName(spuId));
        Offer offer = offerOf(spuId);
        if (offer == null) {
            data.put("enabled", false);
            data.put("offerType", "RATE");
            data.put("offerValue", "8.50");
            data.put("members", List.of());
            data.put("stats", List.of());
            return data;
        }
        data.put("enabled", "ENABLED".equals(offer.status()));
        data.put("offerType", offer.type());
        data.put("offerValue", money(offer.value()));
        data.put("members", members(offer.id()));
        data.put("stats", stats(offer.id(), spuId));
        return data;
    }

    public List<Map<String, Object>> searchMembers(long accountId, String keyword) {
        catalog.merchantShopId(accountId);
        String text = keyword == null ? "" : keyword.trim();
        if (text.length() < 2) {
            return List.of();
        }
        String like = "%" + text + "%";
        return jdbc.query("""
                SELECT id, nickname, mobile
                FROM member_account
                WHERE status = 'ENABLED' AND (mobile LIKE ? OR nickname LIKE ?)
                ORDER BY id DESC
                LIMIT 20
                """, (rs, row) -> memberRow(rs.getLong("id"), rs.getString("nickname"), rs.getString("mobile")), like, like);
    }

    @Transactional
    public Map<String, Object> save(long accountId, long spuId, SaveBody body) {
        long shopId = catalog.merchantShopId(accountId);
        requireShopProduct(shopId, spuId);
        if (body == null) {
            throw new ApiException(400, "请填写分享优惠");
        }
        boolean enabled = Boolean.TRUE.equals(body.enabled());
        String type = "AMOUNT".equals(body.offerType()) ? "AMOUNT" : "RATE";
        BigDecimal value = parseValue(type, body.offerValue());
        List<Long> memberIds = uniqueMembers(body.memberIds());
        if (enabled && memberIds.isEmpty()) {
            throw new ApiException(400, "请选择分享人");
        }
        Offer existing = offerOf(spuId);
        long offerId;
        if (existing == null) {
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            jdbc.update(connection -> {
                var statement = connection.prepareStatement("""
                        INSERT INTO product_share_offer (shop_id, spu_id, offer_type, offer_value, status)
                        VALUES (?, ?, ?, ?, ?)
                        """, new String[]{"id"});
                statement.setLong(1, shopId);
                statement.setLong(2, spuId);
                statement.setString(3, type);
                statement.setBigDecimal(4, value);
                statement.setString(5, enabled ? "ENABLED" : "DISABLED");
                return statement;
            }, keys);
            Number key = keys.getKey();
            if (key == null) {
                throw new ApiException(500, "保存失败");
            }
            offerId = key.longValue();
        } else {
            offerId = existing.id();
            jdbc.update("""
                    UPDATE product_share_offer
                    SET offer_type = ?, offer_value = ?, status = ?
                    WHERE id = ?
                    """, type, value, enabled ? "ENABLED" : "DISABLED", offerId);
            jdbc.update("DELETE FROM product_share_offer_member WHERE offer_id = ?", offerId);
        }
        for (Long memberId : memberIds) {
            jdbc.update(
                    "INSERT INTO product_share_offer_member (offer_id, member_id) VALUES (?, ?)",
                    offerId,
                    memberId
            );
        }
        return merchantOffer(accountId, spuId);
    }

    public Hit hit(Long memberId, long spuId, BigDecimal base, Long inviterId) {
        if (base == null || base.signum() <= 0) {
            return null;
        }
        Offer offer = activeOffer(spuId);
        if (offer == null) {
            return null;
        }
        Long sharer = sharerOf(memberId, spuId, offer.id(), inviterId);
        if (sharer == null) {
            return null;
        }
        BigDecimal price = offerPrice(offer, base);
        if (price.compareTo(base) > 0) {
            price = base;
        }
        return new Hit(offer.id(), sharer, money(base), price, money(base.subtract(price).max(BigDecimal.ZERO)));
    }

    public void apply(Map<String, Object> item, Long memberId, Long inviterId) {
        if (item == null || item.get("price") == null || Boolean.TRUE.equals(item.get("shareOffer"))) {
            return;
        }
        long spuId = spuIdOf(item);
        BigDecimal base = money(new BigDecimal(String.valueOf(item.get("price"))));
        Hit hit = hit(memberId, spuId, base, inviterId);
        if (hit == null) {
            return;
        }
        item.put("shareOffer", true);
        item.put("shareOfferId", hit.offerId());
        item.put("sharerMemberId", hit.sharerId());
        item.put("shareDiscount", hit.unitOff());
        if (hit.price().compareTo(base) < 0) {
            Object market = item.get("marketPrice");
            if (market == null || new BigDecimal(String.valueOf(market)).compareTo(base) < 0) {
                item.put("marketPrice", base);
            }
            item.put("price", hit.price());
        }
    }

    public void applyAll(List<Map<String, Object>> items, Long memberId) {
        if (items == null) {
            return;
        }
        for (Map<String, Object> item : items) {
            apply(item, memberId, null);
        }
    }

    public void capture(long memberId, long spuId, long sharerId) {
        if (sharerId <= 0 || sharerId == memberId) {
            return;
        }
        Offer offer = activeOffer(spuId);
        if (offer == null || !designated(offer.id(), sharerId)) {
            return;
        }
        jdbc.update("""
                INSERT INTO member_share_offer (member_id, spu_id, sharer_member_id, offer_id, captured_at)
                VALUES (?, ?, ?, ?, NOW())
                ON DUPLICATE KEY UPDATE sharer_member_id = VALUES(sharer_member_id),
                                        offer_id = VALUES(offer_id),
                                        captured_at = NOW()
                """, memberId, spuId, sharerId, offer.id());
    }

    private Long sharerOf(Long memberId, long spuId, long offerId, Long inviterId) {
        if (memberId != null && designated(offerId, memberId)) {
            return memberId;
        }
        if (inviterId != null && inviterId > 0
                && (memberId == null || inviterId.longValue() != memberId)
                && designated(offerId, inviterId)) {
            return inviterId;
        }
        if (memberId == null) {
            return null;
        }
        List<Long> captured = jdbc.query("""
                SELECT sharer_member_id FROM member_share_offer
                WHERE member_id = ? AND spu_id = ?
                """, (rs, row) -> rs.getLong(1), memberId, spuId);
        if (captured.isEmpty()) {
            return null;
        }
        long sharer = captured.get(0);
        if (sharer == memberId || !designated(offerId, sharer)) {
            return null;
        }
        return sharer;
    }

    private Offer activeOffer(long spuId) {
        Offer offer = offerOf(spuId);
        if (offer == null || !"ENABLED".equals(offer.status())) {
            return null;
        }
        return offer;
    }

    private Offer offerOf(long spuId) {
        List<Offer> rows = jdbc.query("""
                SELECT id, offer_type, offer_value, status
                FROM product_share_offer WHERE spu_id = ?
                """, (rs, row) -> new Offer(
                rs.getLong("id"),
                rs.getString("offer_type"),
                rs.getBigDecimal("offer_value"),
                rs.getString("status")
        ), spuId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean designated(long offerId, long memberId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_share_offer_member m
                JOIN member_account a ON a.id = m.member_id AND a.status = 'ENABLED'
                WHERE m.offer_id = ? AND m.member_id = ?
                """, Integer.class, offerId, memberId);
        return count != null && count > 0;
    }

    private List<Map<String, Object>> members(long offerId) {
        return jdbc.query("""
                SELECT a.id, a.nickname, a.mobile
                FROM product_share_offer_member m
                JOIN member_account a ON a.id = m.member_id
                WHERE m.offer_id = ?
                ORDER BY m.member_id
                """, (rs, row) -> memberRow(rs.getLong("id"), rs.getString("nickname"), rs.getString("mobile")), offerId);
    }

    private List<Map<String, Object>> stats(long offerId, long spuId) {
        List<Map<String, Object>> people = members(offerId);
        for (Map<String, Object> person : people) {
            long memberId = ((Number) person.get("id")).longValue();
            Integer registers = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM member_referral
                    WHERE inviter_member_id = ? AND source_type = 'PRODUCT' AND source_id = ?
                    """, Integer.class, memberId, spuId);
            Map<String, Object> sales = jdbc.query("""
                    SELECT COUNT(DISTINCT o.id) order_count,
                           COALESCE(SUM(
                             CASE WHEN i.quantity <= 0 THEN 0
                                  ELSE i.item_amount * (i.quantity - i.refund_qty) / i.quantity
                             END
                           ), 0) sales_amount,
                           COALESCE(SUM(
                             CASE WHEN i.quantity <= 0 THEN 0
                                  ELSE i.share_discount_amount * (i.quantity - i.refund_qty) / i.quantity
                             END
                           ), 0) discount_amount
                    FROM sales_order_item i
                    JOIN sales_order o ON o.id = i.order_id
                    WHERE i.spu_id = ?
                      AND i.sharer_member_id = ?
                      AND o.member_id <> ?
                      AND o.payment_status = 'PAID'
                      AND o.order_status <> 'CANCELLED'
                    """, rs -> {
                Map<String, Object> row = new LinkedHashMap<>();
                if (rs.next()) {
                    row.put("orderCount", rs.getInt("order_count"));
                    row.put("salesAmount", money(rs.getBigDecimal("sales_amount")));
                    row.put("discountAmount", money(rs.getBigDecimal("discount_amount")));
                } else {
                    row.put("orderCount", 0);
                    row.put("salesAmount", "0.00");
                    row.put("discountAmount", "0.00");
                }
                return row;
            }, spuId, memberId, memberId);
            person.put("registerCount", registers == null ? 0 : registers);
            person.put("orderCount", sales.get("orderCount"));
            person.put("salesAmount", sales.get("salesAmount"));
            person.put("discountAmount", sales.get("discountAmount"));
        }
        return people;
    }

    private List<Long> uniqueMembers(List<Long> source) {
        List<Long> ids = new ArrayList<>();
        if (source == null) {
            return ids;
        }
        for (Long id : source) {
            if (id == null || id <= 0 || ids.contains(id)) {
                continue;
            }
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM member_account WHERE id = ? AND status = 'ENABLED'",
                    Integer.class,
                    id
            );
            if (count == null || count == 0) {
                throw new ApiException(400, "有会员不存在或已停用");
            }
            ids.add(id);
        }
        return ids;
    }

    private BigDecimal parseValue(String type, Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) {
            throw new ApiException(400, "请填写优惠");
        }
        BigDecimal value;
        try {
            value = new BigDecimal(String.valueOf(raw).trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException exception) {
            throw new ApiException(400, "优惠格式不对");
        }
        if ("AMOUNT".equals(type)) {
            if (value.signum() <= 0) {
                throw new ApiException(400, "减免金额要大于 0");
            }
            return value;
        }
        if (value.compareTo(new BigDecimal("0.10")) < 0 || value.compareTo(new BigDecimal("9.90")) > 0) {
            throw new ApiException(400, "折扣请填 0.1 到 9.9");
        }
        return value;
    }

    private BigDecimal offerPrice(Offer offer, BigDecimal base) {
        BigDecimal price;
        if ("AMOUNT".equals(offer.type())) {
            price = base.subtract(offer.value());
        } else {
            price = base.multiply(offer.value()).divide(TEN, 2, RoundingMode.HALF_UP);
        }
        if (price.compareTo(MIN_PRICE) < 0) {
            return MIN_PRICE;
        }
        return money(price);
    }

    private void requireShopProduct(long shopId, long spuId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM product_spu WHERE id = ? AND shop_id = ?",
                Integer.class,
                spuId,
                shopId
        );
        if (count == null || count == 0) {
            throw new ApiException(404, "商品不存在");
        }
    }

    private String productName(long spuId) {
        List<String> names = jdbc.query(
                "SELECT product_name FROM product_spu WHERE id = ?",
                (rs, row) -> rs.getString(1),
                spuId
        );
        return names.isEmpty() ? "" : names.get(0);
    }

    private static long spuIdOf(Map<String, Object> item) {
        Object spu = item.get("spuId");
        if (spu == null) {
            spu = item.get("id");
        }
        return ((Number) spu).longValue();
    }

    private static Map<String, Object> memberRow(long id, String nickname, String mobile) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("nickname", nickname == null ? "" : nickname);
        item.put("mobile", mobile == null ? "" : mobile);
        return item;
    }

    private static BigDecimal money(BigDecimal value) {
        if (value == null) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private record Offer(long id, String type, BigDecimal value, String status) {
    }

    public record Hit(long offerId, long sharerId, BigDecimal base, BigDecimal price, BigDecimal unitOff) {
    }

    public record SaveBody(Boolean enabled, String offerType, Object offerValue, List<Long> memberIds) {
    }
}
