package com.example.demo.chat;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeTypeUtils;

// 채팅 방송기 (서버가 여러 대여도 같은 나라 사람에게 다 전달)
//
// 예전: template.convertAndSend("/topic/chat/KOR", 말)
//   → 이 서버에 연결된 사람에게만 감 (서버 2대면 다른 서버 사람은 못 받음)
// 지금: Redis 채널(chat:bc)에 "주소 + 내용"을 한 번 올림
//   → 모든 서버가 그 채널을 듣고 있다가, 각자 자기에게 연결된 사람에게 전달 (올린 서버 자신도 같은 길로 받음)
//
// 내용(JSON)은 원래 쓰던 STOMP 변환기로 만들어서, 화면이 받는 모양은 예전과 똑같음
// Redis 가 잠깐 안 되면 이 서버 사람에게만이라도 바로 보냄 (예전처럼)
@Component
public class ChatBroadcaster implements MessageListener {

	public static final String CHANNEL = "chat:bc";
	private static final Logger log = LoggerFactory.getLogger(ChatBroadcaster.class);
	private static final Map<String, Object> JSON_HEADERS = Map.of(MessageHeaders.CONTENT_TYPE,
			MimeTypeUtils.APPLICATION_JSON);

	private final StringRedisTemplate redis;
	private final SimpMessagingTemplate template;

	public ChatBroadcaster(StringRedisTemplate redis, SimpMessagingTemplate template) {
		this.redis = redis;
		this.template = template;
	}

	// destination 은 /topic/chat/... 주소, payload 는 ChatDTO · 명단(List) · ChatPlayerDTO
	public void send(String destination, Object payload) {
		byte[] json = toJson(payload);
		try {
			redis.convertAndSend(CHANNEL, destination + "\n" + new String(json, StandardCharsets.UTF_8));
		} catch (RuntimeException e) {
			log.warn("Redis 방송 실패 → 이 서버에만 전달: {}", e.getMessage());
			deliverLocal(destination, json);
		}
	}

	// Redis 채널에서 받은 것 → 이 서버에 연결된 사람에게 전달
	@Override
	public void onMessage(Message message, byte[] pattern) {
		String body = new String(message.getBody(), StandardCharsets.UTF_8);
		int nl = body.indexOf('\n');
		if (nl <= 0) return;
		String destination = body.substring(0, nl);
		if (!destination.startsWith("/topic/chat/")) return; // 채팅 주소만
		deliverLocal(destination, body.substring(nl + 1).getBytes(StandardCharsets.UTF_8));
	}

	// 이미 JSON 으로 만든 내용을 변환기 없이 그대로 보냄 (content-type: application/json, 예전과 같음)
	private void deliverLocal(String destination, byte[] json) {
		SimpMessageHeaderAccessor acc = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
		acc.setContentType(MimeTypeUtils.APPLICATION_JSON);
		acc.setLeaveMutable(true);
		template.send(destination, MessageBuilder.createMessage(json, acc.getMessageHeaders()));
	}

	private byte[] toJson(Object payload) {
		org.springframework.messaging.Message<?> m = template.getMessageConverter().toMessage(payload,
				new MessageHeaders(JSON_HEADERS));
		if (m == null || !(m.getPayload() instanceof byte[] bytes)) {
			throw new IllegalStateException("채팅 메시지를 JSON 으로 바꾸지 못했어요: " + payload.getClass());
		}
		return bytes;
	}
}
