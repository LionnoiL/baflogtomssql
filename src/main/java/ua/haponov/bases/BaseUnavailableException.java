package ua.haponov.bases;

public class BaseUnavailableException extends RuntimeException {

    public BaseUnavailableException(InfoBase base, Throwable cause) {
        super("MS SQL database for '" + base.name() + "' is unavailable", cause);
    }
}
