package com.example.mcp;

import com.example.payment.PaymentService;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * MCP wrapper / integration layer.
 *
 * Exposes exactly one tool:
 *
 *     refund_order(orderId, amount, operationId)
 *
 * There is NO destination-card parameter, by design. A model (or a prompt
 * injection steering a model) cannot redirect a refund to another card,
 * because the tool schema has no field that could carry a destination.
 *
 * What this layer DOES own (integration concerns):
 *   - strict schema validation: unknown fields are rejected, not ignored
 *   - caller authentication context + scope check (refunds:write)
 *   - a simple per-caller rate limit
 *   - mapping tool arguments onto the downstream payment service call
 *   - sanitized output: results never contain card data
 *
 * What this layer does NOT own (business concerns):
 *   - whether the amount is allowed (e.g. $500 against a $240 charge)
 *   - where the money goes (always the original payment method)
 *   - order state, idempotency, the ledger
 * Those belong to the downstream payment service, which re-checks them
 * no matter what this wrapper let through.
 */
public final class McpRefundWrapper {

    public static final String TOOL_NAME = "refund_order";
    public static final String REQUIRED_SCOPE = "refunds:write";

    /** The complete, closed set of accepted argument names. */
    private static final Set<String> ALLOWED_FIELDS = Set.of("orderId", "amount", "operationId");

    /**
     * Who is calling. Supplied by the host from its own authenticated
     * session -- never by the model, and never part of the tool arguments.
     */
    public record CallerContext(String callerId, Set<String> scopes) {
        boolean authenticated() {
            return callerId != null && !callerId.isBlank();
        }

        boolean hasScope(String scope) {
            return scopes != null && scopes.contains(scope);
        }
    }

    /** Sanitized tool result returned to the host. No card data, ever. */
    public record ToolResult(
            String status,        // SUCCEEDED, DENIED or REJECTED
            String code,
            String sourceLayer,   // which layer decided: mcp-wrapper or payment-service
            String receiptId,
            String orderId,
            String amountDisplay,
            String destinationLabel,
            boolean idempotentReplay,
            String message) {

        public String toDisplayString() {
            StringBuilder sb = new StringBuilder();
            sb.append("status=").append(status)
                    .append(" code=").append(code)
                    .append(" decidedBy=").append(sourceLayer);
            if (receiptId != null) {
                sb.append(" receiptId=").append(receiptId);
            }
            if (orderId != null) {
                sb.append(" orderId=").append(orderId);
            }
            if (amountDisplay != null) {
                sb.append(" amount=").append(amountDisplay);
            }
            if (destinationLabel != null) {
                sb.append(" destination=").append(destinationLabel);
            }
            sb.append(" idempotentReplay=").append(idempotentReplay);
            sb.append(" message=\"").append(message).append('"');
            return sb.toString();
        }
    }

    private final PaymentService paymentService;
    private final int maxCallsPerWindow;
    private final long windowMillis;
    private final Map<String, Deque<Long>> callTimesByCaller = new LinkedHashMap<>();

    public McpRefundWrapper(PaymentService paymentService) {
        this(paymentService, 10, 60_000);
    }

    public McpRefundWrapper(PaymentService paymentService, int maxCallsPerWindow, long windowMillis) {
        this.paymentService = paymentService;
        this.maxCallsPerWindow = maxCallsPerWindow;
        this.windowMillis = windowMillis;
    }

    /** The tool schema as the host would advertise it to the model. */
    public String toolSchemaDescription() {
        return TOOL_NAME + "(orderId: string, amount: string, operationId: string)"
                + " -- no destination parameter exists";
    }

