/**
 * 工具调用条目的共享渲染器 —— 主聊天界面（app.js）与 admin 流水页（conversation.js）共用。
 *
 * <p><b>为什么需要它</b>：历史回看时，工具调用以独立条目（messageType=TOOL_CALL）
 * 出现在会话响应里。两个页面都要把它渲染成富 UI（askUser → 卡片、子任务 → chip、
 * 其余 → 折叠行），但**行为不同**：
 * <ul>
 *   <li>实时渲染：askUser 卡片可交互（选项可点、可提交）</li>
 *   <li>历史渲染：只读快照（显示"已答 ✓"与用户答案，不可再提交）</li>
 * </ul>
 * 故本渲染器只产出**只读形态**，复用既有的 .askuser-card / .subtask-chip 样式类
 * 保证视觉一致，但不绑定任何交互事件。
 *
 * <p><b>与实时同构（2026-12-05）</b>：主聊天界面的回放目标是"刷新前后看到同一套界面"。
 * 因此 askUser 渲染成实时冻结态的同一结构（摘要行可见 + 完整卡片折叠，点击摘要展开），
 * 子任务 chip 逐字复用实时 subTaskChips 的终态 DOM。通用工具行只在 admin 流水页出现
 * —— 主聊天界面的历史接口不再注入通用工具调用（实时也不显示）。
 *
 * <p>普通 script（同 canvas-board.js / market-admin.js 惯例），挂到 window.ToolCallRenderer。
 */
