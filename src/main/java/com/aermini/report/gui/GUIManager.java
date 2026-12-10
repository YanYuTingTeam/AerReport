package com.aermini.report.gui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import com.aermini.report.AerReport;
import com.aermini.report.managers.ConfigManager;
import com.aermini.report.managers.ConfigManager.MenuConfig;
import com.aermini.report.managers.ConfigManager.ReasonConfig;
import com.aermini.report.managers.ReportManager;
import com.aermini.report.models.PlayerInfo;
import com.aermini.report.models.ReportRecord;
import com.aermini.report.utils.GUIUtils;

public class GUIManager {
    private final AerReport plugin;
    private final ConfigManager config;
    private final ReportManager reportManager;
    private final java.util.concurrent.ConcurrentHashMap<java.util.UUID, PlayerInfo> selectedPlayers = new java.util.concurrent.ConcurrentHashMap<>();
    // 防重复点击, 异步查库期间同一玩家的后续点击直接丢弃
    private final java.util.Set<java.util.UUID> openingSet = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentHashMap<UUID, PlayerInfo> openingPunishTargets = new java.util.concurrent.ConcurrentHashMap<>();
    // 面板渲染时缓存当页记录, 点击时不用再查库
    private final java.util.concurrent.ConcurrentHashMap<java.util.UUID, java.util.Map<Integer, ReportRecord>> panelCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, String> playerServerCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> playerServerCacheTime = new java.util.concurrent.ConcurrentHashMap<>();

    public GUIManager(AerReport plugin) {
        this.plugin = plugin;
        this.config = plugin.getConfigManager();
        this.reportManager = plugin.getReportManager();
    }
    
    public void setSelectedPlayer(org.bukkit.entity.Player player, String playerName) {
        plugin.getPlayerDataManager().resolveTarget(player, playerName,
                target -> selectedPlayers.put(player.getUniqueId(), target));
    }
    
    public String getSelectedPlayer(org.bukkit.entity.Player player) {
        PlayerInfo target = selectedPlayers.get(player.getUniqueId());
        return target == null ? null : target.getName();
    }

    public PlayerInfo takeReportTarget(Player player) {
        return selectedPlayers.remove(player.getUniqueId());
    }
    
    public void removeSelectedPlayer(java.util.UUID uuid) {
        selectedPlayers.remove(uuid);
        openingPunishTargets.remove(uuid);
    }

    public boolean startOpening(java.util.UUID uuid) {
        return openingSet.add(uuid);
    }

    public void finishOpening(java.util.UUID uuid) {
        openingSet.remove(uuid);
    }

    public ReportRecord getCachedPanelReport(java.util.UUID viewer, int reportId) {
        java.util.Map<Integer, ReportRecord> cache = panelCache.get(viewer);
        return cache != null ? cache.get(reportId) : null;
    }

    public void removePanelCache(java.util.UUID uuid) {
        panelCache.remove(uuid);
    }

    public String getCachedPlayerServer(String uuid) {
        Long cacheTime = playerServerCacheTime.get(uuid);
        if (cacheTime == null || System.currentTimeMillis() - cacheTime > 10000L) return null;
        return playerServerCache.get(uuid);
    }

    public void putCachedPlayerServer(String uuid, String server) {
        if (server != null) {
            playerServerCache.put(uuid, server);
            playerServerCacheTime.put(uuid, System.currentTimeMillis());
        } else {
            playerServerCache.remove(uuid);
            playerServerCacheTime.remove(uuid);
        }
    }

    public void clearPlayerServerCache(java.util.UUID uuid) {
        if (uuid == null) return;
        playerServerCache.remove(uuid.toString());
        playerServerCacheTime.remove(uuid.toString());
    }

    private String buildOnlineStatus(String name, String currentServer) {
        org.bukkit.entity.Player p = Bukkit.getPlayerExact(name);
        if (p != null && p.isOnline()) return "在线(本服)";
        if (currentServer != null) return "在线(" + currentServer + ")";
        return "离线";
    }

    private int getSlot(MenuConfig menuConfig, String itemName) {
        List<Integer> slots = menuConfig.getSlots(itemName);
        if (slots == null || slots.isEmpty()) return -1;
        return slots.get(0);
    }

    private int pageCount(int itemCount, int pageSize) {
        return itemCount <= 0 || pageSize <= 0 ? 1 : 1 + (itemCount - 1) / pageSize;
    }

