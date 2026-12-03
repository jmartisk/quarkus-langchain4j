package io.quarkiverse.langchain4j.runtime.aiservice;

import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

import dev.langchain4j.agent.tool.ReturnBehavior;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSource;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.exception.UnsupportedFeatureException;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.service.IllegalConfigurationException;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolServiceContext;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import io.quarkiverse.langchain4j.memory.HistoryViewChatMemory;
import io.quarkiverse.langchain4j.runtime.AiServicesRecorder;
import io.quarkiverse.langchain4j.runtime.tool.QuarkusToolExecutor;
import io.quarkiverse.langchain4j.runtime.tool.ToolMethodCreateInfo;
import io.quarkiverse.langchain4j.runtime.types.TypeUtil;

/**
 * Bridges the tools of a Quarkus AI service to the tool approval of LangChain4j, which decides about the calls of a
 * {@link ToolServiceContext} whose tools are {@link AiServiceTool}s.
 * <p>
 * Quarkus keeps its tools as specifications and executors, and knows at build time which {@code @Tool} methods require
 * approval, so the {@link AiServiceTool}s are created from the build time metadata instead of reflection.
 */
public final class ToolApprovalSupport {

    private ToolApprovalSupport() {
    }

    /**
     * The {@link AiServiceTool} of a {@code @Tool} method of a CDI bean: it requires approval when the method says so,
     * and its source is the method, so that a call suspended for approval only resumes with the same method.
     */
    public static AiServiceTool aiServiceTool(ToolSpecification toolSpecification, ToolExecutor toolExecutor,
            ReturnBehavior returnBehavior) {
        AiServiceTool.Builder builder = AiServiceTool.builder()
                .toolSpecification(toolSpecification)
                .toolExecutor(toolExecutor)
                .returnBehavior(returnBehavior != null ? returnBehavior : ReturnBehavior.TO_LLM);
        if (toolExecutor instanceof QuarkusToolExecutor quarkusToolExecutor) {
            ToolMethodCreateInfo createInfo = quarkusToolExecutor.getMethodCreateInfo();
            if (createInfo != null) {
                builder.requiresApproval(createInfo.requiresApproval());
                if (createInfo.declaringClassName() != null) {
                    builder.toolSource(ToolSource.local(createInfo.declaringClassName(), createInfo.methodName(),
                            createInfo.parameterTypeNames() != null ? createInfo.parameterTypeNames() : List.of()));
                }
                if (createInfo.returnBehavior() != null) {
                    builder.returnBehavior(createInfo.returnBehavior());
                }
            }
        }
        return builder.build();
    }

