package ua.haponov.setup;

import lombok.Getter;

/** Ошибка, текст которой показывает страница: ключ setup.error.* из messages.properties. */
@Getter
public class SetupException extends RuntimeException {

    private final String key;
    private final transient Object[] args;

    public SetupException(String key, Object... args) {
        super(key);
        this.key = key;
        this.args = args;
    }
}
