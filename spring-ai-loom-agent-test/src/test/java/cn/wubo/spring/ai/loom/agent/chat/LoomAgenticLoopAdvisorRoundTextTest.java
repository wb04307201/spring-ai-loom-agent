package cn.wubo.spring.ai.loom.agent.chat;

import cn.wubo.spring.ai.loom.agent.model.ChatRoundRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.lang.Nullable;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 中间轮文本增量落库（{@code loom_chat_round}）的回归锁 —— 2026-12-05 回放与实时同构。
 *
 * <p><b>缺陷背景</b>：带 tool_calls 的模型轮会先输出一句说明（"我先调用 listAllowedDirectories…"），
 * 实时把所有轮文本拼进同一段正文；chat memory 每迭代只写一行 ASSISTANT = 末轮文本
 * （{@code finalizeIteration}），中间轮文本既不进 memory 也不进任何表 ⇒ 回放只剩末轮。
 *
 * <p><b>契约</b>：中间轮文本在 {@code doGetNextInstructionsForToolCall[Stream]}（每个带
 * tool_calls 的轮结束时调用一次，入参是该轮聚合响应）缓冲进 advisor 实例；
 * {@code finalizeIteration} 写 ASSISTANT 行时给消息带上显式时间戳 {@code CONVERSATION_TS = T}
 * （{@code JdbcChatMemoryRepository} 尊重该 metadata），并把缓冲文本以同一个 T 落
 * {@code loom_chat_round} —— 读侧按 {@code timestamp = assistant_ts} 等值关联。
 *
 * <p>末轮文本<b>不</b>进增量表（chat memory 已有，不重复）；没有 ASSISTANT 行的迭代
 * （generations 缺失）不落增量行（无锚可挂）；仓储写失败只降级日志，不掐聊天流。
 */
