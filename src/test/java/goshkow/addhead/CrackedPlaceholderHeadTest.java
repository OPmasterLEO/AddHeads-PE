package goshkow.addhead;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ObjectComponent;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class CrackedPlaceholderHeadTest {

    private static final UUID ONLINE_ID = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");
    private static final UUID OFFLINE_ID = UUID.nameUUIDFromBytes("OfflinePlayer:Notch".getBytes(StandardCharsets.UTF_8));
    private static final String HASH = "ff9bb9e56125c8227b94bbda9f6e0f862931c229255ba8f1205d13c44c1bb561";
    private static final String TEXTURE_VALUE = Base64.getEncoder().encodeToString(
            ("{\"profileId\":\"069a79f444e94726a5befca90e38aaf5\",\"profileName\":\"Notch\",\"textures\":{\"SKIN\":{\"url\":\"https://textures.minecraft.net/texture/"
                    + HASH + "\"}}}").getBytes(StandardCharsets.UTF_8)
    );

    private MockedStatic<Bukkit> bukkit;

    @BeforeEach
    void setUp() {
        bukkit = mockStatic(Bukkit.class);
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    @Test
    void crackedHeadUsesRealProfileIdFromCachedTexture() {
        SkinService skinService = mock(SkinService.class);
        Utils.TextureData texture = new Utils.TextureData(TEXTURE_VALUE, "sig123");
        when(skinService.getTexture(OFFLINE_ID, "Notch")).thenReturn(texture);

        Component component = Utils.createHeadComponent(skinService, OFFLINE_ID, "Notch", true);
        ObjectComponent objectComponent = assertInstanceOf(ObjectComponent.class, component);
        PlayerHeadObjectContents contents = assertInstanceOf(PlayerHeadObjectContents.class, objectComponent.contents());

        assertEquals(ONLINE_ID, contents.id());
        assertEquals("Notch", contents.name());
        assertFalse(contents.profileProperties().isEmpty());
        assertEquals(TEXTURE_VALUE, contents.profileProperties().getFirst().value());
    }

    @Test
    void crackedHeadOmitsOfflineUuidWhenCacheIsCold() {
        SkinService skinService = mock(SkinService.class);
        when(skinService.getTexture(OFFLINE_ID, "Notch")).thenReturn(null);

        Component component = Utils.createHeadComponent(skinService, OFFLINE_ID, "Notch", true);
        ObjectComponent objectComponent = assertInstanceOf(ObjectComponent.class, component);
        PlayerHeadObjectContents contents = assertInstanceOf(PlayerHeadObjectContents.class, objectComponent.contents());

        assertNull(contents.id());
        assertEquals("Notch", contents.name());
    }

    @Test
    void crackedTabMarkupUsesTextureHashOrPlayerNameInsteadOfOfflineUuid() {
        assertEquals("<head_texture:" + HASH + ">", Utils.buildTabHeadMarkup(OFFLINE_ID, "Notch", HASH));
        assertEquals("<head:Notch>", Utils.buildTabHeadMarkup(OFFLINE_ID, "Notch", ""));
    }

    @Test
    void tabPlaceholderUsesValidTabHeadMarkupForCrackedPlayers() {
        AddHeads plugin = mock(AddHeads.class);
        SkinService skinService = mock(SkinService.class);
        AddHeadsApiProvider apiProvider = new AddHeadsApiProvider(plugin);
        Utils.TextureData texture = new Utils.TextureData(TEXTURE_VALUE, null);

        when(plugin.isPlaceholderFeatureEnabled()).thenReturn(true);
        when(plugin.shouldRenderTabHeadFor(OFFLINE_ID)).thenReturn(true);
        when(plugin.getSkinService()).thenReturn(skinService);
        when(plugin.getApiProvider()).thenReturn(apiProvider);
        when(plugin.getTabHeadSpacing()).thenReturn(2);
        when(plugin.isTabHeadShadowEnabled()).thenReturn(false);
        when(skinService.getTexture(OFFLINE_ID, "Notch")).thenReturn(texture);

        OfflinePlayer offlinePlayer = mock(OfflinePlayer.class);
        when(offlinePlayer.getUniqueId()).thenReturn(OFFLINE_ID);
        when(offlinePlayer.getName()).thenReturn("Notch");

        HeadPlaceholderExpansion expansion = new HeadPlaceholderExpansion(plugin);
        String result = expansion.onRequest(offlinePlayer, "tab");

        assertTrue(result.startsWith("<head_texture:" + HASH + ">"));
        assertFalse(result.contains("signed_texture"));
    }

    @Test
    void sbPlaceholderAlwaysShowsEvenWhenChatAndTabAreDisabled() {
        AddHeads plugin = mock(AddHeads.class);
        SkinService skinService = mock(SkinService.class);
        AddHeadsApiProvider apiProvider = new AddHeadsApiProvider(plugin);
        Utils.TextureData texture = new Utils.TextureData(TEXTURE_VALUE, null);

        when(plugin.isPlaceholderFeatureEnabled()).thenReturn(true);
        when(plugin.isChatFeatureEnabled()).thenReturn(false);
        when(plugin.isTabFeatureEnabled()).thenReturn(false);
        when(plugin.shouldRenderTabHeadFor(OFFLINE_ID)).thenReturn(false);
        when(plugin.getSkinService()).thenReturn(skinService);
        when(plugin.getApiProvider()).thenReturn(apiProvider);
        when(plugin.getTabHeadSpacing()).thenReturn(2);
        when(plugin.isTabHeadShadowEnabled()).thenReturn(false);
        when(skinService.getTexture(OFFLINE_ID, "Notch")).thenReturn(texture);

        OfflinePlayer offlinePlayer = mock(OfflinePlayer.class);
        when(offlinePlayer.getUniqueId()).thenReturn(OFFLINE_ID);
        when(offlinePlayer.getName()).thenReturn("Notch");

        HeadPlaceholderExpansion expansion = new HeadPlaceholderExpansion(plugin);
        assertEquals("", expansion.onRequest(offlinePlayer, "tab"));

        String sbResult = expansion.onRequest(offlinePlayer, "sb");
        assertTrue(sbResult.startsWith("<head_texture:" + HASH + ">"));
        assertEquals("<head_texture:" + HASH + ">" + Utils.buildHeadSeparatorText(2), sbResult);
    }
}
