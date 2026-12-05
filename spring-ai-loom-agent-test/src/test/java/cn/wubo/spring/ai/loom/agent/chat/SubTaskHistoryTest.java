package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.model.SubTaskStatus;
import cn.wubo.spring.ai.loom.agent.subtask.SubTaskRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 历史回放子任务数据挂载的回归锁。
 *
 * <p><b>缺陷背景</b>：实时对话里子任务以 chip 浮出（状态 / 耗时 / 结果），历史回放却只剩一行
 * {@code startSubTasks 7m51s}。根因有二：① 渲染器只认单数 {@code startSubTask}，并行工具
 * {@code startSubTasks} 落到通用折叠行；② 主界面历史接口不带 {@code loom_subtask_history} 数据，
 * chip 只能从 result 文本前缀猜状态。{@link SubTaskHistory#attach} 负责 ②——
 * 把子任务记录挂到对应工具条目的 {@code subTasks} 字段上。
 *
 * <p><b>配对依据</b>：工具调用的执行窗口 = {@code [createdAt - durationMs, createdAt]}
 * （{@code LoggingToolCallback} 在工具返回时记 {@code createdAt} 与耗时），子任务的
 * {@code startedAt} 必然落在窗口内。不用 prompt 文本比对 —— 单数工具的 prompt 在
 * {@link ToolCallHistory} 里会被截断到 256 字符。
 */
@DisplayName("历史回放子任务数据挂载")
class SubTaskHistoryTest {

    private static final Instant T0 = Instant.parse("2026-12-05T07:16:44Z");

    private static SubTaskRegistry.SubTaskRecord rec(String id, String prompt, SubTaskStatus status,
                                                     long startedOffsetMs, long finishedOffsetMs,
                                                     String error, String result) {
        return new SubTaskRegistry.SubTaskRecord(id, "user-1", "conv-1", prompt, status,
                T0.toEpochMilli() + startedOffsetMs, T0.toEpochMilli() + finishedOffsetMs, error, result, null);
    }

    private static Map<String, Object> toolEntry(String toolName, String callId, long durationMs, Instant createdAt) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("messageType", "TOOL_CALL");
        e.put("toolName", toolName);
        e.put("toolCallId", callId);
        e.put("durationMs", durationMs);
        e.put("createdAt", createdAt.toString());
        return e;
    }

    @Test
    @DisplayName("并行 startSubTasks：窗口内的子任务记录按开始时间挂到 subTasks，窗口外的不要")
    void batchSubtasksAttachedByToolWindow() {
        Map<String, Object> entry = toolEntry("startSubTasks", "tc-batch", 470_000L, T0.plusSeconds(470));
        // 窗口 = [T0, T0+470s]；两条在窗口内，一条属于之后的另一个工具调用（窗口外）
        List<SubTaskRegistry.SubTaskRecord> records = List.of(
                rec("sub-b", "维度二", SubTaskStatus.FAILED, 1_000L, 300_000L, "boom", null),
                rec("sub-a", "维度一", SubTaskStatus.COMPLETED, 0L, 72_000L, null, "结果 A"),
                rec("sub-late", "别的工具的子任务", SubTaskStatus.COMPLETED, 600_000L, 700_000L, null, "迟到的"));

        List<Map<String, Object>> out = SubTaskHistory.attach(new ArrayList<>(List.of(entry)), records);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subTasks = (List<Map<String, Object>>) out.get(0).get("subTasks");
        assertThat(subTasks)
                .as("只挂执行窗口内的两条,按 startedAt 升序")
                .extracting(s -> s.get("id"))
                .containsExactly("sub-a", "sub-b");
        assertThat(subTasks.get(0))
                .containsEntry("prompt", "维度一")
                .containsEntry("status", "COMPLETED")
                .containsEntry("durationMs", 72_000L)
                .containsEntry("result", "结果 A");
        assertThat(subTasks.get(0).get("error")).as("无错误时 error 显式为 null(前端按 falsy 处理)").isNull();
        assertThat(subTasks.get(1))
                .containsEntry("status", "FAILED")
                .containsEntry("error", "boom");
    }

    @Test
    @DisplayName("单数 startSubTask：同样按窗口挂一条")
    void singleSubtaskAttached() {
        Map<String, Object> entry = toolEntry("startSubTask", "tc-one", 30_000L, T0.plusSeconds(30));
        List<SubTaskRegistry.SubTaskRecord> records = List.of(
                rec("sub-1", "整理资料", SubTaskStatus.COMPLETED, 500L, 29_000L, null, "完成"));

        List<Map<String, Object>> out = SubTaskHistory.attach(new ArrayList<>(List.of(entry)), records);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> subTasks = (List<Map<String, Object>>) out.get(0).get("subTasks");
        assertThat(subTasks).extracting(s -> s.get("id")).containsExactly("sub-1");
    }

    @Test
    @DisplayName("非子任务工具条目原样不动；无记录时挂空列表（防空转哨兵）")
    void nonSubtaskEntriesUntouched() {
        Map<String, Object> ask = toolEntry("askUser", "tc-ask", 1_000L, T0.plusSeconds(1));
        Map<String, Object> orphan = toolEntry("startSubTasks", "tc-none", 1_000L, T0.plusSeconds(500));

        List<Map<String, Object>> out = SubTaskHistory.attach(
                new ArrayList<>(List.of(ask, orphan)),
                List.of(rec("sub-x", "别的窗口", SubTaskStatus.COMPLETED, 0L, 100L, null, "r")));

        assertThat(out.get(0)).as("askUser 条目不得被挂 subTasks").doesNotContainKey("subTasks");
        assertThat(out.get(1).get("subTasks"))
                .as("窗口内无记录 → 空列表(前端据此回退旧行为,不渲染假 chip)")
                .isEqualTo(List.of());
    }

    @Test
    @DisplayName("工具返回之后才启动的子任务不挂：连续两次并行调用，第二次的子任务不得重复出现在第一次里")
    void recordStartedAfterToolCallEndIsNotAttached() {
        Map<String, Object> first = toolEntry("startSubTasks", "tc-first", 470_000L, T0.plusSeconds(470));
        // 第二次调用在第一次返回后 500ms 就发起（模型往返很快），耗时 60s → 窗口 [470.5s, 530.5s]
        Map<String, Object> second = toolEntry("startSubTasks", "tc-second", 60_000L, T0.plusMillis(530_500));
        // 第二次的子任务 startedAt 落在第一次窗口上界 +1s 容差内 —— 上界放宽时会被重复挂到第一次调用上。
        List<SubTaskRegistry.SubTaskRecord> records = List.of(
                rec("sub-first", "维度一", SubTaskStatus.COMPLETED, 0L, 470_000L, null, "A"),
                rec("sub-second", "维度二", SubTaskStatus.COMPLETED, 470_500L, 530_500L, null, "B"));

        List<Map<String, Object>> out = SubTaskHistory.attach(new ArrayList<>(List.of(first, second)), records);

        assertThat(idsOf(out.get(0))).as("第一次调用只挂自己的子任务").containsExactly("sub-first");
        assertThat(idsOf(out.get(1))).as("第二次调用只挂自己的子任务").containsExactly("sub-second");
    }

    @Test
    @DisplayName("边界：startedAt 恰等于工具返回时刻仍算窗口内（上界闭区间）")
    void recordStartedExactlyAtToolCallEndIsAttached() {
        Map<String, Object> entry = toolEntry("startSubTask", "tc-edge", 0L, T0.plusSeconds(470));
        List<SubTaskRegistry.SubTaskRecord> records = List.of(
                rec("sub-edge", "压线启动", SubTaskStatus.COMPLETED, 470_000L, 471_000L, null, "ok"));

        List<Map<String, Object>> out = SubTaskHistory.attach(new ArrayList<>(List.of(entry)), records);

        assertThat(idsOf(out.get(0))).containsExactly("sub-edge");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> idsOf(Map<String, Object> entry) {
        return ((List<Map<String, Object>>) entry.get("subTasks")).stream().map(s -> s.get("id")).toList();
    }

    @Test
    @DisplayName("入参为 null 时不抛异常")
    void nullInputsAreSafe() {
        assertThat(SubTaskHistory.attach(null, null)).isNull();
        List<Map<String, Object>> entries = new ArrayList<>(List.of(toolEntry("startSubTask", "tc", 1L, T0)));
        assertThat(SubTaskHistory.attach(entries, null).get(0).get("subTasks")).isEqualTo(List.of());
    }
}
