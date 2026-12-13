package goshkow.addhead.api;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public enum HeadFormat {
    JSON_COMPONENT("json"),
    SIGNED_TAG("signed_tag"),
    TEXTURE_TAG("texture_tag"),
    ID_TAG("id_tag"),
    NAME_TAG("name_tag"),
    TEXTURE_VALUE("texture_value"),
    TEXTURE_SIGNATURE("texture_signature"),
    TEXTURE_HASH("texture_hash"),
    SIGNED_TEXTURE("signed_texture"),
    SEPARATOR("separator"),
    SKIN_READY("skin_ready");

    private static final Map<String, HeadFormat> BY_KEY;

    static {
        Map<String, HeadFormat> map = new HashMap<>();
        for (HeadFormat format : values()) {
            map.put(format.key, format);
        }
        BY_KEY = Map.copyOf(map);
    }

    private final String key;

    HeadFormat(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    public static Optional<HeadFormat> fromKey(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_KEY.get(key.trim().toLowerCase(Locale.ROOT)));
    }
}
