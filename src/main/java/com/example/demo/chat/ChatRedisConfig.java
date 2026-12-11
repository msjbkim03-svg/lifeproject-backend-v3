package com.example.demo.chat;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

// 모든 서버가 Redis 채널 chat:bc 를 듣게 등록 (ChatBroadcaster 가 받아서 자기 접속자에게 전달)
@Configuration
public class ChatRedisConfig {

	@Bean
	public RedisMessageListenerContainer chatListenerContainer(RedisConnectionFactory factory,
			ChatBroadcaster broadcaster) {
		RedisMessageListenerContainer container = new RedisMessageListenerContainer();
		container.setConnectionFactory(factory);
		container.addMessageListener(broadcaster, new ChannelTopic(ChatBroadcaster.CHANNEL));
		return container;
	}
}
