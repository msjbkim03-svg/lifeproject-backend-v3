package com.example.demo.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

//test
@Configuration
public class CORSConfig implements WebMvcConfigurer{

   @Override
   public void addCorsMappings(CorsRegistry registry) {
      registry.addMapping("/**")
      .allowedOrigins("https://www.nextlife.now", "http://localhost:5173")
      .allowedMethods("*")
      .allowedHeaders("*")
      .exposedHeaders("New-Token");
   }
}