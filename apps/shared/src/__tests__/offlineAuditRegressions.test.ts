import { expect, it } from "vitest";
import { ApiError, emptyPosOfflineState, posEnqueueOfflineCashOrder, posRetryFailedOrder, replayOfflineQueue } from "../index";
import type { OfflineOrderPayload, PosOfflineState, PosOfflineSyncResult } from "../index";
import { parseMoney } from "../money";

const enqueue = (state: PosOfflineState, n: number) => posEnqueueOfflineCashOrder(state, {
  offlineTxId: `sale-${n}`,
  idempotencyKey: `key-${n}`,
  merchantId: "merchant",
  branchId: "branch",
  terminalId: "terminal",
  cashierId: "cashier",
  lines: [{ variantId: "sku", label: "Tea", unitPricePesewas: 150, qty: 1 }],
  discountPesewas: 0,
  taxPesewas: 0,
  cashReceivedPesewas: 150,
}).state;

function synced(payload: OfflineOrderPayload): PosOfflineSyncResult {
  return { offlineTxId: payload.offlineTxId, idempotencyKey: payload.idempotencyKey, status: "SYNCED",
    serverOrderId: "server-sale", resolutionApplied: null, message: "Synced" };
}

it("rejects ambiguous money inputs while keeping valid groups and exact pesewas", () => {
  expect(parseMoney("1,50")).toBeNull();
  expect(parseMoney("12,34.05")).toBeNull();
  expect(parseMoney("1.50")).toBe(150);
  expect(parseMoney("1,234.05")).toBe(123405);
});

it("applies replay to the current queue without overwriting cash sales added during sync", async () => {
  let current = enqueue(emptyPosOfflineState(), 1);
  let resume!: () => void;
  const network = new Promise<void>((resolve) => { resume = resolve; });
  const replay = replayOfflineQueue(current, async (payload) => {
    await network;
    return synced(payload);
  }, undefined, Date.now, async (apply) => { current = apply(current); });

  current = enqueue(current, 2);
  resume();
  expect((await replay).synced).toBe(1);
  expect(current.queue.map((sale) => sale.payload.offlineTxId)).toEqual(["sale-2"]);
  expect(current.history.map((sale) => sale.offlineTxId)).toEqual(["sale-1"]);
});

it("keeps a sale retryable when replay cannot persist the server result", async () => {
  const current = enqueue(emptyPosOfflineState(), 1);
  await expect(replayOfflineQueue(current, async (payload) => synced(payload), undefined, Date.now,
    async () => { throw new Error("Full storage"); })).rejects.toThrow("Full storage");
  expect(current.queue.map((sale) => sale.payload.offlineTxId)).toEqual(["sale-1"]);
  expect(current.history).toHaveLength(0);
});

it("retains a rejected server result as a failed sale rather than claiming success", async () => {
  const replay = await replayOfflineQueue(enqueue(emptyPosOfflineState(), 1), async (payload) => ({
    ...synced(payload), status: "REJECTED", serverOrderId: null, message: "Amount mismatch",
  }));
  expect(replay.synced).toBe(0);
  expect(replay.failed).toBe(1);
  expect(replay.state.history).toHaveLength(0);
  expect(replay.state.failed[0].lastError).toBe("Amount mismatch");
});

it("does not evict the oldest unresolved sale from the retry list", async () => {
  let current = emptyPosOfflineState();
  for (let i = 1; i <= 51; i++) current = enqueue(current, i);
  const result = await replayOfflineQueue(current, async () => {
    throw new ApiError(400, "item_unavailable", "Item no longer available");
  });
  expect(result.state.failed).toHaveLength(51);
  expect(posRetryFailedOrder(result.state, "key-1").queue[0].payload.offlineTxId).toBe("sale-1");
});
