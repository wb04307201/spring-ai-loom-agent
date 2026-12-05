package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.model.ChatRoundRow;

import java.time.Instant;
import java.util.List;

/**
 * {@code loom_chat_round} 中间轮文本仓储（2026-12-05 回放与实时同构）。
 *
 * <p>写入方唯一：{@code LoomAgenticLoopAdvisor.finalizeIteration} —— 与该迭代的
 * ASSISTANT 行同一个显式时间戳落库（行存在 ⇔ 该迭代有中间轮文本）。
 * 读取方：{@code GET spring/ai/loom/conversation/{id}}（{@link ChatHistoryAssembler}
 * 按 {@code timestamp = assistant_ts} 等值拼进 ASSISTANT 条目正文之前）。
 *
 * <p>降级契约：本接口<b>不承诺</b>吞异常；聊天流保护由调用方（loop advisor）try/catch +
 * log.warn 承担，与 {@code ToolCallHistory} / steering 审计同策略。
 *
 * <p>默认实现 {@link JdbcLoomChatRoundRepository}（H2/JDBC），bean 经
 * {@code @ConditionalOnMissingBean} 注册，可整体替换。
 */
public interface ILoomChatRoundRepository {

    /**
     * 写某个迭代的中间轮文本（按列表顺序分配 {@code round_seq}，从 0 起）。
     *
     * <p>空 / null 列表、null 会话或时间戳 → no-op（不写行、不删既有行）。
     *
     * @param conversationId 会话 ID
     * @param assistantTs    该迭代 ASSISTANT 行的时间戳（实现侧截断到微秒）
     * @param contents       中间轮文本，按模型轮先后
     */
    void saveAll(String conversationId, Instant assistantTs, List<String> contents);

    /**
     * 按会话查全部中间轮文本，{@code assistant_ts} 升序、同刻按 {@code round_seq} 升序。
     */
    List<ChatRoundRow> findByConversationId(String conversationId);

    /**
     * 删除某会话的全部行（会话删除级联清理）。
     *
     * <p>⚠ 调用方必须已先行完成归属校验（本表仅按 conversation_id 定位行归属，
     * 不校验调用者权限）—— 镜像 {@code ILoomChatSteeringRepository.deleteByConversation} 的 R33 前提。
     *
     * @param convId 会话 ID；null/空白 → 0（no-op）
     * @return 实际删除的行数
     */
    int deleteByConversation(String convId);
}
