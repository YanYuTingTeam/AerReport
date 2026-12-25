package com.aermini.report;

import com.aermini.report.commands.ReportCommand;
import com.aermini.report.gui.GUIManager;
import com.aermini.report.managers.ConfigManager;
import com.aermini.report.managers.ReportManager;
import com.aermini.report.utils.GUIUtils;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ReportVisibilityTest {
    private final AerReport plugin = mock(AerReport.class);
    private final ConfigManager config = mock(ConfigManager.class);
    private final ReportManager reports = new ReportManager(plugin);
    private final Player viewer = player("Viewer");
    private final Player staff = player("Patrol");
    private final Player visible = player("Player");
    private MockedStatic<Bukkit> bukkit;
    private GUIManager gui;
    private ReportCommand command;

    private static Player player(String name) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(true);
        return player;
    }

    @Before
    public void setUp() {
        when(plugin.getConfigManager()).thenReturn(config);
        when(plugin.getReportManager()).thenReturn(reports);
        when(config.getMessage("player_offline")).thenReturn("offline");
        gui = new GUIManager(plugin);
        when(plugin.getGUIManager()).thenReturn(gui);
        command = new ReportCommand(plugin);
        when(viewer.canSee(any(Player.class))).thenReturn(true);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getOnlinePlayers).thenAnswer(invocation -> Arrays.asList(staff, visible, viewer));
        bukkit.when(() -> Bukkit.getPlayerExact("Patrol")).thenReturn(staff);
    }

    @After
    public void tearDown() {
        bukkit.close();
    }

    private void assertHidden() {
        assertEquals(Arrays.asList(visible, viewer), reports.getVisibleReportTargets(viewer));
        assertEquals(Collections.singletonList("Player"),
                command.onTabComplete(viewer, null, "report", new String[]{"p"}));
        assertTrue(command.onTabComplete(viewer, null, "r", new String[]{"pat"}).isEmpty());
        command.onCommand(viewer, null, "r", new String[]{"Patrol"});
        verify(viewer).sendMessage("offline");
        verify(viewer, never()).openInventory(any(Inventory.class));
        assertNull(gui.getSelectedPlayer(viewer));
    }

    @Test
    public void patrolIsHiddenBeforeHidePlayerAndVisibleAgainAfterExit() {
        UUID id = staff.getUniqueId();
        when(plugin.isPatrolling(id)).thenReturn(true);
        assertHidden();
        when(plugin.isPatrolling(id)).thenReturn(false);
        assertSame(staff, reports.findVisibleReportTarget(viewer, "Patrol"));
        assertEquals(Arrays.asList("Patrol", "Player"),
                command.onTabComplete(viewer, null, "report", new String[]{"P"}));
    }

    @Test
    public void joinMetadataHidesStaffWhilePatrolStateIsLoading() {
        when(staff.hasMetadata("aerreport:patrol")).thenReturn(true);
        assertHidden();
    }

    @Test
    public void bukkitVisibilityIsSpecificToTheViewer() {
        when(viewer.canSee(staff)).thenReturn(false);
        assertHidden();
        when(visible.canSee(staff)).thenReturn(true);
        assertSame(staff, reports.findVisibleReportTarget(visible, "Patrol"));
    }

    @Test
    public void hiddenPlayersDoNotOccupySlotsOrCreateExtraPages() {
        UUID id = staff.getUniqueId();
        when(plugin.isPatrolling(id)).thenReturn(true);
        ConfigManager.MenuConfig menu = mock(ConfigManager.MenuConfig.class);
        when(config.getMenuConfig("reports")).thenReturn(menu);
        when(menu.getTitle()).thenReturn("reports");
        when(menu.getSlot()).thenReturn(9);
        when(menu.getSlots("player")).thenReturn(Arrays.asList(0, 1));
        when(menu.getSlots("next")).thenReturn(Collections.singletonList(8));
        when(menu.getName("player")).thenReturn("{players}");
        when(menu.getItem("player")).thenReturn("STEVE_HEAD");
        Inventory inv = mock(Inventory.class);
        bukkit.when(() -> Bukkit.createInventory(null, 9, "reports")).thenReturn(inv);
        try (MockedStatic<GUIUtils> items = mockStatic(GUIUtils.class)) {
            gui.openReportsGUI(viewer, 2);
            assertEquals(1, reports.getPlayerPage(viewer.getUniqueId()));
            items.verify(() -> GUIUtils.createHead(eq("STEVE_HEAD"), eq("Player"), eq("Player"), anyList()));
            items.verify(() -> GUIUtils.createHead(eq("STEVE_HEAD"), eq("Viewer"), eq("Viewer"), anyList()));
            items.verifyNoMoreInteractions();
            verify(viewer).openInventory(inv);
        }
    }
}
