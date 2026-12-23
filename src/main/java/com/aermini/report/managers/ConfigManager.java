package com.aermini.report.managers;

import com.aermini.report.AerReport;
import org.bukkit.ChatColor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ConfigManager {
    private static final Pattern BAN_COMMAND = Pattern.compile(
            "^\\s*\\[(?i:CONSOLE|COMMAND|CMD)]\\s+/?(?:[\\w.-]+:)?(?i:ban|tempban)\\s+"
                    + "(?:-[A-Za-z]+\\s+)*\\{reported\\}(?=\\s|$)");
    private static final Pattern OLD_BAN_DURATION = Pattern.compile(
            "(?:\\s+-[A-Za-z]+)*\\s+(3650(?:[dD]|天))(?=\\s|$)");
    private static final Pattern OLD_BUTTON_DAYS = Pattern.compile(
            "(?:(?<!\\d)|(?<=[&§]\\d))3650(?=\\s*(?:天|[dD](?!\\w)))");

    private final AerReport plugin;
    private FileConfiguration config;
    private MenuConfig trackingMenu;
    private FileConfiguration messageConfig;
    private File configFile;
    private File messageFile;
    private long cooldown;
    private Map<String, ReasonConfig> reasons;
    private List<String> specCommands;

    public ConfigManager(AerReport plugin) {
        this.plugin = plugin;
        this.reasons = new HashMap<>();
    }

    public void loadConfigs() {
        loadConfig();
        loadMessageConfig();
        loadReasons();
        loadSpecCommands();
    }

    // Spigot 1.8 的 File 重载可能使用系统编码，导致 UTF-8 的中文菜单和公告在 Windows 上乱码。
    private YamlConfiguration readYaml(File file) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(file.toPath()))).toString();
            return YamlConfiguration.loadConfiguration(new StringReader(text));
        } catch (CharacterCodingException legacy) {
            return YamlConfiguration.loadConfiguration(file);
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + file.getName() + " 失败", e);
        }
    }

    private void loadConfig() {
        if (configFile == null) configFile=new File(plugin.getDataFolder(), "config.yml");
        if (!configFile.exists()) plugin.saveResource("config.yml", false);
        config = readYaml(configFile);
        // 只迁移内存中的菜单，必须在加载默认布局前保留原槽位。
        migrateBanButton(config.getConfigurationSection("menu.admin"));
        migrateBanButton(config.getConfigurationSection("menu.admin_track"));
        trackingMenu = null;

        java.io.InputStream resource = plugin.getResource("config.yml");
        if (resource != null) {
            Reader defConfigStream = new InputStreamReader(resource, StandardCharsets.UTF_8);
            YamlConfiguration defConfig = YamlConfiguration.loadConfiguration(defConfigStream);
            // 设置 Bukkit 默认值前读取磁盘上的布局，避免默认处罚按钮覆盖旧版自定义槽位。
            ConfigurationSection admin = config.getConfigurationSection("menu.admin");
            ConfigurationSection tracked = config.getConfigurationSection("menu.admin_track");
            trackingMenu = MenuConfig.tracking(tracked != null ? tracked : admin,
                    defConfig.getConfigurationSection("menu.admin_track"));
            if (admin != null) {
                ConfigurationSection defaults = defConfig.getConfigurationSection("menu.admin");
                for (String key : defaults.getKeys(false)) {
                    if (defaults.isConfigurationSection(key) && !admin.contains(key)) defaults.set(key, null);
                }
            }
            config.setDefaults(defConfig);
        }
        cooldown = config.getLong("config.cooldown", 3000);
    }

    private static void migrateBanButton(ConfigurationSection menu) {
        if (menu == null || !menu.isConfigurationSection("ban3650")) return;
        if (!menu.contains("ban14")) {
            ConfigurationSection old = menu.getConfigurationSection("ban3650");
            ConfigurationSection button = menu.createSection("ban14");
            old.getValues(true).forEach((key, value) -> {
                if (!(value instanceof ConfigurationSection)) button.set(key, value);
            });
            button.set("name", newButtonText(old.getString("name", "&b封禁玩家14天")));
            if (old.isList("lore")) {
                List<String> lore = old.getStringList("lore");
                lore.replaceAll(ConfigManager::newButtonText);
                button.set("lore", lore);
            } else if (old.isString("lore")) {
                button.set("lore", newButtonText(old.getString("lore")));
            }
        }
        menu.set("ban3650", null);
    }

    private static String newButtonText(String text) {
        return OLD_BUTTON_DAYS.matcher(text).replaceAll("14");
    }

    /** 在替换玩家名之前识别指定被举报人的封禁动作。 */
    public static boolean isBanCommand(String action) {
        return action != null && BAN_COMMAND.matcher(action).lookingAt();
    }

    private static String migrateBanDuration(String action) {
        Matcher command = BAN_COMMAND.matcher(action);
        if (!command.lookingAt()) return action;
        // 只改目标之后的时长参数，保留理由、操作编号以及其他时长。
        Matcher duration = OLD_BAN_DURATION.matcher(action).region(command.end(), action.length());
        if (!duration.lookingAt()) return action;
        return action.substring(0, duration.start(1)) + "14d" + action.substring(duration.end(1));
    }

    private void loadMessageConfig() {
        if (messageFile == null) messageFile=new File(plugin.getDataFolder(), "message.yml");
        if (!messageFile.exists()) plugin.saveResource("message.yml", false);
        messageConfig = readYaml(messageFile);
        
        java.io.InputStream resource = plugin.getResource("message.yml");
        if (resource != null) {
            Reader defConfigStream = new InputStreamReader(resource, StandardCharsets.UTF_8);
            YamlConfiguration defConfig = YamlConfiguration.loadConfiguration(defConfigStream);
            messageConfig.setDefaults(defConfig);
        }
    }

    private void loadReasons() {
        reasons.clear();
        ConfigurationSection reasonsSection = config.getConfigurationSection("reasons");
        if (reasonsSection == null) return;
        for (String reasonId : reasonsSection.getKeys(false)) {
            ConfigurationSection reasonSection = reasonsSection.getConfigurationSection(reasonId);
            if (reasonSection == null) continue;
            String type = reasonSection.getString("type", "behaviour");
            String name = reasonSection.getString("name", reasonId);
            String item = reasonSection.getString("item", "STONE");
            int data = reasonSection.getInt("data", 0);
            List<String> punish = reasonSection.getStringList("punish");
            punish.replaceAll(ConfigManager::migrateBanDuration);
            reasons.put(reasonId, new ReasonConfig(reasonId, type, name, item, data, punish));
        }
    }

    private void loadSpecCommands() {
        specCommands = config.getStringList("config.teleport_commands");
        if (specCommands == null) specCommands=new ArrayList<>();
    }

    public void reloadConfigs() {
        loadConfigs();
        plugin.getLogger().info("配置文件已重载!");
    }

    public void saveConfig() {
        try {
            config.save(configFile);
        } catch (IOException e) {
            plugin.getLogger().severe("无法保存配置文件 -> " + e.getMessage());
        }
    }

    public FileConfiguration getConfig() {
        return config;
    }

    public FileConfiguration getMessageConfig() {
        return messageConfig;
    }

    public long getCooldown() {
        return cooldown;
    }

    public boolean isBanBroadcastEnabled() {
        return config.getBoolean("broadcast", true);
    }

    public int getMaxRepeat() {
        return config.getInt("settings.max-repeat", 3);
    }

    public Map<String, ReasonConfig> getReasons() {
        return reasons;
    }

    public ReasonConfig getReason(String reasonId) {
        return reasons.get(reasonId);
    }

    public List<ReasonConfig> getReasonList() {
        List<ReasonConfig> list = new ArrayList<>();
        ConfigurationSection reasonsSection = config.getConfigurationSection("reasons");
        if (reasonsSection == null) return list;
        
        for (String reasonId : reasonsSection.getKeys(false)) {
            if (reasons.containsKey(reasonId)) list.add(reasons.get(reasonId));
        }
        return list;
    }

    public List<String> getSpecCommands() {
        return specCommands;
    }

    public String getMessage(String path) {
        String message = messageConfig.getString(path);
        if (message == null) return "";
        return ChatColor.translateAlternateColorCodes('&', message);
    }

    public String getMessage(String path, Map<String, String> placeholders) {
        String message = getMessage(path);
        if (placeholders != null) {
            for (Map.Entry<String, String> entry : placeholders.entrySet()) {
                message = message.replace("{" + entry.getKey() + "}", entry.getValue());
            }
        }
        return message;
    }

    public MenuConfig getMenuConfig(String menuName) {
        if ("admin_track".equals(menuName) && trackingMenu != null) return trackingMenu;
        ConfigurationSection section = config.getConfigurationSection("menu." + menuName);
        if (section == null) return null;
        return new MenuConfig(section);
    }

    public static class ReasonConfig {
        private final String id;
        private final String type;
        private final String name;
        private final String item;
        private final int data;
        private final List<String> punish;

        public ReasonConfig(String id, String type, String name, String item, int data, List<String> punish) {
            this.id = id;
            this.type = type;
            this.name = name;
            this.item = item;
            this.data = data;
            this.punish = punish;
        }

        public String getId() { return id; }
        public String getType() { return type; }
        public String getName() { return name; }
        public String getItem() { return item; }
        public int getData() { return data; }
        public List<String> getPunish() { return punish; }
    }

    public static class MenuConfig {
        private final ConfigurationSection section;

        public MenuConfig(ConfigurationSection section) {
            this.section = section;
        }

        // 旧版 SnakeYAML 会把未加引号的 on/off 读作 true/false。
        public String trackKey(boolean enabled) {
            String key = enabled ? "track.on" : "track.off";
            String alias = "track." + enabled;
            return !section.isConfigurationSection(key) && section.isConfigurationSection(alias) ? alias : key;
        }

        static MenuConfig tracking(ConfigurationSection layout, ConfigurationSection defaults) {
            if (layout == null) return new MenuConfig(defaults);
            // 独立副本只在运行时补齐追踪按钮，不修改普通处罚菜单和用户文件。
            YamlConfiguration copy = new YamlConfiguration();
            layout.getValues(true).forEach((key, value) -> {
                if (!(value instanceof ConfigurationSection)) copy.set(key, value);
            });
            if (!copy.contains("slot")) copy.set("slot", defaults.getInt("slot"));
            if (!copy.contains("title")) copy.set("title", defaults.getString("title"));
            MenuConfig menu = new MenuConfig(copy);
            Set<Integer> occupied = new HashSet<>();
            for (String key : copy.getKeys(false)) {
                if (!key.equals("track") && !key.equals("release") && !key.equals("volun_on") && !key.equals("volun_off")) {
                    occupied.addAll(menu.getSlots(key));
                }
            }
            menu.addButtons(defaults, occupied, "release");
            menu.addButtons(defaults, occupied, menu.trackKey(true), menu.trackKey(false));
            menu.addButtons(defaults, occupied, "volun_on", "volun_off");
            return menu;
        }

        // 同一开关的两种状态允许共用槽位，其他按钮（包括自定义处罚理由）必须避让。
        private void addButtons(ConfigurationSection defaults, Set<Integer> occupied, String... keys) {
            Set<Integer> assigned = new HashSet<>();
            for (String key : keys) {
                String standard = key.replace("track.true", "track.on").replace("track.false", "track.off");
                ConfigurationSection button = defaults.getConfigurationSection(standard);
                button.getValues(false).forEach((field, value) -> {
                    String path = key + "." + field;
                    if (!section.contains(path)) section.set(path, value);
                });
                List<Integer> slots = getSlots(key);
                int slot = slots.isEmpty() ? -1 : slots.get(0);
                if (slot < 0 || slot >= getSlot() || occupied.contains(slot)) {
                    slot = 0;
                    while (slot < getSlot() && occupied.contains(slot)) slot++;
                    if (slot == getSlot() && slot < 54) section.set("slot", slot + 9);
                }
                if (slot < getSlot()) assigned.add(slot);
                section.set(key + ".slot", slot < getSlot() ? Collections.singletonList(slot) : Collections.emptyList());
            }
            occupied.addAll(assigned);
        }

        public int getSlot() {
            return section.getInt("slot", 54);
        }

        public String getTitle() {
            return ChatColor.translateAlternateColorCodes('&', section.getString("title", "菜单"));
        }

        public ConfigurationSection getSection() {
            return section;
        }

        public List<Integer> getSlots(String itemName) {
            List<Integer> slots = new ArrayList<>();
            
            String slotPath = itemName + ".slot";
            Object rawValue = section.get(slotPath);
            if (rawValue == null) {
                ConfigurationSection itemSection = section.getConfigurationSection(itemName);
                if (itemSection != null) {
                    rawValue = itemSection.get("slot");
                }
            }
            
            List<Integer> slotList = section.getIntegerList(slotPath);
            if (!slotList.isEmpty()) {
                slots.addAll(slotList);
                return slots;
            }
            
            ConfigurationSection itemSection = section.getConfigurationSection(itemName);
            if (itemSection != null) {
                List<Integer> itemSlotList = itemSection.getIntegerList("slot");
                if (!itemSlotList.isEmpty()) {
                    slots.addAll(itemSlotList);
                    return slots;
                }
                
                int singleSlot = itemSection.getInt("slot", -1);
                if (singleSlot >= 0) {
                    slots.add(singleSlot);
                    return slots;
                }
            }
            
            int singleSlot = section.getInt(slotPath, -1);
            if (singleSlot >= 0) {
                slots.add(singleSlot);
                return slots;
            }
            
            List<String> stringList = section.getStringList(slotPath);
            if (!stringList.isEmpty()) {
                for (String s : stringList) {
                    try {
                        slots.add(Integer.parseInt(s));
                    } catch (NumberFormatException ignored) {}
                }
                return slots;
            }
            return slots;
        }

        public String getItem(String itemName) {
            Object itemObj = section.get(itemName + ".item");
            if (itemObj == null) return null;
            if (itemObj instanceof String) {
                if (itemName.startsWith("track.") && "DRY".equalsIgnoreCase((String) itemObj)) return "351";
                return (String) itemObj;
            } else if (itemObj instanceof ConfigurationSection) {
                return section.getString(itemName + ".item.normal", "DIAMOND");
            }
            return section.getString(itemName + ".item", "STONE");
        }

        public String getItem(String itemName, String state) {
            Object itemObj = section.get(itemName + ".item");
            if (itemObj == null) return null;
            if (itemObj instanceof ConfigurationSection) {
                return section.getString(itemName + ".item." + state,
                        section.getString(itemName + ".item.normal", "DIAMOND"));
            }
            return section.getString(itemName + ".item", "STONE");
        }

        public int getData(String itemName) {
            return section.getInt(itemName + ".data", 0);
        }

        public int getData(String itemName, String state) {
            Object itemObj = section.get(itemName + ".item");
            if (itemObj instanceof ConfigurationSection) {
                return section.getInt(itemName + ".data." + state, 0);
            }
            return section.getInt(itemName + ".data", 0);
        }

        public String getName(String itemName) {
            return ChatColor.translateAlternateColorCodes('&', section.getString(itemName + ".name", itemName));
        }

        public List<String> getLore(String itemName) {
            Object loreObj = section.get(itemName + ".lore");
            List<String> coloredLore = new ArrayList<>();
            
            if (loreObj instanceof String) {
                coloredLore.add(ChatColor.translateAlternateColorCodes('&', (String) loreObj));
            } else if (loreObj instanceof List) {
                List<String> lore = section.getStringList(itemName + ".lore");
                for (String line : lore) {
                    coloredLore.add(ChatColor.translateAlternateColorCodes('&', line));
                }
            }
            return coloredLore;
        }
    }

    public List<String> getReturnServerWhitelist() {
        return config.getStringList("settings.return-server-whitelist");
    }

    public String getReturnServer() {
        return config.getString("settings.return-server", "lobby");
    }

    public List<String> getExitObserverCommands() {
        return config.getStringList("settings.exit-observer-commands");
    }
}
