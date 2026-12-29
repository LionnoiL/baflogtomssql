package ua.haponov.config;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;

import java.io.IOException;
import java.util.Arrays;

/**
 * Вход обязателен для всего, кроме /actuator/health. В браузере - форма, для API-клиентов - HTTP Basic.
 * Читателю (APP_READER_USERNAME) открыты только адреса из READER_PATHS методом GET, все остальное - администратору:
 * новый адрес сам читателю не откроется.
 * Защита от CSRF включена по умолчанию, поэтому запрос с чужого сайта настройки не изменит.
 */
@Configuration
public class SecurityConfig {

    private static final String ADMIN = "ADMIN";
    private static final String READER = "READER";
    private static final String[] READER_PATHS = {"/api/logs", "/api/dictionaries/**", "/api/bases",
            "/actuator/info"};

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        AntPathRequestMatcher api = new AntPathRequestMatcher("/api/**");
        BasicAuthenticationEntryPoint basic = new BasicAuthenticationEntryPoint();
        basic.setRealmName("Realm");
        return http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(new AntPathRequestMatcher("/actuator/health")).permitAll()
                        .requestMatchers(Arrays.stream(READER_PATHS)
                                .map(path -> new AntPathRequestMatcher(path, HttpMethod.GET.name()))
                                .toArray(AntPathRequestMatcher[]::new)).hasAnyRole(ADMIN, READER)
                        .anyRequest().hasRole(ADMIN))
                .formLogin(form -> form.defaultSuccessUrl("/logs"))
                .httpBasic(b -> b.authenticationEntryPoint((request, response, e) -> {
                    if (api.matches(request)) {
                        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"Realm\"");
                        writeError(response, HttpStatus.UNAUTHORIZED, "Wrong user name or password");
                    } else {
                        basic.commence(request, response, e);
                    }
                }))
                // Для API - код и JSON вместо перехода на страницу входа. Без WWW-Authenticate: иначе после окончания
                // сессии запрос со страницы открывал бы окно входа браузера
                .exceptionHandling(e -> e
                        .defaultAuthenticationEntryPointFor((request, response, cause) ->
                                writeError(response, HttpStatus.UNAUTHORIZED, "Authentication is required"), api)
                        .defaultAccessDeniedHandlerFor((request, response, cause) ->
                                writeError(response, HttpStatus.FORBIDDEN, "Access is denied"), api))
                .build();
    }

    private static void writeError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"" + message + "\"}");
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService(
            @Value("${app.security.username}") String username,
            @Value("${app.security.password}") String password,
            PasswordEncoder encoder,
            ConfigurableEnvironment environment) {
        if (username.isBlank() || password.isBlank()) {
            throw new IllegalStateException("APP_USERNAME and APP_PASSWORD must not be empty");
        }
        InMemoryUserDetailsManager users = new InMemoryUserDetailsManager(
                User.withUsername(username).password(encoder.encode(password)).roles(ADMIN).build());

        String reader = raw(environment, "app.reader.username");
        String readerPassword = raw(environment, "app.reader.password");
        if (reader.isBlank() && readerPassword.isBlank()) {
            return users;
        }
        if (reader.isBlank() || readerPassword.isBlank()) {
            throw new IllegalStateException("Set both APP_READER_USERNAME and APP_READER_PASSWORD or neither of them");
        }
        if (reader.trim().equalsIgnoreCase(username.trim())) { // при входе регистр логина не различается
            throw new IllegalStateException("APP_READER_USERNAME must differ from APP_USERNAME");
        }
        users.createUser(User.withUsername(reader).password(encoder.encode(readerPassword)).roles(READER).build());
        return users;
    }

    /**
     * Значение как есть. @Value вычислил бы в пароле "#{...}", а Environment.getProperty - "${...}".
     * Имя app.reader.password находит и переменную окружения APP_READER_PASSWORD.
     */
    private static String raw(ConfigurableEnvironment environment, String name) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            Object value = source.getProperty(name);
            if (value != null) {
                return value.toString();
            }
        }
        return "";
    }
}
