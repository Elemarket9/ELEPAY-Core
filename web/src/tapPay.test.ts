import { afterEach, describe, expect, it, vi } from "vitest";
import { canWriteTags, readPayer, savePayer, tapMethod, tapProof, writeTag } from "./tapPay";
import { tapHeadline } from "./pos/PosTenderPanel";
import { isTenderModeAllowed } from "./pos/posHelpers";

const all = [{ method: "wallet" }, { method: "momo" }, { method: "card" }, { method: "ghqr" }];

function memory() {
  const data = new Map<string, string>();
  return {
    getItem: (k: string) => data.get(k) ?? null,
    setItem: (k: string, v: string) => void data.set(k, v),
    removeItem: (k: string) => void data.delete(k),
  };
}

afterEach(() => vi.unstubAllGlobals());

describe("tap to pay", () => {
  it("starts visitors on mobile money and signed-in customers on their wallet", () => {
    expect(tapMethod(all, false)).toBe("momo");
    expect(tapMethod(all, true)).toBe("wallet");
    expect(tapMethod([{ method: "momo" }], true)).toBe("momo");
    expect(tapMethod([{ method: "wallet" }, { method: "card" }], false)).toBe("card");
  });

  it("keeps the mobile money number only when asked and forgets it on request", () => {
    const s = memory();
    expect(readPayer(s)).toBeNull();
    savePayer({ phone: "024 123 4567", network: "mtn" }, s);
    expect(readPayer(s)).toEqual({ phone: "024 123 4567", network: "mtn" });
    savePayer(null, s);
    expect(readPayer(s)).toBeNull();
    s.setItem("elepay.payer", "{broken");
    expect(readPayer(s)).toBeNull();
  });

  it("shows the tap button only while ELEPAY payments are switched on", () => {
    expect(isTenderModeAllowed("TAP", null)).toBe(false);
    expect(isTenderModeAllowed("TAP", { tenders: ["CASH"], elepayPayments: false, recordedPayments: true })).toBe(false);
    expect(isTenderModeAllowed("TAP", { tenders: ["CASH", "MOMO"], elepayPayments: true, recordedPayments: true })).toBe(true);
  });

  it("reads the signed part of a signed tag's address, and nothing from a plain one", () => {
    expect(tapProof("?u=04DE5F1EACC040&c=00003D&m=94EED9EE65337086"))
      .toEqual({ uid: "04DE5F1EACC040", counter: "00003D", mac: "94EED9EE65337086" });
    expect(tapProof("")).toBeNull();
    expect(tapProof("?u=04DE5F1EACC040")).toBeNull();
  });

  it("tells the cashier where the customer is", () => {
    expect(tapHeadline({ waiting: true, tapped: false })).toContain("Ready");
    expect(tapHeadline({ waiting: false, tapped: true })).toContain("Phone connected");
    expect(tapHeadline({ waiting: false, tapped: false })).toContain("closed");
  });

  it("writes the address, then locks the tag, and reports when it could not lock", async () => {
    expect(canWriteTags()).toBe(false);
    const calls: string[] = [];
    vi.stubGlobal("NDEFReader", class {
      async write(m: { records: { data: string }[] }) { calls.push(`write ${m.records[0].data}`); }
      async makeReadOnly() { calls.push("lock"); }
    });
    expect(await writeTag("https://pay.example/pay/t/abc", true)).toEqual({ locked: true });
    expect(calls).toEqual(["write https://pay.example/pay/t/abc", "lock"]);
    vi.stubGlobal("NDEFReader", class { async write() { /* no lock support */ } });
    expect(await writeTag("https://pay.example/pay/t/abc", true)).toEqual({ locked: false });
    await expect(writeTag("javascript:alert(1)", true)).rejects.toThrow("not valid");
  });
});
