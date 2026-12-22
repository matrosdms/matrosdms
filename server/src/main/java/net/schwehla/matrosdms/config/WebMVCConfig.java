/*
 * Copyright (c) 2026 Matrosdms
 * This program is dual-licensed under:
 * GNU Affero General Public License (AGPL v3) - Open Source, Copyleft.
 * Commercial License - Proprietary, Closed Source.
 * See the LICENSE file for full details.
 */
package net.schwehla.matrosdms.config;

import java.util.List;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.fasterxml.jackson.databind.ObjectMapper;

@Configuration
public class WebMVCConfig implements WebMvcConfigurer {

	/** The application's mapper (JacksonConfig): ISO dates, no nulls, the visibility rules. */
	private final ObjectMapper objectMapper;

	public WebMVCConfig(ObjectMapper objectMapper) {
		this.objectMapper = objectMapper;
	}

	@Override
	public void configureMessageConverters(List<HttpMessageConverter<?>> converters) {

		// Attention, order is important
		converters.add(new org.springframework.http.converter.ByteArrayHttpMessageConverter());
		converters.add(new org.springframework.http.converter.ResourceHttpMessageConverter());
		converters.add(new org.springframework.http.converter.FormHttpMessageConverter());
		// With the app's mapper: since Spring Framework 7 (Boot 4) this converter is the one that writes
		// JSON, and a bare one wrote dates as arrays ([2026,1,5]) and every null field
		converters.add(new MappingJackson2HttpMessageConverter(objectMapper));
		WebMvcConfigurer.super.configureMessageConverters(converters);
	}
}
