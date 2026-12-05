package com.hihops.hops.inquiry.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 문의 첨부의 업무 설정만 구성한다. 저장소와 OCR 구성은 image 모듈이 담당한다. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(InquiryImageProperties.class)
@ConditionalOnProperty(prefix = "hops.image-attachments", name = "enabled", havingValue = "true")
public class InquiryImageConfiguration { }
