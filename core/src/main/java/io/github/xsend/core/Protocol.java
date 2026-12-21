package io.github.xsend.core;

public final class Protocol {
    private Protocol() {}

    public static final int VERSION = 1;
    public static final int DISCOVERY_PORT = 49321;
    public static final int TRANSFER_PORT = 49322;
    public static final int WEB_ENTRY_PORT = 5443;

    public static final int KIND_JSON = 0x01;
    public static final int KIND_DATA = 0x02;

    public static final int MAX_CONTROL_FRAME = 4 * 1024 * 1024;
    public static final int MAX_DATA_FRAME = 256 * 1024;
    public static final int MAX_FILES_PER_OFFER = 50_000;
    public static final int MAX_NAME_LENGTH = 128;
    public static final long PAIRING_TIMEOUT_MS = 120_000L;

    public static final String ID_PATTERN = "[A-Za-z0-9_-]{1,64}";
}
