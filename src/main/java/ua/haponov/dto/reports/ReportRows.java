package ua.haponov.dto.reports;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Строки отчета, не больше {@link #MAX_ROWS}: за длинный период их могут быть сотни тысяч, а страница строится в памяти.
 *
 * @param limited показаны только последние строки, за период есть и более ранние
 */
public record ReportRows<T>(List<T> rows, boolean limited) {

    public static final int MAX_ROWS = 1000;
    /** Сколько строк запрашивать: лишняя показывает, что есть еще. */
    public static final int FETCH_ROWS = MAX_ROWS + 1;

    /** @param rows не больше {@link #FETCH_ROWS} строк, новые сначала */
    public static <T> ReportRows<T> newestFirst(List<T> rows) {
        boolean limited = rows.size() > MAX_ROWS;
        return new ReportRows<>(limited ? rows.subList(0, MAX_ROWS) : rows, limited);
    }

    /** То же, но показывает от старых к новым. */
    public static <T> ReportRows<T> oldestFirst(List<T> newestFirst) {
        ReportRows<T> latest = newestFirst(newestFirst);
        List<T> rows = new ArrayList<>(latest.rows());
        Collections.reverse(rows);
        return new ReportRows<>(rows, latest.limited());
    }
}
