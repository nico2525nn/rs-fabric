package net.minecraft.server.dedicated;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;

/** Fixture whose loadProperties call sites are rewritten by the production transformer. */
public class AbstractPropertiesHandler {
    protected final Properties properties;

    public AbstractPropertiesHandler(Properties properties) {
        this.properties = properties;
    }

    public static Properties loadProperties(Path path) throws IOException {
        byte[] raw;
        try (InputStream input = Files.newInputStream(path)) {
            raw = input.readAllBytes();
        }

        Properties loaded = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.ISO_8859_1)) {
            loaded.load(reader);
        }
        if (!Arrays.equals(raw, Files.readAllBytes(path))) {
            throw new IOException("fixture properties input changed while Minecraft loaded it");
        }
        return loaded;
    }

    public Properties rsfabric$getProperties() {
        return properties;
    }
}
