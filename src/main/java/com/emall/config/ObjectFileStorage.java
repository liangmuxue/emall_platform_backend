package com.emall.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.model.ObjectMetadata;
import com.emall.api.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ObjectFileStorage implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ObjectFileStorage.class);

    private final FileStorageConfig local;
    private final OSS oss;
    private final String bucket;
    private final String publicBase;

    public ObjectFileStorage(
            FileStorageConfig local,
            @Value("${emall.oss-endpoint:}") String endpoint,
            @Value("${emall.oss-bucket:}") String bucket,
            @Value("${emall.oss-access-key-id:}") String accessKeyId,
            @Value("${emall.oss-access-key-secret:}") String accessKeySecret
    ) {
        this.local = local;
        String host = endpoint == null ? "" : endpoint.trim().replaceFirst("^https?://", "").replaceAll("/+$", "");
        String name = bucket == null ? "" : bucket.trim();
        String keyId = accessKeyId == null ? "" : accessKeyId.trim();
        String secret = accessKeySecret == null ? "" : accessKeySecret.trim();
        if (host.isEmpty() || name.isEmpty() || keyId.isEmpty() || secret.isEmpty()) {
            this.oss = null;
            this.bucket = "";
            this.publicBase = "";
            log.info("OSS upload disabled, new files stay on local disk");
            return;
        }
        this.oss = new OSSClientBuilder().build(host, keyId, secret);
        this.bucket = name;
        this.publicBase = "https://" + name + "." + host;
        log.info("OSS upload enabled, bucket {}", name);
    }

    public String store(HttpServletRequest request, String filename, InputStream body, long size, String contentType)
            throws IOException {
        try (InputStream in = body) {
            if (oss == null) {
                Files.createDirectories(local.uploadDir());
                Files.copy(in, local.uploadDir().resolve(filename), StandardCopyOption.REPLACE_EXISTING);
                return request.getScheme() + "://" + request.getServerName() + ":" + request.getServerPort()
                        + "/files/" + filename;
            }
            ObjectMetadata meta = new ObjectMetadata();
            meta.setContentLength(size);
            if (contentType != null && !contentType.isBlank()) {
                meta.setContentType(contentType);
            }
            try {
                oss.putObject(bucket, "emall/" + filename, in, meta);
            } catch (RuntimeException exception) {
                log.warn("OSS upload failed: {}", exception.getMessage());
                throw new ApiException(502, "文件上传到云存储失败，请稍后再试");
            }
            return publicBase + "/emall/" + filename;
        }
    }

    @Override
    public void destroy() {
        if (oss != null) {
            oss.shutdown();
        }
    }
}
