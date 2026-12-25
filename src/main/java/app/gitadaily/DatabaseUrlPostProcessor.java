package app.gitadaily;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Lets you paste the plain DATABASE_URL that Neon, Render or Supabase gives you
 * (postgres://user:password@host/dbname?sslmode=require) instead of a JDBC URL.
 */
public class DatabaseUrlPostProcessor implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        String raw = env.getProperty("DATABASE_URL");
        if (raw != null) raw = raw.strip();
        if (raw == null || raw.isBlank() || raw.startsWith("jdbc:")) return;
        URI uri = URI.create(raw.replaceFirst("^postgres(ql)?://", "http://"));
        String[] userInfo = uri.getRawUserInfo() == null ? new String[0] : uri.getRawUserInfo().split(":", 2);
        String query = uri.getRawQuery() == null ? "sslmode=require" : uri.getRawQuery().replace("channel_binding=require", "").replaceAll("&&+", "&").replaceAll("^&|&$", "");
        String jdbc = "jdbc:postgresql://" + uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : "") + uri.getRawPath() + (query.isEmpty() ? "" : "?" + query);
        Map<String, Object> props = new HashMap<>();
        props.put("spring.datasource.url", jdbc);
        if (userInfo.length > 0) props.put("spring.datasource.username", decode(userInfo[0]));
        if (userInfo.length > 1) props.put("spring.datasource.password", decode(userInfo[1]));
        env.getPropertySources().addFirst(new MapPropertySource("databaseUrl", props));
    }

    private static String decode(String s) {
        return java.net.URLDecoder.decode(s, java.nio.charset.StandardCharsets.UTF_8);
    }
}
