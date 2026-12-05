package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.model.ChatRoundRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * H2 / JDBC-backed {@link ILoomChatRoundRepository}（2026-12-05 回放与实时同构）。
 *
 * <p>Schema 主路径是 Flyway {@code V2.1__add_chat_steering_and_chat_round.sql} 第二段；
 * {@link #ensureSchema()} 为幂等兜底（Flyway 被绕过 / 消费方自带库的部署），仿
 * {@code JdbcLoomChatSteeringRepository}：bean 装配时调用一次，重复调用零副作用。
 *
 * <p>本实现不吞 {@link #saveAll} 异常 —— 聊天流保护在调用方
 * （{@code LoomAgenticLoopAdvisor.finalizeIteration} try/catch + log.warn）。
 *
 * <p>{@code assistant_ts} 与 chat memory 的 {@code timestamp} 列同型（{@code TIMESTAMP(6)}），
 * 写入前截断到微秒，保证读侧等值关联不因精度往返失配。
 */
public class JdbcLoomChatRoundRepository implements ILoomChatRoundRepository {

    public static final String TABLE_NAME = "loom_chat_round";

    private static final Logger log = LoggerFactory.getLogger(JdbcLoomChatRoundRepository.class);

    /** 与 V2.1 第二段同形，仅多 IF NOT EXISTS 做幂等兜底。主键即 (conversation_id, assistant_ts, round_seq) 查询索引。 */
    private static final String DDL = "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
            + " conversation_id VARCHAR(255) NOT NULL,"
            + " assistant_ts TIMESTAMP(6) NOT NULL,"
            + " round_seq INT NOT NULL,"
            + " content CLOB,"
            + " created_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,"
            + " PRIMARY KEY (conversation_id, assistant_ts, round_seq)"
            + ")";

    private static final String INSERT_SQL =
            "INSERT INTO " + TABLE_NAME
                    + " (conversation_id, assistant_ts, round_seq, content, created_at)"
                    + " VALUES (?, ?, ?, ?, ?)";

    private static final String DELETE_BY_CONV_SQL =
            "DELETE FROM " + TABLE_NAME + " WHERE conversation_id = ?";

    private static final RowMapper<ChatRoundRow> ROW_MAPPER = (rs, n) -> new ChatRoundRow(
            rs.getString("conversation_id"),
            rs.getTimestamp("assistant_ts").toInstant(),
            rs.getInt("round_seq"),
            rs.getString("content"));

    private final JdbcTemplate jdbc;

    public JdbcLoomChatRoundRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 幂等兜底建表（IF NOT EXISTS）。主路径 schema 来自 V2.1 增量脚本。 */
    public void ensureSchema() {
        jdbc.execute(DDL);
        log.debug("JdbcLoomChatRoundRepository schema ensured at {}", TABLE_NAME);
    }

    @Override
    public void saveAll(String conversationId, Instant assistantTs, List<String> contents) {
        if (conversationId == null || conversationId.isBlank() || assistantTs == null
                || contents == null || contents.isEmpty()) {
            return;
        }
        Timestamp ts = Timestamp.from(assistantTs.truncatedTo(ChronoUnit.MICROS));
        Timestamp now = Timestamp.from(Instant.now());
        int seq = 0;
        for (String content : contents) {
            jdbc.update(INSERT_SQL, conversationId, ts, seq++, content, now);
        }
    }

    @Override
    public List<ChatRoundRow> findByConversationId(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        return jdbc.query(
                "SELECT conversation_id, assistant_ts, round_seq, content"
                        + " FROM " + TABLE_NAME
                        + " WHERE conversation_id = ?"
                        + " ORDER BY assistant_ts, round_seq",
                ROW_MAPPER, conversationId);
    }

    @Override
    public int deleteByConversation(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return 0;
        }
        return jdbc.update(DELETE_BY_CONV_SQL, conversationId);
    }
}
