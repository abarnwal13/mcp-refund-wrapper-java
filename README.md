# MCP Refund Wrapper — Java Safety Proof

Code proof for the corrected MCP safety video. The point it proves:

**The MCP server is a wrapper/integration layer. The downstream payment
service owns the business validation.** Safety does not come from asking
the model nicely — it comes from the shape of the tool and from rules
enforced server-side, below the model.

The exposed tool is:

```
refund_order(orderId, amount, operationId)
```

There is **no destination-card parameter**. A model — or a prompt
injection steering a model — cannot redirect a refund to another card,
because the schema has no field that could carry a destination. Refunds
can only ever go back to the original payment method, chosen
server-side by the payment service from the original charge.

## Layer diagram

```
  ┌──────────────────────────────────────────────────────────────┐
  │ LLM (simulated)                                              │
  │   Proposes a tool call. A proposal is not an action.         │
  │   Never supplies identity, scopes, or a destination.         │
  └──────────────────────────┬───────────────────────────────────┘
                             │ proposed args
  ┌──────────────────────────▼───────────────────────────────────┐
  │ Host app            host-demo/  (com.example.host)           │
  │   Shows the EXACT args for confirmation.                     │
  │   Aborts if confirmed args != proposed args.                 │
  │   Supplies the authenticated caller + scopes itself.         │
  │   Writes the audit log.                                      │
  └──────────────────────────┬───────────────────────────────────┘
                             │ confirmed exact args + caller context
  ┌──────────────────────────▼───────────────────────────────────┐
  │ MCP wrapper         mcp-wrapper/  (com.example.mcp)          │
  │   Integration concerns only:                                 │
  │     - strict schema: extra fields (e.g. destinationCard)     │
  │       are REJECTED, not ignored                              │
  │     - caller auth context + refunds:write scope check        │
  │     - simple per-caller rate limit                           │
  │     - sanitized output: never contains card data             │
  │     - maps args onto the downstream call                     │
  │   Does NOT decide if the refund itself is allowed.           │
  └──────────────────────────┬───────────────────────────────────┘
                             │ refund(orderId, amountCents, operationId)
                             │ (still no destination anywhere)
  ┌──────────────────────────▼───────────────────────────────────┐
  │ Payment service     payment-service/  (com.example.payment)  │
  │   Business rules, enforced here and only here:               │
  │     - amount <= original charge, and <= remaining refundable │
  │     - destination = original payment method, always          │
  │     - order must be in a refundable state                    │
  │     - idempotency by operationId (retry = same receipt)      │
  │     - ledger entry for every successful refund               │
  └──────────────────────────────────────────────────────────────┘
```

Demo data: order `1043`, original charge **$240.00**.

## Modules

| Module | Package | Responsibility |
|---|---|---|
| `payment-service/` | `com.example.payment` | Downstream stub: orders, refund rules, idempotency, ledger |
| `mcp-wrapper/` | `com.example.mcp` | `refund_order` tool: strict schema, caller scope, rate limit, sanitized output, downstream mapping |
| `host-demo/` | `com.example.host` | Simulated LLM proposal, host confirmation of exact args, audit log, self-check main |

No external dependencies — JDK 21 standard library only.

## Run

Prerequisite: JDK 21 (no external dependencies).

```bash
git clone https://github.com/abarnwal13/mcp-refund-wrapper-java.git
cd mcp-refund-wrapper-java
./run.sh
```

Expected last line:

```
=== Self-check summary: 8/8 checks passed ===
```

Exit code is non-zero if any self-check fails.

## What the self-check proves (8 checks)

1. **Extra field rejected before downstream** — adding `destinationCard`
   to the args is rejected by the wrapper's strict schema; the payment
   service is never called (call count and ledger unchanged). The
   rejected value is never echoed, only the field name.
2. **$500 denied downstream** — a $500.00 refund against the $240.00
   original charge passes the wrapper's schema but is denied by the
   payment service (`AMOUNT_EXCEEDS_ORIGINAL_CHARGE`,
   `decidedBy=payment-service`). This is the layering point: the
   wrapper does not own this rule.
3. **Valid $40 refund succeeds** — proposed by the simulated LLM,
   confirmed by the host with the exact args, issued to the
   *original payment method*; order becomes `PARTIALLY_REFUNDED` with
   $200.00 remaining refundable.
4. **Retry is idempotent** — repeating the same `operationId` returns
   the same receipt (`idempotentReplay=true`); ledger still has one
   entry, total refunded still $40.00. No double refund.
5. **Unauthorized caller denied** — a caller without the
   `refunds:write` scope is rejected by the wrapper before downstream.
6. **No card number in output** — all tool results and audit lines are
   scanned; none contains a 13–19 digit card-like number.
7. **Host confirmation is exact** *(extra)* — if the confirmed args
   differ from the proposed args, the host aborts and makes no tool
   call at all.
8. **Rate limit trips** *(extra)* — on an isolated wrapper limited to
   3 calls/minute, the 4th call is rejected; only 3 refunds land.

## Honest limits

- **Simulated end to end.** No real money, no real payment processor,
  no network, no real MCP transport — the "tool call" is a Java method
  call with a `Map` of arguments standing in for JSON.
- **The LLM and the human confirmation are simulated.** The demo shows
  the host mechanics (exact-args confirmation, abort on mismatch,
  audit), not a real model or a real confirmation UI.
- **Auth is a scope check, not real authentication.** The caller
  context is a plain object the host constructs; there is no OAuth,
  token validation, or session handling.
- **In-memory everything.** Orders, receipts, ledger and rate-limit
  counters live in maps in one process. No persistence, no restart
  recovery, no distributed rate limiting.
- **Not production payment code.** No PCI scope, no real card handling
  (there is deliberately no card data anywhere to handle), no
  concurrency hardening beyond `synchronized` methods, no partial-
  refund policy beyond "cannot exceed what remains".
- What it *does* prove is the architectural claim: remove the
  destination from the schema, validate strictly at the wrapper, and
  enforce amount/destination/state/idempotency in the downstream
  service — then a steered model has nothing dangerous to ask for.
