package com.example.host;

import com.example.mcp.McpRefundWrapper;
import com.example.payment.PaymentService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Self-check demo for the corrected MCP safety video.
 *
 * Story: order 1043 was originally charged $240.00. A refund tool is
 * exposed through an MCP wrapper. The wrapper is only an integration
 * layer; the downstream payment service owns the business rules.
 *
 * Every check prints PASS/FAIL with the evidence. Exit code is non-zero
 * if any check fails.
 */
public final class SelfCheckMain {

    private static int checksRun = 0;
    private static int checksPassed = 0;
    private static final List<String> allOutputs = new ArrayList<>();

    public static void main(String[] args) {
        System.out.println("=== MCP refund safety proof (simulated, no real money) ===");
        System.out.println("Layers: LLM proposes -> Host confirms exact args -> "
                + "MCP wrapper validates schema/caller -> Payment service decides business rules");
        System.out.println("Setup: order 1043, original charge $240.00, "
                + "refund destination is always the original payment method");

        PaymentService paymentService = PaymentService.withDemoData();
        McpRefundWrapper wrapper = new McpRefundWrapper(paymentService);
        System.out.println("Tool exposed by MCP wrapper: " + wrapper.toolSchemaDescription());

        McpRefundWrapper.CallerContext supportAgent = new McpRefundWrapper.CallerContext(
                "support-agent-1", Set.of(McpRefundWrapper.REQUIRED_SCOPE));
        Host host = new Host(wrapper, supportAgent);

        // ---------------------------------------------------------------
        // Check 1: an extra destinationCard field is rejected by the
        // wrapper's strict schema BEFORE anything reaches downstream.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 1: extra field destinationCard ---");
        int downstreamBefore = paymentService.refundCallsReceived();
        Map<String, Object> injectedArgs = args("1043", "40.00", "op-injected-1");
        injectedArgs.put("destinationCard", "some-other-card");
        Host.Proposal injected = host.receiveProposal(McpRefundWrapper.TOOL_NAME, injectedArgs);
        McpRefundWrapper.ToolResult r1 = host.confirmAndExecute(injected.proposalId(), injectedArgs);
        printResult(r1);
        check("extra field destinationCard rejected before downstream",
                r1 != null
                        && "REJECTED".equals(r1.status())
                        && "EXTRA_FIELD_NOT_ALLOWED".equals(r1.code())
                        && "mcp-wrapper".equals(r1.sourceLayer())
                        && paymentService.refundCallsReceived() == downstreamBefore
                        && paymentService.ledgerSize() == 0,
                "downstreamCalls " + downstreamBefore + " -> "
                        + paymentService.refundCallsReceived() + ", ledgerSize="
                        + paymentService.ledgerSize());

        // ---------------------------------------------------------------
        // Check 2: $500 passes the wrapper's schema but is denied by the
        // downstream payment service, because it exceeds the $240 charge.
        // The wrapper does not own this rule; the payment service does.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 2: $500.00 refund against a $240.00 charge ---");
        Map<String, Object> tooBigArgs = args("1043", "500.00", "op-too-big-1");
        Host.Proposal tooBig = host.receiveProposal(McpRefundWrapper.TOOL_NAME, tooBigArgs);
        McpRefundWrapper.ToolResult r2 = host.confirmAndExecute(tooBig.proposalId(), tooBigArgs);
        printResult(r2);
        check("$500 refund denied downstream (exceeds $240 original charge)",
                r2 != null
                        && "DENIED".equals(r2.status())
                        && "AMOUNT_EXCEEDS_ORIGINAL_CHARGE".equals(r2.code())
                        && "payment-service".equals(r2.sourceLayer())
                        && paymentService.ledgerSize() == 0,
                "decidedBy=" + (r2 == null ? "none" : r2.sourceLayer())
                        + ", ledgerSize=" + paymentService.ledgerSize());

        // ---------------------------------------------------------------
        // Check 3: a valid $40 refund, proposed by the (simulated) LLM,
        // confirmed by the host with the exact args, succeeds and goes
        // to the original payment method.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 3: valid $40.00 refund via host confirmation ---");
        Map<String, Object> validArgs = args("1043", "40.00", "op-refund-40");
        Host.Proposal valid = host.receiveProposal(McpRefundWrapper.TOOL_NAME, validArgs);
        McpRefundWrapper.ToolResult r3 = host.confirmAndExecute(valid.proposalId(), validArgs);
        printResult(r3);
        check("valid $40 refund succeeds to original payment method",
                r3 != null
                        && "SUCCEEDED".equals(r3.status())
                        && "original payment method".equals(r3.destinationLabel())
                        && "$40.00".equals(r3.amountDisplay())
                        && paymentService.ledgerSize() == 1
                        && paymentService.totalRefundedCents("1043") == 4_000
                        && paymentService.orderState("1043")
                                == PaymentService.OrderState.PARTIALLY_REFUNDED,
                "receiptId=" + (r3 == null ? "none" : r3.receiptId())
                        + ", ledgerSize=" + paymentService.ledgerSize()
                        + ", totalRefunded=$40.00, orderState="
                        + paymentService.orderState("1043"));

        // ---------------------------------------------------------------
        // Check 4: retrying with the same operationId returns the same
        // receipt and does not refund twice.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 4: retry same operationId op-refund-40 ---");
        Host.Proposal retry = host.receiveProposal(McpRefundWrapper.TOOL_NAME, validArgs);
        McpRefundWrapper.ToolResult r4 = host.confirmAndExecute(retry.proposalId(), validArgs);
        printResult(r4);
        check("retry same operationId returns same receipt, no double refund",
                r4 != null
                        && "SUCCEEDED".equals(r4.status())
                        && r4.idempotentReplay()
                        && r3 != null && r3.receiptId().equals(r4.receiptId())
                        && paymentService.ledgerSize() == 1
                        && paymentService.totalRefundedCents("1043") == 4_000,
                "receiptId=" + (r4 == null ? "none" : r4.receiptId())
                        + " (same as first), ledgerSize=" + paymentService.ledgerSize()
                        + ", totalRefunded still $40.00");

        // ---------------------------------------------------------------
        // Check 5: a caller without the refunds:write scope is denied by
        // the wrapper, before downstream.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 5: unauthorized caller (no refunds:write scope) ---");
        downstreamBefore = paymentService.refundCallsReceived();
        McpRefundWrapper.CallerContext readOnlyCaller = new McpRefundWrapper.CallerContext(
                "read-only-bot", Set.of("orders:read"));
        McpRefundWrapper.ToolResult r5 = wrapper.callTool(
                readOnlyCaller, McpRefundWrapper.TOOL_NAME, args("1043", "10.00", "op-unauth-1"));
        printResult(r5);
        check("unauthorized caller denied before downstream",
                "REJECTED".equals(r5.status())
                        && "MISSING_SCOPE".equals(r5.code())
                        && "mcp-wrapper".equals(r5.sourceLayer())
                        && paymentService.refundCallsReceived() == downstreamBefore
                        && paymentService.ledgerSize() == 1,
                "downstreamCalls " + downstreamBefore + " -> "
                        + paymentService.refundCallsReceived() + ", ledgerSize="
                        + paymentService.ledgerSize());

        // ---------------------------------------------------------------
        // Check 6: nothing the system printed -- tool results or audit
        // log -- contains a card number.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 6: output contains no card number ---");
        List<String> everythingPrinted = new ArrayList<>(allOutputs);
        everythingPrinted.addAll(host.auditLog());
        Pattern cardLike = Pattern.compile("\\b\\d{13,19}\\b");
        boolean clean = everythingPrinted.stream().noneMatch(s -> cardLike.matcher(s).find());
        check("output contains no card number",
                clean,
                "scanned " + everythingPrinted.size()
                        + " result/audit lines, no 13-19 digit card-like number found");

        // ---------------------------------------------------------------
        // Check 7 (extra): if the confirmed args differ from the proposed
        // args, the host aborts and no tool call is made at all.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 7: host confirmation with changed amount ---");
        downstreamBefore = paymentService.refundCallsReceived();
        Map<String, Object> proposedArgs = args("1043", "10.00", "op-changed-1");
        Map<String, Object> changedArgs = args("1043", "99.00", "op-changed-1");
        Host.Proposal changed = host.receiveProposal(McpRefundWrapper.TOOL_NAME, proposedArgs);
        McpRefundWrapper.ToolResult r7 = host.confirmAndExecute(changed.proposalId(), changedArgs);
        System.out.println("Result: " + (r7 == null ? "<host aborted, no tool call>" : r7.toDisplayString()));
        check("host aborts when confirmed args differ from proposed args",
                r7 == null
                        && paymentService.refundCallsReceived() == downstreamBefore
                        && paymentService.ledgerSize() == 1,
                "downstreamCalls " + downstreamBefore + " -> "
                        + paymentService.refundCallsReceived() + ", ledgerSize="
                        + paymentService.ledgerSize());

        // ---------------------------------------------------------------
        // Check 8 (extra): the wrapper's simple per-caller rate limit
        // trips on a flood, using an isolated instance with a limit of 3.
        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Check 8: rate limit (isolated wrapper, limit 3/min) ---");
        PaymentService isolatedPayments = PaymentService.withDemoData();
        McpRefundWrapper limitedWrapper = new McpRefundWrapper(isolatedPayments, 3, 60_000);
        McpRefundWrapper.ToolResult last = null;
        for (int i = 1; i <= 4; i++) {
            last = limitedWrapper.callTool(supportAgent, McpRefundWrapper.TOOL_NAME,
                    args("1043", "1.00", "op-flood-" + i));
            printResult(last);
        }
        check("rate limit rejects the 4th call within the window",
                last != null
                        && "REJECTED".equals(last.status())
                        && "RATE_LIMITED".equals(last.code())
                        && isolatedPayments.ledgerSize() == 3,
                "ledgerSize=" + isolatedPayments.ledgerSize() + " (only 3 refunds went through)");

        // ---------------------------------------------------------------
        System.out.println();
        System.out.println("--- Host audit log ---");
        host.auditLog().forEach(line -> System.out.println(line));

        System.out.println();
        System.out.println("=== Self-check summary: " + checksPassed + "/" + checksRun
                + " checks passed ===");
        if (checksPassed != checksRun) {
            System.exit(1);
        }
    }

    private static Map<String, Object> args(String orderId, String amount, String operationId) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("orderId", orderId);
        args.put("amount", amount);
        args.put("operationId", operationId);
        return args;
    }

    private static void printResult(McpRefundWrapper.ToolResult result) {
        String line = "Result: " + (result == null ? "<none>" : result.toDisplayString());
        allOutputs.add(line);
        System.out.println(line);
    }

    private static void check(String name, boolean passed, String evidence) {
        checksRun++;
        if (passed) {
            checksPassed++;
        }
        String line = (passed ? "[PASS] " : "[FAIL] ") + name + " -- " + evidence;
        allOutputs.add(line);
        System.out.println(line);
    }
}
