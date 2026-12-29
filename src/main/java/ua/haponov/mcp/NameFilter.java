package ua.haponov.mcp;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Переводит имя из запроса в идентификаторы справочника. Имя может повторяться под разными
 * идентификаторами - тогда подходят все. Если точного совпадения нет, принимается единственное частичное.
 */
final class NameFilter {

    private static final int MAX_OPTIONS = 20;

    record Entry(Integer id, String name, String code) {

        String label() {
            return code == null || code.equals(name) ? name : name + " (" + code + ")";
        }
    }

    record Match(String label, List<Integer> ids) {
    }

    private NameFilter() {
    }

    static Match resolve(String parameter, String value, List<Entry> dictionary) {
        String wanted = normalize(value);
        List<Entry> named = dictionary.stream().filter(e -> e.name() != null && !e.name().isBlank()).toList();

        List<Entry> exact = named.stream()
                .filter(e -> normalize(e.name()).equals(wanted) || e.code() != null && normalize(e.code()).equals(wanted))
                .toList();
        if (!exact.isEmpty()) {
            return match(exact);
        }

        List<Entry> partial = named.stream().filter(e -> normalize(e.label()).contains(wanted)).toList();
        Set<String> labels = labels(partial);
        if (labels.size() == 1) {
            return match(partial);
        }
        if (labels.isEmpty()) {
            throw new ToolException("Параметр " + parameter + ": имя \"" + value + "\" не найдено. "
                    + (named.isEmpty() ? "Справочник этой базы пуст." : "Есть в базе: " + options(labels(named))));
        }
        throw new ToolException("Параметр " + parameter + ": под \"" + value + "\" подходит несколько имен, "
                + "укажите одно точно: " + options(labels));
    }

    private static Match match(List<Entry> entries) {
        return new Match(String.join("; ", labels(entries)), entries.stream().map(Entry::id).distinct().toList());
    }

    /** Без учета регистра, чтобы одинаковые имена не показывались дважды. */
    private static Set<String> labels(List<Entry> entries) {
        Map<String, String> unique = new TreeMap<>();
        entries.forEach(e -> unique.putIfAbsent(normalize(e.label()), e.label()));
        return new TreeSet<>(unique.values());
    }

    private static String options(Set<String> labels) {
        String shown = labels.stream().limit(MAX_OPTIONS).map(label -> "\"" + label + "\"")
                .collect(Collectors.joining(", "));
        return labels.size() > MAX_OPTIONS
                ? shown + " и еще " + (labels.size() - MAX_OPTIONS) + ". Уточните часть имени."
                : shown + ".";
    }

    private static String normalize(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }
}
