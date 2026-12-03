package com.plass.seed;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.FileSystemResource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Demo accounts have well-known passwords, so seeding must be opt-in. These checks fail if the default in
 * application.yml flips back to true or the seeder starts matching when the property is missing.
 * They read application.yml on its own (no environment variables, no test overrides), because the
 * integration tests pin app.seed.enabled and could not see the real default.
 */
class DemoSeedingDefaultTest {

    @Test
    void theSeederOnlyRunsWhenSeedingIsExplicitlyEnabled() {
        ConditionalOnProperty condition = DemoDataSeeder.class.getAnnotation(ConditionalOnProperty.class);

        assertThat(condition).isNotNull();
        assertThat(condition.name()).containsExactly("app.seed.enabled");
        assertThat(condition.havingValue()).isEqualTo("true");
        assertThat(condition.matchIfMissing()).isFalse();
    }

    @Test
    void seedingIsOffInApplicationYmlWhenNoEnvironmentVariableIsSet() throws IOException {
        assertThat(mainYml().getProperty("app.seed.enabled")).isEqualTo("false");
    }

    /** The production file by path, so a src/test/resources/application.yml can never replace it. */
    private static PropertySourcesPropertyResolver mainYml() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new FileSystemResource("src/main/resources/application.yml"));
        MutablePropertySources only = new MutablePropertySources();
        sources.forEach(only::addLast);
        return new PropertySourcesPropertyResolver(only);
    }
}
