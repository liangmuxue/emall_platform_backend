package com.emall.web;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.emall.api.ApiException;
import com.emall.api.ApiResponse;
import com.emall.config.ObjectFileStorage;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class UploadController {

    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final Set<String> TYPES = Set.of("image/jpeg", "image/png", "image/webp");

    private final ObjectFileStorage storage;

    public UploadController(ObjectFileStorage storage) {
        this.storage = storage;
    }

    @PostMapping({"/api/merchant/uploads", "/api/c/uploads"})
    public ApiResponse<Map<String, String>> upload(HttpServletRequest request, @RequestParam("file") MultipartFile file)
            throws IOException {
        if (file == null || file.isEmpty()) {
            throw new ApiException(400, "请选择图片");
        }
        String type = resolveImageType(file);
        if (!TYPES.contains(type)) {
            throw new ApiException(400, "图片格式仅支持 JPG、PNG 或 WebP");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new ApiException(400, "图片不能超过 5MB，请压缩后重新上传");
        }
        String extension = switch (type) {
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            default -> ".jpg";
        };
        String name = UUID.randomUUID() + extension;
        String url = storage.store(request, name, file.getInputStream(), file.getSize(), type);
        Map<String, String> body = new LinkedHashMap<>();
        body.put("url", url);
        return ApiResponse.ok(body);
    }

    private static String resolveImageType(MultipartFile file) {
        String declared = file.getContentType() == null ? "" : file.getContentType().trim().toLowerCase(Locale.ROOT);
        if ("image/jpg".equals(declared)) {
            return "image/jpeg";
        }
        if (TYPES.contains(declared)) {
            return declared;
        }
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().trim().toLowerCase(Locale.ROOT);
        if (name.endsWith(".png")) {
            return "image/png";
        }
        if (name.endsWith(".webp")) {
            return "image/webp";
        }
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (declared.isEmpty() || "application/octet-stream".equals(declared)) {
            return "image/jpeg";
        }
        return declared;
    }
}
