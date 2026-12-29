package ua.haponov.services;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ua.haponov.bases.BaseContext;
import ua.haponov.bases.InfoBase;
import ua.haponov.services.TransferStatus.Phase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class TransferStatusTest {

    @TempDir
    private Path dir;
    private final TransferStatus status = new TransferStatus();

    @BeforeEach
    void base() {
        BaseContext.set(new InfoBase("a", "A", "/a", "url"));
    }

    @AfterEach
    void clear() {
        BaseContext.clear();
    }

    @Test
    void onlySeveralFailuresInRowMatter() {
        assertThat(status.of("a").phase()).isEqualTo(Phase.STARTING);
        fail(TransferStatus.FAILURES_TO_DEGRADE - 1);
        assertThat(status.of("a").phase()).isEqualTo(Phase.FAILED);
        assertThat(status.isFailing("a")).isFalse();
        status.succeeded(true);
        assertThat(status.of("a").failure()).isNull();
        assertThat(status.of("a").phase()).isEqualTo(Phase.UP_TO_DATE);
        fail(TransferStatus.FAILURES_TO_DEGRADE - 1);
        assertThat(status.isFailing("a")).isFalse();
        fail(1);
        assertThat(status.isFailing("a")).isTrue();
        assertThat(status.isFailing("b")).isFalse();
        status.loading(); // начал переносить, но цикл еще не закончил
        assertThat(status.of("a").phase()).isEqualTo(Phase.LOADING);
        assertThat(status.isFailing("a")).isTrue();
        status.succeeded(true);
        assertThat(status.isFailing("a")).isFalse();
    }

    @Test
    void causeIsNamedWithoutTheExceptionText() throws Exception {
        assertThat(code(dir.resolve("absent"), new IOException("x"))).isEqualTo("journal-not-found");
        assertThat(code(dir, new IllegalStateException("no journal"))).isEqualTo("journal-not-found");
        Path journal = Files.writeString(dir.resolve("1Cv8.lgf"), "?");
        assertThat(code(dir, new IOException("bad header"))).isEqualTo("journal-unreadable");
        assertThat(code(dir, new RuntimeException())).isEqualTo("internal");
        assertThat(code(dir, new SQLException("full", "S1", 9002))).isEqualTo("mssql-full");
        assertThat(code(dir, new SQLException("closed"))).isEqualTo("mssql-unavailable");
        assertThat(code(dir, new RuntimeException(new SQLException("pool", "08S01", 0, new SQLException("db", "S1", 4060))))).isEqualTo("mssql-error");
        assertThat(status.of("a").failure().sqlError()).isEqualTo(4060);
        assertThat(journal.toFile().setReadable(false)).isTrue();
        assertThat(code(dir, new IOException("x"))).isEqualTo("journal-no-access");
    }

    private String code(Path journal, Exception cause) {
        status.failed(journal.toString(), cause);
        return status.of("a").failure().code();
    }

    private void fail(int times) {
        for (int i = 0; i < times; i++) {
            status.failed(dir.toString(), new RuntimeException());
        }
    }
}
