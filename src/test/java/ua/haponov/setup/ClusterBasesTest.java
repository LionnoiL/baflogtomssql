package ua.haponov.setup;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ClusterBasesTest {

    private static final String A = "11111111-2222-3333-4444-555555555555";
    private static final String B = "22222222-2222-3333-4444-555555555555";
    private static final String CLUSTER = "aaaaaaaa-2222-3333-4444-555555555555";

    @TempDir
    private Path dir;

    @Test
    void onlyBasesAreTaken() throws Exception {
        String text = "\uFEFF{0,\r\n{" + CLUSTER + ",\"Локальный кластер\",1541,\"srv\",0},\r\n{3,\r\n"
                + "{" + A + ",\"База \"\"Главная\"\"\",\"описание {" + CLUSTER + ",\"\"x\"\",\"\"\",\"MSSQLServer\",\"db\"},\r\n"
                + "{33333333-2222-3333-4444-555555555555,\"Менеджер кластера\",\"\",\"srv\"},{новый вид записи},{},{" + B + "},\r\n"
                + "{" + B + ",\"Folder only\",7}\r\n}}";
        assertThat(ClusterBases.parse(text, dir)).isEmpty();
        Files.createDirectory(dir.resolve(A));
        assertThat(ClusterBases.parse(text, dir)).extracting(ClusterBases.ClusterBase::name).containsExactly("База \"Главная\"");
        Files.createDirectory(dir.resolve(B));
        assertThat(ClusterBases.parse(text, dir)).extracting(ClusterBases.ClusterBase::name)
                .containsExactly("База \"Главная\"", "Folder only");
        assertThat(ClusterBases.parse(text, dir).get(0).journal()).isEqualTo(dir.resolve(A).resolve("1Cv8Log").toString());
        assertThat(ClusterBases.parse("{\"не закрыто, {" + A, dir)).isEmpty();
    }

    @Test
    void unreadableClusterDoesNotHideOthers() throws Exception {
        Files.createDirectories(dir.resolve("reg_1541"));
        Files.createDirectories(dir.resolve("reg_1641").resolve(A));
        Files.writeString(dir.resolve("reg_1641/1CV8Clst.lst"), "{{" + A + ",\"Shop\",\"\"}}");
        ClusterBases.Result result = new ClusterBases(dir.toString()).find();
        assertThat(result.bases()).extracting(ClusterBases.ClusterBase::name).containsExactly("Shop");
        assertThat(result.error()).isEqualTo("srvinfo-partial");
        assertThat(new ClusterBases(dir.resolve("absent").toString()).find().error()).isEqualTo("srvinfo-unreadable");
        assertThat(new ClusterBases("").find()).isEqualTo(new ClusterBases.Result(List.of(), null));
    }

    @Test
    void idIsMadeFromTheName() {
        assertThat(BaseForm.idFrom("Бухгалтерія ТОВ «Щит» 2.0")).isEqualTo("bukhhalteriia-tov-shchyt-2-0");
        assertThat(BaseForm.idFrom("日本")).isEmpty();
    }
}
