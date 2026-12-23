package com.aermini.report.managers;

import com.aermini.report.AerReport;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/** 只在打开举报选人菜单时访问 BedwarsRel，不缓存对局或玩家状态。 */
final class BedwarsReportFilter {
    private final AerReport plugin;
    private Plugin bedwars;
    private Api api;
    private boolean warned;

    BedwarsReportFilter(AerReport plugin) {
        this.plugin = plugin;
    }

    List<Player> filter(Player viewer, List<Player> candidates) {
        PluginManager plugins = Bukkit.getPluginManager();
        Plugin current = plugins == null ? null : plugins.getPlugin("BedwarsRel");
        if (current != bedwars) {
            bedwars = current;
            api = null;
            warned = false;
        }
        if (bedwars == null || !bedwars.isEnabled()) return candidates;
        try {
            if (api == null) api = new Api(bedwars);
            return api.participants(bedwars, viewer, candidates);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            // 插件已启用却无法确认对局时，不能把其他场次的名单放进菜单。
            if (!warned) {
                plugin.getLogger().warning("无法读取 BedwarsRel 对局，举报选人列表暂时为空。原因：" + e);
                warned = true;
            }
            return Collections.emptyList();
        }
    }

    private static final class Api {
        private final Method getManager, getGame, getState, getPlayerTeam, isSpectator, getWaitingToSpec;

        Api(Plugin bedwars) throws NoSuchMethodException {
            getManager = bedwars.getClass().getMethod("getGameManager");
            getGame = getManager.getReturnType().getMethod("getGameOfPlayer", Player.class);
            Class<?> game = getGame.getReturnType();
            getState = game.getMethod("getState");
            getPlayerTeam = game.getMethod("getPlayerTeam", Player.class);
            isSpectator = game.getMethod("isSpectator", Player.class);
            Method waiting;
            try {
                waiting = game.getMethod("getWaitingToSpec");
            } catch (NoSuchMethodException ignored) {
                waiting = null; // 旧版没有等待阶段主动选择旁观的功能。
            }
            getWaitingToSpec = waiting;
        }

        List<Player> participants(Plugin bedwars, Player viewer, List<Player> candidates)
                throws ReflectiveOperationException {
            Object manager = getManager.invoke(bedwars);
            Object game = manager == null ? null : getGame.invoke(manager, viewer);
            if (game == null) return Collections.emptyList();
            String state = ((Enum<?>) getState.invoke(game)).name();
            boolean running = "RUNNING".equals(state);
            if (!running && !"WAITING".equals(state)) return Collections.emptyList();

            Collection<?> waitingSpectators = !running && getWaitingToSpec != null
                    ? (Collection<?>) getWaitingToSpec.invoke(game) : Collections.emptyList();
            List<Player> result = new ArrayList<>();
            for (Player target : candidates) {
                // 淘汰转旁观后可能仍保留队名。普通死亡待重生时则仍是参赛者。
                if (getGame.invoke(manager, target) != game || (boolean) isSpectator.invoke(game, target)) continue;
                if (running ? getPlayerTeam.invoke(game, target) == null : waitingSpectators.contains(target)) continue;
                result.add(target);
            }
            return result;
        }
    }
}
