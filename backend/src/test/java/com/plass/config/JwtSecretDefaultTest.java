package com.plass.config;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.FileSystemResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** An unset JWT_SECRET must reach the validation and stop startup, not fall back to a built-in key. */
class JwtSecretDefaultTest {

    @Test
    void anUnsetJwtSecretInTheMainApplicationYmlIsRejectedAsNotSet() throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        new YamlPropertySourceLoader().load("application", new FileSystemResource("src/main/resources/application.yml"))
                .forEach(sources::addLast);

        String resolved = new PropertySourcesPropertyResolver(sources).getProperty("app.jwt.secret");

        assertThat(resolved).isEmpty();
        assertThatThrownBy(() -> SecurityConfig.validatedSecret(resolved))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not set");
    }
}
