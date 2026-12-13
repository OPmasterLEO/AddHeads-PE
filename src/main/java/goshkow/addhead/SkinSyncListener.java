package goshkow.addhead;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class SkinSyncListener implements Listener {

    private final AddHeads plugin;
    private final SkinService skinService;
    private final ConcurrentMap<UUID, List<Schedulers.Handle>> pendingJoinTasks = new ConcurrentHashMap<>();

    public SkinSyncListener(AddHeads plugin, SkinService skinService) {
        this.plugin = plugin;
        this.skinService = skinService;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        String playerName = player.getName();

        cancelJoinTasks(playerId);
        plugin.captureTabBaseName(player);
        plugin.syncPremiumDefaults(player);
        plugin.refreshTabView(player);
        plugin.refreshTabListName(player);
        skinService.refresh(playerId, playerName);

        List<Schedulers.Handle> handles = List.of(
                plugin.refreshTabViewLater(player, 10L),
                plugin.refreshTabListNameLater(player, 10L),
                plugin.refreshTabViewLater(player, 40L),
                plugin.refreshTabListNameLater(player, 40L),
                plugin.refreshTabViewLater(player, 100L),
                plugin.refreshTabListNameLater(player, 100L),
                plugin.refreshTabViewLater(player, 200L),
                plugin.refreshTabListNameLater(player, 200L),
                plugin.refreshTabViewLater(player, 400L),
                plugin.refreshTabListNameLater(player, 400L),
                skinService.refreshLater(playerId, playerName, 10L),
                skinService.refreshLater(playerId, playerName, 40L),
                skinService.refreshLater(playerId, playerName, 100L),
                skinService.refreshLater(playerId, playerName, 200L),
                skinService.refreshLater(playerId, playerName, 400L)
        );
        pendingJoinTasks.put(playerId, handles);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        cancelJoinTasks(playerId);
        skinService.invalidate(playerId);
        plugin.forgetTabBaseName(playerId);
    }

    public void clear() {
        for (UUID playerId : pendingJoinTasks.keySet()) {
            cancelJoinTasks(playerId);
        }
    }

    private void cancelJoinTasks(UUID playerId) {
        List<Schedulers.Handle> handles = pendingJoinTasks.remove(playerId);
        if (handles == null) {
            return;
        }
        for (Schedulers.Handle handle : handles) {
            if (handle != null) {
                handle.cancel();
            }
        }
    }
}
