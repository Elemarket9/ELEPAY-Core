import { describe, expect, it } from "vitest";
import { defaultServerUrl, serverUrlProblem } from "../serverUrl";

describe("server URL rules", () => {
  it("release builds default to the configured production API, never a dev address", () => {
    expect(defaultServerUrl("android", false, "https://api.prod.test/")).toBe("https://api.prod.test");
    expect(defaultServerUrl("android", false, undefined)).toBe("");
    expect(defaultServerUrl("android", true, undefined)).toBe("http://10.0.2.2:8080");
    expect(defaultServerUrl("ios", true, "")).toBe("http://localhost:8080");
  });

  it("release builds accept only https", () => {
    expect(serverUrlProblem("https://api.prod.test", false)).toBeNull();
    expect(serverUrlProblem("http://api.prod.test", false)).toMatch(/https/);
    expect(serverUrlProblem("http://10.0.2.2:8080", false)).toMatch(/https/);
    expect(serverUrlProblem("", false)).toMatch(/Enter/);
    expect(serverUrlProblem("api.prod.test", false)).toMatch(/full server URL/);
    expect(serverUrlProblem("https://user:pw@api.prod.test", false)).toMatch(/username/);
    expect(serverUrlProblem("https://api.prod.test/?next=evil", false)).toMatch(/query/);
  });

  it("development builds also allow plain http to a local server only", () => {
    expect(serverUrlProblem("http://10.0.2.2:8080", true)).toBeNull();
    expect(serverUrlProblem("http://localhost:8080", true)).toBeNull();
    expect(serverUrlProblem("http://192.0.2.10:8080", true)).toMatch(/local development/);
  });
});
