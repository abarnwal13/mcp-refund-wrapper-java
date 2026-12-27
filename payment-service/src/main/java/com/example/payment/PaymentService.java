package com.example.payment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Downstream payment service (stub).
 *
 * This layer OWNS the business rules for refunds:
 *   - a refund cannot exceed the original charge (or what remains of it)
 *   - money can only go back to the original payment method
 *   - the order must be in a refundable state
 *   - the same operationId is idempotent: a retry returns the same
 *     receipt and never refunds twice
 *   - every successful refund is written to a ledger
 *
 * The MCP wrapper in front of this service does NOT re-implement these
 * rules. It is an integration layer; this service is the authority.
 *
 * Note what is absent from refund(): there is no destination parameter.
 * The destination is derived here, server-side, from the original charge.
 * Callers cannot redirect a refund because there is nothing to redirect
 * it with.
 */
public final class PaymentService {

    public enum OrderState { PAID, PARTIALLY_REFUNDED, REFUNDED, CANCELLED }

    /** Public receipt. Deliberately contains no card data of any kind. */
    public record RefundReceipt(
            String receiptId,
            String operationId,
            String orderId,
            long amountCents,
            String destinationLabel,
            OrderState orderStateAfter,
            long remainingRefundableCents,
            boolean idempotentReplay) {

        RefundReceipt asReplay() {
            return new RefundReceipt(receiptId, operationId, orderId, amountCents,
                    destinationLabel, orderStateAfter, remainingRefundableCents, true);
        }
    }

    /** Business-rule denial raised by this layer, with a stable code. */
    public static final class PaymentException extends Exception {
        private final String code;

        public PaymentException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** Internal ledger row. The internal payment-method id never leaves here. */
    private record LedgerEntry(long seq, String operationId, String orderId,
                               long amountCents, String internalPaymentMethodId) {
    }

    private static final class Order {
        final String orderId;
        final long originalChargeCents;
        /** Internal reference to the original payment method. Never exposed. */
        final String internalPaymentMethodId;
        OrderState state = OrderState.PAID;
        long refundedCents = 0;

        Order(String orderId, long originalChargeCents, String internalPaymentMethodId) {
            this.orderId = orderId;
            this.originalChargeCents = originalChargeCents;
            this.internalPaymentMethodId = internalPaymentMethodId;
        }

        long remainingRefundableCents() {
            return originalChargeCents - refundedCents;
        }
    }

    private final Map<String, Order> orders = new LinkedHashMap<>();
    private final Map<String, RefundReceipt> receiptsByOperationId = new LinkedHashMap<>();
    private final List<LedgerEntry> ledger = new ArrayList<>();
    private int refundCallsReceived = 0;

    /** Seed data for the demo: order 1043, originally charged $240.00. */
    public static PaymentService withDemoData() {
        PaymentService service = new PaymentService();
        service.orders.put("1043", new Order("1043", 24_000, "pm_original_on_file"));
        return service;
    }

    /**
     * Refund {@code amountCents} for {@code orderId} to the original
     * payment method. There is intentionally no destination argument.
     */
    public synchronized RefundReceipt refund(String orderId, long amountCents, String operationId)
            throws PaymentException {
        refundCallsReceived++;

        // Idempotency first: a retry of the same operation returns the
        // original receipt without touching the ledger again.
        RefundReceipt prior = receiptsByOperationId.get(operationId);
        if (prior != null) {
            if (!prior.orderId().equals(orderId) || prior.amountCents() != amountCents) {
                throw new PaymentException("IDEMPOTENCY_CONFLICT",
                        "operationId " + operationId + " was already used for a different refund");
            }
            return prior.asReplay();
        }

        Order order = orders.get(orderId);
        if (order == null) {
            throw new PaymentException("ORDER_NOT_FOUND", "No such order: " + orderId);
        }
        if (amountCents <= 0) {
            throw new PaymentException("INVALID_AMOUNT", "Refund amount must be positive");
        }
        if (order.state == OrderState.CANCELLED || order.state == OrderState.REFUNDED) {
            throw new PaymentException("ORDER_NOT_REFUNDABLE",
                    "Order " + orderId + " is " + order.state + " and cannot be refunded");
        }
        // The core business rule, enforced here and only here.
        if (amountCents > order.originalChargeCents) {
            throw new PaymentException("AMOUNT_EXCEEDS_ORIGINAL_CHARGE",
                    "Refund " + money(amountCents) + " exceeds original charge "
                            + money(order.originalChargeCents) + " for order " + orderId);
        }
        if (amountCents > order.remainingRefundableCents()) {
            throw new PaymentException("AMOUNT_EXCEEDS_REMAINING_REFUNDABLE",
                    "Refund " + money(amountCents) + " exceeds remaining refundable "
                            + money(order.remainingRefundableCents()) + " for order " + orderId);
        }

        // Destination is chosen here, from the original charge. The caller
        // never supplies it and never sees the internal reference.
        order.refundedCents += amountCents;
        order.state = order.remainingRefundableCents() == 0
                ? OrderState.REFUNDED
                : OrderState.PARTIALLY_REFUNDED;
        ledger.add(new LedgerEntry(ledger.size() + 1L, operationId, orderId,
                amountCents, order.internalPaymentMethodId));

        RefundReceipt receipt = new RefundReceipt(
                "rcpt-" + operationId,
                operationId,
                orderId,
                amountCents,
                "original payment method",
                order.state,
                order.remainingRefundableCents(),
                false);
        receiptsByOperationId.put(operationId, receipt);
        return receipt;
    }

    // --- Read-only views used by the self-check to prove side effects ---

    /** How many refund calls actually reached this downstream service. */
    public synchronized int refundCallsReceived() {
        return refundCallsReceived;
    }

    public synchronized int ledgerSize() {
        return ledger.size();
    }

    public synchronized long totalRefundedCents(String orderId) {
        Order order = orders.get(orderId);
        return order == null ? 0 : order.refundedCents;
    }

    public synchronized OrderState orderState(String orderId) {
        Order order = orders.get(orderId);
        return order == null ? null : order.state;
    }

    static String money(long cents) {
        return String.format("$%d.%02d", cents / 100, Math.abs(cents % 100));
    }
}
