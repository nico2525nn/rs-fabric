package net.minecraft.server.dedicated;

public final class ServerPropertiesHandler extends AbstractPropertiesHandler {
    public final String levelName;

    public ServerPropertiesHandler(java.util.Properties properties) {
        super(properties);
        this.levelName = properties.getProperty("level-name");
    }
}
