package com.emall.web;

import java.io.IOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.emall.config.FileStorageConfig;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class PlatformContentFileController {

    private static final long IMAGE_MAX = 5L * 1024 * 1024;
    private static final long VIDEO_MAX = 200L * 1024 * 1024;
    private static final Set<String> IMAGES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final Set<String> VIDEOS = Set.of("video/mp4", "video/webm");

    private final FileStorageConfig storage;

    public PlatformContentFileController(FileStorageConfig storage) {
        this.storage = storage;
    }

    @PostMapping("/api/platform/content-files")
    public ApiResponse<Map<String, String>> upload(
            HttpServletRequest request,
            @RequestParam("file") MultipartFile file,
            @RequestParam("kind") String kind
    ) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new ApiException(400, "请选择文件");
        }
        String type = mediaType(file);
        boolean video = "video".equals(kind);
        if (!video && !"cover".equals(kind)) {
            throw new ApiException(400, "请选择封面或视频");
        }
        if (video) {
            if (!VIDEOS.contains(type) && !videoName(file)) {
                throw new ApiException(400, "请上传 MP4 或 WebM 视频");
            }
            if (file.getSize() > VIDEO_MAX) {
                throw new ApiException(400, "视频不能超过 200MB");
            }
        } else {
            if (!IMAGES.contains(type)) {
                throw new ApiException(400, "封面仅支持 JPG、PNG 或 WebP");
            }
            if (file.getSize() > IMAGE_MAX) {
                throw new ApiException(400, "封面不能超过 5MB");
            }
        }
        String extension = extension(type, video, file);
        Files.createDirectories(storage.uploadDir());
        String name = UUID.randomUUID() + extension;
        file.transferTo(storage.uploadDir().resolve(name));
        String url = request.getScheme() + "://" + request.getServerName() + ":" + request.getServerPort() + "/files/" + name;
        Map<String, String> body = new LinkedHashMap<>();
        body.put("url", url);
        return ApiResponse.ok(body);
    }

    private static String mediaType(MultipartFile file) {
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT).trim();
        int split = type.indexOf(';');
        return split < 0 ? type : type.substring(0, split).trim();
    }

    private static boolean videoName(MultipartFile file) {
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        return name.endsWith(".mp4") || name.endsWith(".webm");
    }

    private static String extension(String type, boolean video, MultipartFile file) {
        if ("image/png".equals(type)) {
            return ".png";
        }
        if ("image/webp".equals(type)) {
            return ".webp";
        }
        if ("video/webm".equals(type) || (video && videoName(file) && String.valueOf(file.getOriginalFilename()).toLowerCase(Locale.ROOT).endsWith(".webm"))) {
            return ".webm";
        }
        if (video) {
            return ".mp4";
        }
        return ".jpg";
    }
}
