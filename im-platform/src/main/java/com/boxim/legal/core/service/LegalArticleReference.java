package com.boxim.legal.core.service;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses article references such as "第七百一十条" or "第710条" into comparable numbers. */
public final class LegalArticleReference {
    private static final Pattern QUERY_ARTICLE = Pattern.compile(
            "第\\s*([零〇一二两三四五六七八九十百千万0-9]+)\\s*条");
    // "民法典七百二十五条": the statute name stands in for the omitted 第.
    private static final Pattern STATUTE_ARTICLE_WITHOUT_ORDINAL = Pattern.compile(
            "(?:法|法典|条例|规定|办法|解释|细则)\\s*([零〇一二两三四五六七八九十百千万0-9]+)\\s*条");
    private static final char[] DIGITS = {'零', '一', '二', '三', '四', '五', '六', '七', '八', '九'};
    private static final char[] UNITS = {'千', '百', '十'};
    private static final int MAX_ARTICLE = 9999;
    private static final String STATE_TITLE_PREFIX = "中华人民共和国";

    private LegalArticleReference() {
    }

    public static Set<Integer> extract(String query) {
        Set<Integer> result = new LinkedHashSet<>();
        if (query == null || query.isBlank()) {
            return result;
        }
        collect(QUERY_ARTICLE.matcher(query), result);
        collect(STATUTE_ARTICLE_WITHOUT_ORDINAL.matcher(query), result);
        return result;
    }

    private static void collect(Matcher matcher, Set<Integer> result) {
        while (matcher.find()) {
            Integer number = parseNumber(matcher.group(1));
            if (number != null && number > 0 && number <= MAX_ARTICLE) {
                result.add(number);
            }
        }
    }

    /** Returns the article number of a stored label, or null when the label is not a single article. */
    public static Integer numberOf(String articleLabel) {
        if (articleLabel == null) {
            return null;
        }
        Matcher matcher = QUERY_ARTICLE.matcher(articleLabel.strip());
        return matcher.matches() ? parseNumber(matcher.group(1)) : null;
    }

    /** Both label spellings a source may use, so the database lookup matches either. */
    public static Set<String> labels(int number) {
        Set<String> result = new LinkedHashSet<>();
        result.add("第" + toChinese(number) + "条");
        result.add("第" + number + "条");
        return result;
    }

    /** True when the query names the statute, accepting the short form without "中华人民共和国". */
    public static boolean titleMentioned(String query, String title) {
        String normalizedQuery = compact(query);
        String normalizedTitle = compact(title);
        String shortTitle = normalizedTitle.startsWith(STATE_TITLE_PREFIX)
                ? normalizedTitle.substring(STATE_TITLE_PREFIX.length()) : normalizedTitle;
        return !shortTitle.isBlank() && normalizedQuery.contains(shortTitle);
    }

    private static String compact(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", "");
    }

    static String toChinese(int number) {
        if (number <= 0 || number > MAX_ARTICLE) {
            throw new IllegalArgumentException("article number out of range: " + number);
        }
        int[] parts = {number / 1000, number / 100 % 10, number / 10 % 10, number % 10};
        StringBuilder builder = new StringBuilder();
        boolean pendingZero = false;
        for (int i = 0; i < parts.length; i++) {
            int digit = parts[i];
            if (digit == 0) {
                pendingZero = builder.length() > 0;
                continue;
            }
            if (pendingZero) {
                builder.append('零');
                pendingZero = false;
            }
            builder.append(DIGITS[digit]);
            if (i < UNITS.length) {
                builder.append(UNITS[i]);
            }
        }
        String value = builder.toString();
        // Statutes write 10-19 as 十, 十一 ... rather than 一十, 一十一.
        return number >= 10 && number < 20 ? value.substring(1) : value;
    }

    static Integer parseNumber(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.chars().allMatch(Character::isDigit)) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        int total = 0;
        int section = 0;
        int digit = 0;
        for (char character : value.toCharArray()) {
            int number = chineseDigit(character);
            if (number >= 0) {
                digit = number;
                continue;
            }
            int unit = chineseUnit(character);
            if (unit < 0) {
                return null;
            }
            if (unit == 10000) {
                section = (section + digit) * unit;
                total += section;
                section = 0;
            } else {
                section += (digit == 0 ? 1 : digit) * unit;
            }
            digit = 0;
        }
        return total + section + digit;
    }

    private static int chineseDigit(char value) {
        return switch (value) {
            case '零', '〇' -> 0;
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }

    private static int chineseUnit(char value) {
        return switch (value) {
            case '十' -> 10;
            case '百' -> 100;
            case '千' -> 1000;
            case '万' -> 10000;
            default -> -1;
        };
    }
}
