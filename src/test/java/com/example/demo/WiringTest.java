package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import com.example.demo.auth.AuthController;
import com.example.demo.auth.AuthTokens;
import com.example.demo.auth.RefreshTokenService;
import com.example.demo.chat.ChatBroadcaster;
import com.example.demo.chat.ChatDAO;
import com.example.demo.chat.ChatPresenceStore;
import com.example.demo.chat.ChatRedisConfig;
import com.example.demo.chat.ChatService;
import com.example.demo.commons.JwtUtil;
import com.example.demo.member.MemberDAO;

// 새로 만든 클래스들을 스프링이 실제로 조립할 수 있는지 (생성자 선택 · @Value 기본값 · Redis 리스너 등록)
class WiringTest {

	@Test
	void 스프링이_새_클래스들을_조립한다() {
		TestRedis t = new TestRedis();
		try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
			ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", java.util.Map.of(
					"jwt.expiration", "1800000", "jwt.secret", "test-secret-for-junit-only-0123456789")));
			ctx.registerBean(RedisConnectionFactory.class, () -> t.factory);
			ctx.registerBean(StringRedisTemplate.class, () -> t.redis);
			ctx.registerBean(SimpMessagingTemplate.class, () -> mock(SimpMessagingTemplate.class));
			ctx.registerBean(MemberDAO.class, () -> mock(MemberDAO.class));
			ctx.registerBean(ChatDAO.class, () -> mock(ChatDAO.class));
			ctx.register(JwtUtil.class, RefreshTokenService.class, AuthTokens.class, AuthController.class,
					ChatPresenceStore.class, ChatBroadcaster.class, ChatRedisConfig.class, ChatService.class);
			ctx.refresh();
			assertThat(ctx.getBean(RefreshTokenService.class).refreshMs()).isEqualTo(1209600000L); // 14일 기본값
			assertThat(ctx.getBean(ChatPresenceStore.class).nodeId()).hasSize(8);
			assertThat(t.redis.hasKey("chat:node:" + ctx.getBean(ChatPresenceStore.class).nodeId())).isTrue();
		} finally {
			t.close();
		}
	}
}
