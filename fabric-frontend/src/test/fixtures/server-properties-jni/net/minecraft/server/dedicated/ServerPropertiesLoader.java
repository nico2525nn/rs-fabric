package net.minecraft.server.dedicated;

public final class ServerPropertiesLoader {
    private final ServerPropertiesHandler propertiesHandler;

    public ServerPropertiesLoader(ServerPropertiesHandler propertiesHandler) {
        this.propertiesHandler = propertiesHandler;
    }

    public ServerPropertiesHandler rsfabric$getPropertiesHandler() {
        return propertiesHandler;
    }

    public void store() {
        // The production transformer inserts the receipt immediately before this return.
    }
}