    public void openReportsGUI(Player player, int page) {
        plugin.getPlayerDataManager().cancelTargetLookup(player.getUniqueId());
        openingPunishTargets.remove(player.getUniqueId());
        MenuConfig menuConfig = config.getMenuConfig("reports");
        if (menuConfig == null) return;
        String title = menuConfig.getTitle();
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        List<Player> onlinePlayers = new ArrayList<>(Bukkit.getOnlinePlayers());
        List<Integer> slots = menuConfig.getSlots("player");
        int pageSize = slots.size();
        int totalPages = pageCount(onlinePlayers.size(), pageSize);
        page = Math.max(1, Math.min(page, totalPages));
        int startIndex = (page - 1) * pageSize;
        String nameTemplate = menuConfig.getName("player");
        List<String> playerLore = menuConfig.getLore("player");
        String headItem = menuConfig.getItem("player");
        for (int i = 0; i < slots.size() && startIndex + i < onlinePlayers.size(); i++) {
            Player target = onlinePlayers.get(startIndex + i);
            ItemStack item = GUIUtils.createHead(headItem, target.getName(),
                    nameTemplate.replace("{players}", target.getName()), playerLore);
            inv.setItem(slots.get(i), item);
        }
        int prevSlot = getSlot(menuConfig, "prev");
        if (prevSlot >= 0 && page > 1) {
            ItemStack prevItem = GUIUtils.createItem(menuConfig.getItem("prev"), 1,
                    menuConfig.getData("prev"), menuConfig.getName("prev"), new ArrayList<>());
            inv.setItem(prevSlot, prevItem);
        }
        int nextSlot = getSlot(menuConfig, "next");
        if (nextSlot >= 0 && page < totalPages) {
            ItemStack nextItem = GUIUtils.createItem(menuConfig.getItem("next"), 1,
                    menuConfig.getData("next"), menuConfig.getName("next"), new ArrayList<>());
            inv.setItem(nextSlot, nextItem);
        }
        int closeSlot = getSlot(menuConfig, "close");
        if (closeSlot >= 0) {
            ItemStack closeItem = GUIUtils.createItem(menuConfig.getItem("close"), 1,
                    menuConfig.getData("close"), menuConfig.getName("close"), new ArrayList<>());
            inv.setItem(closeSlot, closeItem);
        }
        if (player.openInventory(inv) != null) reportManager.setPlayerPage(player.getUniqueId(), page);
    }

    public void openReportReasonGUI(Player player, String targetName) {
        openingPunishTargets.remove(player.getUniqueId());
        plugin.getPlayerDataManager().resolveTarget(player, targetName, target -> openReportReasonGUI(player, target));
    }

    private void openReportReasonGUI(Player player, PlayerInfo target) {
        MenuConfig menuConfig = config.getMenuConfig("report");
        if (menuConfig == null) return;
        String targetName = target.getName();
        String title = menuConfig.getTitle();
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        ItemStack playerHead = GUIUtils.createHead(menuConfig.getItem("player"), targetName,
                menuConfig.getName("player").replace("{reported}", targetName),
                menuConfig.getLore("player"));
        int playerSlot = getSlot(menuConfig, "player");
        if (playerSlot >= 0) inv.setItem(playerSlot, playerHead);
        int closeSlot = getSlot(menuConfig, "close");
        if (closeSlot >= 0) {
            ItemStack closeItem = GUIUtils.createItem(menuConfig.getItem("close"), 1,
                    menuConfig.getData("close"), menuConfig.getName("close"), new ArrayList<>());
            inv.setItem(closeSlot, closeItem);
        }
        List<ReasonConfig> reasons = config.getReasonList();
        List<Integer> slots = menuConfig.getSlots("reasons");
        for (int i = 0; i < slots.size() && i < reasons.size(); i++) {
            ReasonConfig reason = reasons.get(i);
            ItemStack item = GUIUtils.createItem(reason.getItem(), 1, reason.getData(),
                    GUIUtils.colorize("&5" + reason.getName()),
                    Arrays.asList(GUIUtils.colorize("&9举报" + reason.getName())));
            inv.setItem(slots.get(i), item);
        }
        if (player.openInventory(inv) != null) selectedPlayers.put(player.getUniqueId(), target);
    }

