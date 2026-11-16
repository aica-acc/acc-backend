package com.assistant.acc.service.file;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record R2StorageProperties(
        @Value("${r2.bucket:donghwan-media}") String bucket,
        @Value("${r2.object-prefix:acc/data/promotion}") String objectPrefix,
        @Value("${r2.demo-sample-prefix:acc/demo-samples}") String demoSamplePrefix) {
}
