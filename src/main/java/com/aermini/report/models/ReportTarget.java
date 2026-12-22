package com.aermini.report.models;

import java.util.UUID;

/** 在线查询得到的玩家身份及所在子服。 */
public final class ReportTarget {
    private final UUID uuid;
    private final String name;
    private final String server;

    public ReportTarget(UUID uuid, String name, String server) {
        this.uuid = uuid;
        this.name = name;
        this.server = server;
    }

    public UUID getUuid() { return uuid; }
    public String getName() { return name; }
    public String getServer() { return server; }
}
