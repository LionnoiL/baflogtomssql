package ua.haponov.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LgpReaderTest {

    private static final String HEADER = "\uFEFF1CV8LOG(ver 2.0)\r\nid-1\r\n\r\n";

    @TempDir
    private Path dir;

    @Test
    void allFieldsAreRead() throws IOException {
        List<LgpReader.Record> records = read("{20261229131009,C,\r\n{2458fb4d8a9d0,1f},3,4,5,6,7,W,\"текст\",8,\r\n"
                + "{\"R\",10:9abc0123456789ab11ec1a2b8c5f3e0a},\"Товар\",1,2,3,42,0,\r\n{0}\r\n}");

        assertThat(records).hasSize(1);
        LgpReader.Record r = records.get(0);
        assertThat(r.date()).isEqualTo(LocalDateTime.of(2026, 12, 29, 13, 10, 9));
        assertThat(List.of(r.userCode(), r.computerCode(), r.appCode(), r.eventCode(), r.metadataCode(), r.severity(), r.session()))
                .containsExactly(3, 4, 5, 7, 8, 2, 42);
        assertThat(r.transactionId()).isEqualTo(31);
        assertThat(r.comment()).isEqualTo("текст");
        assertThat(r.dataInfo()).isEqualTo("Товар");
        assertThat(LogMigrationService.format1CGuid(r.data())).isEqualTo("8c5f3e0a-1a2b-11ec-9abc-0123456789ab");
    }

    @Test
    void textIsDecoded() throws IOException {
        assertThat(comment("a \"\"b\"\" \"\"\"\"")).isEqualTo("a \"b\" \"\"");
        assertThat(comment("x\r\ny\r\r\nz")).isEqualTo("x\ny\r\nz");
        assertThat(comment("x\ny\r\nz")).isEqualTo("x\ny\r\nz"); // 8.3.18
        assertThat(comment("},{\"\"S\"\",1},\r\n{скобки}")).isEqualTo("},{\"S\",1},\n{скобки}");
        assertThat(comment("ґєії \"\\d83d\"\\de00!")).isEqualTo("ґєії \uD83D\uDE00!");
        assertThat(comment("")).isEmpty();
        assertThat(comment("C:\\new\\table")).isEqualTo("C:\\new\\table");
        String huge = "Ї".repeat(6_000_000);
        assertThat(comment(huge)).isEqualTo(huge);
    }

    @Test
    void copiedJournalTextInsideLongCommentIsNotTakenForRecord() throws IOException {
        String inner = record(1, "копия").replace("\"", "\"\"");
        String text = ("x".repeat(1000) + ",\r\n" + inner + "\r\n").repeat(5000);

        List<LgpReader.Record> records = read(record(1, text) + ",\r\n" + record(2, "b"));

        assertThat(records).extracting(LgpReader.Record::session).containsExactly(1, 2);
    }

    /** Символы из нескольких байтов попадают на границу буфера при любом сдвиге. */
    @Test
    void charactersOnBufferBoundary() throws IOException {
        for (int shift = 0; shift < 12; shift++) {
            int before = LgpReader.INITIAL_BUFFER - (HEADER + record(1, "")).getBytes(StandardCharsets.UTF_8).length - 20 + shift;
            String text = "x".repeat(before) + "ї\"\\d83d\"\\de00\"\"є\r\n".repeat(5);
            assertThat(read(record(1, text) + ",\r\n" + record(2, "b"))).extracting(LgpReader.Record::comment)
                    .containsExactly("x".repeat(before) + "ї\uD83D\uDE00\"є\n".repeat(5), "b");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"U\"} | ``", "{\"L\"} | ``", "{\"S\",\"a, \"\"b\"\"\"} | \"a, \"\"b\"\"\"", "{\"N\",12.5} | 12.5", "{\"B\",1} | 1",
            "{\"D\",20260304000000} | 20260304000000", "{\"R\",10:ab} | 10:ab", "{\"P\",{1,{\"S\",\"x\"}}} | {\"P\",{1,{\"S\",\"x\"}}}"})
    void dataLooksLikeInSqliteJournal(String raw, String expected) {
        assertThat(LgpReader.data(raw)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"5 | 5", "{2,7,8} | 7", "{7,8} | 7", "{9} | 9", "{0} | 0", "abc | 0", "{\"x\",{1}} | 0"})
    void metadataListDoesNotStopTransfer(String field, int expected) throws IOException {
        assertThat(read(record(1, "a").replace("\"a\",0,", "\"a\"," + field + ","))).extracting(LgpReader.Record::metadataCode)
                .containsExactly(expected);
    }

    @Test
    void damagedRecordIsSkipped() throws IOException {
        String good = record(1, "a");
        for (String damaged : List.of("{2026", "мусор", "}}}", "{20261229131009,N,\r\n{0,0},1,1", good.replace("\"a\"", "\"a"),
                good.replace("\"a\"", "a\""), good.replace(",I,", ",X,"), good.replace("{0,0}", "{zz,0}"), "\0\0\0\0", "{{{{", "{}")) {
            assertThat(read(good + ",\r\n" + damaged + ",\r\n" + record(2, "b") + ",\r\n" + record(3, "c")))
                    .as(damaged).extracting(LgpReader.Record::session).containsExactly(1, 2, 3);
        }
    }

    /** Незакрытая кавычка не должна поглощать остаток большого файла. */
    @Test
    void lostQuoteInLargeFile() throws IOException {
        StringBuilder text = new StringBuilder(record(1, "a").replace("\"a\"", "\"a"));
        for (int i = 2; i <= 60_000; i++) {
            text.append(",\r\n").append(record(i, "запись"));
        }
        assertThat(read(text.toString())).hasSize(59_999).first().extracting(LgpReader.Record::session).isEqualTo(2);
    }

    @Test
    void foreignFormatIsRefused() throws IOException {
        Path file = dir.resolve("a.lgp");
        Files.writeString(file, "1CV8LOG(ver 3.0)\r\nid\r\n");
        assertThatThrownBy(() -> LgpReader.open(file)).hasMessageContaining("Unsupported");
        Files.writeString(file, "x".repeat(500));
        assertThatThrownBy(() -> LgpReader.open(file)).hasMessageContaining("not a 1C text journal");
        Files.writeString(file, "\uFEFF1CV8LOG(ver");
        assertThat(LgpReader.open(file)).isNull();
    }

    static String record(int session, String rawComment) {
        return "{20261229131009,N,\r\n{0,0},1,1,1,1,1,I,\"" + rawComment + "\",0,\r\n{\"U\"},\"\",0,0,0," + session + ",0,\r\n{0}\r\n}";
    }

    private String comment(String raw) throws IOException {
        List<LgpReader.Record> records = read(record(1, raw) + ",\r\n" + record(2, "b"));
        assertThat(records).hasSize(2);
        return records.get(0).comment();
    }

    private List<LgpReader.Record> read(String records) throws IOException {
        Path file = dir.resolve("test.lgp");
        Files.writeString(file, HEADER + records);
        List<LgpReader.Record> result = new ArrayList<>();
        try (LgpReader reader = LgpReader.open(file)) {
            LgpReader.Record record;
            while ((record = reader.next()) != null) {
                result.add(record);
            }
        }
        return result;
    }
}
