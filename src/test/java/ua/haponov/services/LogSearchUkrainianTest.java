package ua.haponov.services;

import org.junit.jupiter.api.BeforeAll;

import java.sql.SQLException;

/** Те же проверки поиска на базе с сортировкой Ukrainian_CI_AS. */
class LogSearchUkrainianTest extends LogSearchTest {

    @BeforeAll
    static void useCollation() throws SQLException {
        useDatabaseWithCollation("Ukrainian_CI_AS");
    }
}
