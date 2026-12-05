package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.capability.CapabilityService;
import cn.wubo.spring.ai.loom.agent.excepton.LoomAgentRuntimeException;
import cn.wubo.spring.ai.loom.agent.file.IFile;
import cn.wubo.spring.ai.loom.agent.knowledge.IKnowledge;
import cn.wubo.spring.ai.loom.agent.mcp.IMcp;
import cn.wubo.spring.ai.loom.agent.model.*;
import cn.wubo.spring.ai.loom.agent.skill.ISkillStorage;
import cn.wubo.spring.ai.loom.agent.tool.IEmbedTool;
import cn.wubo.spring.ai.loom.agent.user.IUserConversation;
import cn.wubo.spring.ai.loom.agent.util.TikaUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.tika.exception.TikaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class DefaultChat implements IChat {

 private static final Logger log = LoggerFactory.getLogger(DefaultChat.class);

 /** loom SSE 思考面板读取的 metadata key。
  *  Spring AI OpenAI SDK(DashScope / MiniMax OpenAI 兼容 / 真 OpenAI)默认把每帧
  *  reasoning_content 累积进 AssistantMessage metadata 的 {@code reasoningContent} key,
  *  SseController 算 delta 后通过 SSE 推给前端(累积 → delta 转换在 LoomAgentConfiguration)。
  *  该 key 是 OpenAI provider 路径下 thinking 流式面板的契约字段,不能删。 */
 static final String REASONING_CONTENT_KEY = "reasoningContent";

 private final ChatClient chatClient;
 private final IMcp mcp;
 private final List<IEmbedTool> embedTools;
 private final IUserConversation userConversation;
 private final IFile file;
 private final ISkillStorage skillStorage;
 private final IKnowledge knowledge;
 private final LoomAgentProperties properties;
 private final CapabilityService capabilityService;
 /** token 用量落库服务 —— 由 ChatUsageRecordingAdvisor 在流终止时调用。 */
 private final cn.wubo.spring.ai.loom.agent.token.ChatUsageService chatUsageService;
 /**
  * 客户端级 ObservationRegistry(spec 2026-11-21 Task 6 / R15):Spring AI 2.0.2 的
  * {@code DefaultChatClientBuilder} 在无显式模板时,auto-register 的默认 ToolCallingAdvisor
  * 拿的是 {@code ToolCallingManager.builder().observationRegistry(clientRegistry).build()}。
  * 主链改用逐请求 {@code LoomAgenticLoopAdvisor.builder().build()}(S1 抑制 auto-register)后,
  * 该模板随之失效 —— builder 默认 manager 绑 ObservationRegistry.NOOP,工具 Micrometer span
  * 静默降级。故这里显式把 bean 注入 loop advisor 的 ToolCallingManager,保持观测不降级。
  * 缺省(旧 11-arg 构造 / bean 缺席)与 Spring AI 默认一致 = NOOP。
  */
 private final io.micrometer.observation.ObservationRegistry observationRegistry;
 /**
  * steering 注入审计仓储(spec 2026-11-21 Task 9 / S4,表 loom_chat_steering)。
  * 逐请求经 {@code LoomAgenticLoopAdvisor.builder().steeringAudit(repo, convId, username)}
  * 传入 loop advisor —— advisor 本身 per-request new,归属信息天然逐请求绑定。
  * null(旧直连构造 / 未装配 bean)= 审计关闭,注入路径零副作用。
  */
 private final cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository steeringAuditRepository;
 /**
  * 中间轮文本仓储(2026-12-05 回放与实时同构,表 loom_chat_round)。逐请求经
  * {@code LoomAgenticLoopAdvisor.builder().roundTexts(repo, conversationId)} 传入 ——
  * 带 tool_calls 的模型轮文本 chat memory 装不下,旁路存这张表,回放拼回 ASSISTANT 正文之前。
  * null(旧直连构造 / 未装配 bean)= 不落增量行,回放退化为只显示末轮文本。
  */
 private final cn.wubo.spring.ai.loom.agent.chat.ILoomChatRoundRepository chatRoundRepository;

 public DefaultChat(ChatClient chatClient, IMcp mcp, List<IEmbedTool> embedTools,
                    IUserConversation userConversation, IFile file,
                    ISkillStorage skillStorage, IKnowledge knowledge,
                    LoomAgentProperties properties,
                    cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository toolCallLogRepository,
                    CapabilityService capabilityService,
                    cn.wubo.spring.ai.loom.agent.token.ChatUsageService chatUsageService) {
  this(chatClient, mcp, embedTools, userConversation, file, skillStorage, knowledge, properties,
          toolCallLogRepository, capabilityService, chatUsageService,
          io.micrometer.observation.ObservationRegistry.NOOP, null);
 }

 public DefaultChat(ChatClient chatClient, IMcp mcp, List<IEmbedTool> embedTools,
                    IUserConversation userConversation, IFile file,
                    ISkillStorage skillStorage, IKnowledge knowledge,
                    LoomAgentProperties properties,
                    cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository toolCallLogRepository,
                    CapabilityService capabilityService,
                    cn.wubo.spring.ai.loom.agent.token.ChatUsageService chatUsageService,
                    io.micrometer.observation.ObservationRegistry observationRegistry) {
  this(chatClient, mcp, embedTools, userConversation, file, skillStorage, knowledge, properties,
          toolCallLogRepository, capabilityService, chatUsageService, observationRegistry, null);
 }

 public DefaultChat(ChatClient chatClient, IMcp mcp, List<IEmbedTool> embedTools,
                    IUserConversation userConversation, IFile file,
                    ISkillStorage skillStorage, IKnowledge knowledge,
                    LoomAgentProperties properties,
                    cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository toolCallLogRepository,
                    CapabilityService capabilityService,
                    cn.wubo.spring.ai.loom.agent.token.ChatUsageService chatUsageService,
                    io.micrometer.observation.ObservationRegistry observationRegistry,
                    cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository steeringAuditRepository) {
  this(chatClient, mcp, embedTools, userConversation, file, skillStorage, knowledge, properties,
          toolCallLogRepository, capabilityService, chatUsageService, observationRegistry,
          steeringAuditRepository, null);
 }

 public DefaultChat(ChatClient chatClient, IMcp mcp, List<IEmbedTool> embedTools,
                    IUserConversation userConversation, IFile file,
                    ISkillStorage skillStorage, IKnowledge knowledge,
                    LoomAgentProperties properties,
                    cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository toolCallLogRepository,
                    CapabilityService capabilityService,
                    cn.wubo.spring.ai.loom.agent.token.ChatUsageService chatUsageService,
                    io.micrometer.observation.ObservationRegistry observationRegistry,
                    cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository steeringAuditRepository,
                    cn.wubo.spring.ai.loom.agent.chat.ILoomChatRoundRepository chatRoundRepository) {
  this.chatClient = chatClient;
  this.mcp = mcp;
  this.embedTools = embedTools;
  this.userConversation = userConversation;
  this.file = file;
  this.skillStorage = skillStorage;
  this.knowledge = knowledge;
  this.properties = properties;
  this.toolCallLogRepository = toolCallLogRepository;
  this.capabilityService = capabilityService;
  this.chatUsageService = chatUsageService;
  this.observationRegistry = observationRegistry != null
          ? observationRegistry : io.micrometer.observation.ObservationRegistry.NOOP;
  this.steeringAuditRepository = steeringAuditRepository;
  this.chatRoundRepository = chatRoundRepository;
 }

 private final cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository toolCallLogRepository;

 @Override
 public Flux<ChatResponse> stream(ChatRequestRecord chatRequestRecord, String username, HttpServletRequest request) {
  log.info("Chat request: message={}, fileIds={}", chatRequestRecord.message(), chatRequestRecord.fileIds());
  // 前端可能在用户还没点过任何对话时直接发消息，
  // 此时 conversationId=null，会让 user_conversation 写入触发
  // H2 NOT NULL 约束并抛出 500。这里兜底生成一个会话 id。
  String requested = chatRequestRecord.conversationId();
  final String conversationId = (requested == null || requested.isBlank())
          ? java.util.UUID.randomUUID().toString()
          : requested;
  if (requested == null || requested.isBlank()) {
   log.debug("Auto-generated conversationId={} (client did not supply one)", conversationId);
  }
  boolean exists = userConversation.exists(new UserConversationRecord(username, conversationId));
  if (!exists) {
   userConversation.insert(new UserConversationRecord(username, conversationId));
  }

  String dynamicSystemPrompt = buildDynamicSystemPrompt(username, chatRequestRecord.enabledKnowledgeIds());

  // 注入用户通过 / 命令精准选中的 Skill（仅作用于本轮聊天）。
  // 解析失败仅 log.warn，聊天继续进行。
  if (chatRequestRecord.selectedSkillName() != null
          && !chatRequestRecord.selectedSkillName().isBlank()) {
   try {
    SkillRecord selected = skillStorage.get(chatRequestRecord.selectedSkillName().trim(), username);
    if (selected != null && selected.content() != null) {
     StringBuilder extra = new StringBuilder();
     extra.append("\n\n【本轮用户选择的 Skill】\n");
     extra.append("name: ").append(selected.name()).append("\n");
     if (selected.description() != null) {
      extra.append("description: ").append(selected.description()).append("\n");
     }
     extra.append("\n").append(selected.content());
     dynamicSystemPrompt = dynamicSystemPrompt + extra;
    }
   } catch (LoomAgentRuntimeException ex) {
    log.warn("selectedSkillName 解析失败: name={}, user={}, msg={}",
            chatRequestRecord.selectedSkillName(), username, ex.getMessage());
   }
  }

  // Prepare document content if files are attached (appended to dynamic system prompt)
  if (chatRequestRecord.fileIds() != null && !chatRequestRecord.fileIds().isEmpty()) {
   StringBuilder extraText = new StringBuilder();
   for (String fileId : chatRequestRecord.fileIds()) {
    var fileRecord = file.getById(fileId, username);
    if (fileRecord == null) continue;
    if (isDocument(fileRecord.mimeType())) {
     if (extraText.isEmpty()) {
      extraText.append("以下是用户上传的文档的内容提取结果:");
     }
     try (InputStream in = file.getResourceById(fileId, username).getInputStream()) {
      String content = TikaUtils.TIKA.parseToString(in);
      extraText.append("\n\n--- ").append(fileRecord.fileName()).append(" ---\n\n").append(content);
     } catch (IOException | TikaException e) {
      log.error("Failed to parse document: {}", fileRecord.fileName(), e);
      extraText.append("\n\n--- ").append(fileRecord.fileName()).append(" ---\n\n文件无法解析: ").append(e.getMessage());
     }
    }
   }
   if (!extraText.isEmpty()) {
    extraText.append("\n\n以上是文档内容提取结果，请根据文档内容进行回答。");
    dynamicSystemPrompt = dynamicSystemPrompt + "\n\n" + extraText;
   }
  }

  ChatClient.ChatClientRequestSpec requestSpec = chatClient.prompt().system(dynamicSystemPrompt);

  // IEmbedTool 用 ToolCallbacks.from() 预生成 MethodToolCallback 数组
  // 再包 LoggingToolCallback，toolCallbacks(wrapped) 替代 tools(embedTools.toArray())。
  // 原因：之前 tools() 注册的 MethodToolCallback 走 Spring AI 默认 ObservationHandler 路径
  // （写 obs-* 前缀），Spring AI 1.1.7 DashScope 流式 chunk 让 onStart+onStop 各写一次 → 12 次真实
  // 工具调用 → 84 行 DB。统一用 LoggingToolCallback（write wrap-* + unique 约束）后
  // DB 行数 = 真实调用次数。
  //
  // M3 起加 RBAC + 用户勾选过滤（M4）：
  //  - role_auth = CapabilityService 给出的"该用户角色授权的 tool_xxx 集合"
  //  - user_pick = ChatRequestRecord 里前端勾选的 group_name（暂未实现字段，null = 信任角色授权全集）
  //  - visible = role_auth ∩ user_pick（user_pick 为空时取 role_auth）
  //  - bean.id 是 "tool_" + @ToolGroup value；过滤时 @ToolGroup("file") → group_name = "tool_file"
  //  - 没有 role 授权 → visibleTools 为空 → wrappedEmbedTools 为空 → LLM 看不到任何 tool
  java.util.Set<String> visibleToolGroups = capabilityService.allowedCapabilityIdsFor(
          username,
          chatRequestRecord.enabledToolGroups() == null || chatRequestRecord.enabledToolGroups().isEmpty()
                  ? new java.util.HashSet<>(capabilityService.visibleToolGroupsFor(username))  // 旧路径:不传 enabledToolGroups 则用角色全集
                  : new java.util.HashSet<>(chatRequestRecord.enabledToolGroups())  // 新路径:∩ user_pick
  );
  log.debug("DefaultChat username={} visibleToolGroups={}", username, visibleToolGroups);
  // 2026-09-10 起走 CapabilityService 共享 helper(spec §2.2,语义逐字等价:
  // 未标 @ToolGroup 的 bean 放行(兼容老实现)+ 不在 visibleToolGroups 的 group 剔除)。
  java.util.List<IEmbedTool> filteredEmbedTools =
          capabilityService.filterEmbedToolsByCapabilityIds(embedTools, visibleToolGroups);

  ToolCallback[] embedToolCallbacks = cn.wubo.spring.ai.loom.agent.tool.ToolCallbacks.from(filteredEmbedTools.toArray());
  ToolCallback[] wrappedEmbedTools = new ToolCallback[embedToolCallbacks.length];
  for (int i = 0; i < embedToolCallbacks.length; i++) {
   wrappedEmbedTools[i] = new cn.wubo.spring.ai.loom.agent.tool.LoggingToolCallback(
           embedToolCallbacks[i], conversationId, username, toolCallLogRepository);
  }

  if (chatRequestRecord.fileIds() != null && !chatRequestRecord.fileIds().isEmpty()) {
   requestSpec.user(u -> {
    u.text(chatRequestRecord.message());
    for (String fileId : chatRequestRecord.fileIds()) {
     try {
      var fileRecord = file.getById(fileId, username);
      if (fileRecord == null) continue;
      if (isImage(fileRecord.mimeType())) {
       u.media(MimeTypeUtils.IMAGE_JPEG, file.getResourceById(fileId, username));
      }
     } catch (Exception e) {
      log.error("Failed to add media", e);
     }
    }
   }).toolCallbacks(wrappedEmbedTools);
  } else {
   requestSpec.user(chatRequestRecord.message()).toolCallbacks(wrappedEmbedTools);
  }
  Map<String, Object> props = new HashMap<>();
  props.put("username", username);
  // 注入会话 id,让 sub-task / schedule 这类工具知道这次调用属于哪个会话
  // (用于 ChatMemory 命名空间 + 删除历史时的清理)。ISubTaskTool/IScheduleTool
  // 通过 toolContext.getContext().get("parentConversationId") 读取。
  props.put("parentConversationId", conversationId);
  // 注入用户选中的知识库 ID 列表，让 IKnowledgeTool 可以过滤
  // toolContext 不允许 null 值（Spring AI 断言），前端未选知识库时发 null —— 缺省即“不过滤”，与工具侧读取语义一致
  if (chatRequestRecord.enabledKnowledgeIds() != null) {
   props.put("enabledKnowledgeIds", chatRequestRecord.enabledKnowledgeIds());
  }
  String scheme = request.getScheme(); // http 或 https
  String serverName = request.getServerName(); // localhost 或 IP
  int serverPort = request.getServerPort(); // 8080
  props.put("baseUrl", scheme + "://" + serverName + ":" + serverPort);
  // D-3(Task 8/R21):StreamRunContext 先于此读取一次,既进 toolContext(askUser 阻塞
  // 等待期间 pauseClock/resumeClock 使 runTimeout 只计活跃时长,人工等待不计 —— toolContext
  // 禁 null 值,仅上下文在场时注入;子任务链自建 props 不含此键,不暂停行为不变),
  // 也供下方 advisor param 使用(SseController → request attribute → 同一 ctx 引用)。
  Object streamRunContext = request.getAttribute(StreamRunContext.CONTEXT_KEY);
  if (streamRunContext instanceof StreamRunContext runCtx) {
   props.put(StreamRunContext.CONTEXT_KEY, runCtx);
  }
  requestSpec.toolContext(props);

  requestSpec.advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, conversationId));

  // token 用量落库:必须在 advisor 链里捕获 —— SseController 订阅的原始 chunk 流
  // 每帧 usage 都是 DefaultUsage(0,0,0)(实测探针证实),真正的 usage 只在流终止后的
  // 聚合响应里。ChatUsageRecordingAdvisor 用 ChatClientMessageAggregator 拿到它。
  requestSpec.advisors(new cn.wubo.spring.ai.loom.agent.token.ChatUsageRecordingAdvisor(
          chatUsageService, conversationId, username, 100));

  // agentic loop advisor(spec 2026-11-21 Task 5 挂载 / Task 6 接线+R15):逐请求挂载
  // (LoomAgenticLoopAdvisor javadoc A5 钉死:绝不可做成 defaultAdvisor/共享 bean ——
  // 子任务复用同一 ChatClient bean,defaultAdvisor 会被子任务链继承)。它 implements
  // ToolAdvisor → 抑制 Spring AI auto-register 的默认 ToolCallingAdvisor,主链恰好一个
  // tool advisor(S1,回归锁 LoomAgenticLoopAdvisorNoOpTest)。
  // R15:显式注入客户端级 ObservationRegistry 的 ToolCallingManager —— per-request
  // builder().build() 默认 manager 绑 NOOP,不注入则工具 Micrometer span 静默降级
  // (auto-register 模板 DefaultChatClientBuilder:105-106 携带的 observationRegistry 随
  // S1 抑制一同失效)。
  requestSpec.advisors(LoomAgenticLoopAdvisor.builder()
      .toolCallingManager(org.springframework.ai.model.tool.ToolCallingManager.builder()
          .observationRegistry(observationRegistry)
          .build())
      // Task 7(G6/D-3):护栏阈值取绑定配置(消费方 yml spring.ai.loom.agent.loop.* 可配,
      // 默认 10/1800 与 LoopProperty 一致)。
      .maxContinuations(properties.getLoop().getMaxContinuations())
      .runTimeoutSeconds(properties.getLoop().getRunTimeoutSeconds())
      // Task 9(S4):steering 注入审计接线 —— 仓储 + 本请求归属逐请求传入
      // (advisor 本身 per-request,seq 计数器随实例 per-run 重启)。仓储缺省
      // null(旧直连构造/未装配)= 审计关闭,注入行为与 S4 前逐字节一致。
      .steeringAudit(steeringAuditRepository, conversationId, username)
      // 2026-12-05:中间轮文本增量落库 —— 带 tool_calls 的轮文本 chat memory 装不下,
      // 与该迭代 ASSISTANT 行同一时间戳落 loom_chat_round,回放拼回正文。仓储缺省 null = 不落。
      .roundTexts(chatRoundRepository, conversationId)
      .build());
  // StreamRunContext 经 SSE lambda → request attribute → advisor context 传递(Task 6 接线:
  // SseController 在调 chat.stream() 前 request.setAttribute(CONTEXT_KEY, ctx);
  // R14:advisor param 进 ChatClientRequest.context(ConcurrentHashMap),终端
  // ChatModel*Advisor 以 Map.copyOf(request.context()) 建响应 context →
  // LoomMemoryAdvisor.after() 与 doFinalizeLoop* 读到同一 ctx 引用)。
  // Task 8:同一引用另经上方 toolContext 注入(askUser D-3 时钟),ctx 读取已提前。
  if (streamRunContext instanceof StreamRunContext ctx) {
    requestSpec.advisors(a -> a.param(StreamRunContext.CONTEXT_KEY, ctx));
  }

  ToolCallbackProvider toolCallbackProvider = mcp.getVisibleToolCallbackProvider(username, chatRequestRecord.mcps());

  if (toolCallbackProvider != null) {
   // ：包每个 ToolCallback 写 loom_tool_call_log（Plan D ObservationHandler
   // 在 Spring AI 1.1.7 onStop 不触发，Plan A 直接包 callback 稳定）
   ToolCallback[] original = toolCallbackProvider.getToolCallbacks();
   ToolCallback[] wrapped = new ToolCallback[original.length];
   for (int i = 0; i < original.length; i++) {
    wrapped[i] = new cn.wubo.spring.ai.loom.agent.tool.LoggingToolCallback(
            original[i], conversationId, username, toolCallLogRepository);
   }
   requestSpec.toolCallbacks(wrapped);
  }

  return requestSpec.stream().chatResponse()
          .onErrorResume(err -> reactor.core.publisher.Flux.just(toErrorResponse(err)));
 }

 /**
  * 把上游 AI 调用失败映射为单条 ChatResponse，让前端以「助手气泡」展示可读错误，
  * 避免 SseController 直接 completeWithError 后浏览器只看到模糊的 HTTP 500。
  */
 private org.springframework.ai.chat.model.ChatResponse toErrorResponse(Throwable err) {
  String msg = friendlyMessage(err);
  log.warn("聊天上游失败，转为可读错误返回前端：{}", msg, err);
  org.springframework.ai.chat.model.Generation gen =
          new org.springframework.ai.chat.model.Generation(new org.springframework.ai.chat.messages.AssistantMessage(msg));
  return new org.springframework.ai.chat.model.ChatResponse(java.util.List.of(gen));
 }

 private String friendlyMessage(Throwable err) {
  Throwable t = err;
  while (t != null) {
   String name = t.getClass().getSimpleName();
   String message = t.getMessage();
   if (message != null && (message.contains("Arrearage") || message.contains("账户欠费") || message.contains("overdue"))) {
    return "模型服务暂不可用（账户欠费），请联系管理员充值后重试。";
   }
   if (name.contains("NonTransientAiException") && message != null && (message.contains("400") || message.contains("Bad Request"))) {
    return "上游模型服务拒绝了请求（" + abbr(message) + "），请调整消息后重试。";
   }
   if (name.contains("WebClientRequestException") || message != null && message.contains("Connection reset")) {
    return "网络异常连接被重置，请稍后重试。";
   }
   if (name.contains("ResourceAccessException") || (message != null && message.contains("Connection refused"))) {
    return "无法连接模型服务，请检查网络或稍后重试。";
   }
   // 流截断(2026-10-01 复盘):Spring AI 流聚合器在 LLM 启动 tool_use 块后被截断(上游超时 /
   // max_completion_tokens 命中 / 代理 idle close 等),累积的 tool_use input_json 字符串不完整;
   // 聚合器仍尝试 jsonToMap → Jackson 在字符串字面量中间碰 EOF →
   // JsonEOFException("Unexpected end-of-input: was expecting closing quote for a string value")。
   // 旧文案标注"Spring AI 1.1.8",实测 2026-10-01 MiniMax-M3 + thinking + tool_use + 追问修正场景
   // 在 Spring AI 2.0.1 仍触发 — 2.0+ 没根治,只是减少概率。"升级 Spring AI 2.0+" 建议过期。
   // 修复路径:1) 直接重发(单次偶发);2) 调大 max_completion_tokens 让 LLM 在 token 上限内闭合 tool_use。
   // 当前默认 OpenAI SDK,yml key 为 spring.ai.openai.chat.options.max-completion-tokens;
   // 切回 Anthropic SDK 用 spring.ai.anthropic.chat.options.max-tokens(值同样建议 32768+)。
   if (name.contains("JsonEOFException")
       || (message != null && message.contains("Unexpected end-of-input"))) {
    return "模型响应流被中途截断(Spring AI 流聚合器在 tool_use JSON 未完整到达时尝试解析触发)。"
        + "建议:1) 直接重发该对话(单次偶发可恢复);"
        + "2) 联系管理员调大 max_completion_tokens:"
        + " OpenAI 路径 spring.ai.openai.chat.options.max-completion-tokens;"
        + " Anthropic 路径 spring.ai.anthropic.chat.options.max-tokens(值建议 32768+)。";
   }
   t = t.getCause();
  }
  String name = err.getClass().getSimpleName();
  return "聊天服务异常（" + (name != null && !name.isBlank() ? name : "Unknown") + "），请稍后重试。";
 }

 private String abbr(String s) {
  if (s == null) return "";
  String oneLine = s.replace('\n', ' ').trim();
  return oneLine.length() > 120 ? oneLine.substring(0, 120) + "…" : oneLine;
 }

 @Override
 public String buildDynamicSystemPrompt(String username, List<String> enabledKnowledgeIds) {
  StringBuilder sb = new StringBuilder();

  // Base system prompt from properties (极简: 角色定义)
  sb.append(properties.getDefaultSystem());

  // 【平台能力】— 产品级能力摘要,让模型在用户问"你有什么功能"时能准确自述。
  // - UI 段:对所有登录用户一致;知识空间行跟随 rag.enabled(关闭的部署不承诺)
  // - RBAC 工具段:按 visibleToolGroupsFor(username) 动态生成,与本次会话真实
  //   下发的 tool callback filter 严格一致 —— 未授权的能力绝不向用户承诺
  // - 独立于 defaultSystem(消费方 persona 定制点):覆盖 defaultSystem 不丢平台自述
  sb.append("\n\n【平台能力】\n");
  sb.append("• 多轮流式对话，支持上传图片/文档附件（含画板手绘导出的 PNG）\n");
  sb.append("• 画板：手绘界面草图 / 示意图，作为聊天附件发送\n");
  if (properties.getRag() == null || properties.getRag().isEnabled()) {
   sb.append("• 知识空间：上传管理知识库，会话中启用检索增强\n");
  }
  sb.append("• 技能市场：浏览 / 提交 / 拉取 Prompt 技能\n");
  sb.append("• 子任务与定时任务：委派后台执行、按计划自动运行\n");
  sb.append("• 文件管理：预览 / 下载 / 删除上传与工具产生的文件\n");
  sb.append("• 交互式提问：在聊天中弹出选项卡片，一问一答澄清关键决策\n");
  // Task 7(spec 2026-11-21 §5.2):steering 引导句 —— 运行中用户补充的消息经 inbox 在
  // 下一迭代边界注入为 USER 行(A4),模型须优先回应。措辞由 Task 15 契约测试锁定。
  sb.append("• 运行中补充：运行中用户补充的消息具有最高优先级,先回应补充再继续原任务\n");
  java.util.Set<String> visibleToolGroups = capabilityService.visibleToolGroupsFor(username);
  if (visibleToolGroups.contains("tool_git")) {
   sb.append("• Git 仓库管理：clone / commit / push / 分支等仓库操作\n");
  }
  if (visibleToolGroups.contains("tool_maven")) {
   sb.append("• Maven 构建：编译 / 打包 / 测试 / 依赖树\n");
  }
  if (visibleToolGroups.contains("tool_compile")) {
   sb.append("• 端到端编译部署：构建 → Docker 镜像 → 容器启动 → 健康检查\n");
  }
  if (visibleToolGroups.contains("tool_render")) {
   sb.append("• HTML 渲染截图：把单页 HTML 渲染成界面原型图\n");
  }
  sb.append("\n当用户询问你有哪些功能时，基于本提示中列出的真实能力（含下方【技能】【知识库】清单）回答；未列出的能力不要提及。");

  // 【提问与澄清】— askUser 是 universal 工具(defaultGranted=true,主聊天流恒在),
  // 故静态注入,对齐 Claude Code "AskUserQuestion 工具可用即注入 system prompt 引导
  // 片段"机制。三层引导共同提升触发率(2026-09-20 触发率优化):
  // 1) 正向场景枚举(研究结论: 模型能感知歧义但很少行动,需显式协议)
  // 2) 澄清模式循环指令(用户"一问一答"要求从普通 user message 升格为系统级协议)
  // 3) few-shot 轨迹(LangChain 实验: 示例是提升工具调用率最强杠杆,对 qwen 系尤甚)
  // 措辞契约由 AskUserGuidanceContractTest 锁定。
  sb.append("\n\n【提问与澄清】\n");
  sb.append("你可以调用 askUser 工具在聊天流中弹出选项卡片向用户提问，用户点选后你会收到答案并继续任务。\n");
  sb.append("触发时机（优先提问而不是猜测）：\n");
  sb.append("1. 请求含糊或缺少关键信息（目标、范围、技术选型、风格、部署方式等），不同假设会导致明显不同的结果\n");
  sb.append("2. 存在多个可行方案，选择会影响用户后续工作\n");
  sb.append("3. 用户要求“澄清”“一问一答”“先确认再做”——必须进入澄清模式：每次只问一个问题，收到答案后重新评估是否还有疑问，持续调用 askUser 逐轮提问，直到没有疑问才开始执行\n");
  sb.append("护栏：澄清模式连续提问不超过 5 个；仍有疑问时，把剩余疑问合并为一问，或基于最合理假设继续并向用户说明假设。命名、格式等常规细节自行决定，不要打扰用户。\n");
  sb.append("选项约定：2-4 个选项，把你推荐的放第一位并在 label 后标注“(推荐)”。\n");
  sb.append("示例（澄清模式）：\n");
  sb.append("用户：帮我写一个部署脚本，用一问一答的方式澄清，直到你认为没有问题为止\n");
  sb.append("→ 调用 askUser（问：部署什么类型的项目？选项：Spring Boot(推荐) / Node / Python）→ 用户答“Spring Boot”\n");
  sb.append("→ 仍有疑问，再调用 askUser（问：部署到什么环境？选项：Docker 容器(推荐) / 裸机 jar / K8s）→ 用户答“Docker 容器”\n");
  sb.append("→ 没有关键疑问了，开始编写脚本，不再提问\n");

  // 【任务分段执行】— 引导 LLM 主动把长 reasoning 风险任务拆给 start_sub_task,避免主对话
  // 流被截断后 JsonEOFException(spec § 5.1;契约由 DefaultChatSubTaskGuidanceContractTest 锁定)。
  // 结构对齐【提问与澄清】段(正向场景枚举 + 触发协议 + few-shot 轨迹 + 护栏),复用 askUser
  // 触发率优化的三层引导范式(2026-09-20 askUser 验证有效)。
  sb.append("\n\n【任务分段执行】\n");
  sb.append("单次主对话的流式输出长度有上限（默认 max_completion_tokens=16384 时\n");
  sb.append("thinking 占用后留给 tool_use JSON 的 token 不到 8K）。当你判断一个任务超出单次主对话的\n");
  sb.append("能力边界时，应主动调 start_sub_task(prompt, systemContext)把它拆出去异步执行，避免\n");
  sb.append("主对话 reasoning 撞上限导致流截断（症状：聊天最终弹\"工具响应流被中途截断\"，工具\n");
  sb.append("调用被强制中断）。\n");
  sb.append("\n");
  sb.append("必须主动拆的 4 类场景：\n");
  sb.append("1. 大型代码/HTML 生成：单次要写出超过 200 行的完整文件（HTML 原型、SQL 脚本、复杂配置）\n");
  sb.append("2. 多工具链调用：一次任务里需要顺序或并行调多个工具\n");
  sb.append("   （writeFile → renderHtmlFile → 桥接 fileId → 拼装 markdown 链接）\n");
  sb.append("3. 长 reasoning 风险：用户需求模糊、需先枚举可能方案再收敛\n");
  sb.append("   （视觉风格选型、方案权衡、数据建模字段确认）\n");
  sb.append("4. 大文件写入/编辑：整文件替换、超 5K 字符单 patch、整段重写\n");
  sb.append("\n");
  sb.append("触发协议（拆之前先评估）：\n");
  sb.append("1. 估算任务是否含 ≥3 个独立子目标（如 4 张表 = 4 个独立 HTML 生成）\n");
  sb.append("2. 是 → 第一步先调 start_sub_task，每个子目标一个独立 prompt\n");
  sb.append("3. 子任务在 loomSubTaskExecutor 池异步执行，子任务完成会自动回流结果\n");
  sb.append("4. 主对话做收口/汇总，不重复执行子任务的实际工作\n");
  sb.append("护栏：能 1 步完成的任务不要拆；子任务总数 ≤ 5（与 askUser 5-ask 护栏对齐）。\n");
  sb.append("\n");
  sb.append("示例（任务分段）：\n");
  sb.append("用户：帮我写一个四张表的 CRUD 维护页面原型 HTML（工厂/产线/工序/产品工序关系），下载为图片\n");
  sb.append("→ 主对话先评估：4 张表 + 多工具链调用 + 需生成大型 HTML（命中场景 1、2）→ 第一步先\n");
  sb.append("   start_sub_task(prompt=\"生成工厂表 HTML（含查询区、表格、分页；Ant Design 风格；\n");
  sb.append("   列：工厂编码/工厂名称/删除标识）\", systemContext=\"Ant Design 蓝白风格，标签化展示删除标识\")\n");
  sb.append("→ start_sub_task(prompt=\"生成产线表 HTML（含查询区、表格、分页；Ant Design 风格；\n");
  sb.append("   列：工厂编码/工厂名称/产线编码/产线名称/删除标识）\", systemContext=\"同上风格，列增 2\")\n");
  sb.append("→ start_sub_task(prompt=\"生成工序表 HTML（含查询区、表格、分页；Ant Design 风格；\n");
  sb.append("   列：工厂编码/工厂名称/产线编码/产线名称/工序顺序号/工序编码/工序名称/\n");
  sb.append("   工序类型（自制/外委）/删除标识）\", systemContext=\"同上风格，列增 4\")\n");
  sb.append("→ start_sub_task(prompt=\"生成产品工序关系表 HTML（含查询区、表格、分页；Ant Design 风格；\n");
  sb.append("   列：工厂编码/工厂名称/产线编码/产线名称/工序顺序号/工序编码/工序名称/\n");
  sb.append("   工序类型（自制/外委）/产品编码/产品名称/删除标识）\", systemContext=\"同上风格，列增 2\")\n");
  sb.append("→ 四个 start_sub_task 完成，主对话拿到 4 段 HTML 片段，用 JS 渲染引擎或模板拼接合并，\n");
  sb.append("   调用 renderHtmlFile(...) 把拼好的 HTML 渲染成图片，返回预览+下载链接给用户\n");
  sb.append("→ 重要约束：每个 start_sub_task 只生成 1 张表的 HTML（约 150-200 行 CSS + 结构 + JS 数据 + 表头），\n");
  sb.append("   不要在单子任务里塞多张表；Qwen 等模型对短输出响应快、长输出易卡住或超时\n");

  // 动态拼装可用能力 + 对应使用说明
  // - skills: 列技能 + 调 getSkill 的说明
  // - knowledge bases: 列用户启用的 KB + 调 searchKnowledge 的说明
  // - tools (MCP): 不列 — Spring AI 通过 mcp.tools() 自动暴露 schema 给 LLM

  // Inject skill summary — 全量注入，与【知识库】段一致不再截断。
  // 详见 DefaultSkillTool 顶部 javadoc：system prompt 即权威列表，LLM 直接基于 prompt 决策。
  List<SkillRecord> skills = skillStorage.list(username).stream()
          .filter(SkillRecord::load)
          .toList();

  boolean hasSkills = !skills.isEmpty();
  boolean hasKbs = enabledKnowledgeIds != null && !enabledKnowledgeIds.isEmpty();
  boolean hasAny = hasSkills || hasKbs;
  if (hasAny) {
   sb.append("\n\n以下是你当前可用的能力：");
  }

  if (hasSkills) {
   sb.append("\n\n【技能】（共 ").append(skills.size()).append(" 个）\n");

   for (SkillRecord skill : skills) {
    sb.append("• ").append(skill.name()).append(" - ").append(skill.description()).append("\n");
   }
   sb.append("\n当用户意图匹配某项技能时，调用 @getSkill 获取详细执行指南。");
  }

  // Inject knowledge base summary - only show user-selected KBs with their IDs
  if (hasKbs) {
   List<KnowledgeRecord> userKbs = knowledge.list(username);
   List<KnowledgeRecord> enabledKbs = userKbs.stream()
           .filter(kb -> enabledKnowledgeIds.contains(kb.id()))
           .toList();
   if (!enabledKbs.isEmpty()) {
    sb.append("\n\n【知识库】（用户已启用 ").append(enabledKbs.size()).append(" 个）\n");
    enabledKbs.forEach(kb ->
            sb.append("• ").append(kb.name())
                    .append("（ID=").append(kb.id()).append("）\n")
                    .append(" 描述：").append(kb.description()).append("\n"));
    sb.append("\n当用户问题涉及上方【知识库】中列出的知识库时，调用 @searchKnowledge 检索相关信息（knowledgeId 使用列出的 ID）。");
   }
  }

  // 兜底说明: 用户未配置任何能力时直接默认行为
  if (!hasAny) {
   sb.append("\n\n当前用户未配置技能 / 知识库 / MCP 工具。直接基于通用知识回答。");
  } else {
   sb.append("\n\n都不匹配时，直接基于通用知识回答。");
  }

  return sb.toString();
 }

 private boolean isImage(String mimeType) {
  if (mimeType == null) {
   return false;
  }
  return mimeType.startsWith("image/");
 }

 private boolean isDocument(String mimeType) {
  if (mimeType == null) {
   return false;
  }
  return mimeType.equals("application/pdf") ||
          mimeType.equals("application/vnd.openxmlformats-officedocument.wordprocessingml.document") ||
          mimeType.equals("application/vnd.openxmlformats-officedocument.presentationml.presentation") ||
          mimeType.equals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet") ||
          mimeType.equals("text/markdown") ||
          mimeType.equals("text/plain") ||
          mimeType.equals("application/msword") ||
          mimeType.equals("application/vnd.ms-powerpoint") ||
          mimeType.equals("application/vnd.ms-excel") ||
          mimeType.equals("text/html") ||
          mimeType.equals("text/csv") ||
          mimeType.equals("text/xml") ||
          mimeType.equals("application/rtf") ||
          mimeType.equals("text/rtf");
 }
}
