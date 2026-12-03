package io.quarkiverse.langchain4j.runtime.aiservice;

import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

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
import dev.langchain4j.service.tool.policy.PendingToolCall;
import dev.langchain4j.service.tool.policy.ToolApprovalDecision;
import dev.langchain4j.service.tool.policy.ToolApprovalMarker;
import dev.langchain4j.service.tool.policy.ToolApprovalRequest;
import dev.langchain4j.service.tool.policy.ToolApprovalResponse;
import dev.langchain4j.service.tool.policy.ToolCallPolicy;
import dev.langchain4j.service.tool.policy.ToolCallPolicyDecision;
import dev.langchain4j.service.tool.policy.ToolCallPolicyRequest;
import dev.langchain4j.service.tool.policy.ToolCallPolicyResult;
import io.quarkiverse.langchain4j.memory.HistoryViewChatMemory;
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
     * and its source is the method, so that a call paused for approval only resumes with the same method.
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
            Map<String, AiServiceTool> providedTools, AiServiceMethodCreateInfo pausingMethod,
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
                .methodKey(methodKey(pausingMethod))
                .callsOfTheTurn(callsOfTheTurn)
                .build();
    }

    /**
     * Identifies the AI service method that paused in a {@code ToolApprovalRequest}, which the application can keep
     * across restarts: it must not depend on generated names.
     */
    static String methodKey(AiServiceMethodCreateInfo methodCreateInfo) {
        return methodCreateInfo.getInterfaceName() + "#" + methodCreateInfo.getMethodName() + "/"
                + methodCreateInfo.getReturnTypeSignature();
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
     * require approval needs a chat memory, methods that can return a paused invocation, and a method to resume one.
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
                            + "pause, but it has no chat memory: the chat memory keeps the tool calls that wait for "
                            + "approval until the invocation is resumed",
                    aiService, toolCallPolicy);
        }
        boolean hasResumeMethod = false;
        for (AiServiceMethodCreateInfo method : methods) {
            if (!canReturnPause(method.getReturnType())) {
                throw IllegalConfigurationException.illegalConfiguration(
                        "The AI service '%s' has a tool call policy that can require approval (%s), so an invocation can "
                                + "pause, but its method '%s' returns %s, which cannot carry the tool calls to approve. "
                                + "Return Result<T>, TokenStream, or Multi<ChatEvent>",
                        aiService, toolCallPolicy, method.getMethodName(), method.getReturnType().getTypeName());
            }
            hasResumeMethod = hasResumeMethod || isResumeMethod(method);
        }
        if (!hasResumeMethod) {
            throw IllegalConfigurationException.illegalConfiguration(
                    "The AI service '%s' has a tool call policy that can require approval (%s), so an invocation can "
                            + "pause, but it has no method to resume a paused invocation: add a method that takes a "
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

    static boolean canReturnPause(java.lang.reflect.Type returnType) {
        if (TypeUtil.isResult(returnType) || TypeUtil.isTokenStream(returnType)) {
            return true;
        }
        return TypeUtil.isMultiOrFlowPublisher(returnType) && returnType instanceof ParameterizedType parameterized
                && TypeUtil.isTypeOf(parameterized.getActualTypeArguments()[0], ChatEvent.class);
    }

    /**
     * Decides like the policy of the application, if there is one, and says that calls may require approval: the
     * calls of the tools that require approval, which the {@code ToolService} adds to what a policy decides.
     */
    static final class PausingPolicy implements ToolCallPolicy {

        private final ToolCallPolicy delegate;

        PausingPolicy(ToolCallPolicy delegate) {
            this.delegate = delegate;
        }

        @Override
        public ToolCallPolicyResult decide(ToolCallPolicyRequest request) {
            if (delegate != null) {
                return delegate.decide(request);
            }
            List<ToolCallPolicyDecision> decisions = new ArrayList<>(request.toolExecutionRequests().size());
            for (int i = 0; i < request.toolExecutionRequests().size(); i++) {
                decisions.add(ToolCallPolicyDecision.allow());
            }
            return ToolCallPolicyResult.from(decisions);
        }

        @Override
        public CompletableFuture<ToolCallPolicyResult> decideAsync(ToolCallPolicyRequest request) {
            if (delegate != null) {
                return delegate.decideAsync(request);
            }
            return CompletableFuture.completedFuture(decide(request));
        }

        @Override
        public boolean canRequireApproval() {
            return true;
        }
    }

    /**
     * The tool approval state of a streamed invocation, which its handlers share from one LLM response to the next.
     */
    static final class Streaming {
        final Map<String, AiServiceTool> providedTools;
        /** Not {@code null} when the stream resumes a paused invocation. */
        final ToolApprovalResponse response;
        final List<ToolExecutionRequest> callsOfTheTurn = new CopyOnWriteArrayList<>();
        /** Called instead of the completion handler when the invocation pauses. */
        volatile Consumer<ToolApprovalRequest> pauseHandler;

        Streaming(Map<String, AiServiceTool> providedTools, ToolApprovalResponse response) {
            this.providedTools = providedTools;
            this.response = response;
        }
    }

    /**
     * What a resumed invocation keeps for the case that it fails once the pause is off.
     */
    static final class Resume {
        ChatMemory chatMemory;
        AiMessage pausedAiMessage;
    }

    static void ensureCanResume(AiServiceMethodCreateInfo resumeMethod, ChatMemory chatMemory) {
        if (chatMemory == null) {
            throw IllegalConfigurationException.illegalConfiguration(
                    "The AI service method '%s#%s' resumes a paused invocation, which needs a chat memory: the chat "
                            + "memory holds the tool calls that wait for approval",
                    resumeMethod.getInterfaceName(), resumeMethod.getMethodName());
        }
        if (!canReturnPause(resumeMethod.getReturnType())) {
            throw new UnsupportedFeatureException("The AI service method '" + resumeMethod.getInterfaceName() + "#"
                    + resumeMethod.getMethodName() + "' resumes a paused invocation, which can pause again, so it must "
                    + "return Result<T>, TokenStream or Multi<ChatEvent>");
        }
    }

    /**
     * Checks that the response answers the round that the conversation is paused at, and takes the pause off the chat
     * memory, before any call runs: a paused round can be resumed only once, also when this resume fails later.
     * <p>
     * Unlike the other messages of an invocation, which are committed when the invocation succeeds, the pause is taken
     * off the chat memory itself, while the resume is claimed.
     *
     * @return the paused reply, without its mark
     */
    static AiMessage takeOffPause(QuarkusAiServiceContext context, ToolApprovalResponse response, ChatMemory chatMemory,
            CommittableChatMemory committableChatMemory, ToolServiceContext toolServiceContext, Object memoryId,
            Resume resume) {
        AiMessage pausedAiMessage;
        ToolService.claimResume(response);
        try {
            // read again under the claim: another resume may have taken the pause off since the invocation started
            HistoryViewChatMemory historyView = chatMemory instanceof HistoryViewChatMemory h ? h : null;
            List<ChatMessage> history = historyView != null ? historyView.history() : chatMemory.messages();
            ToolApprovalMarker.pausedReplyAnsweredBy(response, history, memoryId);
            context.toolService.ensureResumable(response, toolServiceContext);
            List<ChatMessage> withoutMark = ToolApprovalMarker.withoutMark(history);
            if (historyView != null) {
                historyView.setHistory(withoutMark);
            } else {
                chatMemory.set(withoutMark);
            }
            pausedAiMessage = (AiMessage) withoutMark.get(withoutMark.size() - 1);
        } finally {
            ToolService.releaseResume(response);
        }
        if (committableChatMemory != null) {
            committableChatMemory.replaceLastAiMessage(pausedAiMessage);
        }
        resume.chatMemory = chatMemory;
        resume.pausedAiMessage = pausedAiMessage;
        return pausedAiMessage;
    }

    /**
     * Which calls of a decided round run, in the order of the LLM: the others get a result without running, so no
     * {@code ToolExecutedEvent} is fired for them.
     */
    static boolean[] callsThatRun(List<PendingToolCall> decidedCalls) {
        boolean[] run = new boolean[decidedCalls.size()];
        for (int i = 0; i < run.length; i++) {
            PendingToolCall.Outcome outcome = decidedCalls.get(i).outcome();
            run[i] = outcome == PendingToolCall.Outcome.ALLOWED || outcome == PendingToolCall.Outcome.APPROVED;
        }
        return run;
    }

    /**
     * Which calls of a resumed round run. A call that the policy allowed and whose tool changed since does not run
     * either, which is not known here.
     */
    static boolean[] callsThatRun(ToolApprovalResponse response) {
        List<PendingToolCall> pendingCalls = response.toolApprovalRequest().toolCalls();
        List<ToolApprovalDecision> decisions = response.decisions();
        boolean[] run = callsThatRun(pendingCalls);
        int decision = 0;
        for (int i = 0; i < run.length; i++) {
            if (pendingCalls.get(i).outcome() == PendingToolCall.Outcome.APPROVAL_REQUIRED) {
                run[i] = decisions.get(decision++).isApproved();
            }
        }
        return run;
    }
}
