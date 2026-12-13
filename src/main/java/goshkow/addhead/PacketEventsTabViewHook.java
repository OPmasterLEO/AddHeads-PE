package goshkow.addhead;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.ConnectionState;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfo;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scoreboard.Team;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class PacketEventsTabViewHook {

    private final AddHeads plugin;
    private final ConcurrentMap<UUID, ConcurrentMap<UUID, Component>> viewerBaseNames = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private volatile PacketEventsAPI<?> packetEventsApi;
    private volatile PacketListenerCommon packetListener;

    public PacketEventsTabViewHook(AddHeads plugin) {
        this.plugin = plugin;
    }

    public boolean start() {
        synchronized (lifecycleLock) {
            if (packetEventsApi != null && packetListener != null) {
                return true;
            }
            Plugin packetEventsPlugin = Bukkit.getPluginManager().getPlugin("packetevents");
            if (packetEventsPlugin == null || !packetEventsPlugin.isEnabled()) {
                plugin.getLogger().warning("PacketEvents not found. Falling back to global player-list head rendering.");
                return false;
            }

            PacketEventsAPI<?> api = PacketEvents.getAPI();
            if (api == null || !api.isInitialized() || api.isTerminated()) {
                plugin.getLogger().warning("PacketEvents found, but its API is not initialized. Falling back to global player-list head rendering.");
                return false;
            }

            packetEventsApi = api;
            packetListener = api.getEventManager().registerListener(new PacketListenerAbstract(PacketListenerPriority.HIGHEST) {
                @Override
                public void onPacketSend(PacketSendEvent event) {
                    if (event.isCancelled()) {
                        return;
                    }
                    if (event.getPacketType() == PacketType.Play.Server.PLAYER_INFO_UPDATE) {
                        rewritePlayerInfoUpdatePacket(event);
                    } else if (event.getPacketType() == PacketType.Play.Server.PLAYER_INFO) {
                        rewriteLegacyPlayerInfoPacket(event);
                    }
                }
            });
            plugin.getLogger().info("PacketEvents detected. Viewer-based tab head rendering is enabled.");
            return true;
        }
    }

    public void stop() {
        synchronized (lifecycleLock) {
            PacketEventsAPI<?> api = packetEventsApi;
            PacketListenerCommon listener = packetListener;
            packetListener = null;
            packetEventsApi = null;
            if (api != null && listener != null) {
                api.getEventManager().unregisterListener(listener);
            }
            viewerBaseNames.clear();
        }
    }

    public void forgetPlayer(UUID playerId) {
        if (playerId == null) {
            return;
        }
        viewerBaseNames.remove(playerId);
        for (Map<UUID, Component> entries : viewerBaseNames.values()) {
            entries.remove(playerId);
        }
    }

    public void refreshAllViewers() {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            refreshViewer(viewer);
        }
    }

    public void refreshViewer(Player viewer) {
        PacketEventsAPI<?> api = packetEventsApi;
        if (viewer == null || api == null || api.isTerminated()) {
            return;
        }

        List<Player> targets = new ArrayList<>(Bukkit.getOnlinePlayers());
        sendDisplayNameUpdate(api, viewer, targets);
    }

    public void refreshEntryForAllViewers(Player target) {
        PacketEventsAPI<?> api = packetEventsApi;
        if (target == null || api == null || api.isTerminated()) {
            return;
        }
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            sendDisplayNameUpdate(api, viewer, List.of(target));
        }
    }

    private void rewritePlayerInfoUpdatePacket(PacketSendEvent event) {
        if (isTabApiManagingFormatting()) {
            return;
        }
        Player viewer = resolveViewer(event);
        if (viewer == null || !plugin.shouldRenderTabHeadFor(viewer)) {
            return;
        }

        WrapperPlayServerPlayerInfoUpdate packet = new WrapperPlayServerPlayerInfoUpdate(event);
        EnumSet<WrapperPlayServerPlayerInfoUpdate.Action> actions = packet.getActions();
        if (actions == null || (!actions.contains(WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER)
                && !actions.contains(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME))) {
            return;
        }

        List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> entries = packet.getEntries();
        if (entries == null || entries.isEmpty()) {
            return;
        }

        boolean changed = false;
        for (WrapperPlayServerPlayerInfoUpdate.PlayerInfo entry : entries) {
            if (entry == null) {
                continue;
            }
            if (rewriteUpdateEntryForViewer(viewer, entry)) {
                changed = true;
            }
        }

        if (!changed) {
            return;
        }

        if (!actions.contains(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME)) {
            actions.add(WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME);
            packet.setActions(actions);
        }
        event.markForReEncode(true);
    }

    private void rewriteLegacyPlayerInfoPacket(PacketSendEvent event) {
        if (isTabApiManagingFormatting()) {
            return;
        }
        Player viewer = resolveViewer(event);
        if (viewer == null || !plugin.shouldRenderTabHeadFor(viewer)) {
            return;
        }

        WrapperPlayServerPlayerInfo packet = new WrapperPlayServerPlayerInfo(event);
        WrapperPlayServerPlayerInfo.Action action = packet.getAction();
        if (action != WrapperPlayServerPlayerInfo.Action.ADD_PLAYER
                && action != WrapperPlayServerPlayerInfo.Action.UPDATE_DISPLAY_NAME) {
            return;
        }

        List<WrapperPlayServerPlayerInfo.PlayerData> entries = packet.getPlayerDataList();
        if (entries == null || entries.isEmpty()) {
            return;
        }

        boolean changed = false;
        for (WrapperPlayServerPlayerInfo.PlayerData entry : entries) {
            if (entry == null) {
                continue;
            }
            if (rewriteLegacyEntryForViewer(viewer, entry)) {
                changed = true;
            }
        }

        if (!changed) {
            return;
        }

        event.markForReEncode(true);
    }

    private boolean rewriteUpdateEntryForViewer(Player viewer, WrapperPlayServerPlayerInfoUpdate.PlayerInfo entry) {
        if (entry == null || isTabApiManagingFormatting()) {
            return false;
        }

        UserProfile profile = entry.getGameProfile();
        UUID targetId = profile != null ? profile.getUUID() : null;
        String targetName = resolveProfileName(profile, targetId);

        Component base = resolveBaseComponent(viewer, targetId, targetName, entry.getDisplayName());
        rememberBaseComponent(viewer, targetId, base);

        Component display = plugin.shouldRenderTabHeadFor(viewer)
                ? Utils.prependTabHead(
                plugin.getSkinService(),
                base,
                targetId,
                targetName,
                plugin.getTabHeadSpacing(),
                plugin.isTabHeadShadowEnabled()
        )
                : base;

        entry.setDisplayName(display);
        return true;
    }

    private boolean rewriteLegacyEntryForViewer(Player viewer, WrapperPlayServerPlayerInfo.PlayerData entry) {
        if (entry == null || isTabApiManagingFormatting()) {
            return false;
        }

        UserProfile profile = entry.getUserProfile();
        UUID targetId = profile != null ? profile.getUUID() : null;
        String targetName = resolveProfileName(profile, targetId);

        Component base = resolveBaseComponent(viewer, targetId, targetName, entry.getDisplayName());
        rememberBaseComponent(viewer, targetId, base);

        Component display = plugin.shouldRenderTabHeadFor(viewer)
                ? Utils.prependTabHead(
                plugin.getSkinService(),
                base,
                targetId,
                targetName,
                plugin.getTabHeadSpacing(),
                plugin.isTabHeadShadowEnabled()
        )
                : base;

        entry.setDisplayName(display);
        return true;
    }

    private WrapperPlayServerPlayerInfoUpdate.PlayerInfo buildUpdateEntryForViewer(PacketEventsAPI<?> api, Player viewer, Player target) {
        if (viewer == null || target == null || isTabApiManagingFormatting()) {
            return null;
        }

        UserProfile profile = buildUserProfile(api, target);
        Component display = buildDisplayComponent(viewer, target);
        return new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                profile,
                true,
                resolvePing(target),
                resolveGameMode(target),
                display,
                null,
                0,
                true
        );
    }

    private WrapperPlayServerPlayerInfo.PlayerData buildLegacyEntryForViewer(PacketEventsAPI<?> api, Player viewer, Player target) {
        if (viewer == null || target == null || isTabApiManagingFormatting()) {
            return null;
        }

        UserProfile profile = buildUserProfile(api, target);
        Component display = buildDisplayComponent(viewer, target);
        return new WrapperPlayServerPlayerInfo.PlayerData(
                display,
                profile,
                resolveGameMode(target),
                resolvePing(target)
        );
    }

    private Component buildDisplayComponent(Player viewer, Player target) {
        Component base = resolveBaseComponent(viewer, target.getUniqueId(), target.getName(), null);
        rememberBaseComponent(viewer, target.getUniqueId(), base);
        return plugin.shouldRenderTabHeadFor(viewer)
                ? Utils.prependTabHead(
                plugin.getSkinService(),
                base,
                target.getUniqueId(),
                target.getName(),
                plugin.getTabHeadSpacing(),
                plugin.isTabHeadShadowEnabled()
        )
                : base;
    }

    private void sendDisplayNameUpdate(PacketEventsAPI<?> api, Player viewer, List<Player> targets) {
        if (viewer == null || !viewer.isOnline() || targets == null || targets.isEmpty()
                || api == null || api.isTerminated()) {
            return;
        }

        User user = api.getPlayerManager().getUser(viewer);
        if (user == null || user.getEncoderState() != ConnectionState.PLAY) {
            return;
        }

        PacketWrapper<?> packet;
        if (usesPlayerInfoUpdate(api)) {
            List<WrapperPlayServerPlayerInfoUpdate.PlayerInfo> entries = new ArrayList<>(targets.size());
            for (Player target : targets) {
                WrapperPlayServerPlayerInfoUpdate.PlayerInfo entry = buildUpdateEntryForViewer(api, viewer, target);
                if (entry != null) {
                    entries.add(entry);
                }
            }
            if (entries.isEmpty()) {
                return;
            }
            packet = new WrapperPlayServerPlayerInfoUpdate(
                    EnumSet.of(
                            WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_DISPLAY_NAME,
                            WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED
                    ),
                    entries
            );
        } else {
            List<WrapperPlayServerPlayerInfo.PlayerData> entries = new ArrayList<>(targets.size());
            for (Player target : targets) {
                WrapperPlayServerPlayerInfo.PlayerData entry = buildLegacyEntryForViewer(api, viewer, target);
                if (entry != null) {
                    entries.add(entry);
                }
            }
            if (entries.isEmpty()) {
                return;
            }
            packet = new WrapperPlayServerPlayerInfo(
                    WrapperPlayServerPlayerInfo.Action.UPDATE_DISPLAY_NAME,
                    entries
            );
        }

        try {
            user.sendPacketSilently(packet);
        } catch (Exception exception) {
            plugin.getLogger().warning("Failed to refresh viewer-specific tab entry for " + viewer.getName() + ": " + exception.getMessage());
        }
    }

    private boolean isTabApiManagingFormatting() {
        TabApiBridge bridge = plugin.getTabApiBridge();
        return bridge != null && bridge.isManagingTabFormatting();
    }

    private Player resolveViewer(PacketSendEvent event) {
        if (event == null) {
            return null;
        }
        Object rawPlayer = event.getPlayer();
        if (rawPlayer instanceof Player player) {
            return player;
        }
        User user = event.getUser();
        if (user != null && user.getUUID() != null) {
            return Bukkit.getPlayer(user.getUUID());
        }
        return null;
    }

    private UserProfile buildUserProfile(PacketEventsAPI<?> api, Player target) {
        if (usesPlayerInfoUpdate(api)) {
            return new UserProfile(target.getUniqueId(), target.getName());
        }
        List<TextureProperty> properties = new ArrayList<>();
        PlayerProfile playerProfile = target.getPlayerProfile();
        if (playerProfile != null) {
            for (ProfileProperty property : playerProfile.getProperties()) {
                if (property != null && property.getName() != null && property.getValue() != null) {
                    properties.add(new TextureProperty(property.getName(), property.getValue(), property.getSignature()));
                }
            }
        }
        return new UserProfile(target.getUniqueId(), target.getName(), properties);
    }

    private int resolvePing(Player target) {
        if (target == null || !Schedulers.isOwnedByCurrentRegion(target)) {
            return 0;
        }
        return target.getPing();
    }

    private GameMode resolveGameMode(Player target) {
        if (target == null || !Schedulers.isOwnedByCurrentRegion(target)) {
            return GameMode.defaultGameMode();
        }
        org.bukkit.GameMode bukkitGameMode = target.getGameMode();
        if (bukkitGameMode == null) {
            return GameMode.defaultGameMode();
        }
        GameMode converted = SpigotConversionUtil.fromBukkitGameMode(bukkitGameMode);
        return converted != null ? converted : GameMode.defaultGameMode();
    }

    private boolean usesPlayerInfoUpdate(PacketEventsAPI<?> api) {
        ServerVersion version = api.getServerManager().getVersion();
        return version == null || version.isNewerThanOrEquals(ServerVersion.V_1_19_3);
    }

    private Component resolveBaseComponent(Player target) {
        if (!Schedulers.isOwnedByCurrentRegion(target)) {
            Component known = plugin.getKnownTabBaseName(target.getUniqueId());
            if (known != null) {
                return known;
            }
            return Component.text(target.getName());
        }
        Component current = target.playerListName();
        if (current != null) {
            return current;
        }
        return Component.text(target.getName());
    }

    private String resolveProfileName(UserProfile profile, UUID targetId) {
        if (profile != null) {
            String name = profile.getName();
            if (name != null && !name.isBlank()) {
                return name;
            }
        }

        Player online = targetId != null ? Bukkit.getPlayer(targetId) : null;
        if (online != null) {
            return online.getName();
        }
        return Utils.resolveName(targetId, null);
    }

    private Component resolveBaseComponent(Player viewer, UUID targetId, String targetName, Component packetDisplayName) {
        Component base = packetDisplayName;
        TabApiBridge tabBridge = plugin.getTabApiBridge();
        Component tabApiBase = tabBridge != null
                ? tabBridge.resolveBaseComponent(targetId, targetName)
                : null;
        if (tabApiBase != null && (base == null || isPlainNameComponent(base, targetId, targetName))) {
            return tabApiBase;
        }
        if (base != null) {
            return base;
        }
        if (tabApiBase != null) {
            return tabApiBase;
        }

        Player online = targetId != null ? Bukkit.getPlayer(targetId) : null;
        if (online != null) {
            Component teamFormatted = resolveTeamFormattedBase(viewer, online);
            if (teamFormatted != null) {
                return teamFormatted;
            }
            return getCachedBaseComponent(viewer, online);
        }
        return getCachedBaseComponent(viewer, targetId, targetName);
    }

    private Component getCachedBaseComponent(Player viewer, Player target) {
        if (viewer == null || target == null) {
            return target != null ? resolveBaseComponent(target) : Component.empty();
        }
        Map<UUID, Component> entries = viewerBaseNames.get(viewer.getUniqueId());
        if (entries != null) {
            Component cached = entries.get(target.getUniqueId());
            if (cached != null) {
                return cached;
            }
        }
        return resolveBaseComponent(target);
    }

    private Component getCachedBaseComponent(Player viewer, UUID targetId, String targetName) {
        if (viewer == null || targetId == null) {
            return Component.text(Utils.resolveName(targetId, targetName));
        }
        Map<UUID, Component> entries = viewerBaseNames.get(viewer.getUniqueId());
        if (entries != null) {
            Component cached = entries.get(targetId);
            if (cached != null) {
                return cached;
            }
        }
        Player online = Bukkit.getPlayer(targetId);
        if (online != null) {
            return resolveBaseComponent(online);
        }
        return Component.text(Utils.resolveName(targetId, targetName));
    }

    private Component resolveTeamFormattedBase(Player viewer, Player target) {
        if (viewer == null || target == null || Schedulers.isRegionized() || !Schedulers.isOwnedByCurrentRegion(viewer)) {
            return null;
        }

        Team team;
        try {
            team = viewer.getScoreboard().getEntryTeam(target.getName());
        } catch (UnsupportedOperationException ignored) {
            return null;
        }
        if (team == null) {
            return null;
        }

        TextComponent.Builder builder = Component.text();
        String prefix = team.getPrefix();
        if (prefix != null && !prefix.isEmpty()) {
            builder.append(LegacyComponentSerializer.legacySection().deserialize(prefix));
        }

        Component nameComponent = Component.text(target.getName());
        ChatColor color = team.getColor();
        if (color != null && color != ChatColor.RESET) {
            NamedTextColor named = toNamedTextColor(color);
            if (named != null) {
                nameComponent = nameComponent.color(named);
            }
        }
        builder.append(nameComponent);

        String suffix = team.getSuffix();
        if (suffix != null && !suffix.isEmpty()) {
            builder.append(LegacyComponentSerializer.legacySection().deserialize(suffix));
        }

        return builder.build();
    }

    private NamedTextColor toNamedTextColor(ChatColor color) {
        return switch (color) {
            case BLACK -> NamedTextColor.BLACK;
            case DARK_BLUE -> NamedTextColor.DARK_BLUE;
            case DARK_GREEN -> NamedTextColor.DARK_GREEN;
            case DARK_AQUA -> NamedTextColor.DARK_AQUA;
            case DARK_RED -> NamedTextColor.DARK_RED;
            case DARK_PURPLE -> NamedTextColor.DARK_PURPLE;
            case GOLD -> NamedTextColor.GOLD;
            case GRAY -> NamedTextColor.GRAY;
            case DARK_GRAY -> NamedTextColor.DARK_GRAY;
            case BLUE -> NamedTextColor.BLUE;
            case GREEN -> NamedTextColor.GREEN;
            case AQUA -> NamedTextColor.AQUA;
            case RED -> NamedTextColor.RED;
            case LIGHT_PURPLE -> NamedTextColor.LIGHT_PURPLE;
            case YELLOW -> NamedTextColor.YELLOW;
            case WHITE -> NamedTextColor.WHITE;
            default -> null;
        };
    }

    private void rememberBaseComponent(Player viewer, UUID targetId, Component base) {
        if (viewer == null || !viewer.isOnline() || targetId == null || base == null) {
            return;
        }
        viewerBaseNames
                .computeIfAbsent(viewer.getUniqueId(), ignored -> new ConcurrentHashMap<>())
                .put(targetId, base);
    }

    private boolean isPlainNameComponent(Component base, UUID targetId, String targetName) {
        String resolvedName = Utils.resolveName(targetId, targetName);
        if (base instanceof TextComponent textComponent) {
            return textComponent.children().isEmpty() && resolvedName.equals(textComponent.content());
        }
        return Component.text(resolvedName).equals(base);
    }
}
