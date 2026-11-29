package vn.edu.sales.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.application.port.out.ProductReadCache;
import vn.edu.sales.infrastructure.cache.CaffeineProductCache;

import java.time.Duration;

@Configuration
public class CacheConfig {
    @Bean
    public ProductReadCache productCache(
            @Value("${app.cache.product.enabled:true}") boolean enabled,
            @Value("${app.cache.product.max-items:5000}") long maxItems,
            @Value("${app.cache.product.item-ttl-seconds:60}") long itemTtlSeconds,
            @Value("${app.cache.product.max-pages:500}") long maxPages,
            @Value("${app.cache.product.page-ttl-seconds:30}") long pageTtlSeconds
    ) {
        return new CaffeineProductCache(
                enabled,
                maxItems,
                Duration.ofSeconds(itemTtlSeconds),
                maxPages,
                Duration.ofSeconds(pageTtlSeconds)
        );
    }
}
