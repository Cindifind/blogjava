package com.example.demo.config;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

@Configuration
public class RedisConfig {

    private LettuceConnectionFactory db2ConnectionFactory;

    // 默认模板：未加 @Qualifier 的注入都走这里（Spring Boot 自动配置的 stringRedisTemplate 会因此退让）
    @Bean
    @Primary
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory connectionFactory) {
        return new StringRedisTemplate(connectionFactory);
    }

    // 数据库2专用模板，仅 XShuServer 通过 @Qualifier("redisTemplateDb2") 使用
    @Bean("redisTemplateDb2")
    public RedisTemplate<String, String> redisTemplateDb2(
            @Value("${spring.data.redis.host}") String host,
            @Value("${spring.data.redis.port}") int port,
            @Value("${spring.data.redis.password:}") String password) {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
        if (password != null && !password.isEmpty()) {
            config.setPassword(password);
        }
        config.setDatabase(2);
        db2ConnectionFactory = new LettuceConnectionFactory(config);
        db2ConnectionFactory.afterPropertiesSet();
        return new StringRedisTemplate(db2ConnectionFactory);
    }

    @PreDestroy
    public void destroy() {
        if (db2ConnectionFactory != null) {
            db2ConnectionFactory.destroy();
        }
    }
}
