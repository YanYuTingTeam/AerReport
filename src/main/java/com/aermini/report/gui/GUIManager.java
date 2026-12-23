package com.aermini.report.gui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import com.aermini.report.AerReport;
import com.aermini.report.managers.ConfigManager;
import com.aermini.report.managers.ConfigManager.MenuConfig;
import com.aermini.report.managers.ConfigManager.ReasonConfig;
import com.aermini.report.managers.ReportManager;
import com.aermini.report.managers.ReportTargetResolver;
import com.aermini.report.models.PlayerInfo;
import com.aermini.report.models.ReportRecord;
import com.aermini.report.models.ReportSubmission;
import com.aermini.report.models.ReportTarget;
import com.aermini.report.utils.GUIUtils;

public class GUIManager {
    private final AerReport plugin;
    private final ConfigManager config;
    private final ReportManager reportManager;
    private final ReportTargetResolver resolver;
    private final java.util.Map<UUID, ReportTarget> selectedPlayers = new java.util.HashMap<>();
    private final java.util.Map<UUID, Inventory> directMenus = new java.util.HashMap<>();
    // Bukkit 主线程持有。处罚页和追踪页可以同名，窗口必须以实际打开的物品栏为准。
    private final Map<UUID, MenuWindow> windows = new HashMap<>();
    private boolean refreshingPanels;

    private static final class MenuWindow {
        final Inventory inventory;
        final boolean tracked;
        final Map<Integer, ReportRecord> reportsBySlot; // 仅举报列表有槽位缓存

        MenuWindow(Inventory inventory, boolean tracked, Map<Integer, ReportRecord> reportsBySlot) {
            this.inventory = inventory;
            this.tracked = tracked;
            this.reportsBySlot = reportsBySlot;
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, String> playerServerCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> playerServerCacheTime = new java.util.concurrent.ConcurrentHashMap<>();

    public GUIManager(AerReport plugin) {
        this.plugin = plugin;
        this.config = plugin.getConfigManager();
        this.reportManager = plugin.getReportManager();
        this.resolver = new ReportTargetResolver(plugin);
    }
    
    public ReportTargetResolver getTargetResolver() {
        return resolver;
    }
    
    public String getSelectedPlayer(org.bukkit.entity.Player player) {
        ReportTarget selected = selectedPlayers.get(player.getUniqueId());
        return selected == null ? null : selected.getName();
    }
    
    public ReportTarget removeSelectedPlayer(UUID uuid) {
        resolver.cancel(uuid);
        return selectedPlayers.remove(uuid);
    }

    public ReportRecord getCachedPanelReport(java.util.UUID viewer, int reportId) {
        MenuWindow window = windows.get(viewer);
        if (window != null && window.reportsBySlot != null) {
            for (ReportRecord record : window.reportsBySlot.values()) {
                if (record.getId() == reportId) return record;
            }
        }
        return null;
    }

    public void removePanelCache(java.util.UUID uuid) {
        windows.remove(uuid);
    }

    private MenuWindow windowFor(Player player, Inventory inventory) {
        MenuWindow window = windows.get(player.getUniqueId());
        return window != null && window.inventory.equals(inventory) ? window : null;
    }

    public boolean isAdminMenu(Player player, Inventory inventory) {
        MenuWindow window = windowFor(player, inventory);
        return window != null && window.reportsBySlot == null;
    }

    public boolean isTrackedMenu(Player player, Inventory inventory) {
        MenuWindow window = windowFor(player, inventory);
        return window != null && window.tracked;
    }

    public boolean isPanelMenu(Player player, Inventory inventory) {
        MenuWindow window = windowFor(player, inventory);
        return window != null && window.reportsBySlot != null;
    }

    public void closeAdminMenu(Player player, Inventory inventory) {
        if (windowFor(player, inventory) != null) windows.remove(player.getUniqueId());
    }

    public ReportRecord getPanelReport(Player player, Inventory inventory, int rawSlot) {
        MenuWindow window = windowFor(player, inventory);
        return window != null && window.reportsBySlot != null ? window.reportsBySlot.get(rawSlot) : null;
    }

    public void refreshOpenPanels() {
        if (refreshingPanels) return;
        Map<UUID, MenuWindow> panels = new HashMap<>();
        Map<UUID, ReportRecord> selected = new HashMap<>();
        Set<Integer> ids = new HashSet<>();
        // 离线通知可能由其他子服处理。追踪即使已关窗也要校验，复用列表的批量查询。
        Map<UUID, ReportRecord> tracked = plugin.getTrackingManager().trackedReports();
        for (ReportRecord record : tracked.values()) ids.add(record.getId());
        windows.forEach((viewer, window) -> {
            if (window.reportsBySlot != null) {
                for (ReportRecord record : window.reportsBySlot.values()) ids.add(record.getId());
            } else {
                ReportRecord record = reportManager.getSelectedReport(viewer);
                if (record == null || record.getDirectTarget() != null || record.getId() <= 0) return;
                selected.put(viewer, record);
                ids.add(record.getId());
            }
            panels.put(viewer, window);
        });
        if (ids.isEmpty()) return;
        refreshingPanels = true;
        plugin.getDatabaseManager().asyncRun(() -> {
            Map<Integer, String> states = reportManager.getPanelStates(ids);
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                refreshingPanels = false;
                MenuConfig panel = config.getMenuConfig("panel");
                if (states == null) return;
                plugin.getTrackingManager().discardEnded(tracked, states);
                panels.forEach((viewer, window) -> {
                    if (windows.get(viewer) != window) return;
                    Player player = Bukkit.getPlayer(viewer);
                    if (player == null || !player.isOnline()
                            || !window.inventory.equals(player.getOpenInventory().getTopInventory())) return;
                    if (window.reportsBySlot != null) {
                        if (panel != null) refreshPanel(window, panel, states);
                        return;
                    }
                    ReportRecord record = selected.get(viewer);
                    if (reportManager.getSelectedReport(viewer) != record) return;
                    String status = states.get(record.getId());
                    if ("fake".equals(status) || (window.tracked && "pending".equals(status))) {
                        reportManager.removeSelectedReport(viewer);
                        player.closeInventory();
                        player.sendMessage(config.getMessage("gui.report-already-processed"));
                    }
                });
            });
        });
    }

