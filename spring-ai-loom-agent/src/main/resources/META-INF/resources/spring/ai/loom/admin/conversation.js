(function () {
  "use strict";

  const params = new URLSearchParams(window.location.search);
  const conversationId = params.get("id");
  const username = params.get("username");
  if (!conversationId) {
    window.location.replace("console.html");
    return;
  }

  const titleEl = document.getElementById("conv-title");
  const metaEl = document.getElementById("conv-meta");
  const metaContent = document.getElementById("meta-content");
  const flowContainer = document.getElementById("flow-container");
  const flowPager = document.getElementById("flow-pager");
  const loadMoreBtn = document.getElementById("load-more-btn");
  const searchEl = document.getElementById("flow-search");
  const refreshBtn = document.getElementById("refresh-btn");
  const backLink = document.getElementById("back-link");
  if (username)
    backLink.href = `user.html?username=${encodeURIComponent(username)}`;

  const FLOW_SIZE = 500; // 默认拉 500 条覆盖长对话（之前 200 会截断 282+ event 的对话）

  // B4：按"逻辑时间"分组排序 — SYSTEM → USER → tool → ASSISTANT → 后续
  // 解决 DB 时间戳错位（chat_memory.timestamp 是流结束时刻，晚于真实 tool_call 时间），
  // 同时支持多轮对话（USER1 → tool → AS1 → USER2 → tool → AS2）按"轮"分组。
  const TYPE_PRIORITY = {
    SYSTEM: 0,
    USER: 1,
    TOOL_CALL: 2,
    TOOL_RESULT: 3,
    ASSISTANT: 4,
    SUBTASK: 5,
    SCHEDULE: 7,
    SCHEDULE_FIRE: 6,
  };

  function logicalSort(events) {
    // 第一步：按 (typePriority, ts) 全局排序，把 USER 排到 TOOL 之前
    const byPriority = events.slice().sort((a, b) => {
      const pa = TYPE_PRIORITY[a.type] ?? 99;
      const pb = TYPE_PRIORITY[b.type] ?? 99;
      if (pa !== pb) return pa - pb;
      return new Date(a.ts).getTime() - new Date(b.ts).getTime();
    });
    // 第二步：多轮对话分组 — 每个 USER 之后到下一个 USER 之前的 events 属该轮。
    // 修复：第一轮 start = 0（不是 userIdx[0]）—— 第一个 USER 之前的事件（SYSTEM）
    // 不属于任何"轮"，但应该保留在末尾前。
    const userIdx = [];
    byPriority.forEach((e, i) => {
      if (e.type === "USER") userIdx.push(i);
    });
    if (userIdx.length <= 1) return byPriority;
    const rounds = userIdx.map((start, k) => {
      // 第一轮从 0 开始（SYSTEM 等前置事件），后续轮从对应 USER 开始
      const realStart = k === 0 ? 0 : start;
      const end = k + 1 < userIdx.length ? userIdx[k + 1] : byPriority.length;
      return byPriority.slice(realStart, end);
    });
    return rounds.flat();
  }
  let allEvents = [];
  let currentTypes = new Set();
  let searchKeyword = "";

  function escapeHtml(s) {
    return String(s == null ? "" : s)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function fmtTs(ts) {
    if (!ts) return "-";
    const d = new Date(ts);
    if (isNaN(d.getTime())) return "-";
    return d.toLocaleString("zh-CN", { hour12: false });
  }

  async function loadAll() {
    flowContainer.innerHTML = '<div class="loading-indicator">加载中...</div>';
    allEvents = [];
    try {
      const url =
        `/spring/ai/loom/admin/conversations/${encodeURIComponent(conversationId)}/flow?username=${encodeURIComponent(username || "")}&page=0&size=${FLOW_SIZE}` +
        (currentTypes.size > 0
          ? `&types=${Array.from(currentTypes).join(",")}`
          : "");
      const r = await fetch(url, { credentials: "include" });
      if (r.status === 401) {
        window.location.replace("/spring/ai/loom/login.html");
        return;
      }
      if (!r.ok) {
        flowContainer.innerHTML = `<div class="empty-state">加载失败：HTTP ${r.status}</div>`;
        return;
      }
      const data = await r.json();
      const meta = data.meta || {};
      const shortId = (conversationId || "").substring(0, 8);
      titleEl.textContent = `会话：${meta.title || shortId + "…"}`;
      metaEl.textContent = username
        ? `用户：${username} · ${shortId}…`
        : `${shortId}…`;
      renderMeta(meta);
      renderStats(data.stats);
      allEvents = logicalSort(data.events || []);
      render();
      loadNav();
    } catch (e) {
      flowContainer.innerHTML = `<div class="empty-state">加载失败：${escapeHtml(e.message)}</div>`;
    }
  }

  /* ：上下个会话导航 — 拉该用户所有会话，按 updatedAt 排序，
 找当前 conversationId 的上/下一个 conversationId。 */
  async function loadNav() {
    if (!username) return;
    try {
      const r = await fetch(
        `/spring/ai/loom/admin/users/${encodeURIComponent(username)}/conversations`,
        { credentials: "include" },
      );
      if (!r.ok) return;
      const list = await r.json();
      const sorted = list.slice().sort((a, b) => {
        const ta = a.updatedAt ? new Date(a.updatedAt).getTime() : 0;
        const tb = b.updatedAt ? new Date(b.updatedAt).getTime() : 0;
        return tb - ta;
      });
      const idx = sorted.findIndex((c) => c.conversationId === conversationId);
      if (idx < 0) return;
      const prev = idx < sorted.length - 1 ? sorted[idx + 1] : null; // 新→旧：上一个是更新的
      const next = idx > 0 ? sorted[idx - 1] : null; // 旧→新：下一个是更早的
      const prevLink = document.getElementById("prev-conv-link");
      const nextLink = document.getElementById("next-conv-link");
      if (prev) {
        prevLink.href = `conversation.html?id=${encodeURIComponent(prev.conversationId)}&username=${encodeURIComponent(username)}`;
        prevLink.style.display = "";
      }
      if (next) {
        nextLink.href = `conversation.html?id=${encodeURIComponent(next.conversationId)}&username=${encodeURIComponent(username)}`;
        nextLink.style.display = "";
      }
    } catch (e) {
      /* ignore nav load failure */
    }
  }

  function renderMeta(meta) {
    if (!meta) {
      metaContent.textContent = "（无元数据）";
      return;
    }
    const rows = [
      ["会话 ID", meta.conversationId],
      ["标题", meta.title || "（无）"],
      ["用户名", meta.username || "（无）"],
      ["创建时间", fmtTs(meta.createdAt)],
      ["最后活跃", fmtTs(meta.updatedAt)],
    ];
    // 增强：底部加 消息数 / 总耗时 / 平均间隔 摘要行
    const summaryHtml =
      '<div style="margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--border-color, #e2e8f0); display: grid; grid-template-columns: repeat(3, 1fr); gap: 12px; font-size: 12px;">' +
      '<div><span style="color: var(--text-muted);">消息数：</span><strong id="meta-msg-count">-</strong></div>' +
      '<div><span style="color: var(--text-muted);">总耗时：</span><strong id="meta-duration">-</strong></div>' +
      '<div><span style="color: var(--text-muted);">平均间隔：</span><strong id="meta-avg">-</strong></div>' +
      "</div>";
    metaContent.innerHTML =
      '<table class="conv-meta-table"><tbody>' +
      rows
        .map(
          ([k, v]) =>
            "<tr><th>" +
            escapeHtml(k) +
            "</th><td>" +
            escapeHtml(v) +
            "</td></tr>",
        )
        .join("") +
      "</tbody></table>" +
      summaryHtml;
  }

  function updateMetaSummary() {
    const userMsgs = allEvents.filter((e) => e.type === "USER").length;
    const asstMsgs = allEvents.filter((e) => e.type === "ASSISTANT").length;
    const total = userMsgs + asstMsgs;
    const countEl = document.getElementById("meta-msg-count");
    if (countEl)
      countEl.textContent = `${total} 条 (用户 ${userMsgs} / 助手 ${asstMsgs})`;
    // 总耗时 = 最后一条事件 - 第一条事件
    const durationEl = document.getElementById("meta-duration");
    const avgEl = document.getElementById("meta-avg");
    if (allEvents.length >= 2) {
      const first = new Date(allEvents[0].ts).getTime();
      const last = new Date(allEvents[allEvents.length - 1].ts).getTime();
      const durMs = last - first;
      const durStr =
        durMs < 60000
          ? `${Math.round(durMs / 1000)}s`
          : `${Math.round(durMs / 60000)}m${Math.round((durMs % 60000) / 1000)}s`;
      if (durationEl) durationEl.textContent = durStr;
      if (avgEl)
        avgEl.textContent =
          total > 1 ? `${Math.round(durMs / (total - 1) / 1000)}s` : "-";
    } else {
      if (durationEl) durationEl.textContent = "-";
      if (avgEl) avgEl.textContent = "-";
    }
  }

  function renderStats(stats) {
    if (!stats) return;
    document.getElementById("stat-total").textContent = (
      stats.totalTokens || 0
    ).toLocaleString();
    document.getElementById("stat-calls").textContent = (
      stats.callCount || 0
    ).toLocaleString();
    document.getElementById("stat-tools").textContent = (
      stats.toolCallCount || 0
    ).toLocaleString();
    document.getElementById("stat-subtasks").textContent = (
      stats.subtaskCount || 0
    ).toLocaleString();
    document.getElementById("stat-schedules").textContent = (
      stats.scheduleCount || 0
    ).toLocaleString();
    document.getElementById("stat-errors").textContent = (
      stats.errorCount || 0
    ).toLocaleString();
  }

  function matchesFilter(ev) {
    if (currentTypes.size > 0 && !currentTypes.has(ev.type)) return false;
    if (searchKeyword) {
      const k = searchKeyword.toLowerCase();
      const data = ev.data || {};
      const blob = JSON.stringify(data).toLowerCase();
      if (!blob.includes(k)) return false;
    }
    return true;
  }

  function render() {
    updateMetaSummary();
    const filtered = allEvents.filter(matchesFilter);
    if (filtered.length === 0) {
      // ：友好空状态 — 区分两种情况
      const hint =
        allEvents.length === 0
          ? "这条对话还没有任何事件 — 试发条消息看看？"
          : "当前筛选条件下没有事件 — 调整复选框或搜索关键词";
      flowContainer.innerHTML =
        '<div class="empty-state" style="padding: 40px 16px; color: var(--text-muted); font-size: 14px;">' +
        '<div style="font-size: 32px; margin-bottom: 12px;">📭</div>' +
        "<div>" +
        escapeHtml(hint) +
        "</div></div>";
      flowPager.style.display = "none";
      return;
    }
    // 子任务索引：SUBTASK 事件按 id 建索引，供 TOOL_CALL（startSubTask）合并
    // 出带状态/耗时/结果的完整 chip —— 否则 chip 只能从 tool_call_log 的
    // result 文本里拿信息，丢失 status 与 durationMs。
    window.__flowSubtaskIndex = {};
    allEvents.forEach((ev) => {
      if (ev.type === "SUBTASK" && ev.data && ev.data.id) {
        window.__flowSubtaskIndex[ev.data.id] = ev.data;
      }
    });
    // 工具结果索引：流水接口把 result / isError / durationMs 放在**同 id 的 TOOL_RESULT 事件**里，
    // TOOL_CALL 事件本身只有 id / name / args。不合并的话 askUser 卡片恒显「未作答」、
    // 通用行耗时与结果恒空（2026-12-05 回放与实时同构改造时实测）。
    window.__flowToolResultIndex = {};
    allEvents.forEach((ev) => {
      if (ev.type === "TOOL_RESULT" && ev.data && ev.data.id) {
        window.__flowToolResultIndex[ev.data.id] = ev.data;
      }
    });

    flowContainer.innerHTML = filtered.map(renderEvent).join("");
    // 工具调用富渲染的折叠交互（askUser 卡片只读，无交互；chip / 通用行可展开）
    if (window.ToolCallRenderer) {
      window.ToolCallRenderer.bindInteractions(flowContainer);
    }
    // 在每轮 USER 之前插一个分隔标记（"─── 第 N 轮 ───"）。
    // 多轮对话清晰，LLM 思考阶段（USER → TOOL → ASSISTANT）以"轮"为单位呈现。
    let userCount = 0;
    flowContainer.querySelectorAll(".flow-event-USER").forEach((userEl) => {
      userCount++;
      const divider = document.createElement("div");
      divider.className = "flow-round-divider";
      divider.textContent = "─── 第 " + userCount + " 轮 ───";
      userEl.parentNode.insertBefore(divider, userEl);
    });
    flowPager.style.display = "none";
    // ：搜索高亮 — walk 文本节点，匹配处用 <mark> 包裹
    if (searchKeyword) highlightMatches(flowContainer, searchKeyword);
  }

  function highlightMatches(root, keyword) {
    if (!keyword) return;
    const re = new RegExp(keyword.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"), "gi");
    const walker = document.createTreeWalker(
      root,
      NodeFilter.SHOW_TEXT,
      null,
      false,
    );
    const targets = [];
    let n;
    while ((n = walker.nextNode())) {
      // 跳过 <summary>/<style>/<script> 内的文本
      const p = n.parentNode;
      if (p && p.closest && p.closest("style, script, summary")) continue;
      if (!n.nodeValue || !re.test(n.nodeValue)) continue;
      targets.push(n);
    }
    targets.forEach((text) => {
      const html = text.nodeValue.replace(
        re,
        (m) => `<mark class="flow-search-hit">${m}</mark>`,
      );
      const span = document.createElement("span");
      span.innerHTML = html;
      const parent = text.parentNode;
      while (span.firstChild) parent.insertBefore(span.firstChild, text);
      parent.removeChild(text);
    });
  }

  // 仅保留"全展开 / 全折叠"两个按钮。"紧凑"和"全屏"按钮已移除
  // (元数据/统计已默认折叠进 details，事件流区默认 75vh，无需"全屏"再隐藏 meta)
  document.getElementById("expand-all-btn").addEventListener("click", () => {
    flowContainer.querySelectorAll("details").forEach((d) => (d.open = true));
  });
  document.getElementById("collapse-all-btn").addEventListener("click", () => {
    flowContainer.querySelectorAll("details").forEach((d) => (d.open = false));
  });

  function renderEvent(ev) {
    const ts = fmtTs(ev.ts);
    const t = ev.type;
    const d = ev.data || {};
    let icon = "·";
    let body = "";
    switch (t) {
      case "SYSTEM": {
        // 系统提示词事件 — 展示该对话实际下发的 dynamic system prompt
        icon = "⚙️";
        const len = d.length || (d.content || "").length;
        let content = d.content || "";
        let rendered = "";
        if (content && window.marked) {
          try {
            const raw = window.marked.parse(content, {
              gfm: true,
              breaks: true,
            });
            rendered = window.sanitizeHtml ? window.sanitizeHtml(raw) : raw;
          } catch (e) {
            rendered = escapeHtml(content);
          }
        }
        body =
          '<div class="flow-meta">长度: ' +
          len +
          " 字符 · 动态拼装（含工具/技能/知识库）</div>" +
          '<details class="flow-system" open><summary>系统提示词</summary>' +
          '<div class="flow-content flow-markdown">' +
          rendered +
          "</div>" +
          "</details>";
        break;
      }
      case "USER": {
        icon = "👤";
        // Task 16 / R32-G1(矩阵 D2):「用户插话」徽章 —— steering 注入的 USER 行由
        // 后端 B2 豁免分支附 data.steering=true(ConversationFlowService,保留真实
        // 注入时刻 ts);turn-initial 行无此键。徽章是视觉区分,文案为静态中文文本,
        // 不引入新的转义面。
        const steeringBadge =
          d.steering === true
            ? '<span class="flow-steering-badge" title="AI 运行中用户插话,此时刻即注入模型上下文的时刻">用户插话</span>'
            : "";
        body =
          steeringBadge +
          '<div class="flow-content">' +
          escapeHtml(d.content || "") +
          "</div>";
        break;
      }
      case "ASSISTANT": {
        icon = "🤖";
        let thinking = "";
        if (d.thinking) {
          thinking =
            '<details class="flow-thinking"><summary>思考</summary><pre>' +
            escapeHtml(d.thinking) +
            "</pre></details>";
        }
        let metaLine = "";
        if (d.model)
          metaLine +=
            '<div class="flow-meta">model: ' + escapeHtml(d.model) + "</div>";
        if (d.promptTokens != null || d.completionTokens != null) {
          metaLine +=
            '<div class="flow-meta">tokens: ' +
            (d.promptTokens || 0) +
            " + " +
            (d.completionTokens || 0) +
            "</div>";
        }
        // ：用 marked 把 content 渲染成 Markdown（标题/列表/代码块都好看）
        // marked.parse 出来的 HTML 通过 sanitizeHtml 加白名单过滤（防止 XSS）
        let rendered = "";
        if (d.content && window.marked) {
          try {
            const raw = window.marked.parse(d.content, {
              gfm: true,
              breaks: true,
            });
            rendered = window.sanitizeHtml ? window.sanitizeHtml(raw) : raw;
          } catch (e) {
            rendered = escapeHtml(d.content); // fallback 到 plain text
          }
        }
        body =
          '<div class="flow-content flow-markdown">' +
          rendered +
          "</div>" +
          thinking +
          metaLine;
        break;
      }
      case "TOOL_CALL": {
        icon = "🔧";
        // 富渲染：askUser → 卡片、子任务 → chip、其余 → 折叠行。
        // 复用与主聊天界面同一个渲染器（tool-call-renderer.js），避免两处实现漂移。
        // 流水页的 data 形态与 /conversation 注入的 entry 略有差异（args 是字符串），
        // 故在此适配成渲染器期望的 { toolName, arguments, result, ... }。
        if (window.ToolCallRenderer) {
          let parsedArgs = {};
          if (d.args) {
            try {
              parsedArgs =
                typeof d.args === "string" ? JSON.parse(d.args) : d.args;
            } catch (e) {
              parsedArgs = { _raw: d.args };
            }
          }
          // 结果 / 耗时来自同 id 的 TOOL_RESULT 事件（见 __flowToolResultIndex 注释）
          const res = (window.__flowToolResultIndex || {})[d.id];
          const entry = {
            messageType: "TOOL_CALL",
            toolName: d.name,
            toolCallId: d.id,
            arguments: parsedArgs,
            result: (res && res.result) || d.result || "",
            isError: res ? !!res.isError : !!d.isError,
            durationMs: d.durationMs != null ? d.durationMs : res && res.durationMs,
            truncated: !!d.truncated,
          };
          // 子任务：若同 id 有 SUBTASK 事件则合并（含状态/耗时/结果）；并行 startSubTasks
          // 按 prompt 与全部 SUBTASK 事件配对（旧实现只按工具调用 id 查，子任务 id 对不上恒落空）。
          // showResult:false —— 通用折叠行只展示参数，结果仍在同 id 的 TOOL_RESULT 事件行
          // 「返回值」里（合并后的 result 只供 askUser 判状态、供 chip 用）。
          const st = (window.__flowSubtaskIndex || {})[d.id];
          body = window.ToolCallRenderer.render(
            entry,
            st,
            Object.values(window.__flowSubtaskIndex || {}),
            { showResult: false },
          );
          break;
        }
        let argsHtml = "";
        if (d.args) {
          // ：尝试 JSON 美化 args，失败回退到原始字符串
          let prettyArgs = d.args;
          try {
            const obj = JSON.parse(d.args);
            prettyArgs = JSON.stringify(obj, null, 2);
          } catch (e) {
            /* 不是 JSON，原样展示 */
          }
          argsHtml =
            '<details class="flow-args"><summary>参数</summary><pre>' +
            escapeHtml(prettyArgs) +
            "</pre></details>";
        }
        body =
          '<div class="flow-event-name">' +
          escapeHtml(d.name || "") +
          "</div>" +
          '<div class="flow-meta">id: ' +
          escapeHtml(d.id || "") +
          "</div>" +
          argsHtml;
        break;
      }
      case "TOOL_RESULT": {
        icon = d.isError ? "❌" : "✅";
        let resultHtml = "";
        if (d.result) {
          resultHtml =
            '<details class="flow-result"><summary>返回值</summary><pre>' +
            escapeHtml(d.result) +
            "</pre></details>";
        }
        let metaLine = "";
        if (d.durationMs != null)
          metaLine +=
            '<div class="flow-meta">耗时: ' + d.durationMs + " ms</div>";
        if (d.source)
          metaLine +=
            '<div class="flow-meta">来源: ' + escapeHtml(d.source) + "</div>";
        body =
          '<div class="flow-event-name">' +
          escapeHtml(d.name || "") +
          "</div>" +
          metaLine +
          resultHtml;
        break;
      }
      case "SUBTASK": {
        icon = "🧩";
        let subMeta = "";
        if (d.status)
          subMeta +=
            '<div class="flow-meta">状态: ' + escapeHtml(d.status) + "</div>";
        if (d.durationMs != null)
          subMeta +=
            '<div class="flow-meta">耗时: ' + d.durationMs + " ms</div>";
        if (d.startedAt)
          subMeta +=
            '<div class="flow-meta">开始: ' + fmtTs(d.startedAt) + "</div>";
        if (d.finishedAt)
          subMeta +=
            '<div class="flow-meta">结束: ' + fmtTs(d.finishedAt) + "</div>";
        let promptHtml = "";
        if (d.prompt)
          promptHtml =
            '<details class="flow-prompt"><summary>prompt</summary><pre>' +
            escapeHtml(d.prompt) +
            "</pre></details>";
        let resultHtml = "";
        if (d.result)
          resultHtml =
            '<details class="flow-result"><summary>result</summary><pre>' +
            escapeHtml(d.result) +
            "</pre></details>";
        let errorHtml = "";
        if (d.error)
          errorHtml =
            '<details class="flow-error"><summary>error</summary><pre>' +
            escapeHtml(d.error) +
            "</pre></details>";
        body =
          '<div class="flow-event-name">' +
          escapeHtml(d.id || "") +
          "</div>" +
          subMeta +
          promptHtml +
          resultHtml +
          errorHtml;
        break;
      }
      case "SCHEDULE_FIRE": {
        // 1 个事件 = 1 次 schedule 触发。含 sub-task + execution 全部信息。
        icon = "⏰";
        let sName = d.shortName || d.taskName || "";
        let sHeader =
          '<div class="flow-event-name">⏰ ' +
          escapeHtml(sName) +
          " 触发</div>";
        let sMeta = "";
        if (d.fireTime)
          sMeta +=
            '<div class="flow-meta">触发: ' + fmtTs(d.fireTime) + "</div>";
        if (d.durationMs != null)
          sMeta += '<div class="flow-meta">耗时: ' + d.durationMs + " ms</div>";
        if (d.success === false)
          sMeta +=
            '<div class="flow-meta" style="color:var(--error-color);">⚠ 执行失败</div>';
        if (d.subtaskStatus)
          sMeta +=
            '<div class="flow-meta">子任务: ' +
            escapeHtml(d.subtaskStatus) +
            "</div>";
        if (d.subtaskDurationMs != null && d.subtaskDurationMs > 0)
          sMeta +=
            '<div class="flow-meta">子任务耗时: ' +
            d.subtaskDurationMs +
            " ms</div>";
        let sPrompt = "";
        if (d.prompt)
          sPrompt =
            '<details class="flow-prompt"><summary>prompt</summary><pre>' +
            escapeHtml(d.prompt) +
            "</pre></details>";
        let sResult = "";
        if (d.subtaskResult)
          sResult =
            '<details class="flow-result"><summary>子任务返回值</summary><pre>' +
            escapeHtml(d.subtaskResult) +
            "</pre></details>";
        let sError = "";
        if (d.error)
          sError =
            '<details class="flow-error"><summary>error</summary><pre>' +
            escapeHtml(d.error) +
            "</pre></details>";
        body = sHeader + sMeta + sPrompt + sResult + sError;
        break;
      }
      case "SCHEDULE": {
        // 纯 SCHEDULE 事件（不带 SUBTASK）— 只在 filter 显示 SUBTASK 不显示 SCHEDULE_FIRE 时出现
        icon = "⏰";
        let sMeta = "";
        if (d.taskName)
          sMeta +=
            '<div class="flow-meta">任务: ' + escapeHtml(d.taskName) + "</div>";
        if (d.fireTime)
          sMeta +=
            '<div class="flow-meta">触发: ' + fmtTs(d.fireTime) + "</div>";
        if (d.durationMs != null)
          sMeta += '<div class="flow-meta">耗时: ' + d.durationMs + " ms</div>";
        if (d.success === false)
          sMeta +=
            '<div class="flow-meta" style="color:var(--error-color);">失败</div>';
        let sPrompt = "";
        if (d.prompt)
          sPrompt =
            '<details class="flow-prompt"><summary>prompt</summary><pre>' +
            escapeHtml(d.prompt) +
            "</pre></details>";
        let sError = "";
        if (d.error)
          sError =
            '<details class="flow-error"><summary>error</summary><pre>' +
            escapeHtml(d.error) +
            "</pre></details>";
        body = sMeta + sPrompt + sError;
        break;
      }
    }
    return (
      '<div class="flow-event flow-event-' +
      t +
      '">' +
      '<span class="flow-icon">' +
      icon +
      "</span>" +
      '<span class="flow-time">' +
      escapeHtml(ts) +
      "</span>" +
      '<span class="flow-type">' +
      t +
      "</span>" +
      '<div class="flow-body">' +
      body +
      "</div>" +
      "</div>"
    );
  }

  document
    .querySelectorAll(".conv-filter-label input[type=checkbox]")
    .forEach((cb) => {
      cb.addEventListener("change", () => {
        const t = cb.dataset.type;
        if (cb.checked) currentTypes.add(t);
        else currentTypes.delete(t);
        render();
      });
      if (cb.checked) currentTypes.add(cb.dataset.type);
    });

  searchEl.addEventListener("input", () => {
    searchKeyword = searchEl.value.trim();
    render();
  });

  refreshBtn.addEventListener("click", loadAll);
  if (loadMoreBtn) loadMoreBtn.addEventListener("click", loadAll);

  loadAll();
})();
