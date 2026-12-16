import { describe, expect, it, vi } from "vitest";
import { api } from "./api";
import { startApiRead } from "./useApiQuery";

vi.mock("./api", () => ({ api: vi.fn() }));

describe("console requests", () => {
  it("ignores a late result after changing filters", async () => {
    let finish!: (rows: string[]) => void;
    const pending = new Promise<string[]>((resolve) => { finish = resolve; });
    vi.mocked(api).mockReturnValueOnce(pending).mockResolvedValueOnce(["approved"]);
    const publish = vi.fn();
    const stop = startApiRead("/proposals?status=PENDING", publish);
    stop();
    startApiRead("/proposals?status=APPROVED", publish);
    await Promise.resolve();
    finish(["pending"]);
    await pending;
    expect(publish).toHaveBeenCalledTimes(1);
    expect(publish).toHaveBeenCalledWith({ data: ["approved"], error: null });
  });

  it("ignores errors after the inspection closes", async () => {
    vi.mocked(api).mockRejectedValueOnce(new Error("old merchant"));
    const publish = vi.fn();
    const stop = startApiRead("/merchants/a/controls", publish);
    stop();
    await Promise.resolve();
    expect(publish).not.toHaveBeenCalled();
  });

  it("distinguishes an empty listing from missing data and failed reads", async () => {
    vi.mocked(api).mockResolvedValueOnce([]).mockResolvedValueOnce(null).mockRejectedValueOnce(new Error("timeout"));
    const publish = vi.fn();
    for (let i = 0; i < 3; i++) startApiRead("/rails/open", publish);
    await Promise.resolve();
    expect(publish).toHaveBeenNthCalledWith(1, { data: [], error: null });
    expect(publish).toHaveBeenNthCalledWith(2, { data: null, error: expect.any(String) });
    expect(publish).toHaveBeenNthCalledWith(3, { data: null, error: "timeout" });
  });
});
