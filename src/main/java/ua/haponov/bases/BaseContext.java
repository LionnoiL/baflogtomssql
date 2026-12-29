package ua.haponov.bases;

import org.slf4j.MDC;

/**
 * База, с которой работает текущий поток. По ней DataSource выбирает базу MS SQL.
 * Если база не выбрана, обращение к MS SQL завершается ошибкой, а не попадает в случайную базу.
 */
public final class BaseContext {

    private static final String MDC_KEY = "base";
    private static final ThreadLocal<InfoBase> CURRENT = new ThreadLocal<>();

    private BaseContext() {
    }

    public static void set(InfoBase base) {
        CURRENT.set(base);
        MDC.put(MDC_KEY, base.name());
    }

    public static void clear() {
        CURRENT.remove();
        MDC.remove(MDC_KEY);
    }

    public static InfoBase current() {
        return CURRENT.get();
    }

    /** Идентификатор базы или null. */
    public static String currentId() {
        InfoBase base = CURRENT.get();
        return base == null ? null : base.id();
    }
}
