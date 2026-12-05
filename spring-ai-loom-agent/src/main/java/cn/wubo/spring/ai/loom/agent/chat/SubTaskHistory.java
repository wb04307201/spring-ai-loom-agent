package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.subtask.SubTaskRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 {@code loom_subtask_history} 的子任务记录挂到历史回放的子任务工具条目上 ——
 * 主聊天界面回放渲染子任务 chip 的数据源。
 *
 * <p><b>为什么需要</b>：实时对话里子任务以 chip 浮出（状态 / 耗时 / 结果），历史回放却只剩一行
 * {@code startSubTasks 7m51s}。{@link ToolCallHistory} 只带出工具调用本身（参数 / 结果文本），
 * 不含每个子任务的状态与耗时；chip 只能从 result 文本前缀猜状态，并行工具的结果还是混在一起的。
 * 本类把真实记录挂成条目上的 {@code subTasks} 字段（additive，前端按需渲染）。
 *
 * <p><b>配对依据</b>：工具调用的执行窗口 = {@code [createdAt - durationMs, createdAt]}
 * （{@code LoggingToolCallback} 在工具返回时记 {@code createdAt} 与耗时），子任务的
 * {@code startedAt} 必然落在窗口内。不用 prompt 文本比对 —— 单数工具的 prompt 在
 * {@link ToolCallHistory} 里会被截断到 256 字符，比对会失配。
 *
 * <p><b>降级</b>：入参为 null / 条目无 {@code createdAt} / 窗口内无记录 → 挂空列表，
 * 主聊天界面据此不渲染（工具在参数校验阶段就返回时实时同样没有 chip），绝不抛异常打断历史回看。
 */
public final class SubTaskHistory {

    private static final Logger log = LoggerFactory.getLogger(SubTaskHistory.class);

    /**
     * 窗口<b>下界</b>容差：工具开始时刻与首个子任务 {@code startedAt} 的时钟 / 落库粒度差。
     * 上界<b>不放宽</b>：子任务必然在工具返回之前启动，{@code startedAt > createdAt} 的记录
     * 一定属于之后的调用（连续两次并行调用、模型往返很快时，第二次的子任务会落进
     * 上界 +1s 的旧容差里，被重复挂到第一次调用上）。
     */
    static final long WINDOW_TOLERANCE_MS = 1_000L;

    private SubTaskHistory() {
    }

    /**
     * 给子任务工具条目挂 {@code subTasks}（原地修改并返回入参列表）。
     *
     * @param entries {@link ToolCallHistory#inject} 的条目列表（可为 null，原样返回）
     * @param records 本会话的子任务记录（调用方按 username + conversationId 查出；可为 null）
     * @return 入参 entries（同一引用）
     */
    public static List<Map<String, Object>> attach(List<Map<String, Object>> entries,
                                                   List<SubTaskRegistry.SubTaskRecord> records) {
        if (entries == null) {
            return null;
        }
        List<SubTaskRegistry.SubTaskRecord> recs = records == null ? List.of() : records;
        for (Map<String, Object> entry : entries) {
            if (entry == null || !ToolCallHistory.isSubtaskTool(String.valueOf(entry.get("toolName")))) {
                continue;
            }
            try {
                entry.put("subTasks", match(entry, recs));
            } catch (Exception e) {
                // 与 ToolCallHistory.inject 同策略：挂载失败不炸历史回看，降级为"无子任务数据"。
                log.warn("挂载子任务记录失败，按无子任务数据返回: tool={} err={}: {}",
                        entry.get("toolCallId"), e.getClass().getSimpleName(), e.getMessage());
                entry.put("subTasks", List.of());
            }
        }
        return entries;
    }

    /** 工具执行窗口内的子任务记录，按 startedAt 升序。 */
    private static List<Map<String, Object>> match(Map<String, Object> entry,
                                                   List<SubTaskRegistry.SubTaskRecord> records) {
        Instant end = ToolCallHistory.createdAtOf(entry);
        if (end == null) {
            return List.of();
        }
        long endMs = end.toEpochMilli();
        long startMs = endMs - Math.max(durationOf(entry), 0L);
        List<SubTaskRegistry.SubTaskRecord> hits = new ArrayList<>();
        for (SubTaskRegistry.SubTaskRecord r : records) {
            if (r == null) {
                continue;
            }
            if (r.startedAt() >= startMs - WINDOW_TOLERANCE_MS && r.startedAt() <= endMs) {
                hits.add(r);
            }
        }
        hits.sort(Comparator.comparingLong(SubTaskRegistry.SubTaskRecord::startedAt));
        List<Map<String, Object>> out = new ArrayList<>(hits.size());
        for (SubTaskRegistry.SubTaskRecord r : hits) {
            out.add(toMap(r));
        }
        return out;
    }

    private static long durationOf(Map<String, Object> entry) {
        Object v = entry.get("durationMs");
        return v instanceof Number n ? n.longValue() : 0L;
    }

    /** 键与 admin 流水页 SUBTASK 事件的 data 对齐（id / prompt / status / durationMs / error / result）。 */
    private static Map<String, Object> toMap(SubTaskRegistry.SubTaskRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.subTaskId());
        m.put("prompt", r.prompt());
        m.put("status", r.status() == null ? null : r.status().name());
        m.put("startedAt", r.startedAt());
        m.put("finishedAt", r.finishedAt());
        m.put("durationMs", Math.max(0L, r.finishedAt() - r.startedAt()));
        m.put("error", r.errorMessage());
        m.put("result", r.resultText());
        return m;
    }
}
