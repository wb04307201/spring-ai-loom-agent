package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.model.ChatRoundRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@code loom_chat_round} 中间轮文本仓储回归锁（H2 内存库，仿
 * {@code LoomChatSteeringRepositoryTest} 模式）。
 *
 * <p>锁定语义：文本 CLOB 多字节无损 round-trip；同 ASSISTANT 行按 round_seq 定序；
 * {@code ensureSchema()} 幂等；会话隔离；删除会话级联；库迁移(V1.0 + V2.1)建表后免兜底可用。
 */
@DisplayName("loom_chat_round 中间轮文本仓储(round-trip / 幂等 / 定序 / 隔离)")
class LoomChatRoundRepositoryTest {

    private DriverManagerDataSource ds;
    private JdbcLoomChatRoundRepository repository;

    @BeforeEach
    void setUp() {
        ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:loom-round-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        ds.setUsername("sa");
        ds.setPassword("");
        repository = new JdbcLoomChatRoundRepository(new JdbcTemplate(ds));
        repository.ensureSchema();
    }

    @Test
    @DisplayName("emoji/中文文本 CLOB round-trip 无损,按 (assistant_ts, round_seq) 定序")
    void roundtrip_and_ordering() {
        Instant t1 = Instant.parse("2026-12-05T10:00:00Z");
        Instant t2 = t1.plusSeconds(30);
        repository.saveAll("conv-rt", t1, List.of("我先调用 A。🚀", "再调用 B。"));
        repository.saveAll("conv-rt", t2, List.of("下一迭代的中间轮"));

        List<ChatRoundRow> rows = repository.findByConversationId("conv-rt");
        assertThat(rows).extracting(ChatRoundRow::content)
                .containsExactly("我先调用 A。🚀", "再调用 B。", "下一迭代的中间轮");
        assertThat(rows).extracting(ChatRoundRow::roundSeq).containsExactly(0, 1, 0);
        assertThat(rows).extracting(ChatRoundRow::assistantTs).containsExactly(t1, t1, t2);
        assertThat(rows).extracting(ChatRoundRow::conversationId).containsOnly("conv-rt");
    }

    @Test
    @DisplayName("assistant_ts 截断到微秒;空 / null 内容不写行")
    void truncates_ts_and_skips_empty() {
        Instant t = Instant.parse("2026-12-05T10:00:00Z").plusNanos(999_999_999L);
        repository.saveAll("conv-ts", t, List.of("x"));
        repository.saveAll("conv-ts", t, List.of());
        repository.saveAll("conv-ts", t, null);

        List<ChatRoundRow> rows = repository.findByConversationId("conv-ts");
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.assistantTs()).isEqualTo(Instant.parse("2026-12-05T10:00:00Z").plusNanos(999_999_000L));
            assertThat(r.content()).isEqualTo("x");
        });
    }

    @Test
    @DisplayName("ensureSchema 幂等 —— 重复调用(含同库新实例)不抛,既有数据不受影响")
    void ensureSchema_idempotent() {
        assertThatCode(() -> repository.ensureSchema()).doesNotThrowAnyException();
        JdbcLoomChatRoundRepository another = new JdbcLoomChatRoundRepository(new JdbcTemplate(ds));
        assertThatCode(another::ensureSchema).doesNotThrowAnyException();
        repository.saveAll("conv-none", Instant.parse("2026-12-05T11:00:00Z"), List.of("x"));
        assertThat(another.findByConversationId("conv-none")).hasSize(1);
    }

    @Test
    @DisplayName("会话隔离 + deleteByConversation 只删本会话,null/空白/不存在返回 0 不抛")
    void isolation_and_delete() {
        Instant t = Instant.parse("2026-12-05T12:00:00Z");
        repository.saveAll("conv-del", t, List.of("一", "二"));
        repository.saveAll("conv-keep", t, List.of("别家"));

        assertThat(repository.deleteByConversation("conv-del")).isEqualTo(2);
        assertThat(repository.findByConversationId("conv-del")).isEmpty();
        assertThat(repository.findByConversationId("conv-keep")).hasSize(1);
        assertThat(repository.findByConversationId("conv-unknown")).isEmpty();
        assertThat(repository.findByConversationId(null)).isEmpty();

        assertThat(repository.deleteByConversation("conv-not-exist")).isZero();
        assertThat(repository.deleteByConversation(null)).isZero();
        assertThat(repository.deleteByConversation("   ")).isZero();
        assertThat(repository.deleteByConversation("conv-del")).isZero();
    }

    @Test
    @DisplayName("库迁移(V1.0 + V2.1)建表可用 —— 全新库跑完迁移后仓储零兜底直写直读")
    void flywayMigrations_createTable_usableWithoutEnsureSchema() {
        DriverManagerDataSource fresh = new DriverManagerDataSource();
        fresh.setDriverClassName("org.h2.Driver");
        fresh.setUrl("jdbc:h2:mem:loom-round-flyway-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        fresh.setUsername("sa");
        fresh.setPassword("");
        org.flywaydb.core.Flyway flyway = org.flywaydb.core.Flyway.configure()
                .dataSource(fresh)
                .locations("classpath:db/migration")
                .load();
        assertThat(flyway.migrate().success).isTrue();

        JdbcLoomChatRoundRepository viaFlyway = new JdbcLoomChatRoundRepository(new JdbcTemplate(fresh));
        Instant t = Instant.parse("2026-12-05T13:00:00Z");
        viaFlyway.saveAll("conv-flyway", t, List.of("🚀中间轮"));
        assertThat(viaFlyway.findByConversationId("conv-flyway"))
                .singleElement()
                .satisfies(r -> {
                    assertThat(r.content()).isEqualTo("🚀中间轮");
                    assertThat(r.assistantTs()).isEqualTo(t);
                });
    }
}
