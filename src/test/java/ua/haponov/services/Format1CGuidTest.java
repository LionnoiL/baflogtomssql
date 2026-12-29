package ua.haponov.services;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static ua.haponov.services.LogMigrationService.format1CGuid;

class Format1CGuidTest {

    @Test
    void convertsReference() {
        assertThat(format1CGuid("12:80c2001e67a5a8f911e5b1a0c4d2f3e6"))
                .isEqualTo("c4d2f3e6-b1a0-11e5-80c2-001e67a5a8f9");
    }

    @Test
    void keepsEverythingElseAsIs() {
        assertThat(format1CGuid(null)).isNull();
        for (String value : new String[]{"", ":", "12:", "{\"S\",\"text\"}", "a:b:c"}) {
            assertThat(format1CGuid(value)).isEqualTo(value);
        }
    }
}
