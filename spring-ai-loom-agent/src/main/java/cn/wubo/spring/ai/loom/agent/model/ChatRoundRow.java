package cn.wubo.spring.ai.loom.agent.model;

import java.time.Instant;

/**
 * {@code loom_chat_round} 的一行：某个外层迭代里<b>带 tool_calls 的中间轮</b>文本
 * （2026-12-05 回放与实时同构）。
 *
 * <p>chat memory 每迭代只有一行 ASSISTANT = 末轮文本，中间轮文本（模型调用工具前说的
 * 那句话）无处可存。本表只存 chat memory 装不下的部分：<b>末轮文本不重复存</b>。
 *
 * @param conversationId 会话 ID
 * @param assistantTs    该迭代 ASSISTANT 行的 {@code timestamp}（读侧等值关联的锚，微秒精度）
 * @param roundSeq       迭代内轮序（0 基，按模型轮先后）
 * @param content        中间轮文本原文
 */
public record ChatRoundRow(String conversationId, Instant assistantTs, int roundSeq, String content) {
}
