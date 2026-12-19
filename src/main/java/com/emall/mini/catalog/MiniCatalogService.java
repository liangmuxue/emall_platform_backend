package com.emall.mini.catalog;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.emall.api.ApiException;
import com.emall.mini.auth.MemberContext;
import com.emall.trade.ShareOfferService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

@Service
public class MiniCatalogService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SERVICE_ITEM = Pattern.compile("(?is)<li[^>]*>(.*?)</li>");

    private final JdbcTemplate jdbc;
    private final ShareOfferService shareOffers;

    public MiniCatalogService(JdbcTemplate jdbc, ShareOfferService shareOffers) {
        this.jdbc = jdbc;
        this.shareOffers = shareOffers;
    }

    public List<Map<String, Object>> categories() {
        return jdbc.query("""
                SELECT id, category_name
                FROM product_category
                WHERE parent_id IS NULL AND status = 'ENABLED'
                ORDER BY sort_no, id
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("name", rs.getString("category_name"));
            return item;
        });
    }

    public List<Map<String, Object>> products(String tab) {
        List<Map<String, Object>> all = loadOnSale();
        shareOffers.applyAll(all, MemberContext.optional());
        if (tab == null || tab.isBlank() || "all".equals(tab)) {
            return all;
        }
        return all.stream().filter(item -> matches(item, tab)).toList();
    }

    public List<Map<String, Object>> featured() {
        List<Map<String, Object>> list = loadOnSale().stream()
                .filter(item -> truth(item, "isNew") || truth(item, "isHot"))
                .toList();
        shareOffers.applyAll(list, MemberContext.optional());
        return list;
    }

    public List<Map<String, Object>> recommended() {
        List<Map<String, Object>> list = loadOnSale().stream().filter(item -> truth(item, "isHomeRecommend")).toList();
        shareOffers.applyAll(list, MemberContext.optional());
        return list;
    }

    public List<Map<String, Object>> hot() {
        List<Long> ranked = jdbc.query("""
                SELECT i.spu_id
                FROM sales_order_item i
                JOIN sales_order o ON o.id = i.order_id
                WHERE o.order_status = 'COMPLETED'
                  AND o.completed_at >= DATE_SUB(NOW(), INTERVAL 7 DAY)
                GROUP BY i.spu_id
                ORDER BY SUM(i.quantity - i.refund_qty) DESC
                LIMIT 3
                """, (rs, row) -> rs.getLong("spu_id"));
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> item : loadOnSale()) {
            byId.put(((Number) item.get("id")).longValue(), item);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Long id : ranked) {
            if (byId.containsKey(id)) {
                result.add(byId.get(id));
            }
        }
        if (result.isEmpty()) {
            result = loadOnSale().stream().filter(item -> truth(item, "isHot")).limit(3).toList();
        }
        shareOffers.applyAll(result, MemberContext.optional());
        return result;
    }

    public Map<String, Object> product(long id) {
        return product(id, null);
    }

    public Map<String, Object> product(long id, Long inviterId) {
        List<Map<String, Object>> found = jdbc.query("""
                SELECT s.id, s.product_name, s.subtitle, s.detail_html, s.service_json, s.points_zone,
                       s.is_new, s.is_hot, s.sold_count + s.fake_sold_count sold_count,
                       c.category_name, shop.shop_name, shop.address, shop.cutoff_time
                FROM product_spu s
                JOIN product_category c ON c.id = s.category_id
                JOIN shop ON shop.id = s.shop_id
                WHERE s.id = ? AND s.sales_status = 'ON_SALE'
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("name", rs.getString("product_name"));
            item.put("note", blank(rs.getString("subtitle")));
            item.put("detail", detailHtml(rs.getString("detail_html")));
            item.put("services", services(rs.getString("service_json")));
            item.put("pointsZone", blank(rs.getString("points_zone")));
            item.put("isNew", rs.getInt("is_new") == 1);
            item.put("isHot", rs.getInt("is_hot") == 1);
            item.put("soldCount", rs.getInt("sold_count"));
            item.put("categoryName", rs.getString("category_name"));
            item.put("shopName", rs.getString("shop_name"));
            item.put("shopAddress", blank(rs.getString("address")));
            String cutoff = rs.getString("cutoff_time");
            item.put("cutoff", cutoff == null || cutoff.length() < 5 ? "" : cutoff.substring(0, 5));
            return item;
        }, id);
        if (found.isEmpty()) {
            throw new ApiException(404, "商品不存在");
        }
        Map<String, Object> item = found.get(0);
        List<Map<String, Object>> skus = skus(id);
        if (skus.isEmpty()) {
            throw new ApiException(404, "商品不存在");
        }
        Long memberId = MemberContext.optional();
        boolean offered = false;
        for (Map<String, Object> sku : skus) {
            sku.put("spuId", id);
            shareOffers.apply(sku, memberId, inviterId);
            if (Boolean.TRUE.equals(sku.get("shareOffer"))) {
                offered = true;
            }
        }
        item.put("skus", skus);
        item.put("price", skus.get(0).get("price"));
        item.put("marketPrice", skus.get(0).get("marketPrice"));
        item.put("shareOffer", offered);
        item.put("skuId", skus.get(0).get("id"));
        item.put("reviews", reviews(id));
        List<String> imageUrls = productImageUrls(id);
        item.put("imageUrls", imageUrls);
        item.put("imageUrl", imageUrls.isEmpty() ? "" : imageUrls.get(0));
        return item;
    }

    public Map<Long, String> coversForSpus(List<Long> spuIds) {
        Map<Long, String> covers = new LinkedHashMap<>();
        if (spuIds == null || spuIds.isEmpty()) {
            return covers;
        }
        StringBuilder assetSql = new StringBuilder("""
                SELECT biz_id, file_url FROM file_asset
                WHERE biz_type = 'PRODUCT' AND biz_id IN (
                """);
        assetSql.append("?,".repeat(spuIds.size()));
        assetSql.setLength(assetSql.length() - 1);
        assetSql.append(") ORDER BY biz_id, sort_no, id");
        jdbc.query(assetSql.toString(), rs -> {
            covers.putIfAbsent(rs.getLong("biz_id"), rs.getString("file_url"));
        }, spuIds.toArray());
        return covers;
    }

    public Map<String, Object> pricedSku(long skuId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT k.id, k.spu_id, k.sku_name, k.unit_name, k.sale_price, k.market_price, k.member_price,
                       s.product_name, s.subtitle, s.points_zone, s.shop_id, s.category_id, s.sales_status,
                       IFNULL(st.available_qty, 0) stock,
                       (SELECT COUNT(*) FROM product_sku child WHERE child.parent_sku_id = k.id) child_count
                FROM product_sku k
                JOIN product_spu s ON s.id = k.spu_id
                LEFT JOIN inventory_stock st ON st.sku_id = k.id
                WHERE k.id = ? AND k.status = 'ENABLED'
                """, (rs, row) -> {
            if (!"ON_SALE".equals(rs.getString("sales_status")) || rs.getInt("child_count") > 0 || rs.getBigDecimal("sale_price") == null) {
                return null;
            }
            Map<String, Object> item = card(
                    rs.getLong("spu_id"),
                    rs.getString("product_name"),
                    rs.getString("subtitle"),
                    "",
                    "",
                    rs.getString("points_zone"),
                    false,
                    false,
                    false,
                    0,
                    rs.getLong("id"),
                    rs.getBigDecimal("sale_price"),
                    rs.getBigDecimal("market_price"),
                    rs.getBigDecimal("member_price")
            );
            item.put("skuName", rs.getString("sku_name"));
            item.put("unitName", blank(rs.getString("unit_name")).isEmpty() ? "件" : rs.getString("unit_name"));
            item.put("shopId", rs.getLong("shop_id"));
            item.put("categoryId", rs.getLong("category_id"));
            item.put("stock", rs.getInt("stock"));
            return item;
        }, skuId);
        if (rows.isEmpty() || rows.get(0) == null) {
            throw new ApiException(400, "规格不能购买");
        }
        Map<String, Object> sku = rows.get(0);
        shareOffers.apply(sku, MemberContext.optional(), null);
        return sku;
    }

    private List<Map<String, Object>> loadOnSale() {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT s.id, s.product_name, s.subtitle, s.points_zone, s.is_new, s.is_hot, s.is_home_recommend,
                       s.sold_count + s.fake_sold_count sold_count, s.category_id, c.category_name,
                       c.parent_id, parent.category_name parent_name,
                       k.id sku_id, k.sale_price, k.market_price, k.member_price
                FROM product_spu s
                JOIN product_category c ON c.id = s.category_id
                LEFT JOIN product_category parent ON parent.id = c.parent_id
                JOIN product_sku k ON k.spu_id = s.id AND k.status = 'ENABLED' AND k.sale_price IS NOT NULL
                WHERE s.sales_status = 'ON_SALE'
                  AND EXISTS (
                      SELECT 1 FROM file_asset a
                      WHERE a.biz_type = 'PRODUCT' AND a.biz_id = s.id
                  )
                  AND NOT EXISTS (SELECT 1 FROM product_sku child WHERE child.parent_sku_id = k.id)
                ORDER BY s.id, k.sale_price, k.id
                """, (rs, row) -> {
            Map<String, Object> item = card(
                    rs.getLong("id"),
                    rs.getString("product_name"),
                    rs.getString("subtitle"),
                    rs.getString("category_name"),
                    rs.getString("parent_name"),
                    rs.getString("points_zone"),
                    rs.getInt("is_new") == 1,
                    rs.getInt("is_hot") == 1,
                    rs.getInt("is_home_recommend") == 1,
                    rs.getInt("sold_count"),
                    rs.getLong("sku_id"),
                    rs.getBigDecimal("sale_price"),
                    rs.getBigDecimal("market_price"),
                    rs.getBigDecimal("member_price")
            );
            item.put("categoryId", rs.getLong("category_id"));
            item.put("parentId", rs.getObject("parent_id") == null ? null : rs.getLong("parent_id"));
            return item;
        });
        Map<Long, Map<String, Object>> first = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            first.putIfAbsent(((Number) row.get("id")).longValue(), row);
        }
        List<Map<String, Object>> list = new ArrayList<>(first.values());
        attachCovers(list);
        return list;
    }

    private List<String> productImageUrls(long spuId) {
        return jdbc.query("""
                SELECT file_url FROM file_asset
                WHERE biz_type = 'PRODUCT' AND biz_id = ?
                ORDER BY sort_no, id
                LIMIT 5
                """, (rs, row) -> rs.getString("file_url"), spuId);
    }

    private void attachCovers(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return;
        }
        List<Long> ids = rows.stream().map(row -> (Long) row.get("id")).toList();
        Map<Long, String> covers = coversForSpus(ids);
        for (Map<String, Object> row : rows) {
            String cover = covers.get((Long) row.get("id"));
            row.put("imageUrl", cover == null ? "" : cover);
        }
    }

    private List<Map<String, Object>> skus(long spuId) {
        return jdbc.query("""
                SELECT k.id, k.sku_name, k.unit_name, k.main_image_url, k.parent_sku_id, p.sku_name parent_name,
                       k.sale_price, k.market_price, k.member_price, IFNULL(st.available_qty, 0) stock
                FROM product_sku k
                LEFT JOIN product_sku p ON p.id = k.parent_sku_id
                LEFT JOIN inventory_stock st ON st.sku_id = k.id
                WHERE k.spu_id = ? AND k.status = 'ENABLED' AND k.sale_price IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM product_sku child WHERE child.parent_sku_id = k.id)
                ORDER BY k.sort_no, k.id
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            BigDecimal sale = money(rs.getBigDecimal("sale_price"));
            BigDecimal member = rs.getBigDecimal("member_price");
            BigDecimal price = member != null && member.signum() > 0 && member.compareTo(sale) <= 0 ? money(member) : sale;
            item.put("id", rs.getLong("id"));
            item.put("name", rs.getString("sku_name"));
            item.put("unitName", blank(rs.getString("unit_name")));
            item.put("imageUrl", blank(rs.getString("main_image_url")));
            item.put("parentId", rs.getObject("parent_sku_id") == null ? null : rs.getLong("parent_sku_id"));
            item.put("parentName", blank(rs.getString("parent_name")));
            item.put("price", price);
            item.put("marketPrice", price.compareTo(sale) < 0 ? sale : money(rs.getBigDecimal("market_price")));
            item.put("stock", rs.getInt("stock"));
            return item;
        }, spuId);
    }

    private List<Map<String, Object>> reviews(long spuId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT r.id, r.review_content, r.product_score, r.delivery_score, r.speed_score, r.anonymous, r.created_at,
                       (SELECT p.content FROM review_reply p WHERE p.review_id = r.id AND p.author_type = 'MERCHANT' AND p.status = 'VISIBLE' ORDER BY p.id DESC LIMIT 1) reply_text,
                       m.nickname, m.avatar_url,
                       (SELECT i.spec_snapshot_json FROM sales_order_item i
                         WHERE i.order_id = r.order_id AND i.spu_id = ? ORDER BY i.id LIMIT 1) AS spec_json,
                       (SELECT CASE
                                 WHEN p.sku_name IS NULL OR p.sku_name = '' OR p.sku_name = k.sku_name THEN k.sku_name
                                 ELSE CONCAT(p.sku_name, ' ', k.sku_name)
                               END
                          FROM sales_order_item i
                          JOIN product_sku k ON k.id = i.sku_id
                          LEFT JOIN product_sku p ON p.id = k.parent_sku_id
                         WHERE i.order_id = r.order_id AND i.spu_id = ? ORDER BY i.id LIMIT 1) AS sku_label
                FROM product_review r
                JOIN member_account m ON m.id = r.member_id
                WHERE r.status = 'VISIBLE'
                  AND EXISTS (SELECT 1 FROM sales_order_item i WHERE i.order_id = r.order_id AND i.spu_id = ?)
                ORDER BY r.id DESC
                LIMIT 20
                """, (rs, row) -> {
            Map<String, Object> review = new LinkedHashMap<>();
            boolean anonymous = rs.getInt("anonymous") == 1;
            review.put("id", rs.getLong("id"));
            review.put("user", anonymous ? "匿名用户" : blank(rs.getString("nickname")));
            review.put("avatar", anonymous ? "" : blank(rs.getString("avatar_url")));
            String bought = specLabel(rs.getString("spec_json"));
            if (bought.isBlank()) {
                bought = blank(rs.getString("sku_label"));
            }
            review.put("bought", bought);
            review.put("text", blank(rs.getString("review_content")));
            review.put("reply", blank(rs.getString("reply_text")));
            review.put("talks", new ArrayList<Map<String, Object>>());
            review.put("productScore", scoreValue(rs, "product_score"));
            review.put("deliveryScore", scoreValue(rs, "delivery_score"));
            review.put("speedScore", scoreValue(rs, "speed_score"));
            review.put("images", new ArrayList<String>());
            review.put("date", String.valueOf(rs.getTimestamp("created_at")).substring(0, 10));
            return review;
        }, spuId, spuId, spuId);
        if (rows.isEmpty()) {
            return rows;
        }
        StringBuilder marks = new StringBuilder();
        List<Object> ids = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (!marks.isEmpty()) {
                marks.append(',');
            }
            marks.append('?');
            ids.add(row.get("id"));
        }
        Map<Long, List<String>> images = new LinkedHashMap<>();
        jdbc.query(
                "SELECT biz_id, file_url FROM file_asset WHERE biz_type = 'REVIEW' AND biz_id IN (" + marks + ") ORDER BY sort_no, id",
                rs -> {
                    images.computeIfAbsent(rs.getLong("biz_id"), key -> new ArrayList<>()).add(blank(rs.getString("file_url")));
                },
                ids.toArray()
        );
        for (Map<String, Object> row : rows) {
            List<String> found = images.get(row.get("id"));
            if (found != null) {
                row.put("images", found);
            }
        }
        attachTalks(rows, ids);
        return rows;
    }

    private void attachTalks(List<Map<String, Object>> rows, List<Object> ids) {
        if (ids.isEmpty()) {
            return;
        }
        String marks = String.join(",", ids.stream().map(id -> "?").toList());
        Map<Long, List<Map<String, Object>>> talks = new LinkedHashMap<>();
        jdbc.query("""
                SELECT p.id, p.review_id, p.author_type, p.member_id, p.content, p.created_at,
                       r.member_id buyer_id, r.anonymous, m.nickname, s.shop_name
                FROM review_reply p
                JOIN product_review r ON r.id = p.review_id
                JOIN sales_order o ON o.id = r.order_id
                JOIN shop s ON s.id = o.shop_id
                LEFT JOIN member_account m ON m.id = p.member_id
                WHERE p.status = 'VISIBLE' AND p.review_id IN (""" + marks + """
                )
                ORDER BY p.id
                """, rs -> {
            long reviewId = rs.getLong("review_id");
            String authorType = rs.getString("author_type");
            long memberId = rs.getLong("member_id");
            boolean memberNull = rs.wasNull();
            long buyerId = rs.getLong("buyer_id");
            boolean anonymous = rs.getInt("anonymous") == 1;
            String role;
            String roleKey;
            String name;
            if ("MERCHANT".equals(authorType)) {
                role = "商家";
                roleKey = "merchant";
                name = blank(rs.getString("shop_name"));
                if (name.isBlank()) {
                    name = "商家";
                }
            } else if (!memberNull && memberId == buyerId) {
                role = "购买用户";
                roleKey = "buyer";
                name = anonymous ? "匿名用户" : blank(rs.getString("nickname"));
            } else {
                role = "其他用户";
                roleKey = "other";
                name = blank(rs.getString("nickname"));
            }
            Map<String, Object> talk = new LinkedHashMap<>();
            talk.put("id", rs.getLong("id"));
            talk.put("role", role);
            talk.put("roleKey", roleKey);
            talk.put("name", name.isBlank() ? "会员" : name);
            talk.put("content", blank(rs.getString("content")));
            String created = String.valueOf(rs.getTimestamp("created_at"));
            talk.put("time", created.length() >= 16 ? created.substring(5, 16) : created);
            talks.computeIfAbsent(reviewId, key -> new ArrayList<>()).add(talk);
        }, ids.toArray());
        for (Map<String, Object> row : rows) {
            List<Map<String, Object>> found = talks.get(((Number) row.get("id")).longValue());
            if (found != null) {
                row.put("talks", found);
            }
        }
    }

    public Map<String, Object> reply(long memberId, long reviewId, String content) {
        String text = content == null ? "" : content.trim();
        if (text.isEmpty()) {
            throw new ApiException(400, "请填写回复");
        }
        if (text.length() > 500) {
            throw new ApiException(400, "回复最多 500 字");
        }
        List<long[]> found = jdbc.query("""
                SELECT r.member_id, r.anonymous
                FROM product_review r
                WHERE r.id = ? AND r.status = 'VISIBLE'
                """, (rs, row) -> new long[]{rs.getLong("member_id"), rs.getInt("anonymous")}, reviewId);
        if (found.isEmpty()) {
            throw new ApiException(400, "这条评价暂时不能回复");
        }
        long buyerId = found.get(0)[0];
        boolean anonymous = found.get(0)[1] == 1;
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO review_reply (review_id, parent_id, author_type, member_id, content, status)
                    VALUES (?, NULL, 'MEMBER', ?, ?, 'PENDING')
                    """, new String[]{"id"});
            statement.setLong(1, reviewId);
            statement.setLong(2, memberId);
            statement.setString(3, text);
            return statement;
        }, keys);
        Number replyId = keys.getKey();
        if (replyId == null) {
            throw new ApiException(500, "回复没有保存成功");
        }
        String nickname = jdbc.queryForObject(
                "SELECT nickname FROM member_account WHERE id = ?",
                String.class,
                memberId
        );
        java.sql.Timestamp created = jdbc.queryForObject(
                "SELECT created_at FROM review_reply WHERE id = ?",
                java.sql.Timestamp.class,
                replyId.longValue()
        );
        boolean buyer = memberId == buyerId;
        String name = buyer && anonymous ? "匿名用户" : blank(nickname);
        Map<String, Object> talk = new LinkedHashMap<>();
        talk.put("id", replyId.longValue());
        talk.put("role", buyer ? "购买用户" : "其他用户");
        talk.put("roleKey", buyer ? "buyer" : "other");
        talk.put("name", name.isBlank() ? "会员" : name);
        talk.put("content", text);
        String time = created == null ? "" : created.toString();
        talk.put("time", time.length() >= 16 ? time.substring(5, 16) : time);
        return talk;
    }

    private static String specLabel(String json) {
        if (json == null || json.isBlank()) {
            return "";
        }
        String key = "\"name\"";
        int name = json.indexOf(key);
        if (name < 0) {
            return "";
        }
        int colon = json.indexOf(':', name + key.length());
        int quote = colon < 0 ? -1 : json.indexOf('"', colon + 1);
        if (quote < 0) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (int i = quote + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                out.append(json.charAt(++i));
                continue;
            }
            if (c == '"') {
                break;
            }
            out.append(c);
        }
        return out.toString().trim();
    }

    private static Integer scoreValue(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static Map<String, Object> card(
            long id,
            String name,
            String note,
            String categoryName,
            String parentName,
            String pointsZone,
            boolean isNew,
            boolean isHot,
            boolean home,
            int sold,
            long skuId,
            BigDecimal salePrice,
            BigDecimal marketPrice,
            BigDecimal memberPrice
    ) {
        BigDecimal sale = money(salePrice);
        BigDecimal price = memberPrice != null && memberPrice.signum() > 0 && memberPrice.compareTo(sale) <= 0
                ? money(memberPrice)
                : sale;
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("skuId", skuId);
        item.put("name", name);
        item.put("note", blank(note));
        item.put("categoryName", blank(categoryName));
        item.put("parentName", blank(parentName));
        item.put("pointsZone", blank(pointsZone));
        item.put("isNew", isNew);
        item.put("isHot", isHot);
        item.put("isHomeRecommend", home);
        item.put("soldCount", sold);
        item.put("price", price);
        item.put("marketPrice", price.compareTo(sale) < 0 ? sale : money(marketPrice));
        item.put("tag", isHot ? "爆品" : isNew ? "新品" : "");
        return item;
    }

    private static boolean matches(Map<String, Object> item, String tab) {
        if (tab.chars().allMatch(Character::isDigit)) {
            long id = Long.parseLong(tab);
            return sameId(item.get("categoryId"), id) || sameId(item.get("parentId"), id);
        }
        String category = item.get("categoryName") + " " + item.get("parentName");
        return switch (tab) {
            case "supplement" -> category.contains("保健");
            case "senior" -> category.contains("中老年");
            case "farm" -> category.contains("农渔");
            case "new" -> truth(item, "isNew");
            case "flash" -> truth(item, "isHot");
            default -> category.contains(tab);
        };
    }

    private static boolean sameId(Object value, long id) {
        return value instanceof Number number && number.longValue() == id;
    }

    private static List<String> services(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of("正品保证", "精挑细选", "售后无忧");
        }
        try {
            JsonNode node = JSON.readTree(raw);
            if (node.isArray()) {
                List<String> items = new ArrayList<>();
                for (JsonNode item : node) {
                    addService(items, item.asText(""));
                }
                return items.isEmpty() ? List.of("正品保证", "精挑细选", "售后无忧") : items;
            }
            if (node.isObject()) {
                return serviceLines(node.path("html").asText(""));
            }
        } catch (Exception ignored) {
            return List.of("正品保证", "精挑细选", "售后无忧");
        }
        return List.of();
    }

    private static List<String> serviceLines(String html) {
        List<String> items = new ArrayList<>();
        if (html == null || html.isBlank()) {
            return items;
        }
        Matcher matcher = SERVICE_ITEM.matcher(html);
        while (matcher.find()) {
            addService(items, matcher.group(1));
        }
        if (items.isEmpty()) {
            addService(items, html);
        }
        return items;
    }

    private static void addService(List<String> items, String html) {
        String text = html.replaceAll("<[^>]+>", " ").replace("&nbsp;", " ").replaceAll("\\s+", " ").trim();
        if (text.isEmpty() || text.contains("specImages") || text.contains("{html")) {
            return;
        }
        items.add(text);
    }

    private static String detailHtml(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        return html
                .replaceAll("(?is)<script[^>]*>.*?</script>", "")
                .replaceAll("(?is)<style[^>]*>.*?</style>", "")
                .replaceAll("(?is)<iframe[^>]*>.*?</iframe>", "")
                .replaceAll("(?i)\\s+on\\w+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)", "")
                .trim();
    }

    private static BigDecimal money(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String blank(String value) {
        return value == null ? "" : value;
    }

    private static boolean truth(Map<String, Object> item, String key) {
        return Boolean.TRUE.equals(item.get(key));
    }
}
