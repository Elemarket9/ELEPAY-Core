import { describe, expect, it } from "vitest";
import { operationStatusClass, operationStatusLabel } from "./Wallet";

describe("wallet operation status", () => {
  it("explains a top-up that was sent back to the payer", () => {
    expect(operationStatusLabel("topup", "returned")).toBe("returned to sender");
    expect(operationStatusClass("returned")).toBe("warn");
  });

  it("leaves other statuses as they are", () => {
    expect(operationStatusLabel("withdrawal", "returned")).toBe("returned");
    expect(operationStatusClass("completed")).toBe("active");
    expect(operationStatusClass("failed")).toBe("failed");
    expect(operationStatusClass("pending")).toBe("pending");
  });
});
