package com.dexadvanced.shizuku;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Localizes app-authored text that arrives from a service or a stored diagnostic. */
public final class BilingualMessages {
    private static final Map<Integer, Dictionary> DICTIONARIES = new ConcurrentHashMap<>();
    private static final Pattern ARGUMENT = Pattern.compile("\\{(\\d+)}");
    private static final String WORD = "[\\p{L}\\p{N}_]";

    private BilingualMessages() {}

    public static boolean english(Context context) {
        Locale locale = context.getResources().getConfiguration().getLocales().get(0);
        return locale != null && "en".equals(locale.getLanguage());
    }

    public static String localize(Context context, int resourceId, String text) {
        if (text == null || text.isEmpty()) return "";
        return translator(context, resourceId, english(context)).apply(text);
    }

    public static Function<String, String> translator(Context context, int resourceId, boolean english) {
        Dictionary dictionary = DICTIONARIES.computeIfAbsent(resourceId, id -> read(context, id));
        return english ? dictionary.english() : dictionary.vietnamese();
    }

    private record Dictionary(Function<String, String> english, Function<String, String> vietnamese) {}

    private static Dictionary read(Context context, int resourceId) {
        var english = new LinkedHashMap<String, String>();
        var vietnamese = new LinkedHashMap<String, String>();
        try (var reader = new BufferedReader(new InputStreamReader(
                context.getResources().openRawResource(resourceId), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.trim().isEmpty() || line.startsWith("//")) continue;
                int separator = line.indexOf('\t');
                if (separator < 1) throw new IllegalArgumentException("Invalid bilingual message: " + line);
                String vi = line.substring(0, separator);
                String en = line.substring(separator + 1);
                if (en.trim().isEmpty()) throw new IllegalArgumentException("Missing English translation: " + vi);
                if (!vi.equals(en)) {
                    english.put(vi, en);
                    vietnamese.putIfAbsent(en, vi);
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("Could not read bilingual messages", error);
        }
        return new Dictionary(compile(english), compile(vietnamese));
    }

    static Function<String, String> compile(Map<String, String> translations) {
        var phrases = translations.keySet().stream()
                .sorted(Comparator.comparingInt(String::length).reversed()).collect(Collectors.toList());
        var templates = phrases.stream().filter(phrase -> ARGUMENT.matcher(phrase).find())
                .map(phrase -> template(phrase, translations.get(phrase))).collect(Collectors.toList());
        String alternatives = phrases.stream().filter(phrase -> !ARGUMENT.matcher(phrase).find())
                .map(phrase -> before(phrase) + Pattern.quote(phrase) + after(phrase))
                .collect(Collectors.joining("|"));
        var pattern = Pattern.compile(alternatives.isEmpty() ? "(?!)" : alternatives);
        return value -> {
            if (value == null || value.isEmpty()) return "";
            for (var template : templates) value = template.apply(value);
            return replace(value, pattern, match -> translations.get(match.group()));
        };
    }

    private static String before(String phrase) {
        return Character.isLetterOrDigit(phrase.codePointAt(0)) ? "(?<!" + WORD + ")" : "";
    }

    private static String after(String phrase) {
        return Character.isLetterOrDigit(phrase.codePointBefore(phrase.length())) ? "(?!" + WORD + ")" : "";
    }

    private static Function<String, String> template(String phrase, String replacement) {
        var slots = ARGUMENT.matcher(phrase);
        var regex = new StringBuilder(before(phrase));
        int end = 0;
        while (slots.find()) {
            regex.append(Pattern.quote(phrase.substring(end, slots.start())))
                    .append("(?<arg").append(slots.group(1)).append(">[^\\r\\n]+")
                    .append(slots.end() == phrase.length() ? ")" : "?)");
            end = slots.end();
        }
        regex.append(Pattern.quote(phrase.substring(end))).append(after(phrase));
        Pattern pattern = Pattern.compile(regex.toString());
        return text -> replace(text, pattern, match ->
                replace(replacement, ARGUMENT, slot -> match.group("arg" + slot.group(1))));
    }

    private static String replace(String input, Pattern pattern, Function<Matcher, String> replacement) {
        Matcher matcher = pattern.matcher(input);
        if (!matcher.find()) return input;
        var out = new StringBuffer();
        do {
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement.apply(matcher)));
        } while (matcher.find());
        return matcher.appendTail(out).toString();
    }
}
