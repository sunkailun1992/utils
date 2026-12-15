package com.kellen.test.containers;

import org.junit.jupiter.api.Test;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.TestcontainersConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class FleetImageNameSubstitutorTest {

    private static final String PREFIX = "registry.example.test:5000/mirror";

    private static FleetImageNameSubstitutor withPrefix(String prefix) {
        return new FleetImageNameSubstitutor(name -> "FLEET_TEST_REGISTRY_PREFIX".equals(name) ? prefix : null);
    }

    @Test
    void unchangedWithoutPrefix() {
        DockerImageName original = DockerImageName.parse("postgres:18.7");

        assertThat(withPrefix(null).apply(original)).isEqualTo(original);
        assertThat(withPrefix("").apply(original)).isEqualTo(original);
        assertThat(withPrefix("  ").apply(original)).isEqualTo(original);
    }

    @Test
    void dockerHubImageGetsPrefix() {
        DockerImageName substituted = withPrefix(PREFIX).apply(DockerImageName.parse("postgres:18.7"));

        assertThat(substituted.asCanonicalNameString()).isEqualTo(PREFIX + "/postgres:18.7");
        substituted.assertValid();
    }

    @Test
    void quayImageDropsRegistryHost() {
        DockerImageName substituted = withPrefix(PREFIX).apply(DockerImageName.parse("quay.io/keycloak/keycloak:26.8.2"));

        assertThat(substituted.asCanonicalNameString()).isEqualTo(PREFIX + "/keycloak/keycloak:26.8.2");
    }

    @Test
    void ryukImageGetsPrefix() {
        DockerImageName substituted = withPrefix(PREFIX).apply(DockerImageName.parse("testcontainers/ryuk:0.14.0"));

        assertThat(substituted.asCanonicalNameString()).isEqualTo(PREFIX + "/testcontainers/ryuk:0.14.0");
    }

    @Test
    void digestIsKept() {
        DockerImageName pinned = TestImages.KEYCLOAK.imageName();

        DockerImageName substituted = withPrefix(PREFIX + "/").apply(pinned);

        assertThat(substituted.asCanonicalNameString()).isEqualTo(PREFIX + "/keycloak/keycloak@" + pinned.getVersionPart());
        substituted.assertValid();
    }

    @Test
    void registeredForTestcontainers() throws IOException {
        Properties properties = new Properties();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("testcontainers.properties")) {
            assertThat(in).isNotNull();
            properties.load(in);
        }

        assertThat(properties.getProperty("image.substitutor")).isEqualTo(FleetImageNameSubstitutor.class.getName());
        assertThat(TestcontainersConfiguration.getInstance().getImageSubstitutorClassName())
                .isEqualTo(FleetImageNameSubstitutor.class.getName());
    }
}
