package com.phantom.CodeReviewer;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

@SpringBootApplication
@EnableAsync
@org.springframework.scheduling.annotation.EnableScheduling
public class CodeReviewerApplication {

	public static void main(String[] args) {
		normalizePostgresDatasourceFromEnv();
		SpringApplication.run(CodeReviewerApplication.class, args);
	}

	/**
	 * Normalizes postgres:// or postgresql:// URIs (e.g. Render DATABASE_URL or Neon/Supabase URIs)
	 * into jdbc:postgresql:// properties before Spring Boot initializes HikariCP.
	 */
	static void normalizePostgresDatasourceFromEnv() {
		String rawUrl = System.getenv("SPRING_DATASOURCE_URL");
		if (rawUrl == null || rawUrl.isBlank()) {
			rawUrl = System.getenv("DATABASE_URL");
		}
		if (rawUrl == null || rawUrl.isBlank()) {
			return;
		}
		String trimmed = rawUrl.trim();
		if (trimmed.startsWith("jdbc:")) {
			return;
		}
		if (!trimmed.startsWith("postgres://") && !trimmed.startsWith("postgresql://")) {
			return;
		}

		try {
			URI uri = URI.create(trimmed.replaceFirst("^postgresql://", "postgres://"));
			String host = uri.getHost();
			if (host == null || host.isBlank()) {
				return;
			}
			int port = uri.getPort();
			String path = uri.getRawPath();
			String query = uri.getRawQuery();

			StringBuilder jdbcUrl = new StringBuilder("jdbc:postgresql://").append(host);
			if (port > 0) {
				jdbcUrl.append(':').append(port);
			}
			jdbcUrl.append((path == null || path.isBlank()) ? "/postgres" : path);
			if (query != null && !query.isBlank()) {
				jdbcUrl.append('?').append(query);
			}
			System.setProperty("spring.datasource.url", jdbcUrl.toString());

			String userInfo = uri.getRawUserInfo();
			if (userInfo != null && !userInfo.isBlank()) {
				int colon = userInfo.indexOf(':');
				String user = colon >= 0 ? userInfo.substring(0, colon) : userInfo;
				String pass = colon >= 0 ? userInfo.substring(colon + 1) : "";
				String existingUser = System.getenv("SPRING_DATASOURCE_USERNAME");
				String existingPass = System.getenv("SPRING_DATASOURCE_PASSWORD");
				if ((existingUser == null || existingUser.isBlank()) && !user.isBlank()) {
					System.setProperty("spring.datasource.username", URLDecoder.decode(user, StandardCharsets.UTF_8));
				}
				if ((existingPass == null || existingPass.isBlank()) && !pass.isBlank()) {
					System.setProperty("spring.datasource.password", URLDecoder.decode(pass, StandardCharsets.UTF_8));
				}
			}
		} catch (Exception ignored) {
			// Fall back to standard Spring Boot datasource property binding
		}
	}

}
