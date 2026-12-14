import { describe, expect, it } from "vitest";
import { kitchenSetupKey, staffKitchenScope } from "./setup";

function token(iss: string, sub: string, nonce = "x"): string {
  return `header.${btoa(JSON.stringify({ iss, sub, nonce })).replace(/=+$/, "")}.signature`;
}

describe("kitchen account cache partition", () => {
  it("does not read legacy device storage for signed-in staff", () => {
    expect(kitchenSetupKey(true, null)).toBe("elepay.kds.setup");
    expect(kitchenSetupKey(false, null)).toBeNull();
    expect(kitchenSetupKey(false, "a")).not.toBe(kitchenSetupKey(true, "a"));
    expect(kitchenSetupKey(false, "a")).not.toBe(kitchenSetupKey(false, "b"));
  });

  it("persists through token renewal but isolates other staff and issuers", async () => {
    const first = await staffKitchenScope(token("issuer", "owner"));
    expect(first).toMatch(/^[a-f0-9]{64}$/);
    expect(await staffKitchenScope(token("issuer", "owner", "renewed"))).toBe(first);
    expect(await staffKitchenScope(token("issuer", "other"))).not.toBe(first);
    expect(await staffKitchenScope(token("other", "owner"))).not.toBe(first);
    expect(await staffKitchenScope("invalid")).toBeNull();
  });
});
