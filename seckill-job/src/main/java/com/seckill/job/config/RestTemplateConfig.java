package com.seckill.job.config;

import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

@Configuration
public class RestTemplateConfig {

    @Value("${seckill.internal.token:}")
    private String internalToken;

    @Bean
    @LoadBalanced
    public RestTemplate restTemplate() {
        RestTemplate restTemplate = new RestTemplate();
        restTemplate.getInterceptors().add((request, body, execution) -> {
            if (internalToken != null && !internalToken.trim().isEmpty()) {
                request.getHeaders().set("X-Internal-Token", internalToken);
            }
            return execution.execute(request, body);
        });
        return restTemplate;
    }
}