    public static boolean anyRequiresApproval(Collection<AiServiceTool> tools) {
        for (AiServiceTool tool : tools) {
            if (tool.requiresApproval()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The context the tool call policy decides with: every tool that has an executor gets an {@link AiServiceTool},
     * the one of its tool provider if it has one.
     *
     * @param providedTools the tools as their tool providers described them, by name
     * @param callsOfTheTurn the calls of the invocation so far, shared by the contexts of all its rounds
     */
    static ToolServiceContext toolServiceContext(List<ToolSpecification> toolSpecifications,
            Map<String, ToolExecutor> toolExecutors, Map<String, ReturnBehavior> toolReturnBehaviors,
            Map<String, AiServiceTool> providedTools, AiServiceMethodCreateInfo suspendingMethod,
            List<ToolExecutionRequest> callsOfTheTurn) {
        Map<String, ToolSpecification> specificationsByName = new HashMap<>();
        for (ToolSpecification toolSpecification : toolSpecifications) {
            specificationsByName.put(toolSpecification.name(), toolSpecification);
        }
        Map<String, AiServiceTool> tools = new HashMap<>();
        for (Map.Entry<String, ToolExecutor> entry : toolExecutors.entrySet()) {
            String name = entry.getKey();
            AiServiceTool providedTool = providedTools.get(name);
            if (providedTool != null && providedTool.toolExecutor() == entry.getValue()) {
                tools.put(name, providedTool);
                continue;
            }
            ToolSpecification toolSpecification = specificationsByName.get(name);
            if (toolSpecification == null) {
                // not offered to the model in this round (for example a tool that the tool search has not found yet)
                toolSpecification = ToolSpecification.builder().name(name).build();
            }
            tools.put(name, aiServiceTool(toolSpecification, entry.getValue(), toolReturnBehaviors.get(name)));
        }
        return ToolServiceContext.builder()
                .effectiveTools(toolSpecifications)
                .availableTools(toolSpecifications)
                .toolExecutors(toolExecutors)
                .returnBehaviors(toolReturnBehaviors)
                .tools(tools)
                .methodKey(methodKey(suspendingMethod))
                .callsOfTheTurn(callsOfTheTurn)
                .build();
    }

    /**
     * Identifies the AI service method that suspended in a {@code ToolApprovalRequest}, which the application can keep
     * across restarts: it must not depend on generated names.
     */
    static String methodKey(AiServiceMethodCreateInfo methodCreateInfo) {
        return methodCreateInfo.getInterfaceName() + "#" + methodCreateInfo.getMethodName() + "/"
                + methodCreateInfo.getReturnTypeSignature();
    }

    /**
     * The AI service method that suspended the invocation which a resume method resumes: the resumed invocation calls
     * the tools of that method (the ones of its {@code @ToolBox} or of its MCP clients), not the ones of the resume
     * method. Falls back to the resume method when the suspension names no method of the AI service; the resume then
     * fails when the response is checked against the chat memory.
     */
    static AiServiceMethodCreateInfo suspendedMethod(AiServiceMethodCreateInfo resumeMethod, ToolApprovalResponse response) {
        String suspendedMethodKey = response.toolApprovalRequest().suspendedMethodKey();
        AiServiceClassCreateInfo classCreateInfo = AiServicesRecorder.getMetadata().get(resumeMethod.getInterfaceName());
        if (classCreateInfo != null) {
            for (AiServiceMethodCreateInfo method : classCreateInfo.methodMap().values()) {
                if (methodKey(method).equals(suspendedMethodKey)) {
                    AiServicesRecorder.populateToolMetadata(method);
                    return method;
                }
            }
        }
        return resumeMethod;
    }

    /**
     * The {@link ToolApprovalResponse} argument of a resume method, or {@code null} for any other method.
     */
    static ToolApprovalResponse toolApprovalResponse(Object[] methodArgs) {
        if (methodArgs == null) {
            return null;
        }
        for (Object methodArg : methodArgs) {
            if (methodArg instanceof ToolApprovalResponse toolApprovalResponse) {
                return toolApprovalResponse;
            }
        }
        return null;
    }

    /**
     * Whether one of the executors runs a {@code @Tool} method that requires approval.
     */
    static boolean anyRequiresApproval(Map<String, ToolExecutor> toolExecutors) {
        for (ToolExecutor toolExecutor : toolExecutors.values()) {
            if (toolExecutor instanceof QuarkusToolExecutor quarkusToolExecutor
                    && quarkusToolExecutor.getMethodCreateInfo() != null
                    && quarkusToolExecutor.getMethodCreateInfo().requiresApproval()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks, when an AI service is created, what the build could not: an AI service whose tool call policy can
     * require approval needs a chat memory, methods that can return a suspended invocation, and a method to resume one.
     * <p>
     * The build checks the same for the {@code @Tool} methods that require approval. The policy is only known when
     * the application runs, as are the tools it decides about (the ones of an MCP server, for example).
     */
    public static void validate(QuarkusAiServiceContext context, Collection<AiServiceMethodCreateInfo> methods) {
        ToolCallPolicy toolCallPolicy = context.toolCallPolicy();
        if (toolCallPolicy == null || !toolCallPolicy.canRequireApproval()) {
            return;
        }
        String aiService = context.aiServiceClass.getName();
        if (!context.hasChatMemory()) {
            throw IllegalConfigurationException.illegalConfiguration(
                    "The AI service '%s' has a tool call policy that can require approval (%s), so an invocation can "
                            + "suspend, but it has no chat memory: the chat memory keeps the tool calls that wait for "
                            + "approval until the invocation is resumed",
                    aiService, toolCallPolicy);
        }
        boolean hasResumeMethod = false;
        for (AiServiceMethodCreateInfo method : methods) {
            if (!canReturnSuspension(method.getReturnType())) {
                throw IllegalConfigurationException.illegalConfiguration(
                        "The AI service '%s' has a tool call policy that can require approval (%s), so an invocation can "
                                + "suspend, but its method '%s' returns %s, which cannot carry the tool calls to approve. "
                                + "Return Result<T>, TokenStream, or Multi<ChatEvent>",
                        aiService, toolCallPolicy, method.getMethodName(), method.getReturnType().getTypeName());
            }
            hasResumeMethod = hasResumeMethod || isResumeMethod(method);
        }
        if (!hasResumeMethod) {
            throw IllegalConfigurationException.illegalConfiguration(
                    "The AI service '%s' has a tool call policy that can require approval (%s), so an invocation can "
                            + "suspend, but it has no method to resume a suspended invocation: add a method that takes a "
                            + "ToolApprovalResponse, for example 'Result<String> resume(@MemoryId Object memoryId, "
                            + "ToolApprovalResponse response)'",
                    aiService, toolCallPolicy);
        }
    }

    static boolean isResumeMethod(AiServiceMethodCreateInfo method) {
        for (AiServiceMethodCreateInfo.ParameterInfo parameter : method.getParameterInfo()) {
            // a type signature, with either separator
            if (parameter.typeDescriptor() != null
                    && parameter.typeDescriptor().replace('/', '.').contains(ToolApprovalResponse.class.getName())) {
                return true;
            }
        }
        return false;
    }

    static boolean canReturnSuspension(java.lang.reflect.Type returnType) {
        if (TypeUtil.isResult(returnType) || TypeUtil.isTokenStream(returnType)) {
            return true;
        }
        return TypeUtil.isMultiOrFlowPublisher(returnType) && returnType instanceof ParameterizedType parameterized
                && TypeUtil.isTypeOf(parameterized.getActualTypeArguments()[0], ChatEvent.class);
    }

    /**
     * The tool approval state of a streamed invocation, which its handlers share from one LLM response to the next.
     */
    static final class Streaming {
        final Map<String, AiServiceTool> providedTools;
        /** Not {@code null} when the stream resumes a suspended invocation. */
        final ToolApprovalResponse response;
        final List<ToolExecutionRequest> callsOfTheTurn = new CopyOnWriteArrayList<>();
        /** Called instead of the completion handler when the invocation suspends. */
        volatile Consumer<ToolApprovalRequest> suspendHandler;

        /** The method whose tools the invocation uses, and which a suspension names. */
        final AiServiceMethodCreateInfo toolsMethod;

        Streaming(Map<String, AiServiceTool> providedTools, ToolApprovalResponse response,
                AiServiceMethodCreateInfo toolsMethod) {
            this.providedTools = providedTools;
            this.response = response;
            this.toolsMethod = toolsMethod;
        }
    }

    /**
     * What a resumed invocation keeps for the case that it fails once the suspension is off.
     */
    static final class Resume {
        ChatMemory chatMemory;
        AiMessage suspendedAiMessage;
    }

    static void ensureCanResume(AiServiceMethodCreateInfo resumeMethod, ChatMemory chatMemory) {
        if (chatMemory == null) {
            throw IllegalConfigurationException.illegalConfiguration(
                    "The AI service method '%s#%s' resumes a suspended invocation, which needs a chat memory: the chat "
                            + "memory holds the tool calls that wait for approval",
                    resumeMethod.getInterfaceName(), resumeMethod.getMethodName());
        }
        if (!canReturnSuspension(resumeMethod.getReturnType())) {
            throw new UnsupportedFeatureException("The AI service method '" + resumeMethod.getInterfaceName() + "#"
                    + resumeMethod.getMethodName() + "' resumes a suspended invocation, which can suspend again, so it must "
                    + "return Result<T>, TokenStream or Multi<ChatEvent>");
        }
    }

    /**
     * A resume method returns what the method that suspended returns, in its own mode: it chooses between a blocking
     * and a streamed result, while the response format and the output guardrails are the ones of the method that
     * suspended, and they produce that method's type.
     */
    static void ensureSameContent(AiServiceMethodCreateInfo resumeMethod, AiServiceMethodCreateInfo suspendedMethod) {
        if (resumeMethod == suspendedMethod) {
            return;
        }
        java.lang.reflect.Type resumeContent = contentType(resumeMethod.getReturnType());
        java.lang.reflect.Type suspendedContent = contentType(suspendedMethod.getReturnType());
        if (!resumeContent.equals(suspendedContent)) {
            throw IllegalConfigurationException.illegalConfiguration(
                    "The AI service method '%s#%s' cannot resume an invocation of '%s': it returns %s, but '%s' returns "
                            + "%s. Return the same type, in any mode (Result<T>, TokenStream or Multi<ChatEvent>)",
                    resumeMethod.getInterfaceName(), resumeMethod.getMethodName(), suspendedMethod.getMethodName(),
                    resumeContent.getTypeName(), suspendedMethod.getMethodName(), suspendedContent.getTypeName());
        }
    }

    /**
     * What an invocation that can suspend returns, without the mode around it: {@code T} of {@code Result<T>}, and text
     * for a streamed result.
     */
    static java.lang.reflect.Type contentType(java.lang.reflect.Type returnType) {
        if (TypeUtil.isResult(returnType) && returnType instanceof ParameterizedType parameterized) {
            return parameterized.getActualTypeArguments()[0];
        }
        if (TypeUtil.isTokenStream(returnType) || TypeUtil.isMultiOrFlowPublisher(returnType)) {
            return String.class;
        }
        return returnType;
    }

    /**
     * Starts the resume: checks that the response answers the round that the conversation is suspended at, and takes the
     * suspension off the chat memory, before any call runs. A suspended round can be resumed only once, also when this resume
     * fails later.
     * <p>
     * Unlike the other messages of an invocation, which are committed when the invocation succeeds, the suspension is taken
     * off the chat memory itself.
     *
     * @return the suspended reply, without its mark
     */
    static AiMessage takeOffSuspension(QuarkusAiServiceContext context, ToolApprovalResponse response, ChatMemory chatMemory,
            CommittableChatMemory committableChatMemory, final ToolServiceContext toolServiceContext, Object memoryId,
            Resume resume) {
        // the suspension is in the stored history, which is not what such a memory gives as its messages
        ChatMemory stored = chatMemory instanceof HistoryViewChatMemory historyView ? new StoredHistory(historyView)
                : chatMemory;
        ToolService.ResumeStart start = context.toolService.startResume(response, memoryId, stored,
                new Function<List<ChatMessage>, ToolServiceContext>() {
                    @Override
                    public ToolServiceContext apply(List<ChatMessage> messages) {
                        return toolServiceContext;
                    }
                });
        AiMessage suspendedAiMessage = start.suspendedAiMessage();
        if (committableChatMemory != null) {
            committableChatMemory.replaceLastAiMessage(suspendedAiMessage);
        }
        resume.chatMemory = chatMemory;
        resume.suspendedAiMessage = suspendedAiMessage;
        return suspendedAiMessage;
    }

    /**
     * Reads and replaces the full history of a {@link HistoryViewChatMemory}, where {@code messages()} is the view
     * that is sent to the model.
     */
    private static final class StoredHistory implements ChatMemory {

        private final HistoryViewChatMemory delegate;

        StoredHistory(HistoryViewChatMemory delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object id() {
            return delegate.id();
        }

        @Override
        public void add(ChatMessage message) {
            delegate.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return delegate.history();
        }

        @Override
        public void set(Iterable<ChatMessage> messages) {
            List<ChatMessage> history = new ArrayList<>();
            for (ChatMessage message : messages) {
                history.add(message);
            }
            delegate.setHistory(history);
        }

        @Override
        public void clear() {
            delegate.clear();
        }
    }
}
