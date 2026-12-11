package com.example.demo.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.converter.ByteArrayMessageConverter;
import org.springframework.messaging.converter.CompositeMessageConverter;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import com.example.demo.TestRedis;

// 서버 A 에서 방송하면 서버 A, B 에 붙은 사람이 모두 같은 JSON 을 받는지 실제 Redis Pub/Sub 로 확인
class ChatBroadcasterTest {

	TestRedis t;
	RedisMessageListenerContainer containerA, containerB;
	LinkedBlockingQueue<Message<?>> outA = new LinkedBlockingQueue<>();
	LinkedBlockingQueue<Message<?>> outB = new LinkedBlockingQueue<>();
	ChatBroadcaster bcA, bcB;

	// 스프링 STOMP 브로커가 쓰는 것과 같은 변환기 묶음
	private SimpMessagingTemplate template(LinkedBlockingQueue<Message<?>> out) {
		MessageChannel ch = (m, timeout) -> out.add(m);
		SimpMessagingTemplate tpl = new SimpMessagingTemplate(ch);
		tpl.setMessageConverter(new CompositeMessageConverter(List.of(new StringMessageConverter(),
				new ByteArrayMessageConverter(), new JacksonJsonMessageConverter())));
		return tpl;
	}

	private RedisMessageListenerContainer listen(ChatBroadcaster bc) {
		RedisMessageListenerContainer c = new RedisMessageListenerContainer();
		c.setConnectionFactory(t.factory);
		c.addMessageListener(bc, new ChannelTopic(ChatBroadcaster.CHANNEL));
		c.afterPropertiesSet();
		c.start();
		return c;
	}

	@BeforeEach
	void setUp() throws Exception {
		t = new TestRedis();
		bcA = new ChatBroadcaster(t.redis, template(outA));
		bcB = new ChatBroadcaster(t.redis, template(outB));
		containerA = listen(bcA);
		containerB = listen(bcB);
		Thread.sleep(500); // 구독이 붙을 때까지
	}

	@AfterEach
	void tearDown() throws Exception {
		if (containerA != null) {
			containerA.stop();
			containerA.destroy();
		}
		if (containerB != null) {
			containerB.stop();
			containerB.destroy();
		}
		if (t != null) t.close();
	}

	@Test
	void A에서_보낸_말을_A와_B_모두_받는다_토큰은_빠진다() throws Exception {
		ChatDTO d = new ChatDTO();
		d.setMemberId(3);
		d.setNickname("민승");
		d.setContent("안녕");
		d.setCountryCode("KOR");
		d.setCreatedAt("12:00");
		d.setToken("비밀-토큰");

		bcA.send("/topic/chat/KOR", d);

		for (LinkedBlockingQueue<Message<?>> q : List.of(outA, outB)) {
			Message<?> m = q.poll(5, TimeUnit.SECONDS);
			assertThat(m).as("방송을 받아야 함").isNotNull();
			assertThat(SimpMessageHeaderAccessor.getDestination(m.getHeaders())).isEqualTo("/topic/chat/KOR");
			String json = new String((byte[]) m.getPayload(), StandardCharsets.UTF_8);
			assertThat(json).contains("\"nickname\":\"민승\"").contains("\"content\":\"안녕\"")
					.contains("\"memberId\":3").doesNotContain("비밀-토큰");
			assertThat(m.getHeaders().get("contentType").toString()).contains("application/json");
		}
		assertThat(outA.poll(300, TimeUnit.MILLISECONDS)).as("한 번만 받아야 함").isNull();
	}

	@Test
	void 명단_리스트도_같은_모양으로_간다() throws Exception {
		ChatPlayerDTO p = new ChatPlayerDTO();
		p.setMemberId(1);
		p.setNickname("회원1");
		p.setPlace("park");
		p.setPlaceSeq(5);
		p.setCountryCode("KOR");
		p.setClientId("숨겨야-함");
		bcB.send("/topic/chat/KOR/players", List.of(p));
		Message<?> m = outA.poll(5, TimeUnit.SECONDS);
		assertThat(m).isNotNull();
		String json = new String((byte[]) m.getPayload(), StandardCharsets.UTF_8);
		assertThat(json).startsWith("[").contains("\"placeSeq\":5").doesNotContain("숨겨야-함")
				.doesNotContain("countryCode");
	}

	@Test
	void 채팅_주소가_아닌_것은_무시한다() throws Exception {
		t.redis.convertAndSend(ChatBroadcaster.CHANNEL, "/user/queue/x\n{}");
		assertThat(outA.poll(500, TimeUnit.MILLISECONDS)).isNull();
	}
}
