package dev.codeatlas.config;

import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "codeatlas")
public record AtlasProperties(List<Path> allowedRoots, Path dataDir, int maxFiles, long maxFileBytes,
                              List<Path> allowedDependencyRoots) {
    public AtlasProperties {
        allowedDependencyRoots = allowedDependencyRoots == null ? List.of() : List.copyOf(allowedDependencyRoots);
    }
}
