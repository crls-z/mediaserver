package com.czunigag.mediaserver.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Value("${app.hlsOutputDir}") String hlsRoot;

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String location = "file:///" + hlsRoot.replace("\\","/") + "/";
        registry
          .addResourceHandler("/media/**")
          .addResourceLocations(location)
          .setCachePeriod(3600); // cache 1h; 
    }
    
    @Override
    public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
        configurer
            .mediaType("m3u8", MediaType.valueOf("application/vnd.apple.mpegurl"))
            .mediaType("m3u",  MediaType.valueOf("application/vnd.apple.mpegurl"))
            .mediaType("ts",   MediaType.valueOf("video/mp2t"))
            .mediaType("m4s",  MediaType.valueOf("video/iso.segment"))
            .mediaType("vtt",  MediaType.valueOf("text/vtt"));
    }
}
