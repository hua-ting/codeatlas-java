package dev.codeatlas.config;

import java.nio.file.Path;

import org.springframework.boot.context.properties.ConfigurationPropertiesBinding;
import org.springframework.core.convert.converter.Converter;
import org.springframework.stereotype.Component;

@Component
@ConfigurationPropertiesBinding
public class FileSystemPathConverter implements Converter<String, Path> {

    @Override
    public Path convert(String source) {
        return Path.of(source).normalize();
    }
}