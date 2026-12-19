package com.emall.mini.trade;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import com.emall.mini.catalog.MiniCatalogService;
import com.emall.trade.ShareOfferService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MiniCartService {

    private final JdbcTemplate jdbc;
    private final MiniCatalogService catalog;
    private final ShareOfferService shareOffers;

    public MiniCartService(JdbcTemplate jdbc, MiniCatalogService catalog, ShareOfferService shareOffers) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.shareOffers = shareOffers;
    }

    public Map<String, Object> cart(long memberId) {
        List<Map<String, Object>> items = jdbc.query("""
                SELECT i.id, i.quantity, i.selected, k.id sku_id, s.id spu_id, s.product_name, s.subtitle,
                       s.sales_status, k.status sku_status, k.sale_price, k.market_price, k.member_price,
                       IFNULL(st.available_qty, 0) stock,
                       (SELECT COUNT(*) FROM product_sku child WHERE child.parent_sku_id = k.id) child_count
                FROM shopping_cart_item i
                JOIN shopping_cart c ON c.id = i.cart_id
                JOIN product_sku k ON k.id = i.sku_id
                JOIN product_spu s ON s.id = k.spu_id
                LEFT JOIN inventory_stock st ON st.sku_id = k.id
                WHERE c.member_id = ?
                ORDER BY i.id DESC
                """, (rs, row) -> {
            BigDecimal sale = rs.getBigDecimal("sale_price");
            BigDecimal member = rs.getBigDecimal("member_price");
            BigDecimal price = member != null && sale != null && member.signum() > 0 && member.compareTo(sale) <= 0
                    ? member
                    : sale;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("skuId", rs.getLong("sku_id"));
            item.put("spuId", rs.getLong("spu_id"));
            item.put("name", rs.getString("product_name"));
            item.put("note", rs.getString("subtitle") == null ? "" : rs.getString("subtitle"));
            item.put("price", price);
            item.put("marketPrice", price != null && sale != null && price.compareTo(sale) < 0 ? sale : rs.getBigDecimal("market_price"));
            item.put("quantity", rs.getInt("quantity"));
            item.put("selected", rs.getInt("selected") == 1);
            item.put("stock", rs.getInt("stock"));
            item.put("onSale", "ON_SALE".equals(rs.getString("sales_status"))
                    && "ENABLED".equals(rs.getString("sku_status"))
                    && sale != null
                    && rs.getInt("child_count") == 0);
            return item;
        }, memberId);
        if (!items.isEmpty()) {
            List<Long> spuIds = items.stream().map(item -> ((Number) item.get("spuId")).longValue()).distinct().toList();
            Map<Long, String> covers = catalog.coversForSpus(spuIds);
            for (Map<String, Object> item : items) {
                long spuId = ((Number) item.get("spuId")).longValue();
                String cover = covers.get(spuId);
                item.put("imageUrl", cover == null ? "" : cover);
            }
        }
        shareOffers.applyAll(items, memberId);
        BigDecimal total = BigDecimal.ZERO;
        int count = 0;
        int pieceCount = 0;
        for (Map<String, Object> item : items) {
            int quantity = ((Number) item.get("quantity")).intValue();
            int stock = ((Number) item.get("stock")).intValue();
            pieceCount += quantity;
            if (Boolean.TRUE.equals(item.get("selected"))
                    && Boolean.TRUE.equals(item.get("onSale"))
                    && quantity <= stock
                    && item.get("price") != null) {
                total = total.add(((BigDecimal) item.get("price")).multiply(BigDecimal.valueOf(quantity)));
                count += quantity;
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("count", count);
        data.put("pieceCount", pieceCount);
        data.put("total", total);
        return data;
    }

    @Transactional
    public Map<String, Object> add(long memberId, long skuId, int quantity) {
        if (quantity < 1) {
            throw new ApiException(400, "数量至少为 1");
        }
        Map<String, Object> sku = catalog.pricedSku(skuId);
        int stock = ((Number) sku.get("stock")).intValue();
        if (quantity > stock) {
            throw new ApiException(400, sku.get("name") + " 库存不足");
        }
        long shopId = ((Number) sku.get("shopId")).longValue();
        Long cartId = cartId(memberId, shopId);
        List<Long> existing = jdbc.query(
                "SELECT id FROM shopping_cart_item WHERE cart_id = ? AND sku_id = ?",
                (rs, row) -> rs.getLong("id"),
                cartId,
                skuId
        );
        if (existing.isEmpty()) {
            jdbc.update(
                    "INSERT INTO shopping_cart_item (cart_id, sku_id, quantity, selected) VALUES (?, ?, ?, 1)",
                    cartId,
                    skuId,
                    quantity
            );
        } else {
            jdbc.update(
                    "UPDATE shopping_cart_item SET quantity = quantity + ? WHERE id = ?",
                    quantity,
                    existing.get(0)
            );
        }
        return cart(memberId);
    }

    @Transactional
    public Map<String, Object> update(long memberId, long itemId, Integer quantity, Boolean selected) {
        if (quantity == null && selected == null) {
            throw new ApiException(400, "参数无效");
        }
        if (quantity != null) {
            if (quantity < 1) {
                jdbc.update("""
                        DELETE i FROM shopping_cart_item i
                        JOIN shopping_cart c ON c.id = i.cart_id
                        WHERE i.id = ? AND c.member_id = ?
                        """, itemId, memberId);
                return cart(memberId);
            }
            int updated = jdbc.update("""
                    UPDATE shopping_cart_item i
                    JOIN shopping_cart c ON c.id = i.cart_id
                    SET i.quantity = ?
                    WHERE i.id = ? AND c.member_id = ?
                    """, quantity, itemId, memberId);
            if (updated == 0) {
                throw new ApiException(404, "购物车里没有这件商品");
            }
        }
        if (selected != null) {
            int updated = jdbc.update("""
                    UPDATE shopping_cart_item i
                    JOIN shopping_cart c ON c.id = i.cart_id
                    SET i.selected = ?
                    WHERE i.id = ? AND c.member_id = ?
                    """, selected ? 1 : 0, itemId, memberId);
            if (updated == 0) {
                throw new ApiException(404, "购物车里没有这件商品");
            }
        }
        return cart(memberId);
    }

    @Transactional
    public Map<String, Object> selectAll(long memberId, boolean selected) {
        jdbc.update("""
                UPDATE shopping_cart_item i
                JOIN shopping_cart c ON c.id = i.cart_id
                SET i.selected = ?
                WHERE c.member_id = ?
                """, selected ? 1 : 0, memberId);
        return cart(memberId);
    }

    private long cartId(long memberId, long shopId) {
        List<Long> found = jdbc.query(
                "SELECT id FROM shopping_cart WHERE member_id = ? AND shop_id = ?",
                (rs, row) -> rs.getLong("id"),
                memberId,
                shopId
        );
        if (!found.isEmpty()) {
            return found.get(0);
        }
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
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
}
