package com.telemune.mcp.client.service;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * Transparent timing decorator around one MCP {@link ToolCallback}.
 *
 * <p>This is the only way to see inside Spring AI's tool loop: {@code chatClient.call()} runs
 * model→tool→model internally and never reports the boundaries, so
 * {@link AgentLatencyTracker} reconstructs them from when tools actually execute.
 *
 * <p><b>Both</b> {@code call} overloads are overridden. {@code call(String, ToolContext)} is a
 * default method on the interface, so overriding only {@code call(String)} would silently miss
 * every invocation that passes a tool context — and the MCP-DB leg would read as zero.
 *
 * <p>Behaviour is otherwise unchanged: the delegate's result is returned untouched, and an
 * exception is recorded as a failed invocation and then rethrown, never swallowed.
 */
public class TimingToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final AgentLatencyTracker tracker;

    public TimingToolCallback(ToolCallback delegate, AgentLatencyTracker tracker) {
        this.delegate = delegate;
        this.tracker = tracker;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        long t0 = System.currentTimeMillis();
        String result = null;
        RuntimeException thrown = null;
        try {
            result = delegate.call(toolInput);
            return result;
        } catch (RuntimeException e) {
            thrown = e;
            throw e;
        } finally {
            // The result STRING is passed through (not just an ok/fail flag): no @Tool method
            // in vcc-database-tool ever throws, so every failure is a returned string
            // ("Query error: ...", "Only read-only SELECT queries are allowed.", ...). The
            // tracker classifies that string into an outcome — see AgentLatencyTracker.
            tracker.recordTool(toolName(), t0, System.currentTimeMillis(), result, thrown);
        }
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        long t0 = System.currentTimeMillis();
        String result = null;
        RuntimeException thrown = null;
        try {
            result = delegate.call(toolInput, toolContext);
            return result;
        } catch (RuntimeException e) {
            thrown = e;
            throw e;
        } finally {
            tracker.recordTool(toolName(), t0, System.currentTimeMillis(), result, thrown);
        }
    }

    private String toolName() {
        try {
            ToolDefinition d = delegate.getToolDefinition();
            return (d != null && d.name() != null) ? d.name() : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }
}