@DisplayName("中间轮文本按 ASSISTANT 行时间戳落 loom_chat_round")
class LoomAgenticLoopAdvisorRoundTextTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String CONV = "conv-round";

    private record Save(String convId, Instant assistantTs, List<String> texts) {
    }

    private static final class FakeRoundRepo implements ILoomChatRoundRepository {
        final List<Save> saves = new ArrayList<>();
        boolean fail = false;

        @Override
        public void saveAll(String conversationId, Instant assistantTs, List<String> contents) {
            if (fail) {
                throw new IllegalStateException("db down");
            }
            saves.add(new Save(conversationId, assistantTs, List.copyOf(contents)));
        }

        @Override
        public List<ChatRoundRow> findByConversationId(String conversationId) {
            return List.of();
        }

        @Override
        public int deleteByConversation(String conversationId) {
            return 0;
        }
    }

    // ==================== 钩子级 ====================

    @Test
    @DisplayName("中间轮文本按 ASSISTANT 行时间戳落库;ASSISTANT 行文本仍只有末轮(不重复)")
    void intermediate_round_texts_saved_against_assistant_row_timestamp() {
        List<Message> rows = new ArrayList<>();
        FakeRoundRepo repo = new FakeRoundRepo();
        StreamRunContext ctx = ctx(capturingWriter(rows));
        LoomAgenticLoopAdvisor advisor = LoomAgenticLoopAdvisor.builder().roundTexts(repo, CONV).build();

        advisor.doGetNextInstructionsForToolCallStream(requestWith(ctx), responseWith(ctx, "我先调用 A。"), toolResult());
        advisor.doGetNextInstructionsForToolCallStream(requestWith(ctx), responseWith(ctx, "再调用 B。"), toolResult());
        advisor.doFinalizeLoop(responseWith(ctx, "完成。"), mock(CallAdvisorChain.class));

        assertThat(rows).hasSize(1);
        AssistantMessage row = (AssistantMessage) rows.get(0);
        assertThat(row.getText()).as("chat memory 仍只存末轮文本(不重复)").isEqualTo("完成。");
        Instant rowTs = (Instant) row.getMetadata().get(JdbcChatMemoryRepository.CONVERSATION_TS);
        assertThat(rowTs).as("ASSISTANT 行带显式时间戳,供读侧等值关联").isNotNull();
        assertThat(rowTs.getNano() % 1000).as("时间戳截断到微秒(与 TIMESTAMP(6) 列精度一致)").isZero();
        assertThat(repo.saves)
                .as("两条中间轮文本按轮序挂在该 ASSISTANT 行的时间戳上")
                .containsExactly(new Save(CONV, rowTs, List.of("我先调用 A。", "再调用 B。")));
        assertThat(ctx.perIterationMode()).isTrue();
    }

    @Test
    @DisplayName("无中间轮文本(纯问答 / 工具轮 content 为空)→ 零增量行,行为与改造前一致")
    void no_intermediate_text_writes_no_rows() {
        List<Message> rows = new ArrayList<>();
        FakeRoundRepo repo = new FakeRoundRepo();
        StreamRunContext ctx = ctx(capturingWriter(rows));
        LoomAgenticLoopAdvisor advisor = LoomAgenticLoopAdvisor.builder().roundTexts(repo, CONV).build();

        // Qwen/DashScope 的工具轮 content 为空 / 纯空白 → 不缓冲
        advisor.doGetNextInstructionsForToolCallStream(requestWith(ctx), responseWith(ctx, ""), toolResult());
        advisor.doGetNextInstructionsForToolCallStream(requestWith(ctx), responseWith(ctx, "   \n"), toolResult());
        advisor.doFinalizeLoop(responseWith(ctx, "完成。"), mock(CallAdvisorChain.class));

        assertThat(rows).extracting(Message::getText).containsExactly("完成。");
        assertThat(repo.saves).isEmpty();
    }

    @Test
    @DisplayName("迭代没有 ASSISTANT 行(generations 缺失)→ 不落增量行,且缓冲不残留到下一迭代")
    void no_assistant_row_discards_buffered_texts() {
        List<Message> rows = new ArrayList<>();
        FakeRoundRepo repo = new FakeRoundRepo();
        StreamRunContext ctx = ctx(capturingWriter(rows));
        LoomAgenticLoopAdvisor advisor = LoomAgenticLoopAdvisor.builder().roundTexts(repo, CONV).build();

        advisor.doGetNextInstructionsForToolCallStream(requestWith(ctx), responseWith(ctx, "我先调用 A。"), toolResult());
        advisor.doFinalizeLoop(ChatClientResponse.builder()
                .context(Map.of(StreamRunContext.CONTEXT_KEY, ctx))
                .build(), mock(CallAdvisorChain.class));

        assertThat(rows).as("generations 缺失 → 无 ASSISTANT 行").isEmpty();
        assertThat(repo.saves).as("无锚可挂 → 不落增量行").isEmpty();

        // 下一迭代不得带上上一迭代的残留
        advisor.doFinalizeLoop(responseWith(ctx, "完成。"), mock(CallAdvisorChain.class));
        assertThat(repo.saves).isEmpty();
        assertThat(rows).extracting(Message::getText).containsExactly("完成。");
    }

    @Test
    @DisplayName("ctx 缺席(子任务 / legacy 路径)→ 纯 super,零缓冲零落库")
    void ctx_absent_is_pure_super() {
        FakeRoundRepo repo = new FakeRoundRepo();
        LoomAgenticLoopAdvisor advisor = LoomAgenticLoopAdvisor.builder().roundTexts(repo, CONV).build();

        advisor.doGetNextInstructionsForToolCallStream(requestWith(null), responseWith(null, "我先调用 A。"), toolResult());
        advisor.doFinalizeLoop(responseWith(null, "完成。"), mock(CallAdvisorChain.class));

        assertThat(repo.saves).isEmpty();
    }

    @Test
    @DisplayName("增量仓储写失败只降级:ASSISTANT 行与 perIterationMode 不受影响,收口不抛")
    void repo_failure_does_not_break_finalize() {
        List<Message> rows = new ArrayList<>();
        FakeRoundRepo repo = new FakeRoundRepo();
        repo.fail = true;
        StreamRunContext ctx = ctx(capturingWriter(rows));
        LoomAgenticLoopAdvisor advisor = LoomAgenticLoopAdvisor.builder().roundTexts(repo, CONV).build();

        advisor.doGetNextInstructionsForToolCallStream(requestWith(ctx), responseWith(ctx, "我先调用 A。"), toolResult());
        assertThatCode(() -> advisor.doFinalizeLoop(responseWith(ctx, "完成。"), mock(CallAdvisorChain.class)))
                .doesNotThrowAnyException();

        assertThat(rows).extracting(Message::getText).containsExactly("完成。");
        assertThat(ctx.perIterationMode()).isTrue();
    }

    @Test
    @DisplayName("仓储未接线(消费方未装配 / 旧直连)→ 收口照常,零 NPE")
    void repo_not_wired_keeps_behavior() {
        List<Message> rows = new ArrayList<>();
        StreamRunContext ctx = ctx(capturingWriter(rows));
        LoomAgenticLoopAdvisor advisor = LoomAgenticLoopAdvisor.builder().build();

        advisor.doGetNextInstructionsForToolCallStream(requestWith(ctx), responseWith(ctx, "我先调用 A。"), toolResult());
        assertThatCode(() -> advisor.doFinalizeLoop(responseWith(ctx, "完成。"), mock(CallAdvisorChain.class)))
                .doesNotThrowAnyException();
        assertThat(rows).extracting(Message::getText).containsExactly("完成。");
    }

    // ==================== 真流式链 ====================

    @Test
    @DisplayName("真 DefaultChatClient 流式链:两个工具轮的文本各缓冲一次(取该轮聚合响应),末轮进 memory")
    void real_stream_chain_buffers_tool_round_text() {
        List<Message> rows = new ArrayList<>();
        FakeRoundRepo repo = new FakeRoundRepo();
        StreamRunContext ctx = ctx(capturingWriter(rows));
        ToolCallingManager manager = mock(ToolCallingManager.class);
        when(manager.executeToolCalls(any(Prompt.class), any(ChatResponse.class)))
                .thenReturn(ToolExecutionResult.builder()
                        .conversationHistory(List.of(ToolResponseMessage.builder()
                                .responses(List.of(new ToolResponseMessage.ToolResponse("call-x", "listDirectory", "ok")))
                                .build()))
                        .build());
        LoomAgenticLoopAdvisor advisor = LoomAgenticLoopAdvisor.builder()
                .toolCallingManager(manager)
                .roundTexts(repo, CONV)
                .build();

        ChatClient client = ChatClient.builder(new TwoToolRoundsStreamModel()).build();
        List<String> content = client.prompt().user("hi")
                .advisors(new LoomMemoryAdvisor(new RecordingMemory()))
                .advisors(advisor)
                .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, CONV))
                .advisors(a -> a.param(StreamRunContext.CONTEXT_KEY, ctx))
                .stream().content().collectList().block(TIMEOUT);

        assertThat(String.join("", content)).as("实时正文 = 三轮文本直接拼接")
                .isEqualTo("我先调用 A。再调用 B。完成。");
        assertThat(rows).extracting(Message::getText).containsExactly("完成。");
        Instant rowTs = (Instant) rows.get(0).getMetadata().get(JdbcChatMemoryRepository.CONVERSATION_TS);
        assertThat(repo.saves)
                .as("工具轮文本各缓冲一次(逐 chunk 累加会得到同样文本,但轮数错位时会重复)")
                .containsExactly(new Save(CONV, rowTs, List.of("我先调用 A。", "再调用 B。")));
    }

    // ==================== helpers ====================

    private static StreamRunContext ctx(MemoryWriter writer) {
        return new StreamRunContext(new SteeringInbox(), writer, text -> {
        }, s -> {
        }, i -> {
        }, () -> false);
    }

    private static MemoryWriter capturingWriter(List<Message> assistantRows) {
        return new MemoryWriter() {
            @Override
            public void writeUser(Message m) {
            }

            @Override
            public void writeAssistant(Message m) {
                assistantRows.add(m);
            }
        };
    }

    /** 带 ctx 的聚合响应(R14 传播形态:终端 advisor 以 request context 建响应 context)。 */
    private static ChatClientResponse responseWith(@Nullable StreamRunContext ctx, String text) {
        Map<String, Object> context = new HashMap<>();
        context.put(ChatMemory.CONVERSATION_ID, CONV);
        if (ctx != null) {
            context.put(StreamRunContext.CONTEXT_KEY, ctx);
        }
        return ChatClientResponse.builder()
                .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))))
                .context(context)
                .build();
    }

    private static ChatClientRequest requestWith(@Nullable StreamRunContext ctx) {
        Map<String, Object> context = new HashMap<>();
        context.put(ChatMemory.CONVERSATION_ID, CONV);
        if (ctx != null) {
            context.put(StreamRunContext.CONTEXT_KEY, ctx);
        }
        return ChatClientRequest.builder()
                .prompt(new Prompt(List.of(new UserMessage("hi")), ToolCallingChatOptions.builder().build()))
                .context(context)
                .build();
    }

    private static ToolExecutionResult toolResult() {
        return ToolExecutionResult.builder().conversationHistory(List.of()).build();
    }

    /**
     * 两轮带 tool_calls(各带一句说明)+ 一轮末轮文本的流式桩模型。
     *
     * <p>分块形态对齐真实 provider(OpenAI SDK):文本走<b>不带 tool_calls 的 chunk</b>,
     * tool_calls 只出现在该轮最后一个 chunk。Spring AI 2.1.0 的
     * {@code ToolCallingAdvisor.streamWithToolCallResponses} 末尾按
     * {@code isToolCallResponse} 过滤掉带 tool_calls 的 chunk —— 若把文本和 tool_calls
     * 塞进同一个 chunk,实时也收不到那句说明(测试桩失真,不是被测代码的问题)。
     */
    private static final class TwoToolRoundsStreamModel implements ChatModel {
        private final AtomicInteger round = new AtomicInteger();

        @Override
        public ChatResponse call(Prompt prompt) {
            return new ChatResponse(List.of(new Generation(new AssistantMessage("完成。"))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            int r = round.getAndIncrement();
            if (r == 0) {
                return Flux.just(textChunk("我先调用 A。"), toolCallChunk("call-1"));
            }
            if (r == 1) {
                return Flux.just(textChunk("再调用 B。"), toolCallChunk("call-2"));
            }
            return Flux.just(textChunk("完成。"));
        }

        @Override
        public ChatOptions getOptions() {
            return ToolCallingChatOptions.builder().build();
        }

        private static ChatResponse textChunk(String text) {
            return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
        }

        private static ChatResponse toolCallChunk(String callId) {
            return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                    .content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", "listDirectory", "{}")))
                    .build())));
        }
    }

    /** 记录型 ChatMemory(同 ReasoningPerIterationTest 惯例)。 */
    private static final class RecordingMemory implements ChatMemory {
        final List<Message> singleWrites = new ArrayList<>();

        @Override
        public void add(String conversationId, Message message) {
            singleWrites.add(message);
        }

        @Override
        public void add(String conversationId, List<Message> messages) {
            singleWrites.addAll(messages);
        }

        @Override
        public List<Message> get(String conversationId) {
            return List.of();
        }

        @Override
        public void clear(String conversationId) {
        }
    }
}
