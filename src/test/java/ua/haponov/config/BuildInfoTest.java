package ua.haponov.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.info.BuildProperties;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class BuildInfoTest {

    @ParameterizedTest
    @CsvSource({
            "-${build.commit}, -abc1234, -false, abc1234, false, '1.2.3 (abc1234)'",
            "-${build.commit}, -abc1234, -true, abc1234, true, '1.2.3 (abc1234, modified)'",
            "-def5678, -${git.commit.id.abbrev}, -${git.dirty}, def5678, unknown, '1.2.3 (def5678)'",
            "-def5678, -abc1234, -false, def5678, false, '1.2.3 (def5678)'",
            "-, -abc1234, -false, abc1234, false, '1.2.3 (abc1234)'",
            "-${build.commit}, -${git.commit.id.abbrev}, -${git.dirty}, unknown, unknown, '1.2.3 (unknown)'"})
    void commitIsTakenFromTheParameterOrGit(String given, String git, String gitDirty, String commit, String dirty, String text) {
        Properties properties = new Properties();
        properties.setProperty("version", "1.2.3");
        properties.setProperty("commit", given);
        properties.setProperty("gitCommit", git);
        properties.setProperty("gitDirty", gitDirty);
        BuildInfo build = build(properties);
        assertThat(build.text()).isEqualTo(text);
        assertThat(info(build).get("commit")).isEqualTo(commit);
        assertThat(info(build).get("dirty")).hasToString(dirty);
    }

    @Test
    void serviceStartsWithoutBuildInformation() {
        BuildInfo build = build(null);
        assertThat(build.text()).isEqualTo("unknown (unknown)");
        assertThat(info(build).getDetails()).containsEntry("version", "unknown").containsEntry("buildTime", "unknown");
    }

    private static BuildInfo build(Properties properties) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (properties != null) {
            beans.addBean("build", new BuildProperties(properties));
        }
        return new BuildInfo(beans.getBeanProvider(BuildProperties.class));
    }

    private static Info info(BuildInfo build) {
        Info.Builder builder = new Info.Builder();
        build.contribute(builder);
        return builder.build();
    }
}
