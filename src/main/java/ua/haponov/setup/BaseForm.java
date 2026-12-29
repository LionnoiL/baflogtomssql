package ua.haponov.setup;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Форма добавления базы, значения как введены. Пустые id и database подбираются по имени. */
public record BaseForm(String name, String id, String database, String journal, String startDate, String keepDays,
                       List<String> skipped) {

    private static final Map<Character, String> LATIN = Map.ofEntries(
            Map.entry('а', "a"), Map.entry('б', "b"), Map.entry('в', "v"), Map.entry('г', "h"), Map.entry('ґ', "g"),
            Map.entry('д', "d"), Map.entry('е', "e"), Map.entry('ё', "e"), Map.entry('є', "ie"), Map.entry('ж', "zh"),
            Map.entry('з', "z"), Map.entry('и', "y"), Map.entry('і', "i"), Map.entry('ї', "i"), Map.entry('й', "i"),
            Map.entry('к', "k"), Map.entry('л', "l"), Map.entry('м', "m"), Map.entry('н', "n"), Map.entry('о', "o"),
            Map.entry('п', "p"), Map.entry('р', "r"), Map.entry('с', "s"), Map.entry('т', "t"), Map.entry('у', "u"),
            Map.entry('ф', "f"), Map.entry('х', "kh"), Map.entry('ц', "ts"), Map.entry('ч', "ch"), Map.entry('ш', "sh"),
            Map.entry('щ', "shch"), Map.entry('ъ', ""), Map.entry('ы', "y"), Map.entry('ь', ""), Map.entry('э', "e"),
            Map.entry('ю', "iu"), Map.entry('я', "ia"));

    public BaseForm {
        name = trim(name);
        id = trim(id);
        database = trim(database);
        journal = trim(journal);
        startDate = trim(startDate);
        keepDays = trim(keepDays);
        skipped = skipped == null ? List.of() : List.copyOf(skipped);
    }

    BaseForm with(String id, String database) {
        return new BaseForm(name, id, database, journal, startDate, keepDays, skipped);
    }

    /** Латиница, цифры и "-"; пустая строка, если из имени ничего не получилось. */
    static String idFrom(String name) {
        StringBuilder id = new StringBuilder();
        for (char c : name.toLowerCase(Locale.ROOT).toCharArray()) {
            id.append(LATIN.getOrDefault(c, String.valueOf(c)));
        }
        String clean = id.toString().replaceAll("[^a-z0-9_]+", "-").replaceAll("^-+|-+$", "");
        return clean.length() > 40 ? clean.substring(0, 40) : clean;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
