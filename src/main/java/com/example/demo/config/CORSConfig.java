package com.example.demo.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

// 화면 주소(다른 도메인)에서 오는 요청 허락
// allowCredentials(true): Refresh 토큰 쿠키(rt)를 주고받으려면 필요
//   → 이때는 allowedOrigins 에 "*" 를 쓸 수 없어서 주소를 정확히 적음 (application.properties 의 app.cors.allowed-origins)
@Configuration
public class CORSConfig implements WebMvcConfigurer {

	private final String[] origins;

	public CORSConfig(@Value("${app.cors.allowed-origins:https://www.nextlife.now,http://localhost:5173}") String[] origins) {
		this.origins = origins;
	}

	@Override
	public void addCorsMappings(CorsRegistry registry) {
		registry.addMapping("/**")
				.allowedOrigins(origins)
				.allowedMethods("*")
				.allowedHeaders("*")
				.allowCredentials(true);
	}
}
