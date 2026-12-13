package goshkow.addhead;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Notifies administrators about available updates.
 */
public final class AdminNoticeListener implements Listener {

    private final AddHeads plugin;

    public AdminNoticeListener(AddHeads plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        // Runs on the joining player's thread, which is the only place where
        // that player may be messaged on Folia.
        Schedulers.runForLater(plugin, event.getPlayer(), () -> {
            org.bukkit.entity.Player player = event.getPlayer();
            if (!player.isOnline()) {
                return;
            }
            boolean canSeeUpdateNotice = plugin.shouldReceiveUpdateNotifications(player);

            if (!canSeeUpdateNotice) {
                return;
            }

            plugin.getUpdateCheckerService().notifyPlayerIfPending(player);

            if (plugin.isTabPluginPresent() && !plugin.isTabFormattingCompatibilityEnabled()) {
                Schedulers.runAsync(plugin, () -> {
                    if (!plugin.isTabListFormattingLikelyEnabled() || plugin.isTabFormattingCompatibilityEnabled()) {
                        return;
                    }
                    Schedulers.runFor(plugin, player, () -> {
                        if (!player.isOnline() || plugin.isTabFormattingCompatibilityEnabled()) {
                            return;
                        }
                        player.sendMessage(plugin.message("TAB plugin detected with tablist-name-formatting.enabled=true. This mode can block AddHeads from adding heads over formatted tab names."));
                        player.sendMessage(plugin.message("If heads still do not appear, restart the server so TAB API compatibility can initialize, or disable TAB's tablist-name-formatting."));
                    });
                });
            }
        }, 40L);
    }
}
