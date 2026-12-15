package com.assistant.acc.service.file;

import java.io.InputStream;
import java.nio.file.Path;

import org.springframework.stereotype.Service;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import software.amazon.awssdk.core.ResponseInputStream;
import lombok.RequiredArgsConstructor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** Optional R2 backing store for generated project images. */
@Service
@ConditionalOnProperty(name = "r2.enabled", havingValue = "true")
@RequiredArgsConstructor
public class R2ObjectStore {

    private final S3Client s3;
    private final R2StorageProperties properties;

    public void upload(String relativePath, Path file) {
        String key = key(relativePath);
        s3.putObject(PutObjectRequest.builder()
                        .bucket(properties.bucket())
                        .key(key)
                        .contentType("image/png")
                .cacheControl("public, max-age=86400, s-maxage=604800")
                        .build(),
                RequestBody.fromFile(file));
    }

    public ResponseInputStream<GetObjectResponse> open(String relativePath) {
        try {
            return s3.getObject(GetObjectRequest.builder()
                    .bucket(properties.bucket())
                    .key(key(relativePath))
                    .build());
        } catch (NoSuchKeyException e) {
            return null;
        }
    }

    public boolean exists(String relativePath) {
        try {
            s3.headObject(HeadObjectRequest.builder()
                    .bucket(properties.bucket())
                    .key(key(relativePath))
                    .build());
            return true;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
    }

    private String key(String relativePath) {
        String path = relativePath.replace('\\', '/').replaceAll("^/+", "");
        if (path.contains("../")) {
            throw new IllegalArgumentException("Invalid R2 object path");
        }
        String prefix = path.matches("M000002/[3-9]/(poster|mascot)/[^/]+")
                ? properties.demoSamplePrefix()
                : properties.objectPrefix();
        return prefix + "/" + path;
    }
}
