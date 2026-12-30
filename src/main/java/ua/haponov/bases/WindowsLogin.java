package ua.haponov.bases;

import com.sun.security.auth.module.NTSystem;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Вход в MS SQL от имени учетной записи Windows, под которой работает сервис: пароля нет, проверяет сама Windows. */
public final class WindowsLogin {

    private static final Pattern LIBRARY = Pattern.compile("mssql-jdbc_auth[\\w.-]*\\w");
    /** Учетная запись Windows в тексте ошибки MS SQL: язык сервера любой, но имя всегда в кавычках. */
    private static final Pattern REFUSED = Pattern.compile("['\"«]([^'\"«»\\\\]+\\\\[^'\"«»\\\\]+)['\"»]");
    private static final String ANONYMOUS = "ANONYMOUS LOGON";

    private WindowsLogin() {
    }

    public static boolean isAvailable() {
        return System.getProperty("os.name").startsWith("Windows");
    }

    /** Учетная запись процесса. У службы Windows имя вида NT SERVICE\имя, в user.name домена нет. */
    public static String account() {
        if (isAvailable()) {
            try {
                NTSystem user = new NTSystem();
                if (user.getName() != null) {
                    return user.getDomain() == null ? user.getName() : user.getDomain() + "\\" + user.getName();
                }
            } catch (LinkageError | RuntimeException e) {
                // остается имя без домена
            }
        }
        return System.getProperty("user.name");
    }

    /**
     * Кого не пустил MS SQL. На другом компьютере служба с локальной учетной записью видна как DOMAIN\COMPUTER$,
     * поэтому имя из ответа сервера точнее. Анонимному входу права давать нельзя, его имя не возвращается.
     */
    public static String refusedAccount(String message) {
        Matcher name = REFUSED.matcher(message == null ? "" : message);
        return name.find() && !name.group(1).toUpperCase(Locale.ROOT).endsWith(ANONYMOUS) ? name.group(1) : account();
    }

    /**
     * Драйвер не смог загрузить свою библиотеку для входа Windows. Код ошибки у него при этом 0, как при сбое связи.
     *
     * @return имя файла библиотеки; null - причина другая
     */
    public static String missingLibrary(Throwable cause) {
        for (Throwable e = cause; e != null; e = e.getCause()) {
            if (e instanceof UnsatisfiedLinkError) {
                Matcher name = LIBRARY.matcher(String.valueOf(e.getMessage()));
                return (name.find() ? name.group() : "mssql-jdbc_auth") + ".dll";
            }
        }
        return null;
    }

    /** Вход не удался на этом компьютере, до ответа сервера: тогда дело не в шифровании и не в связи. */
    public static boolean failedLocally(Throwable cause) {
        for (Throwable e = cause; e != null; e = e.getCause()) {
            for (StackTraceElement frame : e.getStackTrace()) {
                if (frame.getClassName().endsWith(".AuthenticationJNI")) {
                    return true;
                }
            }
        }
        return false;
    }
}
