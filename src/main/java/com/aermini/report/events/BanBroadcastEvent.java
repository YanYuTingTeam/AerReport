package com.aermini.report.events;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

import java.util.Objects;

/**
 * 在目标所在子服核对身份后、实际发送封禁公告前同步触发一次。
 * getPlayer() 为被播报的玩家。此时处罚命令尚未执行，独立通知也会触发此事件。
 */
public final class BanBroadcastEvent extends PlayerEvent {
    public enum Source {
        /** 举报处罚或 /vtn 直接处罚。 */
        PUNISHMENT,
        /** /aerreport notify 独立通知。 */
        NOTIFY
    }

    private static final HandlerList HANDLERS = new HandlerList();
    private final Source source;
    private final Integer reportId;
    private String message;

    public BanBroadcastEvent(Player player, Source source, Integer reportId, String message) {
        super(player);
        this.source = Objects.requireNonNull(source, "source");
        this.reportId = reportId;
        setMessage(message);
    }

    public Source getSource() {
        return source;
    }

    /** 返回本次处罚的工单 ID，独立通知返回 null。 */
    public Integer getReportId() {
        return reportId;
    }

    /** 已替换玩家名和颜色代码的完整多行文本。 */
    public String getMessage() {
        return message;
    }

    /** 设置最终发送的文本，支持 Bukkit 颜色和换行。 */
    public void setMessage(String message) {
        if (message == null || message.isEmpty()) throw new IllegalArgumentException("message");
        this.message = message;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
