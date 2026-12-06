package com.surprising.gateway.provider.telegram.bot.broadcast;

import com.surprising.trading.api.utils.Guards;
import java.util.*;

/** Converts editor HTML into the tag subset Telegram accepts in HTML parse mode. */
public final class TelegramHtml {
    public static final int MAX_LENGTH = 4096;
    private static final Set<String> DROP_WITH_CONTENT =
            Set.of("script", "style", "iframe", "object", "embed", "noscript");
    private static final Set<String> BLOCK_TAGS =
            Set.of(
                    "p", "div", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "section",
                    "article");
    private static final List<String> ALLOWED_SCHEMES =
            List.of("https://", "http://", "mailto:", "tg://");
    private static final Map<String, String> TAG_MAP =
            Map.ofEntries(
                    Map.entry("b", "b"),
                    Map.entry("strong", "b"),
                    Map.entry("i", "i"),
                    Map.entry("em", "i"),
                    Map.entry("u", "u"),
                    Map.entry("ins", "u"),
                    Map.entry("s", "s"),
                    Map.entry("strike", "s"),
                    Map.entry("del", "s"),
                    Map.entry("code", "code"),
                    Map.entry("pre", "pre"),
                    Map.entry("blockquote", "blockquote"),
                    Map.entry("a", "a"));

    private TelegramHtml() {}

    public static String toTelegram(String html) {
        if (Guards.isBlank(html)) return "";
        StringBuilder out = new StringBuilder();
        ArrayDeque<String> open = new ArrayDeque<>();
        int i = 0, len = html.length();
        while (i < len) {
            int lt = html.indexOf('<', i);
            if (lt < 0) {
                out.append(escape(decode(html.substring(i))));
                break;
            }
            if (lt + 1 < len && !isTagStart(html.charAt(lt + 1))) {
                out.append(escape(decode(html.substring(i, lt)))).append("&lt;");
                i = lt + 1;
                continue;
            }
            out.append(escape(decode(html.substring(i, lt))));
            int gt = html.indexOf('>', lt);
            if (gt < 0) {
                out.append(escape(decode(html.substring(lt))));
                break;
            }
            String raw = html.substring(lt + 1, gt).trim();
            i = gt + 1;
            if (raw.isEmpty() || raw.startsWith("!") || raw.startsWith("?")) continue;
            boolean closing = raw.startsWith("/");
            String body = (closing ? raw.substring(1) : raw).trim();
            if (body.endsWith("/")) body = body.substring(0, body.length() - 1).trim();
            int ws = indexOfWhitespace(body);
            String name = (ws < 0 ? body : body.substring(0, ws)).toLowerCase(Locale.ROOT);
            String attrs = ws < 0 ? "" : body.substring(ws);
            if (name.isEmpty()) continue;
            if (DROP_WITH_CONTENT.contains(name)) {
                if (!closing) i = skipUntilClose(html, i, name);
                continue;
            }
            if ("br".equals(name) || "hr".equals(name)) {
                out.append('\n');
                continue;
            }
            if ("li".equals(name) && !closing) {
                out.append("• ");
                continue;
            }
            String tg = TAG_MAP.get(name);
            if (tg == null) {
                if (closing && BLOCK_TAGS.contains(name)) out.append('\n');
                continue;
            }
            if (closing) {
                closeThrough(out, open, tg);
                continue;
            }
            if ("a".equals(tg)) {
                String href = safeHref(attrs);
                if (href == null) continue;
                if (open.contains("a")) closeThrough(out, open, "a");
                open.push("a");
                out.append("<a href=\"").append(escape(href)).append("\">");
            } else {
                open.push(tg);
                out.append('<').append(tg).append('>');
            }
        }
        while (!open.isEmpty()) out.append("</").append(open.pop()).append('>');
        return out.toString()
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replaceAll("\n{3,}", "\n\n")
                .trim();
    }

    public static String preview(String telegramHtml) {
        String text =
                decode(telegramHtml == null ? "" : telegramHtml.replaceAll("<[^>]+>", ""))
                        .replaceAll("\\s+", " ")
                        .trim();
        return text.length() <= 80 ? text : text.substring(0, 80) + "…";
    }

    private static boolean isTagStart(char c) {
        return Character.isLetter(c) || c == '/' || c == '!' || c == '?';
    }

    private static void closeThrough(StringBuilder out, ArrayDeque<String> open, String name) {
        if (!open.contains(name)) return;
        while (!open.isEmpty()) {
            String cur = open.pop();
            out.append("</").append(cur).append('>');
            if (cur.equals(name)) return;
        }
    }

    private static int skipUntilClose(String html, int from, String name) {
        int found = html.toLowerCase(Locale.ROOT).indexOf("</" + name, from);
        int gt = found < 0 ? -1 : html.indexOf('>', found);
        return gt < 0 ? html.length() : gt + 1;
    }

    private static String safeHref(String attrs) {
        String href = attribute(attrs, "href");
        if (href == null) return null;
        String val = decode(href).trim(), lower = val.toLowerCase(Locale.ROOT);
        boolean ok =
                ALLOWED_SCHEMES.stream().anyMatch(lower::startsWith)
                        && val.indexOf('"') < 0
                        && val.indexOf('<') < 0
                        && val.indexOf('>') < 0;
        return ok ? val : null;
    }

    private static String attribute(String attrs, String name) {
        String key = name + "=";
        int at = attrs.toLowerCase(Locale.ROOT).indexOf(key);
        int valAt = at + key.length();
        if (at < 0 || valAt >= attrs.length()) return null;
        char q = attrs.charAt(valAt);
        if (q == '"' || q == '\'') {
            int end = attrs.indexOf(q, valAt + 1);
            return end < 0 ? null : attrs.substring(valAt + 1, end);
        }
        int end = indexOfWhitespace(attrs.substring(valAt));
        return end < 0 ? attrs.substring(valAt) : attrs.substring(valAt, valAt + end);
    }

    private static int indexOfWhitespace(String v) {
        for (int i = 0; i < v.length(); i++) if (Character.isWhitespace(v.charAt(i))) return i;
        return -1;
    }

    private static String decode(String r) {
        return r.replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&");
    }

    private static String escape(String r) {
        return r.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
