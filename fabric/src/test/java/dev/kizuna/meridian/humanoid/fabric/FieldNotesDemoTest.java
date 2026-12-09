package dev.kizuna.meridian.humanoid.fabric;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 《生人见闻录》配的立体示范：交易给出的书在自定义数据里点了哪几段，资源里就要有哪几段；
 * 每段的标题、每步的字和框上的标签，简中、英文都要有。
 */
public final class FieldNotesDemoTest {
    private static final String TRADE =
            "/data/meridian_humanoid/villager_trade/librarian/1/emerald_and_book_field_notes.json";
    /** 界面框架认的键：成书配的示范 ID，空格隔开。 */
    private static final String BOOK_TAG = "kizuna_inventory_ui:scenes";
    private static final String NAMESPACE = "meridian_humanoid";
    private static final List<String> LANGUAGES = List.of("zh_cn", "en_us");

    @Test
    public void bookNamesOnlyScenesThatExist() throws IOException {
        // 书上点的每一段都读得出来，至少有一步。
        List<String> scenes = scenes();
        assertFalse("书上一段示范都没配", scenes.isEmpty());
        for (String scene : scenes) {
            assertTrue(scene + " 一步都没有", read(scenePath(scene)).getAsJsonArray("steps").size() > 0);
        }
    }

    @Test
    public void everySceneTextExistsInEveryLanguage() throws IOException {
        // 标题、每步的一行字和高亮框上的标签都是翻译键，两种语言都要有字。
        List<String> missing = new ArrayList<>();
        for (String scene : scenes()) {
            List<String> keys = textKeys(read(scenePath(scene)));
            for (String language : LANGUAGES) {
                JsonObject lang = read("/assets/" + NAMESPACE + "/lang/" + language + ".json");
                for (String key : keys) {
                    if (!lang.has(key) || lang.get(key).getAsString().isBlank()) {
                        missing.add(language + " 缺 " + key);
                    }
                }
            }
        }
        assertTrue("示范的字不全：" + missing, missing.isEmpty());
    }

    private static List<String> scenes() throws IOException {
        JsonObject components = read(TRADE).getAsJsonObject("gives").getAsJsonObject("components");
        JsonObject data = components.getAsJsonObject("minecraft:custom_data");
        assertNotNull("书上没有自定义数据", data);
        List<String> scenes = new ArrayList<>();
        for (String id : data.get(BOOK_TAG).getAsString().trim().split("\\s+")) {
            assertTrue(id + " 不是本模组的示范", id.startsWith(NAMESPACE + ":"));
            scenes.add(id.substring(NAMESPACE.length() + 1));
        }
        return scenes;
    }

    private static List<String> textKeys(JsonObject scene) {
        List<String> keys = new ArrayList<>();
        keys.add(scene.get("title").getAsString());
        for (JsonElement step : scene.getAsJsonArray("steps")) {
            keys.add(step.getAsJsonObject().get("text").getAsString());
            for (JsonElement action : step.getAsJsonObject().getAsJsonArray("actions")) {
                if (action.getAsJsonObject().has("label")) {
                    keys.add(action.getAsJsonObject().get("label").getAsString());
                }
            }
        }
        return keys;
    }

    private static String scenePath(String path) {
        return "/assets/" + NAMESPACE + "/scene_demos/" + path + ".json";
    }

    private static JsonObject read(String resource) throws IOException {
        // 从类路径读主资源里的一份 JSON。
        try (InputStream stream = FieldNotesDemoTest.class.getResourceAsStream(resource)) {
            assertNotNull("找不到 " + resource, stream);
            var reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }
}
