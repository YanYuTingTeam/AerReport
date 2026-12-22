package com.aermini.report.commands;

import com.aermini.report.AerReport;
import com.aermini.report.gui.GUIManager;
import com.aermini.report.managers.ReportManager;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.util.StringUtil;

import java.util.ArrayList;
import java.util.List;

public class ReportCommand implements TabExecutor {
    private final AerReport plugin;
    private final ReportManager reportManager;
    private final GUIManager guiManager;

    public ReportCommand(AerReport plugin) {
        this.plugin = plugin;
        this.reportManager = plugin.getReportManager();
        this.guiManager = plugin.getGUIManager();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player)) {
            sender.sendMessage(plugin.getConfigManager().getMessage("common.player-only"));
            return true;
        }
        Player player = (Player) sender;
        if (reportManager.isInCooldown(player.getUniqueId())) {
            String msg = plugin.getConfigManager().getMessage("cooldown");
            player.sendMessage(msg);
            return true;
        }
        openReport(player, args);
        return true;
    }

    private void openReport(Player player, String[] args) {
        if (args.length == 0) {
            guiManager.openReportsGUI(player, 1);
            return;
        }
        guiManager.openReportReasonGUI(player, args[0]);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> names = new ArrayList<>();
        if (!(sender instanceof Player) || args.length != 1) return names;
        for (Player target : reportManager.getVisibleReportTargets((Player) sender)) {
            if (StringUtil.startsWithIgnoreCase(target.getName(), args[0])) names.add(target.getName());
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }
}
