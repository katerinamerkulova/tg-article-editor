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
        m.toggleStyle(t, 0, 6, "mono");
        if (!m.fromText(t).equals(m.fromText(m.text(m.fromText(t))))) throw new AssertionError("Моноширинный текст");
        if (!ArticleStats.INSTANCE.label("Санкт-Петербург, 2026! ☀").startsWith("2 слова")
            || !ArticleStats.INSTANCE.label(String.join(" ", Collections.nCopies(201, "текст"))).contains("2 мин"))
            throw new AssertionError("Статистика");
        if (Saf.INSTANCE.limited(new java.io.ByteArrayInputStream(new byte[8]), 8).length != 8)
            throw new AssertionError("Граница импорта");
        try {
            Saf.INSTANCE.limited(new java.io.ByteArrayInputStream(new byte[9]), 8);
            throw new AssertionError("Превышение лимита");
        } catch (IllegalArgumentException expected) {}
        java.io.File file = java.io.File.createTempFile("article", ".docx", new java.io.File("/data/local/tmp"));
        try {
            try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(file))) {
                out.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
                out.write(("<document><p><r><t>" + String.join("", Collections.nCopies(3000, "Текст"))
                    + "</t></r></p></document>").getBytes("UTF-8"));
                out.closeEntry();
            }
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file)) {
                java.lang.reflect.Method parse = DocxImporter.class.getDeclaredMethod("parseDocument", java.util.zip.ZipFile.class, Map.class);
                parse.setAccessible(true);
                List<?> paragraphs = (List<?>) parse.invoke(DocxImporter.INSTANCE, zip, Collections.emptyMap());
                if (paragraphs.size() != 1 || !paragraphs.get(0).toString().contains("Текст"))
                    throw new AssertionError("Чтение XML за пределами первого буфера");
            }
        } finally { file.delete(); }
        java.io.File jpg = java.io.File.createTempFile("private-name", ".jpg", new java.io.File("/data/local/tmp"));
        try {
            byte[] photo = {(byte)255,(byte)216,(byte)255,1,(byte)255,(byte)217};
            java.nio.file.Files.write(jpg.toPath(), photo);
            ContentBlock pic = new ContentBlock("photo", "", Collections.emptyList(), jpg.getName(), 1, 1, false);
            BotArticle article = new BotArticle(Arrays.asList(title, pic, body), name -> jpg);
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            article.write(buf);
            java.nio.ByteBuffer wire = java.nio.ByteBuffer.wrap(buf.toByteArray());
            byte[] meta = new byte[wire.getInt()];
            wire.get(meta);
            String json = new String(meta, "UTF-8");
            if (json.contains(jpg.getName()) || !json.contains(title.getText()) || wire.getInt()!=photo.length
                || article.getSize()!=buf.size()) throw new AssertionError("Пакет статьи");
            for (byte value : photo) if (wire.get()!=value) throw new AssertionError("Фото");
        } finally { jpg.delete(); }
        System.out.println("ArticleTest OK");
    }
}
