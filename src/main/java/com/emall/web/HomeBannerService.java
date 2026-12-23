package com.emall.web;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.emall.api.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HomeBannerService {

    static final List<Banner> DEFAULTS = List.of(
            new Banner("welcome", "今天也要\n好好照顾自己", "先看看今天的健康建议和待办。", "查看建议", "/assets/advice-leaf.jpg", "welcome", "MINI", "/pages/consultant/consultant"),
            new Banner("advisor", "先让健康顾问认识您", "补充血压、血糖等信息，建议会更贴心。", "完善健康数据", "/assets/advice-advisor.jpg", "advisor", "MINI", "/pages/consultant/consultant"),
            new Banner("health", "把健康变化记下来", "记录血压等指标，方便以后回看。", "记录健康数据", "/assets/advice-health.jpg", "health", "MINI", "/pages/health/health")
    );

    private final JdbcTemplate jdbc;

    public HomeBannerService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> all() {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT banner_key, title, subtitle, action_text, image_url, visual, link_type, link_url, sort_no
                FROM home_banner
                ORDER BY sort_no, banner_key
                """, (rs, index) -> item(
                rs.getString("banner_key"),
                rs.getString("title"),
                rs.getString("subtitle"),
                rs.getString("action_text"),
                rs.getString("image_url"),
                rs.getString("visual"),
                rs.getString("link_type"),
                rs.getString("link_url"),
                rs.getInt("sort_no")
        ));
        if (rows.isEmpty()) {
            return defaults();
        }
        return rows;
    }

    @Transactional
    public List<Map<String, Object>> save(List<BannerBody> banners) {
        if (banners == null || banners.size() != DEFAULTS.size()) {
            throw new ApiException(400, "请提交全部首页横幅");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (BannerBody banner : banners) {
            String key = banner == null || banner.key() == null ? "" : banner.key().trim();
            if (!known(key) || !seen.add(key)) {
                throw new ApiException(400, "首页横幅不正确");
            }
            imageUrlOf(banner);
            linkTypeOf(banner);
            linkUrlOf(banner);
        }
        for (BannerBody banner : banners) {
            jdbc.update(
                    "UPDATE home_banner SET image_url = ?, link_type = ?, link_url = ? WHERE banner_key = ?",
                    imageUrlOf(banner),
                    linkTypeOf(banner),
                    linkUrlOf(banner),
                    banner.key().trim()
            );
        }
        return all();
    }

    private static String imageUrlOf(BannerBody banner) {
        String url = banner == null || banner.picture() == null ? "" : banner.picture().trim();
        if (url.isEmpty() || url.length() > 255 || url.contains(" ")) {
            throw new ApiException(400, "请上传横幅图片");
        }
        if (url.startsWith("/assets/") || url.startsWith("/files/")) {
            return url;
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            if ((!"https".equals(scheme) && !"http".equals(scheme)) || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new ApiException(400, "请上传横幅图片");
            }
        } catch (IllegalArgumentException exception) {
            throw new ApiException(400, "请上传横幅图片");
        }
        return url;
    }

    private static String linkTypeOf(BannerBody banner) {
        String type = banner == null || banner.linkType() == null ? "" : banner.linkType().trim().toUpperCase();
        if (!"MINI".equals(type) && !"H5".equals(type)) {
            throw new ApiException(400, "请选择跳转到小程序页面或 H5 页面");
        }
        return type;
    }

    private static String linkUrlOf(BannerBody banner) {
        String type = linkTypeOf(banner);
        String url = banner.linkUrl() == null ? "" : banner.linkUrl().trim();
        if ("MINI".equals(type)) {
            if (!url.startsWith("/pages/") || url.length() > 200 || url.contains(" ") || url.contains("://")) {
                throw new ApiException(400, "小程序页面路径需以 /pages/ 开头");
            }
            return url;
        }
        if (url.length() > 500) {
            throw new ApiException(400, "H5 地址过长");
        }
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new ApiException(400, "H5 地址需以 https:// 开头");
            }
        } catch (IllegalArgumentException exception) {
            throw new ApiException(400, "H5 地址需以 https:// 开头");
        }
        return url;
    }

    private static boolean known(String key) {
        for (Banner banner : DEFAULTS) {
            if (banner.key().equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static List<Map<String, Object>> defaults() {
        List<Map<String, Object>> rows = new ArrayList<>();
        int sort = 1;
        for (Banner banner : DEFAULTS) {
            rows.add(item(
                    banner.key(),
                    banner.title(),
                    banner.subtitle(),
                    banner.action(),
                    banner.imageUrl(),
                    banner.visual(),
                    banner.linkType(),
                    banner.linkUrl(),
                    sort
            ));
            sort += 1;
        }
        return rows;
    }

    private static Map<String, Object> item(
            String key,
            String title,
            String subtitle,
            String action,
            String imageUrl,
            String visual,
            String linkType,
            String linkUrl,
            int sortNo
    ) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("title", title);
        item.put("text", subtitle);
        item.put("action", action);
        item.put("picture", imageUrl);
        item.put("visual", visual);
        item.put("linkType", linkType);
        item.put("linkUrl", linkUrl);
        item.put("sortNo", sortNo);
        return item;
    }

    record Banner(
            String key,
            String title,
            String subtitle,
            String action,
            String imageUrl,
            String visual,
            String linkType,
            String linkUrl
    ) {
    }

    public record BannerBody(String key, String picture, String linkType, String linkUrl) {
    }
}
