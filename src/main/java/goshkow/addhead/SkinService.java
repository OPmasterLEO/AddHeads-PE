package goshkow.addhead;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Caches skin texture data so placeholders and chat decoration do not need to
 * resolve the same values repeatedly on hot paths.
 *
 * <p>The service refreshes online players on a configurable interval and can be
 * invalidated manually through the reload command or player lifecycle events.</p>
 */
public final class SkinService {

    private final AddHeads plugin;
    private final ConcurrentMap<UUID, Utils.TextureData> cache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Utils.TextureData> cacheByName = new ConcurrentHashMap<>();
    private final Set<UUID> pendingMojangLookups = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingPaperLookups = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean refreshCycleRunning = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5L))
            .build();
    private volatile Schedulers.Handle refreshTask = Schedulers.Handle.NONE;
    private volatile boolean stopped = false;

    public SkinService(AddHeads plugin) {
        this.plugin = plugin;
    }

    public void start(long refreshTicks) {
        synchronized (lifecycleLock) {
            stop();
            stopped = false;
            if (refreshTicks > 0L) {
                refreshTask = Schedulers.runAsyncTimer(plugin, this::refreshOnlinePlayers, refreshTicks, refreshTicks);
            }
            Schedulers.runAsync(plugin, this::refreshOnlinePlayers);
        }
    }

    public void stop() {
        synchronized (lifecycleLock) {
            stopped = true;
            Schedulers.Handle handle = refreshTask;
            refreshTask = Schedulers.Handle.NONE;
            handle.cancel();
            pendingMojangLookups.clear();
            pendingPaperLookups.clear();
        }
    }

    public void close() {
        stop();
        clear();
        httpClient.shutdownNow();
    }

    public void clear() {
        cache.clear();
        cacheByName.clear();
    }

    public void invalidate(UUID playerId) {
        if (playerId != null) {
            cache.remove(playerId);
        }
    }

    public void refresh(UUID playerId, String playerName) {
        if (playerId == null) {
            return;
        }

        // Resolution blocks on SkinsRestorer/Mojang HTTPS lookups, so the
        // public entry point always defers the work to an async thread. On
        // Paper that is the async pool, on Folia the async scheduler.
        Schedulers.runAsync(plugin, () -> refreshNow(playerId, playerName));
    }

    private void refreshNow(UUID playerId, String playerName) {
        Utils.TextureData data = resolveTexture(playerId, playerName);
        if (data == null) {
            triggerPaperProfileLookup(playerId, playerName);
            triggerMojangLookup(playerId, playerName);
        } else {
            Utils.TextureData existing = putCachedTexture(playerId, playerName, data);
            if (!Objects.equals(existing, data)) {
                notifySkinResolved(playerId, playerName, data);
                notifyTabProfileUpdated(playerId);
            }
        }
    }

    public Schedulers.Handle refreshLater(UUID playerId, String playerName, long delayTicks) {
        if (playerId == null) {
            return Schedulers.Handle.NONE;
        }
        return Schedulers.runAsyncLater(plugin, () -> refreshNow(playerId, playerName), delayTicks);
    }

    public void refreshOnlinePlayers() {
        if (stopped || !refreshCycleRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (stopped) {
                    return;
                }
                refreshNow(player.getUniqueId(), player.getName());
            }
        } finally {
            refreshCycleRunning.set(false);
        }
        if (!stopped) {
            Schedulers.runGlobal(plugin, plugin::refreshAllTabListNames);
        }
    }

    public Utils.TextureData getTexture(UUID playerId, String playerName) {
        if (playerId == null && (playerName == null || playerName.isBlank())) {
            return null;
        }
        if (playerId != null) {
            Utils.TextureData cached = cache.get(playerId);
            if (cached != null) {
                return cached;
            }
        }
        if (playerName != null && !playerName.isBlank()) {
            Utils.TextureData byName = cacheByName.get(playerName.toLowerCase(java.util.Locale.ROOT));
            if (byName != null) {
                if (playerId != null) {
                    cache.putIfAbsent(playerId, byName);
                }
                return byName;
            }
        }
        if (playerId != null) {
            Utils.TextureData live = toTextureData(getOnlinePlayerProperties(playerId));
            if (live != null) {
                putCachedTexture(playerId, playerName, live);
                return live;
            }
        }

        if (playerId != null) {
            Schedulers.runAsync(plugin, () -> refreshNow(playerId, playerName));
        }
        return null;
    }

    private Utils.TextureData putCachedTexture(UUID playerId, String playerName, Utils.TextureData data) {
        if (data == null) {
            return null;
        }
        if (playerName != null && !playerName.isBlank()) {
            cacheByName.put(playerName.toLowerCase(java.util.Locale.ROOT), data);
        }
        return playerId != null ? cache.put(playerId, data) : null;
    }

    private Utils.TextureData resolveTexture(UUID playerId, String playerName) {
        String resolvedName = Utils.resolveName(playerId, playerName);
        List<ResolvedProperty> skinsRestorerProperties = getSkinsRestorerProperties(playerId, resolvedName);
        if (!skinsRestorerProperties.isEmpty()) {
            return toTextureData(skinsRestorerProperties);
        }

        List<ResolvedProperty> liveProfileProperties = getOnlinePlayerProperties(playerId);
        if (!liveProfileProperties.isEmpty()) {
            return toTextureData(liveProfileProperties);
        }

        return null;
    }

    private void triggerMojangLookup(UUID playerId, String playerName) {
        if (stopped || playerId == null || playerName == null || playerName.isBlank()) {
            return;
        }
        if (!pendingMojangLookups.add(playerId)) {
            return;
        }
        Schedulers.runAsync(plugin, () -> {
            try {
                if (stopped) {
                    return;
                }
                Utils.TextureData textureData = fetchMojangTexture(playerName);
                if (stopped || textureData == null || textureData.value() == null || textureData.value().isBlank()) {
                    return;
                }
                Utils.TextureData existing = putCachedTexture(playerId, playerName, textureData);
                if (!Objects.equals(existing, textureData)) {
                    notifySkinResolved(playerId, playerName, textureData);
                }
                notifyTabProfileUpdated(playerId);
            } finally {
                pendingMojangLookups.remove(playerId);
            }
        });
    }

    private void triggerPaperProfileLookup(UUID playerId, String playerName) {
        if (stopped || playerId == null || playerName == null || playerName.isBlank()
                || Utils.isOfflineUuid(playerId, playerName)) {
            return;
        }
        if (!pendingPaperLookups.add(playerId)) {
            return;
        }

        Schedulers.runAsync(plugin, () -> {
            try {
                if (stopped) {
                    pendingPaperLookups.remove(playerId);
                    return;
                }
                PlayerProfile profile = Bukkit.createProfileExact(playerId, playerName);
                profile.update().whenComplete((updatedProfile, throwable) -> {
                    pendingPaperLookups.remove(playerId);
                    if (stopped || throwable != null || updatedProfile == null) {
                        return;
                    }

                    Utils.TextureData textureData = toTextureDataFromPaperProfile(updatedProfile.getProperties());
                    if (textureData == null || textureData.value() == null || textureData.value().isBlank()) {
                        return;
                    }

                    Utils.TextureData existing = putCachedTexture(playerId, playerName, textureData);
                    if (!Objects.equals(existing, textureData)) {
                        notifySkinResolved(playerId, playerName, textureData);
                    }
                    notifyTabProfileUpdated(playerId);
                });
            } catch (RuntimeException exception) {
                pendingPaperLookups.remove(playerId);
                plugin.getLogger().fine("Paper profile lookup failed for " + playerName + ": " + exception.getMessage());
            }
        });
    }

    private Utils.TextureData fetchMojangTexture(String playerName) {
        try {
            String encodedName = URLEncoder.encode(playerName, StandardCharsets.UTF_8);
            HttpRequest profileRequest = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.mojang.com/users/profiles/minecraft/" + encodedName))
                    .GET()
                    .timeout(Duration.ofSeconds(10L))
                    .header("User-Agent", "AddHeads/" + plugin.getPluginMeta().getVersion())
                    .build();

            HttpResponse<String> profileResponse = httpClient.send(profileRequest, HttpResponse.BodyHandlers.ofString());
            if (profileResponse.statusCode() != 200 || profileResponse.body() == null || profileResponse.body().isBlank()) {
                return null;
            }

            JsonElement profileElement = JsonParser.parseString(profileResponse.body());
            if (!profileElement.isJsonObject()) {
                return null;
            }

            JsonObject profileObject = profileElement.getAsJsonObject();
            String id = profileObject.has("id") ? profileObject.get("id").getAsString() : null;
            if (id == null || id.isBlank()) {
                return null;
            }

            HttpRequest textureRequest = HttpRequest.newBuilder()
                    .uri(URI.create("https://sessionserver.mojang.com/session/minecraft/profile/" + id + "?unsigned=false"))
                    .GET()
                    .timeout(Duration.ofSeconds(10L))
                    .header("User-Agent", "AddHeads/" + plugin.getPluginMeta().getVersion())
                    .build();

            HttpResponse<String> textureResponse = httpClient.send(textureRequest, HttpResponse.BodyHandlers.ofString());
            if (textureResponse.statusCode() != 200 || textureResponse.body() == null || textureResponse.body().isBlank()) {
                return null;
            }

            JsonElement textureElement = JsonParser.parseString(textureResponse.body());
            if (!textureElement.isJsonObject()) {
                return null;
            }

            JsonObject textureObject = textureElement.getAsJsonObject();
            if (!textureObject.has("properties") || !textureObject.get("properties").isJsonArray()) {
                return null;
            }

            for (JsonElement propertyElement : textureObject.getAsJsonArray("properties")) {
                if (!propertyElement.isJsonObject()) {
                    continue;
                }
                JsonObject propertyObject = propertyElement.getAsJsonObject();
                String name = propertyObject.has("name") ? propertyObject.get("name").getAsString() : null;
                String value = propertyObject.has("value") ? propertyObject.get("value").getAsString() : null;
                String signature = propertyObject.has("signature") ? propertyObject.get("signature").getAsString() : null;
                if ("textures".equals(name) && value != null && !value.isBlank()) {
                    return new Utils.TextureData(value, signature);
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            plugin.getLogger().fine("Mojang texture lookup interrupted for " + playerName + ": " + exception.getMessage());
        } catch (IOException | RuntimeException exception) {
            plugin.getLogger().fine("Mojang texture lookup failed for " + playerName + ": " + exception.getMessage());
        }
        return null;
    }

    private List<ResolvedProperty> getOnlinePlayerProperties(UUID playerId) {
        Player player = Bukkit.getPlayer(playerId);
        if (player == null) {
            return List.of();
        }

        PlayerProfile playerProfile = player.getPlayerProfile();
        if (playerProfile == null || !playerProfile.hasTextures()) {
            return List.of();
        }

        return toResolvedProperties(playerProfile.getProperties());
    }

    private List<ResolvedProperty> getSkinsRestorerProperties(UUID playerId, String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return List.of();
        }
        if (Bukkit.getPluginManager().getPlugin("SkinsRestorer") == null) {
            return List.of();
        }

        try {
            Class<?> providerClass = Class.forName("net.skinsrestorer.api.SkinsRestorerProvider");
            Object api = providerClass.getMethod("get").invoke(null);
            Object playerStorage = api.getClass().getMethod("getPlayerStorage").invoke(api);
            Object optionalProperty = playerStorage.getClass()
                    .getMethod("getSkinForPlayer", UUID.class, String.class)
                    .invoke(playerStorage, playerId, playerName);

            if (!(optionalProperty instanceof Optional<?> optional) || optional.isEmpty()) {
                return List.of();
            }

            Object property = optional.get();
            String value = invokeString(property, "getValue");
            if (value == null) {
                value = invokeString(property, "value");
            }

            String signature = invokeString(property, "getSignature");
            if (signature == null) {
                signature = invokeString(property, "signature");
            }

            if (value == null || value.isBlank()) {
                return List.of();
            }

            return List.of(new ResolvedProperty("textures", value, signature));
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return List.of();
        }
    }

    private List<ResolvedProperty> toResolvedProperties(Collection<?> properties) {
        List<ResolvedProperty> result = new ArrayList<>();
        for (Object property : properties) {
            String name = invokeString(property, "getName");
            String value = invokeString(property, "getValue");
            String signature = invokeString(property, "getSignature");
            if (name != null && value != null) {
                result.add(new ResolvedProperty(name, value, signature));
            }
        }
        return result;
    }

    private Utils.TextureData toTextureData(List<ResolvedProperty> properties) {
        for (ResolvedProperty property : properties) {
            if ("textures".equals(property.name) && property.value != null && !property.value.isBlank()) {
                return new Utils.TextureData(property.value, property.signature);
            }
        }
        return null;
    }

    private Utils.TextureData toTextureDataFromPaperProfile(Collection<?> properties) {
        for (Object property : properties) {
            String name = invokeString(property, "getName");
            String value = invokeString(property, "getValue");
            String signature = invokeString(property, "getSignature");
            if ("textures".equals(name) && value != null && !value.isBlank()) {
                return new Utils.TextureData(value, signature);
            }
        }
        return null;
    }

    private void notifyTabProfileUpdated(UUID playerId) {
        if (stopped) {
            return;
        }
        Player player = Bukkit.getPlayer(playerId);
        if (player == null) {
            return;
        }
        Schedulers.runFor(plugin, player, () -> plugin.refreshTabListName(player));
    }

    private void notifySkinResolved(UUID playerId, String playerName, Utils.TextureData textureData) {
        plugin.fireSkinResolvedEvent(playerId, playerName, textureData);
    }

    private String invokeString(Object target, String methodName) {
        try {
            Method method = target.getClass().getMethod(methodName);
            Object value = method.invoke(target);
            return value != null ? value.toString() : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private record ResolvedProperty(String name, String value, String signature) {
    }
}
