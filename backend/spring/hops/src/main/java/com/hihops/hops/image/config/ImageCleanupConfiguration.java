package com.hihops.hops.image.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "hops.image-attachments", name = {"enabled", "cleanup-enabled"}, havingValue = "true")
public class ImageCleanupConfiguration {
    @Bean("imageAttachmentCleanupScheduler")
    ThreadPoolTaskScheduler imageAttachmentCleanupScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("image-cleanup-");
        scheduler.setDaemon(true);
        return scheduler;
    }
}
