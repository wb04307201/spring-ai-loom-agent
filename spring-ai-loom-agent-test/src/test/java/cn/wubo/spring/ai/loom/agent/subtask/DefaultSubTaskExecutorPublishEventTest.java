package cn.wubo.spring.ai.loom.agent.subtask;

import cn.wubo.spring.ai.loom.agent.capability.CapabilityService;
import cn.wubo.spring.ai.loom.agent.chat.SteeringInbox;
import cn.wubo.spring.ai.loom.agent.model.ChatResponseRecord;
import cn.wubo.spring.ai.loom.agent.model.SubTaskRequest;
import cn.wubo.spring.ai.loom.agent.model.SubTaskResult;
import cn.wubo.spring.ai.loom.agent.model.SubTaskStatus;
import cn.wubo.spring.ai.loom.agent.stream.SseEmitterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.MemoryAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 子任务生命周期 SSE 事件的 {@code prompt} 字段回归锁（2026-12-05 回放与实时同构）。
 *
 * <p><b>缺陷背景</b>：{@code publishEvent} 曾把 prompt 截到前 80 字再发。回放的 chip 数据来自
 * {@code loom_subtask_history}（完整 prompt），于是同一个子任务在实时里只显示前 80 字、
 * 回放里显示完整描述 —— 两边不一致。截断是实时侧的载荷限制，去掉后两边都是完整描述
 * （chip 行本身有 CSS 省略号，详情面板「任务描述」显示全文）。
 */
@DisplayName("子任务 SSE 事件带完整 prompt(不截断)")
class DefaultSubTaskExecutorPublishEventTest {

    private ExecutorService pool;
    private final List<ChatResponseRecord> sent = new ArrayList<>();

    @BeforeEach
    void setUp() {
        pool = Executors.newSingleThreadExecutor();
        sent.clear();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("RUNNING 与终态事件都原样带出长 prompt(> 80 字)")
    void published_event_carries_full_prompt() {
        String prompt = "你是技术架构评审员，只评估可行性与集成复杂度，重点回答 X/Y。" + "补充背景说明。".repeat(40);
        assertThat(prompt.length()).as("用例前提：prompt 超过旧的 80 字截断线").isGreaterThan(80);

        List<SubTaskResult> results = executor().executeBatch(List.of(
                new SubTaskRequest("sub-1", "conv-1", null, "alice", prompt, null, false)));

        assertThat(results).singleElement()
                .satisfies(r -> assertThat(r.status()).isEqualTo(SubTaskStatus.COMPLETED));
        assertThat(sent).extracting(r -> r.subTaskEvent().status())
                .containsExactly("RUNNING", "COMPLETED");
        assertThat(sent).extracting(r -> r.subTaskEvent().prompt())
                .as("两个事件都带完整 prompt，不得出现 80 字截断 + 省略号")
                .containsExactly(prompt, prompt);
    }

    /** 全 mock 依赖 + 捕获型 SseEmitter 的真实执行器（走 submitOnly → awaitOne 的事件发布路径）。 */
    private DefaultSubTaskExecutor executor() {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec callSpec = mock(ChatClient.CallResponseSpec.class);
        when(chatClient.prompt()).thenReturn(spec);
        when(spec.system(anyString())).thenReturn(spec);
        when(spec.user(anyString())).thenReturn(spec);
        when(spec.advisors(any(Consumer.class))).thenReturn(spec);
        when(spec.advisors(any(Advisor[].class))).thenReturn(spec);
        when(spec.toolContext(any())).thenReturn(spec);
        when(spec.call()).thenReturn(callSpec);
        when(callSpec.chatResponse())
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("done")))));

        CapabilityService capabilityService = mock(CapabilityService.class);
        when(capabilityService.visibleToolGroupsFor(anyString())).thenReturn(Set.of());
        when(capabilityService.filterEmbedToolsByCapabilityIds(any(), any())).thenReturn(List.of());

        SseEmitter capturing = new SseEmitter() {
            @Override
            public void send(Object object, MediaType mediaType) throws IOException {
                sent.add((ChatResponseRecord) object);
            }
        };
        SseEmitterRegistry registry = new SseEmitterRegistry() {
            @Override
            public Entry get(String username, String conversationId) {
                return new Entry(capturing, null, 0L, () -> {
                }, new SteeringInbox());
            }
        };

        return new DefaultSubTaskExecutor(chatClient, mock(MemoryAdvisor.class), pool, null,
                List.of(), new SubTaskRegistry(4, 200), capabilityService, null, registry);
    }
}
