package io.github.xsend.core;

import java.nio.file.Path;
import java.nio.file.Paths;

public final class XsendConfig {
    public Path dataDir;
    public Path receiveDir;
    public String deviceName;
    public int discoveryPort = Protocol.DISCOVERY_PORT;
    public int transferPort = Protocol.TRANSFER_PORT;
    public int webEntryPort = Protocol.WEB_ENTRY_PORT;
    public boolean discoveryEnabled = true;

    public XsendConfig() {}

    public XsendConfig(Path dataDir, Path receiveDir, String deviceName) {
        this.dataDir = dataDir;
        this.receiveDir = receiveDir;
        this.deviceName = deviceName;
    }

    public static XsendConfig forDesktop() {
        String home = System.getProperty("user.home", ".");
        String localAppData = System.getenv("LOCALAPPDATA");
        Path data = localAppData != null && !localAppData.isEmpty()
                ? Paths.get(localAppData, "Xsend")
                : Paths.get(home, ".xsend");
        Path downloads = Paths.get(home, "Downloads", "Xsend");
        String name = System.getenv("COMPUTERNAME");
        if (name == null || name.isEmpty()) name = "Windows PC";
        return new XsendConfig(data, downloads, name);
    }
}
