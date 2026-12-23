package com.aermini.report.commands;

import com.aermini.report.AerReport;
import com.aermini.report.gui.GUIManager;
import com.aermini.report.managers.ReportTargetResolver;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public class VolunteerNCommand implements CommandExecutor {
    private final AerReport plugin;
    private final GUIManager guiManager;
    public VolunteerNCommand(AerReport plugin) {
        this.plugin = plugin;
        this.guiManager = plugin.getGUIManager();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player)) {
            sender.sendMessage(plugin.getConfigManager().getMessage("common.player-only"));
            return true;
        }
        Player player = (Player) sender;
        if (!ReportTargetResolver.canPunish(player)) {
            sender.sendMessage(plugin.getConfigManager().getMessage("common.no-permission"));
            return true;
        }
        // 旧版 Bukkit 按单个空格拆分命令，连续空格会产生空参数。
        for (String arg : args) {
            String name = arg.trim();
            if (name.isEmpty()) continue;
            guiManager.openDirectPunishment(player, name);
            return true;
        }
        guiManager.openPunishSelectGUI(player, 1);
        return true;
    }
}
