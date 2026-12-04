package com.emall.mini.address;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.emall.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MiniAddressService {

    private final JdbcTemplate jdbc;

    public MiniAddressService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> list(long memberId) {
        return jdbc.query("""
                SELECT id, receiver_name, receiver_mobile, province, city, district, detail_address, is_default
                FROM member_address
                WHERE member_id = ? AND status = 'ENABLED'
                ORDER BY is_default DESC, id DESC
                """, (rs, row) -> row(rs), memberId);
    }

    public Map<String, Object> one(long memberId, long id) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id, receiver_name, receiver_mobile, province, city, district, detail_address, is_default
                FROM member_address
                WHERE id = ? AND member_id = ? AND status = 'ENABLED'
                """, (rs, row) -> row(rs), id, memberId);
        if (rows.isEmpty()) {
            throw new ApiException(404, "地址不存在");
        }
        return rows.get(0);
    }

    @Transactional
    public Map<String, Object> create(long memberId, MiniAddressController.AddressBody body) {
        Fields fields = fields(body);
        boolean preferred = count(memberId) == 0 || fields.preferred();
        if (preferred) {
            clearDefault(memberId);
        }
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO member_address
                    (member_id, receiver_name, receiver_mobile, province, city, district, detail_address, is_default)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, new String[]{"id"});
            statement.setLong(1, memberId);
            statement.setString(2, fields.name());
            statement.setString(3, fields.mobile());
            statement.setString(4, fields.province());
            statement.setString(5, fields.city());
            statement.setString(6, fields.district());
            statement.setString(7, fields.detail());
            statement.setInt(8, preferred ? 1 : 0);
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new ApiException(500, "地址保存失败");
        }
        return one(memberId, key.longValue());
    }

    @Transactional
    public Map<String, Object> update(long memberId, long id, MiniAddressController.AddressBody body) {
        Map<String, Object> current = one(memberId, id);
        Fields fields = fields(body);
        boolean wasDefault = Boolean.TRUE.equals(current.get("isDefault"));
        boolean preferred = fields.preferred() || (wasDefault && count(memberId) == 1);
        if (preferred) {
            clearDefault(memberId);
        }
        jdbc.update("""
                UPDATE member_address
                SET receiver_name = ?, receiver_mobile = ?, province = ?, city = ?, district = ?,
                    detail_address = ?, is_default = ?
                WHERE id = ? AND member_id = ? AND status = 'ENABLED'
                """, fields.name(), fields.mobile(), fields.province(), fields.city(), fields.district(),
                fields.detail(), preferred ? 1 : 0, id, memberId);
        if (wasDefault && !preferred) {
            promote(memberId);
        }
        return one(memberId, id);
    }

    @Transactional
    public void makeDefault(long memberId, long id) {
        one(memberId, id);
        clearDefault(memberId);
        jdbc.update("""
                UPDATE member_address SET is_default = 1
                WHERE id = ? AND member_id = ? AND status = 'ENABLED'
                """, id, memberId);
    }

    @Transactional
    public void remove(long memberId, long id) {
        Map<String, Object> current = one(memberId, id);
        jdbc.update("""
                UPDATE member_address SET status = 'DISABLED', is_default = 0
                WHERE id = ? AND member_id = ? AND status = 'ENABLED'
                """, id, memberId);
        if (Boolean.TRUE.equals(current.get("isDefault"))) {
            promote(memberId);
        }
    }

    private void promote(long memberId) {
        List<Long> rows = jdbc.query("""
                SELECT id FROM member_address
                WHERE member_id = ? AND status = 'ENABLED'
                ORDER BY id DESC
                LIMIT 1
                """, (rs, row) -> rs.getLong("id"), memberId);
        if (!rows.isEmpty()) {
            jdbc.update("UPDATE member_address SET is_default = 1 WHERE id = ? AND member_id = ?", rows.get(0), memberId);
        }
    }

    private void clearDefault(long memberId) {
        jdbc.update("""
                UPDATE member_address SET is_default = 0
                WHERE member_id = ? AND status = 'ENABLED' AND is_default = 1
                """, memberId);
    }

    private int count(long memberId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM member_address WHERE member_id = ? AND status = 'ENABLED'",
                Integer.class,
                memberId
        );
        return count == null ? 0 : count;
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        String province = rs.getString("province");
        String city = rs.getString("city");
        String district = rs.getString("district");
        String detail = rs.getString("detail_address");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", rs.getLong("id"));
        item.put("receiverName", rs.getString("receiver_name"));
        item.put("receiverMobile", rs.getString("receiver_mobile"));
        item.put("province", province);
        item.put("city", city);
        item.put("district", district);
        item.put("detailAddress", detail);
        item.put("isDefault", rs.getInt("is_default") == 1);
        item.put("text", text(province, city, district, detail));
        return item;
    }

    private static String text(String province, String city, String district, String detail) {
        StringBuilder builder = new StringBuilder();
        append(builder, province);
        if (city != null && !city.equals(province)) {
            append(builder, city);
        }
        append(builder, district);
        append(builder, detail);
        return builder.toString();
    }

    private static void append(StringBuilder builder, String value) {
        if (value != null && !value.isBlank()) {
            builder.append(value.trim());
        }
    }

    private static Fields fields(MiniAddressController.AddressBody body) {
        if (body == null) {
            throw new ApiException(400, "请填写收货地址");
        }
        String mobile = required(body.receiverMobile(), "请填写手机号", 32);
        if (!mobile.matches("1\\d{10}")) {
            throw new ApiException(400, "请填写 11 位手机号");
        }
        return new Fields(
                required(body.receiverName(), "请填写收货人", 64),
                mobile,
                required(body.province(), "请填写省份", 50),
                required(body.city(), "请填写城市", 50),
                required(body.district(), "请填写区县", 50),
                required(body.detailAddress(), "请填写详细地址", 255),
                Boolean.TRUE.equals(body.isDefault())
        );
    }

    private static String required(String value, String message, int max) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            throw new ApiException(400, message);
        }
        if (text.length() > max) {
            throw new ApiException(400, "内容过长");
        }
        return text;
    }

    private record Fields(
            String name,
            String mobile,
            String province,
            String city,
            String district,
            String detail,
            boolean preferred
    ) {
    }
}
