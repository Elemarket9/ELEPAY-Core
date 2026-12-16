import { describe, expect, it } from "vitest";
import { allowedTenderModes, CASH_ONLY } from "../tenders";

const ALL = ["CASH", "EXTERNAL_MOMO", "EXTERNAL_POS", "EXTERNAL_CARD", "BANK_TRANSFER", "MOMO", "GHQR", "CARD"] as const;

describe("till payment buttons follow admin switches", () => {
  it("cash-only launch shows only Cash", () => {
    expect(allowedTenderModes(ALL, CASH_ONLY)).toEqual(["CASH"]);
  });

  it("falls back to cash only when the server can't be asked", () => {
    expect(allowedTenderModes(ALL, null)).toEqual(["CASH"]);
  });

  it("recorded payments switched on adds own mobile money, card machine, POS and bank", () => {
    const available = { tenders: ["CASH", "BANK_TRANSFER", "EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS"], elepayPayments: false, recordedPayments: true };
    expect(allowedTenderModes(ALL, available)).toEqual(["CASH", "EXTERNAL_MOMO", "EXTERNAL_POS", "EXTERNAL_CARD", "BANK_TRANSFER"]);
  });

  it("everything switched on shows every button in the screen's order, and cash can never be hidden", () => {
    const available = { tenders: ["MOMO", "GHQR", "CARD", "BANK_TRANSFER", "EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS"], elepayPayments: true, recordedPayments: true };
    expect(allowedTenderModes(ALL, available)).toEqual([...ALL]);
  });

  it("offers tapping a phone only while ELEPAY payments are on", () => {
    const modes = ["CASH", "TAP"] as const;
    expect(allowedTenderModes(modes, { tenders: ["CASH", "MOMO"], elepayPayments: true, recordedPayments: false })).toEqual(["CASH", "TAP"]);
    expect(allowedTenderModes(modes, { tenders: ["CASH"], elepayPayments: false, recordedPayments: true })).toEqual(["CASH"]);
    expect(allowedTenderModes(modes, null)).toEqual(["CASH"]);
  });
});
