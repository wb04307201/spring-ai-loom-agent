package cn.wubo.spring.ai.loom.agent.browser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitForSelectorState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P2 console.html 深路径浏览器 IT:UI 创建用户 → UI 分配角色 → API 验证持久化 → 清理;
 * ADMIN 行 strict-RBAC 提示;admin/user.html、mcps.html、conversation.html 三页冒烟。
 *
 * <p><b>执行时校准点 1 —— 用户行"分配角色"入口(console.js renderTable L100-150 源码核实):</b>
 * 每行渲染 {@code <tr data-username data-type>},操作列含
 * {@code <button class="secondary-btn assign-role-btn" data-username>分配角色</button>}
 * (click → openAssignRole)。brief 草稿的 {@code getByText("角色")} 会命中表头
 * 「已分配角色」th 与角色徽章列,已替换为
 * {@code #user-table-container .assign-role-btn[data-username='...']} 精确选择器。
 * 弹窗 {@code #assign-role-modal},列表 {@code #assign-role-list}(条目为
 * {@code input.assign-role-cb},value 即角色 code),保存 {@code #assign-role-save},
 * 取消 {@code #assign-role-cancel} —— 与 brief 猜测一致。
 *
 * <p><b>执行时校准点 2 —— ADMIN 行 strict-RBAC 提示(console.js openAssignRole L401-412 源码核实):</b>
 * 2026-09-08 起 ADMIN early-return 已删,{@code type==='ADMIN'} 时 {@code #assign-role-hint}
 * 追加实际文案「管理员同样受角色授权约束（strict RBAC），未分配角色时仅平台默认能力（universal 工具）可用。」
 * 断言用该实际文案关键子串("管理员同样受角色授权约束" + "strict RBAC"),不硬猜"ADMIN"。
 *
 * <p><b>执行时校准点 3 —— 创建用户表单(console.html L84-135 源码核实):</b>
 * {@code #create-user-btn} → {@code #create-user-modal}(display:flex),字段
 * {@code #new-username / #new-nickname / #new-password / #new-type}(select,option USER/ADMIN)
 * / 提交 {@code #create-submit-btn};submitCreate 校验密码 ≥6 位。成功后 closeCreate +
 * loadUsers 重渲染 → 用 {@code tr[data-username='...']} 出现替代固定 sleep。
 *
 * <p><b>执行时校准点 4 —— 三页冒烟参数(user.js / conversation.js 顶部守卫源码核实):</b>
 * user.html 缺 {@code ?username=}、conversation.html 缺 {@code ?id=} 时 JS 直接
 * {@code location.replace("console.html")}(Task 6 已实证)——冒烟必须带参数:
 * user.html?username=wb04307201;conversation.html?id=console-probe(假 id,
 * /flow 端点只读兜底不抛);mcps.html 无参数要求(mcps.js 无 URLSearchParams 守卫)。
 *
 * <p>API 事实(LoomAgentConfiguration L2127/L2138/L2255 源码核实):
 * POST /admin/users → 200 body true;DELETE /admin/users/{username} → 200;
 * GET /admin/users/{username}/roles → JSON 数组(如 ["base"]);种子角色 base 由 V1.0 落地。
 */
@DisplayName("P2 console.html 用户创建/角色分配(含 ADMIN strict-RBAC 提示)+ user/mcps/conversation 冒烟")
class ConsoleAdminBrowserIT extends BrowserTestBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 被测用户名;@AfterEach 兜底删除(断言失败也要清场)。 */
    private String createdUser;

    @AfterEach
    void cleanupUser() {
        String user = createdUser;
        createdUser = null;
        if (user == null) return;
        try (BrowserContext admin = adminContext()) {
            apiSend(admin, "DELETE", UI + "admin/users/" + user, null);
        } catch (Exception ignored) {
            // 清场尽力而为:用户可能已被测试主体删除
        }
    }

    @Test
    void createUserAndAssignRoleViaUi() throws Exception {
        String user = "conu" + System.currentTimeMillis() % 100000;
        createdUser = user;
        try (BrowserContext ctx = adminContext()) {
            Page page = newPage(ctx);
            page.navigate(baseUrl + UI + "admin/console.html");
            page.waitForSelector("#create-user-btn");
            // 用户列表首次渲染完成(loadUsers 异步;种子至少有 admin 行)
            page.waitForSelector("#user-table-container tr[data-username]",
                    new Page.WaitForSelectorOptions().setTimeout(15000));

            // ===== 1. UI 创建用户(校准点 3:精确 id,密码 ≥6 位) =====
            page.click("#create-user-btn");
            page.waitForSelector("#create-user-modal");
            page.fill("#new-username", user);
            page.fill("#new-nickname", "Console E2E");
            page.fill("#new-password", "conpass1");
            page.selectOption("#new-type", "USER");
            page.click("#create-submit-btn");
            // submitCreate 成功 → closeCreate + loadUsers 重渲染 → 新行出现(比固定 sleep 精确)
            page.waitForSelector("#user-table-container tr[data-username='" + user + "']",
                    new Page.WaitForSelectorOptions().setTimeout(15000));
            // 创建失败会在弹窗内显示 #create-error(此时弹窗不关);弹窗已关即 POST ok
            assertThat(page.locator("#create-user-modal").isVisible()).isFalse();

            // ===== 2. UI 分配角色(校准点 1:.assign-role-btn,精确 value=base) =====
            page.click("#user-table-container .assign-role-btn[data-username='" + user + "']");
            page.waitForSelector("#assign-role-modal");
            // 非 ADMIN 行:hint 为基础并集说明,不含 strict-RBAC 追加句
            assertThat(page.locator("#assign-role-hint").innerText())
                    .contains("勾选要分配给该用户的角色")
                    .doesNotContain("strict RBAC");
            // 角色列表加载完成(种子至少有 base 角色 checkbox)
            page.waitForSelector("#assign-role-list .assign-role-cb[value='base']",
                    new Page.WaitForSelectorOptions().setTimeout(15000));
            page.check("#assign-role-list .assign-role-cb[value='base']");
            page.click("#assign-role-save");
            // 保存成功 → showToast + closeAssignRole(display:none);失败则弹窗内 #assign-role-error
            page.waitForSelector("#assign-role-modal",
                    new Page.WaitForSelectorOptions()
                            .setState(WaitForSelectorState.HIDDEN).setTimeout(15000));
            assertThat(page.locator("#assign-role-error").isVisible()).isFalse();

            // ===== 3. API 验证持久化:GET roles 精确含 base =====
            JsonNode roles = MAPPER.readTree(apiGet(ctx, UI + "admin/users/" + user + "/roles"));
            assertThat(roles.isArray()).isTrue();
            assertThat(roles).hasSize(1);
            assertThat(roles.get(0).asText()).isEqualTo("base");

            // ===== 4. API 删除清场 + GET users 验证消失 =====
            assertThat(apiSend(ctx, "DELETE", UI + "admin/users/" + user, null).status())
                    .isEqualTo(200);
            createdUser = null; // 已删,@AfterEach 无需重复
            assertThat(apiGet(ctx, UI + "admin/users")).doesNotContain("\"" + user + "\"");

            // 全程无 console 错误
            assertThat(consoleErrorsOf(page)).isEmpty();
        }
    }

    @Test
    void adminUserCanOpenAssignModalForAdminRow() {
        // 2026-09-08 起 ADMIN early-return 已删:分配角色弹窗对 ADMIN 用户同样打开,
        // #assign-role-hint 追加 strict-RBAC 提示句(校准点 2,实际文案关键子串断言)
        try (BrowserContext ctx = adminContext()) {
            Page page = newPage(ctx);
            page.navigate(baseUrl + UI + "admin/console.html");
            page.waitForSelector("#user-table-container tr[data-username='" + ADMIN_USER + "']",
                    new Page.WaitForSelectorOptions().setTimeout(15000));

            page.click("#user-table-container .assign-role-btn[data-username='" + ADMIN_USER + "']");
            page.waitForSelector("#assign-role-modal");
            // 标题带目标用户名
            assertThat(page.locator("#assign-role-title").innerText())
                    .isEqualTo("分配角色：" + ADMIN_USER);
            // strict-RBAC 提示句(console.js L411 实际文案)
            assertThat(page.locator("#assign-role-hint").innerText())
                    .contains("管理员同样受角色授权约束")
                    .contains("strict RBAC");
            // 弹窗同样加载出角色 checkbox 列表(与普通用户完全相同的分配流程)
            page.waitForSelector("#assign-role-list .assign-role-cb",
                    new Page.WaitForSelectorOptions().setTimeout(15000));

            page.click("#assign-role-cancel");
            page.waitForSelector("#assign-role-modal",
                    new Page.WaitForSelectorOptions()
                            .setState(WaitForSelectorState.HIDDEN).setTimeout(15000));
            assertThat(consoleErrorsOf(page)).isEmpty();
        }
    }

    @Test
    void userMcpsConversationPagesSmoke() {
        // 校准点 4:user.html / conversation.html 必须带参数,否则 JS 重定向 console.html
        try (BrowserContext ctx = adminContext()) {
            // user.html?username=admin —— 用户详情页正常渲染(标题带用户名)
            Page userPage = newPage(ctx);
            userPage.navigate(baseUrl + UI + "admin/user.html?username=" + ADMIN_USER);
            userPage.waitForLoadState(LoadState.NETWORKIDLE);
            assertThat(userPage.url()).contains("admin/user.html"); // 未被守卫重定向
            assertThat(userPage.locator("#user-title").innerText())
                    .contains("用户详情").contains(ADMIN_USER);
            assertThat(consoleErrorsOf(userPage)).as("user.html 无 console error").isEmpty();
            userPage.close();

            // mcps.html —— 无参数要求;表格容器渲染完成(种子 12 个 mcp_server 或空态兜底)
            Page mcpsPage = newPage(ctx);
            mcpsPage.navigate(baseUrl + UI + "admin/mcps.html");
            mcpsPage.waitForLoadState(LoadState.NETWORKIDLE);
            mcpsPage.waitForSelector("#mcp-table-container table, #mcp-table-container .empty-state",
                    new Page.WaitForSelectorOptions().setTimeout(15000));
            assertThat(consoleErrorsOf(mcpsPage)).as("mcps.html 无 console error").isEmpty();
            mcpsPage.close();

            // conversation.html?id=console-probe —— 假 id 只读兜底(/flow 端点 200 空数据),
            // 不重定向、容器存在、无 console error
            Page convPage = newPage(ctx);
            convPage.navigate(baseUrl + UI + "admin/conversation.html?id=console-probe");
            convPage.waitForLoadState(LoadState.NETWORKIDLE);
            assertThat(convPage.url()).contains("admin/conversation.html"); // 未被守卫重定向
            convPage.waitForSelector("#flow-container",
                    new Page.WaitForSelectorOptions().setTimeout(15000));
            assertThat(consoleErrorsOf(convPage)).as("conversation.html 无 console error").isEmpty();
            convPage.close();
        }
    }

    /**
     * Task 16 / R32-G1(矩阵 D2):admin 流水页「用户插话」徽章。
     *
     * <p>数据面(ConversationFlowService B2 豁免分支给 steering USER 行附
     * {@code data.steering=true})已由 ConversationFlowSteeringTimelineTest 锁死;
     * 本用例锁渲染面 —— /flow 响应经 route mock 注入两行 USER(一行 steering),
     * 断言只有豁免行渲染 .flow-steering-badge(文案「用户插话」),turn-initial 行
     * 无徽章,且页面零 console error。route mock 形态 = AskUserDismissBrowserIT
     * 历史回放用例先例。
     */
    @Test
    @DisplayName("流水 USER 行 data.steering=true → 渲染「用户插话」徽章;turn-initial 行无徽章")
    void steeringUserRowRendersBadgeInFlow() {
        String flowJson = """
                {
                  "meta": {"conversationId": "steer-probe", "title": "插话徽章冒烟",
                           "createdAt": "2026-11-22T10:00:00Z", "updatedAt": "2026-11-22T10:05:00Z",
                           "username": null},
                  "stats": {"callCount": 2, "totalTokens": 100, "toolCallCount": 0,
                            "subtaskCount": 0, "scheduleCount": 0, "errorCount": 0},
                  "events": [
                    {"type": "USER", "ts": "2026-11-22T10:00:00Z", "data": {"content": "初始问题"}},
                    {"type": "ASSISTANT", "ts": "2026-11-22T10:01:00Z",
                     "data": {"content": "第一轮回复"}},
                    {"type": "USER", "ts": "2026-11-22T10:02:00Z",
                     "data": {"content": "补充：请改用中文", "steering": true}},
                    {"type": "ASSISTANT", "ts": "2026-11-22T10:05:00Z",
                     "data": {"content": "第二轮回复"}}
                  ],
                  "page": 0, "size": 500, "total": 4, "hasMore": false
                }
                """;
        try (BrowserContext ctx = adminContext()) {
            Page page = newPage(ctx);
            page.route("**/admin/conversations/steer-probe/flow*",
                    route -> route.fulfill(new Route.FulfillOptions()
                            .setStatus(200)
                            .setContentType("application/json; charset=UTF-8")
                            .setBody(flowJson)));
            // 不带 username 参数 → loadNav 跳过,只需 mock /flow 一个端点
            page.navigate(baseUrl + UI + "admin/conversation.html?id=steer-probe");
            page.waitForSelector(".flow-event-USER",
                    new Page.WaitForSelectorOptions().setTimeout(15000));

            // 徽章恰 1 个(两条 USER 里只有 steering 豁免行),文案固定,静态文本无转义面
            assertThat(page.locator(".flow-steering-badge").count()).isEqualTo(1);
            assertThat(page.locator(".flow-steering-badge").first().innerText())
                    .isEqualTo("用户插话");
            // 徽章挂在插话行(含"补充"文本)的 USER 事件内,而非 turn-initial 行
            assertThat(page.evaluate(
                    "() => { const b=document.querySelector('.flow-steering-badge');"
                            + " const ev=b.closest('.flow-event-USER');"
                            + " return ev.textContent.includes('补充：请改用中文'); }"))
                    .isEqualTo(true);
            assertThat(page.evaluate(
                    "() => [...document.querySelectorAll('.flow-event-USER')]"
                            + "   .filter(ev=>!ev.querySelector('.flow-steering-badge'))"
                            + "   .every(ev=>ev.textContent.includes('初始问题'));"))
                    .as("turn-initial USER 行不得带徽章").isEqualTo(true);
            assertThat(consoleErrorsOf(page)).as("流水页徽章渲染零 console error").isEmpty();
            page.close();
        }
    }

    /**
     * 流水页工具调用渲染（2026-12-05 回放与实时同构改造的 admin 侧锁）。
     *
     * <p>流水接口把工具结果放在<b>同 id 的 TOOL_RESULT 事件</b>里，TOOL_CALL 事件本身只有
     * id / name / args。旧实现直接拿 TOOL_CALL 的 {@code d.result}(恒空)喂渲染器 ⇒
     * askUser 卡片恒显「未作答」、通用行耗时与结果恒空。本用例锁合并后的渲染：
     * askUser 已答 + 选中高亮、通用行带耗时、并行子任务按 prompt 配对成 chip。
     */
    @Test
    @DisplayName("流水 TOOL_CALL 合并同 id 的 TOOL_RESULT:askUser 已答高亮、通用行带耗时、并行子任务成 chip")
    void flowToolCallMergesToolResultForRichRender() {
        String flowJson = """
                {
                  "meta": {"conversationId": "tool-probe", "title": "工具渲染冒烟",
                           "createdAt": "2026-12-05T07:00:00Z", "updatedAt": "2026-12-05T07:03:00Z",
                           "username": null},
                  "stats": {"callCount": 2, "totalTokens": 100, "toolCallCount": 3,
                            "subtaskCount": 2, "scheduleCount": 0, "errorCount": 0},
                  "events": [
                    {"type": "USER", "ts": "2026-12-05T07:00:00Z", "data": {"content": "问题"}},
                    {"type": "TOOL_CALL", "ts": "2026-12-05T07:00:02Z",
                     "data": {"id": "tc-ask", "name": "askUser",
                              "args": "{\\"question\\":\\"先做哪个?\\",\\"header\\":\\"顺序\\",\\"optionsJson\\":\\"[{\\\\\\"label\\\\\\":\\\\\\"先做A\\\\\\"},{\\\\\\"label\\\\\\":\\\\\\"先做B\\\\\\"}]\\",\\"multiSelect\\":false}"}},
                    {"type": "TOOL_RESULT", "ts": "2026-12-05T07:00:02Z",
                     "data": {"id": "tc-ask", "name": "askUser", "result": "[用户已回答] 先做A",
                              "isError": false, "durationMs": 45000}},
                    {"type": "TOOL_CALL", "ts": "2026-12-05T07:01:00Z",
                     "data": {"id": "tc-build", "name": "mavenBuild", "args": "{\\"goals\\":\\"package\\"}"}},
                    {"type": "TOOL_RESULT", "ts": "2026-12-05T07:01:00Z",
                     "data": {"id": "tc-build", "name": "mavenBuild", "result": "BUILD SUCCESS",
                              "isError": false, "durationMs": 3200}},
                    {"type": "TOOL_CALL", "ts": "2026-12-05T07:02:00Z",
                     "data": {"id": "tc-batch", "name": "startSubTasks",
                              "args": "{\\"dimensions\\":[\\"维度一\\",\\"维度二\\"]}"}},
                    {"type": "TOOL_RESULT", "ts": "2026-12-05T07:02:00Z",
                     "data": {"id": "tc-batch", "name": "startSubTasks", "result": "汇总",
                              "isError": false, "durationMs": 120000}},
                    {"type": "SUBTASK", "ts": "2026-12-05T07:02:01Z",
                     "data": {"id": "sub-11111111-aaaa", "prompt": "维度一", "status": "COMPLETED",
                              "startedAt": "2026-12-05T07:02:01Z", "finishedAt": "2026-12-05T07:03:01Z",
                              "durationMs": 60000, "error": null, "result": "ok1"}},
                    {"type": "SUBTASK", "ts": "2026-12-05T07:02:02Z",
                     "data": {"id": "sub-22222222-bbbb", "prompt": "维度二", "status": "FAILED",
                              "startedAt": "2026-12-05T07:02:02Z", "finishedAt": "2026-12-05T07:03:32Z",
                              "durationMs": 90000, "error": "boom", "result": null}},
                    {"type": "ASSISTANT", "ts": "2026-12-05T07:03:00Z", "data": {"content": "完成"}}
                  ],
                  "page": 0, "size": 500, "total": 10, "hasMore": false
                }
                """;
        try (BrowserContext ctx = adminContext()) {
            Page page = newPage(ctx);
            page.route("**/admin/conversations/tool-probe/flow*",
                    route -> route.fulfill(new Route.FulfillOptions()
                            .setStatus(200)
                            .setContentType("application/json; charset=UTF-8")
                            .setBody(flowJson)));
            page.navigate(baseUrl + UI + "admin/conversation.html?id=tool-probe");
            page.waitForSelector(".flow-event-TOOL_CALL",
                    new Page.WaitForSelectorOptions().setTimeout(15000));

            // askUser:合并 TOOL_RESULT 后才知道"已答",选中项高亮,摘要行给出答案
            assertThat(page.locator(".askuser-card .askuser-state-ok").count())
                    .as("askUser 卡片显示已答(旧实现拿不到 result 恒显未作答)").isEqualTo(1);
            assertThat(page.locator(".askuser-card .askuser-opt-chosen .askuser-opt-label").first().textContent())
                    .isEqualTo("先做A");
            assertThat(page.locator(".askuser-summary-text").first().textContent())
                    .isEqualTo("✓ 先做哪个? → 先做A");

            // 通用工具行:耗时来自 TOOL_RESULT
            assertThat(page.locator(".tool-call-row[data-tool-call-id='tc-build'] .tool-call-duration").textContent())
                    .as("通用行耗时来自同 id 的 TOOL_RESULT").isEqualTo("3.2s");
            // 通用工具行只展示参数:结果仍在 TOOL_RESULT 事件行的「返回值」里,不在两处重复
            // (合并后的 result 只供 askUser 判状态、供 chip 用);否则取消勾选「工具结果」也藏不住结果。
            assertThat(page.locator(".tool-call-row[data-tool-call-id='tc-build'] .tool-call-args").count())
                    .as("通用行仍展示参数").isEqualTo(1);
            assertThat(page.locator(".tool-call-row[data-tool-call-id='tc-build'] .tool-call-result").count())
                    .as("通用行不再重复渲染结果段").isZero();
            assertThat(page.locator(".flow-event-TOOL_RESULT details.flow-result").count())
                    .as("结果仍在 TOOL_RESULT 事件行(三条工具各一个返回值折叠区)").isEqualTo(3);

            // 并行子任务:按 prompt 与 SUBTASK 事件配对,渲染成 chip(不再退化成通用行)
            assertThat(page.locator(".subtask-chip-wrapper").count()).isEqualTo(2);
            assertThat(page.locator(".tool-call-row[data-tool-call-id='tc-batch']").count()).isZero();
            assertThat(page.locator(".subtask-chip-wrapper .subtask-chip-failed .subtask-chip-id").first().textContent())
                    .isEqualTo("sub-2222");

            assertThat(consoleErrorsOf(page)).as("流水页工具渲染零 console error").isEmpty();
            page.close();
        }
    }
}
