-- =============================================================
-- V2.1 库层增量（1.2.2 补充）：loom_chat_steering + loom_chat_round
-- =============================================================
-- 脚本政策（2026-12-05 起，详见 CLAUDE.md「Data Layer」）：
--   · V1.0__init.sql / V2.0__init.sql 自 v1.2.1 起**冻结**（字节不变）——
--     任何改动都会让已部署实例的 Flyway 校验失配（checksum mismatch）。
--   · 1.2.2 起库层 schema / 种子变化一律新增 V2.<n>__<desc>.sql：
--     版本号必须大于已发布的最大版本（当前 2.0），只做加法且幂等
--     （IF NOT EXISTS / WHERE NOT EXISTS），发布后同样冻结。
--   · 不能按发版号命名（如 V1.2.2__…）：Flyway 12.8.0 把"版本号低于已应用
--     最大版本"的待应用迁移判为 Ignored（不执行；校验开着时启动直接失败）。
--   · 幂等的另一个原因：有的实例已通过仓储 ensureSchema 或 dev 快照拿到这两张表。
--   · 升级路径：v1.2.1 实例无需清库，Flyway 增量跑本脚本即可；
--     v1.2.0 实例（V1.0 checksum 不同）仍需清库或 flyway repair。
-- =============================================================


-- =============================================================
-- ==== 第一段：S4 steering 注入审计（spec 2026-11-21 agentic-loop-steering §5.9 / Task 9）====
-- agentic-loop advisor 每真正把一条 steering 注入模型（内层 drain / 外层续跑残留，
-- 单一入口 injectSteeringMessages）写一行；未注入终态（护栏触顶/stop 的
-- NOT_INJECTED）与被拒 steering 绝不写行 —— "行存在 ⇔ 注入发生"是该表作为
-- 确定性标记的契约，Task 10 admin 流水 B2 时间戳改写豁免 + 历史交错按
-- (conversation_id, injected_at, seq) 读取合并。
-- seq = 本 run（一次 SSE 流）内注入序号，从 1 单调递增（loop advisor
-- per-request 实例携带计数器）；injected_at 同刻行靠 seq 稳定定序。
-- 仓储侧另有 ensureSchema 幂等兜底（仿 JdbcLoomScheduleExecutionRepository），
-- IF NOT EXISTS 形态见 JdbcLoomChatSteeringRepository。
-- =============================================================

CREATE TABLE IF NOT EXISTS loom_chat_steering (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 conversation_id VARCHAR(255) NOT NULL,
 username VARCHAR(64) NOT NULL,
 message_text CLOB NOT NULL, -- steering 原文（CLOB 多字节/emoji 无损，审计文案=用户原文）
 injected_at TIMESTAMP NOT NULL,
 seq INT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_loom_chat_steering_conv
 ON loom_chat_steering(conversation_id, injected_at, seq);


-- =============================================================
-- ==== 第二段：loom_chat_round 中间轮文本（2026-12-05 回放与实时同构）====
-- 背景：带 tool_calls 的模型轮会先输出一句说明（"我先调用 listAllowedDirectories…"），
-- 实时把所有轮文本拼进同一段正文（app.js answerText += content）；而 chat memory
-- 每迭代只有一行 ASSISTANT = 末轮文本（LoomAgenticLoopAdvisor.finalizeIteration），
-- 中间轮文本既不进 memory（Spring AI 仓储本就过滤带 tool_calls 的 AssistantMessage，
-- 且 memory 是模型上下文，不该混入过程话）也不进任何表 ⇒ 历史回放只剩末轮。
-- 本表只存 chat memory 装不下的部分：**末轮文本不重复存**（不与 chat memory 重复）。
--
-- 关联：assistant_ts = 该迭代 ASSISTANT 行的 timestamp —— 写 ASSISTANT 行时显式设定
-- CONVERSATION_TS metadata（Spring AI 2.1.0 JdbcChatMemoryRepository 尊重该值），
-- 增量行用同一个值落库，读侧按 timestamp = assistant_ts **等值** join。
-- 不用 sequence_id（每次 add 整表删除重插、值是窗口内位置，跨重写不稳定），
-- 不用"最近 ASSISTANT 行"（工具上限 breach 路径无 ASSISTANT 行 / 20 行窗口裁剪会错挂）。
-- 两列同型 TIMESTAMP(6)，写入前截断到微秒。
--
-- 写入方：LoomAgenticLoopAdvisor.finalizeIteration（与 ASSISTANT 行同点落库；
--   没有 ASSISTANT 行的迭代不落增量行）。空 / 空白中间轮文本不落行
--   （Qwen/DashScope 工具轮 content 为空 ⇒ 本表零行）。
-- 读取方：GET spring/ai/loom/conversation/{id}（ChatHistoryAssembler 按 round_seq
--   升序、无分隔符拼进 ASSISTANT 条目正文之前，前端零改动）。
-- 清理：会话删除级联（DELETE spring/ai/loom/conversation/{id}）；窗口裁剪后的孤儿行
--   读侧忽略（关联不到任何 ASSISTANT 行）。
-- 仓储侧另有 ensureSchema 幂等兜底，IF NOT EXISTS 形态见 JdbcLoomChatRoundRepository。
-- =============================================================

CREATE TABLE IF NOT EXISTS loom_chat_round (
 conversation_id VARCHAR(255) NOT NULL,
 assistant_ts TIMESTAMP(6) NOT NULL, -- 该迭代 ASSISTANT 行的 timestamp（等值关联的锚）
 round_seq INT NOT NULL,             -- 迭代内轮序（0 基，按模型轮先后）
 content CLOB,                       -- 中间轮文本原文（末轮不存）
 created_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,
 PRIMARY KEY (conversation_id, assistant_ts, round_seq)
);
