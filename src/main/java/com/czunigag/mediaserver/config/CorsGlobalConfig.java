package com.czunigag.mediaserver.config;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class CorsGlobalConfig {
  @Bean
  public CorsConfigurationSource corsConfigurationSource() {
    CorsConfiguration cfg = new CorsConfiguration();

    // For dev you don't need cookies; simplest is credentials=false + "*"
    cfg.setAllowCredentials(false);
    cfg.setAllowedOriginPatterns(List.of("*")); // or list specific ones:
    // List.of("http://localhost:5173","http://127.0.0.1:5173",
    //         "http://192.168.*:*","http://191.113.183.143:*")

    cfg.setAllowedMethods(List.of("GET","OPTIONS","HEAD"));
    cfg.setAllowedHeaders(List.of("*"));
    cfg.setExposedHeaders(List.of("Content-Type","Content-Length","Accept-Ranges","Content-Range"));
    cfg.setMaxAge(3600L);

    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", cfg);
    return source;
  }
}
