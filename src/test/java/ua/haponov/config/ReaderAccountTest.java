package ua.haponov.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Настройка читателя переменными окружения. */
class ReaderAccountTest {

    private final SecurityConfig config = new SecurityConfig();
    private final PasswordEncoder encoder = config.passwordEncoder();

    @Test
    void readerIsCreatedWithThePasswordAsIs() {
        UserDetails reader = users("reader", "p#{1+1}${HOME}").loadUserByUsername("reader");
        assertThat(encoder.matches("p#{1+1}${HOME}", reader.getPassword())).isTrue();
        assertThat(reader.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_READER");
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL, NULL", "'', ''"}, nullValues = "NULL")
    void noReaderByDefault(String username, String password) {
        UserDetailsService users = users(username, password);
        assertThat(users.loadUserByUsername("admin").getAuthorities()).extracting(Object::toString).containsExactly("ROLE_ADMIN");
        assertThatThrownBy(() -> users.loadUserByUsername("reader")).isInstanceOf(UsernameNotFoundException.class);
    }

    @ParameterizedTest
    @CsvSource(value = {"reader, NULL, Set both", "reader, ' ', Set both", "NULL, secret-1, Set both",
            "admin, secret-1, must differ", "ADMIN, secret-1, must differ"}, nullValues = "NULL")
    void wrongSettingsAreRefused(String username, String password, String message) {
        assertThatThrownBy(() -> users(username, password)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(message).hasMessageContaining("APP_READER_USERNAME").hasMessageNotContaining("secret-1");
    }

    private UserDetailsService users(String username, String password) {
        Map<String, Object> variables = new HashMap<>();
        if (username != null) {
            variables.put("APP_READER_USERNAME", username);
        }
        if (password != null) {
            variables.put("APP_READER_PASSWORD", password);
        }
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", variables));
        return config.userDetailsService("admin", "test-password", encoder, environment);
    }
}