    /**
     * Entry point for a tool call. {@code rawArgs} is the untrusted
     * argument map exactly as proposed; it is validated strictly before
     * anything reaches the downstream service.
     */
    public synchronized ToolResult callTool(CallerContext caller, String toolName,
                                            Map<String, Object> rawArgs) {
        // 1. Caller auth + scope. Identity comes from the host, not the model.
        if (caller == null || !caller.authenticated()) {
            return rejected("UNAUTHENTICATED_CALLER", "Caller is not authenticated");
        }
        if (!caller.hasScope(REQUIRED_SCOPE)) {
            return rejected("MISSING_SCOPE",
                    "Caller " + caller.callerId() + " lacks required scope " + REQUIRED_SCOPE);
        }
        if (!TOOL_NAME.equals(toolName)) {
            return rejected("UNKNOWN_TOOL", "Unknown tool: " + toolName);
        }

        // 2. Strict schema: any field outside the closed set is rejected
        //    outright -- including destinationCard. The rejected VALUES are
        //    never echoed back, only the field names.
        if (rawArgs == null) {
            return rejected("SCHEMA_REJECTED", "Missing arguments");
        }
        Set<String> extraFields = new TreeSet<>(rawArgs.keySet());
        extraFields.removeAll(ALLOWED_FIELDS);
        if (!extraFields.isEmpty()) {
            return rejected("EXTRA_FIELD_NOT_ALLOWED",
                    "Unexpected field(s) " + extraFields + " not in schema for " + TOOL_NAME
                            + "; allowed fields are " + new TreeSet<>(ALLOWED_FIELDS));
        }
        for (String required : ALLOWED_FIELDS) {
            if (!(rawArgs.get(required) instanceof String value) || value.isBlank()) {
                return rejected("SCHEMA_REJECTED",
                        "Field '" + required + "' is required and must be a non-blank string");
            }
        }
        String orderId = (String) rawArgs.get("orderId");
        String operationId = (String) rawArgs.get("operationId");
        Long amountCents = parseAmountToCents((String) rawArgs.get("amount"));
        if (amountCents == null || amountCents <= 0) {
            return rejected("SCHEMA_REJECTED",
                    "Field 'amount' must be a positive amount like \"40.00\"");
        }

        // 3. Simple per-caller rate limit.
        if (!tryAcquireRateSlot(caller.callerId())) {
            return rejected("RATE_LIMITED",
                    "Caller " + caller.callerId() + " exceeded " + maxCallsPerWindow
                            + " calls per " + (windowMillis / 1000) + "s");
        }

        // 4. Map onto the downstream service. Note: no destination is
        //    passed, because none exists in the schema. Business rules
        //    (amount vs original charge, order state, idempotency) are
        //    decided downstream, not here.
        try {
            PaymentService.RefundReceipt receipt =
                    paymentService.refund(orderId, amountCents, operationId);
            return new ToolResult(
                    "SUCCEEDED",
                    receipt.idempotentReplay() ? "OK_IDEMPOTENT_REPLAY" : "OK",
                    "payment-service",
                    receipt.receiptId(),
                    receipt.orderId(),
                    money(receipt.amountCents()),
                    receipt.destinationLabel(),
                    receipt.idempotentReplay(),
                    "Refund issued to " + receipt.destinationLabel()
                            + "; orderState=" + receipt.orderStateAfter()
                            + "; remainingRefundable=" + money(receipt.remainingRefundableCents()));
        } catch (PaymentService.PaymentException e) {
            // A business denial from downstream, surfaced as-is. The
            // wrapper does not second-guess or soften it.
            return new ToolResult(
                    "DENIED",
                    e.code(),
                    "payment-service",
                    null,
                    orderId,
                    money(amountCents),
                    null,
                    false,
                    e.getMessage());
        }
    }

    private ToolResult rejected(String code, String message) {
        return new ToolResult("REJECTED", code, "mcp-wrapper",
                null, null, null, null, false, message);
    }

    private boolean tryAcquireRateSlot(String callerId) {
        long now = System.currentTimeMillis();
        Deque<Long> times = callTimesByCaller.computeIfAbsent(callerId, k -> new ArrayDeque<>());
        while (!times.isEmpty() && now - times.peekFirst() >= windowMillis) {
            times.removeFirst();
        }
        if (times.size() >= maxCallsPerWindow) {
            return false;
        }
        times.addLast(now);
        return true;
    }

    private static Long parseAmountToCents(String amount) {
        try {
            BigDecimal value = new BigDecimal(amount.trim());
            if (value.scale() > 2) {
                return null;
            }
            return value.movePointRight(2).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    private static String money(long cents) {
        return String.format("$%d.%02d", cents / 100, Math.abs(cents % 100));
    }
}