    public void openPunishTarget(Player player, String name) {
        UUID staffId = player.getUniqueId();
        PlayerInfo pending = openingPunishTargets.get(staffId);
        if (pending != null && pending.getName().equalsIgnoreCase(name)) return;
        openingPunishTargets.remove(staffId);
        plugin.getPlayerDataManager().resolveTarget(player, name, target -> {
            if (!player.isOnline() || !player.hasPermission("aerreport.staff.main")) return;
            UUID targetId = UUID.fromString(target.getUuid());
            String targetName = target.getName();
            ReportRecord snapshot = reportManager.captureReport(player, targetId, targetName);
            Inventory previous = player.getOpenInventory().getTopInventory();
            openingPunishTargets.put(staffId, target);
            plugin.getDatabaseManager().asyncRun(() -> {
                if (openingPunishTargets.get(staffId) != target) return;
                ReportRecord record = null;
                try {
                    record = reportManager.getPendingReportByReported(targetId.toString());
                    if (record == null) {
                        snapshot.setReasonId("volunteer");
                        snapshot.setReasonName("志愿者直接处罚");
                        snapshot.setReportType("other");
                        snapshot.setChatMessages(plugin.getChatManager().getRecentMessages(targetId));
                        record = snapshot;
                    } else {
                        reportManager.fillMergedInfo(record);
                    }
                } finally {
                    ReportRecord selected = record;
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!openingPunishTargets.remove(staffId, target) || !player.isOnline()
                                || !player.hasPermission("aerreport.staff.main")
                                || player.getOpenInventory().getTopInventory() != previous) return;
                        if (selected == null) {
                            player.sendMessage(config.getMessage("gui.process-fail"));
                            return;
                        }
                        selected.setReportedName(targetName);
                        openAdminGUINow(player, selected);
                    });
                }
            });
        });
    }

    public void openPunishSelectGUI(Player player, int page) {
        plugin.getPlayerDataManager().cancelTargetLookup(player.getUniqueId());
        openingPunishTargets.remove(player.getUniqueId());
        MenuConfig menuConfig = config.getMenuConfig("reports");
        if (menuConfig == null) return;
        String title = "选择玩家处罚";
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        List<Player> onlinePlayers = new ArrayList<>(Bukkit.getOnlinePlayers());
        int pageSize = menuConfig.getSlots("player").size();
        int totalPages = (int) Math.ceil((double) onlinePlayers.size() / pageSize);
        if (totalPages == 0) totalPages = 1;
        if (page < 1) page = 1;
        if (page > totalPages) page = totalPages;
        int startIndex = (page - 1) * pageSize;
        List<Integer> slots = menuConfig.getSlots("player");
        for (int i = 0; i < slots.size() && startIndex + i < onlinePlayers.size(); i++) {
            Player target = onlinePlayers.get(startIndex + i);
            ItemStack item = GUIUtils.createHead(menuConfig.getItem("player"), target.getName(),
                    menuConfig.getName("player").replace("{players}", target.getName()),
                    Arrays.asList(GUIUtils.colorize("&c点击处罚此玩家")));
            inv.setItem(slots.get(i), item);
        }
        int prevSlot = getSlot(menuConfig, "prev");
        if (prevSlot >= 0) {
            ItemStack prevItem = GUIUtils.createItem(menuConfig.getItem("prev"), 1,
                    menuConfig.getData("prev"), menuConfig.getName("prev"), new ArrayList<>());
            inv.setItem(prevSlot, prevItem);
        }
        int nextSlot = getSlot(menuConfig, "next");
        if (nextSlot >= 0) {
            ItemStack nextItem = GUIUtils.createItem(menuConfig.getItem("next"), 1,
                    menuConfig.getData("next"), menuConfig.getName("next"), new ArrayList<>());
            inv.setItem(nextSlot, nextItem);
        }
        int closeSlot = getSlot(menuConfig, "close");
        if (closeSlot >= 0) {
            ItemStack closeItem = GUIUtils.createItem(menuConfig.getItem("close"), 1,
                    menuConfig.getData("close"), menuConfig.getName("close"), new ArrayList<>());
            inv.setItem(closeSlot, closeItem);
        }

        reportManager.setPlayerPage(player.getUniqueId(), page);
        player.openInventory(inv);
    }

    public void openPanelGUI(Player player, int page) {
        openPanelGUI(player, page, reportManager.getStaffReportType(player.getUniqueId()));
    }

    public void openPanelGUI(Player player, int page, String reportType) {
        MenuConfig menuConfig = config.getMenuConfig("panel");
        if (menuConfig == null) return;
        UUID viewerId = player.getUniqueId();
        Object request = plugin.getPlayerDataManager().beginMenuRequest(viewerId);
        openingPunishTargets.remove(viewerId);
        final String type = reportType != null ? reportType : reportManager.getStaffReportType(viewerId);
        plugin.getDatabaseManager().asyncRun(() -> {
        int pageSize = menuConfig.getSlots("report").size();
        int totalReports = reportManager.getPendingMergedCount(type);
        int totalPages = pageCount(totalReports, pageSize);
        int currentPage = Math.max(1, Math.min(page, totalPages));
        List<ReportRecord> reports = reportManager.getPendingReportsMerged(currentPage, pageSize, type);
        java.util.Map<Integer, ReportRecord> pageCache = new java.util.HashMap<>();
        for (ReportRecord record : reports) {
            pageCache.put(record.getId(), record);
        }
        final boolean patrol = plugin.getVolunteerManager().syncPatrolFromDb(player);
        Bukkit.getScheduler().runTask(plugin, () -> {
        if (!plugin.getPlayerDataManager().finishMenuRequest(viewerId, request)
                || !player.isOnline() || !player.hasPermission("aerreport.staff.main")) return;
        String title = menuConfig.getTitle();
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        int mainSlot = getSlot(menuConfig, "main");
        if (mainSlot >= 0) {
            ItemStack mainItem = GUIUtils.createItem(menuConfig.getItem("main"), 1,
                    menuConfig.getData("main"), menuConfig.getName("main"), menuConfig.getLore("main"));
            inv.setItem(mainSlot, mainItem);
        }

        // behaviour/chat
        int behaviourSlot = getSlot(menuConfig, "behaviour");
        if (behaviourSlot >= 0) {
            ItemStack behaviourItem = GUIUtils.createItem(menuConfig.getItem("behaviour"), 1,
                    menuConfig.getData("behaviour"), menuConfig.getName("behaviour"), menuConfig.getLore("behaviour"));
            inv.setItem(behaviourSlot, behaviourItem);
        }
        int chatSlot = getSlot(menuConfig, "chat");
        if (chatSlot >= 0) {
            ItemStack chatItem = GUIUtils.createItem(menuConfig.getItem("chat"), 1,
                    menuConfig.getData("chat"), menuConfig.getName("chat"), menuConfig.getLore("chat"));
            inv.setItem(chatSlot, chatItem);
        }

        List<Integer> slots = menuConfig.getSlots("report");
        for (int i = 0; i < reports.size() && i < slots.size(); i++) {
            ReportRecord record = reports.get(i);
            ItemStack item = createReportItem(record, menuConfig, player);
            inv.setItem(slots.get(i), item);
        }
        int prevSlot = getSlot(menuConfig, "prev");
        if (prevSlot >= 0 && currentPage > 1) {
            ItemStack prevItem = GUIUtils.createItem(menuConfig.getItem("prev"), 1,
                    menuConfig.getData("prev"), menuConfig.getName("prev"), new ArrayList<>());
            inv.setItem(prevSlot, prevItem);
        }
        int nextSlot = getSlot(menuConfig, "next");
        if (nextSlot >= 0 && currentPage < totalPages) {
            ItemStack nextItem = GUIUtils.createItem(menuConfig.getItem("next"), 1,
                    menuConfig.getData("next"), menuConfig.getName("next"), new ArrayList<>());
            inv.setItem(nextSlot, nextItem);
        }
        int closeSlot = getSlot(menuConfig, "close");
        if (closeSlot >= 0) {
            ItemStack closeItem = GUIUtils.createItem(menuConfig.getItem("close"), 1,
                    menuConfig.getData("close"), menuConfig.getName("close"),
                    menuConfig.getLore("close") != null && !menuConfig.getLore("close").isEmpty()
                            ? menuConfig.getLore("close") : new ArrayList<>());
            inv.setItem(closeSlot, closeItem);
        }
        int backindexSlot = getSlot(menuConfig, "backindex");
        if (backindexSlot >= 0) {
            ItemStack backindexItem = GUIUtils.createItem(menuConfig.getItem("backindex"), 1,
                    menuConfig.getData("backindex"), menuConfig.getName("backindex"), new ArrayList<>());
            inv.setItem(backindexSlot, backindexItem);
        }
        String volunItem = patrol ? "volun_off" : "volun_on";
        int volunSlot = getSlot(menuConfig, volunItem);
        if (volunSlot >= 0 && volunSlot < inv.getSize()) {
            ItemStack volunStack = GUIUtils.createItem(menuConfig.getItem(volunItem), 1,
                    menuConfig.getData(volunItem), menuConfig.getName(volunItem),
                    menuConfig.getLore(volunItem) != null && !menuConfig.getLore(volunItem).isEmpty()
                            ? menuConfig.getLore(volunItem) : new ArrayList<>());
            inv.setItem(volunSlot, volunStack);
        }
        if (player.openInventory(inv) != null) {
            panelCache.put(viewerId, pageCache);
            reportManager.setStaffReportType(viewerId, type);
            reportManager.setStaffPage(viewerId, currentPage);
        }
        });
        });
    }

    private ItemStack createReportItem(ReportRecord record, MenuConfig menuConfig, Player viewer) {
        List<String> lore = new ArrayList<>(menuConfig.getLore("report"));
        String players = record.getMergedReporterNames() != null ? record.getMergedReporterNames() : record.getReporterName();
        String reasons = record.getMergedReasonNames() != null ? record.getMergedReasonNames() : record.getReasonName();
        String count = record.getMergedCount() > 0 ? String.valueOf(record.getMergedCount()) : String.valueOf(record.getReportCount());
        for (int i = 0; i < lore.size(); i++) {
            String line = lore.get(i);
            line = line.replace("{server}", record.getServer())
                      .replace("{player}", players)
                      .replace("{reported}", record.getReportedName())
                      .replace("{reportCount}", count)
                      .replace("{reportCounts}", String.valueOf(record.getReportCounts()))
                      .replace("{reason}", reasons)
                      .replace("{reportTime}", record.getTimeWithSuffix())
                      .replace("{reportTimestamp}", String.valueOf(record.getReportTime()))
                      .replace("{reportTimeFormat}", record.getFormattedTime())
                      .replace("{reportType}", record.getReportType())
                      .replace("{reportChat}", evidencePreview(record));
            lore.set(i, line);
        }
        String name = menuConfig.getName("report").replace("{reportID}", String.valueOf(record.getId()));
        String itemMaterial = menuConfig.getSection().getString("report.item.normal", "DIAMOND");
        int itemData = menuConfig.getSection().getInt("report.data.normal", 0);
        return GUIUtils.createItem(itemMaterial, 1, itemData, name, splitLore(lore));
    }

    public void openAdminGUI(Player player, ReportRecord record) {
        MenuConfig menuConfig = config.getMenuConfig("admin");
        if (menuConfig == null) return;
        plugin.getDatabaseManager().asyncRun(() -> {
            reportManager.fillMergedInfo(record);
            PlayerInfo reporterInfo = reportManager.getOrCreatePlayerInfo(
                    java.util.UUID.fromString(record.getReporterUuid()), record.getReporterName());
            PlayerInfo reportedInfo = reportManager.getOrCreatePlayerInfo(
                    java.util.UUID.fromString(record.getReportedUuid()), record.getReportedName());
            queryPlayerServers(java.util.UUID.fromString(record.getReporterUuid()),
                    java.util.UUID.fromString(record.getReportedUuid()), (reporterServer, reportedServer) -> {
                putCachedPlayerServer(record.getReporterUuid(), reporterServer);
                putCachedPlayerServer(record.getReportedUuid(), reportedServer);
                Inventory inv = buildAdminInv(menuConfig, record,
                        reporterInfo != null ? String.valueOf(reporterInfo.getReportCount()) : "0",
                        buildOnlineStatus(record.getReporterName(), reporterServer),
                        buildOnlineStatus(record.getReportedName(), reportedServer),
                        reporterServer != null ? reporterServer : "未知",
                        reportedServer != null ? reportedServer : "未知");
                if (player.isOnline() && player.hasPermission("aerreport.staff.main") && player.openInventory(inv) != null) {
                    reportManager.setSelectedReport(player.getUniqueId(), record);
                }
            });
        });
    }

    // 并发查两个玩家所在子服, 两个都到齐或 3 秒兜底后回主线程回调, 不阻塞数据库线程
    private void queryPlayerServers(java.util.UUID reporterUuid, java.util.UUID reportedUuid,
                                    java.util.function.BiConsumer<String, String> callback) {
        final java.util.concurrent.atomic.AtomicInteger waiting = new java.util.concurrent.atomic.AtomicInteger(2);
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<String> reporterServer = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<String> reportedServer = new java.util.concurrent.atomic.AtomicReference<>();
        plugin.getPlayerDataManager().getPlayerServer(reporterUuid, server -> {
            reporterServer.set(server);
            if (waiting.decrementAndGet() == 0) {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (done.compareAndSet(false, true)) callback.accept(reporterServer.get(), reportedServer.get());
                });
            }
        });
        plugin.getPlayerDataManager().getPlayerServer(reportedUuid, server -> {
            reportedServer.set(server);
            if (waiting.decrementAndGet() == 0) {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (done.compareAndSet(false, true)) callback.accept(reporterServer.get(), reportedServer.get());
                });
            }
        });
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (done.compareAndSet(false, true)) callback.accept(reporterServer.get(), reportedServer.get());
        }, 60L);
    }

    // 面板缓存命中时主线程直接开, 玩家信息异步查完再回填两个头颅
    public void openAdminGUINow(Player player, ReportRecord record) {
        if (record.getId() > 0 && record.getMergedReportIds() == null) {
            openAdminGUI(player, record);
            return;
        }
        MenuConfig menuConfig = config.getMenuConfig("admin");
        if (menuConfig == null) return;
        Inventory inv = buildAdminInv(menuConfig, record, "..", "查询中", "查询中", "查询中", "查询中");
        if (player.openInventory(inv) == null) return;
        reportManager.setSelectedReport(player.getUniqueId(), record);
        plugin.getDatabaseManager().asyncRun(() -> {
            PlayerInfo reporterInfo = reportManager.getOrCreatePlayerInfo(
                    java.util.UUID.fromString(record.getReporterUuid()), record.getReporterName());
            PlayerInfo reportedInfo = reportManager.getOrCreatePlayerInfo(
                    java.util.UUID.fromString(record.getReportedUuid()), record.getReportedName());
            queryPlayerServers(java.util.UUID.fromString(record.getReporterUuid()),
                    java.util.UUID.fromString(record.getReportedUuid()), (reporterServer, reportedServer) -> {
                putCachedPlayerServer(record.getReporterUuid(), reporterServer);
                putCachedPlayerServer(record.getReportedUuid(), reportedServer);
                ItemStack reporterHead = buildReporterHead(menuConfig, record,
                        reporterInfo != null ? String.valueOf(reporterInfo.getReportCount()) : "0",
                        buildOnlineStatus(record.getReporterName(), reporterServer),
                        reporterServer != null ? reporterServer : "未知");
                ItemStack reportedHead = buildReportedHead(menuConfig, record,
                        buildOnlineStatus(record.getReportedName(), reportedServer),
                        reportedServer != null ? reportedServer : "未知");
                // 重新构造 player 头颅(用合并字段)
                ItemStack playerHead = buildAdminPlayerHead(menuConfig, record);
                String title = menuConfig.getTitle().replace("{reported}", record.getReportedName());
                if (!player.isOnline()) return;
                ReportRecord selected = reportManager.getSelectedReport(player.getUniqueId());
                if (selected != record) return;
                if (!player.getOpenInventory().getTitle().equals(title)) return; // 已切界面就不回填
                Inventory top = player.getOpenInventory().getTopInventory();
                int playerSlot = getSlot(menuConfig, "player");
                if (playerSlot >= 0) refreshEvidenceSlot(top, playerSlot, playerHead, record);
                int reporterSlot = getSlot(menuConfig, "report_player");
                if (reporterSlot >= 0) refreshEvidenceSlot(top, reporterSlot, reporterHead, record);
                int reportedSlot = getSlot(menuConfig, "reported_player");
                if (reportedSlot >= 0) refreshEvidenceSlot(top, reportedSlot, reportedHead, record);
            });
        });
    }

    // 用合并字段构造 admin GUI 中间的 player 头颅
    private ItemStack buildAdminPlayerHead(MenuConfig menuConfig, ReportRecord record) {
        String players = record.getMergedReporterNames() != null ? record.getMergedReporterNames() : record.getReporterName();
        String reasons = record.getMergedReasonNames() != null ? record.getMergedReasonNames() : record.getReasonName();
        String count = record.getMergedCount() > 0 ? String.valueOf(record.getMergedCount()) : String.valueOf(record.getReportCount());
        List<String> playerLore = new ArrayList<>(menuConfig.getLore("player"));
        for (int i = 0; i < playerLore.size(); i++) {
            String line = playerLore.get(i);
            line = line.replace("{server}", record.getServer())
                      .replace("{player}", players)
                      .replace("{reported}", record.getReportedName())
                      .replace("{reportCount}", count)
                      .replace("{reportCounts}", String.valueOf(record.getReportCounts()))
                      .replace("{reason}", reasons)
                      .replace("{reportTime}", record.getTimeWithSuffix())
                      .replace("{reportTimestamp}", String.valueOf(record.getReportTime()))
                      .replace("{reportTimeFormat}", record.getFormattedTime())
                      .replace("{reportType}", record.getReportType())
                      .replace("{reportChat}", evidencePreview(record));
            playerLore.set(i, line);
        }
        return GUIUtils.createPlayerHead(record.getReportedName(),
                menuConfig.getName("player").replace("{reportID}", record.getId() > 0 ? String.valueOf(record.getId()) : "待确认"),
                splitLore(playerLore));
    }

    private ItemStack buildReporterHead(MenuConfig menuConfig, ReportRecord record, String rCount, String rOnline, String rCurrentServer) {
        List<String> reporterLore = new ArrayList<>(menuConfig.getLore("report_player"));
        for (int i = 0; i < reporterLore.size(); i++) {
            String line = reporterLore.get(i);
            line = line.replace("{player}", record.getReporterName())
                      .replace("{r_server}", record.getServer())
                      .replace("{r_current_server}", rCurrentServer)
                      .replace("{r_reportCount}", rCount)
                      .replace("{r_online}", rOnline);
            reporterLore.set(i, line);
        }
        return GUIUtils.createPlayerHead(record.getReporterName(),
                menuConfig.getName("report_player").replace("{player}", record.getReporterName()),
                reporterLore);
    }

    private ItemStack buildReportedHead(MenuConfig menuConfig, ReportRecord record, String dOnline, String currentServer) {
        List<String> reportedLore = new ArrayList<>(menuConfig.getLore("reported_player"));
        String reportedServer = record.getReportedWorld() == null ? "位置未知" : record.getServer();
        for (int i = 0; i < reportedLore.size(); i++) {
            String line = reportedLore.get(i);
            line = line.replace("{server}", reportedServer)
                      .replace("{current_server}", currentServer)
                      .replace("{reported}", record.getReportedName())
                      .replace("{reportCount}", String.valueOf(record.getReportCount()))
                      .replace("{reportCounts}", String.valueOf(record.getReportCounts()))
                      .replace("{online}", dOnline);
            reportedLore.set(i, line);
        }
        return GUIUtils.createPlayerHead(record.getReportedName(),
                menuConfig.getName("reported_player").replace("{reported}", record.getReportedName()),
                reportedLore);
    }

    private Inventory buildAdminInv(MenuConfig menuConfig, ReportRecord record, String rCount, String rOnline, String dOnline, String rCurrentServer, String currentServer) {
        String title = menuConfig.getTitle().replace("{reported}", record.getReportedName());
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        // 合并组字段优先, 单条回退
        String players = record.getMergedReporterNames() != null ? record.getMergedReporterNames() : record.getReporterName();
        String reasons = record.getMergedReasonNames() != null ? record.getMergedReasonNames() : record.getReasonName();
        String count = record.getMergedCount() > 0 ? String.valueOf(record.getMergedCount()) : String.valueOf(record.getReportCount());
        List<String> playerLore = new ArrayList<>(menuConfig.getLore("player"));
        for (int i = 0; i < playerLore.size(); i++) {
            String line = playerLore.get(i);
            line = line.replace("{server}", record.getServer())
                      .replace("{player}", players)
                      .replace("{reported}", record.getReportedName())
                      .replace("{reportCount}", count)
                      .replace("{reportCounts}", String.valueOf(record.getReportCounts()))
                      .replace("{reason}", reasons)
                      .replace("{reportTime}", record.getTimeWithSuffix())
                      .replace("{reportTimestamp}", String.valueOf(record.getReportTime()))
                      .replace("{reportTimeFormat}", record.getFormattedTime())
                      .replace("{reportType}", record.getReportType())
                      .replace("{reportChat}", evidencePreview(record));
            playerLore.set(i, line);
        }
        ItemStack playerHead = GUIUtils.createPlayerHead(record.getReportedName(),
                menuConfig.getName("player").replace("{reportID}", record.getId() > 0 ? String.valueOf(record.getId()) : "待确认"),
                splitLore(playerLore));
        int playerSlot = getSlot(menuConfig, "player");
        if (playerSlot >= 0) inv.setItem(playerSlot, playerHead);

        int closeSlot = getSlot(menuConfig, "close");
        if (closeSlot >= 0) {
            ItemStack closeItem = GUIUtils.createItem(menuConfig.getItem("close"), 1,
                    menuConfig.getData("close"), menuConfig.getName("close"), new ArrayList<>());
            inv.setItem(closeSlot, closeItem);
        }
        ItemStack reporterHead = buildReporterHead(menuConfig, record, rCount, rOnline, rCurrentServer);
        int reporterSlot = getSlot(menuConfig, "report_player");
        if (reporterSlot >= 0) inv.setItem(reporterSlot, reporterHead);
        ItemStack reportedHead = buildReportedHead(menuConfig, record, dOnline, currentServer);
        int reportedSlot = getSlot(menuConfig, "reported_player");
        if (reportedSlot >= 0) inv.setItem(reportedSlot, reportedHead);
        int exitSlot = getSlot(menuConfig, "exit");
        if (exitSlot >= 0) {
            ItemStack exitItem = GUIUtils.createItem(menuConfig.getItem("exit"), 1,
                    menuConfig.getData("exit"), menuConfig.getName("exit"), new ArrayList<>());
            inv.setItem(exitSlot, exitItem);
        }
        int cancelSlot = getSlot(menuConfig, "cancel");
        if (cancelSlot >= 0 && record.getId() > 0) {
            ItemStack cancelItem = GUIUtils.createItem(menuConfig.getItem("cancel"), 1,
                    menuConfig.getData("cancel"), menuConfig.getName("cancel"), new ArrayList<>());
            inv.setItem(cancelSlot, cancelItem);
        }

        // teleport/ban365/ban3650 新物品, 配置存在则创建
        int teleportSlot = getSlot(menuConfig, "teleport");
        if (teleportSlot >= 0) {
            ItemStack teleportItem = GUIUtils.createItem(menuConfig.getItem("teleport"), 1,
                    menuConfig.getData("teleport"), menuConfig.getName("teleport"),
                    menuConfig.getLore("teleport") != null && !menuConfig.getLore("teleport").isEmpty() ? menuConfig.getLore("teleport") : new ArrayList<>());
            inv.setItem(teleportSlot, teleportItem);
        }
        int ban365Slot = getSlot(menuConfig, "ban365");
        if (ban365Slot >= 0) {
            ItemStack ban365Item = GUIUtils.createItem(menuConfig.getItem("ban365"), 1,
                    menuConfig.getData("ban365"), menuConfig.getName("ban365"),
                    menuConfig.getLore("ban365") != null && !menuConfig.getLore("ban365").isEmpty() ? menuConfig.getLore("ban365") : new ArrayList<>());
            inv.setItem(ban365Slot, ban365Item);
        }
        int ban3650Slot = getSlot(menuConfig, "ban3650");
        if (ban3650Slot >= 0) {
            ItemStack ban3650Item = GUIUtils.createItem(menuConfig.getItem("ban3650"), 1,
                    menuConfig.getData("ban3650"), menuConfig.getName("ban3650"),
                    menuConfig.getLore("ban3650") != null && !menuConfig.getLore("ban3650").isEmpty() ? menuConfig.getLore("ban3650") : new ArrayList<>());
            inv.setItem(ban3650Slot, ban3650Item);
        }

        List<ReasonConfig> reasonConfigs = config.getReasonList();
        List<Integer> slots = menuConfig.getSlots("reasons");
        for (int i = 0; slots != null && i < slots.size() && i < reasonConfigs.size(); i++) {
            ReasonConfig reason = reasonConfigs.get(i);
            ItemStack item = GUIUtils.createItem(reason.getItem(), 1, reason.getData(),
                    GUIUtils.colorize("&5" + reason.getName()),
                    Arrays.asList(GUIUtils.colorize("&9选择处罚" + reason.getName())));
            inv.setItem(slots.get(i), item);
        }
        if ("chat".equals(record.getReportType()) && !record.getEvidenceLines().isEmpty()) {
            int slot = inv.firstEmpty();
            ItemStack control;
            if (slot >= 0) {
                control = GUIUtils.createItem("BOOK", 1, 0, "§e举报聊天证据", new ArrayList<>());
            } else {
                slot = getSlot(menuConfig, "cancel");
                if (slot < 0) slot = inv.getSize() - 1;
                control = inv.getItem(slot);
            }
            if (control != null) inv.setItem(slot, evidencePage(control, record, 0));
        }
        return inv;
    }

    private static final int EVIDENCE_PAGE_SIZE = 5;
    private static final String EVIDENCE_HEADING = "§8── 举报聊天证据 ──";
    private static final String PAGE_PREFIX = "§8证据页 ";

    private String evidencePreview(ReportRecord record) {
        List<String> lines = record.getEvidenceLines();
        String preview = String.join("\n", lines.subList(0, Math.min(lines.size(), EVIDENCE_PAGE_SIZE)));
        return lines.size() <= EVIDENCE_PAGE_SIZE ? preview : preview + "\n§7打开详情查看全部证据";
    }

    private List<String> splitLore(List<String> lore) {
        List<String> lines = new ArrayList<>();
        for (String line : lore) lines.addAll(Arrays.asList(line.split("\\n", -1)));
        return lines;
    }

    private ItemStack evidencePage(ItemStack control, ReportRecord record, int page) {
        org.bukkit.inventory.meta.ItemMeta meta = control.getItemMeta();
        List<String> lore = meta.hasLore() ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
        int heading = lore.indexOf(EVIDENCE_HEADING);
        if (heading >= 0) lore.subList(heading, lore.size()).clear();
        List<String> lines = record.getEvidenceLines();
        int start = page * EVIDENCE_PAGE_SIZE;
        lore.add(EVIDENCE_HEADING);
        lore.addAll(lines.subList(start, Math.min(start + EVIDENCE_PAGE_SIZE, lines.size())));
        int pages = (lines.size() + EVIDENCE_PAGE_SIZE - 1) / EVIDENCE_PAGE_SIZE;
        if (pages > 1) lore.add("§7Shift+左键下一页，Shift+右键上一页");
        lore.add(PAGE_PREFIX + (page + 1) + "/" + pages);
        meta.setLore(lore);
        control.setItemMeta(meta);
        return control;
    }

    private void refreshEvidenceSlot(Inventory inventory, int slot, ItemStack updated, ReportRecord record) {
        int page = displayedEvidencePage(inventory.getItem(slot));
        inventory.setItem(slot, page >= 0 ? evidencePage(updated, record, page) : updated);
    }

    private int displayedEvidencePage(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return -1;
        List<String> lore = item.getItemMeta().getLore();
        if (lore == null || lore.isEmpty() || !lore.contains(EVIDENCE_HEADING)) return -1;
        String marker = lore.get(lore.size() - 1);
        int slash = marker.indexOf('/');
        if (!marker.startsWith(PAGE_PREFIX) || slash < PAGE_PREFIX.length()) return -1;
        try {
            return Integer.parseInt(marker.substring(PAGE_PREFIX.length(), slash)) - 1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public boolean turnEvidencePage(Player player, int slot, ItemStack item, boolean forward, ReportRecord record) {
        Inventory inventory = player.getOpenInventory().getTopInventory();
        if (slot < 0 || slot >= inventory.getSize()) return false;
        int page = displayedEvidencePage(item);
        if (page < 0) return false;
        int pages = (record.getEvidenceLines().size() + EVIDENCE_PAGE_SIZE - 1) / EVIDENCE_PAGE_SIZE;
        if (pages > 1) {
            int next = Math.floorMod(page + (forward ? 1 : -1), pages);
            inventory.setItem(slot, evidencePage(item, record, next));
        }
        return true;
    }

    public void openAdminConfirmGUI(Player player, ReportRecord record, String reasonId, String reasonName) {
        MenuConfig menuConfig = config.getMenuConfig("admin_confirm");
        if (menuConfig == null) {
            plugin.getLogger().severe("配置错误: 未找到admin_confirm菜单配置，请检查config.yml中的menu.admin_confirm节点");
            player.sendMessage(config.getMessage("gui.admin-confirm-not-found"));
            return;
        }
        String title = menuConfig.getTitle()
                .replace("{reported}", record.getReportedName())
                .replace("{reason}", reasonName);
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        ItemStack playerHead = GUIUtils.createPlayerHead(record.getReportedName(),
                menuConfig.getName("player").replace("{reported}", record.getReportedName()),
                menuConfig.getLore("player"));
        int playerSlot = getSlot(menuConfig, "player");
        if (playerSlot >= 0) inv.setItem(playerSlot, playerHead);

        int confirmSlot = getSlot(menuConfig, "confirm");
        if (confirmSlot >= 0) {
            ItemStack confirmItem = GUIUtils.createItem(menuConfig.getItem("confirm"), 1,
                    menuConfig.getData("confirm"), menuConfig.getName("confirm"), new ArrayList<>());
            inv.setItem(confirmSlot, confirmItem);
        } else player.sendMessage(config.getMessage("gui.confirm-slot-not-config"));

        int cancelSlot = getSlot(menuConfig, "cancel");
        if (cancelSlot >= 0) {
            ItemStack cancelItem = GUIUtils.createItem(menuConfig.getItem("cancel"), 1,
                    menuConfig.getData("cancel"), menuConfig.getName("cancel"), new ArrayList<>());
            inv.setItem(cancelSlot, cancelItem);
        } else player.sendMessage(config.getMessage("gui.cancel-slot-not-config"));

        int warningSlot = getSlot(menuConfig, "warning");
        if (warningSlot >= 0) {
            ItemStack warningItem = GUIUtils.createItem(menuConfig.getItem("warning"), 1,
                    menuConfig.getData("warning"), menuConfig.getName("warning"), menuConfig.getLore("warning"));
            inv.setItem(warningSlot, warningItem);
        }
        player.openInventory(inv);
    }

    public void openFullResetConfirmGUI(Player player) {
        Inventory inv = Bukkit.createInventory(null, 27, "§c§l确认完全重置数据");
        ItemStack warningItem = GUIUtils.createItem("STAINED_GLASS_PANE", 1, 14, 
                "§c§lWARNING", 
                Arrays.asList(
                        "§c此操作将清空所有数据",
                        "§7- 所有举报记录",
                        "§7- 所有玩家数据",
                        "§7- 所有操作日志",
                        "",
                        "§c§l操作不可逆, 慎重考虑."
                ));
        inv.setItem(4, warningItem);
        inv.setItem(13, warningItem);
        inv.setItem(22, warningItem);
        ItemStack confirmItem = GUIUtils.createItem("STAINED_GLASS_PANE", 1, 13, 
                "§a§l确认重置", 
                Arrays.asList(
                        "§7点击确认清空所有数据",
                        "",
                        "§c操作不可逆. 思考不规范, 亲人两行泪."
                ));
        inv.setItem(11, confirmItem);
        inv.setItem(12, confirmItem);
        inv.setItem(20, confirmItem);
        
        ItemStack cancelItem = GUIUtils.createItem("STAINED_GLASS_PANE", 1, 14, 
                "§c§l取消", 
                Arrays.asList(
                        "§7点击取消操作"
                ));
        inv.setItem(14, cancelItem);
        inv.setItem(15, cancelItem);
        inv.setItem(24, cancelItem);
        
        ItemStack glass = GUIUtils.createItem("STAINED_GLASS_PANE", 1, 15, " ", new ArrayList<>());
        for (int i = 0; i < 27; i++) {
            if (inv.getItem(i) == null) {
                inv.setItem(i, glass);
            }
        }
        player.openInventory(inv);
    }
}
