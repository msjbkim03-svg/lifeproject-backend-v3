package com.example.demo;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

// 테스트용 Redis 연결 (localhost:6379 의 15번 DB 만 씀 → 실제 데이터(0번)는 안 건드림)
// Redis 가 안 켜져 있으면 테스트를 건너뜀 (실패로 치지 않음)
public final class TestRedis {

	public final LettuceConnectionFactory factory;
	public final StringRedisTemplate redis;

	public TestRedis() {
		RedisStandaloneConfiguration conf = new RedisStandaloneConfiguration("localhost", 6379);
		conf.setDatabase(15);
		factory = new LettuceConnectionFactory(conf);
		factory.afterPropertiesSet();
		factory.start();
		redis = new StringRedisTemplate(factory);
		boolean up;
		try {
			up = "PONG".equals(redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping()));
		} catch (RuntimeException e) {
			up = false;
		}
		assumeTrue(up, "Redis(localhost:6379)가 꺼져 있어서 건너뜀");
		redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
			c.serverCommands().flushDb();
			return null;
		});
	}

	public void close() {
		factory.destroy();
	}
}
