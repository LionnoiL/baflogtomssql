package ua.haponov.mcp;

/** Ошибка, текст которой возвращается клиенту MCP. */
class ToolException extends RuntimeException {

    ToolException(String message) {
        super(message);
    }
}