    private void refreshPanel(MenuWindow window, MenuConfig panel, Map<Integer, String> states) {
        Iterator<Map.Entry<Integer, ReportRecord>> entries = window.reportsBySlot.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<Integer, ReportRecord> entry = entries.next();
            ReportRecord record = entry.getValue();
            String status = states.get(record.getId());
            if (!"pending".equals(status) && !"processing".equals(status)) {
                window.inventory.clear(entry.getKey());
                entries.remove();
            } else if (!status.equals(record.getStatus())) {
                record.setStatus(status);
                record.setProcessingBy(null);
                window.inventory.setItem(entry.getKey(), createReportItem(record, panel));
            }
        }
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

    public void openReportsGUI(Player player, int page) {
        removeSelectedPlayer(player.getUniqueId());
        MenuConfig menuConfig = config.getMenuConfig("reports");
        if (menuConfig == null) return;
        String title = menuConfig.getTitle();
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        List<Player> onlinePlayers = reportManager.getReportMenuTargets(player);
        List<Integer> slots = menuConfig.getSlots("player");
        int pageSize = slots.size();
        int totalPages = pageSize == 0 ? 1 : Math.max(1, (onlinePlayers.size() + pageSize - 1) / pageSize);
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
        reportManager.setPlayerPage(player.getUniqueId(), page);
        player.openInventory(inv);
    }

