package ua.haponov.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
public class DataInfoDecoder {

    private static final Charset WINDOWS_1251 = Charset.forName("windows-1251");
    private static final Pattern STRING_PATTERN = Pattern.compile("\"([^\"]*)\"");

    /**
     * Раскодирует строки из формата 1С, исправляя кодировку UTF-8
     */
    public static String decode1CString(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }

        Matcher matcher = STRING_PATTERN.matcher(input);
        StringBuilder result = new StringBuilder();
        int lastEnd = 0;

        while (matcher.find()) {
            result.append(input, lastEnd, matcher.start());

            String content = matcher.group(1);
            result.append("\"").append(fixEncoding(content)).append("\"");

            lastEnd = matcher.end();
        }
        result.append(input.substring(lastEnd));

        return result.toString();
    }

    /**
     * В журнале SQLite кириллица внутри данных записана как UTF-8, прочитанный в Windows-1251.
     * В текстовом журнале она нормальная: обратное преобразование для нее невозможно, и текст остается как есть.
     */
    private static String fixEncoding(String text) {
        if (!text.contains("Р") && !text.contains("С")) {
            return text;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .decode(WINDOWS_1251.newEncoder().encode(CharBuffer.wrap(text))).toString();
        } catch (CharacterCodingException e) {
            return text;
        }
    }

    /**
     * Извлекает только строковое значение из формата {"S", "Value"} и раскодирует его
     */
    public static String extractValue(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }

        Matcher matcher = STRING_PATTERN.matcher(input);
        String lastContent = "";

        while (matcher.find()) {
            String content = matcher.group(1);
            if (content.length() > 1 || (!content.equals("S") && !content.equals("P"))) {
                lastContent = content;
            }
        }

        return lastContent.isEmpty() ? input : fixEncoding(lastContent);
    }

}