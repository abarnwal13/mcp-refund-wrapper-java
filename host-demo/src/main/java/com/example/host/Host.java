package com.example.host;

import com.example.mcp.McpRefundWrapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Host application (simulated).
 *
 * The host is the trusted application around the model. It:
 *   - receives the model's PROPOSED tool call (a proposal, not an action)
 *   - shows the exact arguments for confirmation
 *   - executes only if the confirmed arguments match the proposal exactly
 *   - supplies the authenticated caller identity itself; the model never
 *     provides identity or scopes
 *   - writes an audit log of proposals, confirmations and outcomes
 *
 * The model proposes. The host decides whether to call. The MCP wrapper
 * validates the call's shape and caller. The payment service decides
 * whether the refund itself is allowed.
 */
public final class Host {

    /** A model proposal held by the host until it is confirmed. */
    public record Proposal(String proposalId, String toolName, Map<String, Object> exactArgs) {
    }

    private final McpRefundWrapper wrapper;
    private final McpRefundWrapper.CallerContext caller;
    private final Map<String, Proposal> pendingProposals = new LinkedHashMap<>();
    private final List<String> auditLog = new ArrayList<>();
    private int proposalSeq = 0;

    public Host(McpRefundWrapper wrapper, McpRefundWrapper.CallerContext caller) {
        this.wrapper = wrapper;
        this.caller = caller;
    }

    /** Record a simulated LLM proposal. Nothing is executed here. */
    public Proposal receiveProposal(String toolName, Map<String, Object> proposedArgs) {
        String proposalId = "proposal-" + (++proposalSeq);
        Proposal proposal = new Proposal(proposalId, toolName, new LinkedHashMap<>(proposedArgs));
        pendingProposals.put(proposalId, proposal);
        audit("LLM proposed " + toolName + " with exact args " + formatArgs(proposedArgs)
                + " [" + proposalId + "] -- not executed yet");
        return proposal;
    }

    /**
     * Execute a proposal only after confirmation of the EXACT arguments.
     * If the confirmed arguments differ in any way from what was proposed
     * and shown, the host aborts before any tool call is made.
     *
     * @return the tool result, or {@code null} if the host aborted
     */
    public McpRefundWrapper.ToolResult confirmAndExecute(String proposalId,
                                                         Map<String, Object> confirmedArgs) {
        Proposal proposal = pendingProposals.remove(proposalId);
        if (proposal == null) {
            audit("Host aborted: unknown or already-used " + proposalId);
            return null;
        }
        if (!proposal.exactArgs().equals(confirmedArgs)) {
            audit("Host ABORTED " + proposalId + ": confirmed args " + formatArgs(confirmedArgs)
                    + " do not match proposed args " + formatArgs(proposal.exactArgs())
                    + " -- no tool call made");
            return null;
        }
        audit("Host confirmed exact args for " + proposalId
                + " as caller " + caller.callerId() + " scopes=" + caller.scopes()
                + " -- calling MCP wrapper");
        McpRefundWrapper.ToolResult result =
                wrapper.callTool(caller, proposal.toolName(), proposal.exactArgs());
        audit("Tool result for " + proposalId + ": " + result.toDisplayString());
        return result;
    }

    public List<String> auditLog() {
        return List.copyOf(auditLog);
    }

    private void audit(String line) {
        auditLog.add("audit#" + (auditLog.size() + 1) + " " + line);
    }

    /** Deterministic, sorted rendering. Values are shown as proposed. */
    static String formatArgs(Map<String, Object> args) {
        Map<String, Object> sorted = new TreeMap<>(args);
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : sorted.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            // Never print a destination-card value into logs, even in a demo.
            Object value = "destinationCard".equals(e.getKey()) ? "<redacted>" : e.getValue();
            sb.append(e.getKey()).append('=').append(value);
        }
        return sb.append('}').toString();
    }
}
