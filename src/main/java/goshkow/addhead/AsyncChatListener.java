package goshkow.addhead;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Prepends a head object to the fully rendered chat message.
 *
 * <p>The listener runs at monitor priority so the plugin decorates the final
 * component without breaking formatting, links, hovers, or click events.</p>
 */
public final class AsyncChatListener implements Listener {

    private final AddHeads plugin;
    private final SkinService skinService;

    public AsyncChatListener(AddHeads plugin, SkinService skinService) {
        this.plugin = plugin;
        this.skinService = skinService;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!plugin.isChatFeatureEnabled()) {
            return;
        }
        java.util.UUID senderId = event.getPlayer().getUniqueId();
        String senderName = event.getPlayer().getName();
        skinService.refreshLater(senderId, senderName, 1L);
        skinService.refreshLater(senderId, senderName, 20L);
        skinService.refreshLater(senderId, senderName, 60L);

        Component headPrefix = Utils.createHeadPrefix(
                skinService,
                senderId,
                senderName,
                plugin.getChatHeadSpacing(),
                plugin.isChatHeadShadowEnabled()
        );
        ChatRenderer currentRenderer = event.renderer();
        event.renderer((source, sourceDisplayName, message, viewer) -> {
            Component rendered = currentRenderer.render(source, sourceDisplayName, message, viewer);
            if (!plugin.shouldRenderChatHeadFor(viewer)) {
                return rendered;
            }
            return headPrefix.append(rendered);
        });
    }
}
