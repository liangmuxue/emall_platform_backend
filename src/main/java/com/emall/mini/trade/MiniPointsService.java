package com.emall.mini.trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import com.emall.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MiniPointsService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("M/d HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy/M/d");
    private static final List<Gift> GIFTS = List.of(
            new Gift("spoon", "家用控盐勺", "🥄", 300, 690, "定量小勺，方便日常烹饪"),
            new Gift("bag", "便携环保购物袋", "🛍️", 80, 0, "折叠收纳，方便随身携带"),
            new Gift("organizer", "一周便携收纳盒", "🧰", 800, 990, "七格分装，便于整理随身小物"),
            new Gift("lecture-pass", "健康讲座报名凭证", "🎟", 120, 0, "活动权益，凭换购记录报名参加")
    );
    private static final List<Activity> ACTIVITIES = List.of(
            new Activity("health-survey", "健康需求调研", "提交一项健康课堂主题偏好。", 20, List.of("三高管理", "营养饮食", "睡眠养护")),
            new Activity("classroom-feedback", "健康课堂体验活动", "提交一项课堂体验反馈。", 50, List.of("短视频", "图文讲解", "直播答疑"))
    );
    private static final List<Level> LEVELS = List.of(
            new Level("普通会员", BigDecimal.ZERO, "1", "完成注册即享 · 基础积分、抵现和兑换权益"),
            new Level("银卡会员", new BigDecimal("500"), "1.2", "近 12 个月累计消费满 ¥500 · 生日当月消费积分双倍"),
            new Level("金卡会员", new BigDecimal("2000"), "1.5", "近 12 个月累计消费满 ¥2000 · 免配送费、专属客服、活动优先报名")
    );

    private final JdbcTemplate jdbc;

    public MiniPointsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void grantCompleted(long memberId, long orderId, String orderNo, BigDecimal paid) {
        Integer exists = jdbc.queryForObject("""
                SELECT COUNT(*) FROM point_ledger
                WHERE member_id = ? AND change_type = 'ORDER_GAIN' AND related_no = ?
                """, Integer.class, memberId, orderNo);
        if (exists != null && exists > 0) {
            refreshLevel(memberId);
            return;
        }
        BigDecimal goods = jdbc.queryForObject(
                "SELECT goods_amount FROM sales_order WHERE id = ?",
                BigDecimal.class,
                orderId
        );
        BigDecimal zone = jdbc.queryForObject(
                "SELECT COALESCE(SUM(item_amount), 0) FROM sales_order_item WHERE order_id = ? AND in_points_zone = 1",
                BigDecimal.class,
                orderId
        );
        List<MemberRate> members = jdbc.query(
                "SELECT member_level, birthday FROM member_account WHERE id = ?",
                (rs, row) -> new MemberRate(rs.getString("member_level"), rs.getDate("birthday")),
                memberId
        );
        MemberRate member = members.isEmpty() ? new MemberRate("普通会员", null) : members.get(0);
        BigDecimal amount = paid == null ? BigDecimal.ZERO : paid;
        int consumption = Math.min(500, amount.multiply(rateOf(member)).setScale(0, RoundingMode.DOWN).intValue());
        BigDecimal zonePaid = goods == null || goods.signum() == 0 || zone == null
                ? BigDecimal.ZERO
                : amount.multiply(zone).divide(goods, 2, RoundingMode.DOWN);
        int category = Math.min(1000, zonePaid.setScale(0, RoundingMode.DOWN).intValue() * 2);
        int after = lastPoints(memberId);
        if (consumption > 0) {
            after += consumption;
            writeGain(memberId, consumption, after, "CONSUMPTION", orderNo, "订单完成获得消费积分");
        }
        if (category > 0) {
            after += category;
            writeGain(memberId, category, after, "CATEGORY", orderNo, "订单完成获得品类加码");
        }
        refreshLevel(memberId);
    }

    public Map<String, Object> overview(long memberId) {
        int balance = lastPoints(memberId);
        List<Map<String, Object>> pending = pending(memberId);
        int pendingTotal = pending.stream().mapToInt(item -> (Integer) item.get("change")).sum();
        List<Map<String, Object>> recent = new ArrayList<>();
        recent.addAll(pending.stream().limit(5).toList());
        recent.addAll(entries(memberId, "all").stream().limit(5).toList());
        recent.sort((left, right) -> String.valueOf(right.get("sort")).compareTo(String.valueOf(left.get("sort"))));
        if (recent.size() > 5) {
            recent = recent.subList(0, 5);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("balance", balance);
        data.put("pending", pendingTotal);
        data.put("expiryText", expiryText(memberId, balance));
        data.put("debtText", balance < 0 ? "退款后还有 " + (-balance) + " 积分待冲抵，将从后续到账积分中扣除。" : "");
        data.put("recent", recent);
        data.put("gifts", gifts(balance));
        return data;
    }

    public Map<String, Object> ledger(long memberId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("categories", categories(memberId));
        data.put("pending", pending(memberId));
        data.put("entries", entries(memberId, "all"));
        return data;
    }

    public Map<String, Object> membership(long memberId) {
        List<MemberRate> members = member(memberId);
        MemberRate current = members.isEmpty() ? new MemberRate("普通会员", null) : members.get(0);
        BigDecimal spend = yearSpend(memberId);
        int index = 0;
        for (int i = 0; i < LEVELS.size(); i++) {
            if (spend.compareTo(LEVELS.get(i).threshold()) >= 0) {
                index = i;
            }
        }
        Level next = index + 1 < LEVELS.size() ? LEVELS.get(index + 1) : null;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("level", current.level() == null || current.level().isBlank() ? LEVELS.get(index).name() : current.level());
        data.put("spendText", "¥" + spend.setScale(2, RoundingMode.DOWN).toPlainString());
        data.put("notice", next == null
                ? "已达到当前最高会员等级。"
                : "再消费 ¥" + next.threshold().subtract(spend).max(BigDecimal.ZERO).setScale(2, RoundingMode.DOWN).toPlainString() + " 可达到" + next.name() + "门槛。");
        data.put("rateText", rateOf(current).stripTrailingZeros().toPlainString());
        data.put("birthdayMonth", current.birthday() == null ? 0 : current.birthday().toLocalDate().getMonthValue());
        data.put("levels", LEVELS.stream().map(level -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", level.name());
            item.put("detail", level.detail());
            item.put("rate", level.rate());
            return item;
        }).toList());
        return data;
    }

    public Map<String, Object> tasks(long memberId) {
        String today = LocalDate.now(SHANGHAI).toString();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("signedIn", claimed(memberId, "SIGN_IN", today));
        data.put("videoWatched", claimed(memberId, "VIDEO", today));
        data.put("reviewCount", reviewable(memberId));
        data.put("activities", ACTIVITIES.stream().map(activity -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", activity.id());
            item.put("title", activity.title());
            item.put("detail", activity.detail() + " 奖励 " + activity.points() + " 积分。");
            item.put("points", activity.points());
            item.put("answers", activity.answers());
            item.put("joined", claimed(memberId, "ACTIVITY", activity.id()));
            return item;
        }).toList());
        return data;
    }

    public Map<String, Object> exchanges(long memberId) {
        int balance = lastPoints(memberId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("balance", balance);
        data.put("gifts", gifts(balance));
        data.put("records", exchangeRecords(memberId));
        return data;
    }

    @Transactional
    public Map<String, Object> signIn(long memberId) {
        lock(memberId);
        String today = LocalDate.now(SHANGHAI).toString();
        if (claimed(memberId, "SIGN_IN", today)) {
            throw new ApiException(400, "今天已签到");
        }
        grant(memberId, 10, "SIGN_IN", "BEHAVIOR", today, "每日签到");
        return tasks(memberId);
    }

    @Transactional
    public Map<String, Object> watch(long memberId) {
        lock(memberId);
        String today = LocalDate.now(SHANGHAI).toString();
        if (claimed(memberId, "VIDEO", today)) {
            throw new ApiException(400, "今日观看积分已领取");
        }
        grant(memberId, 10, "VIDEO", "BEHAVIOR", today, "观看健康科普视频");
        return tasks(memberId);
    }

    @Transactional
    public Map<String, Object> join(long memberId, String id, String answer) {
        Activity activity = ACTIVITIES.stream().filter(item -> item.id().equals(id)).findFirst()
                .orElseThrow(() -> new ApiException(400, "活动不存在"));
        if (answer == null || !activity.answers().contains(answer)) {
            throw new ApiException(400, "请选择一项后再提交");
        }
        lock(memberId);
        if (claimed(memberId, "ACTIVITY", activity.id())) {
            throw new ApiException(400, "这项活动已经参加过");
        }
        grant(memberId, activity.points(), "ACTIVITY", "BEHAVIOR", activity.id(), activity.title());
        return tasks(memberId);
    }

    public List<Map<String, Object>> myReviews(long memberId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT r.id, r.order_id, r.review_content, r.status, r.created_at,
                       (SELECT p.content FROM review_reply p WHERE p.review_id = r.id AND p.author_type = 'MERCHANT' AND p.status = 'VISIBLE' ORDER BY p.id DESC LIMIT 1) reply_text,
                       (SELECT product_name_snapshot FROM sales_order_item WHERE order_id = r.order_id ORDER BY id LIMIT 1) product_name,
                       (SELECT image_url_snapshot FROM sales_order_item WHERE order_id = r.order_id ORDER BY id LIMIT 1) image_url
                FROM product_review r
                WHERE r.member_id = ?
                ORDER BY r.id DESC
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rs.getLong("id"));
            item.put("orderId", rs.getLong("order_id"));
            item.put("productName", rs.getString("product_name"));
            item.put("imageUrl", rs.getString("image_url") == null ? "" : rs.getString("image_url"));
            item.put("content", rs.getString("review_content") == null ? "" : rs.getString("review_content"));
            item.put("reply", rs.getString("reply_text") == null ? "" : rs.getString("reply_text"));
            item.put("status", rs.getString("status"));
            item.put("statusName", reviewStatusName(rs.getString("status")));
            item.put("images", new ArrayList<String>());
            item.put("createdAt", String.valueOf(rs.getTimestamp("created_at")).substring(0, 16));
            return item;
        }, memberId);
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
                    String url = rs.getString("file_url");
                    if (url != null && !url.isBlank()) {
                        images.computeIfAbsent(rs.getLong("biz_id"), key -> new ArrayList<>()).add(url);
                    }
                },
                ids.toArray()
        );
        for (Map<String, Object> row : rows) {
            List<String> found = images.get(row.get("id"));
            if (found != null) {
                row.put("images", found);
            }
        }
        return rows;
    }

    private static String reviewStatusName(String status) {
        if ("PENDING".equals(status)) {
            return "审核中";
        }
        if ("REJECTED".equals(status)) {
            return "未通过";
        }
        if ("HIDDEN".equals(status)) {
            return "已屏蔽";
        }
        return "已通过";
    }

    public Map<String, Object> reviewTarget(long memberId, long orderId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT i.product_name_snapshot, i.image_url_snapshot
                FROM sales_order o
                JOIN sales_order_item i ON i.order_id = o.id
                WHERE o.id = ? AND o.member_id = ? AND o.order_status = 'COMPLETED'
                ORDER BY i.id
                LIMIT 1
                """, (rs, row) -> {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("productName", rs.getString("product_name_snapshot"));
            item.put("imageUrl", rs.getString("image_url_snapshot") == null ? "" : rs.getString("image_url_snapshot"));
            return item;
        }, orderId, memberId);
        if (rows.isEmpty()) {
            throw new ApiException(400, "该订单暂不可评价");
        }
        return rows.get(0);
    }

    @Transactional
    public void review(
            long memberId,
            long orderId,
            String text,
            int productScore,
            int deliveryScore,
            int speedScore,
            List<String> images,
            boolean anonymous
    ) {
        if (text == null || text.isBlank()) {
            throw new ApiException(400, "请填写评论");
        }
        String content = text.trim();
        if (content.length() > 500) {
            throw new ApiException(400, "评论不能超过 500 字");
        }
        int product = score(productScore, "请给商品评价打星");
        int delivery = score(deliveryScore, "请给配送服务打星");
        int speed = score(speedScore, "请给送货速度打星");
        List<String> photos = photos(images);
        lock(memberId);
        List<String> orders = jdbc.query("""
                SELECT order_no FROM sales_order
                WHERE id = ? AND member_id = ? AND order_status = 'COMPLETED'
                """, (rs, row) -> rs.getString("order_no"), orderId, memberId);
        if (orders.isEmpty()) {
            throw new ApiException(400, "该订单暂不可评价");
        }
        String orderNo = orders.get(0);
        if (claimed(memberId, "REVIEW", orderNo)) {
            throw new ApiException(400, "该订单已评价");
        }
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO product_review
                    (order_id, member_id, review_content, product_score, delivery_score, speed_score, anonymous, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING')
                    """, new String[]{"id"});
            statement.setLong(1, orderId);
            statement.setLong(2, memberId);
            statement.setString(3, content);
            statement.setInt(4, product);
            statement.setInt(5, delivery);
            statement.setInt(6, speed);
            statement.setInt(7, anonymous ? 1 : 0);
            return statement;
        }, keys);
        Number reviewId = keys.getKey();
        if (reviewId == null) {
            throw new ApiException(500, "评价没有保存成功");
        }
        int sort = 0;
        for (String photo : photos) {
            jdbc.update("""
                    INSERT INTO file_asset
                    (biz_type, biz_id, file_type, file_url, sort_no, uploader_type, uploader_ref_id)
                    VALUES ('REVIEW', ?, 'IMAGE', ?, ?, 'MEMBER', ?)
                    """, reviewId.longValue(), photo, sort, memberId);
            sort++;
        }
        int points = photos.isEmpty() ? 10 : 20;
        grant(memberId, points, "REVIEW", "BEHAVIOR", orderNo, photos.isEmpty() ? "文字评价" : "文字评价并附实拍图");
    }

    private static int score(int value, String message) {
        if (value < 1 || value > 5) {
            throw new ApiException(400, message);
        }
        return value;
    }

    private static List<String> photos(List<String> images) {
        if (images == null || images.isEmpty()) {
            return List.of();
        }
        List<String> urls = new ArrayList<>();
        for (String image : images) {
            String url = image == null ? "" : image.trim();
            if (url.isEmpty()) {
                continue;
            }
            boolean stored = (url.startsWith("https://") || url.startsWith("http://"))
                    && (url.contains("/files/") || url.contains("/emall/"));
            if (url.length() > 500 || !stored) {
                throw new ApiException(400, "图片地址无效");
            }
            urls.add(url);
        }
        if (urls.size() > 3) {
            throw new ApiException(400, "最多上传 3 张图片");
        }
        return urls;
    }

    @Transactional
    public Map<String, Object> exchange(long memberId, String giftId) {
        Gift gift = gift(giftId);
        lock(memberId);
        int balance = lastPoints(memberId);
        if (balance < gift.points()) {
            throw new ApiException(400, "可用积分不足");
        }
        String no = nextNo();
        grant(memberId, -gift.points(), "EXCHANGE", "BEHAVIOR", no, gift.name() + "|" + gift.cashCents() + "|OPEN");
        return exchanges(memberId);
    }

    @Transactional
    public Map<String, Object> cancelExchange(long memberId, String ledgerNo) {
        lock(memberId);
        ExchangeRow row = exchangeRow(memberId, ledgerNo);
        if (!"OPEN".equals(row.status())) {
            throw new ApiException(400, "这笔换购不能取消");
        }
        markExchange(row.id(), row.remark(), "CANCELLED");
        grant(memberId, row.points(), "EXCHANGE_CANCEL", "BEHAVIOR", ledgerNo, "取消换购退回积分");
        return exchanges(memberId);
    }

    @Transactional
    public Map<String, Object> completeExchange(long memberId, String ledgerNo) {
        lock(memberId);
        ExchangeRow row = exchangeRow(memberId, ledgerNo);
        if (!"OPEN".equals(row.status())) {
            throw new ApiException(400, "这笔换购不能确认完成");
        }
        markExchange(row.id(), row.remark(), "COMPLETED");
        return exchanges(memberId);
    }

    @Transactional
    public Map<String, Object> birthday(long memberId, int month) {
        if (month < 1 || month > 12) {
            throw new ApiException(400, "请选择生日月份");
        }
        lock(memberId);
        List<Date> dates = jdbc.query(
                "SELECT birthday FROM member_account WHERE id = ?",
                (rs, row) -> rs.getDate("birthday"),
                memberId
        );
        Date current = dates.isEmpty() ? null : dates.get(0);
        LocalDate base = current == null
                ? LocalDate.of(2000, month, 1)
                : LocalDate.of(current.toLocalDate().getYear(), month, Math.min(current.toLocalDate().getDayOfMonth(), LocalDate.of(current.toLocalDate().getYear(), month, 1).lengthOfMonth()));
        jdbc.update("UPDATE member_account SET birthday = ? WHERE id = ?", Date.valueOf(base), memberId);
        return membership(memberId);
    }

    private void refreshLevel(long memberId) {
        BigDecimal paid = jdbc.queryForObject("""
                SELECT COALESCE(SUM(paid_amount), 0) FROM sales_order
                WHERE member_id = ? AND order_status = 'COMPLETED'
                  AND completed_at >= DATE_SUB(NOW(), INTERVAL 12 MONTH)
                """, BigDecimal.class, memberId);
        BigDecimal total = paid == null ? BigDecimal.ZERO : paid;
        String level = total.compareTo(new BigDecimal("2000")) >= 0
                ? "金卡会员"
                : total.compareTo(new BigDecimal("500")) >= 0 ? "银卡会员" : "普通会员";
        jdbc.update("UPDATE member_account SET member_level = ? WHERE id = ?", level, memberId);
    }

    private static BigDecimal rateOf(MemberRate member) {
        boolean birthdayMonth = member.birthday() != null
                && member.birthday().toLocalDate().getMonthValue() == LocalDate.now().getMonthValue();
        return switch (member.level() == null ? "" : member.level()) {
            case "金卡会员" -> new BigDecimal("1.5");
            case "银卡会员" -> birthdayMonth ? new BigDecimal("2") : new BigDecimal("1.2");
            default -> BigDecimal.ONE;
        };
    }

    private int lastPoints(long memberId) {
        List<Integer> last = jdbc.query(
                "SELECT points_after FROM point_ledger WHERE member_id = ? ORDER BY id DESC LIMIT 1",
                (rs, row) -> rs.getInt("points_after"),
                memberId
        );
        return last.isEmpty() ? 0 : last.get(0);
    }

    private void writeGain(long memberId, int points, int after, String bucket, String orderNo, String remark) {
        jdbc.update("""
                INSERT INTO point_ledger
                (ledger_no, member_id, change_type, change_points, point_bucket, points_after, expire_at, related_no, remark)
                VALUES (?, ?, 'ORDER_GAIN', ?, ?, ?, DATE_ADD(NOW(), INTERVAL 1 YEAR), ?, ?)
                """, nextNo(), memberId, points, bucket, after, orderNo, remark);
    }

    private static String nextNo() {
        return "PT" + DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(LocalDateTime.now())
                + ThreadLocalRandom.current().nextInt(1000, 10000);
    }

    private void lock(long memberId) {
        Integer found = jdbc.queryForObject(
                "SELECT COUNT(*) FROM member_account WHERE id = ? FOR UPDATE",
                Integer.class,
                memberId
        );
        if (found == null || found == 0) {
            throw new ApiException(401, "请先登录");
        }
    }

    private void grant(long memberId, int points, String type, String bucket, String related, String remark) {
        int after = lastPoints(memberId) + points;
        if (points > 0) {
            jdbc.update("""
                    INSERT INTO point_ledger
                    (ledger_no, member_id, change_type, change_points, point_bucket, points_after, expire_at, related_no, remark)
                    VALUES (?, ?, ?, ?, ?, ?, DATE_ADD(NOW(), INTERVAL 1 YEAR), ?, ?)
                    """, nextNo(), memberId, type, points, bucket, after, related, remark);
            return;
        }
        jdbc.update("""
                INSERT INTO point_ledger
                (ledger_no, member_id, change_type, change_points, point_bucket, points_after, related_no, remark)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, nextNo(), memberId, type, points, bucket, after, related, remark);
    }

    private boolean claimed(long memberId, String type, String related) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM point_ledger
                WHERE member_id = ? AND change_type = ? AND related_no = ? AND change_points > 0
                """, Integer.class, memberId, type, related);
        return count != null && count > 0;
    }

    private int reviewable(long memberId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_order o
                WHERE o.member_id = ? AND o.order_status = 'COMPLETED'
                  AND NOT EXISTS (
                    SELECT 1 FROM point_ledger p
                    WHERE p.member_id = o.member_id AND p.change_type = 'REVIEW'
                      AND p.related_no = o.order_no AND p.change_points > 0
                  )
                """, Integer.class, memberId);
        return count == null ? 0 : count;
    }

    private String expiryText(long memberId, int balance) {
        if (balance <= 0) {
            return "30 天内暂无到期积分";
        }
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT COALESCE(SUM(change_points), 0) points, MIN(expire_at) next_at
                FROM point_ledger
                WHERE member_id = ? AND change_points > 0 AND expire_at > NOW()
                  AND expire_at <= DATE_ADD(NOW(), INTERVAL 30 DAY)
                """, (rs, row) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("points", rs.getInt("points"));
            item.put("at", rs.getTimestamp("next_at"));
            return item;
        }, memberId);
        int points = rows.isEmpty() ? 0 : Math.min(balance, (Integer) rows.get(0).get("points"));
        Timestamp at = rows.isEmpty() ? null : (Timestamp) rows.get(0).get("at");
        if (points <= 0 || at == null) {
            return "30 天内暂无到期积分";
        }
        return "30 天内到期 " + points + " 分，最早 " + DAY.format(at.toLocalDateTime());
    }

    private List<Map<String, Object>> pending(long memberId) {
        List<OrderPoint> orders = jdbc.query("""
                SELECT id, order_no, paid_amount, paid_at
                FROM sales_order
                WHERE member_id = ? AND payment_status = 'PAID'
                  AND order_status IN ('WAIT_SHIP', 'SHIPPING', 'WAIT_RECEIVE')
                  AND NOT EXISTS (
                    SELECT 1 FROM point_ledger
                    WHERE member_id = sales_order.member_id AND change_type = 'ORDER_GAIN' AND related_no = sales_order.order_no
                  )
                ORDER BY paid_at DESC
                """, (rs, row) -> new OrderPoint(
                rs.getLong("id"),
                rs.getString("order_no"),
                rs.getBigDecimal("paid_amount"),
                rs.getTimestamp("paid_at")
        ), memberId);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (OrderPoint order : orders) {
            int[] parts = estimate(memberId, order.id(), order.paid());
            addPending(rows, order, parts[0], "消费积分待到账", "CONSUMPTION");
            addPending(rows, order, parts[1], "品类加码待到账", "CATEGORY");
        }
        return rows;
    }

    private void addPending(List<Map<String, Object>> rows, OrderPoint order, int points, String label, String bucket) {
        if (points <= 0) {
            return;
        }
        Map<String, Object> item = entry(label, "订单 " + order.orderNo(), points, true, bucket, order.paidAt(), "");
        rows.add(item);
    }

    private int[] estimate(long memberId, long orderId, BigDecimal paid) {
        BigDecimal goods = jdbc.queryForObject("SELECT goods_amount FROM sales_order WHERE id = ?", BigDecimal.class, orderId);
        BigDecimal zone = jdbc.queryForObject(
                "SELECT COALESCE(SUM(item_amount), 0) FROM sales_order_item WHERE order_id = ? AND in_points_zone = 1",
                BigDecimal.class,
                orderId
        );
        List<MemberRate> members = member(memberId);
        MemberRate rate = members.isEmpty() ? new MemberRate("普通会员", null) : members.get(0);
        BigDecimal amount = paid == null ? BigDecimal.ZERO : paid;
        int consumption = Math.min(500, amount.multiply(rateOf(rate)).setScale(0, RoundingMode.DOWN).intValue());
        BigDecimal zonePaid = goods == null || goods.signum() == 0 || zone == null
                ? BigDecimal.ZERO
                : amount.multiply(zone).divide(goods, 2, RoundingMode.DOWN);
        int category = Math.min(1000, zonePaid.setScale(0, RoundingMode.DOWN).intValue() * 2);
        return new int[]{consumption, category};
    }

    private List<Map<String, Object>> entries(long memberId, String bucket) {
        return jdbc.query("""
                SELECT change_type, change_points, point_bucket, remark, related_no, expire_at, created_at
                FROM point_ledger
                WHERE member_id = ?
                ORDER BY id DESC
                """, (rs, row) -> {
            String type = rs.getString("change_type");
            String remark = rs.getString("remark");
            String label = labelOf(type, remark);
            String related = rs.getString("related_no");
            String detail = "EXCHANGE".equals(type) && remark != null && remark.contains("|")
                    ? remark.substring(0, remark.indexOf('|'))
                    : related == null || related.isBlank() ? "" : related;
            if ("ORDER_GAIN".equals(type) || "REFUND".equals(type) || "REVIEW".equals(type)) {
                detail = related == null ? "" : "订单 " + related;
            }
            Timestamp created = rs.getTimestamp("created_at");
            Timestamp expire = rs.getTimestamp("expire_at");
            String expireText = rs.getInt("change_points") > 0 && expire != null
                    ? "有效至 " + DAY.format(expire.toLocalDateTime())
                    : "";
            return entry(label, detail, rs.getInt("change_points"), false, rs.getString("point_bucket"), created, expireText);
        }, memberId);
    }

    private Map<String, Object> entry(String label, String detail, int change, boolean pending, String bucket, Timestamp at, String expireText) {
        Map<String, Object> item = new LinkedHashMap<>();
        String tone = pending || change == 0 ? "muted" : change > 0 ? "positive" : "negative";
        item.put("label", label);
        item.put("detail", detail == null ? "" : detail);
        item.put("change", change);
        item.put("sign", change > 0 ? "+" : change < 0 ? "−" : "");
        item.put("abs", Math.abs(change));
        item.put("tone", tone);
        item.put("pending", pending);
        item.put("bucket", bucket == null ? "BEHAVIOR" : bucket);
        item.put("time", at == null ? "" : CLOCK.format(at.toLocalDateTime()));
        item.put("sort", at == null ? "" : at.toString());
        item.put("expireText", expireText);
        return item;
    }

    private String labelOf(String type, String remark) {
        if ("EXCHANGE".equals(type) && remark != null && remark.contains("|")) {
            return "积分换购";
        }
        if (remark != null && !remark.isBlank() && !remark.contains("|")) {
            return remark;
        }
        return switch (type == null ? "" : type) {
            case "ORDER_GAIN" -> "订单积分到账";
            case "SIGN_IN" -> "每日签到";
            case "VIDEO" -> "观看健康科普视频";
            case "ACTIVITY" -> "参与活动";
            case "REVIEW" -> "商品评价";
            case "EXCHANGE" -> "积分换购";
            case "EXCHANGE_CANCEL" -> "取消换购退回积分";
            case "REFUND" -> "退款积分调整";
            default -> "积分变动";
        };
    }

    private List<Map<String, Object>> categories(long memberId) {
        Map<String, Integer> totals = new LinkedHashMap<>();
        totals.put("CONSUMPTION", 0);
        totals.put("CATEGORY", 0);
        totals.put("BEHAVIOR", 0);
        jdbc.query("""
                SELECT point_bucket, COALESCE(SUM(change_points), 0) points
                FROM point_ledger WHERE member_id = ? GROUP BY point_bucket
                """, rs -> {
            totals.put(rs.getString("point_bucket"), Math.max(0, rs.getInt("points")));
        }, memberId);
        return List.of(
                category("CONSUMPTION", "消费积分", "¥", totals.get("CONSUMPTION")),
                category("CATEGORY", "品类加码", "↗", totals.get("CATEGORY")),
                category("BEHAVIOR", "行为积分", "✓", totals.get("BEHAVIOR"))
        );
    }

    private Map<String, Object> category(String key, String name, String icon, int points) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("name", name);
        item.put("icon", icon);
        item.put("points", points);
        return item;
    }

    private List<Map<String, Object>> gifts(int balance) {
        return GIFTS.stream().map(gift -> {
            int missing = Math.max(0, gift.points() - Math.max(balance, 0));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", gift.id());
            item.put("name", gift.name());
            item.put("icon", gift.icon());
            item.put("note", gift.note());
            item.put("points", gift.points());
            item.put("cashText", gift.cashCents() == 0 ? "" : "¥" + BigDecimal.valueOf(gift.cashCents()).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY).toPlainString());
            item.put("priceText", gift.points() + " 积分" + (gift.cashCents() == 0 ? "" : " + ¥" + BigDecimal.valueOf(gift.cashCents()).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY).toPlainString()));
            item.put("missing", missing);
            item.put("ready", missing == 0);
            return item;
        }).toList();
    }

    private List<Map<String, Object>> exchangeRecords(long memberId) {
        return jdbc.query("""
                SELECT ledger_no, change_points, remark, created_at
                FROM point_ledger
                WHERE member_id = ? AND change_type = 'EXCHANGE' AND change_points < 0
                ORDER BY id DESC
                """, (rs, row) -> {
            String[] parts = String.valueOf(rs.getString("remark")).split("\\|", 3);
            String status = parts.length > 2 ? parts[2] : "OPEN";
            Timestamp created = rs.getTimestamp("created_at");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("no", rs.getString("ledger_no"));
            item.put("name", parts[0]);
            int cash = parts.length > 1 ? parseInt(parts[1]) : 0;
            int points = Math.abs(rs.getInt("change_points"));
            item.put("priceText", points + " 积分" + (cash == 0 ? "" : " + ¥" + BigDecimal.valueOf(cash).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY).toPlainString()));
            item.put("time", created == null ? "" : CLOCK.format(created.toLocalDateTime()));
            item.put("year", created == null ? "" : String.valueOf(created.toLocalDateTime().getYear()));
            item.put("statusText", switch (status) {
                case "CANCELLED" -> "已取消 · 积分已退回";
                case "COMPLETED" -> "订单已完成";
                default -> "已换购";
            });
            item.put("open", "OPEN".equals(status));
            return item;
        }, memberId);
    }

    private ExchangeRow exchangeRow(long memberId, String ledgerNo) {
        List<ExchangeRow> rows = jdbc.query("""
                SELECT id, remark, change_points FROM point_ledger
                WHERE member_id = ? AND ledger_no = ? AND change_type = 'EXCHANGE'
                """, (rs, row) -> {
            String remark = rs.getString("remark");
            String[] parts = String.valueOf(remark).split("\\|", 3);
            return new ExchangeRow(rs.getLong("id"), remark, parts.length > 2 ? parts[2] : "OPEN", Math.abs(rs.getInt("change_points")));
        }, memberId, ledgerNo);
        if (rows.isEmpty()) {
            throw new ApiException(404, "换购记录不存在");
        }
        return rows.get(0);
    }

    private void markExchange(long id, String remark, String status) {
        int cut = remark == null ? -1 : remark.lastIndexOf('|');
        String next = (cut < 0 ? remark : remark.substring(0, cut)) + "|" + status;
        jdbc.update("UPDATE point_ledger SET remark = ? WHERE id = ?", next, id);
    }

    private Gift gift(String id) {
        return GIFTS.stream().filter(item -> item.id().equals(id)).findFirst()
                .orElseThrow(() -> new ApiException(400, "换购商品不存在"));
    }

    private List<MemberRate> member(long memberId) {
        return jdbc.query(
                "SELECT member_level, birthday FROM member_account WHERE id = ?",
                (rs, row) -> new MemberRate(rs.getString("member_level"), rs.getDate("birthday")),
                memberId
        );
    }

    private BigDecimal yearSpend(long memberId) {
        BigDecimal paid = jdbc.queryForObject("""
                SELECT COALESCE(SUM(paid_amount), 0) FROM sales_order
                WHERE member_id = ? AND order_status = 'COMPLETED'
                  AND completed_at >= DATE_SUB(NOW(), INTERVAL 12 MONTH)
                """, BigDecimal.class, memberId);
        return paid == null ? BigDecimal.ZERO : paid;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    private record MemberRate(String level, Date birthday) {
    }

    private record Gift(String id, String name, String icon, int points, int cashCents, String note) {
    }

    private record Activity(String id, String title, String detail, int points, List<String> answers) {
    }

    private record Level(String name, BigDecimal threshold, String rate, String detail) {
    }

    private record OrderPoint(long id, String orderNo, BigDecimal paid, Timestamp paidAt) {
    }

    private record ExchangeRow(long id, String remark, String status, int points) {
    }
}