(function () {
  "use strict";

  /** HTML 转义 —— 工具参数/结果来自 LLM 与用户输入，必须转义防 XSS。 */
  function esc(s) {
    if (s === null || s === undefined) return "";
    return String(s)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  /** 把毫秒渲染成人读形式（通用工具行用）。 */
  function fmtDuration(ms) {
    if (ms === null || ms === undefined || ms < 0) return "";
    if (ms < 1000) return ms + "ms";
    if (ms < 60_000) return (ms / 1000).toFixed(1) + "s";
    return Math.floor(ms / 60_000) + "m" + Math.round((ms % 60_000) / 1000) + "s";
  }

  /** 子任务 chip 的耗时格式 —— 与实时 app.js subTaskChips.fmtElapsed 逐字一致。 */
  function fmtElapsed(ms) {
    const s = Math.floor(Math.max(0, Number(ms) || 0) / 1000);
    if (s < 60) return s + "s";
    return Math.floor(s / 60) + "m " + (s % 60) + "s";
  }

  /**
   * 剥离字符串外层引号。
   *
   * <p>{@code loom_tool_call_log.result_text} 存的是工具返回值的**字面量**，
   * 可能带外层引号（如 {@code "[用户已回答] 喝茶"}）。不剥离会让
   * 「用户答案 vs 选项 label」的比对失败，选中项不高亮。
   */
  function stripOuterQuotes(s) {
    if (!s) return s;
    const t = s.trim();
    if (t.length >= 2 && (t[0] === '"' || t[0] === "'") && t[t.length - 1] === t[0]) {
      return t.slice(1, -1);
    }
    return s;
  }

  /**
   * 解析 askUser 的 optionsJson（它是一层 JSON 字符串嵌套在 arguments 里）。
   * 解析失败返回空数组 —— 卡片会退化成只显示问题文本，不崩。
   */
  function parseOptions(args) {
    if (!args || !args.optionsJson) return [];
    try {
      const raw = args.optionsJson;
      const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
      return Array.isArray(parsed) ? parsed : [];
    } catch (_) {
      return [];
    }
  }

  /** 未作答终态的徽章文案（与实时 freeze 的 stateText 对齐）。 */
  function unansweredState(result) {
    return /用户未在/.test(result) ? "已超时" : "已失效(超时或已取消)";
  }

  /**
   * askUser 历史卡片：与实时冻结态同构 —— 摘要行可见（✓ 问题 → 答案），
   * 完整卡片折叠在摘要之下，点击摘要展开回看。只读：选项 disabled，无提交按钮。
   */
  function renderAskUserCard(entry) {
    const args = entry.arguments || {};
    const options = parseOptions(args);
    const result = stripOuterQuotes(String(entry.result || ""));
    // Task 13（D-2/B5）：第五终态"转入对话" —— DISMISS 的 tool result 是 Task 8 spec §5.3
    // 固定短文本（无用户原话，天然不触发 2048 截断），按前缀识别；与"已答/未作答"互斥。
    // Task 16（T13 minor①）：锚定 ^ —— 用户自定义答案恰含该字面（如"[用户已回答] 他说
    // [用户想先聊聊]"）时不误判 dismissed（result 前缀语义 = 后端固定文案恒在开头）。
    const dismissed = /^\[用户想先聊聊\]/.test(result);
    // result 形如 "[用户已回答] 面条" —— 抽出答案部分用于高亮。
    // 注意：loom_tool_call_log.result_text 可能带外层 JSON 引号（"[用户已回答] x"），
    // 不剥离会导致答案比对失败、选中项不高亮（实测踩过）。
    const answered = dismissed ? null : /\[用户已回答\]\s*(.*)/.exec(result);
    const answer = answered ? answered[1].trim().replace(/^["']|["']$/g, "") : null;
    // 多选答案由服务端用 "; " 拼接（LoomAgentConfiguration 的 answer 端点），单选就是答案本身。
    // 逐项拆开再与 label 比对 —— 拿整串比单个 label 永远匹配不上，多选会全不勾。
    const answerParts = answer
      ? (args.multiSelect ? answer.split(/\s*;\s*/) : [answer])
          .map((s) => s.trim())
          .filter(Boolean)
      : [];
    const inputType = args.multiSelect ? "checkbox" : "radio";
    const qid = esc(entry.toolCallId || "hist");

    const optionsHtml = options
      .map((opt) => {
        const label = String(opt.label || "").trim();
        const chosen = answerParts.includes(label);
        return `
        <label class="askuser-opt${chosen ? " askuser-opt-chosen" : ""}">
          <input class="askuser-opt-input" type="${inputType}" name="askuser-${qid}" value="${esc(opt.label || "")}"
                 ${chosen ? "checked" : ""} disabled/>
          <span class="askuser-opt-label">${esc(opt.label || "")}</span>
          ${opt.description ? `<span class="askuser-opt-desc">${esc(opt.description)}</span>` : ""}
        </label>`;
      })
      .join("");
    // 「其他」自定义输入：与实时同构；答案是自定义文本（不在任何选项里）时勾选并回填。
    const customChosen =
      !!answer && !options.some((o) => answerParts.includes(String(o.label || "").trim()));
    const customHtml = args.allowCustomInput
      ? `<div class="askuser-custom">
          <label class="askuser-opt${customChosen ? " askuser-opt-chosen" : ""}">
            <input class="askuser-opt-input" type="${inputType}" name="askuser-${qid}" value="" data-custom-trigger="1"
                   ${customChosen ? "checked" : ""} disabled/>
            <span class="askuser-opt-label">其他:</span>
          </label>
          <input class="askuser-custom-input" type="text" placeholder="输入自定义答案..." maxlength="500"
                 value="${customChosen ? esc(answer) : ""}" disabled/>
        </div>`
      : "";

    const stateBadge = dismissed
      ? `<span class="askuser-state askuser-state-chat">💬 转入对话</span>`
      : answer
        ? `<span class="askuser-state askuser-state-ok">已答 ✓</span>`
        : `<span class="askuser-state">${esc(unansweredState(result))}</span>`;

    // 摘要行文本与实时 freeze 逐字同构：${icon} ${question} → ${tail}
    const question = String(args.question || "");
    const isTimeout = !answer && !dismissed && /用户未在/.test(result);
    const icon = answer ? "✓" : dismissed ? "💬" : isTimeout ? "⏳" : "✗";
    const tail = answer
      ? answer.split(/\s*;\s*/).join("、")
      : dismissed
        ? "转入自由讨论"
        : isTimeout
          ? "已超时，未作答"
          : "已失效";
    const summaryCls = answer ? "askuser-summary askuser-summary-ok" : "askuser-summary";
    const callId = esc(entry.toolCallId);

    return `
      <div class="askuser-wrap">
        <div class="${summaryCls}" style="display: flex;">
          <span class="askuser-summary-text">${esc(icon + " " + question + " → " + tail)}</span><span class="askuser-summary-arrow">▸</span>
        </div>
        <div class="askuser-card askuser-frozen" data-tool-call-id="${callId}" style="display: none;">
          <div class="askuser-head">
            ${args.header ? `<span class="askuser-header-chip">${esc(args.header)}</span>` : ""}
            ${stateBadge}
          </div>
          <div class="askuser-question">${esc(args.question || "")}</div>
          ${args.background ? `<div class="askuser-background">${esc(args.background)}</div>` : ""}
          <div class="askuser-options">${optionsHtml}${customHtml}</div>
        </div>
      </div>`;
  }

  /**
   * 解析子任务状态。
   *
   * <p>优先用 SUBTASK 事件 / 子任务记录的 status；缺失时从 tool_call 的 result 文本前缀推断
   * （前缀由 {@code DefaultSubTaskTool} 定义）：
   * <ul>
   *   <li>{@code [子任务已完成 …]} → COMPLETED</li>
   *   <li>{@code [子任务失败 …]} / {@code [子任务已取消 …]} / {@code [子任务状态异常]} → FAILED</li>
   * </ul>
   * 都识别不出时返回 UNKNOWN（渲染成 ⚠️，但至少不是静默误判成功）。
   */
  function resolveSubtaskStatus(statusFromEvent, resultText) {
    if (statusFromEvent) return String(statusFromEvent);
    const r = String(resultText || "");
    if (/\[子任务已完成/.test(r)) return "COMPLETED";
    if (/\[子任务失败|\[子任务已取消|\[子任务状态异常/.test(r)) return "FAILED";
    return "UNKNOWN";
  }

  /** 单个子任务 chip —— 与实时 subTaskChips 的终态 DOM 逐字同构（wrapper > chip + detail）。 */
  function renderOneChip(prompt, ev) {
    const status = ev ? resolveSubtaskStatus(ev.status, ev.result) : "UNKNOWN";
    const id = String((ev && ev.id) || "");
    const dur = fmtElapsed(ev && ev.durationMs != null ? ev.durationMs : 0);
    const error = ev ? ev.error : null;
    const ok = status === "COMPLETED";
    const failed = status === "FAILED";
    const cancelled = status === "CANCELLED" || status === "TIMEOUT";
    const statusText = { COMPLETED: "已完成", FAILED: "失败", CANCELLED: "已取消", TIMEOUT: "超时" }[status] || status;
    const statusCls = ok ? "completed" : failed ? "failed" : cancelled ? "cancelled" : "";
    const spinner = ok ? "✓" : failed ? "✗" : cancelled ? "⊘" : "⚠️";
    const chipCls = ok ? "subtask-chip-completed" : cancelled ? "subtask-chip-cancelled" : "subtask-chip-failed";
    // 失败时显示错误信息并自动展开 detail（与实时 renderEnd 同行为）
    const showError = failed && !!error;
    return `
      <div class="subtask-chip-wrapper${showError ? " expanded" : ""}">
        <div class="subtask-chip ${chipCls} subtask-chip-fading" data-sub-task-id="${esc(id)}">
          <span class="subtask-chip-spinner">${spinner}</span>
          <span class="subtask-chip-id">${esc(id.slice(0, 8))}</span>
          <span class="subtask-chip-elapsed">${esc(dur)}</span>
          <span class="subtask-chip-prompt">${esc(prompt)}</span>
          <span class="subtask-chip-expand">详情</span>
        </div>
        <div class="subtask-detail">
          <div class="subtask-detail-row">
            <span class="subtask-detail-label">子任务 ID:</span>
            <code>${esc(id)}</code>
          </div>
          <div class="subtask-detail-row">
            <span class="subtask-detail-label">任务描述:</span>
            <div class="subtask-detail-prompt">${esc(prompt)}</div>
          </div>
          <div class="subtask-detail-row">
            <span class="subtask-detail-label">状态:</span>
            <span class="subtask-detail-status subtask-detail-state ${statusCls}">${esc(statusText)}</span>
            <span class="subtask-detail-elapsed"> · ${esc(dur)}</span>
          </div>
          <div class="subtask-detail-row subtask-detail-error-row" style="display:${showError ? "" : "none"}">
            <span class="subtask-detail-label">错误信息:</span>
            <div class="subtask-detail-error">${esc(error)}</div>
          </div>
        </div>
      </div>`;
  }

  /**
   * 子任务历史 chip（单数 / 复数并行通用）：每个子任务一个 chip，带真实状态 / 耗时 / 错误。
   *
   * <p>数据来源：主聊天界面 {@code entry.subTasks}（后端 SubTaskHistory 按工具执行窗口挂载），
   * admin 流水页的 SUBTASK 事件列表。按 prompt 配对（单数工具的 prompt 在历史接口里可能被
   * 截断到 256 字符，故允许前缀匹配）；配不上且数量相等时按顺序兜底；一个事件都没有 → 返回 null，
   * 调用方回退旧行为（单数从 result 前缀推断，复数渲染成折叠行）。
   */
  function renderSubtaskChips(entry, subtaskEvent, subtaskEvents) {
    const args = entry.arguments || {};
    const prompts = Array.isArray(args.dimensions)
      ? args.dimensions.map((d) => String(d == null ? "" : d).trim())
      : [String(args.prompt || "").trim()];
    const pool = [];
    if (Array.isArray(entry.subTasks)) pool.push(...entry.subTasks);
    if (Array.isArray(subtaskEvents)) pool.push(...subtaskEvents);
    if (subtaskEvent) pool.push(subtaskEvent);
    const events = [];
    for (const ev of pool) {
      if (ev && !events.includes(ev)) events.push(ev);
    }
    if (!events.length) return null;

    const used = new Set();
    return prompts
      .map((key, i) => {
        const promptOf = (ev) => (ev && ev.prompt != null ? String(ev.prompt).trim() : "");
        let hit = events.find((ev) => !used.has(ev) && promptOf(ev) === key);
        if (!hit && key.length >= 16) {
          hit = events.find((ev) => !used.has(ev) && promptOf(ev).startsWith(key));
        }
        if (!hit && events.length === prompts.length && !used.has(events[i])) {
          hit = events[i];
        }
        if (hit) used.add(hit);
        return renderOneChip(hit ? promptOf(hit) || key : key, hit);
      })
      .join("");
  }

  /**
   * 子任务历史 chip（旧形态兜底）：无子任务记录时从 tool_call 的 result 前缀推断状态。
   * 保留给"历史表里没有记录"的旧数据 / 未落库的子任务。
   */
  function renderSubtaskChip(entry, subtaskEvent) {
    const st = subtaskEvent || {};
    const prompt = String(st.prompt || (entry.arguments && entry.arguments.prompt) || "");
    const result = String(st.result || entry.result || "");
    const error = st.error;

    // 状态来源：优先 SUBTASK 事件（admin 流水页有），否则从 tool_call 的 result 文本推断。
    // 主聊天界面的历史接口**不返回 SUBTASK 事件**（只有 /admin/conversations/{id}/flow 有），
    // 若只认 st.status 会得到 UNKNOWN —— 表现是已完成的子任务被标成 ⚠️ 失败。
    const status = resolveSubtaskStatus(st.status, result);
    const ok = status === "COMPLETED";

    const id = String(st.id || entry.toolCallId || "");
    const dur = fmtDuration(st.durationMs != null ? st.durationMs : entry.durationMs);

    return `
      <div class="subtask-chip subtask-chip-history ${ok ? "subtask-chip-ok" : "subtask-chip-failed"}"
           data-sub-task-id="${esc(id)}">
        <span class="subtask-chip-spinner">${ok ? "✅" : "⚠️"}</span>
        <span class="subtask-chip-id">${esc(id.slice(0, 8))}</span>
        ${dur ? `<span class="subtask-chip-elapsed">${esc(dur)}</span>` : ""}
        <span class="subtask-chip-prompt">${esc(prompt)}</span>
        <span class="subtask-chip-expand">▸</span>
      </div>
      <div class="subtask-detail" style="display:none">
        <div class="subtask-detail-row">
          <span class="subtask-detail-label">子任务 ID:</span><code>${esc(id)}</code>
        </div>
        <div class="subtask-detail-row">
          <span class="subtask-detail-label">任务描述:</span>
          <div class="subtask-detail-prompt">${esc(prompt)}</div>
        </div>
        <div class="subtask-detail-row">
          <span class="subtask-detail-label">状态:</span>
          <span class="subtask-detail-status">${esc(status)}</span>
        </div>
        ${dur ? `<div class="subtask-detail-row">
          <span class="subtask-detail-label">耗时:</span><span>${esc(dur)}</span>
        </div>` : ""}
        ${error ? `<div class="subtask-detail-row">
          <span class="subtask-detail-label">错误:</span><div class="subtask-detail-error">${esc(error)}</div>
        </div>` : ""}
        ${result ? `<div class="subtask-detail-row">
          <span class="subtask-detail-label">结果:</span>
          <div class="subtask-detail-result">${esc(result)}</div>
        </div>` : ""}
      </div>`;
  }

  /**
   * 其余工具：折叠行（工具名 + 耗时 + 可展开的参数/结果）。admin 流水页用。
   *
   * @param entry 工具调用条目
   * @param opts 可选 —— `{ showResult: false }` 时只渲染「参数」段：admin 流水页的结果
   *   已经在同 id 的 TOOL_RESULT 事件行「返回值」里，工具调用行不再重复（否则取消勾选
   *   「工具结果」也藏不住结果）。合并后的 result 仍供 askUser 判状态、供 chip 用。
   */
  function renderGenericToolCall(entry, opts) {
    const name = esc(entry.toolName || "tool");
    const dur = fmtDuration(entry.durationMs);
    const isErr = !!entry.isError;
    const argsJson = JSON.stringify(entry.arguments || {}, null, 2);
    const showResult = !(opts && opts.showResult === false);
    const result = showResult ? String(entry.result || "") : "";
    const truncatedNote = showResult && entry.truncated
      ? `<div class="tool-call-truncated">… (已截断，完整内容见 admin 流水页)</div>`
      : "";
    const resultSection = showResult
      ? `<div class="tool-call-section-label">结果</div>
          <pre class="tool-call-result">${esc(result)}</pre>
          ${truncatedNote}`
      : "";

    return `
      <div class="tool-call-row${isErr ? " tool-call-error" : ""}"
           data-tool-call-id="${esc(entry.toolCallId)}">
        <div class="tool-call-head">
          <span class="tool-call-icon">🔧</span>
          <span class="tool-call-name">${name}</span>
          ${dur ? `<span class="tool-call-duration">${esc(dur)}</span>` : ""}
          ${isErr ? `<span class="tool-call-error-badge">失败</span>` : ""}
          <span class="tool-call-toggle">▸</span>
        </div>
        <div class="tool-call-body" style="display:none">
          <div class="tool-call-section-label">参数</div>
          <pre class="tool-call-args">${esc(argsJson)}</pre>
          ${resultSection}
        </div>
      </div>`;
  }

  /** 子任务工具名：单数（一个 chip）与复数（并行多个 chip），camelCase 与 snake_case 两种写法。 */
  function isSubtaskTool(name) {
    return name === "startSubTask" || name === "start_sub_task"
      || name === "startSubTasks" || name === "start_sub_tasks";
  }

  /**
   * 渲染一个 TOOL_CALL 条目。
   *
   * @param entry 后端注入的工具调用条目
   * @param subtaskEvent 可选 —— admin 流水页按 id 匹配到的单个 SUBTASK 事件
   * @param subtaskEvents 可选 —— admin 流水页的全部 SUBTASK 事件（并行子任务按 prompt 配对）
   * @param opts 可选 —— `{ allowGeneric: false }` 时不产出任何通用折叠行 / 旧形态 chip：
   *   主聊天界面用（实时从不显示通用工具；子任务没有记录 = 工具在参数校验阶段就返回，
   *   实时同样没有 chip）；`{ showResult: false }` 时通用折叠行只渲染「参数」段：
   *   admin 流水页用（结果已在同 id 的 TOOL_RESULT 事件行里）。两个调用方都不传时保持原样。
   * @returns {string} HTML 字符串（空串 = 该条目在当前调用方下不渲染）
   */
  function render(entry, subtaskEvent, subtaskEvents, opts) {
    if (!entry || entry.messageType !== "TOOL_CALL") return "";
    const allowGeneric = !(opts && opts.allowGeneric === false);
    const name = entry.toolName || "";
    if (name === "askUser") return renderAskUserCard(entry);
    if (isSubtaskTool(name)) {
      const chips = renderSubtaskChips(entry, subtaskEvent, subtaskEvents);
      if (chips) return chips;
      if (!allowGeneric) return "";
      if (name === "startSubTask" || name === "start_sub_task") return renderSubtaskChip(entry, subtaskEvent);
    }
    return allowGeneric ? renderGenericToolCall(entry, opts) : "";
  }

  /** 条目种类 —— 调用方据此决定落位（主界面：askuser 进 .askuser-slot，subtask 进气泡末尾）。 */
  function kindOf(entry) {
    const name = (entry && entry.toolName) || "";
    if (name === "askUser") return "askuser";
    if (isSubtaskTool(name)) return "subtask";
    return "generic";
  }

  /**
   * 绑定折叠交互（只读卡片无提交交互，故只处理摘要展开 / chip / 通用行的展开收起）。
   * 幂等 —— 重复调用不会重复绑定（用 dataset 标记）。
   */
  function bindInteractions(root) {
    if (!root) return;
    // askUser：点击摘要行 toggle 完整卡片（与实时 askUserCards 的摘要点击同行为）
    root.querySelectorAll(".askuser-wrap > .askuser-summary").forEach((summary) => {
      if (summary.dataset.tcBound === "1") return;
      summary.dataset.tcBound = "1";
      summary.addEventListener("click", () => {
        const card = summary.parentElement.querySelector(".askuser-card");
        if (!card) return;
        const hidden = card.style.display === "none";
        card.style.display = hidden ? "" : "none";
        const arrow = summary.querySelector(".askuser-summary-arrow");
        if (arrow) arrow.textContent = hidden ? "▾" : "▸";
      });
    });
    // 子任务 chip（实时同构形态）：点击切换 wrapper 的 .expanded（CSS 控制 detail 显隐）
    root.querySelectorAll(".subtask-chip-wrapper > .subtask-chip").forEach((chip) => {
      if (chip.dataset.tcBound === "1") return;
      chip.dataset.tcBound = "1";
      chip.style.cursor = "pointer";
      chip.addEventListener("click", () => {
        const wrapper = chip.parentElement;
        const expanded = wrapper.classList.toggle("expanded");
        const exp = chip.querySelector(".subtask-chip-expand");
        if (exp) exp.textContent = expanded ? "▾" : "▸";
      });
    });
    // 通用工具行 / 旧形态 chip：切换 .tool-call-body / 紧随其后的 .subtask-detail
    root.querySelectorAll(".tool-call-row, .subtask-chip-history").forEach((el) => {
      if (el.dataset.tcBound === "1") return;
      el.dataset.tcBound = "1";
      el.style.cursor = "pointer";
      el.addEventListener("click", () => {
        // 通用工具行：切换 .tool-call-body
        const body = el.parentElement && el.parentElement.querySelector(".tool-call-body");
        if (body) {
          const open = body.style.display !== "none";
          body.style.display = open ? "none" : "block";
          const tg = el.querySelector(".tool-call-toggle");
          if (tg) tg.textContent = open ? "▸" : "▾";
          return;
        }
        // 子任务 chip：切换紧随其后的 .subtask-detail
        const detail = el.nextElementSibling;
        if (detail && detail.classList.contains("subtask-detail")) {
          const open = detail.style.display !== "none";
          detail.style.display = open ? "none" : "block";
          const tg = el.querySelector(".subtask-chip-expand");
          if (tg) tg.textContent = open ? "▸" : "▾";
        }
      });
    });
  }

  window.ToolCallRenderer = {
    render: render,
    kindOf: kindOf,
    bindInteractions: bindInteractions,
    // 导出给单测/调试
    _internal: { esc: esc, fmtDuration: fmtDuration, parseOptions: parseOptions },
  };
})();
