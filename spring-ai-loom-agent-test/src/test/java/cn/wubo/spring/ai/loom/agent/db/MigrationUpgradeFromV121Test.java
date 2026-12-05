package cn.wubo.spring.ai.loom.agent.db;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 库迁移脚本契约（2026-12-05 脚本政策）：{@code V1.0__init.sql} / {@code V2.0__init.sql}
 * 冻结为 v1.2.1 基线，1.2.2 起的库层增量只能以"版本号大于 2.0 的新文件"追加，且内容幂等。
 *
 * <p>为什么需要它：全新库上任何版本号都能按序跑通，只有"已经跑过 V2.0 的库"才会暴露
 * 版本号写低的问题 —— Flyway 12.8.0 把低于已应用最大版本的待应用迁移判为 Ignored
 * （不执行；校验开着时启动直接失败）。所以"v1.2.1 实例不用清库"这个承诺必须有存量库
 * 视角的回归锁，否则把 {@code V2.1} 改名成 {@code V1.2.3__…} 这类看起来更合理的名字，
 * 全部测试照样绿，只有真实 1.2.1 实例升级时才会炸。
 *
 * <p>全部用 H2 内存库 + Flyway 默认语义（校验开、outOfOrder 关），不依赖 test 应用的 yml。
 * 库迁移与测试数据按脚本来源区分（test 模块自己的 {@code db/migration} 目录里的算测试数据），
 * 因此不约束测试数据自身的版本号。
 */
@DisplayName("库迁移契约:V1.0/V2.0 冻结为 v1.2.1 基线,增量只追加在 2.0 之上且幂等")
class MigrationUpgradeFromV121Test {

    private static final String LOCATION = "classpath:db/migration";
    private static final MigrationVersion BASELINE = MigrationVersion.fromVersion("2.0");
    private static final Set<String> BASELINE_VERSIONS = Set.of("1.0", "2.0");

    /**
     * test 模块自己的迁移脚本名（类路径上排最前的 {@code db/migration} 目录，即本模块的
     * {@code target/classes}）。其余脚本都是库迁移 —— 不用 Flyway 的 physicalLocation：
     * jar 内脚本在 Windows 上会被拼成 {@code <cwd>\file:\...jar!\...} 的畸形路径。
     */
    private static Set<String> testModuleScripts() {
        try {
            URL own = MigrationUpgradeFromV121Test.class.getResource("/db/migration");
            if (own == null || !"file".equals(own.getProtocol())) {
                throw new IllegalStateException("classpath 上找不到 test 模块自己的 db/migration 目录: " + own);
            }
            try (Stream<Path> files = Files.list(Paths.get(own.toURI()))) {
                return files.map(p -> p.getFileName().toString()).collect(Collectors.toSet());
            }
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("无法枚举 test 模块的 db/migration 目录", ex);
        }
    }

    private static DataSource freshDb(String name) {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:" + name + "-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        ds.setUsername("sa");
        ds.setPassword("");
        return ds;
    }

    private static Flyway flyway(DataSource ds) {
        return Flyway.configure().dataSource(ds).locations(LOCATION).load();
    }

    private static Set<String> tables(DataSource ds) {
        return new TreeSet<>(new JdbcTemplate(ds).queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'PUBLIC' AND table_type <> 'VIEW'", String.class));
    }

    /** 已应用且版本号高于 v1.2.1 基线(2.0)的迁移版本号。 */
    private static List<String> versionsAboveBaseline(Flyway flyway) {
        return Arrays.stream(flyway.info().applied())
                .map(MigrationInfo::getVersion)
                .filter(v -> v != null && v.isNewerThan(BASELINE))
                .map(MigrationVersion::getVersion)
                .toList();
    }

    @Test
    @DisplayName("库迁移版本号必须大于 2.0(V1.0/V2.0 除外),且 1.2.2 的补充脚本 V2.1 在列")
    void libraryVersionsAreAboveBaseline() {
        Flyway flyway = flyway(freshDb("loom-versions"));
        assertThat(flyway.migrate().success).isTrue();

        Set<String> testScripts = testModuleScripts();
        List<MigrationInfo> library = Arrays.stream(flyway.info().all())
                .filter(m -> m.getVersion() != null)
                .filter(m -> !testScripts.contains(m.getScript()))
                .toList();

        assertThat(library)
                .as("库迁移(排除 test 模块脚本 %s)", testScripts)
                .extracting(m -> m.getVersion().getVersion())
                .contains("1.0", "2.0", "2.1");
        assertThat(library)
                .filteredOn(m -> !BASELINE_VERSIONS.contains(m.getVersion().getVersion()))
                .allSatisfy(m -> assertThat(m.getVersion().isNewerThan(BASELINE))
                        .as("库迁移 %s 的版本号必须大于已发布基线 2.0(否则已有实例判 Ignored)", m.getScript())
                        .isTrue());
    }

    @Test
    @DisplayName("v1.2.1 库(只迁到 2.0)原地升级:全量迁移成功,schema 与全新库一致")
    void v121DatabaseUpgradesInPlaceToLatest() {
        DataSource legacy = freshDb("loom-legacy");
        MigrateResult baseline = Flyway.configure()
                .dataSource(legacy).locations(LOCATION).target("2.0").load().migrate();
        assertThat(baseline.success).isTrue();
        assertThat(tables(legacy))
                .as("v1.2.1 基线不含 1.2.2 的两张表(若 V1.0 被改回含表,这里会红)")
                .doesNotContain("LOOM_CHAT_STEERING", "LOOM_CHAT_ROUND");

        MigrateResult upgrade = flyway(legacy).migrate();
        assertThat(upgrade.success).isTrue();
        assertThat(upgrade.migrationsExecuted)
                .as("升级必须真的应用了 2.0 之上的增量")
                .isGreaterThan(0);

        DataSource fresh = freshDb("loom-fresh");
        assertThat(flyway(fresh).migrate().success).isTrue();
        assertThat(tables(legacy)).isEqualTo(tables(fresh));
    }

    @Test
    @DisplayName("增量脚本幂等:表已在、历史行没有(ensureSchema / dev 快照场景)时重跑成功")
    void supplementIsIdempotentWhenTablesAlreadyExist() {
        DataSource ds = freshDb("loom-idempotent");
        Flyway flyway = flyway(ds);
        assertThat(flyway.migrate().success).isTrue();
        assertThat(tables(ds)).contains("LOOM_CHAT_STEERING", "LOOM_CHAT_ROUND");

        List<String> later = versionsAboveBaseline(flyway);
        assertThat(later).isNotEmpty();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        for (String v : later) {
            assertThat(jdbc.update("DELETE FROM \"flyway_schema_history\" WHERE \"version\" = ?", v))
                    .as("历史表里应恰好有 1 行 version=%s", v)
                    .isEqualTo(1);
        }

        MigrateResult again = flyway.migrate();
        assertThat(again.success).isTrue();
        assertThat(again.migrationsExecuted).isEqualTo(later.size());
        assertThat(versionsAboveBaseline(flyway)).containsExactlyInAnyOrderElementsOf(later);
        assertThat(tables(ds)).contains("LOOM_CHAT_STEERING", "LOOM_CHAT_ROUND");
    }
}
