package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.model.ChatRoundRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 历史装配把 {@code loom_chat_round} 的中间轮文本拼进对应 ASSISTANT 条目正文的回归锁
 * （2026-12-05 回放与实时同构）。
 *
 * <p>关联方式 = ASSISTANT 行时间戳与 {@code assistant_ts} <b>等值</b>（两边都截断到微秒）。
 * 不用 sequence_id（每次 add 整表删除重插、值是窗口内位置），不用"最近 ASSISTANT 行"
 * （工具上限 breach 路径 / 窗口裁剪会错挂）。
 *
 * <p>拼接<b>无分隔符</b>：实时就是 {@code answerText += data.content} 直接拼。
 */
@DisplayName("ChatHistoryAssembler 中间轮文本拼接")
class ChatHistoryAssemblerRoundTextTest {

    private static final String CONV = "conv-round";
    private static final Instant T0 = Instant.parse("2026-12-05T10:00:00Z");
    private static final Instant T1 = T0.plusSeconds(5);

    private static Message user(String text, Instant ts) {
        return UserMessage.builder().text(text)
                .metadata(Map.of(JdbcChatMemoryRepository.CONVERSATION_TS, ts))
                .build();
    }

    private static Message assistant(String text, Instant ts) {
        return AssistantMessage.builder().content(text)
                .properties(Map.of(JdbcChatMemoryRepository.CONVERSATION_TS, ts))
                .build();
    }

    private static ChatRoundRow row(Instant assistantTs, int roundSeq, String content) {
        return new ChatRoundRow(CONV, assistantTs, roundSeq, content);
    }

    @Test
    @DisplayName("中间轮文本按 round_seq 升序拼在 ASSISTANT 正文之前,无分隔符")
    void round_texts_prepended_in_round_order_without_separator() {
        List<Message> msgs = List.of(user("任务", T0), assistant("完成。", T1));
        // 故意乱序给出,读侧必须按 round_seq 定序
        List<ChatRoundRow> rows = List.of(
                row(T1, 1, "再调用 B。"),
                row(T1, 0, "我先调用 A。"));

        List<Map<String, Object>> out = ChatHistoryAssembler.assemble(null, CONV, msgs, List.of(), rows);

        assertThat(out).hasSize(2);
        assertThat(out.get(0).get("text")).isEqualTo("任务");
        assertThat(out.get(1).get("text"))
                .as("回放正文 = 中间轮按序 + 末轮,与实时拼接逐字一致")
                .isEqualTo("我先调用 A。再调用 B。完成。");
        assertThat(out.get(1).get("timestamp")).as("条目形状不变").isEqualTo(T1.toString());
    }

    @Test
    @DisplayName("关联不到的行(别的迭代 / 窗口裁剪后的孤儿)被忽略;USER 条目永不被拼")
    void unmatched_rows_ignored_and_user_rows_untouched() {
        List<Message> msgs = List.of(user("任务", T0), assistant("完成。", T1));
        List<ChatRoundRow> rows = List.of(
                row(T0.plusSeconds(9), 0, "别的迭代的中间轮"),
                row(T0, 0, "与 USER 行同刻的孤儿行"),
                row(T1, 0, "我先调用 A。"));

        List<Map<String, Object>> out = ChatHistoryAssembler.assemble(null, CONV, msgs, List.of(), rows);

        assertThat(out.get(0).get("text")).as("USER 条目不拼").isEqualTo("任务");
        assertThat(out.get(1).get("text")).isEqualTo("我先调用 A。完成。");
    }

    @Test
    @DisplayName("assistant_ts 带纳秒尾数时截断到微秒再关联(与 TIMESTAMP(6) 列精度一致)")
    void assistant_ts_truncated_to_micros() {
        List<Message> msgs = List.of(assistant("完成。", T1));
        List<ChatRoundRow> rows = List.of(row(T1.plusNanos(900), 0, "我先调用 A。"));

        List<Map<String, Object>> out = ChatHistoryAssembler.assemble(null, CONV, msgs, List.of(), rows);

        assertThat(out.get(0).get("text")).isEqualTo("我先调用 A。完成。");
    }

    @Test
    @DisplayName("无增量行(null / 空)时输出与 4 参重载逐条一致")
    void no_rows_behaves_like_before() {
        List<Message> msgs = List.of(user("任务", T0), assistant("完成。", T1));

        List<Map<String, Object>> withNull = ChatHistoryAssembler.assemble(null, CONV, msgs, List.of(), null);
        List<Map<String, Object>> withEmpty = ChatHistoryAssembler.assemble(null, CONV, msgs, List.of(), List.of());
        List<Map<String, Object>> legacy = ChatHistoryAssembler.assemble(null, CONV, msgs, List.of());

        assertThat(withNull).isEqualTo(legacy).isEqualTo(withEmpty);
        assertThat(withNull.get(1).get("text")).isEqualTo("完成。");
    }
}