    public void hidePatrolFromReportMenus(Player target) {
        MenuConfig reports = config.getMenuConfig("reports");
        MenuConfig reason = config.getMenuConfig("report");
        String listTitle = reports == null ? null : reports.getTitle();
        String reasonTitle = reason == null ? null : reason.getTitle();
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            InventoryView view = viewer.getOpenInventory();
            if (view == null) continue;
            if (listTitle != null && listTitle.equals(view.getTitle())) {
                // 只刷新原本显示了该玩家的页面，避免隐身进服时其他人的菜单也闪动。
                String name = reports.getName("player").replace("{players}", target.getName());
                Inventory inv = view.getTopInventory();
                for (int slot : reports.getSlots("player")) {
                    if (slot < 0 || slot >= inv.getSize()) continue;
                    ItemStack item = inv.getItem(slot);
                    ItemMeta meta = item == null ? null : item.getItemMeta();
                    if (meta != null && name.equals(meta.getDisplayName())) {
                        openReportsGUI(viewer, reportManager.getPlayerPage(viewer.getUniqueId()));
                        break;
                    }
                }
            } else if (reasonTitle != null && reasonTitle.equals(view.getTitle())
                    && target.getName().equalsIgnoreCase(getSelectedPlayer(viewer))) {
                removeSelectedPlayer(viewer.getUniqueId());
                viewer.closeInventory();
            }
        }
    }

    public void selectReportMenuTarget(Player player, String name) {
        // 打开列表后目标可能已淘汰或转到其他对局。过期头像只刷新列表。
        for (Player target : reportManager.getReportMenuTargets(player)) {
            if (target.getName().equalsIgnoreCase(name)) {
                openReportReasonGUI(player, target.getName());
                return;
            }
        }
        openReportsGUI(player, reportManager.getPlayerPage(player.getUniqueId()));
    }

    public void openReportReasonGUI(Player player, String name) {
        resolver.resolve(player, name, null, false, target -> openReportReasonGUI(player, target));
    }

    private void openReportReasonGUI(Player player, ReportTarget target) {
        MenuConfig menuConfig = config.getMenuConfig("report");
        if (menuConfig == null) return;
        String targetName = target.getName();
        selectedPlayers.put(player.getUniqueId(), target);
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
        player.openInventory(inv);
    }

    public void openPunishSelectGUI(Player player, int page) {
        resolver.cancel(player.getUniqueId());
        MenuConfig menuConfig = config.getMenuConfig("reports");
        if (menuConfig == null) return;
        String title = "选择玩家处罚";
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        List<Player> onlinePlayers = reportManager.getVisibleReportTargets(player);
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

    public void openDirectPunishment(Player player, String name) {
        resolver.resolve(player, name, null, true, target -> {
            BooleanSupplier current = resolver.beginRequest(player.getUniqueId());
            ReportSubmission submission = reportManager.captureReport(player, target);
            plugin.getDatabaseManager().asyncRun(() -> {
                ReportRecord existing = reportManager.getPendingReportByReported(target.getUuid().toString());
                ReportRecord selected = existing != null ? existing
                        : ReportRecord.directPreview(submission, plugin.getChatManager().getRecentMessages(target));
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!current.getAsBoolean() || !player.isOnline() || !canUseDirectTarget(player, target)) return;
                    if (claimedByAnother(player, selected)) {
                        player.sendMessage(config.getMessage("gui.report-already-processed"));
                        return;
                    }
                    // 复用历史工单时仅本次菜单使用现名，不回写历史姓名。
                    selected.setDirectTarget(target);
                    openAdminGUINow(player, selected);
                });
            });
        });
    }

    public boolean canUseDirectTarget(Player player, ReportTarget target) {
        return player.hasPermission("aerreport.staff")
                || (target.getServer().equals(plugin.getServerName()) && player.hasPermission("aerreport.staff.main"));
    }

    public void openPanelGUI(Player player, int page) {
        openPanelGUI(player, page, reportManager.getStaffReportType(player.getUniqueId()));
    }

    public void openPanelGUI(Player player, int page, String reportType) {
        if (!player.hasPermission("aerreport.staff.main")) {
            player.closeInventory();
            return;
        }
        MenuConfig menuConfig = config.getMenuConfig("panel");
        if (menuConfig == null) return;
        BooleanSupplier current = resolver.beginRequest(player.getUniqueId());
        if (reportType != null) reportManager.setStaffReportType(player.getUniqueId(), reportType);
        final String type = reportType != null ? reportType : reportManager.getStaffReportType(player.getUniqueId());
        plugin.getDatabaseManager().asyncRun(() -> {
        int pageSize = menuConfig.getSlots("report").size();
        List<ReportRecord> reports = reportManager.getPendingReportsMerged(page, pageSize, type);
        int totalReports = reportManager.getPendingMergedCount(type);
        int totalPages = (int) Math.ceil((double) totalReports / pageSize);
        if (totalPages == 0) totalPages = 1;
        Bukkit.getScheduler().runTask(plugin, () -> {
        if (!current.getAsBoolean() || !player.isOnline() || !player.hasPermission("aerreport.staff.main")) return;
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
        Map<Integer, ReportRecord> pageCache = new HashMap<>();
        for (int i = 0; i < reports.size() && i < slots.size(); i++) {
            ReportRecord record = reports.get(i);
            ItemStack item = createReportItem(record, menuConfig);
            inv.setItem(slots.get(i), item);
            pageCache.put(slots.get(i), record);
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
        setButton(inv, menuConfig, plugin.isPatrolling(player.getUniqueId()) ? "volun_off" : "volun_on");
        InventoryView opened = player.openInventory(inv);
        if (opened != null) {
            windows.put(player.getUniqueId(), new MenuWindow(opened.getTopInventory(), false, pageCache));
            reportManager.setStaffPage(player.getUniqueId(), page);
        }
        });
        });
    }

    private ItemStack createReportItem(ReportRecord record, MenuConfig menuConfig) {
        List<String> lore = formatReportLore(record, menuConfig.getLore("report"));
        String name = menuConfig.getName("report").replace("{reportID}", String.valueOf(record.getId()));
        boolean working = record.isProcessing();
        String state = working ? "working" : "normal";
        String itemMaterial = menuConfig.getSection().getString("report.item." + state, working ? "REDSTONE" : "DIAMOND");
        int itemData = menuConfig.getData("report", state);
        String hint = menuConfig.getSection().getString("report.hint." + state,
                working ? "&c处理中，暂不可操作" : "&e左键处理 &7| &b右键追踪");
        lore.add(GUIUtils.colorize(hint));
        return GUIUtils.createItem(itemMaterial, 1, itemData, name, lore);
    }

    static List<String> formatReportLore(ReportRecord record, List<String> templates) {
        List<String> lore = new ArrayList<>(templates.size());
        String players = record.getMergedReporterNames() != null ? record.getMergedReporterNames() : record.getReporterName();
        String reasons = record.getMergedReasonNames() != null ? record.getMergedReasonNames() : record.getReasonName();
        String count = record.getMergedCount() > 0 ? String.valueOf(record.getMergedCount()) : String.valueOf(record.getReportCount());
        String chat = record.getChatMessages() == null ? "" : record.getChatMessages();
        for (String template : templates) {
            String line = template.replace("{server}", record.getServer())
                      .replace("{player}", players)
                      .replace("{reported}", record.getReportedName())
                      .replace("{reportCount}", count)
                      .replace("{reportCounts}", String.valueOf(record.getReportCounts()))
                      .replace("{reason}", reasons)
                      .replace("{reportTime}", record.getTimeWithSuffix())
                      .replace("{reportTimestamp}", String.valueOf(record.getReportTime()))
                      .replace("{reportTimeFormat}", record.getFormattedTime())
                      .replace("{reportType}", record.getReportType());
            int chatIndex = line.indexOf("{reportChat}");
            if (chatIndex < 0) {
                lore.add(line);
                continue;
            }
            // 客户端按 Lore 列表项换行。续行只继承模板样式，避免上一条消息的颜色影响下一条。
            String[] rows = line.replace("{reportChat}", chat).split("\r\n|\r|\n", -1);
            lore.add(rows[0]);
            if (rows.length > 1) {
                String style = ChatColor.getLastColors(line.substring(0, chatIndex));
                for (int i = 1; i < rows.length; i++) lore.add(style + rows[i]);
            }
        }
        return lore;
    }

    private boolean claimedByAnother(Player player, ReportRecord record) {
        return record.isProcessing() && !player.getUniqueId().toString().equalsIgnoreCase(record.getProcessingBy());
    }

    public boolean canManage(Player player, ReportRecord record) {
        if (record == null || !player.isOnline() || claimedByAnother(player, record)) return false;
        if (record.getDirectTarget() != null) return canUseDirectTarget(player, record.getDirectTarget());
        return player.hasPermission("aerreport.staff.main");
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

    // Bukkit 切换菜单时同步关闭旧窗口，登记新窗口必须放在 openInventory 返回之后。
    private MenuWindow openAdminInventory(Player player, ReportRecord record, Inventory inventory, boolean tracked) {
        UUID viewer = player.getUniqueId();
        if (reportManager.getSelectedReport(viewer) == record) directMenus.remove(viewer);
        InventoryView opened = player.openInventory(inventory);
        if (opened == null) return null;
        MenuWindow window = new MenuWindow(opened.getTopInventory(), tracked, null);
        windows.put(viewer, window);
        reportManager.setSelectedReport(viewer, record);
        if (record.getDirectTarget() != null) directMenus.put(viewer, opened.getTopInventory());
        return window;
    }

    public boolean closeDirectMenu(Player player, Inventory inventory) {
        UUID viewer = player.getUniqueId();
        if (!directMenus.remove(viewer, inventory)) return false;
        ReportRecord record = reportManager.getSelectedReport(viewer);
        reportManager.removeSelectedReport(viewer);
        if (record != null && record.getDirectTarget() != null) {
            reportManager.closeDirectReport(record, viewer.toString(), player.getName());
        }
        return true;
    }

    public void detachDirectMenu(UUID viewer) {
        directMenus.remove(viewer);
    }

    // 面板缓存命中时主线程直接开, 玩家信息异步查完再刷新已配置的物品
    public void openAdminGUINow(Player player, ReportRecord record) {
        openAdminGUI(player, record, false, false);
    }

    public void openTrackedGUI(Player player, ReportRecord record, boolean autoFollow) {
        openAdminGUI(player, record, true, autoFollow);
    }

    private void openAdminGUI(Player player, ReportRecord record, boolean tracked, boolean autoFollow) {
        if (!canManage(player, record)) return;
        resolver.cancel(player.getUniqueId());
        MenuConfig menuConfig = config.getMenuConfig(tracked ? "admin_track" : "admin");
        if (menuConfig == null) return;
        ReportTarget direct = record.getDirectTarget();
        String server = direct == null ? "查询中" : direct.getServer();
        String status = direct == null ? "查询中" : buildOnlineStatus(direct.getName(), server);
        Inventory inv = buildAdminInv(menuConfig, record, "..", "查询中", status, "查询中", server);
        if (tracked) {
            setButton(inv, menuConfig, "release");
            setButton(inv, menuConfig, menuConfig.trackKey(autoFollow));
            boolean patrol = plugin.isPatrolling(player.getUniqueId());
            setButton(inv, menuConfig, patrol ? "volun_off" : "volun_on");
        }
        MenuWindow opened = openAdminInventory(player, record, inv, tracked);
        if (opened == null) return;
        if (direct != null) putCachedPlayerServer(record.getReportedUuid(), server);
        plugin.getDatabaseManager().asyncRun(() -> {
            // 补充合并信息后回填 player 物品(显示合并组举报人/理由/数量)
            if (record.getId() > 0) reportManager.fillMergedInfo(record);
            PlayerInfo reporterInfo = reportManager.getOrCreatePlayerInfo(
                    java.util.UUID.fromString(record.getReporterUuid()), record.getReporterName());
            queryPlayerServers(java.util.UUID.fromString(record.getReporterUuid()),
                    java.util.UUID.fromString(record.getReportedUuid()), (reporterServer, reportedServer) -> {
                if (!player.isOnline() || windows.get(player.getUniqueId()) != opened
                        || reportManager.getSelectedReport(player.getUniqueId()) != record) return;
                if (reportedServer == null && direct != null) reportedServer = direct.getServer();
                putCachedPlayerServer(record.getReporterUuid(), reporterServer);
                putCachedPlayerServer(record.getReportedUuid(), reportedServer);
                Inventory top = opened.inventory;
                setAdminPlayerItem(top, menuConfig, record);
                setReporterItem(top, menuConfig, record,
                        reporterInfo != null ? String.valueOf(reporterInfo.getReportCount()) : "0",
                        buildOnlineStatus(record.getReporterName(), reporterServer),
                        reporterServer != null ? reporterServer : "未知");
                setReportedItem(top, menuConfig, record,
                        buildOnlineStatus(record.getReportedName(), reportedServer),
                        reportedServer != null ? reportedServer : "未知");
            });
        });
    }

    // 合并组字段优先, 单条回退
    private void setAdminPlayerItem(Inventory inv, MenuConfig menuConfig, ReportRecord record) {
        int slot = getSlot(menuConfig, "player");
        if (slot < 0 || slot >= inv.getSize()) return;
        List<String> playerLore = formatReportLore(record, menuConfig.getLore("player"));
        inv.setItem(slot, GUIUtils.createHead(menuConfig.getItem("player"), menuConfig.getData("player"),
                record.getReportedName(), menuConfig.getName("player").replace("{reportID}", String.valueOf(record.getId())),
                playerLore));
    }

    private void setReporterItem(Inventory inv, MenuConfig menuConfig, ReportRecord record, String rCount, String rOnline, String rCurrentServer) {
        int slot = getSlot(menuConfig, "report_player");
        if (slot < 0 || slot >= inv.getSize()) return;
        List<String> reporterLore = new ArrayList<>(menuConfig.getLore("report_player"));
        for (int i = 0; i < reporterLore.size(); i++) {
            String line = reporterLore.get(i);
            line = line.replace("{player}", record.getReporterName())
                      .replace("{r_server}", record.getServerWorld() == null ? "未知" : record.getServer())
                      .replace("{r_current_server}", rCurrentServer)
                      .replace("{r_reportCount}", rCount)
                      .replace("{r_online}", rOnline);
            reporterLore.set(i, line);
        }
        inv.setItem(slot, GUIUtils.createHead(menuConfig.getItem("report_player"), menuConfig.getData("report_player"),
                record.getReporterName(), menuConfig.getName("report_player").replace("{player}", record.getReporterName()),
                reporterLore));
    }

    private void setReportedItem(Inventory inv, MenuConfig menuConfig, ReportRecord record, String dOnline, String currentServer) {
        int slot = getSlot(menuConfig, "reported_player");
        if (slot < 0 || slot >= inv.getSize()) return;
        List<String> reportedLore = new ArrayList<>(menuConfig.getLore("reported_player"));
        for (int i = 0; i < reportedLore.size(); i++) {
            String line = reportedLore.get(i);
            line = line.replace("{server}", record.getServer())
                      .replace("{current_server}", currentServer)
                      .replace("{reported}", record.getReportedName())
                      .replace("{reportCount}", String.valueOf(record.getReportCount()))
                      .replace("{reportCounts}", String.valueOf(record.getReportCounts()))
                      .replace("{online}", dOnline);
            reportedLore.set(i, line);
        }
        inv.setItem(slot, GUIUtils.createHead(menuConfig.getItem("reported_player"), menuConfig.getData("reported_player"),
                record.getReportedName(), menuConfig.getName("reported_player").replace("{reported}", record.getReportedName()),
                reportedLore));
    }

    private Inventory buildAdminInv(MenuConfig menuConfig, ReportRecord record, String rCount, String rOnline, String dOnline, String rCurrentServer, String currentServer) {
        String title = menuConfig.getTitle().replace("{reported}", record.getReportedName());
        Inventory inv = Bukkit.createInventory(null, menuConfig.getSlot(), title);
        setAdminPlayerItem(inv, menuConfig, record);

        setButton(inv, menuConfig, "close");
        setReporterItem(inv, menuConfig, record, rCount, rOnline, rCurrentServer);
        setReportedItem(inv, menuConfig, record, dOnline, currentServer);
        setButton(inv, menuConfig, "exit");
        if (record.getId() > 0) setButton(inv, menuConfig, "cancel");
        setButton(inv, menuConfig, "teleport");
        setButton(inv, menuConfig, "ban365");
        setButton(inv, menuConfig, "ban14");

        List<ReasonConfig> reasonConfigs = config.getReasonList();
        List<Integer> slots = menuConfig.getSlots("reasons");
        for (int i = 0; slots != null && i < slots.size() && i < reasonConfigs.size(); i++) {
            ReasonConfig reason = reasonConfigs.get(i);
            ItemStack item = GUIUtils.createItem(reason.getItem(), 1, reason.getData(),
                    GUIUtils.colorize("&5" + reason.getName()),
                    Arrays.asList(GUIUtils.colorize("&9选择处罚" + reason.getName())));
            inv.setItem(slots.get(i), item);
        }
        return inv;
    }

    private void setButton(Inventory inventory, MenuConfig menu, String key) {
        int slot = getSlot(menu, key);
        if (slot < 0 || slot >= inventory.getSize()) return;
        inventory.setItem(slot, GUIUtils.createItem(menu.getItem(key), 1, menu.getData(key),
                menu.getName(key), menu.getLore(key)));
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
