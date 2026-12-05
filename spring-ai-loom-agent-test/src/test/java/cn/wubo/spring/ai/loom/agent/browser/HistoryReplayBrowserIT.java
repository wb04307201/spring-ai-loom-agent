package cn.wubo.spring.ai.loom.agent.browser;

import cn.wubo.spring.ai.loom.agent.model.ToolCallLog;
import cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 14(spec 2026-11-21 agentic-loop-steering)历史回放气泡分组 BrowserIT(A6/G5,R25 合并门禁)。
 *
 * <p><b>契约背景</b>:Task 10 起 {@code GET /spring/ai/loom/conversation/{id}} 由
 * ChatHistoryAssembler 按 Instant 把 TOOL_CALL 条目 interleave 进消息时间轴(同刻消息在前)。
 * 真实 run 里工具完成时刻恒早于其迭代 ASSISTANT 文本行的落库时刻,交错序典型为
 * {@code [USER(轮初), TOOL_CALL(迭代1), ASSISTANT(迭代1), USER(steering 注入),
 * TOOL_CALL(迭代2), ASSISTANT(迭代2)]}。旧前端 renderMessages 把 TOOL_CALL 挂
 * {@code _lastBotBubble || mainContent} —— 工具先于本轮气泡到达时悬浮在 mainContent 顶部
 * (R25 过渡态),或错挂进上一轮气泡。本 IT 用<b>真实历史端点</b>(JDBC 灌库,零 mock 形状漂移)
 * 驱动 switchTo 回放,锁定收敛。
 *
 * <p>覆盖(spec §5.6/§5.10,task-14-brief Step 1 五条逐一对应 + R30):
 * ① replay_bubble_grouping_matches_live —— 2 迭代 + 中段插话 run 回放侧序 =
 * 用户/AI/用户(插话)/AI(steering USER 行天然拆气泡,与 live 事件驱动分组同构),文本按气泡隔离;
 * ② tool_call_in_correct_bubble_after_replay —— <b>R25 硬验收</b>:迭代1 的 askUser 只读卡片
 * 落在迭代1 的气泡内(非末尾气泡、非 mainContent 悬浮),mavenBuild 行落进气泡2,
 * {@code #mainContent > .tool-call-inline} 恒 0(过渡态终结);顺带锁历史 askUser 条目
 * 经 tool-call-renderer 渲染为只读冻结卡(已答 ✓ 徽章、无交互按钮);
 * ③ thinking_per_iteration_after_replay —— 同轮多条 ASSISTANT 行(纯迭代续跑,无 steering)=
 * 同一气泡内分段,每段独立思考折叠(±10s 配对);分隔线按 spec §5.6 裁定<b>不进历史</b>;
 * ④ steering_html_inert_after_replay —— Review Focus 1:历史 USER/ASSISTANT 行文本携带
 * {@code <img onerror>}/{@code <script>} → 回放全程不执行、DOM 无 [onerror]/script 残留
 * (旧代码 origin.innerHTML=raw 正是本任务的 XSS 面,改 textContent);
 * ⑤ legacy_single_turn_replay_unchanged —— A1:无 steering、工具 ts 天然最晚的旧会话回放
 * 与改造前一致(1 用户气泡 + 1 AI 气泡 + 工具挂气泡尾正文后/操作栏前 + 思考容器唯一 +
 * 复制载荷逐字节一致);多轮旧会话分组不变;
 * ⑥ askuser_frame_dispatch_route —— R30 补咬:askUser 事件帧走<b>生产 SSE 分派路由</b>
 * (app.js {@code if (data.askUser) askUserCards.render(...)}),Task 13 测试缝绕开了该行。
 *
 * <p>harness 沿用 EventBubbleBrowserIT 惯例(R26 awaitRoute 切片泵送)。浏览器 IT 与灌库共用
 * 同一 Spring 上下文/数据源(./target/test-ds),ADMIN_USER 即数据归属用户。
 */
@DisplayName("Task 14 历史回放:USER 行气泡分组 + TOOL_CALL 归位(R25)+ XSS inert")
class HistoryReplayBrowserIT extends BrowserTestBase {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private IToolCallLogRepository toolCallLogRepository;

    @Autowired
    private cn.wubo.spring.ai.loom.agent.chat.ILoomChatRoundRepository chatRoundRepository;

    private static final Page.WaitForFunctionOptions WF_10S =
            new Page.WaitForFunctionOptions().setTimeout(10_000).setPollingInterval(100);

    /** 固定基准时刻(微秒级整值,规避 TIMESTAMP 精度往返,同 HistoryInterleaveTest 惯例)。 */
    private static final Instant T0 = Instant.parse("2026-11-21T10:00:00Z");

    // ==================== 通用 harness ====================

    private Page openChatReady(BrowserContext ctx) {
        Page page = newPage(ctx);
        page.navigate(baseUrl + UI + "index.html");
        page.waitForSelector("#textarea");
        page.waitForFunction("() => !!window._loomAgent", null, WF_10S);
        page.waitForFunction(
                "() => { const el=document.getElementById('sidebarList');"
                        + " return !!el && !el.querySelector('.sidebar-loading'); }", null, WF_10S);
        return page;
    }

    /** 建会话归属(否则 GET /conversation/{id} 按跨用户读 403)。 */
    private String newConv() {
        String conv = "hist-replay-" + java.util.UUID.randomUUID();
        jdbcTemplate.update(
                "MERGE INTO user_conversation (username, conversation_id) KEY (username, conversation_id) VALUES (?, ?)",
                ADMIN_USER, conv);
        return conv;
    }

    /** content 存纯文本(与 JdbcChatMemoryRepository 2.0.2 实际存储一致)。 */
    private void seedMemory(String conv, String type, String text, Instant ts, int seq) {
        jdbcTemplate.update(
                "INSERT INTO spring_ai_chat_memory (conversation_id, content, type, timestamp, sequence_id) "
                        + "VALUES (?, ?, ?, ?, ?)",
                conv, text, type, Timestamp.from(ts), seq);
    }

    private void seedTool(String conv, String callId, String name,
                          String argsJson, String result, Instant createdAt) {
        seedTool(conv, callId, name, argsJson, result, createdAt, 1500L);
    }

    private void seedTool(String conv, String callId, String name,
                          String argsJson, String result, Instant createdAt, long durationMs) {
        toolCallLogRepository.save(new ToolCallLog(null, conv, ADMIN_USER, callId, name,
                argsJson, result, false, durationMs, createdAt));
    }

    /** 子任务历史行(loom_subtask_history)—— 回放 chip 的数据源;时间相对 T0 的毫秒偏移。 */
    private void seedSubtask(String conv, String subId, String prompt, String status,
                             long startedOffsetMs, long finishedOffsetMs, String error, String result) {
        jdbcTemplate.update(
                "INSERT INTO loom_subtask_history (subtask_id, username, conversation_id, prompt, status,"
                        + " started_at, finished_at, error_message, result_text) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                subId, ADMIN_USER, conv, prompt, status,
                T0.toEpochMilli() + startedOffsetMs, T0.toEpochMilli() + finishedOffsetMs, error, result);
    }

    /** reasoning 行 created_at 贴近其 ASSISTANT 行(±10s 就近配对,Task 4/6)。 */
    private void seedReasoning(String conv, int seq, String text, Instant ts) {
        jdbcTemplate.update(
                "INSERT INTO loom_chat_reasoning (conversation_id, seq, reasoning_text, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                conv, seq, text, Timestamp.from(ts), Timestamp.from(ts));
    }

    /**
     * 走真实历史端点回放:conversation.switchTo → GET /conversation/{id} → renderMessages。
     * expectText 必须是该会话独有的行文本 —— 防「conversationId 已切但旧 DOM 未清」竞态
     * (switchTo 先改 state 再 await fetch,只等 .chat-item 会读到上一个会话的残留视图)。
     */
    private void replay(Page page, String conv, String expectText) {
        page.evaluate("(id) => window._loomAgent.conversation.switchTo(id)", conv);
        page.waitForFunction(
                "(a) => window._loomAgent.state.conversationId === a[0]"
                        + " && document.querySelector('#mainContent .chat-item')"
                        + " && document.getElementById('mainContent').innerText.includes(a[1])",
                List.of(conv, expectText), WF_10S);
    }

    /**
     * 交错序 run(迭代1 含 askUser,迭代2 含 mavenBuild):
     * USER@0 → tc-ask1@2s → ASST1@5s(思考一)→ steering USER@10s → tc-build@12s → ASST2@15s(思考二)。
     * interleave 后端响应序 = 该时间轴序(Task 10 HistoryInterleaveTest 已锁)。
     */
    private void seedInterleavedRun(String conv) {
        seedMemory(conv, "USER", "帮我完成双迭代任务", T0, 1);
        seedTool(conv, "tc-ask1", "askUser",
                "{\"question\":\"先做哪个?\",\"header\":\"顺序\",\"multiSelect\":false}",
                "[用户已回答] 先做A", T0.plusSeconds(2));
        seedMemory(conv, "ASSISTANT", "迭代一的回答", T0.plusSeconds(5), 2);
        seedReasoning(conv, 1, "思考一:先确认顺序", T0.plusSeconds(5).plusMillis(200));
        seedMemory(conv, "USER", "插话:换个角度", T0.plusSeconds(10), 3);
        seedTool(conv, "tc-build", "mavenBuild", "{\"goals\":\"package\"}",
                "BUILD SUCCESS", T0.plusSeconds(12));
        seedMemory(conv, "ASSISTANT", "迭代二的回答", T0.plusSeconds(15), 4);
        seedReasoning(conv, 2, "思考二:打包验证", T0.plusSeconds(15).plusMillis(200));
    }

    private static BlockingQueue<Route> holdStreams(Page page) {
        BlockingQueue<Route> q = new LinkedBlockingQueue<>();
        page.route("**/spring/ai/loom/stream", q::add);
        return q;
    }

    private static void fulfillSse(Route route, String... frameJsons) {
        StringBuilder sb = new StringBuilder();
        for (String f : frameJsons) sb.append("data: ").append(f).append("\n\n");
        try {
            route.fulfill(new Route.FulfillOptions()
                    .setStatus(200).setContentType("text/event-stream").setBody(sb.toString()));
        } catch (Exception ignored) {
            // 测试失败/上下文已关:请求可能已被 abort,忽略收尾异常,不掩盖真实断言结果
        }
    }

    /** R26:route 事件投递依赖测试线程回到 Playwright 调用,切片泵送,不能裸 poll。 */
    private static Route awaitRoute(BlockingQueue<Route> q, Page page, long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            Route r = q.poll();
            if (r != null) return r;
            page.waitForTimeout(50);
        }
        return q.poll();
    }

    private void waitIdle(Page page) {
        page.waitForFunction(
                "() => !window._loomAgent.state.isStreaming"
                        + " && window._loomAgent.state.inputMode === 'IDLE'", null, WF_10S);
    }

    private void newConversation(Page page) {
        String before = (String) page.evaluate("() => window._loomAgent.state.conversationId || ''");
        page.click("#new-chat-btn");
        page.waitForFunction(
                "(b) => window._loomAgent.state.conversationId && window._loomAgent.state.conversationId !== b",
                before, WF_10S);
    }

    // ==================== ① 回放分组与 live 一致(A6/G5) ====================

    @Test
    @DisplayName("① 2迭代+中段插话:回放侧序=用户/AI/用户(插话)/AI,文本按气泡隔离,零悬浮工具条")
    void replay_bubble_grouping_matches_live() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            String conv = newConv();
            seedInterleavedRun(conv);
            replay(page, conv, "迭代二的回答");

            // 侧序与 live 事件驱动分组同构:用户 → AI(迭代1) → 用户(插话) → AI(迭代2)
            String seq = (String) page.evaluate(
                    "() => [...document.getElementById('mainContent').children]"
                            + ".filter(el => el.classList.contains('chat-item'))"
                            + ".map(el => el.classList.contains('chat-item-right') ? 'U'"
                            + " : el.classList.contains('chat-item-left') ? 'A' : '?').join(',')");
            assertThat(seq).as("回放气泡侧序与 live 一致(插话拆气泡)").isEqualTo("U,A,U,A");

            Boolean isolated = (Boolean) page.evaluate(
                    "() => { const ais=[...document.querySelectorAll('#mainContent .chat-item-left')];"
                            + " return ais.length === 2"
                            + " && ais[0].innerText.includes('迭代一的回答') && !ais[0].innerText.includes('迭代二的回答')"
                            + " && ais[1].innerText.includes('迭代二的回答') && !ais[1].innerText.includes('迭代一的回答'); }");
            assertThat(isolated).as("插话前后文本分属两个 AI 气泡,互不混排").isTrue();

            // 插话用户气泡 = 普通右侧气泡(与 live 转正后的形态一致,不是灰态排队气泡)
            Boolean steerBubble = (Boolean) page.evaluate(
                    "() => { const us=[...document.querySelectorAll('#mainContent .chat-item-right')];"
                            + " return us.length === 2 && us[1].innerText.includes('插话:换个角度')"
                            + " && !us[1].classList.contains('chat-item-queued'); }");
            assertThat(steerBubble).as("steering USER 行回放为普通用户气泡(非灰态)").isTrue();

            assertThat(page.locator("#mainContent > .tool-call-inline").count())
                    .as("R25:零工具条悬浮在气泡外").isZero();
            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ② TOOL_CALL 归位(R25 合并门禁) ====================

    @Test
    @DisplayName("② 迭代1 askUser 卡片只在气泡1;通用工具行彻底去掉,mainContent 顶部零悬浮")
    void tool_call_in_correct_bubble_after_replay() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            String conv = newConv();
            seedInterleavedRun(conv);
            replay(page, conv, "迭代二的回答");

            // 旧过渡态:tc-ask1 先于本轮 ASSISTANT 到达 → _lastBotBubble 为 null → 落 mainContent
            // (悬浮)或错挂上一轮气泡。收敛后必须挂进本轮(气泡1)。
            Boolean askInFirst = (Boolean) page.evaluate(
                    "() => { const ais=[...document.querySelectorAll('#mainContent .chat-item-left')];"
                            + " const card=document.querySelector('[data-tool-call-id=\"tc-ask1\"]');"
                            + " return !!card && ais.length === 2"
                            + " && ais[0].contains(card) && !ais[1].contains(card); }");
            assertThat(askInFirst)
                    .as("迭代1 的 askUser 卡片回放在迭代1 的气泡内,非末尾气泡(#3 回归)")
                    .isTrue();

            // 回放与实时一致:实时对话不显示通用工具调用,回放也彻底去掉(mavenBuild 不再出现)。
            assertThat(page.locator("#mainContent .tool-call-row").count())
                    .as("通用工具调用在主界面回放中彻底去掉(实时也不显示);完整审计在 admin 流水页")
                    .isZero();

            // R30 侧证:历史 askUser 条目经 tool-call-renderer 渲染为只读冻结卡片
            Boolean cardReadOnly = (Boolean) page.evaluate(
                    "() => { const card=document.querySelector('.askuser-card[data-tool-call-id=\"tc-ask1\"]');"
                            + " return !!card && card.classList.contains('askuser-frozen')"
                            + " && card.querySelector('.askuser-state-ok').textContent.includes('已答')"
                            + " && card.querySelector('.askuser-question').textContent.includes('先做哪个?')"
                            + " && !card.querySelector('.ask-chat-btn'); }");
            assertThat(cardReadOnly).as("历史 askUser → 只读冻结卡片(已答 ✓,无交互按钮)").isTrue();

            // 卡片挂在气泡内部的 .askuser-slot(与实时同构),非独立 chat-item
            Boolean inlineInsideBubble = (Boolean) page.evaluate(
                    "() => { const el=document.querySelector('[data-tool-call-id=\"tc-ask1\"]');"
                            + " const node=el.closest('.askuser-slot');"
                            + " return !!node && !!node.closest('.chat-item-left .bubble')"
                            + " && !document.querySelector('.tool-call-item'); }");
            assertThat(inlineInsideBubble).as("askUser 卡片挂在 AI 气泡内部的 .askuser-slot").isTrue();

            assertThat(page.locator("#mainContent > .tool-call-inline").count())
                    .as("R25 合并门禁:回放后 mainContent 顶部不允许有任何悬浮工具条").isZero();
            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ③ 思考按迭代分段回放 ====================

    @Test
    @DisplayName("③ 同轮纯迭代多条 ASSISTANT:同气泡内分段,思考逐段独立,分隔线不进历史")
    void thinking_per_iteration_after_replay() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            String conv = newConv();
            // 同一用户轮内两条 ASSISTANT(无 steering 夹在中间)= 纯迭代续跑。
            // 真实 run 时间轴:每条工具先于其迭代的 ASSISTANT 文本行。
            seedMemory(conv, "USER", "纯迭代任务", T0, 1);
            seedTool(conv, "tc-i1", "readTextFile", "{\"path\":\"a.txt\"}", "file-a", T0.plusSeconds(1));
            seedMemory(conv, "ASSISTANT", "第一段回答", T0.plusSeconds(2), 2);
            seedReasoning(conv, 1, "迭代1思考:读文件", T0.plusSeconds(2).plusMillis(200));
            seedTool(conv, "tc-i2", "searchFiles", "{\"glob\":\"*.java\"}", "found-3", T0.plusSeconds(3));
            seedMemory(conv, "ASSISTANT", "第二段回答", T0.plusSeconds(4), 3);
            seedReasoning(conv, 2, "迭代2思考:再搜索", T0.plusSeconds(4).plusMillis(200));
            replay(page, conv, "第二段回答");

            // 单轮两条 ASSISTANT = 一个 AI 气泡内两个分段(与 live G4 迭代分段同构),
            // 每段各带独立思考折叠,内容互不合并(±10s 配对按 ASSISTANT 行独立注入)。
            Boolean oneBubbleTwoSegments = (Boolean) page.evaluate(
                    "() => { const ais=[...document.querySelectorAll('#mainContent .chat-item-left')];"
                            + " if (ais.length !== 1) return false;"
                            + " const bubble=ais[0].querySelector('.bubble');"
                            + " const tcs=[...bubble.querySelectorAll('.thinking-container')];"
                            + " if (tcs.length !== 2) return false;"
                            + " const b0=tcs[0].querySelector('.thinking-body');"
                            + " const b1=tcs[1].querySelector('.thinking-body');"
                            + " const base=ais[0].querySelector('.bot-content:not(.iteration-segment)');"
                            + " const seg=ais[0].querySelector('.bot-content.iteration-segment');"
                            + " return !!seg"
                            + " && b0.innerText.includes('迭代1思考') && !b0.innerText.includes('迭代2思考')"
                            + " && b1.innerText.includes('迭代2思考') && !b1.innerText.includes('迭代1思考')"
                            + " && tcs.every(t => t.style.display !== 'none')"
                            + " && base.innerText.includes('第一段回答')"
                            + " && seg.innerText.includes('第二段回答'); }");
            assertThat(oneBubbleTwoSegments)
                    .as("纯迭代 = 同一 AI 气泡内分段,每段独立思考折叠")
                    .isTrue();

            // spec §5.6 裁定:迭代分隔线是纯视觉装饰,不进历史(回放不还原)
            assertThat(page.locator("#mainContent .iteration-divider").count())
                    .as("分隔线不进历史(spec §5.6)").isZero();

            // 气泡直接子序 = 思考1 → 回答1 → 思考2 → 回答2(通用工具 readTextFile/searchFiles 已彻底去掉)
            @SuppressWarnings("unchecked")
            List<String> order = (List<String>) (List<?>) page.evaluate(
                    "() => { const bubble=document.querySelector('#mainContent .chat-item-left .bubble');"
                            + " return [...bubble.children]"
                            + ".filter(c => c.classList.contains('thinking-container')"
                            + " || c.classList.contains('tool-call-inline')"
                            + " || c.classList.contains('bot-content'))"
                            + ".map(c => { if (c.classList.contains('tool-call-inline'))"
                            + " return 'C:'+c.querySelector('[data-tool-call-id]').getAttribute('data-tool-call-id');"
                            + " if (c.classList.contains('thinking-container')) return 'T';"
                            + " return 'A:'+c.innerText.trim(); }); }");
            assertThat(order).as("气泡内直接子元素时间轴序")
                    .containsExactly("T", "A:第一段回答", "T", "A:第二段回答");

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ④ steering HTML inert(Review Focus 1) ====================

    @Test
    @DisplayName("④ 历史 USER 行含 <img onerror> 载荷 → 回放不执行、DOM 无 [onerror] 残留")
    void steering_html_inert_after_replay() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            String conv = newConv();
            // steering 注入文本 = 用户可控;历史 ASSISTANT 文本经 LLM —— 两者都必须 inert。
            // 旧代码 origin.innerHTML=raw 是真实 XSS 面(display:none 不阻止 img 加载触发 onerror)。
            seedMemory(conv, "USER", "问题<img src=x onerror=\"window.__xssU=1\">尾巴", T0, 1);
            seedMemory(conv, "ASSISTANT", "回答<img src=y onerror=\"window.__xssA=1\">正文", T0.plusSeconds(2), 2);
            seedMemory(conv, "USER", "插话<img src=z onerror=\"window.__xssS=1\">", T0.plusSeconds(5), 3);
            seedMemory(conv, "ASSISTANT", "尾答<script>window.__xssX=1</script>", T0.plusSeconds(7), 4);
            replay(page, conv, "尾答");
            // onerror 若被解析,图片加载失败会立即触发;留出触发窗口
            page.waitForTimeout(500);

            Boolean inert = (Boolean) page.evaluate(
                    "() => !window.__xssU && !window.__xssA && !window.__xssS && !window.__xssX"
                            + " && document.querySelectorAll('#mainContent [onerror]').length === 0"
                            + " && document.querySelectorAll('#mainContent script').length === 0");
            assertThat(inert).as("历史行文本载荷(USER 插话/ASSISTANT)经净化/textContent 写入,不可执行").isTrue();

            // 载荷文本仍然可见(转义为纯文本,不是被吞掉)
            Boolean visible = (Boolean) page.evaluate(
                    "() => { const us=[...document.querySelectorAll('#mainContent .chat-item-right')];"
                            + " return us[0].innerText.includes('问题') && us[0].innerText.includes('尾巴')"
                            + " && us[1].innerText.includes('插话'); }");
            assertThat(visible).as("净化后用户文本可见").isTrue();

            // 隐藏复制载荷 origin 必须是纯文本容器(无子元素,原文含 onerror 字样仅作载荷)
            Boolean originSafe = (Boolean) page.evaluate(
                    "() => { const os=[...document.querySelectorAll('#mainContent [id^=\"origin-\"]')];"
                            + " return os.length === 2 && os.every(o => o.children.length === 0)"
                            + " && os[0].textContent.includes('onerror'); }");
            assertThat(originSafe).as("origin 复制载荷 = 未解析的纯原文(textContent 写入)").isTrue();

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ⑤ A1:旧形态回放在新分组下逐位不变 ====================

    @Test
    @DisplayName("⑤ A1:无交错旧会话(工具 ts 最晚)回放与改造前一致")
    void legacy_single_turn_replay_unchanged() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            String conv = newConv();
            // 旧形态:工具完成时刻天然最晚(单迭代无交错),[USER, ASSISTANT, TOOL]
            seedMemory(conv, "USER", "旧形态提问", T0, 1);
            seedMemory(conv, "ASSISTANT", "旧形态的回答", T0.plusSeconds(2), 2);
            seedReasoning(conv, 1, "旧形态思考", T0.plusSeconds(2).plusMillis(200));
            seedTool(conv, "tc-late", "getSkill", "{\"skillName\":\"s\"}", "SKILL", T0.plusSeconds(5));
            replay(page, conv, "旧形态的回答");

            String seq = (String) page.evaluate(
                    "() => [...document.querySelectorAll('#mainContent .chat-item')]"
                            + ".map(el => el.classList.contains('chat-item-right') ? 'U'"
                            + " : el.classList.contains('chat-item-left') ? 'A' : '?').join(',')");
            assertThat(seq).as("旧单轮:1 用户气泡 + 1 AI 气泡").isEqualTo("U,A");

            Boolean unchangedShape = (Boolean) page.evaluate(
                    "() => { const b=document.querySelector('#mainContent .chat-item-left .bubble');"
                            + " const kids=[...b.children];"
                            + " const contentIdx=kids.findIndex(c => c.classList.contains('bot-content'));"
                            + " const actIdx=kids.findIndex(c => c.classList.contains('bubble-actions'));"
                            + " const tc=b.querySelector('.thinking-container');"
                            + " return contentIdx >= 0 && actIdx > contentIdx"
                            + " && kids.filter(c=>c.classList.contains('tool-call-inline')).length === 0"
                            + " && b.querySelectorAll('.iteration-segment').length === 0"
                            + " && b.querySelectorAll('.iteration-divider').length === 0"
                            + " && b.querySelectorAll('.thinking-container').length === 1"
                            + " && tc.style.display !== 'none'"
                            + " && tc.querySelector('.thinking-body').innerText.includes('旧形态思考')"
                            + " && b.querySelector('[id^=\"origin-\"]').textContent === '旧形态的回答'"
                            + " && b.querySelector('.bubble-actions').style.display !== 'none'"
                            + " && b.querySelector('.bot-content').innerText.includes('旧形态的回答'); }");
            assertThat(unchangedShape)
                    .as("通用工具已去掉(无 tool-call-inline)、思考容器唯一、无分段、复制载荷逐字节一致")
                    .isTrue();

            // 多轮旧会话:两轮各自 用户+AI 气泡(与改造前分组一致)
            String conv2 = newConv();
            seedMemory(conv2, "USER", "第一轮问", T0, 1);
            seedMemory(conv2, "ASSISTANT", "第一轮答", T0.plusSeconds(1), 2);
            seedMemory(conv2, "USER", "第二轮问", T0.plusSeconds(2), 3);
            seedMemory(conv2, "ASSISTANT", "第二轮答", T0.plusSeconds(3), 4);
            replay(page, conv2, "第二轮答");
            Boolean twoTurns = (Boolean) page.evaluate(
                    "() => [...document.querySelectorAll('#mainContent .chat-item')]"
                            + ".map(el => el.classList.contains('chat-item-right') ? 'U'"
                            + " : el.classList.contains('chat-item-left') ? 'A' : '?').join(',')"
                            + " === 'U,A,U,A'");
            assertThat(twoTurns).as("多轮旧会话分组不变").isTrue();

            // 未回答的轮次(USER 行后无 ASSISTANT/工具)→ 脚手架必须剪除,A1:旧形态不产出空气泡
            String conv3 = newConv();
            seedMemory(conv3, "USER", "永远不会被回答", T0, 1);
            replay(page, conv3, "永远不会被回答");
            Boolean noEmptyBubble = (Boolean) page.evaluate(
                    "() => document.querySelectorAll('#mainContent .chat-item-right').length === 1"
                            + " && document.querySelectorAll('#mainContent .chat-item-left').length === 0");
            assertThat(noEmptyBubble).as("未回答轮次:只有用户气泡,无空 AI 脚手架气泡(与改造前一致)")
                    .isTrue();

            // 纯工具无文本(异常降级形态:只有通用工具、没有消息)→ 工具彻底去掉后回放为空
            String conv4 = newConv();
            seedTool(conv4, "tc-orphan", "searchFiles", "{\"glob\":\"*.md\"}", "hit", T0);
            page.evaluate("(id) => window._loomAgent.conversation.switchTo(id)", conv4);
            page.waitForFunction(
                    "(a) => window._loomAgent.state.conversationId === a[0]", List.of(conv4), WF_10S);
            page.waitForTimeout(500);
            assertThat(page.locator("#mainContent .chat-item").count())
                    .as("只有通用工具、无消息的会话:回放为空(工具彻底去掉)").isZero();

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ⑥ R30:askUser 帧真实分派路由 ====================

    @Test
    @DisplayName("⑥ R30 补咬:生产 SSE 分派 if(data.askUser)→askUserCards.render 渲染卡片(Task 13 缝未覆盖)")
    void askuser_frame_dispatch_route() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            BlockingQueue<Route> streams = holdStreams(page);
            newConversation(page);

            page.fill("#textarea", "路由测试问题");
            page.click("#send-btn");
            Route run = awaitRoute(streams, page, 5_000);
            assertThat(run).as("聊天流已发出并被扣住").isNotNull();

            // 真实 AskUserEvent 序列化形状(ChatResponseRecord.askUser 分量,同 Task 13 harness)
            fulfillSse(run,
                    "{\"content\":\"我需要先问你一个问题\"}",
                    "{\"askUser\":{\"questionId\":\"q-disp-1\",\"question\":\"分派路由测试?\",\"header\":\"路由\","
                            + "\"background\":\"走 onFrame 生产分派\",\"options\":[{\"label\":\"选项A\",\"description\":null},"
                            + "{\"label\":\"选项B\",\"description\":\"更快\"}],\"multiSelect\":false,"
                            + "\"allowCustomInput\":true,\"timeoutSeconds\":300}}");
            waitIdle(page); // 流结束 → onComplete cancelAllActive("已结束") 冻结卡片

            Boolean rendered = (Boolean) page.evaluate(
                    "() => { const card=document.getElementById('askuser-q-disp-1');"
                            + " if (!card) return false;"
                            + " const wrap=card.closest('.askuser-wrap');"
                            + " return card.classList.contains('askuser-frozen')"
                            + " && card.querySelector('.askuser-question').textContent.includes('分派路由测试?')"
                            + " && card.querySelectorAll('.askuser-opt-input').length === 3" // 2 选项 + 自定义输入 radio
                            + " && !!wrap && wrap.querySelector('.askuser-summary').style.display !== 'none'"
                            + " && wrap.querySelector('.askuser-summary-text').textContent.includes('已结束'); }");
            assertThat(rendered)
                    .as("askUser 卡片由 app.js 生产分派路由渲染(非测试缝注入),流结束按序冻结成摘要")
                    .isTrue();
            assertThat(((Number) page.evaluate("() => window._loomAgent.askUserCards.pendingCount()")).intValue())
                    .as("冻结后无 pending").isZero();

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ⑦ askUser 回放 = 实时冻结态 ====================

    @Test
    @DisplayName("⑦ askUser 回放与实时冻结态同构:摘要行可见、卡片折叠可展开、多选选中项勾选")
    void askuser_replay_matches_live_frozen_card() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            String conv = newConv();
            seedMemory(conv, "USER", "午餐吃什么", T0, 1);
            seedTool(conv, "tc-multi", "askUser",
                    "{\"question\":\"午餐吃面条还是米饭？\",\"header\":\"午餐选择\",\"background\":\"先确认范围\","
                            + "\"optionsJson\":\"[{\\\"label\\\":\\\"面条\\\"},{\\\"label\\\":\\\"米饭\\\"},{\\\"label\\\":\\\"饺子\\\"}]\","
                            + "\"multiSelect\":true,\"allowCustomInput\":true}",
                    "[用户已回答] 面条; 米饭", T0.plusSeconds(2));
            seedMemory(conv, "ASSISTANT", "好的，面条加米饭", T0.plusSeconds(5), 2);
            replay(page, conv, "好的，面条加米饭");

            @SuppressWarnings("unchecked")
            Map<String, Object> shape = (Map<String, Object>) page.evaluate(
                    "() => { const bubble=document.querySelector('#mainContent .chat-item-left .bubble');"
                            + " const wrap=bubble.querySelector('.askuser-wrap');"
                            + " if (!wrap) return null;"
                            + " const summary=wrap.querySelector('.askuser-summary');"
                            + " const card=wrap.querySelector('.askuser-card');"
                            + " const kids=[...bubble.children];"
                            + " return {"
                            + "   summaryDisplay:getComputedStyle(summary).display,"
                            + "   summaryText:summary.querySelector('.askuser-summary-text').textContent,"
                            + "   summaryOk:summary.classList.contains('askuser-summary-ok'),"
                            + "   arrow:summary.querySelector('.askuser-summary-arrow').textContent,"
                            + "   cardDisplay:getComputedStyle(card).display,"
                            + "   frozen:card.classList.contains('askuser-frozen'),"
                            + "   chip:(card.querySelector('.askuser-header-chip')||{}).textContent||null,"
                            + "   state:(card.querySelector('.askuser-state')||{}).textContent||null,"
                            + "   stateOk:!!card.querySelector('.askuser-state-ok'),"
                            + "   question:card.querySelector('.askuser-question').textContent,"
                            + "   checked:[...card.querySelectorAll('.askuser-opt-input')].map(i=>i.checked),"
                            + "   disabled:[...card.querySelectorAll('.askuser-opt-input')].map(i=>i.disabled),"
                            + "   chosen:[...card.querySelectorAll('.askuser-opt-chosen .askuser-opt-label')].map(l=>l.textContent),"
                            + "   hasChatBtn:!!card.querySelector('.ask-chat-btn'),"
                            + "   hasSubmit:!!card.querySelector('.askuser-submit'),"
                            + "   beforeContent:kids.findIndex(c=>c.classList.contains('askuser-slot'))"
                            + "     < kids.findIndex(c=>c.classList.contains('bot-content'))"
                            + " }; }");
            assertThat(shape).as("回放必须渲染 .askuser-wrap(实时同构)").isNotNull();

            assertThat(shape.get("summaryDisplay")).as("摘要行可见(实时冻结态)").isEqualTo("flex");
            assertThat(shape.get("summaryText"))
                    .as("摘要文本与实时逐字同构:✓ 问题 → 答案(多选用顿号分隔)")
                    .isEqualTo("✓ 午餐吃面条还是米饭？ → 面条、米饭");
            assertThat(shape.get("summaryOk")).isEqualTo(true);
            assertThat(shape.get("arrow")).isEqualTo("▸");
            assertThat(shape.get("cardDisplay")).as("卡片默认折叠").isEqualTo("none");
            assertThat(shape.get("frozen")).isEqualTo(true);
            assertThat(shape.get("chip")).as("卡片头用实时同款 header chip").isEqualTo("午餐选择");
            assertThat(shape.get("state")).isEqualTo("已答 ✓");
            assertThat(shape.get("stateOk")).isEqualTo(true);
            assertThat(shape.get("question")).isEqualTo("午餐吃面条还是米饭？");
            assertThat(shape.get("checked"))
                    .as("多选:面条/米饭 勾选,饺子与「其他」触发器不勾")
                    .isEqualTo(List.of(true, true, false, false));
            assertThat(shape.get("disabled"))
                    .as("历史只读:全部 disabled").isEqualTo(List.of(true, true, true, true));
            assertThat(shape.get("chosen"))
                    .as("多选选中项必须高亮(旧实现拿整串答案比单个 label,永远匹配不上)")
                    .isEqualTo(List.of("面条", "米饭"));
            assertThat(shape.get("hasChatBtn")).as("历史只读:无「聊聊这个」").isEqualTo(false);
            assertThat(shape.get("hasSubmit")).as("历史只读:无提交按钮").isEqualTo(false);
            assertThat(shape.get("beforeContent"))
                    .as("卡片槽在正文之前(与实时 .askuser-slot 位置一致)").isEqualTo(true);

            // 点击摘要行 → 展开完整卡片;再点 → 收起
            page.click("#mainContent .askuser-summary");
            @SuppressWarnings("unchecked")
            Map<String, Object> opened = (Map<String, Object>) page.evaluate(
                    "() => { const wrap=document.querySelector('#mainContent .askuser-wrap');"
                            + " return { cardDisplay:getComputedStyle(wrap.querySelector('.askuser-card')).display,"
                            + "   arrow:wrap.querySelector('.askuser-summary-arrow').textContent }; }");
            assertThat(opened.get("cardDisplay")).as("点击摘要展开卡片").isEqualTo("block");
            assertThat(opened.get("arrow")).isEqualTo("▾");
            page.click("#mainContent .askuser-summary");
            @SuppressWarnings("unchecked")
            Map<String, Object> closed = (Map<String, Object>) page.evaluate(
                    "() => { const wrap=document.querySelector('#mainContent .askuser-wrap');"
                            + " return { cardDisplay:getComputedStyle(wrap.querySelector('.askuser-card')).display,"
                            + "   arrow:wrap.querySelector('.askuser-summary-arrow').textContent }; }");
            assertThat(closed.get("cardDisplay")).as("再点收起").isEqualTo("none");
            assertThat(closed.get("arrow")).isEqualTo("▸");

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ⑧ 并行子任务回放 = 实时 chip ====================

    @Test
    @DisplayName("⑧ 并行 startSubTasks 回放 = 实时 chip:每个子任务一个 chip(状态/耗时/结果),可展开详情")
    void subtask_chips_after_replay_match_live() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            String conv = newConv();
            seedMemory(conv, "USER", "并行评审", T0, 1);
            // 工具窗口 = [T0, T0+470s](createdAt - durationMs → createdAt),三条子任务记录都在窗口内
            seedTool(conv, "tc-batch", "startSubTasks",
                    "{\"dimensions\":[\"维度一：技术\",\"维度二：成本\",\"维度三：风险\"],\"systemContext\":\"共享上下文\"}",
                    "[共享上下文提示] 共享上下文\n\n=== 维度 1 / 3 ===\n...", T0.plusSeconds(470), 470_000L);
            // subtask_id 是主键,跨次运行会撞库(测试库 ./target/test-ds 不清)→ 随机 8 位前缀
            String pa = java.util.UUID.randomUUID().toString().substring(0, 8);
            String pb = java.util.UUID.randomUUID().toString().substring(0, 8);
            String pc = java.util.UUID.randomUUID().toString().substring(0, 8);
            seedSubtask(conv, pa + "-1111-2222-3333-444444444444", "维度一：技术",
                    "COMPLETED", 0L, 72_000L, null, "技术结论");
            seedSubtask(conv, pb + "-1111-2222-3333-444444444444", "维度二：成本",
                    "FAILED", 1_000L, 300_000L, "成本超预算", null);
            seedSubtask(conv, pc + "-1111-2222-3333-444444444444", "维度三：风险",
                    "COMPLETED", 2_000L, 106_000L, null, "风险可控");
            seedMemory(conv, "ASSISTANT", "汇总报告", T0.plusSeconds(480), 2);
            replay(page, conv, "汇总报告");

            @SuppressWarnings("unchecked")
            Map<String, Object> r = (Map<String, Object>) page.evaluate(
                    "() => { const bubble=document.querySelector('#mainContent .chat-item-left .bubble');"
                            + " const kids=[...bubble.children];"
                            + " const chips=[...bubble.querySelectorAll('.subtask-chip-wrapper')].map(w=>{"
                            + "   const chip=w.querySelector('.subtask-chip');"
                            + "   const detail=w.querySelector('.subtask-detail');"
                            + "   return { cls:chip.className,"
                            + "     spinner:chip.querySelector('.subtask-chip-spinner').textContent,"
                            + "     id:chip.querySelector('.subtask-chip-id').textContent,"
                            + "     elapsed:chip.querySelector('.subtask-chip-elapsed').textContent,"
                            + "     prompt:chip.querySelector('.subtask-chip-prompt').textContent,"
                            + "     expand:chip.querySelector('.subtask-chip-expand').textContent,"
                            + "     expanded:w.classList.contains('expanded'),"
                            + "     detailDisplay:getComputedStyle(detail).display,"
                            + "     detailId:detail.querySelector('code').textContent,"
                            + "     detailPrompt:detail.querySelector('.subtask-detail-prompt').textContent,"
                            + "     status:detail.querySelector('.subtask-detail-state').textContent,"
                            + "     statusCls:detail.querySelector('.subtask-detail-state').className,"
                            + "     errorRowDisplay:getComputedStyle(detail.querySelector('.subtask-detail-error-row')).display,"
                            + "     error:detail.querySelector('.subtask-detail-error').textContent }; });"
                            + " return { count:chips.length, chips:chips,"
                            + "   liveAttr:bubble.querySelectorAll('.subtask-chip[data-sub-task-id]').length,"
                            + "   legacyAttr:bubble.querySelectorAll('.subtask-chip[data-subtask-id]').length,"
                            + "   rows:bubble.querySelectorAll('.tool-call-row').length,"
                            + "   afterActions:kids.findIndex(c=>c.classList.contains('subtask-chip-wrapper'))"
                            + "     > kids.findIndex(c=>c.classList.contains('bubble-actions')) }; }");

            assertThat(r.get("count")).as("三个子任务 → 三个 chip(旧实现只认单数工具名,复数落成一行)").isEqualTo(3);
            assertThat(r.get("liveAttr"))
                    .as("chip 必须带实时同款属性 data-sub-task-id(实时 chip.dataset.subTaskId),否则按属性找 chip 的代码/测试会漏掉回放")
                    .isEqualTo(3);
            assertThat(r.get("legacyAttr")).as("回放不得再产出 data-subtask-id 形态").isEqualTo(0);
            assertThat(r.get("rows")).as("不再退化成通用工具行").isEqualTo(0);
            assertThat(r.get("afterActions")).as("chip 在气泡末尾(与实时 append 位置一致)").isEqualTo(true);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> chips = (List<Map<String, Object>>) r.get("chips");
            Map<String, Object> c0 = chips.get(0);
            assertThat((String) c0.get("cls")).as("完成态 + 实时结束后 30s 的淡出类")
                    .contains("subtask-chip-completed").contains("subtask-chip-fading")
                    .doesNotContain("subtask-chip-running");
            assertThat(c0.get("spinner")).isEqualTo("✓");
            assertThat(c0.get("id")).isEqualTo(pa);
            assertThat(c0.get("elapsed")).isEqualTo("1m 12s");
            assertThat(c0.get("prompt")).isEqualTo("维度一：技术");
            assertThat(c0.get("expand")).isEqualTo("详情");
            assertThat(c0.get("expanded")).isEqualTo(false);
            assertThat(c0.get("detailDisplay")).isEqualTo("none");
            assertThat(c0.get("detailId")).isEqualTo(pa + "-1111-2222-3333-444444444444");
            assertThat(c0.get("detailPrompt")).isEqualTo("维度一：技术");
            assertThat(c0.get("status")).isEqualTo("已完成");
            assertThat((String) c0.get("statusCls")).contains("completed");
            assertThat(c0.get("errorRowDisplay")).isEqualTo("none");

            Map<String, Object> c1 = chips.get(1);
            assertThat((String) c1.get("cls")).contains("subtask-chip-failed");
            assertThat(c1.get("spinner")).isEqualTo("✗");
            assertThat(c1.get("id")).isEqualTo(pb);
            assertThat(c1.get("elapsed")).isEqualTo("4m 59s");
            assertThat(c1.get("expanded")).as("失败自动展开详情(实时 renderEnd 同行为)").isEqualTo(true);
            assertThat(c1.get("detailDisplay")).isEqualTo("block");
            assertThat(c1.get("status")).isEqualTo("失败");
            assertThat((String) c1.get("statusCls")).contains("failed");
            assertThat(c1.get("errorRowDisplay")).isEqualTo("block");
            assertThat(c1.get("error")).isEqualTo("成本超预算");

            Map<String, Object> c2 = chips.get(2);
            assertThat((String) c2.get("cls")).contains("subtask-chip-completed");
            assertThat(c2.get("id")).isEqualTo(pc);
            assertThat(c2.get("elapsed")).isEqualTo("1m 44s");

            // 点击 chip → 展开详情(失败 chip 已自动展开,点第一个完成态的)
            page.locator("#mainContent .subtask-chip-wrapper").first().locator(".subtask-chip").click();
            @SuppressWarnings("unchecked")
            Map<String, Object> toggled = (Map<String, Object>) page.evaluate(
                    "() => { const w=document.querySelector('#mainContent .subtask-chip-wrapper');"
                            + " return { expanded:w.classList.contains('expanded'),"
                            + "   detailDisplay:getComputedStyle(w.querySelector('.subtask-detail')).display,"
                            + "   expand:w.querySelector('.subtask-chip-expand').textContent }; }");
            assertThat(toggled.get("expanded")).isEqualTo(true);
            assertThat(toggled.get("detailDisplay")).isEqualTo("block");
            assertThat(toggled.get("expand")).isEqualTo("▾");

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ⑨ 主界面回放兜底：通用工具 / 无记录子任务一律不渲染 ====================

    @Test
    @DisplayName("⑨ 主界面兜底：通用工具条目与无子任务记录的 startSubTask(s) 条目一律不渲染(实时同样无卡片)")
    void generic_and_recordless_subtask_entries_render_nothing() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);
            newConversation(page);
            String conv = (String) page.evaluate("() => window._loomAgent.state.conversationId");
            assertThat(conv).isNotBlank();

            // 历史 GET mock（条目形状 = ToolCallHistory.inject + SubTaskHistory.attach 的产出）。
            //  · mavenBuild：服务端已过滤，前端再兜一层（防旧服务端 / 自定义 IChat 注入通用工具）。
            //  · startSubTasks / startSubTask 且 subTasks 为空：工具在参数校验阶段就返回
            //    （DefaultSubTaskTool 不建子任务记录、不发 SSE 事件）→ 实时没有任何 chip，
            //    回放也不得凭 result 文本造出 chip 或通用折叠行。
            String history = "[\n"
                    + " {\"messageType\":\"USER\",\"text\":\"跑一下构建\"},\n"
                    + " {\"messageType\":\"TOOL_CALL\",\"toolName\":\"mavenBuild\",\"toolCallId\":\"tc-generic\","
                    + "  \"isError\":false,\"durationMs\":1500,\"truncated\":false,"
                    + "  \"arguments\":{\"goals\":\"package\"},\"result\":\"BUILD SUCCESS\"},\n"
                    + " {\"messageType\":\"TOOL_CALL\",\"toolName\":\"startSubTasks\",\"toolCallId\":\"tc-batch-empty\","
                    + "  \"isError\":false,\"durationMs\":3,\"truncated\":false,"
                    + "  \"arguments\":{\"dimensions\":[]},\"subTasks\":[],"
                    + "  \"result\":\"[子任务失败] dimensions 不能为空\"},\n"
                    + " {\"messageType\":\"TOOL_CALL\",\"toolName\":\"startSubTask\",\"toolCallId\":\"tc-single-empty\","
                    + "  \"isError\":false,\"durationMs\":2,\"truncated\":false,"
                    + "  \"arguments\":{\"prompt\":\"\"},\"subTasks\":[],"
                    + "  \"result\":\"[子任务失败] prompt 不能为空\"},\n"
                    + " {\"messageType\":\"ASSISTANT\",\"text\":\"构建已完成\"}\n"
                    + "]";
            page.route(baseUrl + "/spring/ai/loom/conversation/" + conv, route ->
                    route.fulfill(new Route.FulfillOptions()
                            .setStatus(200).setContentType("application/json; charset=UTF-8")
                            .setBody(history)));

            page.evaluate("(id) => window._loomAgent.conversation.switchTo(id)", conv);
            page.waitForFunction(
                    "() => document.getElementById('mainContent').innerText.includes('构建已完成')",
                    null, WF_10S);

            @SuppressWarnings("unchecked")
            Map<String, Object> r = (Map<String, Object>) page.evaluate(
                    "() => { const m=document.getElementById('mainContent');"
                            + " const bubble=m.querySelector('.chat-item-left .bubble');"
                            + " return { rows:m.querySelectorAll('.tool-call-row').length,"
                            + "   inline:m.querySelectorAll('.tool-call-inline').length,"
                            + "   chips:m.querySelectorAll('.subtask-chip').length,"
                            + "   wrappers:m.querySelectorAll('.subtask-chip-wrapper').length,"
                            + "   askuser:m.querySelectorAll('.askuser-wrap').length,"
                            + "   bubbleText:(bubble?bubble.innerText:'').replace(/\\s+/g,' ').trim() }; }");
            assertThat(r.get("rows")).as("通用工具折叠行在主界面恒 0").isEqualTo(0);
            assertThat(r.get("inline")).as("不包 .tool-call-inline").isEqualTo(0);
            assertThat(r.get("chips")).as("无子任务记录 → 不造 chip").isEqualTo(0);
            assertThat(r.get("wrappers")).isEqualTo(0);
            assertThat(r.get("askuser")).isEqualTo(0);
            assertThat((String) r.get("bubbleText"))
                    .as("AI 气泡只剩正文")
                    .contains("构建已完成")
                    .doesNotContain("mavenBuild").doesNotContain("startSubTask")
                    .doesNotContain("BUILD SUCCESS").doesNotContain("dimensions");

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }

    // ==================== ⑩ 中间轮文本回放 = 实时 ====================

    @Test
    @DisplayName("⑩ 中间轮文本回放 = 实时:带工具调用的轮文本按序拼进同一段正文,逐字相等")
    void round_texts_replay_matches_live() {
        try (BrowserContext ctx = adminContext()) {
            Page page = openChatReady(ctx);

            // 实时:三轮 content 帧(两个工具轮各一句说明 + 末轮)→ 同一段正文
            newConversation(page);
            BlockingQueue<Route> q = holdStreams(page);
            page.fill("#textarea", "跑两个工具");
            page.click("#send-btn");
            Route run = awaitRoute(q, page, 10_000);
            fulfillSse(run,
                    "{\"content\":\"我先调用 A。\"}",
                    "{\"content\":\"再调用 B。\"}",
                    "{\"content\":\"完成。\"}");
            waitIdle(page);
            String live = (String) page.evaluate(
                    "() => document.querySelector('#mainContent .chat-item-left .bubble .bot-content').innerText");

            // 回放:chat memory 只有末轮文本 + loom_chat_round 两条中间轮(同一 ASSISTANT 行时间戳)
            String conv = newConv();
            Instant t = T0.plusSeconds(5);
            seedMemory(conv, "USER", "跑两个工具", T0, 1);
            seedMemory(conv, "ASSISTANT", "完成。", t, 2);
            chatRoundRepository.saveAll(conv, t, List.of("我先调用 A。", "再调用 B。"));
            replay(page, conv, "完成。");
            String replayed = (String) page.evaluate(
                    "() => document.querySelector('#mainContent .chat-item-left .bubble .bot-content').innerText");

            assertThat(live).isEqualTo("我先调用 A。再调用 B。完成。");
            assertThat(replayed)
                    .as("回放正文与实时逐字相等(中间轮文本不再丢)")
                    .isEqualTo(live);

            assertThat(consoleErrorsOf(page)).as("全程无 JS console error").isEmpty();
        }
    }
}
