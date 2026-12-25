package com.aermini.report.listeners;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

import com.aermini.report.AerReport;
import com.aermini.report.events.PatrolTeleportEvent;
import com.aermini.report.events.ReportPunishEvent;
import com.aermini.report.events.ReportSubmitEvent;
import com.aermini.report.gui.GUIManager;
import com.aermini.report.managers.BungeeManager;
import com.aermini.report.managers.ConfigManager;
import com.aermini.report.managers.ConfigManager.MenuConfig;
import com.aermini.report.managers.ConfigManager.ReasonConfig;
import com.aermini.report.managers.ReportManager;
import com.aermini.report.managers.ReportTargetResolver;
import com.aermini.report.models.ReportRecord;
import com.aermini.report.models.ReportSubmission;
import com.aermini.report.models.ReportTarget;
import com.aermini.report.utils.GUIUtils;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;

public class GUIListener implements Listener {
    private final AerReport plugin;
    private final GUIManager guiManager;
    private final ReportManager reportManager;
    private final ConfigManager configManager;

    public GUIListener(AerReport plugin) {
        this.plugin = plugin;
        this.guiManager = plugin.getGUIManager();
        this.reportManager = plugin.getReportManager();
        this.configManager = plugin.getConfigManager();
        plugin.getBungeeManager().registerMessageHandler((msgType, args) -> {
            if (msgType.equals(BungeeManager.MSG_REPORT_ALERT) && args.length >= 5) {
                // reportedName, reason, server, reportId, notifyTime
                final long notifyTime = Long.parseLong(args[4]);
                final int reportId = Integer.parseInt(args[3]);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    notifyLocalStaff(args[0], args[1], args[2], notifyTime, reportId);
                });
            }
        });
    }

    private boolean isAerReportGUI(String title) {
        if (title == null) return false;
        MenuConfig reportsConfig = configManager.getMenuConfig("reports");
        MenuConfig reportConfig = configManager.getMenuConfig("report");
        MenuConfig panelConfig = configManager.getMenuConfig("panel");
        if (reportsConfig != null && title.equals(reportsConfig.getTitle())) return true;
        if (reportConfig != null && title.equals(reportConfig.getTitle())) return true;
        if (panelConfig != null && title.equals(panelConfig.getTitle())) return true;
        if (title.equals("选择玩家处罚")) return true;
        if (title.startsWith("处罚玩家 ")) return true;
        if (title.equals("§c§l确认完全重置数据")) return true;
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player)) return;
        String title = event.getView().getTitle();
        if (isAerReportGUI(title)) event.setCancelled(false);
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player)) return;
        Player player = (Player) event.getPlayer();
        guiManager.closeDirectMenu(player, event.getInventory());
        guiManager.closeAdminMenu(player, event.getInventory());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) return;
        Player player = (Player) event.getWhoClicked();
        String title = event.getView().getTitle();
        Inventory top = event.getView().getTopInventory();
        boolean admin = guiManager.isAdminMenu(player, top);
        boolean panel = guiManager.isPanelMenu(player, top);
        if (!admin && !panel && !isAerReportGUI(title)) return;
        event.setCancelled(true); // 先取消, 空格子/双击收集/放入物品也不放行
        Inventory inv = event.getClickedInventory();
        if (inv == null || event.getRawSlot() < 0 || event.getRawSlot() >= event.getView().getTopInventory().getSize()) return;
        ItemStack item = event.getCurrentItem();
        if (item == null || item.getType() == Material.AIR) return;
        if (admin || panel) {
            ClickType click = event.getClick();
            if (click != ClickType.LEFT && click != ClickType.RIGHT) return;
            if (panel) handlePanelClick(player, top, click, event.getRawSlot());
            else handleAdminClick(player, top, item, click, event.getRawSlot());
            return;
        }
        if (title.equals(configManager.getMenuConfig("reports").getTitle())) {
            handleReportsClick(player, item, event.getClick(), event.getRawSlot());
            return;
        }
        if (title.equals(configManager.getMenuConfig("report").getTitle())) {
            handleReportReasonClick(player, item, event.getRawSlot());
            return;
        }
        if (title.equals("选择玩家处罚")) {
            handlePunishSelectClick(player, item, event.getRawSlot());
            return;
        }
        if (title.equals("§c§l确认完全重置数据")) {
            handleFullResetConfirmClick(player, item, event.getRawSlot());
            return;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) return;
        Player player = (Player) event.getWhoClicked();
        if (guiManager.isAdminMenu(player, event.getView().getTopInventory())
                || isAerReportGUI(event.getView().getTitle())) event.setCancelled(true);
    }

    private void handleReportsClick(Player player, ItemStack item, ClickType clickType, int rawSlot) {
        MenuConfig menuConfig = configManager.getMenuConfig("reports");
        if (isClickInSlot(rawSlot, menuConfig, "close")) {
            player.closeInventory();
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "prev")) {
            int page = reportManager.getPlayerPage(player.getUniqueId());
            if (page > 1) guiManager.openReportsGUI(player, page - 1);
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "next")) {
            int page = reportManager.getPlayerPage(player.getUniqueId());
            guiManager.openReportsGUI(player, page + 1);
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "player") && item.getType() == Material.SKULL_ITEM) {
            SkullMeta meta = (SkullMeta) item.getItemMeta();
            if (meta != null && meta.getDisplayName() != null) {
                String displayName = ChatColor.stripColor(meta.getDisplayName());
                if (displayName != null && !displayName.isEmpty()) {
                    guiManager.selectReportMenuTarget(player, displayName);
                }
            }
        }
    }

    private void handleReportReasonClick(Player player, ItemStack item, int slot) {
        MenuConfig menuConfig = configManager.getMenuConfig("report");
        if (isInSlot(item, menuConfig, "close")) {
            player.closeInventory();
            return;
        }
        List<Integer> reasonSlots = menuConfig.getSlots("reasons");
        if (!reasonSlots.contains(slot)) return;
        String reasonName = ChatColor.stripColor(item.getItemMeta().getDisplayName());
        ReasonConfig reason = findReasonByName(reasonName);
        if (reason != null) {
            ReportTarget selected = guiManager.removeSelectedPlayer(player.getUniqueId());
            player.closeInventory();
            if (selected == null) return;
            guiManager.getTargetResolver().resolve(player, selected.getName(), selected.getUuid(), false,
                    target -> submitReport(player, target, reason));
        }
    }

    private void submitReport(Player player, ReportTarget target, ReasonConfig reason) {
        if (!player.hasPermission("aerreport.use")) {
            player.sendMessage(configManager.getMessage("common.no-permission"));
            return;
        }
        ReportSubmission submission = reportManager.captureReport(player, target);
        UUID reporterId = submission.getReporterUuid();
        plugin.getDatabaseManager().asyncRun(() -> {
            if (reportManager.isInCooldownGlobal(reporterId)) {
                sendMessage(player, configManager.getMessage("cooldown"));
                return;
            }
            Map<String, String> placeholders = new HashMap<>();
            placeholders.put("player", target.getName());
            if (!reportManager.canReport(reporterId.toString(), target.getUuid().toString())) {
                sendMessage(player, configManager.getMessage("max-repeat", placeholders));
                return;
            }
            String messages = "chat".equals(reason.getType()) ? plugin.getChatManager().getRecentMessages(target) : "";
            int reportId = reportManager.createReport(submission, reason.getId(), reason.getName(),
                    reason.getType(), messages);
            if (reportId <= 0) {
                sendMessage(player, configManager.getMessage("gui.process-fail"));
                return;
            }
            reportManager.setCooldown(reporterId);
            reportManager.incrementReportCount(reporterId, submission.getReporterName());
            reportManager.incrementReportedCount(target.getUuid(), target.getName());
            placeholders.put("reportID", String.valueOf(reportId));
            Bukkit.getScheduler().runTask(plugin, () -> {
                plugin.getServer().getPluginManager().callEvent(new ReportSubmitEvent(reportId, submission,
                        reason.getType(), reason.getId(), reason.getName()));
                if (player.isOnline()) player.sendMessage(configManager.getMessage("report", placeholders));
                notifyStaff(target.getName(), reason.getName(), target.getServer(), reportId);
            });
        });
    }

    private void sendMessage(Player player, String message) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) player.sendMessage(message);
        });
    }

    private void handlePunishSelectClick(Player player, ItemStack item, int rawSlot) {
        if (!ReportTargetResolver.canPunish(player)) {
            player.closeInventory();
            return;
        }
        MenuConfig menuConfig = configManager.getMenuConfig("reports");
        if (isClickInSlot(rawSlot, menuConfig, "close")) {
            player.closeInventory();
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "prev")) {
            int page = reportManager.getPlayerPage(player.getUniqueId());
            if (page > 1) {
                guiManager.openPunishSelectGUI(player, page - 1);
            }
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "next")) {
            int page = reportManager.getPlayerPage(player.getUniqueId());
            guiManager.openPunishSelectGUI(player, page + 1);
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "player") && item.getType() == Material.SKULL_ITEM) {
            SkullMeta meta = (SkullMeta) item.getItemMeta();
            if (meta != null && meta.getDisplayName() != null) {
                String displayName = ChatColor.stripColor(meta.getDisplayName());
                if (displayName != null && !displayName.isEmpty()) {
                    guiManager.openDirectPunishment(player, displayName);
                }
            }
        }
    }

    private void handlePanelClick(Player player, Inventory top, ClickType clickType, int rawSlot) {
        if (!player.hasPermission("aerreport.staff.main")) {
            player.closeInventory();
            return;
        }
        MenuConfig menuConfig = configManager.getMenuConfig("panel");
        if (isClickInSlot(rawSlot, menuConfig, "close")) {
            player.closeInventory();
            return;
        }
        boolean patrolling = plugin.getVolunteerManager().isPatrolling(player.getUniqueId());
        if (patrolling) {
            if (isClickInSlot(rawSlot, menuConfig, "volun_off")) {
                plugin.getVolunteerManager().exitPatrol(player);
                guiManager.openPanelGUI(player, 1);
                return;
            }
        } else {
            if (isClickInSlot(rawSlot, menuConfig, "volun_on")) {
                plugin.getVolunteerManager().enterPatrol(player);
                guiManager.openPanelGUI(player, 1);
                return;
            }
        }
        if (isClickInSlot(rawSlot, menuConfig, "behaviour")) {
            guiManager.openPanelGUI(player, 1, "behaviour");
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "chat")) {
            guiManager.openPanelGUI(player, 1, "chat");
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "backindex")) {
            guiManager.openPanelGUI(player, 1);
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "prev")) {
            int page = reportManager.getStaffPage(player.getUniqueId());
            if (page > 1) guiManager.openPanelGUI(player, page - 1);
            return;
        }
        if (isClickInSlot(rawSlot, menuConfig, "next")) {
            int page = reportManager.getStaffPage(player.getUniqueId());
            guiManager.openPanelGUI(player, page + 1);
            return;
        }
        ReportRecord cached = guiManager.getPanelReport(player, top, rawSlot);
        if (cached != null) plugin.getTrackingManager().select(player, cached, clickType == ClickType.RIGHT);
    }

    private void handleAdminClick(Player player, Inventory top, ItemStack item, ClickType clickType, int slot) {
        boolean tracked = guiManager.isTrackedMenu(player, top);
        MenuConfig menuConfig = configManager.getMenuConfig(tracked ? "admin_track" : "admin");
        ReportRecord record = reportManager.getSelectedReport(player.getUniqueId());
        if (!guiManager.canManage(player, record)) {
            player.closeInventory();
            return;
        }
        if (tracked) {
            if (isClickInSlot(slot, menuConfig, "release")) {
                plugin.getTrackingManager().release(player, record);
                return;
            }
            if (isClickInSlot(slot, menuConfig, menuConfig.trackKey(record.isAutoFollow()))) {
                plugin.getTrackingManager().toggle(player, record, !record.isAutoFollow(), top);
                return;
            }
            boolean patrol = plugin.isPatrolling(player.getUniqueId());
            if (isClickInSlot(slot, menuConfig, patrol ? "volun_off" : "volun_on")) {
                if (patrol) {
                    if (record.isAutoFollow()) plugin.getTrackingManager().toggle(player, record, false, top);
                    plugin.getVolunteerManager().exitPatrol(player);
                    player.closeInventory();
                } else {
                    plugin.getVolunteerManager().enterPatrol(player);
                    plugin.getTrackingManager().openDefault(player);
                }
                return;
            }
        }
        if (isClickInSlot(slot, menuConfig, "close")) {
            player.closeInventory();
            return;
        }
        if (isClickInSlot(slot, menuConfig, "exit")) {
            player.sendMessage(configManager.getMessage("gui.cancel-process"));
            guiManager.openPanelGUI(player, 1);
            return;
        }
        if (isClickInSlot(slot, menuConfig, "cancel")) {
            if (record.getId() <= 0 || !player.hasPermission("aerreport.staff.main")) {
                player.sendMessage(configManager.getMessage("common.no-permission"));
                return;
            }
            // 合并举报后, 直接把当前合并组(同 reported+type)判定为虚假举报
            final String staffUuid = player.getUniqueId().toString();
            final String staffName = player.getName();
            guiManager.detachDirectMenu(player.getUniqueId());
            player.closeInventory();
            plugin.getTrackingManager().invalidateMove(player, record);
            reportManager.claimForFake(record.getId(), record.getReportedUuid(), record.getReportType(), staffUuid, staffName, claimed -> {
                if (!claimed) {
                    player.sendMessage(configManager.getMessage("gui.report-already-processed"));
                    return;
                }
                plugin.getTrackingManager().complete(player, record);
                reportManager.finishFake(record.getId(), staffUuid, staffName, ok -> {
                    if (!ok) {
                        player.sendMessage(configManager.getMessage("gui.process-fail"));
                        return;
                    }
                    player.sendMessage(configManager.getMessage("gui.fake-report-batch"));
                    plugin.getVolunteerManager().restoreAfterProcess(player);
                });
            });
            return;
        }
        // teleport: 传送到被举报者实时位置(复用右键传送逻辑)
        if (isClickInSlot(slot, menuConfig, "teleport")) {
            handleTeleportClick(player, record, false, ClickType.RIGHT);
            return;
        }
        if (isClickInSlot(slot, menuConfig, "ban365")) {
            punish(player, record, "ban365");
            return;
        }
        if (isClickInSlot(slot, menuConfig, "ban14")) {
            punish(player, record, "ban14");
            return;
        }
        // report_player/reported_player 物品左/右键传送, 注释配置后 slot=-1 自动不进
        if (isClickInSlot(slot, menuConfig, "report_player")) {
            handleTeleportClick(player, record, true, clickType);
            return;
        }
        if (isClickInSlot(slot, menuConfig, "reported_player")) {
            handleTeleportClick(player, record, false, clickType);
            return;
        }
        List<Integer> reasonSlots = menuConfig.getSlots("reasons");
        if (reasonSlots != null && reasonSlots.contains(slot)) {
            String reasonName = ChatColor.stripColor(item.getItemMeta().getDisplayName());
            ReasonConfig reason = findReasonByName(reasonName);
            if (reason != null) {
                punish(player, record, reason.getId());
            } else {
                player.sendMessage(configManager.getMessage("gui.reason-not-found"));
            }
        }
    }

    private void handleTeleportClick(Player player, ReportRecord record, boolean isReporter, ClickType clickType) {
        if (!plugin.getVolunteerManager().isPatrolling(player.getUniqueId())) {
            player.sendMessage(configManager.getMessage("gui.need-patrol"));
            return;
        }
        String targetUuid = isReporter ? record.getReporterUuid() : record.getReportedUuid();
        String targetName = isReporter ? record.getReporterName() : record.getReportedName();
        String currentServer = plugin.getServerName();
        Map<String, String> placeholders = new HashMap<>();
        placeholders.put("name", targetName);
        placeholders.put("type", isReporter? "举报者":"被举报者");
        if (clickType == ClickType.LEFT) {
            String targetServer = record.getServer();
            double x, y, z;
            String world;
            if (isReporter) {
                // 举报者
                x = record.getServerX();
                y = record.getServerY();
                z = record.getServerZ();
                world = record.getServerWorld();
                if (world == null || world.isEmpty()) {
                    player.sendMessage(configManager.getMessage("teleport.reporter-no-position"));
                    return;
                }
            } else {
                // 被举报者
                x = record.getReportedX();
                y = record.getReportedY();
                z = record.getReportedZ();
                world = record.getReportedWorld();
                if (world == null || world.isEmpty() || (x == 0 && y == 0 && z == 0)) {
                    player.sendMessage(configManager.getMessage("teleport.reported-no-position"));
                    return;
                }
            }
            if (!currentServer.equals("unknown")) plugin.getVolunteerManager().enterObserverMode(player, currentServer);
            boolean isSameServer = currentServer.equals(targetServer);
            plugin.getTeleportManager().createTeleportRequest(
                    player.getUniqueId().toString(),
                    targetUuid,
                    targetName,
                    targetServer,
                    x, y, z, world,
                    "report_time",
                    isSameServer,
                    () -> {
                        if (!player.isOnline()) return;
                        if (isSameServer) {
                            plugin.getTeleportManager().processTeleportRequest(player);
                        } else {
                            plugin.getBungeeManager().sendToServer(player, targetServer);
                        }
                    }
            );
            String messagePath = isReporter ? "teleport.to-reporter-time" : "teleport.to-reported-time";
            player.sendMessage(configManager.getMessage(messagePath, placeholders));
        }
        else if (clickType == ClickType.RIGHT) {
            if (!currentServer.equals("unknown")) plugin.getVolunteerManager().enterObserverMode(player, currentServer);
            UUID targetId = UUID.fromString(targetUuid);
            if (teleportIfLocal(player, targetId, placeholders)) return;
            // 刚离开本服时，旧缓存不能用于发起到本服的 Connect。
            String cachedServer = guiManager.getCachedPlayerServer(targetUuid);
            if (cachedServer != null && !cachedServer.equalsIgnoreCase(currentServer)) {
                handleCrossServerTeleport(player, targetUuid, targetName, cachedServer, placeholders);
                return;
            }
            plugin.getPlayerDataManager().getPlayerServer(targetId, server -> {
                if (!player.isOnline() || !plugin.isPatrolling(player.getUniqueId())) return;
                if (teleportIfLocal(player, targetId, placeholders)) return;
                if (server == null || server.equalsIgnoreCase(plugin.getServerName())) {
                    player.sendMessage(configManager.getMessage("teleport.player-not-found"));
                    return;
                }
                handleCrossServerTeleport(player, targetUuid, targetName, server, placeholders);
            });
        }
    }

    private boolean teleportIfLocal(Player player, UUID targetId, Map<String, String> placeholders) {
        Player target = Bukkit.getPlayer(targetId);
        if (target == null || !target.isOnline()) return false;
        plugin.getTeleportManager().saveAndSetSpectatorMode(player);
        boolean sent = player.teleport(target.getLocation());
        if (sent) {
            plugin.getServer().getPluginManager().callEvent(
                    new PatrolTeleportEvent(player, targetId, PatrolTeleportEvent.Cause.CURRENT));
        }
        player.sendMessage(configManager.getMessage(sent ? "teleport.to-player-current" : "teleport.fail", placeholders));
        return true;
    }

    private void handleCrossServerTeleport(Player player, String targetUuid, String targetName,
                                            String server, Map<String, String> placeholders) {
        plugin.getTeleportManager().createTeleportRequest(
                player.getUniqueId().toString(),
                targetUuid,
                targetName,
                server,
                0, 0, 0, "world",
                "current",
                false,
                () -> {
                    if (!player.isOnline() || !plugin.isPatrolling(player.getUniqueId())) return;
                    plugin.getBungeeManager().sendServerInvite(player.getUniqueId(), UUID.fromString(targetUuid), server);
                    plugin.getBungeeManager().sendToServer(player, server);
                }
        );
        placeholders.put("server", server);
        player.sendMessage(configManager.getMessage("teleport.to-player-cross-server", placeholders));
    }

    private void punish(Player player, ReportRecord record, String reasonId) {
        boolean special = "ban365".equals(reasonId) || "ban14".equals(reasonId);
        ReasonConfig reason = special ? null : configManager.getReason(reasonId);
        if (!special && reason == null) {
            player.sendMessage(configManager.getMessage("gui.reason-config-error"));
            player.closeInventory();
            return;
        }
        // 主动关窗不计为 /vtn 放弃处罚；仍需通过在线复核和数据库抢占。
        guiManager.detachDirectMenu(player.getUniqueId());
        player.closeInventory();
        ReportTarget direct = record.getDirectTarget();
        if (direct == null) {
            // /vt 仍可以处理玩家已下线的历史举报。
            claimAndPunish(player, record, reasonId, reason);
            return;
        }
        guiManager.getTargetResolver().resolve(player, direct.getName(), direct.getUuid(), true, current -> {
            if (reportManager.getSelectedReport(player.getUniqueId()) != record) return;
            if (!supportsPunishment(current, reason)) {
                player.sendMessage(configManager.getMessage("remote-punish-unsupported"));
                return;
            }
            record.setDirectTarget(current);
            if (record.getId() > 0) {
                claimAndPunish(player, record, reasonId, reason);
                return;
            }
            ReportSubmission submission = reportManager.captureReport(player, current);
            plugin.getDatabaseManager().asyncRun(() -> {
                // 预览期间可能收到同一玩家的新举报，优先使用已有工单。
                ReportRecord pending = reportManager.getPendingReportByReported(record.getReportedUuid());
                if (pending == null) {
                    int id = reportManager.createReport(submission, record.getReasonId(), record.getReasonName(),
                            record.getReportType(), plugin.getChatManager().getRecentMessages(current));
                    if (id > 0) pending = reportManager.getReport(id);
                }
                ReportRecord selected = pending;
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!guiManager.canManage(player, record)) return;
                    if (selected == null) {
                        player.sendMessage(configManager.getMessage("gui.process-fail"));
                        return;
                    }
                    selected.setDirectTarget(current);
                    claimAndPunish(player, selected, reasonId, reason);
                });
            });
        });
    }

    private boolean supportsPunishment(ReportTarget target, ReasonConfig reason) {
        return target.getServer().equals(plugin.getServerName()) || reason == null
                || (!reason.getPunish().isEmpty() && reason.getPunish().stream()
                        .allMatch(GUIListener::isConsole));
    }

    private void claimAndPunish(Player player, ReportRecord record, String reasonId, ReasonConfig reason) {
        String staffUuid = player.getUniqueId().toString();
        String staffName = player.getName();
        plugin.getTrackingManager().invalidateMove(player, record);
        reportManager.claimForProcess(record.getId(), record.getReportedUuid(), record.getReportType(),
                staffUuid, staffName, claimed -> {
            if (!claimed) {
                if (player.isOnline()) {
                    player.sendMessage(configManager.getMessage("gui.report-already-processed"));
                    guiManager.openPanelGUI(player, 1);
                }
                return;
            }
            if (!guiManager.canManage(player, record)) {
                rollback(player, record);
                return;
            }
            if (record.getDirectTarget() == null) {
                executeClaim(player, record, reasonId, reason);
                return;
            }
            // 数据库排队和抢占期间玩家可能换服、下线或换号。
            guiManager.getTargetResolver().verifyDirect(player, record.getDirectTarget(), target -> {
                if (target == null || !supportsPunishment(target, reason)) {
                    rollback(player, record);
                    if (player.isOnline()) player.sendMessage(configManager.getMessage(
                            target == null ? "player_offline" : "remote-punish-unsupported"));
                    return;
                }
                record.setDirectTarget(target);
                executeClaim(player, record, reasonId, reason);
            });
        });
    }

    private void rollback(Player player, ReportRecord record) {
        reportManager.releaseProcessClaim(record.getId(), player.getUniqueId().toString());
        // 同一数据库队列先回滚再读取。等命令结果期间，心跳可能因临时 processed 状态而中断。
        if (record.isProcessing()) plugin.getTrackingManager().restore(player, false);
    }

    private void executeClaim(Player player, ReportRecord record, String reasonId, ReasonConfig reason) {
        if (!guiManager.canManage(player, record)) {
            rollback(player, record);
            return;
        }
        Player local = Bukkit.getPlayer(UUID.fromString(record.getReportedUuid()));
        boolean canRunPlayerCommand = local != null && local.isOnline();
        boolean ban = reason == null || reason.getPunish().stream()
                .anyMatch(action -> ConfigManager.isBanCommand(action)
                        && (canRunPlayerCommand || isConsole(action)));
        String reasonName = reason != null ? reason.getName()
                : "ban365".equals(reasonId) ? "封禁365天" : "封禁14天";
        ReportPunishEvent event = new ReportPunishEvent(player, record, reasonId, reasonName, ban);
        plugin.getServer().getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            if (event.isDirect() && !record.isProcessing() && "volunteer".equals(record.getReasonId())) {
                reportManager.releaseProcessClaim(record.getId(), player.getUniqueId().toString(), true);
            } else {
                rollback(player, record);
            }
            if (player.isOnline()) player.sendMessage(configManager.getMessage("gui.cancel-process"));
            return;
        }
        if (!guiManager.canManage(player, record)) {
            rollback(player, record);
            return;
        }
        if (!ban) {
            dispatchClaim(player, record, reasonId, reasonName, reason);
            return;
        }
        plugin.getBanBroadcastManager().beforeBan(player, record, sent -> {
            if (!sent || !guiManager.canManage(player, record)) {
                rollback(player, record);
                if (player.isOnline()) player.sendMessage(configManager.getMessage("gui.ban-broadcast-failed"));
                return;
            }
            dispatchClaim(player, record, reasonId, reasonName, reason);
        });
    }

    private void dispatchClaim(Player player, ReportRecord record, String reasonId, String reasonName,
                               ReasonConfig reason) {
        String staffUuid = player.getUniqueId().toString();
        String staffName = player.getName();
        boolean executed = false;
        try {
            if (reason == null) {
                String duration = "ban365".equals(reasonId) ? "365d" : "14d";
                executed = Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                        "ban " + record.getReportedName() + " " + duration + " volunteer:behaviour");
            } else {
                executed = executePunish(record, reason);
            }
        } catch (Exception e) {
            plugin.getLogger().warning("处理举报时执行处罚失败 -> " + e.getMessage());
        }
        if (!executed) {
            rollback(player, record);
            player.sendMessage(configManager.getMessage("gui.process-fail"));
            return;
        }
        plugin.getTrackingManager().complete(player, record);
        reportManager.finishProcess(record.getId(), staffUuid, staffName, reasonId, reasonName, ok -> {
            if (!player.isOnline()) return;
            if (!ok) {
                player.sendMessage(configManager.getMessage("gui.process-fail"));
                return;
            }
            Map<String, String> placeholders = new HashMap<>();
            placeholders.put("reportID", String.valueOf(record.getId()));
            placeholders.put("realReason", reasonName);
            player.sendMessage(configManager.getMessage("process", placeholders));
            plugin.getVolunteerManager().restoreAfterProcess(player);
            if (!player.hasPermission("aerreport.staff.main")) return;
            plugin.getDatabaseManager().asyncRun(() -> {
                int remaining = reportManager.getPendingReportCount();
                if (remaining > 0) Bukkit.getScheduler().runTask(plugin, () -> {
                    if (player.isOnline()) guiManager.openPanelGUI(player, 1);
                });
            });
        });
    }

    private static boolean isConsole(String action) {
        String command = action.trim();
        int end = "[CONSOLE]".length();
        return command.length() > end && command.regionMatches(true, 0, "[CONSOLE]", 0, end)
                && Character.isWhitespace(command.charAt(end));
    }

    private boolean executePunish(ReportRecord record, ReasonConfig reason) {
        String reportedName = record.getReportedName();
        Player reported = Bukkit.getPlayer(UUID.fromString(record.getReportedUuid()));
        boolean executed = false;
        boolean includesBan = false;
        boolean banned = false;
        for (String action : reason.getPunish()) {
            boolean ban = ConfigManager.isBanCommand(action);
            includesBan |= ban;
            String cmd = action.trim().replace("{reported}", reportedName);
            try {
                boolean ok = dispatchAction(cmd, reported);
                executed |= ok;
                if (ban) banned |= ok;
            } catch (Exception e) {
                plugin.getLogger().warning("执行处罚命令失败 -> " + cmd + " : " + e.getMessage());
            }
        }
        // 附加的提示、日志等动作成功，不能替代封禁命令本身的派发结果。
        return includesBan ? banned : executed;
    }

    private boolean dispatchAction(String cmd, Player reported) {
        int end = cmd.indexOf(']');
        if (end < 0 || end + 1 >= cmd.length() || !Character.isWhitespace(cmd.charAt(end + 1))) return false;
        String action = cmd.substring(0, end + 1);
        String value = cmd.substring(end + 1).trim();
        String command = value.startsWith("/") ? value.substring(1) : value;
        if ("[CONSOLE]".equalsIgnoreCase(action)) {
            return Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
        }
        if (reported == null || !reported.isOnline()) return false;
        if ("[COMMAND]".equalsIgnoreCase(action)) {
            boolean wasOp = reported.isOp();
            try {
                reported.setOp(true);
                return reported.performCommand(command);
            } finally {
                reported.setOp(wasOp);
            }
        }
        if ("[CMD]".equalsIgnoreCase(action)) return reported.performCommand(command);
        if ("[MESSAGE]".equalsIgnoreCase(action)) {
            reported.sendMessage(ChatColor.translateAlternateColorCodes('&', value));
            return true;
        }
        return false;
    }

    private void notifyStaff(String reportedName, String reason, String server, int reportId) {
        long notifyTime = System.currentTimeMillis();

        Map<String, String> placeholders = new HashMap<>();
        placeholders.put("reported", reportedName);
        placeholders.put("reason", reason);
        placeholders.put("server", server);
        String message = configManager.getMessage("alert", placeholders);
        plugin.getPlayerDataManager().notifyStaff("aerreport.staff.alert", message);
    }

    private void notifyLocalStaff(String reportedName, String reason, String server, long notifyTime, int reportId) {
        Map<String, String> placeholders = new HashMap<>();
        placeholders.put("reported", reportedName);
        placeholders.put("reason", reason);
        placeholders.put("server", server);
        String message = configManager.getMessage("alert", placeholders);
        TextComponent clickableMessage = new TextComponent(message);
        clickableMessage.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND,
                "/volunteer"));
        clickableMessage.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new TextComponent[]{new TextComponent("§7点击打开举报处理面板")}));
        long notifyThreshold = configManager.getConfig().getLong("settings.notify-threshold", 1000);
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.hasPermission("aerreport.staff.alert")) {
                long joinTime = plugin.getPlayerDataManager().getPlayerJoinTime(p.getName());
                if (joinTime > 0 && joinTime > notifyTime) {
                    long diff = joinTime - notifyTime;
                    if (diff < notifyThreshold) p.spigot().sendMessage(clickableMessage);
                } else {
                    p.spigot().sendMessage(clickableMessage);
                }
            }
        }
    }

    private boolean isInSlot(ItemStack item, MenuConfig menuConfig, String itemName) {
        if (item == null || item.getType() == Material.AIR) return false;
        String configItem = menuConfig.getItem(itemName);
        if (configItem == null) return false;
        Material expectedMaterial = GUIUtils.parseMaterial(configItem);
        return item.getType() == expectedMaterial;
    }
    
    private boolean isClickInSlot(int rawSlot, MenuConfig menuConfig, String itemName) {
        List<Integer> slots = menuConfig.getSlots(itemName);
        return slots != null && slots.contains(rawSlot);
    }

    private ReasonConfig findReasonByName(String name) {
        for (ReasonConfig reason : configManager.getReasons().values()) {
            if (reason.getName().equals(name)) return reason;
        }
        return null;
    }
    
    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        guiManager.detachDirectMenu(event.getPlayer().getUniqueId());
    }
    private void handleFullResetConfirmClick(Player player, ItemStack item, int rawSlot) {
        if (rawSlot == 14 || rawSlot == 15 || rawSlot == 24) {
            // cancel
            player.closeInventory();
            player.sendMessage(configManager.getMessage("admin.fullreset-cancelled"));
            return;
        }
        if (rawSlot == 11 || rawSlot == 12 || rawSlot == 20) {
            // confirm
            player.closeInventory();
            reportManager.asyncFullResetAllData(player);
            return;
        }
    }
}
