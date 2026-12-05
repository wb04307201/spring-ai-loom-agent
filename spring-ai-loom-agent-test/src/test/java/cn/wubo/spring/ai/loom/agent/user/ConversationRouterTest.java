package cn.wubo.spring.ai.loom.agent;

import cn.wubo.spring.ai.loom.agent.model.AdminConversationView;
import cn.wubo.spring.ai.loom.agent.model.ConversationRecord;
import cn.wubo.spring.ai.loom.agent.user.IUserConversation;
import cn.wubo.spring.ai.loom.agent.user.UserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ConversationRouterTest {

    private static RouterFunction<ServerResponse> router(IUserConversation conversations) {
        return router(conversations, mock(JdbcChatMemoryRepository.class));
    }

    private static RouterFunction<ServerResponse> router(IUserConversation conversations,
                                                         JdbcChatMemoryRepository memory) {
        return router(conversations, memory, passThroughReasoningHistory());
    }

    private static RouterFunction<ServerResponse> router(IUserConversation conversations,
                                                         JdbcChatMemoryRepository memory,
                                                         cn.wubo.spring.ai.loom.agent.chat.ChatReasoningHistory reasoningHistory) {
        LoomAgentConfiguration.WebConfiguration configuration = new LoomAgentConfiguration.WebConfiguration();
        return configuration.loomAgentConversationRouter(
                memory,
                conversations,
                reasoningHistory,
                emptyToolCallLogRepository(),
                // Task 10:interleave 的 chat_memory 行时间戳查询用 JdbcTemplate(mock:
                // query 返回 null → assembler 逐条降级消息 metadata 时间戳,不干扰本类断言)
                mock(org.springframework.jdbc.core.JdbcTemplate.class),
                emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider(),
                emptyProvider(),
                // 2026-12-05:中间轮文本仓储(bean 缺席 = 不拼中间轮,输出与改造前一致)
                emptyProvider());
    }

    /**
     * 空工具调用仓库：本单测聚焦路由 wiring，工具调用注入逻辑由
     * {@code AttachToolCallsTest} / {@code ConversationToolCallInjectionIT} 覆盖。
     * 返回空列表使注入为 no-op，不干扰既有断言。
     */
    private static cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository emptyToolCallLogRepository() {
        return new cn.wubo.spring.ai.loom.agent.tool.IToolCallLogRepository() {
            @Override
            public cn.wubo.spring.ai.loom.agent.model.ToolCallLog save(
                    cn.wubo.spring.ai.loom.agent.model.ToolCallLog log) {
                return log;
            }

            @Override
            public java.util.List<cn.wubo.spring.ai.loom.agent.model.ToolCallLog> findByConversationId(
                    String conversationId) {
                return java.util.List.of();
            }

            @Override
            public java.util.Optional<cn.wubo.spring.ai.loom.agent.model.ToolCallLog> findByCallId(
                    String conversationId, String toolCallId) {
                return java.util.Optional.empty();
            }
        };
    }

    /** attachThinking 恒等透传：单测聚焦路由 wiring，配对逻辑由 ChatReasoningHistoryTest 覆盖。 */
    private static cn.wubo.spring.ai.loom.agent.chat.ChatReasoningHistory passThroughReasoningHistory() {
        cn.wubo.spring.ai.loom.agent.chat.ChatReasoningHistory h =
                mock(cn.wubo.spring.ai.loom.agent.chat.ChatReasoningHistory.class);
        when(h.attachThinking(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        return h;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    /** R33 用例专用:steering 审计仓储以 mock 注入(第 6 个 provider 参数)。 */
    private static RouterFunction<ServerResponse> routerWithSteeringRepo(IUserConversation conversations,
                                                                         cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository steeringRepo) {
        LoomAgentConfiguration.WebConfiguration configuration = new LoomAgentConfiguration.WebConfiguration();
        return configuration.loomAgentConversationRouter(
                mock(JdbcChatMemoryRepository.class),
                conversations,
                passThroughReasoningHistory(),
                emptyToolCallLogRepository(),
                mock(org.springframework.jdbc.core.JdbcTemplate.class),
                emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider(),
                providerOf(steeringRepo), emptyProvider());
    }

    private static MockHttpServletRequest buildServletRequest(String method, String path, String query) {
        String pathOnly = path;
        MockHttpServletRequest servletRequest = new MockHttpServletRequest(method, pathOnly);
        servletRequest.setRequestURI(pathOnly);
        servletRequest.setServletPath(pathOnly);
        servletRequest.setPathInfo(pathOnly);
        if (query != null) {
            servletRequest.setQueryString(query);
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    servletRequest.addParameter(pair.substring(0, eq), pair.substring(eq + 1));
                }
            }
        }
        servletRequest.setContentType("application/json");
        return servletRequest;
    }

    private static ServerResponse route(RouterFunction<ServerResponse> router,
                                        String method,
                                        String path,
                                        String body) throws Exception {
        String[] pathParts = path.split("\\?", 2);
        String pathOnly = pathParts[0];
        MockHttpServletRequest servletRequest = new MockHttpServletRequest(method, pathOnly);
        servletRequest.setRequestURI(pathOnly);
        servletRequest.setServletPath(pathOnly);
        servletRequest.setPathInfo(pathOnly);
        if (pathParts.length > 1) servletRequest.setQueryString(pathParts[1]);
        servletRequest.setContentType("application/json");
        servletRequest.setContent(body.getBytes(StandardCharsets.UTF_8));
        ServerRequest request = ServerRequest.create(
                servletRequest, java.util.List.of(new MappingJackson2HttpMessageConverter()));
        return router.route(request).orElseThrow().handle(request);
    }

    private static Object readBody(ServerResponse response) {
        // The PATCH 403 path uses .body(Map) which produces an EntityResponse whose
        // entity() exposes the body directly. We don't need to round-trip through
        // HttpMessageConverters to verify the body shape.
        return ((org.springframework.web.servlet.function.EntityResponse<?>) response).entity();
    }

    @AfterEach
    void clearUser() {
        UserContextHolder.clear();
    }

    @Test
    void createAndRenameRoutesDelegateToCurrentUserScopedService() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        when(conversations.create("tmp-conv-1"))
                .thenReturn(new ConversationRecord("tmp-id", "tmp-conv-1", null, null));
        when(conversations.rename("tmp-id", "tmp-conv-renamed")).thenReturn(1);
        RouterFunction<ServerResponse> router = router(conversations);
        UserContextHolder.setCurrentUser("alice");

        ServerResponse created = route(router, "POST", "/spring/ai/loom/user-conversations",
                "{\"title\":\"tmp-conv-1\"}");
        ServerResponse renamed = route(router, "PATCH", "/spring/ai/loom/user-conversations/tmp-id",
                "{\"title\":\"tmp-conv-renamed\"}");

        assertThat(created.statusCode().value()).isEqualTo(201);
        assertThat(renamed.statusCode().value()).isEqualTo(200);
        verify(conversations).create("tmp-conv-1");
        verify(conversations).rename("tmp-id", "tmp-conv-renamed");
    }

    @Test
    void renameReturnsForbiddenWhenConversationIsNotOwned() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        when(conversations.rename("tmp-bob-id", "tmp-stolen-title")).thenReturn(0);
        RouterFunction<ServerResponse> router = router(conversations);
        UserContextHolder.setCurrentUser("alice");

        ServerResponse response = route(router, "PATCH", "/spring/ai/loom/user-conversations/tmp-bob-id",
                "{\"title\":\"tmp-stolen-title\"}");

        assertThat(response.statusCode().value()).isEqualTo(403);

        // The body MUST be a structured error object so the frontend can distinguish
        // a cross-user 403 from a generic 500/network failure. The previous bare
        // `body(false)` was indistinguishable from a transport drop.
        Object entity = readBody(response);
        assertThat(entity).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) entity;
        assertThat(body).containsEntry("error", "forbidden");
        assertThat(body).containsEntry("code", 403);
    }

    @Test
    void getReturnsForbiddenWhenConversationIsNotOwned() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        when(conversations.exists(any())).thenReturn(false);
        RouterFunction<ServerResponse> router = router(conversations);
        UserContextHolder.setCurrentUser("alice");

        ServerResponse response = route(router, "GET", "/spring/ai/loom/conversation/tmp-bob-id", "");

        assertThat(response.statusCode().value()).isEqualTo(403);
        verify(conversations).exists(argThat(record ->
                "alice".equals(record.username()) && "tmp-bob-id".equals(record.conversationId())));
    }

    @Test
    void getReturnsMessagesWhenConversationIsOwned() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        when(conversations.exists(any())).thenReturn(true);
        JdbcChatMemoryRepository memory = mock(JdbcChatMemoryRepository.class);
        when(memory.findByConversationId("tmp-alice-id")).thenReturn(java.util.List.of());
        // wiring 锁：owned GET 的返回体必须经过 attachThinking（历史按轮思考注入点）
        cn.wubo.spring.ai.loom.agent.chat.ChatReasoningHistory reasoningHistory =
                mock(cn.wubo.spring.ai.loom.agent.chat.ChatReasoningHistory.class);
        when(reasoningHistory.attachThinking(eq("tmp-alice-id"), any())).thenAnswer(inv -> inv.getArgument(1));
        RouterFunction<ServerResponse> router = router(conversations, memory, reasoningHistory);
        UserContextHolder.setCurrentUser("alice");

        ServerResponse response = route(router, "GET", "/spring/ai/loom/conversation/tmp-alice-id", "");

        assertThat(response.statusCode().value()).isEqualTo(200);
        verify(memory).findByConversationId("tmp-alice-id");
        verify(reasoningHistory).attachThinking(eq("tmp-alice-id"), any());
    }

    // ==================== R33:DELETE 归属守卫(跨用户 403,先于 cleanup) ====================

    @Test
    @DisplayName("R33:跨用户 DELETE → 403,cleanup 仓储与 deleteById 零交互(杀子任务/删审计在守卫之后)")
    void deleteReturnsForbiddenWhenConversationIsNotOwned() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        when(conversations.exists(any())).thenReturn(false);
        cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository steeringRepo =
                mock(cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository.class);
        RouterFunction<ServerResponse> router = routerWithSteeringRepo(conversations, steeringRepo);
        UserContextHolder.setCurrentUser("alice");

        ServerResponse response = route(router, "DELETE", "/spring/ai/loom/conversation/tmp-bob-id", "");

        assertThat(response.statusCode().value()).as("跨用户删除必须 403(镜像 rename 结构化形状)").isEqualTo(403);
        Object entity = readBody(response);
        assertThat(entity).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) entity;
        assertThat(body).containsEntry("error", "forbidden").containsEntry("code", 403);
        // 守卫必须最先跑:audit 仓储 deleteByConversation / killAllByConversation 等绝不能被触达,
        // 软删 deleteById 同样不得执行(否则跨用户会话映射被删)。
        verify(steeringRepo, never()).deleteByConversation(any());
        verify(conversations, never()).deleteById(any());
        verify(conversations).exists(argThat(record ->
                "alice".equals(record.username()) && "tmp-bob-id".equals(record.conversationId())));
    }

    @Test
    @DisplayName("R33:owner DELETE 照常 —— 守卫通过后级联清理执行(steering deleteByConversation + 软删)")
    void deleteRunsCascadeCleanupWhenOwned() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        when(conversations.exists(any())).thenReturn(true);
        cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository steeringRepo =
                mock(cn.wubo.spring.ai.loom.agent.tool.ILoomChatSteeringRepository.class);
        when(steeringRepo.deleteByConversation("tmp-alice-id")).thenReturn(2);
        RouterFunction<ServerResponse> router = routerWithSteeringRepo(conversations, steeringRepo);
        UserContextHolder.setCurrentUser("alice");

        ServerResponse response = route(router, "DELETE", "/spring/ai/loom/conversation/tmp-alice-id", "");

        assertThat(response.statusCode().value()).isEqualTo(200);
        verify(steeringRepo).deleteByConversation("tmp-alice-id");
        verify(conversations).deleteById("tmp-alice-id");
    }

    @Test
    void adminCanReadOwnedTargetConversationMessages() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        JdbcChatMemoryRepository memory = mock(JdbcChatMemoryRepository.class);
        when(conversations.adminListByUsername("bob")).thenReturn(java.util.List.of(
                new AdminConversationView("bob-conv", "bob", "Bob", "preview", null, null, null, false, 0L, 0L, 0L, 0L, 0L, 0L)));
        when(memory.findByConversationId("bob-conv")).thenReturn(java.util.List.of());
        RouterFunction<ServerResponse> router = router(conversations, memory);

        ServerRequest request = ServerRequest.create(
                buildServletRequest("GET", "/spring/ai/loom/admin/conversations/bob-conv/messages", "username=bob"),
                java.util.List.of(new MappingJackson2HttpMessageConverter()));
        ServerResponse response = router.route(request).orElseThrow().handle(request);

        assertThat(response.statusCode().value()).isEqualTo(200);
        verify(memory).findByConversationId("bob-conv");
    }

    @Test
    void adminMessageRouteReturnsNotFoundForUnknownConversation() throws Exception {
        IUserConversation conversations = mock(IUserConversation.class);
        when(conversations.adminListByUsername("bob")).thenReturn(java.util.List.of());
        RouterFunction<ServerResponse> router = router(conversations);

        ServerRequest request = ServerRequest.create(
                buildServletRequest("GET", "/spring/ai/loom/admin/conversations/missing/messages", "username=bob"),
                java.util.List.of(new MappingJackson2HttpMessageConverter()));
        ServerResponse response = router.route(request).orElseThrow().handle(request);

        assertThat(response.statusCode().value()).isEqualTo(404);
    }
}
