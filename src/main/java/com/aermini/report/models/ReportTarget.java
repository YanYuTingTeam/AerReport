package com.aermini.report.models;

import java.util.UUID;

/** 在线查询得到的玩家身份及所在子服。 */
public final class ReportTarget {
    private final UUID uuid;
    private final String name;
    private final String server;

    private final boolean disconnectPending;

    public ReportTarget(UUID uuid, String name, String server) {
        this(uuid, name, server, false);
    }

    public ReportTarget(UUID uuid, String name, String server, boolean disconnectPending) {
        this.disconnectPending = disconnectPending;
        this.uuid = uuid;
        this.name = name;
        this.server = server;
    }

    public boolean isDisconnectPending() { return disconnectPending; }
    public UUID getUuid() { return uuid; }
    public String getName() { return name; }
    public String getServer() { return server; }
}
