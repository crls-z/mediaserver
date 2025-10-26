package com.czunigag.mediaserver.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class SecurityConfig {

  @Bean
  @Order(0)
  SecurityFilterChain permitAllChain(HttpSecurity http) throws Exception {
    return http
      .securityMatcher("/**")
      .csrf(csrf -> csrf.disable())
      .cors(Customizer.withDefaults())   // ← uses CorsConfigurationSource bean
      .authorizeHttpRequests(a -> a.anyRequest().permitAll())
      .build();
  }
}
