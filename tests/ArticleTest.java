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
        android.text.SpannableStringBuilder t = new android.text.SpannableStringBuilder("Раздел\nЦитата\nСайт");
        ContentMapper m = ContentMapper.INSTANCE;
        m.toggleStyle(t, 0, 6, "subheading");
        m.toggleStyle(t, 7, 13, "quote");
        m.setLink(t, 14, 18, "https://example.org");
        ContentBlock formatted = m.fromText(t);
        if (!formatted.equals(m.fromText(m.text(formatted)))) throw new AssertionError("Повторное открытие");
        JSONArray c = pages(Collections.singletonList(formatted));
        if (c.length() != 3 || c.getJSONObject(0).getInt("size") != 2
            || !c.getJSONObject(1).getString("@type").equals("inputPageBlockBlockQuote")
            || !c.getJSONObject(2).getJSONObject("text").getString("url").equals("https://example.org"))
            throw new AssertionError("Формат статьи");
        m.setLink(t, 14, 18, "");
        if (m.fromText(t).getStyles().size() != 2 || m.safeLink("javascript:alert(1)"))
            throw new AssertionError("Ссылки");
        System.out.println("ArticleTest OK");
    }
}
