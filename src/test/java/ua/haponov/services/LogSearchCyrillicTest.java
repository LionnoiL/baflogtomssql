package ua.haponov.services;

import org.junit.jupiter.api.BeforeAll;

import java.sql.SQLException;

/** Те же проверки поиска на базе с сортировкой Cyrillic_General_CI_AS. */
class LogSearchCyrillicTest extends LogSearchTest {

    @BeforeAll
    static void useCollation() throws SQLException {
        useDatabaseWithCollation("Cyrillic_General_CI_AS");
    }
}
