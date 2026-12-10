package com.aermini.report.commands;

import com.aermini.report.AerReport;
import com.aermini.report.gui.GUIManager;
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
        if (!player.hasPermission("aerreport.staff.main")) {
            sender.sendMessage(plugin.getConfigManager().getMessage("common.no-permission"));
            return true;
        }
        if (args.length == 0) {
            guiManager.openPunishSelectGUI(player, 1);
        } else if (args.length == 1) {
            guiManager.openPunishTarget(player, args[0]);
        } else {
            return false;
        }
        return true;
    }
}
