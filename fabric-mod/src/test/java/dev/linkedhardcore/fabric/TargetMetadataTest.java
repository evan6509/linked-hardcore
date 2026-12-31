package dev.linkedhardcore.fabric;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import net.minecraft.SharedConstants;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TargetMetadataTest {
    private record Requirements(String api, String olderApi, String loader, String olderLoader) {}
    private static final Map<String, Requirements> TARGETS = Map.of(
        "26.2", new Requirements("0.156.0+26.2", "0.155.0+26.2", "0.19.3", "0.19.2"),
        "26.3", new Requirements("0.165.0+26.3", "0.164.0+26.3", "0.19.3", "0.19.2"),
        "26.4", new Requirements("0.169.4+26.4", "0.169.3+26.4", "0.20.1", "0.20.0"),
        "26.4.1", new Requirements("0.170.1+26.4.1", "0.170.0+26.4.1", "0.20.1", "0.20.0")
    );
    private static JsonObject depends;
    private static String target;
    private static Requirements required;

    @BeforeAll
    static void loadBuiltMetadata() throws Exception {
        SharedConstants.tryDetectVersion();
        target = SharedConstants.getCurrentVersion().id();
        required = TARGETS.get(target);
        assertNotNull(required, target);
        try (var stream = TargetMetadataTest.class.getResourceAsStream("/fabric.mod.json")) {
            assertNotNull(stream);
            depends = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
                .getAsJsonObject().getAsJsonObject("depends");
        }
    }

    private boolean accepts(String dependency, String version) throws Exception {
        return VersionPredicate.parse(depends.get(dependency).getAsString()).test(Version.parse(version));
    }

    @Test
    void metadataAcceptsActualMappedMinecraftAndRejectsOtherTargets() throws Exception {
        assertTrue(accepts("minecraft", target));
        for (String other : List.of("26.1", "26.2", "26.3", "26.4", "26.4.1", "26.4.2", "26.5")) {
            if (!other.equals(target)) assertFalse(accepts("minecraft", other), other);
        }
    }

    @Test
    void apiMinimumMatchesCompiledTarget() throws Exception {
        assertEquals(">=" + required.api(), depends.get("fabric-api").getAsString());
        assertTrue(accepts("fabric-api", required.api()));
        assertFalse(accepts("fabric-api", required.olderApi()));
    }

    @Test
    void loaderAndJavaPredicatesEnforceMinimums() throws Exception {
        assertTrue(accepts("fabricloader", required.loader()));
        assertFalse(accepts("fabricloader", required.olderLoader()));
        assertTrue(accepts("java", "25"));
        assertFalse(accepts("java", "24"));
    }
}
