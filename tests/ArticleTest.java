package org.channeleditor;

import java.util.*;
import org.json.*;

// Проверяем именно блоки, которые получает TDLib, без входа в аккаунт.
public class ArticleTest {
    static JSONArray pages(List<ContentBlock> blocks) throws Exception {
        JSONObject entry = new JSONObject().put("id", 1).put("day", "2026-12-09")
            .put("content", EntryJson.INSTANCE.content(blocks));
        List<ContentBlock> restored = EntryJson.INSTANCE.entry(entry).getBlocks();
        if (!blocks.equals(restored)) throw new AssertionError("Потеря данных при сохранении");
        return TelegramArticle.INSTANCE.input(restored, name -> { throw new AssertionError(); })
            .getJSONObject("source").getJSONArray("blocks");
    }
    public static void main(String[] args) throws Exception {
        ContentBlock title = new ContentBlock("text", "Путешествие ☀", Collections.emptyList(), "", 0, 0, true);
        ContentBlock body = new ContentBlock("text", "Первый абзац", Collections.emptyList(), "", 0, 0, false);
        JSONArray a = pages(Arrays.asList(title, body));
        if (a.length() != 2 || !a.getJSONObject(0).getString("@type").equals("inputPageBlockSectionHeading")
            || !a.getJSONObject(0).getJSONObject("text").getString("text").equals(title.getText()))
            throw new AssertionError("Заголовок");
        JSONArray b = pages(Collections.singletonList(body));
        if (b.length() != 1 || !b.getJSONObject(0).getString("@type").equals("inputPageBlockParagraph")
            || !b.getJSONObject(0).getJSONObject("text").getString("text").equals(body.getText()))
            throw new AssertionError("Статья без заголовка");
        System.out.println("ArticleTest OK");
    }
}
